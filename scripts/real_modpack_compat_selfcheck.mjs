#!/usr/bin/env node
/**
 * Real-World Fabric Mod JAR Torture & Compatibility Suite.
 *
 * Downloads 20 real top Modrinth Fabric (26.3 / 26.x / 1.21.x) mod JARs into
 * build/test-mods-cache/ (cached across runs), loads each through:
 *   - target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js
 *   - target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js
 * executes entrypoints, Mixin attachment, client ticks, HUD frames, and world join/leave,
 * then runs a combined multi-mod pack stress load + atomic batch unload.
 *
 * Usage:
 *   node scripts/real_modpack_compat_selfcheck.mjs              # run full 20-mod diagnostic & report
 *   node scripts/real_modpack_compat_selfcheck.mjs --offline    # use only cached JARs in build/test-mods-cache/
 *   node scripts/real_modpack_compat_selfcheck.mjs --strict     # fail if fatal runtime crashes or <85% clean loads
 */

import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, "..");
const WASM_GC = path.join(REPO, "target_teavm_263", "wasm-gc");
const TRANSLATOR_JS = path.join(WASM_GC, "minecraft-web-jvm-translator.js");
const BRIDGE_JS = path.join(WASM_GC, "minecraft-web-jvm-bridge.js");
const AUTH_VAULT_JS = path.join(WASM_GC, "minecraft-web-auth-vault.js");
const CACHE_DIR = path.join(REPO, "build", "test-mods-cache");
const MANIFEST_CACHE = path.join(CACHE_DIR, "manifest.json");

const args = new Set(process.argv.slice(2));
const OFFLINE = args.has("--offline");
const STRICT = args.has("--strict");

const TARGET_SLUGS = [
	// Core 40 (Pass 1 & 2)
	"fabric-api",
	"fabric-language-kotlin",
	"modmenu",
	"cloth-config",
	"yacl",
	"architectury-api",
	"owo-lib",
	"balm",
	"puzzles-lib",
	"appleskin",
	"zoomify",
	"entityculling",
	"ferrite-core",
	"lithium",
	"jade",
	"xaeros-minimap",
	"xaeros-world-map",
	"sodium",
	"sodium-extra",
	"reeses-sodium-options",
	"iris",
	"immediatelyfast",
	"moreculling",
	"continuity",
	"dynamic-fps",
	"betterf3",
	"shulkerboxtooltip",
	"collective",
	"midnightlib",
	"rei",
	"emi",
	"waystones",
	"controlify",
	"chat-heads",
	"entity-model-features",
	"entitytexturefeatures",
	"lambdynamiclights",
	"visuality",
	"spark",
	"lithostitched",
	// Pass 3 Expansion: +28 real gameplay / server-side / content / minimap / perf / library mods
	"trinkets",
	"cardinal-components-api",
	"forge-config-api-port",
	"travelersbackpack",
	"farmers-delight-refabricated",
	"terrablender",
	"biomes-o-plenty",
	"wthit",
	"journeymap",
	"modernfix",
	"c2me-fabric",
	"krypton",
	"carpet",
	"servercore",
	"fabric-permissions-api",
	"placeholder-api",
	"polymer",
	"geckolib",
	"accessories",
	"jei",
	"carry-on",
	"fallingtree",
	"natures-compass",
	"chunky",
	"malilib",
	"litematica",
	"sound-physics-remastered",
	"simple-voice-chat",
];

const SERVER_TEST_SLUGS = new Set([
	"fabric-api",
	"balm",
	"collective",
	"cardinal-components-api",
	"forge-config-api-port",
	"fabric-permissions-api",
	"placeholder-api",
	"polymer",
	"lithium",
	"ferrite-core",
	"krypton",
	"carpet",
	"servercore",
	"chunky",
	"c2me-fabric",
	"modernfix",
	"spark",
	"lithostitched",
	"waystones",
	"travelersbackpack",
	"farmers-delight-refabricated",
	"terrablender",
	"biomes-o-plenty",
	"geckolib",
	"trinkets",
	"accessories",
	"carry-on",
	"fallingtree",
	"natures-compass",
	"simple-voice-chat",
]);

fs.mkdirSync(CACHE_DIR, { recursive: true });

function pickBestFabricVersion(versions) {
	if (!Array.isArray(versions) || !versions.length) return null;
	const hasJar = (v) =>
		Array.isArray(v.files) &&
		v.files.some((f) => f && f.url && String(f.filename || "").toLowerCase().endsWith(".jar"));
	const valid = versions.filter(hasJar);
	if (!valid.length) return null;
	const score = (v) => {
		const gvs = Array.isArray(v.game_versions) ? v.game_versions : [];
		let s = 0;
		if (gvs.some((g) => /^26\.3(\.|$|-)/.test(g))) s += 1000;
		else if (gvs.some((g) => /^26\./.test(g))) s += 700;
		else if (gvs.some((g) => /^1\.21\.(4|5|6|7|8|9|10|11)/.test(g))) s += 400;
		else if (gvs.some((g) => /^1\.21/.test(g))) s += 200;
		if (v.version_type === "release") s += 50;
		else if (v.version_type === "beta") s += 20;
		return s;
	};
	valid.sort((a, b) => score(b) - score(a));
	return valid[0];
}

