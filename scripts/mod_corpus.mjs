#!/usr/bin/env node
// Builds the real-mod corpus that scripts/mod_parity_harness.mjs runs against.
//
// Targets are the most downloaded Fabric mods on Modrinth that publish a 26.3 build. Every
// target's dependency set comes from the game's own installer (resolveInstallPlan in
// target_teavm_263/wasm-gc/minecraft-web-modrinth.js, run here on the direct route), so the
// harness loads exactly the jars a player gets after pressing Install in the Mods screen:
// Modrinth "required" dependencies plus fabric.mod.json "depends" mapped to Modrinth projects.
//
// Usage:
//   node scripts/mod_corpus.mjs [--top 500] [--offset 0] [--out build/mod-corpus] [--refresh]
//   node scripts/mod_corpus.mjs --reresolve [--out build/mod-corpus]
//   node scripts/mod_corpus.mjs --locked [--out build/mod-corpus]
//
// --reresolve keeps the corpus's target list and runs the installer again for every target (after an
// installer change), printing each target whose jar set changed. Files the corpus already holds are read
// from <out>/jars instead of the CDN.
//
// Output: <out>/jars/<sha1>.jar (content addressed) and <out>/corpus.json.

import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const MODRINTH_JS = path.join(REPO, "target_teavm_263", "wasm-gc", "minecraft-web-modrinth.js");
const UA = "mod-parity-harness/1.0 (offline compatibility test)";
const MC_VERSION = "26.3";

function argValue(name, def) {
	const i = process.argv.indexOf(name);
	return i >= 0 && i + 1 < process.argv.length ? process.argv[i + 1] : def;
}
const TOP = Number(argValue("--top", "500"));
const OFFSET = Number(argValue("--offset", "0"));
const OUT = path.resolve(REPO, argValue("--out", "build/mod-corpus"));
const REFRESH = process.argv.includes("--refresh");
const RERESOLVE = process.argv.includes("--reresolve");
const JAR_DIR = path.join(OUT, "jars");
const CORPUS_JSON = path.join(OUT, "corpus.json");
fs.mkdirSync(JAR_DIR, { recursive: true });

// CDN files the corpus already holds, by Modrinth version id (cdn.modrinth.com/data/<pid>/versions/<vid>/<file>).
const LOCAL_BY_VERSION = new Map();
function indexLocalJars(corpusObj) {
	for (const t of Object.values((corpusObj && corpusObj.targets) || {})) {
		for (const it of t.items || []) {
			if (it.versionId && it.sha1 && fs.existsSync(path.join(JAR_DIR, it.sha1 + ".jar"))) LOCAL_BY_VERSION.set(it.versionId, it.sha1);
		}
	}
}
function localCdnResponse(url) {
	const m = /^https:\/\/cdn\.modrinth\.com\/data\/[^/]+\/versions\/([^/]+)\//.exec(url);
	const sha1 = m && LOCAL_BY_VERSION.get(m[1]);
	if (!sha1) return null;
	return new Response(fs.readFileSync(path.join(JAR_DIR, sha1 + ".jar")), { status: 200, headers: { "content-type": "application/java-archive" } });
}

// Modrinth allows 300 requests a minute; stay well under it.
let lastReq = 0;
async function politeFetch(url, opts) {
	const local = localCdnResponse(String(url));
	if (local) return local;
	const gap = 230;
	const now = Date.now();
	const wait = Math.max(0, lastReq + gap - now);
	lastReq = now + wait;
	if (wait > 0) await new Promise((r) => setTimeout(r, wait));
	const headers = new Headers((opts && opts.headers) || {});
	headers.set("User-Agent", UA);
	for (let attempt = 0; ; attempt++) {
		try {
			const resp = await fetch(url, { ...(opts || {}), headers });
			if (resp.status === 429 && attempt < 5) {
				const retry = Number(resp.headers.get("x-ratelimit-reset") || "10");
				await new Promise((r) => setTimeout(r, Math.min(60, Math.max(2, retry)) * 1000));
				continue;
			}
			return resp;
		} catch (e) {
			if (attempt >= 4) throw e;
			await new Promise((r) => setTimeout(r, 1500 * (attempt + 1)));
		}
	}
}

