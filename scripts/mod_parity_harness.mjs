#!/usr/bin/env node
// Per-mod parity harness for the in-browser JVM mod runtime.
//
// For every target in the corpus built by scripts/mod_corpus.mjs, this loads the target together
// with the exact dependency set the in-game installer would download, through the same
// EaglerJvmTranslator.loadJarBatch call WebMods.jsRunJavaBatch makes, then drives the client
// lifecycle the game drives (client started, title screen, integrated server start, world join,
// ticks with background threads, HUD and world render, inventory screen and tooltips, the mod's
// config screen, chat, world leave) and, for mods that run on the server, the worker-server
// lifecycle (server start, player join, ticks, every registered command, stop).
//
// It then reads the runtime's own per-mod telemetry (getModReport: stubbed classes, stubbed
// method/field calls with signatures, hook skips, unsupported mixins, entrypoint failures) and
// checks content parity: every item/block a mod ships client assets for must have been registered
// with the game, and every model/texture its registrations point at must resolve.
//
// A mod passes only when nothing in that list fired for its own code. Results go to
// <out>/report.json and <out>/report.md; the exit code is non-zero when --min-pass is not met.
//
// Usage:
//   node scripts/mod_parity_harness.mjs [--corpus build/mod-corpus] [--out build/mod-parity]
//        [--only slug,slug] [--limit N] [--workers N] [--min-pass 0.99] [--no-server] [--verbose]

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";
import { fork } from "node:child_process";
import { createHash } from "node:crypto";
import { Worker, isMainThread, parentPort } from "node:worker_threads";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const WASM_GC = process.env.MOD_HARNESS_JS_DIR ? path.resolve(process.env.MOD_HARNESS_JS_DIR) : path.join(REPO, "target_teavm_263", "wasm-gc");
const VANILLA_JAR = path.join(process.env.APPDATA || "", ".minecraft", "versions", "26.3", "26.3.jar");
const MC_PACK_PATH = process.env.MOD_HARNESS_MC_PACK ? path.resolve(process.env.MOD_HARNESS_MC_PACK) : path.join(REPO, "build", "mc-classes.zip");

// ---------------------------------------------------------------------------------------------
// Minimal zip reader (central directory + raw inflate), enough for mod jars and nested jars.
// ---------------------------------------------------------------------------------------------
function readZip(buf) {
	const u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
	const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
	let eocd = -1;
	for (let i = u8.length - 22; i >= Math.max(0, u8.length - 70000); i--) {
		if (dv.getUint32(i, true) === 0x06054b50) { eocd = i; break; }
	}
	if (eocd < 0) throw new Error("not a zip");
	let count = dv.getUint16(eocd + 10, true);
	let cdOff = dv.getUint32(eocd + 16, true);
	if (cdOff === 0xffffffff || count === 0xffff) {
		const loc = eocd - 20;
		if (loc >= 0 && dv.getUint32(loc, true) === 0x07064b50) {
			const z64 = Number(dv.getBigUint64(loc + 8, true));
			count = Number(dv.getBigUint64(z64 + 32, true));
			cdOff = Number(dv.getBigUint64(z64 + 48, true));
		}
	}
	const entries = new Map();
	let p = cdOff;
	for (let n = 0; n < count && p + 46 <= u8.length; n++) {
		if (dv.getUint32(p, true) !== 0x02014b50) break;
		const method = dv.getUint16(p + 10, true);
		let compSize = dv.getUint32(p + 20, true);
		let size = dv.getUint32(p + 24, true);
		const nameLen = dv.getUint16(p + 28, true);
		const extraLen = dv.getUint16(p + 30, true);
		const commentLen = dv.getUint16(p + 32, true);
		let localOff = dv.getUint32(p + 42, true);
		const name = Buffer.from(u8.subarray(p + 46, p + 46 + nameLen)).toString("utf8");
		if (compSize === 0xffffffff || size === 0xffffffff || localOff === 0xffffffff) {
			let e = p + 46 + nameLen;
			const end = e + extraLen;
			while (e + 4 <= end) {
				const id = dv.getUint16(e, true);
				const len = dv.getUint16(e + 2, true);
				if (id === 1) {
					let q = e + 4;
					if (size === 0xffffffff) { size = Number(dv.getBigUint64(q, true)); q += 8; }
					if (compSize === 0xffffffff) { compSize = Number(dv.getBigUint64(q, true)); q += 8; }
					if (localOff === 0xffffffff) { localOff = Number(dv.getBigUint64(q, true)); }
				}
				e += 4 + len;
			}
		}
		if (!name.endsWith("/")) entries.set(name, { method, compSize, size, localOff });
		p += 46 + nameLen + extraLen + commentLen;
	}
	return {
		entries,
		read(name) {
			const e = entries.get(name);
			if (!e) return null;
			const lo = e.localOff;
			if (dv.getUint32(lo, true) !== 0x04034b50) return null;
			const start = lo + 30 + dv.getUint16(lo + 26, true) + dv.getUint16(lo + 28, true);
			const raw = u8.subarray(start, start + e.compSize);
			if (e.method === 0) return Buffer.from(raw);
			if (e.method === 8) return zlib.inflateRawSync(raw);
			return null;
		},
	};
}