async function fetchOrLoadMods() {
	let cached = {};
	if (fs.existsSync(MANIFEST_CACHE)) {
		try {
			cached = JSON.parse(fs.readFileSync(MANIFEST_CACHE, "utf8"));
		} catch (e) {}
	}
	const mods = [];
	const headers = {
		"User-Agent": "chiikabu/minecraft-web/26.3 (verifier-real-mod-torture)",
		Accept: "application/json",
	};

	for (const slug of TARGET_SLUGS) {
		const rec = cached[slug];
		if (rec && rec.localFile && fs.existsSync(path.join(CACHE_DIR, rec.localFile))) {
			mods.push({
				slug,
				filename: rec.localFile,
				versionNumber: rec.versionNumber,
				gameVersions: rec.gameVersions || [],
				bytes: new Uint8Array(fs.readFileSync(path.join(CACHE_DIR, rec.localFile))),
			});
			continue;
		}
		if (OFFLINE) {
			console.log(`  [SKIP] ${slug} (not cached and --offline set)`);
			continue;
		}
		try {
			const vUrl = `https://api.modrinth.com/v2/project/${encodeURIComponent(slug)}/version?loaders=${encodeURIComponent('["fabric"]')}&include_changelog=false`;
			const resp = await fetch(vUrl, { headers });
			if (!resp.ok) {
				console.log(`  [SKIP] ${slug}: Modrinth HTTP ${resp.status}`);
				continue;
			}
			const versions = await resp.json();
			const best = pickBestFabricVersion(versions);
			if (!best) {
				console.log(`  [SKIP] ${slug}: no Fabric JAR version found`);
				continue;
			}
			const fileObj = best.files.find((f) => f.primary && /\.jar$/i.test(f.filename)) || best.files.find((f) => /\.jar$/i.test(f.filename));
			const dlResp = await fetch(fileObj.url, { headers: { "User-Agent": headers["User-Agent"] } });
			if (!dlResp.ok) {
				console.log(`  [SKIP] ${slug}: CDN download HTTP ${dlResp.status}`);
				continue;
			}
			const buf = Buffer.from(await dlResp.arrayBuffer());
			const safeFile = `${slug}__${path.basename(fileObj.filename).replace(/[^a-zA-Z0-9._+-]/g, "_")}`;
			fs.writeFileSync(path.join(CACHE_DIR, safeFile), buf);
			cached[slug] = {
				localFile: safeFile,
				origFilename: fileObj.filename,
				versionNumber: best.version_number,
				gameVersions: best.game_versions || [],
				size: buf.length,
			};
			mods.push({
				slug,
				filename: safeFile,
				versionNumber: best.version_number,
				gameVersions: best.game_versions || [],
				bytes: new Uint8Array(buf),
			});
			console.log(`  [DL] ${slug} -> ${fileObj.filename} (${(buf.length / 1024).toFixed(1)} KB, mc=${(best.game_versions || []).slice(-2).join(",")})`);
		} catch (err) {
			console.log(`  [SKIP] ${slug}: fetch failed: ${err.message}`);
		}
	}
	try {
		fs.writeFileSync(MANIFEST_CACHE, JSON.stringify(cached, null, 2));
	} catch (e) {}
	return mods;
}