function loadModrinthModule() {
	const store = new Map([["minecraft_web:modrinth.route", "direct"]]);
	const localStorage = {
		getItem: (k) => (store.has(k) ? store.get(k) : null),
		setItem: (k, v) => store.set(k, String(v)),
		removeItem: (k) => store.delete(k),
	};
	const ctx = {
		console: { log() {}, info() {}, warn() {}, error() {}, debug() {} },
		setTimeout, clearTimeout, setInterval, clearInterval, queueMicrotask,
		AbortController, TextEncoder, TextDecoder, URL, URLSearchParams, Headers, Response, Blob,
		crypto: globalThis.crypto,
		fetch: (url, opts) => politeFetch(String(url), opts),
		Promise, Uint8Array, Int8Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array,
		DataView, ArrayBuffer, BigInt, BigInt64Array, BigUint64Array, Map, Set, WeakMap, Symbol, JSON, Math,
		Date, Error, TypeError, RangeError, RegExp, Number, String, Boolean, Array, Object, Reflect,
		parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent, escape, unescape,
		atob: (s) => Buffer.from(s, "base64").toString("binary"),
		btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		navigator: { userAgent: "Mozilla/5.0", hardwareConcurrency: 8, deviceMemory: 8 },
	};
	ctx.window = ctx;
	ctx.self = ctx;
	ctx.globalThis = ctx;
	ctx.localStorage = localStorage;
	vm.createContext(ctx);
	vm.runInContext(fs.readFileSync(MODRINTH_JS, "utf8"), ctx, { filename: "minecraft-web-modrinth.js" });
	const api = ctx.MinecraftWebModrinth;
	if (!api || typeof api.resolveInstallPlan !== "function") throw new Error("minecraft-web-modrinth.js did not expose resolveInstallPlan");
	api.setRouteMode("direct");
	return api;
}

async function searchTop(limitTotal, offset) {
	const facets = JSON.stringify([["project_type:mod"], ["categories:fabric"], [`versions:${MC_VERSION}`]]);
	const out = [];
	for (let off = offset; out.length < limitTotal; off += 100) {
		const url = `https://api.modrinth.com/v2/search?facets=${encodeURIComponent(facets)}&index=downloads&limit=100&offset=${off}`;
		const resp = await politeFetch(url);
		if (!resp.ok) throw new Error(`search HTTP ${resp.status}`);
		const body = await resp.json();
		const hits = Array.isArray(body.hits) ? body.hits : [];
		if (!hits.length) break;
		for (const h of hits) {
			if (out.length >= limitTotal) break;
			out.push({
				projectId: h.project_id, slug: h.slug, title: h.title, downloads: h.downloads,
				clientSide: h.client_side, serverSide: h.server_side, categories: h.categories || [],
			});
		}
	}
	return out;
}

function sha1Of(buf) {
	return crypto.createHash("sha1").update(buf).digest("hex");
}