function parseJsonLenient(buf) {
	if (!buf) return null;
	let s = buf.toString("utf8");
	if (s.charCodeAt(0) === 0xfeff) s = s.slice(1);
	try { return JSON.parse(s); } catch (_e) {}
	try {
		// fabric.mod.json files in the wild carry comments and trailing commas
		const stripped = s.replace(/\/\*[\s\S]*?\*\//g, "").replace(/(^|[^:"'])\/\/.*$/gm, "$1").replace(/,\s*([}\]])/g, "$1");
		return JSON.parse(stripped);
	} catch (_e) { return null; }
}

// Collects every jar a mod jar carries (itself + META-INF/jars nesting) as {name, zip} pairs.
function expandJar(name, bytes, out, depth) {
	let zip;
	try { zip = readZip(bytes); } catch (_e) { return out; }
	out.push({ name, zip });
	if (depth >= 3) return out;
	for (const entry of zip.entries.keys()) {
		if ((entry.startsWith("META-INF/jars/") || entry.startsWith("META-INF/jarjar/")) && entry.endsWith(".jar")) {
			const inner = zip.read(entry);
			if (inner) expandJar(entry.slice(entry.lastIndexOf("/") + 1), inner, out, depth + 1);
		}
	}
	return out;
}

// ---------------------------------------------------------------------------------------------
// Content parity: what a mod ships client assets for vs what it registered with the game.
// ---------------------------------------------------------------------------------------------
let vanillaIndex = null;
function getVanillaIndex() {
	if (vanillaIndex) return vanillaIndex;
	vanillaIndex = { files: new Set(), zip: null };
	if (fs.existsSync(VANILLA_JAR)) {
		const zip = readZip(fs.readFileSync(VANILLA_JAR));
		vanillaIndex.zip = zip;
		for (const k of zip.entries.keys()) if (k.startsWith("assets/")) vanillaIndex.files.add(k);
	}
	return vanillaIndex;
}

function idParts(id, defNs) {
	const s = String(id || "");
	const c = s.indexOf(":");
	return c >= 0 ? [s.slice(0, c), s.slice(c + 1)] : [defNs || "minecraft", s];
}

class AssetView {
	constructor(jars) {
		this.files = new Map();
		for (const j of jars) {
			for (const k of j.zip.entries.keys()) {
				if (k.startsWith("assets/") && !this.files.has(k)) this.files.set(k, j.zip);
			}
		}
		this.vanilla = getVanillaIndex();
	}
	has(p) { return this.files.has(p) || this.vanilla.files.has(p); }
	json(p) {
		const z = this.files.get(p);
		if (z) return parseJsonLenient(z.read(p));
		if (this.vanilla.files.has(p) && this.vanilla.zip) return parseJsonLenient(this.vanilla.zip.read(p));
		return null;
	}
	// Follows a block/item model (parents, texture variables) and reports textures that do not exist.
	missingTexturesForModel(modelId, seen, missing, depth) {
		if (!modelId || depth > 16) return;
		const [ns, p] = idParts(modelId);
		if (p.startsWith("builtin/") || ns === "builtin") return;
		const key = `assets/${ns}/models/${p}.json`;
		if (seen.has(key)) return;
		seen.add(key);
		const m = this.json(key);
		if (!m) { missing.add("model " + ns + ":" + p); return; }
		if (m.textures && typeof m.textures === "object") {
			for (const v of Object.values(m.textures)) {
				if (typeof v !== "string" || v.startsWith("#")) continue;
				const [tns, tp] = idParts(v);
				// minecraft:missingno is generated by the game, never shipped as a file (vanilla block/air uses it).
				if (tns === "minecraft" && tp === "missingno") continue;
				if (!this.has(`assets/${tns}/textures/${tp}.png`)) missing.add("texture " + tns + ":" + tp);
			}
		}
		if (typeof m.parent === "string") this.missingTexturesForModel(m.parent, seen, missing, depth + 1);
	}
	// 26.x client item definitions reference models in many shapes; collect every "model" string.
	collectItemModels(node, out, depth) {
		if (!node || depth > 24) return;
		if (Array.isArray(node)) { for (const x of node) this.collectItemModels(x, out, depth + 1); return; }
		if (typeof node !== "object") return;
		if (typeof node.model === "string") out.push(node.model);
		for (const [k, v] of Object.entries(node)) if (k !== "model" && v && typeof v === "object") this.collectItemModels(v, out, depth + 1);
	}
	collectBlockstateModels(bs, out) {
		const add = (v) => {
			if (!v) return;
			if (Array.isArray(v)) { for (const x of v) add(x); return; }
			if (typeof v.model === "string") out.push(v.model);
		};
		if (bs && bs.variants && typeof bs.variants === "object") for (const v of Object.values(bs.variants)) add(v);
		if (bs && Array.isArray(bs.multipart)) for (const part of bs.multipart) add(part && part.apply);
	}
}

// An asset file alone does not prove the mod registers that id: jars often keep models for content
// that was renamed or removed. An id counts as declared when something else names it as well: a
// lang key, a loot table, a data file that mentions it, or a string in the mod's classes. Ids built
// at runtime from parts still count through their lang key, which every real block or item has.
function declaredContent(rootJars, ownNamespaces) {
	const items = new Set();
	const blocks = new Set();
	const evidence = new Set();
	const codeRefs = new Map();
	// The class text of mixins into the client's BlockStateDefinitions: a blockstate named only by a class
	// such a mixin calls is handed to the model loader that way (Litematica's schematic stand-ins), a model
	// definition and never a registry block.
	const modelDefTexts = new Set();
	const addWords = (text) => {
		const re = /([a-z0-9_.-]+):([a-z0-9_./-]+)/g;
		let m;
		while ((m = re.exec(text))) evidence.add(m[1] + ":" + m[2]);
	};
	for (const j of rootJars) {
		for (const k of j.zip.entries.keys()) {
			let m = /^assets\/([^/]+)\/items\/(.+)\.json$/.exec(k);
			if (m && ownNamespaces.has(m[1])) { items.add(m[1] + ":" + m[2]); continue; }
			m = /^assets\/([^/]+)\/blockstates\/(.+)\.json$/.exec(k);
			if (m && ownNamespaces.has(m[1])) { blocks.add(m[1] + ":" + m[2]); continue; }
			// en_us is the file mods keep current; other languages often keep keys for removed content.
			m = /^assets\/([^/]+)\/lang\/([^/]+)\.json$/.exec(k);
			if (m && (m[2] === "en_us" || !j.zip.entries.has(`assets/${m[1]}/lang/en_us.json`))) {
				try {
					const lang = parseJsonLenient(j.zip.read(k)) || {};
					for (const key of Object.keys(lang)) {
						const lm = /^(?:block|item)\.([a-z0-9_.-]+?)\.([a-z0-9_./-]+)$/.exec(key);
						if (lm) evidence.add(lm[1] + ":" + lm[2]);
					}
				} catch (_e) {}
				continue;
			}
			m = /^data\/([^/]+)\/loot_tables?\/blocks\/(.+)\.json$/.exec(k);
			if (m) { evidence.add(m[1] + ":" + m[2]); }
			if (/^data\/.+\.json$/.test(k)) { try { addWords(j.zip.read(k).toString("utf8")); } catch (_e) {} continue; }
			if (k.endsWith(".class")) {
				try {
					const buf = j.zip.read(k);
					const txt = buf.toString("latin1");
					if (txt.includes("org/spongepowered/asm/mixin/Mixin") && /model\/BlockStateDefinitions/.test(txt)) {
						modelDefTexts.add(txt);
					}
					const sm = new Set(txt.match(/[a-z0-9_]{3,}/g) || []);
					for (const w of sm) {
						for (const ns of ownNamespaces) evidence.add(ns + ":" + w);
						let refs = codeRefs.get(w);
						if (!refs) codeRefs.set(w, (refs = []));
						if (refs.length < 6) refs.push(k);
					}
				} catch (_e) {}
			}
		}
	}
	const keep = (id) => evidence.has(id);
	return { items: new Set([...items].filter(keep)), blocks: new Set([...blocks].filter(keep)), unbacked: [...items, ...blocks].filter((id) => !keep(id)).length, codeRefs, modelDefTexts };
}

// Code in these packages runs only when another mod is present (Farmer's Delight cabinets, Aether
// weapons): the content it registers is not expected without that mod.
// Code that maps old ids to new ones (legacy aliases, data fixers) names ids it never registers.
const ALIAS_CLASS_RE = /(?:Legacy|Remap|Remapper|DataFix|Datafix|Migrat|Alias|Renam)[A-Za-z]*\.class$/;
const COMPAT_CLASS_RE = /(?:^|\/)(?:compat|compats|compatibility|integration|integrations|addon|addons|plugin|plugins|modcompat|external)(?:\/|$)|Compat[A-Za-z]*\.class$|Integration[A-Za-z]*\.class$/i;

// Splits declared-but-unregistered ids into real failures and two expected kinds: ids the mod's code
// never names (assets left behind for removed content) and ids named only in compat code. When most of
// a mod's content is missing, everything counts as a failure.
function classifyMissingContent(ids, declared, totalDeclared, totalMissing) {
	const broad = totalDeclared > 0 && totalMissing / totalDeclared > 0.25;
	const real = [], orphan = [], compat = [];
	for (const id of ids) {
		if (broad) { real.push(id); continue; }
		const p = id.slice(id.indexOf(":") + 1);
		const refs = declared.codeRefs.get(p) || (p.includes("/") ? null : null);
		if (!refs || !refs.length || refs.every((c) => ALIAS_CLASS_RE.test(c))) orphan.push(id);
		else if (refs.every((c) => COMPAT_CLASS_RE.test(c))) compat.push(id);
		else real.push(id);
	}
	return { real, orphan, compat };
}

// ---------------------------------------------------------------------------------------------
// Sandboxes. The client one mirrors window.EaglerMods as WebMods.installRuntimeBridge and the
// later EaglerMods.* installers define it; anything the bridge reaches for that the real page
// does not provide is recorded as a harness gap instead of being blamed on a mod.
// ---------------------------------------------------------------------------------------------
let SOURCES = isMainThread ? null : {
	translator: fs.readFileSync(path.join(WASM_GC, "minecraft-web-jvm-translator.js"), "utf8"),
	bridge: fs.readFileSync(path.join(WASM_GC, "minecraft-web-jvm-bridge.js"), "utf8"),
	vault: fs.existsSync(path.join(WASM_GC, "minecraft-web-auth-vault.js")) ? fs.readFileSync(path.join(WASM_GC, "minecraft-web-auth-vault.js"), "utf8") : "",
};
let SCRIPTS = null;
function compiledScripts() {
	if (SCRIPTS) return SCRIPTS;
	if (!SOURCES) SOURCES = {
		translator: fs.readFileSync(path.join(WASM_GC, "minecraft-web-jvm-translator.js"), "utf8"),
		bridge: fs.readFileSync(path.join(WASM_GC, "minecraft-web-jvm-bridge.js"), "utf8"),
		vault: fs.existsSync(path.join(WASM_GC, "minecraft-web-auth-vault.js")) ? fs.readFileSync(path.join(WASM_GC, "minecraft-web-auth-vault.js"), "utf8") : "",
	};
	SCRIPTS = {
		translator: new vm.Script(SOURCES.translator, { filename: "minecraft-web-jvm-translator.js" }),
		bridge: new vm.Script(SOURCES.bridge, { filename: "minecraft-web-jvm-bridge.js" }),
		vault: SOURCES.vault ? new vm.Script(SOURCES.vault, { filename: "minecraft-web-auth-vault.js" }) : null,
	};
	return SCRIPTS;
}

// The Minecraft class pack (scripts/mc_class_pack.py) the page hands the translator. MC_PACK=0 runs
// without it; MOD_HARNESS_MC_PACK points at another build of it.
let MC_PACK_BYTES;
function mcPackBytes() {
	if (MC_PACK_BYTES !== undefined) return MC_PACK_BYTES;
	MC_PACK_BYTES = null;
	if (process.env.MC_PACK === "0") return null;
	if (fs.existsSync(MC_PACK_PATH)) MC_PACK_BYTES = new Uint8Array(fs.readFileSync(MC_PACK_PATH));
	return MC_PACK_BYTES;
}

// The game jar's own files, as WebPackResources.preload installs them on the page and in each worker
// (__webcraftVanillaFiles: read a jar path, list the paths under a prefix one per line).
// MOD_HARNESS_VANILLA_FILES=0 runs without it.
let VANILLA_NAMES = null;
function vanillaFilesApi() {
	if (process.env.MOD_HARNESS_VANILLA_FILES === "0") return undefined;
	const vi = getVanillaIndex();
	if (!vi.zip) return undefined;
	if (!VANILLA_NAMES) VANILLA_NAMES = [...vi.zip.entries.keys()].filter((k) => k.startsWith("assets/") || k.startsWith("data/")).sort();
	return {
		read(p) {
			const b = vi.zip.read(String(p));
			return b ? new Int8Array(b.buffer, b.byteOffset, b.byteLength) : null;
		},
		list(prefix) {
			const p = String(prefix || "");
			let lo = 0, hi = VANILLA_NAMES.length;
			while (lo < hi) { const mid = (lo + hi) >> 1; if (VANILLA_NAMES[mid] < p) lo = mid + 1; else hi = mid; }
			const out = [];
			for (let i = lo; i < VANILLA_NAMES.length && VANILLA_NAMES[i].startsWith(p); i++) out.push(VANILLA_NAMES[i]);
			return out.join("\n");
		},
	};
}

function baseGlobals(logs, errors) {
	const g = {
		__minecraftMcClassPack: mcPackBytes() || undefined,
		__webcraftVanillaFiles: vanillaFilesApi(),
		console: {
			log: (...a) => logs.push(a.map(String).join(" ")),
			info: (...a) => logs.push(a.map(String).join(" ")),
			debug: () => {},
			warn: (...a) => logs.push("WARN: " + a.map(String).join(" ")),
			error: (...a) => {
				const line = a.map((x) => (x && x.stack ? String(x.message || x) : String(x))).join(" ");
				logs.push("ERR: " + line);
				errors.push(line);
			},
		},
		performance: { now: () => performance.now() },
		TextEncoder, TextDecoder, URL, URLSearchParams, Uint8Array, Int8Array, Uint8ClampedArray, Uint16Array,
		Int16Array, Uint32Array, Int32Array, Float32Array, Float64Array, BigInt64Array, BigUint64Array,
		ArrayBuffer, SharedArrayBuffer, DataView, Promise, Map, Set, WeakMap, WeakSet, WeakRef, Date, Math, JSON, Error,
		TypeError, RangeError, SyntaxError, ReferenceError, EvalError, URIError, RegExp, Number, String, Boolean, Array, Object, Symbol,
		Reflect, Proxy, BigInt, Atomics, parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent,
		escape, unescape, queueMicrotask, structuredClone,
		crypto: globalThis.crypto,
		atob: (s) => Buffer.from(s, "base64").toString("binary"),
		btoa: (s) => Buffer.from(s, "binary").toString("base64"),
	};
	// A cooperative timer queue the harness drains during ticks, like the browser event loop would.
	const timers = [];
	let nextTimer = 1;
	g.setTimeout = (fn, ms) => { const id = nextTimer++; if (typeof fn === "function") timers.push({ id, fn, due: Number(ms) || 0, repeat: 0 }); return id; };
	g.setInterval = (fn, ms) => { const id = nextTimer++; if (typeof fn === "function") timers.push({ id, fn, due: Number(ms) || 0, repeat: Math.max(1, Number(ms) || 1) }); return id; };
	g.clearTimeout = g.clearInterval = (id) => { const i = timers.findIndex((t) => t.id === id); if (i >= 0) timers.splice(i, 1); };
	g.requestAnimationFrame = (fn) => g.setTimeout(fn, 0);
	g.cancelAnimationFrame = g.clearTimeout;
	g.__harnessTimers = timers;
	return g;
}

function makeStorage() {
	const m = new Map();
	return {
		getItem: (k) => (m.has(String(k)) ? m.get(String(k)) : null),
		setItem: (k, v) => m.set(String(k), String(v)),
		removeItem: (k) => m.delete(String(k)),
		clear: () => m.clear(),
		key: (i) => Array.from(m.keys())[i] || null,
		get length() { return m.size; },
	};
}

function makeCanvas(id, drawn) {
	const self = {
		id: id || "", width: 854, height: 480, clientWidth: 854, clientHeight: 480, style: {},
		getBoundingClientRect: () => ({ left: 0, top: 0, width: 854, height: 480 }),
		addEventListener() {}, removeEventListener() {}, appendChild(c) { return c; }, remove() {},
		setAttribute() {}, getAttribute() { return null; },
	};
	const ctx2d = new Proxy({
		canvas: self, fillStyle: "#fff", strokeStyle: "#fff", globalAlpha: 1, font: "10px monospace",
		textBaseline: "top", imageSmoothingEnabled: false,
		fillText(t) { drawn.push(String(t)); },
		measureText(t) { return { width: String(t).length * 6 }; },
		createLinearGradient() { return { addColorStop() {} }; },
		createImageData(w, h) { return { width: w | 0, height: h | 0, data: new Uint8ClampedArray(Math.max(1, (w | 0) * (h | 0) * 4)) }; },
		getImageData(x, y, w, h) { return { width: w | 0, height: h | 0, data: new Uint8ClampedArray(Math.max(1, (w | 0) * (h | 0) * 4)) }; },
	}, { get(t, k) { return k in t ? t[k] : () => {}; }, set(t, k, v) { t[k] = v; return true; } });
	self.getContext = () => ctx2d;
	return self;
}

function makeEaglerMods(state, listeners, gaps) {
	const on = (ev) => (fn) => { if (typeof fn === "function") (listeners[ev] || (listeners[ev] = [])).push(fn); return () => {}; };
	const api = {
		version: "1.0.0", apiVersion: 1, minecraftVersion: "26.3", _modListEpoch: 0,
		_liveState: state, _livePlayer: state.player, _liveWorld: state.world, _refreshHooks() {},
		on: (ev, fn) => on(ev)(fn), off() {},
		onTick: on("tick"), onFrame: on("frame"), onScreenChange: on("screen"), onWorldJoin: on("worldJoin"),
		onWorldLeave: on("worldLeave"), onChunkLoad: on("chunkLoad"), onChunkUnload: on("chunkUnload"),
		onChat: on("chat"), onKey: on("key"),
		toast() {}, chat() {}, sendChat() {}, actionBar() {}, reloadResources() {}, openModsScreen() {},
		getState: () => state, list: () => [], status: () => "", profile: () => ({ selected: "vanilla", booted: "vanilla", needsReload: false, available: ["vanilla"] }),
		selectProfile() {}, addFromText() { return null; }, enable() { return true; }, disable() { return true; }, remove() {},
		extractPack() { return ""; }, reload() {},
		hud: { set() { return true; }, remove() {}, clear() {}, list: () => [] },
		applyPendingChanges() {}, beginBatch() {}, endBatch() {}, removeBatch() {}, buildProfile() {}, getBuilderStatus: () => null,
		exportActiveModManifest: () => "[]", listModpacks: () => "[]", getJvmReport: () => null,
		attackEntity: () => false, interactEntity: () => false, closeModHostScreen() {}, closeScreen() {}, dropItem: () => false,
		get3DCameraMatrices: () => ({ x: 10.5, y: 66.62, z: -20.25, yaw: 45, pitch: 0, partialTicks: 0.5, depthFar: 512, viewRotMat: new Float32Array(16), projMat: new Float32Array(16), viewportW: 854, viewportH: 480 }),
		getActiveEffects: () => [],
		getBiomeAt: () => "minecraft:plains",
		getBlockAt: (x, y) => ((y | 0) < 64 ? "minecraft:stone" : "minecraft:air"),
		getBlockEntityInfo: () => null,
		getBlockStateMeta: () => ({ id: "minecraft:stone", stateId: 1, properties: {} }),
		getCameraOverride: () => null,
		getChunkBiomes: () => null, getChunkHeightmap: () => null, getChunkLightSection: () => null,
		getChunkSectionBiomes: () => null, getChunkSectionBlockIds: () => null, getChunkSectionMapColors: () => null,
		getFoodProperties: (id) => (id === "minecraft:apple" ? { nutrition: 4, saturation: 2.4, canAlwaysEat: false } : (id === "minecraft:cooked_beef" ? { nutrition: 8, saturation: 12.8, canAlwaysEat: false } : null)),
		getFov: () => state.fov, setFov: (v) => { state.fov = v; return v; },
		getGamma: () => state.gamma, setGamma: (v) => { state.gamma = v; return v; },
		getHeight: () => 64,
		getHitResult: () => ({ type: "BLOCK", x: 11.5, y: 65, z: -20.5, blockX: 11, blockY: 64, blockZ: -21, face: "UP", blockId: "minecraft:stone", stateId: 1 }),
		getInventory: () => {
			const arr = new Array(41).fill(null);
			arr[0] = { id: "minecraft:apple", count: 16, damage: 0, maxDamage: 0, enchanted: false, food: { nutrition: 4, saturation: 2.4, canAlwaysEat: false }, consumable: true };
			arr[39] = { id: "minecraft:diamond_helmet", count: 1, damage: 20, maxDamage: 363, enchanted: false, food: null, consumable: false };
			return arr;
		},
		getInventorySlots: () => ({ selectedSlot: 0, carried: null, menuSlots: [], items: [{ slot: 0, id: "minecraft:cooked_beef", count: 16, maxStack: 64, food: true, nutrition: 8, saturation: 0.8, name: "Steak" }] }),
		getItemMeta: () => null,
		getLightAt: () => 15,
		getNearbyEntities: () => [],
		getOption: () => null, setOption: () => true, saveOptions() {},
		getPlayerList: () => [{ uuid: state.player.uuid, name: state.player.name, displayName: state.player.name, latency: 10, gameMode: "survival", team: "", listed: true }],
		getRecipes: () => [{ id: "minecraft:oak_planks", type: "minecraft:crafting_shapeless", ingredients: [["minecraft:oak_log"]], result: { id: "minecraft:oak_planks", count: 4 } }],
		getRecipesJson: () => "[]",
		getRegisteredItemIds: () => "minecraft:stone,minecraft:dirt,minecraft:oak_planks,minecraft:apple,minecraft:cooked_beef,minecraft:diamond,minecraft:diamond_sword",
		getRegistryIds: () => "", getRegistryTags: () => "{}",
		getScoreboard: () => ({ objective: "", title: "", scores: [] }),
		getWorldMeta: () => ({ inWorld: true, isSingleplayer: true, levelName: "ParityWorld", dimension: "minecraft:overworld", minY: -64, height: 384, maxY: 319, seaLevel: 63 }),
		handleContainerInput: () => false, isChunkLoaded: () => true, isModHostScreenActive: () => false, isVirtualScreenOpen: () => false,
		measureMcTextWidth: (s) => String(s || "").length * 6,
		openModHostScreen: () => true, openVanillaScreen: () => true,
		playSound: () => true, playUiClickSound() {},
		readChunkSurface: () => null, readResourceBytes: () => null,
		registerDynamicTexture: () => "minecraft_web:dynamic/0", releaseDynamicTexture() {}, updateDynamicTexture() {},
		scheduleRebuildChunk() {}, sendChatComponentJson() {}, sendCustomPayload: () => true,
		setCameraOverride() {}, setCameraType() {}, setInputOverride() {}, setRotation() {}, setSelectedHotbarSlot() {},
		setSmoothCamera() {}, setSprinting: () => false, setVelocity() {}, setVirtualScreenOpen() {},
		spawnParticle: () => true, submit3DBatch: () => true, submit3DLines: () => true, submit3DQuads: () => true, submit3DTriangles: () => true,
		swingHand() {}, turnPlayer() {}, useItem: () => false,
		lod: { setEnabled() {}, isEnabled: () => false, setDistance() {}, getDistance: () => 32, getStats: () => ({ enabled: false, distanceChunks: 32 }) },
	};
	return new Proxy(api, {
		get(t, k) {
			if (k in t || typeof k === "symbol") return t[k];
			if (typeof k === "string" && !k.startsWith("_") && k !== "then" && k !== "toJSON") gaps.add(k);
			return undefined;
		},
	});
}

function newMockState() {
	return {
		frameSeq: 1, inWorld: true, windowFocused: true, tick: 1, fov: 70, gamma: 0.5, renderDistance: 8, fps: 60,
		player: {
			name: "ParityTester", uuid: "00000000-0000-4000-8000-000000000001", x: 10.5, y: 65.0, z: -20.25,
			vx: 0, vy: 0, vz: 0, yaw: 45, pitch: 0, health: 18.0, maxHealth: 20.0, food: 16, saturation: 5.0,
			armor: 4, onGround: true, sprinting: false, crouching: false,
		},
		world: { dimension: "minecraft:overworld", gameTime: 2400, clockTime: 6000, raining: false, thundering: false },
	};
}

function createClientSandbox() {
	const logs = [];
	const errors = [];
	const drawn = [];
	const gaps = new Set();
	const listeners = {};
	const state = newMockState();
	const g = baseGlobals(logs, errors);
	const domById = { game_frame: makeCanvas("game_frame", drawn) };
	Object.assign(g, {
		devicePixelRatio: 1, innerWidth: 854, innerHeight: 480,
		addEventListener() {}, removeEventListener() {}, dispatchEvent() { return true; },
		navigator: { userAgent: "Mozilla/5.0 (Windows NT 10.0)", hardwareConcurrency: 8, deviceMemory: 8, language: "en-US", languages: ["en-US"] },
		location: { href: "http://localhost:8264/", protocol: "http:", hostname: "localhost", host: "localhost:8264", origin: "http://localhost:8264", search: "", hash: "", pathname: "/" },
		localStorage: makeStorage(), sessionStorage: makeStorage(),
		document: {
			body: {
				appendChild(el) { if (el && el.id) domById[el.id] = el; return el; },
				removeChild(el) { if (el && el.id) delete domById[el.id]; },
				contains(el) { return !!(el && el.id && domById[el.id] === el); },
				style: {},
			},
			documentElement: { style: {} },
			getElementById: (id) => domById[id] || null,
			querySelector: () => null, querySelectorAll: () => [],
			createElement: () => makeCanvas("", drawn),
			addEventListener() {}, removeEventListener() {}, hidden: false, visibilityState: "visible",
		},
	});
	g.EaglerMods = makeEaglerMods(state, listeners, gaps);
	g.globalThis = g; g.window = g; g.self = g;
	const ctx = vm.createContext(g);
	const scripts = compiledScripts();
	if (scripts.vault) scripts.vault.runInContext(ctx);
	scripts.translator.runInContext(ctx);
	scripts.bridge.runInContext(ctx);
	return { kind: "client", g, ctx, T: g.EaglerJvmTranslator, B: g.EaglerJvmBridge, logs, errors, drawn, gaps, listeners, state };
}

function createServerSandbox() {
	const logs = [];
	const errors = [];
	const hostEvents = [];
	const g = baseGlobals(logs, errors);
	const host = {
		broadcastChat: (m) => hostEvents.push("broadcast:" + m),
		sendPlayerMessage: (p, m) => hostEvents.push("msg:" + p + ":" + m),
		runVanillaCommand: (c) => { hostEvents.push("vanilla:" + c); return 1; },
		getPlayersJson: () => JSON.stringify([{ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001" }]),
		setPlayerGameMode: (p, gm) => hostEvents.push("gm:" + p + ":" + gm),
	};
	g.globalThis = g; g.self = g;
	const ctx = vm.createContext(g);
	const scripts = compiledScripts();
	scripts.translator.runInContext(ctx);
	scripts.bridge.runInContext(ctx);
	return { kind: "server", g, ctx, T: g.EaglerJvmTranslator, B: g.EaglerJvmBridge, logs, errors, host, hostEvents };
}

function runIn(sb, fn, timeoutMs) {
	sb.g.__harnessFn = fn;
	try {
		return vm.runInContext("globalThis.__harnessFn()", sb.ctx, { timeout: timeoutMs });
	} finally {
		sb.g.__harnessFn = null;
	}
}

function drainTimers(sb, budget, errorsOut, label) {
	const timers = sb.g.__harnessTimers;
	let ran = 0;
	while (timers.length && ran < budget) {
		const t = timers.shift();
		ran++;
		try { t.fn(); } catch (e) { errorsOut.push(label + " timer: " + errText(e)); }
		if (t.repeat && ran < budget) timers.push(t);
	}
}

function errText(e) {
	if (!e) return "unknown error";
	if (e.__cls) return String(e.__cls).replace(/\//g, ".") + (e.detailMessage ? ": " + e.detailMessage : "");
	return String(e.message || e);
}

// ---------------------------------------------------------------------------------------------
// Lifecycles. Each step mirrors a call site in WebMods.java / WebWorkerServer.java.
// ---------------------------------------------------------------------------------------------
function clientLifecycle(sb, batchMods, steps) {
	const { B, T, state, listeners } = sb;
	const errs = steps.errors;
	const step = (name, fn) => {
		try { fn(); steps.ran.push(name); } catch (e) { errs.push(name + ": " + errText(e)); }
	};
	const emit = (ev, ...args) => { for (const fn of (listeners[ev] || []).slice()) { try { fn(...args); } catch (e) { errs.push("EaglerMods." + ev + ": " + errText(e)); } } };
	const hook = (name, ctx) => { try { T.dispatchHook(name, ctx); } catch (e) { errs.push("hook " + name + ": " + errText(e)); } };

	step("resourceReload", () => B.dispatchSimpleEvent("resourceReload", { phase: "end" }));
	step("clientStarted", () => B.drainClientStarted());
	step("titleScreenInit", () => {
		const screenObj = typeof B.makeScreenObj === "function" ? B.makeScreenObj("net.minecraft.client.gui.screens.TitleScreen", "Minecraft") : null;
		B.dispatchSimpleEvent("screenInit", { screen: "net.minecraft.client.gui.screens.TitleScreen", screenName: "net.minecraft.client.gui.screens.TitleScreen", prev: null, prevScreen: null, title: "Minecraft", screenObj });
	});
	step("serverStart", () => B.dispatchSimpleEvent("serverStart", { dimension: "minecraft:overworld", detail: "minecraft:overworld" }));
	step("worldJoin", () => B.dispatchSimpleEvent("worldJoin", { dimension: "minecraft:overworld", detail: "minecraft:overworld" }));
	emit("worldJoin", "minecraft:overworld");
	step("tagsUpdated", () => B.dispatchSimpleEvent("tagsUpdated", { dimension: "minecraft:overworld", detail: "minecraft:overworld" }));
	step("recipesUpdated", () => B.dispatchSimpleEvent("recipesUpdated", { dimension: "minecraft:overworld", detail: "minecraft:overworld" }));
	step("chunkLoad", () => B.dispatchSimpleEvent("chunkLoad", { chunkX: 0, chunkZ: 0 }));
	emit("chunkLoad", 0, 0);
	const tickCtx = { tick: 0, hasPlayer: true, inWorld: true, state, cancelled: false };
	const hudCtx = { rt: T.getSharedRuntime(), state, guiWidth: 427, guiHeight: 240, guiScale: 2, partialTick: 0.5, tickDelta: 0.5, screenOpen: false, inWorld: true, paused: false, containerScreen: false, guiGraphics: null };
	for (let t = 0; t < 24; t++) {
		state.tick++;
		state.frameSeq++;
		tickCtx.tick = state.tick;
		tickCtx.cancelled = false;
		step("prepareTick", () => B.prepareTick(state.tick, state));
		hook("tickStart", tickCtx);
		hook("worldTickStart", tickCtx);
		hook("playerTick", tickCtx);
		hook("worldTickEnd", tickCtx);
		hook("tickEnd", tickCtx);
		emit("tick", state, state.tick);
		try { T.stepBackgroundThreads(4); } catch (e) { errs.push("stepBackgroundThreads: " + errText(e)); }
		drainTimers(sb, 64, errs, "client");
		emit("frame", { frame: state.frameSeq, nowMs: state.frameSeq * 16, dtMs: 16, fps: 60, screen: null, inWorld: true });
		step("worldRender", () => { B.dispatchWorldRender("start", 0.5); B.dispatchWorldRender("end", 0.5); });
		step("hud", () => B.renderHudOverlay(hudCtx));
		step("hudNative", () => B.renderModHudNative(427, 240, 0.5));
	}
	step("inventoryScreen", () => {
		B.dispatchSimpleEvent("screenInit", { screen: "net.minecraft.client.gui.screens.inventory.InventoryScreen", screenName: "net.minecraft.client.gui.screens.inventory.InventoryScreen", prev: null, prevScreen: null, title: "Inventory", screenObj: B.makeScreenObj("net.minecraft.client.gui.screens.inventory.InventoryScreen", "Inventory") });
		B.renderModScreenOverlayNative("net.minecraft.client.gui.screens.inventory.InventoryScreen", 427, 240, 180, 120, 0.5, 125, 37, 176, 166, 0, "minecraft:apple", 16, 0, 0, 4, 2.4, false, true);
		B.dispatchModOverlayMouse("move", 180, 120, -1, 1, 1);
		B.dispatchModOverlayKey("char", 0, 0, 0, "a", false);
		B.renderModScreenOverlayNative("", 427, 240, 0, 0, 0.5, 0, 0, 0, 0, -1, "", 0, 0, 0, 0, 0, false, false);
	});
	step("tooltip", () => B.dispatchTooltip("minecraft:apple", ["Apple"], false));
	step("sound", () => B.dispatchSoundPlay("minecraft:entity.experience_orb.pickup", 1.0, 1.0, 10, 64, -20));
	step("chatSend", () => B.dispatchChatSendEx("hello"));
	step("chatReceive", () => (typeof B.dispatchChatReceiveEx === "function" ? B.dispatchChatReceiveEx("{\"text\":\"hello\"}", "hello", false) : B.dispatchChatReceive("hello")));
	for (const m of batchMods) {
		if (!m.isRoot) continue;
		step("configScreen", () => {
			if (typeof B.hasModConfigScreen === "function" && !B.hasModConfigScreen(m.modId)) return;
			if (B.openModConfigScreen(m.modId, m.filename)) {
				B.renderModScreenNative(427, 240, 213, 120, 0.5);
				B.dispatchModScreenMouse("down", 213, 120, 0, 0, 0);
				B.dispatchModScreenMouse("up", 213, 120, 0, 0, 0);
				B.renderModScreenNative(427, 240, 213, 120, 0.5);
				B.closeModScreenFromHost();
			}
		});
	}
	step("chunkUnload", () => B.dispatchSimpleEvent("chunkUnload", { chunkX: 0, chunkZ: 0 }));
	step("worldLeave", () => B.dispatchSimpleEvent("worldLeave", {}));
	emit("worldLeave");
	drainTimers(sb, 256, errs, "client");
}

function serverLifecycle(sb, steps) {
	const { B } = sb;
	const errs = steps.errors;
	const step = (name, fn) => {
		try { fn(); steps.ran.push(name); } catch (e) { errs.push(name + ": " + errText(e)); }
	};
	step("serverStart", () => B.dispatchServerStart({ levelName: "ParityWorld", worldName: "ParityWorld" }));
	let roots = [];
	step("commandTree", () => { roots = JSON.parse(B.getRegisteredServerCommandTreeJson() || "[]").map((n) => n && n.name).filter(Boolean); });
	step("playerJoin", () => B.dispatchServerPlayerJoin({ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001", gamemode: "survival" }));
	for (let t = 1; t <= 20; t++) {
		step("serverTick", () => B.dispatchServerTick(t));
		try { sb.T.stepBackgroundThreads(4); } catch (e) { errs.push("stepBackgroundThreads: " + errText(e)); }
		drainTimers(sb, 64, errs, "server");
	}
	const cmdResults = [];
	for (const r of roots.slice(0, 24)) {
		step("command:" + r, () => {
			const ex = B.dispatchServerCommandEx(r, JSON.stringify({ name: "HostPlayer", permissionLevel: 4, isOp: true }));
			cmdResults.push({ root: r, handled: !!(ex && ex.handled), ok: !!(ex && ex.ok), error: ex && ex.error ? String(ex.error).slice(0, 200) : "" });
		});
	}
	steps.commands = cmdResults;
	step("playerLeave", () => B.dispatchServerPlayerLeave({ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001" }));
	step("serverStop", () => B.dispatchServerStop());
	drainTimers(sb, 256, errs, "server");
}

// ---------------------------------------------------------------------------------------------
// One target = one root mod + its install plan dependencies.
// ---------------------------------------------------------------------------------------------
function modInfoFromJars(jars) {
	const root = jars[0];
	const fmj = parseJsonLenient(root.zip.read("fabric.mod.json"));
	const qmj = fmj ? null : parseJsonLenient(root.zip.read("quilt.mod.json"));
	const id = fmj ? String(fmj.id || "") : (qmj && qmj.quilt_loader ? String(qmj.quilt_loader.id || "") : "");
	const env = fmj ? String(fmj.environment || "*") : (qmj && qmj.minecraft && qmj.minecraft.environment ? String(qmj.minecraft.environment) : "*");
	const embedded = [];
	for (let i = 1; i < jars.length; i++) {
		const j = parseJsonLenient(jars[i].zip.read("fabric.mod.json"));
		if (j && j.id) embedded.push(String(j.id));
	}
	return { id, env, embedded };
}

const CLIENT_TIMEOUT_MS = 90000;
const SERVER_TIMEOUT_MS = 60000;

function summarizeReport(rep) {
	if (!rep) return null;
	return {
		ok: !!rep.ok,
		id: rep.id,
		version: rep.version,
		classesLoaded: rep.classesLoaded | 0,
		entrypointsRun: Array.isArray(rep.entrypointsRun) ? rep.entrypointsRun.length : (rep.entrypointsRun | 0),
		mixinsAttached: rep.mixinsAttached | 0,
		mixinsUnsupported: rep.mixinsUnsupported | 0,
		unsupportedTargets: (rep.unsupportedTargets || []).slice(0, 40).map(String),
		errors: (rep.errors || []).slice(0, 40).map((e) => String(e).slice(0, 400)),
		runtimeStatus: rep.runtimeStatus || "",
		runtimeReason: String(rep.runtimeReason || "").slice(0, 300),
		softStubs: (rep.softStubs || []).slice(0, 60).map(String),
		// Supertypes of the mod's own @Mixin classes that no code touches: informational, never run.
		mixinSuperStubs: (rep.mixinSuperStubs || []).slice(0, 40).map(String),
		stubMethodCalls: rep.stubMethodCalls | 0,
		stubFieldReads: rep.stubFieldReads | 0,
		stubFieldWrites: rep.stubFieldWrites | 0,
		stubStaticFields: rep.stubStaticFields | 0,
		nativeStubCalls: rep.nativeStubCalls | 0,
		topMissing: (rep.topMissing || []).slice(0, 40).map((x) => ({ sig: String(x.sig || x[0] || ""), count: (x.count || x[1] || 0) | 0 })),
		// Vanilla classes resolved from the class pack, and the ones whose static initializer failed.
		mcPackClassCount: rep.mcPackClassCount | 0,
		mcPackInitErrors: (rep.mcPackInitErrors || []).slice(0, 20).map(String),
		hookSkips: rep.hookSkips | 0,
		lastHookError: String(rep.lastHookError || "").slice(0, 300),
		skippedJij: (rep.skippedJij || []).slice(0, 20),
		needsNative3DRenderer: !!rep.needsNative3DRenderer,
	};
}

function runTarget(task) {
	const out = { slug: task.slug, title: task.title, rank: task.rank, downloads: task.downloads, items: [], client: null, server: null, content: null, fatal: "", ms: 0 };
	const t0 = performance.now();
	const batch = [];
	const allJarsByItem = [];
	for (const it of task.items) {
		const p = path.join(task.jarDir, it.sha1 + ".jar");
		const bytes = new Uint8Array(fs.readFileSync(p));
		const filename = (it.filename || it.slug + ".jar").replace(/[^A-Za-z0-9._+-]/g, "_");
		const jars = expandJar(filename, bytes, [], 0);
		const info = modInfoFromJars(jars);
		allJarsByItem.push({ it, jars, info, filename, bytes });
		batch.push({ filename, bytes, opts: { id: info.id || it.modId || "", name: it.title || "", version: it.versionNumber || "", filename } });
		out.items.push({ slug: it.slug, filename, modId: info.id || it.modId || "", isRoot: !it.isDependency, env: info.env });
	}
	const root = allJarsByItem[allJarsByItem.length - 1];
	if (!root || root.it.isDependency) throw new Error("missing root JAR at end of batch");
	const rootEnv = root.info.env;
	const batchMods = out.items.map((x) => ({ ...x }));

	// ---- client ----
	if (rootEnv !== "server") {
		const steps = { ran: [], errors: [] };
		const res = { reports: {}, registrations: [], steps, consoleErrors: [], mockGaps: [], fatal: "" };
		let sb = null;
		try {
			sb = createClientSandbox();
			runIn(sb, () => {
				const recs = sb.T.loadJarBatch(batch.map((b) => ({ filename: b.filename, bytes: b.bytes, opts: b.opts })), { side: "client" }) || [];
				res.batchRecords = recs.length;
				let regs = [];
				try { regs = JSON.parse(sb.B.drainPendingRegistrationsJson() || "[]"); } catch (e) { steps.errors.push("drainRegistrations: " + errText(e)); }
				res.registrations = regs.map((r) => ({ kind: String(r.kind || r.type || ""), id: String(r.id || "") }));
				clientLifecycle(sb, batchMods, steps);
				try {
					const more = JSON.parse(sb.B.drainPendingRegistrationsJson() || "[]");
					for (const r of more) res.registrations.push({ kind: String(r.kind || r.type || ""), id: String(r.id || ""), late: true });
				} catch (_e) {}
				for (const b of batch) res.reports[b.filename] = summarizeReport(sb.T.getModReport(b.filename));
				return 0;
			}, CLIENT_TIMEOUT_MS);
		} catch (e) {
			res.fatal = errText(e) + (e && e.stack ? " | " + String(e.stack).split("\n").slice(1, 4).join(" | ") : "");
		}
		if (sb) {
			res.consoleErrors = sb.errors.slice(0, 120).map((x) => String(x).slice(0, 400));
			res.mockGaps = Array.from(sb.gaps);
			res.hookSkipLog = sb.logs.filter((l) => /hook skipped/i.test(l)).slice(0, 40).map((x) => String(x).slice(0, 300));
			try {
				res.nullParams = typeof sb.B.getMixinNullParams === "function" ? sb.B.getMixinNullParams() : [];
			} catch (_e) {
				res.nullParams = [];
			}
		}
		out.client = res;
	}

	// ---- server (worker) ----
	if (!task.noServer && rootEnv !== "client") {
		const steps = { ran: [], errors: [] };
		const res = { reports: {}, steps, consoleErrors: [], fatal: "" };
		let sb = null;
		try {
			sb = createServerSandbox();
			runIn(sb, () => {
				sb.T.getServerRuntime({ host: sb.host });
				if (typeof sb.B.setServerHost === "function") sb.B.setServerHost(sb.host);
				const serverBatch = [];
				for (let i = 0; i < batch.length; i++) {
					if (allJarsByItem[i].info.env === "client") continue;
					serverBatch.push({ filename: batch[i].filename, bytes: batch[i].bytes, opts: batch[i].opts });
				}
				sb.T.loadJarBatch(serverBatch, { side: "server", host: sb.host });
				serverLifecycle(sb, steps);
				for (const b of serverBatch) res.reports[b.filename] = summarizeReport(sb.T.getModReport(b.filename));
				return 0;
			}, SERVER_TIMEOUT_MS);
		} catch (e) {
			res.fatal = errText(e) + (e && e.stack ? " | " + String(e.stack).split("\n").slice(1, 4).join(" | ") : "");
		}
		if (sb) res.consoleErrors = sb.errors.slice(0, 120).map((x) => String(x).slice(0, 400));
		out.server = res;
	}

	// ---- content parity (client registrations vs shipped assets) ----
	if (out.client && !out.client.fatal) {
		const rootJars = root.jars;
		const ownNs = new Set();
		for (const j of rootJars) {
			for (const k of j.zip.entries.keys()) {
				const m = /^assets\/([^/]+)\/(?:items|blockstates)\//.exec(k);
				if (m && m[1] !== "minecraft" && m[1] !== "c" && m[1] !== "fabric") ownNs.add(m[1]);
			}
		}
		const declared = declaredContent(rootJars, ownNs);
		const regItems = new Set();
		const regBlocks = new Set();
		for (const r of out.client.registrations) {
			if (r.kind === "item") regItems.add(r.id);
			else if (r.kind === "block") regBlocks.add(r.id);
		}
		const modelOnlyOf = (id) => {
			if (!declared.modelDefTexts.size) return false;
			const refs = declared.codeRefs.get(id.slice(id.indexOf(":") + 1));
			if (!refs || !refs.length) return false;
			const texts = [...declared.modelDefTexts];
			return refs.every((c) => { const cn = c.replace(/\.class$/, ""); return texts.some((t) => t.includes(cn)); });
		};
		const modelOnlyIds = [...declared.blocks].filter((x) => !regBlocks.has(x) && modelOnlyOf(x));
		const allMissingItems = [...declared.items].filter((x) => !regItems.has(x));
		const allMissingBlocks = [...declared.blocks].filter((x) => !regBlocks.has(x) && !modelOnlyOf(x));
		const totalDeclared = declared.items.size + declared.blocks.size - modelOnlyIds.length;
		const totalMissing = allMissingItems.length + allMissingBlocks.length;
		const mi = classifyMissingContent(allMissingItems, declared, totalDeclared, totalMissing);
		const mb = classifyMissingContent(allMissingBlocks, declared, totalDeclared, totalMissing);
		const missingItems = mi.real;
		const missingBlocks = mb.real;
		const orphanIds = [...new Set(mi.orphan.concat(mb.orphan))];
		const compatIds = [...new Set(mi.compat.concat(mb.compat))];
		const view = new AssetView(allJarsByItem.flatMap((x) => x.jars));
		const brokenAssets = [];
		for (const id of regItems) {
			const [ns, p] = idParts(id);
			if (!ownNs.has(ns)) continue;
			const def = view.json(`assets/${ns}/items/${p}.json`);
			const models = [];
			if (def) view.collectItemModels(def.model || def, models, 0);
			else if (view.has(`assets/${ns}/models/item/${p}.json`)) models.push(`${ns}:item/${p}`);
			else { brokenAssets.push(`item ${id}: no items/ definition or item model`); continue; }
			const missing = new Set();
			for (const m of models) view.missingTexturesForModel(m, new Set(), missing, 0);
			if (missing.size) brokenAssets.push(`item ${id}: ${[...missing].slice(0, 4).join(", ")}`);
		}
		for (const id of regBlocks) {
			const [ns, p] = idParts(id);
			if (!ownNs.has(ns)) continue;
			const bs = view.json(`assets/${ns}/blockstates/${p}.json`);
			if (!bs) { brokenAssets.push(`block ${id}: no blockstate`); continue; }
			const models = [];
			view.collectBlockstateModels(bs, models);
			const missing = new Set();
			for (const m of models) view.missingTexturesForModel(m, new Set(), missing, 0);
			if (missing.size) brokenAssets.push(`block ${id}: ${[...missing].slice(0, 4).join(", ")}`);
		}
		out.content = {
			namespaces: [...ownNs],
			declaredItems: declared.items.size, declaredBlocks: declared.blocks.size,
			registeredItems: regItems.size, registeredBlocks: regBlocks.size,
			missingItems: missingItems.slice(0, 60), missingItemCount: missingItems.length,
			missingBlocks: missingBlocks.slice(0, 60), missingBlockCount: missingBlocks.length,
			brokenAssets: brokenAssets.slice(0, 60), brokenAssetCount: brokenAssets.length,
			orphanIds: orphanIds.slice(0, 30), orphanCount: orphanIds.length,
			compatOnlyIds: compatIds.slice(0, 30), compatOnlyCount: compatIds.length,
			modelOnlyIds: modelOnlyIds.slice(0, 30), modelOnlyCount: modelOnlyIds.length,
		};
	}
	out.ms = Math.round(performance.now() - t0);
	return out;
}

// ---------------------------------------------------------------------------------------------
// Verdicts. Each problem is attributed to the mod whose code produced it.
// ---------------------------------------------------------------------------------------------
const IGNORABLE_CONSOLE = [
	/version check/i, /update check/i, /checking (for )?(updates|versions)/i, /offline sandbox/i,
	/Unimplemented native method: .*(Thread\.(yield|onSpinWait))/,
];

function isCounter(value) {
	return Number.isSafeInteger(value) && value >= 0;
}

export function verdictFor(r, noServer = false) {
	const problems = [];
	const notes = [];
	if (r?.fatal) problems.push("FATAL: " + r.fatal);
	const rootItem = Array.isArray(r?.items) && r.items.at(-1);
	if (!rootItem?.filename || rootItem.isRoot === false) {
		problems.push("missing root item");
		return { pass: false, problems, notes, harnessGaps: [] };
	}
	const rootFile = rootItem.filename;
	const required = { client: rootItem.env !== "server", server: !noServer && rootItem.env !== "client" };
	if (!required.client && !required.server) problems.push("no applicable side was tested");
	for (const [side, needed] of Object.entries(required)) {
		const s = r[side];
		if (!s) {
			if (needed) problems.push(side + ": missing required side");
			continue;
		}
		if (s.fatal) { problems.push(`${side} FATAL: ${s.fatal}`); continue; }
		if (!Object.hasOwn(s.reports || {}, rootFile) || !s.reports[rootFile]) {
			problems.push(side + ": no report for " + rootFile);
		}
		if (!Array.isArray(s.steps?.errors)) {
			problems.push(side + ": missing lifecycle results");
			continue;
		}
		for (const e of s.steps.errors) problems.push(`${side} lifecycle: ${e}`);
		for (const [fn, rep] of Object.entries(s.reports || {})) {
			if (!rep) continue;
			if (![rep.errors, rep.softStubs, rep.topMissing, rep.mcPackInitErrors, rep.unsupportedTargets].every(Array.isArray)
				|| ![rep.mixinsUnsupported, rep.stubMethodCalls, rep.stubStaticFields, rep.nativeStubCalls,
					rep.stubFieldReads, rep.stubFieldWrites, rep.hookSkips].every(isCounter)) {
				problems.push(side + ": incomplete report for " + fn);
				continue;
			}
			const who = fn === rootFile ? "" : ` [dep ${fn}]`;
			if (!rep.ok) problems.push(`${side}${who} load failed: ${rep.errors[0] || rep.runtimeReason}`);
			for (const e of rep.errors) problems.push(`${side}${who} error: ${e}`);
			if (rep.mixinsUnsupported > 0) problems.push(`${side}${who} unsupported mixins (${rep.mixinsUnsupported}): ${rep.unsupportedTargets.slice(0, 6).join(", ")}`);
			if (rep.softStubs.length) problems.push(`${side}${who} stubbed classes: ${rep.softStubs.slice(0, 8).join(", ")}`);
			const calls = rep.stubMethodCalls + rep.stubStaticFields + rep.nativeStubCalls + rep.stubFieldReads + rep.stubFieldWrites;
			if (calls > 0) problems.push(`${side}${who} stubbed calls (${calls}): ${rep.topMissing.slice(0, 6).map((x) => x.sig).join(", ")}`);
			if (rep.hookSkips > 0) problems.push(`${side}${who} hook skips (${rep.hookSkips}): ${rep.lastHookError}`);
			if (rep.mcPackInitErrors.length) problems.push(`${side}${who} vanilla class init failed (${rep.mcPackInitErrors.length}): ${rep.mcPackInitErrors.slice(0, 6).join(", ")}`);
			if (rep.needsNative3DRenderer) problems.push(`${side}${who} needs native 3D renderer`);
		}
		for (const line of s.consoleErrors || []) {
			if (IGNORABLE_CONSOLE.some((re) => re.test(line))) continue;
			problems.push(`${side} console: ${line}`);
		}
		if (side === "server" && Array.isArray(s.steps.commands)) {
			for (const c of s.steps.commands) if (!c.handled) problems.push(`server command /${c.root} not handled ${c.error}`);
		}
	}
	if (r.content && ![r.content.missingItemCount, r.content.missingBlockCount, r.content.brokenAssetCount,
		r.content.modelOnlyCount, r.content.orphanCount, r.content.compatOnlyCount].every(isCounter)) {
		problems.push("content: incomplete report");
	} else if (r.content) {
		if (r.content.missingItemCount) problems.push(`content: ${r.content.missingItemCount} declared item(s) never registered: ${r.content.missingItems.slice(0, 8).join(", ")}`);
		if (r.content.missingBlockCount) problems.push(`content: ${r.content.missingBlockCount} declared block(s) never registered: ${r.content.missingBlocks.slice(0, 8).join(", ")}`);
		// Static check of the jars' own model files: a texture missing here is missing on Java too, so it
		// is reported as information about the mod and never fails the runtime verdict.
		if (r.content.brokenAssetCount) notes.push(`assets (mod's own files): ${r.content.brokenAssetCount} registration(s) with unresolved models/textures: ${r.content.brokenAssets.slice(0, 4).join(" ; ")}`);
		if (r.content.modelOnlyCount) notes.push(`content: ${r.content.modelOnlyCount} blockstate(s) fed to the model loader through BlockStateDefinitions, not the registry: ${r.content.modelOnlyIds.slice(0, 6).join(", ")}`);
		if (r.content.orphanCount) notes.push(`content: ${r.content.orphanCount} asset id(s) the mod's code never names (left-over assets): ${r.content.orphanIds.slice(0, 6).join(", ")}`);
		if (r.content.compatOnlyCount) notes.push(`content: ${r.content.compatOnlyCount} id(s) registered only by compat code for absent mods: ${r.content.compatOnlyIds.slice(0, 6).join(", ")}`);
	}
	const gaps = r.client && r.client.mockGaps && r.client.mockGaps.length ? r.client.mockGaps : [];
	return { pass: problems.length === 0, problems, notes, harnessGaps: gaps };
}

// ---------------------------------------------------------------------------------------------
// Main / worker plumbing.
// ---------------------------------------------------------------------------------------------
function argValue(name, def) {
	const i = process.argv.indexOf(name);
	if (i < 0) return def;
	const value = process.argv[i + 1];
	if (!value || value.startsWith("--")) throw new Error("Missing value for " + name);
	return value;
}

// Include actual bytes, not just the corpus's claimed hashes. Shared dependencies
// are read once per run, even when hundreds of targets use them.
function fingerprintForRun(noServer, watchdogMs, jarDir) {
	const sha = bytes => createHash("sha256").update(bytes).digest("hex");
	const digest = file => fs.existsSync(file) ? sha(fs.readFileSync(file)) : null;
	const runtime = {
		harness: digest(fileURLToPath(import.meta.url)),
		scripts: ["translator", "bridge"].map(name => digest(path.join(WASM_GC, "minecraft-web-jvm-" + name + ".js"))),
		vault: digest(path.join(WASM_GC, "minecraft-web-auth-vault.js")),
		classPack: process.env.MC_PACK === "0" ? "disabled" : digest(MC_PACK_PATH),
		vanilla: digest(VANILLA_JAR),
		vanillaFiles: process.env.MOD_HARNESS_VANILLA_FILES !== "0",
		node: process.version, noServer, watchdogMs,
	};
	const jars = new Map();
	return target => {
		const items = target.items.map(item => {
			if (!jars.has(item.sha1)) jars.set(item.sha1, digest(path.join(jarDir, item.sha1 + ".jar")));
			return [item, jars.get(item.sha1)];
		});
		return sha(JSON.stringify({ runtime, slug: target.slug, items }));
	};
}

// Imported by other selfchecks for the same sandboxes: only run as a program when started directly.
const IS_ENTRY = !!process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
export { createClientSandbox, createServerSandbox, runIn, drainTimers, errText, clientLifecycle, serverLifecycle, summarizeReport };

if (!isMainThread) {
	parentPort.on("message", (task) => {
		if (task === "exit") { process.exit(0); }
		let res;
		try {
			res = runTarget(task);
		} catch (e) {
			res = { slug: task.slug, title: task.title, rank: task.rank, items: [], fatal: "harness: " + errText(e) + " " + (e && e.stack ? e.stack.split("\n").slice(1, 3).join(" | ") : "") };
		}
		parentPort.postMessage(res);
	});
} else if (!IS_ENTRY) {
	// library use
} else if (process.argv.includes("--harness-host")) {
	// Crash boundary: one child process per worker slot. A V8 fatal error inside the worker (a single
	// allocation too large to satisfy aborts the whole process, not just the worker) only takes this
	// host down; the orchestrator records the target as crashed and starts a fresh host.
	const w = new Worker(fileURLToPath(import.meta.url), { workerData: {}, resourceLimits: { maxOldGenerationSizeMb: 4096 } });
	let crashMsg = null;
	process.on("message", (task) => { w.postMessage(task); });
	process.on("disconnect", () => { w.postMessage("exit"); });
	w.on("message", (res) => { if (process.connected) process.send(res); });
	w.on("error", (e) => { crashMsg = "worker crashed: " + errText(e); });
	w.on("exit", () => {
		if (crashMsg && process.connected) process.send({ __crash: crashMsg }, () => process.exit(0));
		else process.exit(0);
	});
} else {
	const corpusDir = path.resolve(REPO, argValue("--corpus", "build/mod-corpus"));
	const outDir = path.resolve(REPO, argValue("--out", "build/mod-parity"));
	const only = argValue("--only", "");
	const limit = Number(argValue("--limit", "0"));
	const workers = Math.max(1, Number(argValue("--workers", String(Math.max(1, Math.min(12, os.cpus().length - 2))))));
	const minPass = Number(argValue("--min-pass", "0"));
	const WATCHDOG_MS = Number(argValue("--watchdog-ms", "420000"));
	if (!Number.isSafeInteger(workers) || !Number.isSafeInteger(limit) || limit < 0 ||
		!Number.isFinite(minPass) || minPass < 0 || minPass > 1 ||
		!Number.isSafeInteger(WATCHDOG_MS) || WATCHDOG_MS < 1 || WATCHDOG_MS > 2147483647) {
		throw new Error("Invalid worker count, limit, minimum pass rate or watchdog timeout");
	}
	const noServer = process.argv.includes("--no-server");
	const verbose = process.argv.includes("--verbose");
	const corpus = JSON.parse(fs.readFileSync(path.resolve(REPO, argValue("--corpus-json", path.join(corpusDir, "corpus.json"))), "utf8"));
	let targets = Object.values(corpus.targets).filter((t) => t && Array.isArray(t.items) && t.items.length > 0);
	const runnableSlugs = new Set(targets.map(t => t.slug));
	targets.sort((a, b) => a.rank - b.rank);
	if (only) {
		const want = new Set(only.split(",").map((s) => s.trim()).filter(Boolean));
		targets = targets.filter((t) => want.has(t.slug));
		for (const t of targets) want.delete(t.slug);
		if (want.size) throw new Error("No runnable target for " + [...want].join(", "));
	}
	if (limit > 0) targets = targets.slice(0, limit);
	if (!targets.length) throw new Error("No runnable parity targets selected");
	const skippedNoBuild = Object.values(corpus.targets).filter((t) => t && (!t.items || !t.items.length)).map((t) => ({ slug: t.slug, error: t.error || "" }));
	fs.mkdirSync(outDir, { recursive: true });
	console.log(`mod parity harness: ${targets.length} target(s), ${workers} worker(s)`);

	const results = [];
	// Every finished target is appended to results.jsonl at once, so nothing is lost if the run is cut
	// short; --resume skips the targets already recorded there.
	const jsonlPath = path.join(outDir, "results.jsonl");
	const jarDir = path.join(corpusDir, "jars");
	const fingerprint = fingerprintForRun(noServer, WATCHDOG_MS, jarDir);
	const selected = new Map(targets.map(t => [t.slug, { ...t, jarDir, noServer, fingerprint: fingerprint(t) }]));
	if (selected.size !== targets.length) throw new Error("Duplicate parity target slug");
	const done = new Map();
	const unselected = new Map();
	if (process.argv.includes("--resume") && fs.existsSync(jsonlPath)) {
		for (const line of fs.readFileSync(jsonlPath, "utf8").split("\n")) {
			if (!line.trim()) continue;
			let r;
			try { r = JSON.parse(line); } catch (_e) { continue; } // torn last line
			const task = selected.get(r?.slug);
			if (!task) {
				// Defer fingerprint checks until this target is selected, without reading its JARs now.
				if (runnableSlugs.has(r?.slug) && r.fingerprint) unselected.set(r.slug, r);
				continue;
			}
			if (r.fingerprint !== task.fingerprint) continue;
			// Never trust a cached pass bit. Check the recorded evidence again.
			done.set(task.slug, { ...r, title: task.title, rank: task.rank, downloads: task.downloads,
				verdict: verdictFor(r, noServer) });
		}
		results.push(...done.values());
		console.log(`resuming: ${done.size} target(s) already recorded`);
	}
	// Compact stale, duplicate and torn records before appending this run.
	const tempPath = jsonlPath + "." + process.pid + ".tmp";
	fs.writeFileSync(tempPath, [...unselected.values(), ...results].map(r => JSON.stringify(r) + "\n").join(""));
	fs.renameSync(tempPath, jsonlPath);
	const record = (res) => {
		res.fingerprint = selected.get(res.slug).fingerprint;
		res.verdict = verdictFor(res, noServer);
		results.push(res);
		fs.appendFileSync(jsonlPath, JSON.stringify(res) + "\n");
	};
	const queue = [...selected.values()].filter(t => !done.has(t.slug));
	const total = queue.length + done.size;
	let finished = done.size;
	// A target that outlives both sandbox timeouts by this much is stuck outside the vm (or the host
	// died silently); the host is killed and the target recorded as hung.
	const workerCount = Math.min(workers, queue.length);
	await new Promise((resolve) => {
		let live = 0;
		const spawn = () => {
			const host = fork(fileURLToPath(import.meta.url), ["--harness-host"], { stdio: ["ignore", "inherit", "inherit", "ipc"], serialization: "advanced" });
			live++;
			let current = null;
			let watchdog = null;
			const crashed = (why) => {
				if (!current) return;
				const t = current;
				current = null;
				if (watchdog) { clearTimeout(watchdog); watchdog = null; }
				record({ slug: t.slug, title: t.title, rank: t.rank, items: [], fatal: why });
				finished++;
				console.log(`[${String(finished).padStart(3)}/${total}] FAIL ${t.slug} :: ${why}`);
			};
			const next = () => {
				current = queue.shift();
				if (!current) { host.disconnect(); return; }
				host.send(current);
				const slug = current.slug;
				watchdog = setTimeout(() => {
					if (current && current.slug === slug) { crashed(`harness watchdog: no result after ${WATCHDOG_MS}ms`); host.kill(); }
				}, WATCHDOG_MS);
			};
			host.on("message", (res) => {
				if (watchdog) { clearTimeout(watchdog); watchdog = null; }
				if (res && res.__crash) { crashed(res.__crash); return; }
				if (!current || current.slug !== res?.slug) throw new Error("Unexpected parity worker result");
				current = null;
				record(res);
				const v = res.verdict;
				finished++;
				const tag = v.pass ? "PASS" : "FAIL";
				console.log(`[${String(finished).padStart(3)}/${total}] ${tag} ${res.slug} (${res.ms}ms)${v.pass ? "" : " :: " + v.problems[0].slice(0, 200)}`);
				if (verbose && !v.pass) for (const p of v.problems.slice(1, 12)) console.log("        " + p.slice(0, 240));
				next();
			});
			host.on("exit", (code, signal) => {
				crashed(`harness host died (exit ${code}${signal ? ", " + signal : ""}): V8 fatal error in the mod's sandbox`);
				live--;
				if (queue.length) spawn();
				else if (live === 0) resolve();
			});
			next();
		};
		for (let i = 0; i < workerCount; i++) spawn();
		if (!queue.length && live === 0) resolve();
	});

	if (results.length !== selected.size) throw new Error("Incomplete parity run");
	results.sort((a, b) => (a.rank || 0) - (b.rank || 0));
	const passed = results.filter((r) => r.verdict.pass);
	const failed = results.filter((r) => !r.verdict.pass);

	// Rank the root causes across the corpus: stubbed signatures, errors, missing content.
	const sigCount = new Map();
	const bump = (k, slug) => { if (!sigCount.has(k)) sigCount.set(k, new Set()); sigCount.get(k).add(slug); };
	for (const r of failed) {
		for (const p of r.verdict.problems) {
			const norm = p.replace(/\(\d+\)/g, "(n)").replace(/\[dep [^\]]+\]/, "[dep]").slice(0, 220);
			bump(norm, r.slug);
		}
		for (const side of [r.client, r.server]) {
			if (!side || !side.reports) continue;
			for (const rep of Object.values(side.reports)) {
				if (!rep) continue;
				for (const m of rep.topMissing || []) bump("MISSING " + m.sig, r.slug);
				for (const s of rep.softStubs || []) bump("STUBCLASS " + s, r.slug);
			}
		}
	}
	const ranked = [...sigCount.entries()].map(([k, v]) => ({ key: k, count: v.size, mods: [...v].slice(0, 12) })).sort((a, b) => b.count - a.count);
	const gapCount = new Map();
	for (const r of results) for (const g of (r.verdict.harnessGaps || [])) gapCount.set(g, (gapCount.get(g) || 0) + 1);

	const report = {
		generated: new Date().toISOString(),
		targets: results.length, passed: passed.length, failed: failed.length,
		passRate: results.length ? passed.length / results.length : 0,
		corpusSkipped: skippedNoBuild,
		rankedProblems: ranked.slice(0, 400),
		harnessGaps: [...gapCount.entries()].sort((a, b) => b[1] - a[1]),
		results,
	};
	fs.writeFileSync(path.join(outDir, "report.json"), JSON.stringify(report, null, 1));
	const md = [];
	md.push(`# Mod parity report`, ``, `${report.generated}: ${passed.length}/${results.length} targets pass (${(report.passRate * 100).toFixed(1)}%).`, ``);
	md.push(`## Most common problems`, ``);
	for (const x of ranked.slice(0, 80)) md.push(`- (${x.count}) ${x.key} — ${x.mods.join(", ")}`);
	md.push(``, `## Failing targets`, ``);
	for (const r of failed) {
		md.push(`### ${r.rank}. ${r.slug}`);
		for (const p of r.verdict.problems.slice(0, 20)) md.push(`- ${p.replace(/\n/g, " ").slice(0, 400)}`);
		md.push(``);
	}
	if (gapCount.size) {
		md.push(`## Harness gaps (EaglerMods members the mock lacks)`, ``);
		for (const [g, n] of report.harnessGaps) md.push(`- ${g} (${n})`);
	}
	fs.writeFileSync(path.join(outDir, "report.md"), md.join("\n"));
	console.log(`\nMOD_PARITY: ${passed.length}/${results.length} pass (${(report.passRate * 100).toFixed(1)}%)`);
	console.log(`top problems:`);
	for (const x of ranked.slice(0, 25)) console.log(`  (${x.count}) ${x.key.slice(0, 200)}`);
	if (gapCount.size) console.log(`harness gaps: ${[...gapCount.keys()].join(", ")}`);
	console.log(`report: ${path.join(outDir, "report.md")}`);
	if (minPass > 0 && report.passRate < minPass) process.exit(1);
}