function createHostSandbox(translatorSrc, bridgeSrc, vaultSrc) {
	const logs = [];
	const errors = [];
	const tickHandlers = [];
	const frameHandlers = [];
	const worldJoinHandlers = [];
	const worldLeaveHandlers = [];
	const drawnTexts = [];

	function makeCanvas(id) {
		const self = {
			id: id || "",
			width: 854,
			height: 480,
			clientWidth: 854,
			clientHeight: 480,
			style: {},
			getBoundingClientRect: () => ({ left: 0, top: 0, width: 854, height: 480 }),
			addEventListener: () => {},
			removeEventListener: () => {},
		};
		const ctx2d = {
			canvas: self,
			fillStyle: "#fff",
			strokeStyle: "#fff",
			globalAlpha: 1,
			font: "10px monospace",
			textBaseline: "top",
			imageSmoothingEnabled: false,
			save() {},
			restore() {},
			scale() {},
			translate() {},
			rotate() {},
			transform() {},
			setTransform() {},
			beginPath() {},
			closePath() {},
			moveTo() {},
			lineTo() {},
			rect() {},
			clip() {},
			fill() {},
			stroke() {},
			clearRect() {},
			fillRect() {},
			strokeRect() {},
			fillText(t) { drawnTexts.push(String(t)); },
			measureText(t) { return { width: String(t).length * 6 }; },
			createLinearGradient() { return { addColorStop() {} }; },
			createImageData(w, h) { return { width: w | 0, height: h | 0, data: new Uint8ClampedArray(Math.max(1, (w | 0) * (h | 0) * 4)) }; },
			putImageData() {},
			drawImage() {},
		};
		self.getContext = () => ctx2d;
		return self;
	}

	const domById = { game_frame: makeCanvas("game_frame") };
	const mockState = {
		frameSeq: 1,
		inWorld: true,
		windowFocused: true,
		tick: 1,
		fov: 70,
		gamma: 0.5,
		renderDistance: 8,
		fps: 60,
		player: {
			name: "TortureTester",
			uuid: "00000000-0000-4000-8000-000000000001",
			x: 10.5,
			y: 65.0,
			z: -20.25,
			vx: 0,
			vy: 0,
			vz: 0,
			yaw: 45,
			pitch: 0,
			health: 18.0,
			maxHealth: 20.0,
			food: 16,
			saturation: 5.0,
			armor: 4,
			onGround: true,
			sprinting: false,
			crouching: false,
		},
		world: {
			dimension: "minecraft:overworld",
			gameTime: 2400,
			clockTime: 6000,
			raining: false,
			thundering: false,
		},
	};

	const ctxObj = {
		console: {
			log: (...a) => logs.push(a.join(" ")),
			info: (...a) => logs.push(a.join(" ")),
			warn: (...a) => logs.push("WARN: " + a.join(" ")),
			error: (...a) => {
				const line = a.join(" ");
				logs.push("ERR: " + line);
				errors.push(line);
			},
			debug: () => {},
		},
		performance: { now: () => performance.now() },
		setTimeout: (fn) => 1,
		clearTimeout: () => {},
		setInterval: () => 1,
		clearInterval: () => {},
		requestAnimationFrame: () => 1,
		cancelAnimationFrame: () => {},
		TextEncoder,
		TextDecoder,
		URL,
		URLSearchParams,
		Uint8Array,
		Int8Array,
		Uint8ClampedArray,
		Uint16Array,
		Int16Array,
		Uint32Array,
		Int32Array,
		Float32Array,
		Float64Array,
		BigInt64Array,
		BigUint64Array,
		ArrayBuffer,
		DataView,
		Promise,
		Map,
		Set,
		WeakMap,
		WeakSet,
		Date,
		Math,
		JSON,
		Error,
		TypeError,
		RangeError,
		RegExp,
		Number,
		String,
		Boolean,
		Array,
		Object,
		Symbol,
		Reflect,
		Proxy,
		BigInt,
		parseInt,
		parseFloat,
		isNaN,
		isFinite,
		encodeURIComponent,
		decodeURIComponent,
		crypto: globalThis.crypto,
		atob: (s) => Buffer.from(s, "base64").toString("binary"),
		btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		devicePixelRatio: 1,
		innerWidth: 854,
		innerHeight: 480,
		addEventListener: () => {},
		removeEventListener: () => {},
		navigator: { userAgent: "Mozilla/5.0 (Windows NT 10.0)", hardwareConcurrency: 8, deviceMemory: 8 },
		location: { href: "https://localhost:8000/", protocol: "https:", hostname: "localhost" },
		localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {}, clear: () => {}, length: 0 },
		sessionStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {}, clear: () => {}, length: 0 },
		document: {
			body: {
				appendChild(el) { if (el && el.id) domById[el.id] = el; return el; },
				removeChild(el) { if (el && el.id) delete domById[el.id]; },
				contains(el) { return !!(el && el.id && domById[el.id] === el); },
			},
			getElementById: (id) => domById[id] || null,
			createElement: () => makeCanvas(""),
			addEventListener: () => {},
		},
		EaglerMods: {
			getState: () => mockState,
			onTick: (fn) => tickHandlers.push(fn),
			onFrame: (fn) => frameHandlers.push(fn),
			onWorldJoin: (fn) => worldJoinHandlers.push(fn),
			onWorldLeave: (fn) => worldLeaveHandlers.push(fn),
			onChat: () => {},
			onKey: () => {},
			onChunkLoad: () => {},
			onChunkUnload: () => {},
			setFov: (v) => { mockState.fov = v; },
			setGamma: (v) => { mockState.gamma = v; },
			getWorldMeta: () => ({ inWorld: true, isSingleplayer: true, levelName: "TortureWorld", dimension: "minecraft:overworld", minY: -64, height: 384, maxY: 319, seaLevel: 63 }),
			getHitResult: () => ({ type: "BLOCK", x: 11.5, y: 65, z: -20.5, blockX: 11, blockY: 64, blockZ: -21, face: "UP", blockId: "minecraft:stone", stateId: 1 }),
			getActiveEffects: () => [],
			getInventorySlots: () => ({ selectedSlot: 0, carried: null, menuSlots: [], items: [{ slot: 0, id: "minecraft:cooked_beef", count: 16, maxStack: 64, food: true, nutrition: 8, saturation: 0.8, name: "Steak" }] }),
			getNearbyEntities: () => [],
			getPlayerList: () => [{ uuid: mockState.player.uuid, name: "TortureTester", displayName: "TortureTester", latency: 10, gameMode: "survival", team: "", listed: true }],
			getScoreboard: () => ({ objective: "", title: "", scores: [] }),
			get3DCameraMatrices: () => ({ x: 10.5, y: 66.62, z: -20.25, yaw: 45, pitch: 0, partialTicks: 0.5, depthFar: 512, viewRotMat: new Float32Array(16), projMat: new Float32Array(16), viewportW: 854, viewportH: 480 }),
			submit3DQuads: () => true,
			submit3DTriangles: () => true,
			submit3DLines: () => true,
			playSound: () => true,
			spawnParticle: () => true,
			getRegisteredItemIds: () => "minecraft:stone,minecraft:dirt,minecraft:oak_planks,minecraft:apple,minecraft:cooked_beef,minecraft:diamond,minecraft:diamond_sword,minecraft:diamond_helmet,minecraft:crafting_table,minecraft:furnace,minecraft:firework_star,minecraft:firework_rocket,minecraft:potion,minecraft:enchanted_book,minecraft:water_bucket,minecraft:lava_bucket",
			getFoodProperties: (id) => id === "minecraft:apple" ? { nutrition: 4, saturation: 2.4, canAlwaysEat: false } : (id === "minecraft:cooked_beef" ? { nutrition: 8, saturation: 12.8, canAlwaysEat: false } : null),
			getInventory: () => {
				const arr = new Array(41).fill(null);
				arr[0] = { id: "minecraft:apple", count: 16, damage: 0, maxDamage: 0, enchanted: false, food: { nutrition: 4, saturation: 2.4, canAlwaysEat: false }, consumable: true };
				arr[39] = { id: "minecraft:diamond_helmet", count: 1, damage: 20, maxDamage: 363, enchanted: false, food: null, consumable: false };
				return arr;
			},
			getRecipes: () => [{ id: "minecraft:oak_planks", type: "minecraft:crafting_shapeless", ingredients: [["minecraft:oak_log"]], result: { id: "minecraft:oak_planks", count: 4 } }],
			lod: { setEnabled() {}, isEnabled: () => false, setDistance() {}, getDistance: () => 32, getStats: () => ({ enabled: false, distanceChunks: 32 }) },
		},
	};
	ctxObj.globalThis = ctxObj;
	ctxObj.window = ctxObj;
	ctxObj.self = ctxObj;

	const vmCtx = vm.createContext(ctxObj);
	if (vaultSrc) vm.runInContext(vaultSrc, vmCtx, { filename: "minecraft-web-auth-vault.js" });
	vm.runInContext(translatorSrc, vmCtx, { filename: "minecraft-web-jvm-translator.js" });
	vm.runInContext(bridgeSrc, vmCtx, { filename: "minecraft-web-jvm-bridge.js" });

	return {
		ctx: ctxObj,
		vmCtx,
		T: ctxObj.EaglerJvmTranslator,
		B: ctxObj.EaglerJvmBridge,
		logs,
		errors,
		drawnTexts,
		runWithTimeout(fn, timeoutMs = 8000) {
			ctxObj.__verifierRunFn = fn;
			try {
				return vm.runInContext("globalThis.__verifierRunFn()", vmCtx, { timeout: timeoutMs });
			} finally {
				ctxObj.__verifierRunFn = null;
			}
		},
		runLifecycle() {
			const br = ctxObj.EaglerJvmBridge;
			if (br && typeof br.drainClientStarted === "function") {
				try { br.drainClientStarted(); } catch (e) { errors.push("clientStarted: " + (e.message || e)); }
			}
			for (const fn of worldJoinHandlers) {
				try { fn(mockState); } catch (e) { errors.push("worldJoin: " + (e.message || e)); }
			}
			for (let t = 0; t < 5; t++) {
				mockState.tick++;
				mockState.frameSeq++;
				if (br && typeof br.prepareTick === "function") {
					try { br.prepareTick(); } catch (e) { errors.push("prepareTick: " + (e.message || e)); }
				}
				for (const fn of tickHandlers) {
					try { fn(mockState, mockState.tick); } catch (e) { errors.push("tick: " + (e.message || e)); }
				}
				for (const fn of frameHandlers) {
					try { fn(mockState, mockState.frameSeq); } catch (e) { errors.push("frame: " + (e.message || e)); }
				}
				if (br && typeof br.renderHudOverlay === "function") {
					try { br.renderHudOverlay(mockState); } catch (e) { errors.push("hud: " + (e.message || e)); }
				}
			}
			if (br && typeof br.renderModHudNative === "function") {
				try { br.renderModHudNative(427, 240, 0.5); } catch (e) { errors.push("hudNative: " + (e.message || e)); }
			}
			if (br && typeof br.renderModScreenOverlayNative === "function") {
				try {
					br.renderModScreenOverlayNative("net.minecraft.client.gui.screens.inventory.InventoryScreen", 427, 240, 180, 120, 0.5, 125, 37, 176, 166, 0, "minecraft:apple", 16, 0, 0, 4, 2.4, false, true);
					if (typeof br.dispatchModOverlayMouse === "function") {
						br.dispatchModOverlayMouse("move", 180, 120, -1, 1, 1);
						br.dispatchModOverlayMouse("down", 180, 120, 1, 0, 0);
						br.dispatchModOverlayMouse("up", 180, 120, 1, 0, 0);
					}
					if (typeof br.dispatchModOverlayKey === "function") {
						br.dispatchModOverlayKey("char", 0, 0, 0, "a", false);
					}
					br.renderModScreenOverlayNative("", 427, 240, 0, 0, 0.5, 0, 0, 0, 0, -1, "", 0, 0, 0, 0, 0, false, false);
				} catch (e) { errors.push("screenOverlay: " + (e.message || e)); }
			}
			if (br && typeof br.dispatchTooltip === "function") {
				try { br.dispatchTooltip("minecraft:apple", ["Apple"], false); } catch (e) { errors.push("tooltip: " + (e.message || e)); }
			}
			if (br && typeof br.dispatchSoundPlay === "function") {
				try {
					br.dispatchSoundPlay("minecraft:entity.experience_orb.pickup", 1.0, 1.0, 10, 64, -20);
					br.dispatchSoundPlay(null, 1.0, 1.0, 0, 0, 0);
				} catch (e) { errors.push("soundPlay: " + (e.message || e)); }
			}
			if (br && typeof br.dispatchWorldRender === "function") {
				try {
					br.dispatchWorldRender("start", 0.5);
					br.dispatchWorldRender("end", 0.5);
				} catch (e) { errors.push("worldRender: " + (e.message || e)); }
			}
			for (const fn of worldLeaveHandlers) {
				try { fn(mockState); } catch (e) { errors.push("worldLeave: " + (e.message || e)); }
			}
		},
	};
}