// Replay the same targets, order and dependency versions on another machine.
// Never publish a partial manifest or silently substitute a newer release.
async function restoreLockedCorpus() {
	if (REFRESH || RERESOLVE || process.argv.includes("--top") || process.argv.includes("--offset"))
		throw Error("Use --locked on its own or with --out");
	const lock = JSON.parse(fs.readFileSync(path.join(HERE, "mod_engine/corpus-26.3.lock.json"), "utf8"));
	if (lock.mc !== MC_VERSION) throw Error("Wrong game version in lock file");
	const targets = {};
	for (const [id, {versions, ...target}] of Object.entries(lock.targets)) {
		const items = versions.map(versionId => {
			const file = lock.files[versionId];
			if (!file || !/^[a-zA-Z0-9]+$/.test(versionId) || !/^[a-zA-Z0-9]+$/.test(file.projectId) ||
				!/^[a-f0-9]{40}$/.test(file.sha1) || !/^[a-f0-9]{64}$/.test(file.sha256) ||
				!/^([^/\\]+)\.jar$/.test(file.filename)) throw Error("Invalid locked file " + versionId);
			return {...file, versionId, isDependency: id !== file.projectId};
		});
		targets[id] = {...target, items};
	}
	const existing = fs.existsSync(CORPUS_JSON) && JSON.parse(fs.readFileSync(CORPUS_JSON, "utf8"));
	if (existing) {
		const signature = ts => JSON.stringify(Object.entries(ts).sort(([a],[b]) => a.localeCompare(b))
			.map(([id,t]) => [id,t.rank,t.slug,t.categories,t.items.map(it => [it.versionId,it.filename,it.sha1])]));
		if (existing.mc !== lock.mc || signature(existing.targets) !== signature(targets))
			throw Error("A different corpus exists. Use --out with a fresh directory.");
	}
	const checked = new Set();
	for (const {items} of Object.values(targets)) for (const it of items) {
		if (checked.has(it.versionId)) continue;
		const dest = path.join(JAR_DIR, it.sha1 + ".jar");
		const cached = fs.existsSync(dest);
		let bytes;
		if (cached) bytes = fs.readFileSync(dest);
		else {
			const url = `https://cdn.modrinth.com/data/${it.projectId}/versions/${it.versionId}/${encodeURIComponent(it.filename)}`;
			const response = await politeFetch(url);
			if (!response.ok) throw Error(`${it.filename} returned HTTP ${response.status}`);
			bytes = Buffer.from(await response.arrayBuffer());
		}
		if (sha1Of(bytes) !== it.sha1 || crypto.createHash("sha256").update(bytes).digest("hex") !== it.sha256)
			throw Error("Hash mismatch for " + it.filename);
		if (!cached) fs.writeFileSync(dest, bytes, {flag: "wx"});
		checked.add(it.versionId);
	}
	if (!existing) fs.writeFileSync(CORPUS_JSON, JSON.stringify({mc:lock.mc, targets}, null, 2) + "\n", {flag:"wx"});
	console.log(`Locked corpus verified for ${Object.keys(targets).length} targets and ${checked.size} files`);
}

if (process.argv.includes("--locked")) {
	await restoreLockedCorpus();
	process.exit(0);
}

async function ensureJar(item) {
	const want = String(item.sha1 || "").toLowerCase();
	if (want) {
		const p = path.join(JAR_DIR, want + ".jar");
		if (fs.existsSync(p)) return want;
	}
	if (!item.fileUrl) throw new Error("no file URL");
	const resp = await politeFetch(item.fileUrl);
	if (!resp.ok) throw new Error(`download HTTP ${resp.status}`);
	const buf = Buffer.from(await resp.arrayBuffer());
	const got = sha1Of(buf);
	if (want && got !== want) throw new Error(`sha1 mismatch ${got} != ${want}`);
	fs.writeFileSync(path.join(JAR_DIR, got + ".jar"), buf);
	return got;
}

const corpus = !REFRESH && fs.existsSync(CORPUS_JSON) ? JSON.parse(fs.readFileSync(CORPUS_JSON, "utf8")) : { mc: MC_VERSION, targets: {} };
indexLocalJars(corpus);
const api = loadModrinthModule();
let top;
const previousItems = new Map();
if (RERESOLVE) {
	top = Object.entries(corpus.targets).map(([projectId, t]) => ({
		projectId, slug: t.slug, title: t.title, downloads: t.downloads, clientSide: t.clientSide,
		serverSide: t.serverSide, categories: t.categories || [], rank: t.rank,
	})).sort((a, b) => (a.rank | 0) - (b.rank | 0));
	for (const p of top) previousItems.set(p.projectId, (corpus.targets[p.projectId].items || []).map((it) => it.slug + "@" + it.versionNumber).sort().join(" "));
	console.log(`re-resolving ${top.length} corpus targets...`);
} else {
	console.log(`searching the top ${TOP} Fabric ${MC_VERSION} mods (offset ${OFFSET})...`);
	top = await searchTop(TOP, OFFSET);
}
console.log(`${top.length} projects`);
function writeCorpus() {
	fs.writeFileSync(CORPUS_JSON + ".tmp", JSON.stringify(corpus, null, 1));
	fs.renameSync(CORPUS_JSON + ".tmp", CORPUS_JSON);
}
let changedTargets = 0;