console.log(`=== 1. Downloading / Loading ${TARGET_SLUGS.length} Real Top Modrinth Fabric Mod JARs ===`);
const mods = await fetchOrLoadMods();
console.log(`Loaded ${mods.length}/${TARGET_SLUGS.length} real Fabric JARs from Modrinth/cache.\n`);

if (mods.length === 0) {
	console.error("FAIL: Zero real mod JARs available.");
	process.exit(1);
}

const translatorSrc = fs.readFileSync(TRANSLATOR_JS, "utf8");
const bridgeSrc = fs.readFileSync(BRIDGE_JS, "utf8");
const vaultSrc = fs.existsSync(AUTH_VAULT_JS) ? fs.readFileSync(AUTH_VAULT_JS, "utf8") : "";

console.log("=== 2. Per-Mod Isolated Load + Mixin + Tick + HUD Torture ===");
const results = [];
const allErrorPatterns = new Map();

function recordErrPattern(slug, msg) {
	const clean = String(msg || "").replace(/\s+/g, " ").trim().slice(0, 260);
	if (!clean) return;
	if (!allErrorPatterns.has(clean)) allErrorPatterns.set(clean, []);
	const arr = allErrorPatterns.get(clean);
	if (!arr.includes(slug)) arr.push(slug);
}

for (const mod of mods) {
	const sb = createHostSandbox(translatorSrc, bridgeSrc, vaultSrc);
	const t0 = performance.now();
	let report = null;
	let fatal = "";
	try {
		report = sb.runWithTimeout(() => {
			const rep = sb.T.loadJar(mod.filename, mod.bytes);
			sb.runLifecycle();
			return rep;
		}, 8000);
	} catch (e) {
		fatal = String(e && e.stack ? e.stack.split("\n").slice(0, 4).join(" | ") : e);
	}
	const ms = performance.now() - t0;
	const repErrs = (report && Array.isArray(report.errors)) ? report.errors : [];
	const allErrs = [...repErrs, ...sb.errors];
	if (fatal) allErrs.unshift("FATAL: " + fatal);
	for (const e of allErrs) recordErrPattern(mod.slug, e);

	const status = fatal ? "FATAL" : allErrs.length === 0 ? "CLEAN" : "PARTIAL";
	const hookSkips = sb.logs.filter((l) => /hook skipped/i.test(l));
	const r = {
		slug: mod.slug,
		version: mod.versionNumber,
		mc: (mod.gameVersions || []).slice(-1)[0] || "?",
		kb: Number((mod.bytes.length / 1024).toFixed(1)),
		ms: Number(ms.toFixed(1)),
		status,
		runtimeStatus: report ? (report.runtimeStatus || "ok") : "fatal",
		classes: report ? (report.classesLoaded | 0) : 0,
		eps: report && Array.isArray(report.entrypointsRun) ? report.entrypointsRun.length : 0,
		mixinsAttached: report ? (report.mixinsAttached | 0) : 0,
		mixinsFailed: report ? (report.mixinsFailed | 0) : 0,
		hookSkipCount: hookSkips.length,
		hookSkips,
		errorCount: allErrs.length,
		firstError: allErrs[0] ? String(allErrs[0]).slice(0, 120) : "",
	};
	results.push(r);
	const tag = status === "CLEAN" ? "[PASS]" : status === "PARTIAL" ? "[WARN]" : "[FAIL]";
	console.log(
		`  ${tag} ${r.slug.padEnd(22)} mc=${r.mc.padEnd(7)} ${String(r.kb).padStart(6)}KB ${String(r.ms).padStart(6)}ms cls=${String(r.classes).padStart(4)} ep=${r.eps} mx=${r.mixinsAttached}/${r.mixinsAttached + r.mixinsFailed} st=${r.runtimeStatus} errs=${r.errorCount}${r.firstError ? " :: " + r.firstError : ""}`,
	);
}

// =========================================================================
// 3. Combined Real Modpack Batch Load + Tick/HUD + Atomic Batch Unload!
// =========================================================================
console.log("\n=== 3. Combined Real-World Modpack Batch Load + Atomic Batch Unload ===");
const packSlugs = ["fabric-api", "fabric-language-kotlin", "cloth-config", "yacl", "architectury-api", "owo-lib", "balm", "modmenu", "appleskin", "zoomify", "jade", "betterf3", "dynamic-fps", "midnightlib", "waystones"];
const packMods = mods.filter((m) => packSlugs.includes(m.slug));
const packSb = createHostSandbox(translatorSrc, bridgeSrc, vaultSrc);
let packFatal = "";
let packLoadMs = 0;
let packUnloadMs = 0;
let totalMixinsAttached = 0;
let packErrs = 0;
try {
	const t0 = performance.now();
	for (const m of packMods) {
		const rep = packSb.T.loadJar(m.filename, m.bytes);
		if (rep) {
			totalMixinsAttached += rep.mixinsAttached | 0;
			if (Array.isArray(rep.errors)) packErrs += rep.errors.length;
		}
	}
	packLoadMs = performance.now() - t0;
	packSb.runLifecycle();

	const t1 = performance.now();
	const keys = packMods.map((m) => m.filename);
	packSb.T.unloadMods(keys);
	packSb.B.onModsUnloaded(keys);
	packUnloadMs = performance.now() - t1;
	// Tick once more after full batch unload to verify zero crashes!
	packSb.runLifecycle();
} catch (e) {
	packFatal = String(e && e.stack ? e.stack : e);
}
console.log(
	`  [${packFatal ? "FAIL" : "PASS"}] combined_modpack_batch (${packMods.length} real mods loaded in ${packLoadMs.toFixed(1)}ms, mixinsAttached=${totalMixinsAttached}, unload=${packUnloadMs.toFixed(1)}ms, errs=${packErrs}${packFatal ? ", FATAL=" + packFatal : ""})`,
);