let done = 0;
let failed = 0;
for (let i = 0; i < top.length; i++) {
	const p = top[i];
	const rank = RERESOLVE ? (p.rank | 0) : OFFSET + i + 1;
	const prev = corpus.targets[p.projectId];
	if (!RERESOLVE && prev && prev.items && prev.items.every((it) => it.sha1 && fs.existsSync(path.join(JAR_DIR, it.sha1 + ".jar")))) {
		prev.rank = rank;
		prev.downloads = p.downloads;
		done++;
		continue;
	}
	try {
		const plan = await api.resolveInstallPlan({
			projectId: p.projectId, slug: p.slug, title: p.title, projectType: "mod",
			clientSide: p.clientSide, serverSide: p.serverSide, loader: "fabric",
			mcVersions: [MC_VERSION], inspectJars: true, allowImpossible: true, installed: [],
		});
		const items = [];
		for (const it of plan.items || []) {
			const sha1 = await ensureJar(it);
			items.push({
				projectId: it.projectId, slug: it.slug, title: it.title, versionId: it.versionId,
				versionNumber: it.versionNumber, filename: it.filename, sha1, isDependency: !!it.isDependency,
				source: it.source, modId: it.modId, provides: it.provides, embeddedIds: it.embeddedIds,
				externalDepends: it.externalDepends, clientSide: it.clientSide, serverSide: it.serverSide,
			});
		}
		corpus.targets[p.projectId] = {
			rank, slug: p.slug, title: p.title, downloads: p.downloads, clientSide: p.clientSide,
			serverSide: p.serverSide, categories: p.categories, items,
			warnings: plan.warnings || [], bundledDeps: plan.bundledDeps || [], cycles: plan.cycles || [],
		};
		done++;
		const deps = items.filter((x) => x.isDependency).map((x) => x.slug);
		if (RERESOLVE) {
			const now = items.map((it) => it.slug + "@" + it.versionNumber).sort().join(" ");
			const before = previousItems.get(p.projectId) || "";
			if (now !== before) {
				changedTargets++;
				console.log(`[${rank}] ${p.slug} CHANGED\n    was: ${before}\n    now: ${now}${(plan.warnings || []).length ? "\n    WARN: " + plan.warnings.join(" | ") : ""}`);
			}
		} else {
			console.log(`[${rank}] ${p.slug} -> ${items.length} jar(s)${deps.length ? " deps: " + deps.join(",") : ""}${(plan.warnings || []).length ? " WARN: " + plan.warnings.join(" | ") : ""}`);
		}
	} catch (e) {
		failed++;
		corpus.targets[p.projectId] = { rank, slug: p.slug, title: p.title, downloads: p.downloads, error: String(e && e.message ? e.message : e), items: [] };
		console.log(`[${rank}] ${p.slug} FAILED: ${e && e.message ? e.message : e}`);
	}
	if ((i + 1) % 20 === 0) writeCorpus();
}
writeCorpus();
if (RERESOLVE) console.log(`${changedTargets} target(s) changed`);
const jarCount = fs.readdirSync(JAR_DIR).filter((f) => f.endsWith(".jar")).length;
console.log(`corpus: ${done} targets ready, ${failed} failed, ${jarCount} distinct jars in ${JAR_DIR}`);