// =========================================================================
// 4. Headless Worker side:"server" Mode Torture on Real Server/Common Mods!
// =========================================================================
function createServerWorkerSandbox(translatorSrc, bridgeSrc) {
	const logs = [];
	const errors = [];
	const hostEvents = [];
	const serverHost = {
		broadcastChat: (msg) => hostEvents.push("broadcast:" + msg),
		sendPlayerMessage: (p, msg) => hostEvents.push("msg:" + p + ":" + msg),
		runVanillaCommand: (c) => hostEvents.push("vanilla:" + c),
		getPlayersJson: () => JSON.stringify([{ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001" }]),
		setPlayerGameMode: (p, gm) => hostEvents.push("gm:" + p + ":" + gm),
	};
	const workerCtxObj = {
		console: {
			log: (...a) => logs.push(a.join(" ")),
			info: (...a) => logs.push(a.join(" ")),
			warn: (...a) => logs.push("WARN: " + a.join(" ")),
			error: (...a) => {
				const line = a.join(" ");
				logs.push("ERR: " + line);
				errors.push(line);
			},
			debug: () => {},
		},
		performance: { now: () => performance.now() },
		setTimeout: () => 1,
		clearTimeout: () => {},
		setInterval: () => 1,
		clearInterval: () => {},
		TextEncoder,
		TextDecoder,
		URL,
		URLSearchParams,
		Uint8Array,
		Int8Array,
		Uint8ClampedArray,
		Uint16Array,
		Int16Array,
		Uint32Array,
		Int32Array,
		Float32Array,
		Float64Array,
		BigInt64Array,
		BigUint64Array,
		ArrayBuffer,
		DataView,
		Promise,
		Map,
		Set,
		WeakMap,
		WeakSet,
		Date,
		Math,
		JSON,
		Error,
		TypeError,
		RangeError,
		RegExp,
		Number,
		String,
		Boolean,
		Array,
		Object,
		Symbol,
		Reflect,
		Proxy,
		BigInt,
		parseInt,
		parseFloat,
		isNaN,
		isFinite,
		encodeURIComponent,
		decodeURIComponent,
		crypto: globalThis.crypto,
		atob: (s) => Buffer.from(s, "base64").toString("binary"),
		btoa: (s) => Buffer.from(s, "binary").toString("base64"),
	};
	workerCtxObj.globalThis = workerCtxObj;
	workerCtxObj.self = workerCtxObj;
	// Deliberately NO window, NO document!
	const wCtx = vm.createContext(workerCtxObj);
	vm.runInContext(translatorSrc, wCtx, { filename: "minecraft-web-jvm-translator.js" });
	vm.runInContext(bridgeSrc, wCtx, { filename: "minecraft-web-jvm-bridge.js" });
	return {
		ctx: workerCtxObj,
		wCtx,
		T: workerCtxObj.EaglerJvmTranslator,
		B: workerCtxObj.EaglerJvmBridge,
		serverHost,
		logs,
		errors,
		runWithTimeout(fn, timeoutMs = 8000) {
			workerCtxObj.__verifierRunFn = fn;
			try {
				return vm.runInContext("globalThis.__verifierRunFn()", wCtx, { timeout: timeoutMs });
			} finally {
				workerCtxObj.__verifierRunFn = null;
			}
		},
	};
}

console.log("\n=== 4. Headless Worker side:\"server\" Mode Torture (Real Server/Common Mods) ===");
const serverMods = mods.filter((m) => SERVER_TEST_SLUGS.has(m.slug));
const serverResults = [];
const serverErrorPatterns = new Map();
function recordSrvErrPattern(slug, msg) {
	const clean = String(msg || "").replace(/\s+/g, " ").trim().slice(0, 260);
	if (!clean) return;
	if (!serverErrorPatterns.has(clean)) serverErrorPatterns.set(clean, []);
	const arr = serverErrorPatterns.get(clean);
	if (!arr.includes(slug)) arr.push(slug);
}

for (const mod of serverMods) {
	const sb = createServerWorkerSandbox(translatorSrc, bridgeSrc);
	const t0 = performance.now();
	let rep = null;
	let fatal = "";
	let cmds = [];
	try {
		rep = sb.runWithTimeout(() => {
			if (typeof sb.T.getServerRuntime === "function") {
				sb.T.getServerRuntime({ host: sb.serverHost });
			}
			const loadFn = typeof sb.T.loadServerJar === "function"
				? (fn, b) => sb.T.loadServerJar(fn, b, { side: "server", host: sb.serverHost })
				: (fn, b) => sb.T.loadJar(fn, b, { side: "server", host: sb.serverHost });
			const r0 = loadFn(mod.filename, mod.bytes);
			if (typeof sb.B.dispatchServerStart === "function") {
				sb.B.dispatchServerStart({ levelName: "ServerTortureWorld", worldName: "ServerTortureWorld" });
			}
			if (typeof sb.B.getRegisteredServerCommands === "function") {
				cmds = sb.B.getRegisteredServerCommands() || [];
			}
			if (typeof sb.B.dispatchServerPlayerJoin === "function") {
				sb.B.dispatchServerPlayerJoin({ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001", gamemode: "survival" });
			}
			if (typeof sb.B.dispatchServerTick === "function") {
				for (let t = 1; t <= 3; t++) sb.B.dispatchServerTick(t);
			}
			if (typeof sb.B.dispatchServerPlayerLeave === "function") {
				sb.B.dispatchServerPlayerLeave({ name: "HostPlayer", uuid: "00000000-0000-4000-8000-000000000001" });
			}
			if (typeof sb.B.dispatchServerStop === "function") {
				sb.B.dispatchServerStop();
			}
			if (typeof sb.T.unloadMods === "function") {
				sb.T.unloadMods([mod.filename]);
			}
			return r0;
		}, 8000);
	} catch (e) {
		fatal = String(e && e.stack ? e.stack.split("\n").slice(0, 4).join(" | ") : e);
	}
	const ms = performance.now() - t0;
	const repErrs = (rep && Array.isArray(rep.errors)) ? rep.errors : [];
	const allErrs = [...repErrs, ...sb.errors];
	if (fatal) allErrs.unshift("FATAL: " + fatal);
	for (const e of allErrs) recordSrvErrPattern(mod.slug, e);

	const status = fatal ? "FATAL" : allErrs.length === 0 ? "CLEAN" : "PARTIAL";
	const sr = {
		slug: mod.slug,
		mc: (mod.gameVersions || []).slice(-1)[0] || "?",
		ms: Number(ms.toFixed(1)),
		status,
		eps: rep && Array.isArray(rep.entrypointsRun) ? rep.entrypointsRun.length : 0,
		cmds: cmds.length,
		errorCount: allErrs.length,
		firstError: allErrs[0] ? String(allErrs[0]).slice(0, 120) : "",
	};
	serverResults.push(sr);
	const tag = status === "CLEAN" ? "[PASS]" : status === "PARTIAL" ? "[WARN]" : "[FAIL]";
	console.log(
		`  ${tag} [SRV] ${sr.slug.padEnd(26)} mc=${sr.mc.padEnd(7)} ${String(sr.ms).padStart(6)}ms ep=${sr.eps} cmds=${sr.cmds} errs=${sr.errorCount}${sr.firstError ? " :: " + sr.firstError : ""}`,
	);
}

// =========================================================================
// 5. Universal Mod-Runtime Architectural Gates (#528/#529/#530/#544)
// =========================================================================
console.log("\n=== 5. Universal Mod-Runtime Architectural Gates ===");
const archFailures = [];
function archCheck(name, cond, detail = "") {
	if (cond) {
		console.log(`  [PASS] ${name}${detail ? " (" + detail + ")" : ""}`);
	} else {
		console.log(`  [FAIL] ${name}${detail ? " (" + detail + ")" : ""}`);
		archFailures.push(name + (detail ? ": " + detail : ""));
	}
}

// 5a. TInflater.java Z_BUF_ERROR guard (prevents dropping raw-deflate ZIP entries across mods)
const tinflaterPath = path.join(REPO, "target_teavm_263/src/main/java/org/teavm/classlib/java/util/zip/TInflater.java");
const tinflaterSrc = fs.existsSync(tinflaterPath) ? fs.readFileSync(tinflaterPath, "utf8") : "";
archCheck("tinflater_z_buf_error_guard", /case\s+JZlib\.Z_BUF_ERROR\s*:[^;{}]*break\s*;/.test(tinflaterSrc), "handles Z_BUF_ERROR cleanly");

// 5b. Multi-atlas + .mcmeta 9-slice + lazy registry/recipe/diagnostics Java contracts
const modsScreenSrc = fs.readFileSync(path.join(REPO, "target_teavm_263/src/main/java/net/minecraft/client/web/mods/ModsScreen.java"), "utf8");
const webModsSrc = fs.readFileSync(path.join(REPO, "target_teavm_263/src/main/java/net/minecraft/client/web/mods/WebMods.java"), "utf8");
const workerSrvSrc = fs.readFileSync(path.join(REPO, "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerServer.java"), "utf8");
archCheck(
	"java_multi_atlas_and_diagnostics_contract",
	modsScreenSrc.includes("getAtlasManager") && modsScreenSrc.includes("GuiMetadataSection")
		&& webModsSrc.includes("getRegistryIds") && webModsSrc.includes("getRegistryTags")
		&& webModsSrc.includes("getRecipesJson") && webModsSrc.includes("__webcraftModDiagnostics"),
	"ModsScreen+WebMods universal contracts",
);
archCheck(
	"java_worker_server_command_tree_and_perms",
	workerSrvSrc.includes("permissionLevelOf") && workerSrvSrc.includes("MAX_MOD_CMD_RECURSION")
		&& workerSrvSrc.includes("getRegisteredServerCommandTreeJson") && workerSrvSrc.includes("dispatchServerCommandEx"),
	"WebWorkerServer perms+tree+ex",
);

// 5c. Live parameterized FastUtil + translator descriptor canonicalization + bridge diagnostics
{
	const fsb = createHostSandbox(translatorSrc, bridgeSrc, vaultSrc);
	const rt = fsb.T.getSharedRuntime();
	const intList = rt.invokeStatic("it/unimi/dsi/fastutil/ints/IntList", "of", "(I)Lit/unimi/dsi/fastutil/ints/IntList;", [42]);
	const intSz = intList ? rt.invokeInterface(intList, "it/unimi/dsi/fastutil/ints/IntList", "size", "()I", []) : -1;
	const longList = rt.invokeStatic("it/unimi/dsi/fastutil/longs/LongList", "of", "(J)Lit/unimi/dsi/fastutil/longs/LongList;", [9007199254740993n]);
	const longVal = longList ? rt.invokeInterface(longList, "it/unimi/dsi/fastutil/longs/LongList", "getLong", "(I)J", [0]) : 0n;
	archCheck("fastutil_parameterized_int_and_long_lists", intSz === 1 && longVal === 9007199254740993n, `intSz=${intSz} longVal=${String(longVal)}`);
	archCheck(
		"bridge_universal_exports_present",
		typeof fsb.B.dispatchServerCommandEx === "function"
			&& typeof fsb.B.getRegisteredServerCommandTreeJson === "function"
			&& typeof fsb.B.getLastConfigError === "function"
			&& typeof fsb.B.getSkippedHooks === "function",
		"serverCmdEx+treeJson+lastCfgErr+skippedHooks",
	);
}

// 5d. Client vs Server Brigadier routing: client thread must NOT swallow server-registered commands
{
	const sparkMod = mods.find((m) => m.slug === "spark");
	const fapiMod = mods.find((m) => m.slug === "fabric-api");
	if (sparkMod) {
		const csb = createHostSandbox(translatorSrc, bridgeSrc, vaultSrc);
		if (fapiMod) csb.T.loadJar(fapiMod.filename, fapiMod.bytes);
		csb.T.loadJar(sparkMod.filename, sparkMod.bytes);
		const cliOut = csb.B.dispatchCommandSendEx("spark health");
		const notSwallowed = !(cliOut && typeof cliOut === "object" && cliOut.cancelled === true) && cliOut !== null;
		const ssb = createServerWorkerSandbox(translatorSrc, bridgeSrc);
		if (typeof ssb.B.setServerHost === "function") ssb.B.setServerHost(ssb.serverHost);
		if (fapiMod) ssb.T.loadJar(fapiMod.filename, fapiMod.bytes, { side: "server", host: ssb.serverHost });
		ssb.T.loadJar(sparkMod.filename, sparkMod.bytes, { side: "server", host: ssb.serverHost });
		ssb.B.dispatchServerStart({ levelName: "RouteTest" });
		const tree = JSON.parse(ssb.B.getRegisteredServerCommandTreeJson() || "[]");
		const ex = ssb.B.dispatchServerCommandEx("spark", JSON.stringify({ name: "HostPlayer", permissionLevel: 4, isOp: true }));
		archCheck(
			"brigadier_client_does_not_swallow_server_cmds",
			notSwallowed && tree.some((n) => n.name === "spark") && ex && ex.handled === true && ex.ok === true,
			`notSwallowed=${notSwallowed} treeRoots=${tree.length} exOk=${!!(ex && ex.ok)}`,
		);
	}
}

// 5e. Real ModMenu Configure screen native stride-12 render floor across cached mods
{
	const cfgTargets = ["appleskin", "cloth-config", "modmenu", "shulkerboxtooltip", "xaeros-minimap", "zoomify", "jade", "entityculling", "dynamic-fps", "midnightlib"];
	const fapiMod = mods.find((m) => m.slug === "fabric-api");
	const clothMod = mods.find((m) => m.slug === "cloth-config");
	const yaclMod = mods.find((m) => m.slug === "yacl");
	const flkMod = mods.find((m) => m.slug === "fabric-language-kotlin");
	let cfgTested = 0;
	let cfgRenderedOk = 0;
	for (const slug of cfgTargets) {
		const m = mods.find((x) => x.slug === slug);
		if (!m) continue;
		cfgTested++;
		const sb = createHostSandbox(translatorSrc, bridgeSrc, vaultSrc);
		if (fapiMod) sb.T.loadJar(fapiMod.filename, fapiMod.bytes);
		if (slug === "appleskin" && clothMod) sb.T.loadJar(clothMod.filename, clothMod.bytes);
		if (slug === "zoomify") {
			if (flkMod) sb.T.loadJar(flkMod.filename, flkMod.bytes);
			if (yaclMod) sb.T.loadJar(yaclMod.filename, yaclMod.bytes);
		}
		const rep = sb.T.loadJar(m.filename, m.bytes);
		const modId = (rep && rep.mods && rep.mods[0] && rep.mods[0].id) || slug;
		if (sb.B.openModConfigScreen(modId, m.filename)) {
			const cmds = sb.B.renderModScreenNative(427, 240, 213, 120, 0.5) | 0;
			if (cmds > 0) cfgRenderedOk++;
			sb.B.closeModScreenFromHost();
		}
	}
	const minRequired = Math.min(cfgTested, 8);
	archCheck("config_screen_native_render_floor", cfgRenderedOk >= minRequired, `rendered=${cfgRenderedOk}/${cfgTested} (min=${minRequired})`);
}

// 5f. Full-lifecycle hook-skip non-regression budget across all tested client mods
const totalClientHookSkips = results.reduce((s, r) => s + (r.hookSkipCount | 0), 0);
const modsWithHookSkips = results.filter((r) => (r.hookSkipCount | 0) > 0).length;
const HOOK_SKIP_BUDGET = 35;
archCheck("lifecycle_hook_skip_budget", totalClientHookSkips <= HOOK_SKIP_BUDGET, `skips=${totalClientHookSkips} mods=${modsWithHookSkips} budget=${HOOK_SKIP_BUDGET}`);

// Summary
const cleanCount = results.filter((r) => r.status === "CLEAN").length;
const partialCount = results.filter((r) => r.status === "PARTIAL").length;
const fatalCount = results.filter((r) => r.status === "FATAL").length;
const totalMxAtt = results.reduce((s, r) => s + r.mixinsAttached, 0);
const totalMxFail = results.reduce((s, r) => s + r.mixinsFailed, 0);
const srvClean = serverResults.filter((r) => r.status === "CLEAN").length;
const srvPartial = serverResults.filter((r) => r.status === "PARTIAL").length;
const srvFatal = serverResults.filter((r) => r.status === "FATAL").length;

console.log(`\n=== Top Recurring Client-Mode Error Patterns (${allErrorPatterns.size} unique) ===`);
const sortedErrs = Array.from(allErrorPatterns.entries()).sort((a, b) => b[1].length - a[1].length);
for (const [msg, slugs] of sortedErrs.slice(0, 40)) {
	console.log(`  (${slugs.length}x [${slugs.join(",")}]) ${msg}`);
}

console.log(`\n=== Top Recurring Server-Mode Error Patterns (${serverErrorPatterns.size} unique) ===`);
const sortedSrvErrs = Array.from(serverErrorPatterns.entries()).sort((a, b) => b[1].length - a[1].length);
for (const [msg, slugs] of sortedSrvErrs.slice(0, 40)) {
	console.log(`  (${slugs.length}x [${slugs.join(",")}]) ${msg}`);
}

console.log(
	`\nREAL_MODPACK_COMPAT_SUMMARY: total=${results.length} clean=${cleanCount} partial=${partialCount} fatal=${fatalCount} hookSkips=${totalClientHookSkips} mixins=${totalMxAtt}/${totalMxAtt + totalMxFail} packFatal=${!!packFatal} srvTotal=${serverResults.length} srvClean=${srvClean} srvPartial=${srvPartial} srvFatal=${srvFatal} archFails=${archFailures.length}`,
);

if (packFatal || fatalCount > 0 || srvFatal > 0 || archFailures.length > 0 || (STRICT && cleanCount < Math.ceil(results.length * 0.85))) {
	process.exit(1);
}
console.log("REAL_MODPACK_COMPAT_PASS");
