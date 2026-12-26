#!/usr/bin/env node
// Dependency resolution checks for the Mods screen installer (resolveInstallPlan in
// target_teavm_263/wasm-gc/minecraft-web-modrinth.js), against a mock Modrinth API.
//
// Each case is a dependency mistake a real 26.3 install plan made: a fabric.mod.json mod id
// matched by name prefix to an unrelated add-on, a Modrinth dependency pinned to a 1.20.1 file,
// a Quilt-only requirement with no 26.x build, a version range the newest file does not meet,
// and a mod id whose Modrinth slug splits the words ("nanitelibrary" -> nanite-library).
//
//   node scripts/modrinth_deps_selfcheck.mjs
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import zlib from "node:zlib";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const MODRINTH_JS = process.env.MODRINTH_JS || path.join(REPO, "target_teavm_263", "wasm-gc", "minecraft-web-modrinth.js");

let passed = 0;
let failed = 0;
function check(cond, name, detail) {
	if (cond) { passed++; console.log("  [PASS] " + name); }
	else { failed++; console.error("  [FAIL] " + name + (detail ? ": " + detail : "")); }
}

function crc32(buf) {
	let crc = 0xffffffff;
	for (let i = 0; i < buf.length; i++) {
		crc ^= buf[i];
		for (let b = 0; b < 8; b++) crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0);
	}
	return (crc ^ 0xffffffff) >>> 0;
}
function buildZip(entries) {
	const local = [];
	const central = [];
	let off = 0;
	for (const e of entries) {
		const name = Buffer.from(e.name, "utf8");
		const raw = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8");
		const comp = zlib.deflateRawSync(raw);
		const crc = crc32(raw);
		const lh = Buffer.alloc(30);
		lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(8, 8);
		lh.writeUInt32LE(crc, 14); lh.writeUInt32LE(comp.length, 18); lh.writeUInt32LE(raw.length, 22);
		lh.writeUInt16LE(name.length, 26);
		local.push(lh, name, comp);
		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6); ch.writeUInt16LE(8, 10);
		ch.writeUInt32LE(crc, 16); ch.writeUInt32LE(comp.length, 20); ch.writeUInt32LE(raw.length, 24);
		ch.writeUInt16LE(name.length, 28); ch.writeUInt32LE(off, 42);
		central.push(ch, name);
		off += 30 + name.length + comp.length;
	}
	const cd = Buffer.concat(central);
	const eocd = Buffer.alloc(22);
	eocd.writeUInt32LE(0x06054b50, 0); eocd.writeUInt16LE(entries.length, 8); eocd.writeUInt16LE(entries.length, 10);
	eocd.writeUInt32LE(cd.length, 12); eocd.writeUInt32LE(off, 16);
	return Buffer.concat([...local, cd, eocd]);
}

// ---- mock Modrinth ---------------------------------------------------------------------------
const projects = new Map(); // id -> project
const bySlug = new Map();
const versions = new Map(); // version id -> version
const files = new Map(); // url -> bytes
const searchHits = new Map(); // query -> [project ids]
let seq = 0;

function project(slug, opts) {
	const id = (opts && opts.id) || ("P" + String(++seq).padStart(7, "0"));
	const p = { id, slug, title: opts.title || slug, project_type: opts.projectType || opts.project_type || "mod", loaders: opts.loaders || ["fabric"], game_versions: [], client_side: "optional", server_side: "optional", downloads: opts.downloads || 50000, versions: [] };
	projects.set(id, p);
	bySlug.set(slug, p);
	return p;
}
// fmj: fabric.mod.json object; deps: Modrinth dependencies
function version(p, number, gameVersions, fmj, deps, loaders, extraEntries) {
	const id = "V" + String(++seq).padStart(7, "0");
	const filename = p.slug + "-" + number + ".jar";
	const url = "https://cdn.modrinth.com/data/" + p.id + "/versions/" + id + "/" + filename;
	const entries = [{ name: "fabric.mod.json", data: JSON.stringify(Object.assign({ schemaVersion: 1, version: number }, fmj)) }].concat(extraEntries || []);
	const bytes = buildZip(entries);
	files.set(url, bytes);
	const v = {
		id, project_id: p.id, name: number, version_number: number, version_type: "release",
		date_published: new Date(Date.UTC(2026, 0, 1) + seq * 60000).toISOString(),
		game_versions: gameVersions, loaders: loaders || p.loaders,
		files: [{ url, filename, primary: true, size: bytes.length, hashes: { sha1: crypto.createHash("sha1").update(bytes).digest("hex"), sha512: crypto.createHash("sha512").update(bytes).digest("hex") } }],
		dependencies: deps || [],
	};
	versions.set(id, v);
	p.versions.push(id); // listing order = insertion order (Modrinth lists newest first)
	for (const g of gameVersions) if (!p.game_versions.includes(g)) p.game_versions.push(g);
	return v;
}
const json = (o, status) => new Response(JSON.stringify(o), { status: status || 200, headers: { "content-type": "application/json" } });
let jarDownloadCount = 0;
let requestCount = 0;
function mockFetch(url) {
	requestCount++;
	const u = new URL(url);
	if (files.has(url)) { jarDownloadCount++; return new Response(files.get(url), { status: 200, headers: { "content-type": "application/java-archive" } }); }
	if (u.hostname !== "api.modrinth.com") return json({ error: "host" }, 404);
	const parts = u.pathname.split("/").filter(Boolean).map(decodeURIComponent); // v2, project, x, version
	if (parts[1] === "search") {
		const q = (u.searchParams.get("query") || "").toLowerCase();
		const ids = searchHits.get(q) || [];
		return json({ hits: ids.map((pid) => { const p = projects.get(pid); return { project_id: p.id, slug: p.slug, title: p.title, project_type: "mod", downloads: p.downloads, versions: p.game_versions, categories: p.loaders, display_categories: [], client_side: "optional", server_side: "optional", latest_version: p.versions[0] }; }), offset: 0, limit: ids.length, total_hits: ids.length });
	}
	if (parts[1] === "projects") {
		const ids = JSON.parse(u.searchParams.get("ids") || "[]");
		return json(ids.map((x) => projects.get(x) || bySlug.get(x)).filter(Boolean));
	}
	if (parts[1] === "version" && parts[2]) {
		const v = versions.get(parts[2]);
		return v ? json(v) : json({ error: "not_found" }, 404);
	}
	if (parts[1] === "project" && parts[2]) {
		const p = projects.get(parts[2]) || bySlug.get(parts[2]);
		if (!p) return json({ error: "not_found" }, 404);
		if (parts[3] === "version") {
			const loaders = JSON.parse(u.searchParams.get("loaders") || "null");
			const list = p.versions.map((id) => versions.get(id)).filter((v) => !loaders || v.loaders.some((l) => loaders.includes(l)));
			return json(list);
		}
		return json(p);
	}
	return json({ error: "route" }, 404);
}

function loadApi(fetchImpl = mockFetch) {
	const store = new Map([["minecraft_web:modrinth.route", "direct"]]);
	const ctx = {
		console: { log() {}, info() {}, warn() {}, error() {}, debug() {} },
		setTimeout, clearTimeout, setInterval, clearInterval, queueMicrotask,
		AbortController, TextEncoder, TextDecoder, URL, URLSearchParams, Headers, Response, Blob,
		crypto: globalThis.crypto, fetch: async (url) => fetchImpl(String(url)),
		Promise, Uint8Array, Int8Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array,
		DataView, ArrayBuffer, BigInt, Map, Set, WeakMap, Symbol, JSON, Math, Date, Error, TypeError, RangeError,
		RegExp, Number, String, Boolean, Array, Object, Reflect, parseInt, parseFloat, isNaN, isFinite,
		encodeURIComponent, decodeURIComponent, escape, unescape,
		atob: (s) => Buffer.from(s, "base64").toString("binary"), btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		navigator: { userAgent: "Mozilla/5.0", hardwareConcurrency: 8, deviceMemory: 8 },
		localStorage: { getItem: (k) => (store.has(k) ? store.get(k) : null), setItem: (k, v) => store.set(k, String(v)), removeItem: (k) => store.delete(k) },
	};
	ctx.window = ctx; ctx.self = ctx; ctx.globalThis = ctx;
	vm.createContext(ctx);
	vm.runInContext(fs.readFileSync(MODRINTH_JS, "utf8"), ctx, { filename: "minecraft-web-modrinth.js" });
	ctx.MinecraftWebModrinth.setRouteMode("direct");
	return ctx.MinecraftWebModrinth;
}

async function plan(api, p) {
	const res = await api.resolveInstallPlan({ projectId: p.id, slug: p.slug, title: p.title, projectType: "mod", clientSide: "optional", serverSide: "optional", loader: "fabric", mcVersions: ["26.3"], inspectJars: true, installed: [] });
	const items = (res.items || []).map((it) => ({ slug: it.slug, version: it.versionNumber, modId: it.modId }));
	return { items, warnings: res.warnings || [], missing: res.missingUnresolved || [], text: items.map((i) => i.slug + "@" + i.version).join(", ") + (res.warnings && res.warnings.length ? " | WARN " + res.warnings.join(" ; ") : "") };
}
const has = (r, slug, ver) => r.items.some((i) => i.slug === slug && (!ver || i.version === ver));

// ---- fixtures ---------------------------------------------------------------------------------
const FAPI = project("fabric-api", {});
version(FAPI, "0.169.0+26.3", ["26.3"], { id: "fabric-api" });

// A: Chef's Delight depends on farmersdelight; a search for the bare id only finds an add-on whose
// Modrinth page requires the 1.20.1 Farmer's Delight. The add-on must be rejected after its jar says
// it is mr_farmersdelight_notreepunchingpot, and the real 26.3 Farmer's Delight installed.
const FDR = project("farmers-delight-refabricated", { title: "Farmer's Delight Refabricated" });
const NTP = project("no-tree-punching", {});
const ntpOld = version(NTP, "7.1.0", ["1.20", "1.20.1"], { id: "notreepunching" });
version(FDR, "26.3-3.6.31", ["26.3"], { id: "farmersdelight", depends: { minecraft: "~26.3", "fabric-api": "*" } });
const fdrOld = version(FDR, "1.20.1-2.5.8", ["1.20.1"], { id: "farmersdelight", depends: { minecraft: "1.20.1" } });
const POT = project("farmersdelight-notreepunching-pot", { downloads: 150000 });
version(POT, "1.0-fabric+mod", ["1.20", "1.20.1"], { id: "mr_farmersdelight_notreepunchingpot" },
	[{ project_id: FDR.id, version_id: fdrOld.id, dependency_type: "required" }, { project_id: NTP.id, version_id: ntpOld.id, dependency_type: "required" }]);
const FDF = project("farmers-delight-fabric", { downloads: 6000000 });
version(FDF, "1.4.3", ["1.20", "1.20.1"], { id: "farmersdelight", depends: { minecraft: "~1.20" } });
searchHits.set("farmersdelight", [POT.id]);
// Modrinth search does not match the joined id, only the words: "farmers delight".
searchHits.set("farmers delight", [FDF.id, FDR.id]);
const CHEFS = project("chefs-delight", {});
version(CHEFS, "1.0.61-fa-26.3", ["26.3"], { id: "chefsdelight", depends: { minecraft: "~26.3", "fabric-api": "*", farmersdelight: ">=26.3-3.6.30+refabricated" } });

// A2: the same shape with no real project behind the id: nothing must be installed for it.
const ADDON = project("zoolib-addon-pack", { downloads: 90000 });
version(ADDON, "2.0", ["26.3"], { id: "zoolib_addon_pack" });
searchHits.set("zoolib", [ADDON.id]);
const ZOO = project("zoo-mod", {});
version(ZOO, "1.0", ["26.3"], { id: "zoomod", depends: { zoolib: "*" } });

// B: a Modrinth dependency pinned to the 1.20.1 file of a library that has a 26.3 build.
const LIB = project("pinned-lib", {});
version(LIB, "3.0.0+26.3", ["26.3"], { id: "pinnedlib" });
const libOld = version(LIB, "2.0.0+1.20.1", ["1.20.1"], { id: "pinnedlib" });
const PIN = project("pin-user", {});
version(PIN, "1.0", ["26.3"], { id: "pinuser", depends: { pinnedlib: "*" } }, [{ project_id: LIB.id, version_id: libOld.id, dependency_type: "required" }]);

// C: Modrinth lists a Quilt library as required, it has no 26.x build, and the jar does not need it.
const QSL = project("qsl", { loaders: ["fabric", "quilt"] });
version(QSL, "7.7.0+0.92.2-1.20.1", ["1.20.1"], { id: "quilted_fabric_api" }, [], ["fabric", "quilt"]);
const SPAWN = project("spawn-anim", { loaders: ["fabric", "quilt"] });
// The root lists every Minecraft line it supports, so sharing 1.20.1 with it must not be enough.
version(SPAWN, "1.11.7", ["1.17", "1.20.1", "26.3", "26.4"], { id: "spawnanimations" }, [{ project_id: QSL.id, version_id: null, dependency_type: "required" }], ["fabric", "quilt"]);

// D: the newest 26.3 file of a dependency is an old branch the parent's version range excludes.
const BAZ = project("baz", {});
version(BAZ, "1.9.4", ["26.3"], { id: "baz" });
version(BAZ, "2.1.0", ["26.3"], { id: "baz" });
const BAR = project("bar", {});
version(BAR, "1.0", ["26.3"], { id: "bar", depends: { baz: ">=2.0.0" } });

// E: the Modrinth slug splits the words of the mod id, and search for the joined id finds nothing.
const NAN = project("nanite-library", { title: "Nanite Library" });
version(NAN, "26.3.0.1", ["26.3"], { id: "nanitelibrary" });
const HAM = project("just-hammers", {});
version(HAM, "26.3.0.1", ["26.3"], { id: "justhammers", depends: { nanitelibrary: "*", "fabric-api": "*" } }, [{ project_id: FAPI.id, version_id: null, dependency_type: "required" }]);

// G: the newest file is built for 26.4 (its version names it) but Modrinth tags it 26.3; it uses
// 26.4-only fields, so the release named for 26.3 is the one that loads.
const SBT = project("shulker-tip", {});
version(SBT, "5.4.4+26.4-fabric", ["26.3"], { id: "shulkertip" });
version(SBT, "5.4.3+26.3-fabric", ["26.3"], { id: "shulkertip" });
// G2: a mod whose own version starts with the game version keeps its newest file.
const OWNV = project("own-version", {});
version(OWNV, "26.3.0.7", ["26.3"], { id: "ownversion" });
version(OWNV, "26.3.0.6", ["26.3"], { id: "ownversion" });

// H: a resource pack declaring required mod dependencies must still filter mod deps to Fabric/Quilt
//    (never pulling Forge/NeoForge jars) and skip Forge-only mod dependencies cleanly.
const EMF = project("entity-model-features", { title: "EMF", loaders: ["forge", "fabric"] });
version(EMF, "2.0.0-forge", ["26.3"], { id: "entity_model_features" }, [], ["forge"]);
version(EMF, "2.0.0-fabric", ["26.3"], { id: "entity_model_features" }, [], ["fabric"]);
const FORGE_ONLY = project("optiforge-only", { title: "OptiForgeOnly", loaders: ["forge"] });
version(FORGE_ONLY, "1.0.0-forge", ["26.3"], { id: "optiforge_only" }, [], ["forge"]);
const FRESH_RP = project("fresh-rp", { title: "Fresh RP", projectType: "resourcepack", loaders: ["minecraft"] });
version(FRESH_RP, "1.9.2", ["26.3"], { id: "fresh_rp" }, [
	{ project_id: EMF.id, version_id: null, dependency_type: "required" },
	{ project_id: FORGE_ONLY.id, version_id: null, dependency_type: "required" },
], ["minecraft"]);

// I: Forge-only root mod (1.20.1) resolves via Forge fallback rank; truly unsupported loader (liteloader) still rejects.
const DONTCRY = project("dontcry", { title: "DontCry (Horror)", loaders: ["forge"] });
const dontcryForgeVer = version(DONTCRY, "1.0.0-forge", ["1.20.1"], { id: "dontcry" }, [], ["forge"]);
const LITE_ONLY = project("lite-only-mod", { title: "Lite Only Mod", loaders: ["liteloader"] });
const liteOnlyVer = version(LITE_ONLY, "1.0.0-lite", ["1.12.2"], { id: "liteonly" }, [], ["liteloader"]);

// J: 1.20.1-only Fabric root mod resolves cleanly via 1.20.x compat; pre-1.20 (1.16.5) still rejects before download.
const MAN_FOG = project("the-man-from-the-fog-fabric", { title: "The Man from the Fog", loaders: ["fabric"] });
const manFogVer = version(MAN_FOG, "1.1.1", ["1.20.1"], { id: "man_from_the_fog", depends: { minecraft: "1.20.1" } }, [], ["fabric"]);
const OLD_116 = project("ancient-116-mod", { title: "Ancient 1.16 Mod", loaders: ["fabric"] });
const old116Ver = version(OLD_116, "1.0.0+1.16.5", ["1.16.5"], { id: "ancient116", depends: { minecraft: "1.16.5" } }, [], ["fabric"]);

// N: 1.20.x compat + Fabric API 26.3 pinning + mcRank ordering + Forge fallback preference
const fapi120 = version(FAPI, "0.92.2+1.20.1", ["1.20.1"], { id: "fabric-api" }, [], ["fabric"]);
const fapi120Forge = version(FAPI, "0.92.2+1.20.1-forge", ["1.20.1"], { id: "fabric-api" }, [], ["forge"]);
const MOD_120_FAPI = project("mod-120-fapi", { title: "Mod 1.20 + FAPI", loaders: ["fabric"] });
version(MOD_120_FAPI, "1.2.0+1.20.1", ["1.20.1"], { id: "mod120fapi", depends: { minecraft: "1.20.1", "fabric-api": "*" } },
	[{ project_id: FAPI.id, version_id: fapi120.id, dependency_type: "required" }], ["fabric"]);

const RANK_ALL = project("rank-all-mc", { title: "Rank All MC", loaders: ["fabric"] });
version(RANK_ALL, "1.0.0+1.20.1", ["1.20.1"], { id: "rankall" }, [], ["fabric"]);
version(RANK_ALL, "1.0.0+1.21.1", ["1.21.1"], { id: "rankall" }, [], ["fabric"]);
version(RANK_ALL, "1.0.0+26.3", ["26.3"], { id: "rankall" }, [], ["fabric"]);

const RANK_121_120 = project("rank-121-120", { title: "Rank 1.21 vs 1.20", loaders: ["fabric"] });
version(RANK_121_120, "1.0.0+1.20.1", ["1.20.1"], { id: "rank121120" }, [], ["fabric"]);
version(RANK_121_120, "1.0.0+1.21.1", ["1.21.1"], { id: "rank121120" }, [], ["fabric"]);

const FABRIC_BEATS_FORGE = project("fabric-beats-forge", { title: "Fabric Beats Forge", loaders: ["fabric", "forge"] });
version(FABRIC_BEATS_FORGE, "2.0.0+26.3-forge", ["26.3"], { id: "fabbeatsforge" }, [], ["forge"]);
version(FABRIC_BEATS_FORGE, "1.0.0+1.20.1-fabric", ["1.20.1"], { id: "fabbeatsforge" }, [], ["fabric"]);

const FORGE_120_DEP = project("forge-120-dep", { title: "Forge 1.20 Dep", loaders: ["forge"] });
version(FORGE_120_DEP, "1.0.0+1.20.1-forge", ["1.20.1"], { id: "forge120dep" }, [], ["forge"]);
const NEOFORGE_120_ONLY = project("neoforge-120-only", { title: "NeoForge 1.20 Only", loaders: ["neoforge"] });
version(NEOFORGE_120_ONLY, "1.0.0+1.20.4-neoforge", ["1.20.4"], { id: "neoforge120" }, [], ["neoforge"]);

// K: 1.21.1 Fabric root mod still installs cleanly via 1.21.x compatibility.
const COMPAT_121 = project("compat-121-mod", { title: "Compat 1.21 Mod", loaders: ["fabric"] });
version(COMPAT_121, "2.0.0+1.21.1", ["1.21.1"], { id: "compat121", depends: { minecraft: ">=1.21 <1.22" } }, [], ["fabric"]);

// L: Project with old Fabric 1.20.1 and modern Quilt 26.3 must select Quilt 26.3 instead of failing at 1.20.1.
const QUILT_FALLBACK = project("quilt-263-mod", { title: "Quilt 26.3 Mod", loaders: ["fabric", "quilt"] });
version(QUILT_FALLBACK, "1.0.0-fabric-1.20.1", ["1.20.1"], { id: "quilt263" }, [], ["fabric"]);
version(QUILT_FALLBACK, "2.0.0-quilt-26.3", ["26.3"], { id: "quilt263" }, [], ["quilt"]);

// M: Truly impossible mods (Sodium, Iris, Voxy, Physics Mod, Axiom, plus unlisted addon depending on Sodium)
// must be hidden from Modrinth search & rejected before download, while blanket-patched Distant Horizons & Bobby stay available.
const SODIUM_IMP = project("sodium", { id: "AANobbMI", title: "Sodium", loaders: ["fabric"] });
const sodiumVer = version(SODIUM_IMP, "0.6.0+26.3", ["26.3"], { id: "sodium" });
const IRIS_IMP = project("iris", { id: "YL57xq9U", title: "Iris Shaders", loaders: ["fabric"] });
version(IRIS_IMP, "1.8.0+26.3", ["26.3"], { id: "iris" });
const VOXY_IMP = project("voxy", { id: "fxxUqruK", title: "Voxy", loaders: ["fabric"] });
version(VOXY_IMP, "0.2.0+26.3", ["26.3"], { id: "voxy" });
const UNLISTED_SODIUM_DEP = project("continuity-like", { title: "Continuity Like", loaders: ["fabric"] });
version(UNLISTED_SODIUM_DEP, "1.0.0+26.3", ["26.3"], { id: "continuitylike", depends: { sodium: "*" } }, [
	{ dependency_type: "required", project_id: SODIUM_IMP.id },
]);
const UNLISTED_IRIS_ADDON = project("fancy-iris-tweak", { title: "Fancy Iris Tweak", loaders: ["fabric"] });
version(UNLISTED_IRIS_ADDON, "1.0.0+26.3", ["26.3"], { id: "fancyiristweak", depends: { iris: "*" } }, [
	{ dependency_type: "required", project_id: IRIS_IMP.id },
]);
const RP_WITH_IRIS = project("shiny-rp", { title: "Shiny RP", projectType: "resourcepack", loaders: ["minecraft"] });
version(RP_WITH_IRIS, "1.0.0", ["26.3"], null, [{ dependency_type: "required", project_id: IRIS_IMP.id }], ["minecraft"]);
const IRIS_WRAPPER_MOD = project("iris-wrapper-mod", { title: "Iris Wrapper Mod", loaders: ["fabric"] });
version(IRIS_WRAPPER_MOD, "1.0.0+26.3", ["26.3"], { id: "iriswrapper", depends: { iris: "*" } }, [{ dependency_type: "required", project_id: IRIS_IMP.id }]);
const RP_TRANSITIVE_IRIS = project("transitive-rp", { title: "Transitive RP", projectType: "resourcepack", loaders: ["minecraft"] });
version(RP_TRANSITIVE_IRIS, "1.0.0", ["26.3"], null, [{ dependency_type: "required", project_id: IRIS_WRAPPER_MOD.id }], ["minecraft"]);
const NESTED_SODIUM_COMPAT_MOD = project("compat-jij-mod", { title: "Compat JiJ Mod", loaders: ["fabric"] });
const nestedCompatBytes = buildZip([{ name: "fabric.mod.json", data: JSON.stringify({ schemaVersion: 1, id: "compat-sodium-helper", version: "1.0.0", depends: { sodium: "*" } }) }]);
version(NESTED_SODIUM_COMPAT_MOD, "1.0.0+26.3", ["26.3"], { id: "compatjijmod", depends: { minecraft: "26.3" } }, [], ["fabric"], [{ name: "META-INF/jars/compat-sodium-helper.jar", data: nestedCompatBytes }]);
const BUNDLED_IRIS_ROOT = project("bundled-iris-root", { title: "Bundled Iris Root", loaders: ["fabric"] });
const nestedIrisBytes = buildZip([{ name: "fabric.mod.json", data: JSON.stringify({ schemaVersion: 1, id: "iris", version: "1.8.0" }) }]);
version(BUNDLED_IRIS_ROOT, "1.0.0+26.3", ["26.3"], { id: "bundledirisroot", depends: { minecraft: "26.3", iris: "*" } }, [], ["fabric"], [{ name: "META-INF/jars/iris.jar", data: nestedIrisBytes }]);
const DISTANT_HORIZONS = project("distanthorizons", { id: "uCdwusMi", title: "Distant Horizons", loaders: ["fabric"] });
version(DISTANT_HORIZONS, "2.3.0+26.3", ["26.3"], { id: "distanthorizons" });
const BOBBY_MOD = project("bobby", { id: "M08ruV16", title: "Bobby", loaders: ["fabric"] });
version(BOBBY_MOD, "5.2.0+26.3", ["26.3"], { id: "bobby" });
searchHits.set("sodium", [SODIUM_IMP.id, DISTANT_HORIZONS.id]);
searchHits.set("distanthorizons", [DISTANT_HORIZONS.id]);
searchHits.set("bobby", [BOBBY_MOD.id]);

// ---- run ----------------------------------------------------------------------------------------
const api = loadApi();

const a = await plan(api, CHEFS);
check(has(a, "farmers-delight-refabricated", "26.3-3.6.31"), "A: mod id resolves to the 26.3 Farmer's Delight", a.text);
check(!has(a, "farmersdelight-notreepunching-pot"), "A: add-on matched by name prefix is not installed", a.text);
check(!a.items.some((i) => /1\.20/.test(i.version)), "A: no 1.20.x jar in the plan", a.text);

const a2 = await plan(api, ZOO);
check(!has(a2, "zoolib-addon-pack"), "A2: add-on whose jar is a different mod is not installed", a2.text);
check(a2.missing.includes("zoolib") || a2.warnings.some((w) => /zoolib/.test(w)), "A2: unresolved mod id is reported", a2.text);

const b = await plan(api, PIN);
check(has(b, "pinned-lib", "3.0.0+26.3"), "B: pinned 1.20.1 dependency is replaced by its 26.3 build", b.text);

const c = await plan(api, SPAWN);
check(!has(c, "qsl"), "C: required library without a 26.x build is not installed", c.text);
check(c.warnings.some((w) => /qsl/i.test(w)), "C: skipped library is reported", c.text);

const d = await plan(api, BAR);
check(has(d, "baz", "2.1.0"), "D: dependency version satisfies the fabric.mod.json range", d.text);

const e = await plan(api, HAM);
check(has(e, "nanite-library", "26.3.0.1"), "E: mod id finds the hyphenated Modrinth slug", e.text);

const g = await plan(api, SBT);
check(has(g, "shulker-tip", "5.4.3+26.3-fabric"), "G: release named for another game version loses to the 26.3 one", g.text);
const g2 = await plan(api, OWNV);
check(has(g2, "own-version", "26.3.0.7"), "G2: version numbers that start with the game version keep the newest file", g2.text);

const hRaw = await api.resolveInstallPlan({
	projectId: FRESH_RP.id, slug: FRESH_RP.slug, title: FRESH_RP.title,
	projectType: "resourcepack", loader: "", installed: [],
});
check(hRaw.items.some(i => i.slug === EMF.slug && i.modId === "entity_model_features" && i.cachedBytes),
	"H1: resource pack dependencies are inspected from their Fabric JARs", JSON.stringify(hRaw.items));
const fresh = project("fresh-animations", { projectType: "resourcepack", loaders: ["minecraft"] });
version(fresh, "legacy", ["1.21.1"], null);
version(fresh, "1.11.2", ["26.1", "26.1.1", "26.1.2", "26.2"], null);
const packPlan = (p, installed = []) => api.resolveInstallPlan({
	projectId: p.id, slug: p.slug, title: p.title, projectType: "resourcepack", loader: "compatible", installed,
});
const freshPlan = await packPlan(fresh);
check(freshPlan.items[0].versionNumber === "1.11.2", "H2: untagged 26.3 resource packs prefer 26.x", JSON.stringify(freshPlan));
const exact = project("pack-exact", { projectType: "resourcepack", loaders: ["minecraft"] });
version(exact, "fallback", ["26.2"], null);
version(exact, "exact", ["26.3"], null);
check((await packPlan(exact)).items[0].versionNumber === "exact", "H3: exact 26.3 pack still wins");
const extension = project("fresh-animations-extensions", { projectType: "resourcepack", loaders: ["minecraft"] });
version(extension, "1", ["26.3"], null, [fresh, EMF].map(p => ({project_id: p.id, dependency_type: "required"})));
const localPack = { projectId: fresh.id, projectType: "resourcepack", filename: "FreshAnimations.zip", enabled: false };
const localMod = { projectId: EMF.id, projectType: "mod", modId: "entity_model_features", filename: "emf.jar", enabled: false, running: false };
const disabled = await packPlan(extension, [localPack, localMod]);
check(disabled.items.length === 1 && disabled.requiredInstalled.length === 2
	&& disabled.requiredInstalled.every(e => !e.enabled), "H4: disabled dependencies are returned for activation", JSON.stringify(disabled));
const separate = await packPlan(extension, [{ ...localPack, projectId: extension.id, filename: "FreshAnimationsExtensions.zip" },
	{...localMod, enabled:true, running:false}]);
check(separate.items.some(i => i.projectId === fresh.id) && separate.requiredInstalled.length === 1
	&& separate.requiredInstalled[0].running === false, "H5: extension identity and pending restart are distinct", JSON.stringify(separate));
const broken = project("broken-required", { projectType: "resourcepack", loaders: ["minecraft"] });
version(broken, "1", ["26.3"], null, [{ version_id: "absent-version", dependency_type: "required" },
	{ project_id: "unknown-project", dependency_type: "required" },
	{ file_name: "manual.jar", dependency_type: "required" }]);
const unresolved = await packPlan(broken);
check(unresolved.items.length === 1 && unresolved.missingUnresolved.includes("absent-version")
	&& unresolved.missingUnresolved.includes("unknown-project") && unresolved.missingUnresolved.includes("manual.jar")
	&& unresolved.warnings.length >= 3,
	"H6: unresolved mandatory dependencies reach the pack install result", JSON.stringify(unresolved));
const soft = await api.resolveInstallPlan({ projectId: UNLISTED_SODIUM_DEP.id, slug: UNLISTED_SODIUM_DEP.slug, projectType: "mod" });
check(!soft.missingUnresolved.length && soft.warnings.some(w => /sodium/i.test(w)),
	"H7: intentional renderer skips remain advisory", JSON.stringify(soft));

const h = {
	items: hRaw.items.map((i) => ({ slug: i.slug, version: i.versionNumber, type: i.projectType })),
	text: JSON.stringify(hRaw.items.map((i) => i.slug + "@" + i.versionNumber)),
};
check(has(h, "fresh-rp", "1.9.2"), "H: resource pack root version resolves cleanly", h.text);
check(has(h, "entity-model-features", "2.0.0-fabric"), "H: resource pack mod dependency selects Fabric build, not Forge", h.text);
check(!has(h, "entity-model-features", "2.0.0-forge") && !has(h, "optiforge-only"), "H: resource pack skips Forge/Forge-only mod dependencies", h.text);

const iPlan = await plan(api, DONTCRY);
check(has(iPlan, "dontcry", "1.0.0-forge"), "I: Forge-only 1.20.1 root mod resolves via Forge fallback rank", iPlan.text);

const i2Raw = await api.resolveInstallPlan({ projectId: DONTCRY.id, slug: DONTCRY.slug, title: DONTCRY.title, projectType: "mod", versionId: dontcryForgeVer.id, loader: "fabric", installed: [] });
check(i2Raw.items.some((it) => it.slug === "dontcry" && it.versionNumber === "1.0.0-forge"), "I2: explicit Forge 1.20.1 versionId resolves cleanly", JSON.stringify(i2Raw.items.map((it) => it.slug + "@" + it.versionNumber)));

const jPlan = await plan(api, MAN_FOG);
check(has(jPlan, "the-man-from-the-fog-fabric", "1.1.1"), "J: 1.20.1-only Fabric root mod resolves cleanly via 1.20.x compat", jPlan.text);

const j2Raw = await api.resolveInstallPlan({ projectId: MAN_FOG.id, slug: MAN_FOG.slug, title: MAN_FOG.title, projectType: "mod", versionId: manFogVer.id, loader: "fabric", installed: [] });
check(j2Raw.items.some((it) => it.slug === "the-man-from-the-fog-fabric" && it.versionNumber === "1.1.1"), "J2: explicit 1.20.1 Fabric versionId resolves cleanly", JSON.stringify(j2Raw.items.map((it) => it.slug + "@" + it.versionNumber)));

const dlBeforeReject = jarDownloadCount;
let liteOnlyErr = "";
try { await plan(api, LITE_ONLY); } catch (err) { liteOnlyErr = String(err && err.message ? err.message : err); }
check(/only supports LiteLoader/i.test(liteOnlyErr), "I3: unsupported loader (LiteLoader) is rejected before download", liteOnlyErr);

let old116Err = "";
try { await plan(api, OLD_116); } catch (err) { old116Err = String(err && err.message ? err.message : err); }
check(/up to Minecraft 1\.16\.5/i.test(old116Err), "J3: pre-1.20 (1.16.5) Fabric root mod is rejected before download", old116Err);

let old116ExplicitErr = "";
try {
	await api.resolveInstallPlan({ projectId: OLD_116.id, slug: OLD_116.slug, title: OLD_116.title, projectType: "mod", versionId: old116Ver.id, loader: "fabric", installed: [] });
} catch (err) { old116ExplicitErr = String(err && err.message ? err.message : err); }
check(/built for Minecraft 1\.16\.5/i.test(old116ExplicitErr), "J4: explicit 1.16.5 versionId is rejected before download", old116ExplicitErr);
check(jarDownloadCount === dlBeforeReject, "I3/J3/J4: rejected unsupported loader and pre-1.20 mods trigger zero jar downloads", "downloads=" + (jarDownloadCount - dlBeforeReject));

// N: 1.20.x compat, Fabric API 26.3 + Fabric-only pinning, mcRank ordering, Forge/NeoForge fallback preference
const n1 = await plan(api, MOD_120_FAPI);
check(has(n1, "mod-120-fapi", "1.2.0+1.20.1") && has(n1, "fabric-api", "0.169.0+26.3") && !has(n1, "fabric-api", "0.92.2+1.20.1"),
	"N1: 1.20.1 Fabric mod resolves cleanly while Fabric API stays pinned to 26.3", n1.text);

let fapiForgeErr = "";
try {
	await api.resolveInstallPlan({ projectId: FAPI.id, slug: FAPI.slug, title: "Fabric API", projectType: "mod", versionId: fapi120Forge.id, loader: "fabric", installed: [] });
} catch (err) { fapiForgeErr = String(err && err.message ? err.message : err); }
check(/Fabric API requires Fabric/i.test(fapiForgeErr), "N1b: Fabric API remains strictly Fabric-only", fapiForgeErr);

const n2a = await plan(api, RANK_ALL);
check(has(n2a, "rank-all-mc", "1.0.0+26.3"), "N2a: 26.3 outranks 1.21.x and 1.20.x when all exist", n2a.text);
const n2b = await plan(api, RANK_121_120);
check(has(n2b, "rank-121-120", "1.0.0+1.21.1"), "N2b: 1.21.x outranks 1.20.x when both exist", n2b.text);

const n3 = await plan(api, FABRIC_BEATS_FORGE);
check(has(n3, "fabric-beats-forge", "1.0.0+1.20.1-fabric"), "N3a: Fabric beats Forge when both exist (even across MC versions)", n3.text);
const n3b = await plan(api, FORGE_120_DEP);
check(has(n3b, "forge-120-dep", "1.0.0+1.20.1-forge"), "N3b: 1.20.1 Forge-only mod resolves via fallback rank", n3b.text);
const n3c = await plan(api, NEOFORGE_120_ONLY);
check(has(n3c, "neoforge-120-only", "1.0.0+1.20.4-neoforge"), "N3c: 1.20.4 NeoForge-only mod resolves via fallback rank", n3c.text);

const k = await plan(api, COMPAT_121);
check(has(k, "compat-121-mod", "2.0.0+1.21.1"), "K: 1.21.1 Fabric root mod still installs cleanly via 1.21.x compat", k.text);

const l = await plan(api, QUILT_FALLBACK);
check(has(l, "quilt-263-mod", "2.0.0-quilt-26.3"), "L: Quilt 26.3 fallback wins when Fabric only has 1.20.1", l.text);

// M: Impossible mods hidden on Modrinth search & rejected before download; blanket-patched mods stay searchable & installable.
{
	const dlBeforeImp = jarDownloadCount;
	const sodSearch = await api.search({ query: "sodium", projectType: "mod", mcVersion: "any", limit: 20 });
	check(!sodSearch.hits.some((h) => h.slug === "sodium" || h.id === "AANobbMI"), "M1: sodium is hidden from Modrinth search", JSON.stringify(sodSearch.hits.map((h) => h.slug)));
	check(/Hid unsupported mod \(Sodium\)/i.test(sodSearch.fallbackNote || ""), "M1b: search query hiding sodium surfaces fallbackNote", sodSearch.fallbackNote || "");
	const vcSearch = await api.search({ query: "Simple Voice Chat", projectType: "mod", mcVersion: "any", limit: 10 });
	check(vcSearch.hits.length === 0 && /raw UDP networking/i.test(vcSearch.fallbackNote || ""), "M1c: natural-language search for Simple Voice Chat explains incompatibility", JSON.stringify(vcSearch));
	const urlSearch = await api.search({ query: "https://modrinth.com/mod/iris", projectType: "mod", mcVersion: "any", limit: 10 });
	check(urlSearch.hits.length === 0 && /Shader Packs|native desktop OpenGL/i.test(urlSearch.fallbackNote || ""), "M2: direct Modrinth URL for iris is hidden with incompatibility note", JSON.stringify(urlSearch));
	const idSearch = await api.search({ query: "fxxUqruK", projectType: "mod", mcVersion: "any", limit: 10 });
	check(idSearch.hits.length === 0 && /Distant Horizons|Bobby|OpenGL 4\.6/i.test(idSearch.fallbackNote || ""), "M3: exact Modrinth ID for voxy is hidden with incompatibility note", JSON.stringify(idSearch));
	const dhSearch = await api.search({ query: "distanthorizons", projectType: "mod", mcVersion: "any", limit: 10 });
	check(dhSearch.hits.some((h) => h.slug === "distanthorizons"), "M4: blanket-patched Distant Horizons remains visible in Modrinth search", JSON.stringify(dhSearch.hits.map((h) => h.slug)));
	const bobbySearch = await api.search({ query: "bobby", projectType: "mod", mcVersion: "any", limit: 10 });
	check(bobbySearch.hits.some((h) => h.slug === "bobby"), "M5: blanket-patched Bobby remains visible in Modrinth search", JSON.stringify(bobbySearch.hits.map((h) => h.slug)));

	let sodPlanErr = "";
	try { await plan(api, SODIUM_IMP); } catch (err) { sodPlanErr = String(err && err.message ? err.message : err); }
	check(/OpenGL|browser renderer/i.test(sodPlanErr), "M6: resolveInstallPlan rejects Sodium before download", sodPlanErr);

	let sodVerOnlyErr = "";
	try {
		await api.resolveInstallPlan({ projectType: "mod", versionId: sodiumVer.id, loader: "fabric", title: "Unknown", installed: [] });
	} catch (err) { sodVerOnlyErr = String(err && err.message ? err.message : err); }
	check(/OpenGL|browser renderer/i.test(sodVerOnlyErr), "M7: versionId-only resolveInstallPlan also rejects Sodium before download", sodVerOnlyErr);

	let irisAddonErr = "";
	try { await plan(api, UNLISTED_IRIS_ADDON); } catch (err) { irisAddonErr = String(err && err.message ? err.message : err); }
	check(/requires .*cannot run in a browser/i.test(irisAddonErr) && /Iris|YL57xq9U/i.test(irisAddonErr), "M8: unlisted mod requiring Iris as API dep is rejected before download", irisAddonErr);
	check(jarDownloadCount === dlBeforeImp, "M9: rejected impossible mods trigger zero jar downloads", "downloads=" + (jarDownloadCount - dlBeforeImp));

	const nativeUnlisted = project("unlisted-rust-physics", { title: "Unlisted Rust Physics" });
	version(nativeUnlisted, "1.0", ["26.3"], { id: "unlisted_rust_physics", name: "Unlisted Rust Physics" }, [], ["fabric"], [
		{ name: "natives/sable_rapier/libsable_rapier.dll", data: Buffer.from("MZ") }
	]);
	let nativeUnlistedErr = "";
	try { await plan(api, nativeUnlisted); } catch (err) { nativeUnlistedErr = String(err && err.message ? err.message : err); }
	check(/sable_rapier|Rust/i.test(nativeUnlistedErr), "M9b: unlisted mod bundling native desktop binaries is rejected on inspection", nativeUnlistedErr);

	// The root only names its dependency in fabric.mod.json. The helper only names Iris on Modrinth.
	const helper = project("irishelper", {});
	version(helper, "1.0", ["26.3"], { id: helper.slug }, [{ dependency_type: "required", project_id: IRIS_IMP.id }]);
	const root = project("helper-user", {});
	version(root, "1.0", ["26.3"], { id: root.slug, depends: { irishelper: "*" } });
	const beforeHelper = jarDownloadCount;
	let helperError;
	try { await plan(api, root); } catch (err) { helperError = err; }
	check(helperError?._impossibleMod && /irishelper/.test(helperError.message) && helperError.message.includes(IRIS_IMP.id)
		&& jarDownloadCount === beforeHelper + 1,
		"JAR dependency requiring Iris rejects its parent before downloading the helper", String(helperError));
	for (const type of ["resourcepack", "shader"]) {
		const pack = project("helper-" + type, { projectType: type, loaders: ["minecraft"] });
		version(pack, "1.0", ["26.3"], null, [{ dependency_type: "required", project_id: root.id }]);
		const before = jarDownloadCount;
		const result = await loadApi().resolveInstallPlan({ projectId: pack.id, slug: pack.slug, projectType: type, inspectJars: true });
		check(result.items.length === 1 && result.items[0].slug === pack.slug && jarDownloadCount === before + 1
			&& result.incompatibleDeps.includes(IRIS_IMP.id),
			type + " prunes the mod whose JAR dependency requires Iris", JSON.stringify(result.items.map(i => i.slug)));
	}
	const alternative = project("irishelper-api", {});
	version(alternative, "1.0", ["26.3"], { id: "irishelper" });
	searchHits.set("irishelper", [alternative.id]);
	const alternatePlan = await plan(loadApi(), root);
	check(has(alternatePlan, root.slug) && has(alternatePlan, alternative.slug) && !has(alternatePlan, helper.slug),
		"A compatible search result can replace the impossible direct candidate", alternatePlan.text);

	// B10 covers both entry paths, including references where only the version is known.
	const binaries = project("watermedia-binaries", { id: "4997XcoK" });
	const binaryVersion = version(binaries, "1.0", ["26.3"], { id: "watermedia_binaries" });
	for (const kind of ["required", "embedded"]) {
		for (const pinned of [false, true]) {
			const wrapper = project("media-" + kind + (pinned ? "-pinned" : ""), {});
			const ref = pinned ? { version_id: binaryVersion.id } : { project_id: binaries.id };
			const v = version(wrapper, "1.0", ["26.3"], { id: wrapper.slug }, [{ dependency_type: kind, ...ref }]);
			const before = jarDownloadCount;
			let error;
			try {
				if (pinned) { await api.resolveInstallPlan({ versionId: v.id, projectType: "mod", loader: "fabric" }); }
				else { await plan(api, wrapper); }
			} catch (err) { error = err; }
			check(error?._impossibleMod && /4997XcoK/.test(error.message) && jarDownloadCount === before,
				"B10: " + wrapper.slug + " rejected before any JAR download", String(error));
		}
	}
	for (const type of ["resourcepack", "shader"]) {
		const pack = project("media-" + type, { projectType: type, loaders: ["minecraft"] });
		version(pack, "1.0", ["26.3"], null, [{ dependency_type: "required", project_id: bySlug.get("media-embedded-pinned").id }]);
		const before = jarDownloadCount;
		const result = await api.resolveInstallPlan({ projectId: pack.id, slug: pack.slug, projectType: type, inspectJars: true });
		check(result.items.length === 1 && result.items[0].slug === pack.slug && jarDownloadCount === before,
			"B10: " + type + " prunes the embedded native dependency and its wrapper", JSON.stringify(result.items.map((i) => i.slug)));
	}
	const optional = project("optional-media", {});
	version(optional, "1.0", ["26.3"], { id: optional.slug }, [{ dependency_type: "optional", project_id: binaries.id },
		{ dependency_type: "embedded", version_id: sodiumVer.id }]);
	check(has(await plan(api, optional), optional.slug), "B10: optional native and embedded soft renderer deps allow installation");

	// Exercise tryCandidate, bypassing the direct mod-ID match via a project alias.
	for (const [slug, id] of [["sodium", "AANobbMI"], ["indium", "Orvt0mRa"], ["embeddium", "sk9rgfiA"], ["rubidium", "4ZqxOvjD"]]) {
		const renderer = projects.get(id) || project(slug, { id });
		const alias = "compat-" + slug;
		bySlug.set(alias, renderer);
		const visual = project("visual-" + slug, {});
		version(visual, "1.0", ["26.3"], { id: visual.slug, depends: { [alias]: "*" } });
		const before = jarDownloadCount;
		const result = await plan(api, visual);
		check(has(result, visual.slug) && !has(result, slug) && !result.missing.length && jarDownloadCount === before + 1
			&& result.warnings.some((w) => w.toLowerCase().includes(slug) && w.includes("will try to run without it")),
			"tryCandidate: " + alias + " skips the renderer and installs the visual mod", result.text);
	}

	// M9b: Unlisted mod declaring Sodium as a dependency skips Sodium and installs cleanly to try running without it.
	const sodDepPlan = await plan(api, UNLISTED_SODIUM_DEP);
	check(has(sodDepPlan, "continuity-like", "1.0.0+26.3") && !has(sodDepPlan, "sodium"),
		"M9b: mod declaring Sodium as a dependency skips Sodium and installs cleanly", sodDepPlan.text);

	const rpIris = await api.resolveInstallPlan({
		projectId: RP_WITH_IRIS.id, slug: RP_WITH_IRIS.slug, title: RP_WITH_IRIS.title,
		projectType: "resourcepack", loader: "", installed: [],
	});
	check(rpIris.items.some((i) => i.slug === "shiny-rp") && !rpIris.items.some((i) => i.slug === "iris"),
		"M10: resource pack listing Iris skips Iris cleanly instead of failing", JSON.stringify(rpIris.items.map((i) => i.slug)));

	const dhPlan = await plan(api, DISTANT_HORIZONS);
	check(has(dhPlan, "distanthorizons", "2.3.0+26.3"), "M11: Distant Horizons resolves cleanly", dhPlan.text);

	// M12: Already-installed disabled/red Iris must NEVER satisfy an Iris addon's required dependency.
	let addonInstalledErr = "";
	try {
		await api.resolveInstallPlan({
			projectId: UNLISTED_IRIS_ADDON.id, slug: UNLISTED_IRIS_ADDON.slug, title: UNLISTED_IRIS_ADDON.title,
			projectType: "mod", loader: "fabric", installed: ["iris"],
		});
	} catch (err) { addonInstalledErr = String(err && err.message ? err.message : err); }
	check(/requires .*cannot run in a browser/i.test(addonInstalledErr) && /Iris|YL57xq9U/i.test(addonInstalledErr),
		"M12: installed=['iris'] still rejects Iris addon as impossible", addonInstalledErr);

	// M13: Nested JiJ compat helper depending on Sodium must be skipped with warning, NOT reject parent mod.
	const jijPlan = await plan(api, NESTED_SODIUM_COMPAT_MOD);
	check(has(jijPlan, "compat-jij-mod", "1.0.0+26.3") && !has(jijPlan, "sodium"),
		"M13: parent mod with nested JiJ sodium compat helper installs cleanly", jijPlan.text);

	// M14: Resource pack with transitive mod dep requiring Iris skips BOTH Iris and the unusable wrapper mod cleanly.
	const rpTrans = await api.resolveInstallPlan({
		projectId: RP_TRANSITIVE_IRIS.id, slug: RP_TRANSITIVE_IRIS.slug, title: RP_TRANSITIVE_IRIS.title,
		projectType: "resourcepack", loader: "", installed: [],
	});
	check(rpTrans.items.some((i) => i.slug === "transitive-rp")
			&& !rpTrans.items.some((i) => i.slug === "iris")
			&& !rpTrans.items.some((i) => i.slug === "iris-wrapper-mod"),
		"M14: resource pack with transitive Iris dep excludes unusable wrapper mod while installing root pack",
		JSON.stringify(rpTrans.items.map((i) => i.slug)));

	// M15: Vivecraft is NOT flagged as impossible.
	check(!api.isImpossibleMod("vivecraft", "wGoQDPN5"), "M15: Vivecraft is not flagged as impossible");

	// M16: Root mod declaring depends:{iris:"*"} AND bundling META-INF/jars/iris.jar must STILL be rejected.
	let bundledIrisErr = "";
	try { await plan(api, BUNDLED_IRIS_ROOT); } catch (err) { bundledIrisErr = String(err && err.message ? err.message : err); }
	check(/requires iris.*cannot run in a browser/i.test(bundledIrisErr),
		"M16: root mod bundling impossible Iris via JiJ is still rejected", bundledIrisErr);
	const hiddenBundle = project("hidden-native-bundle", {});
	version(hiddenBundle, "1.0", ["26.3"], { id: hiddenBundle.slug }, [], ["fabric"],
		[{ name: "META-INF/jars/iris.jar", data: nestedIrisBytes }]);
	let hiddenErr;
	try { await plan(api, hiddenBundle); } catch (err) { hiddenErr = err; }
	check(hiddenErr?._impossibleMod && /bundles iris/i.test(hiddenErr.message),
		"M17: JAR inspection catches a bundled native mod omitted from API dependencies", String(hiddenErr));
	const bobbyPlan = await plan(api, BOBBY_MOD);
	check(has(bobbyPlan, "bobby", "5.2.0+26.3"), "M12: Bobby resolves cleanly", bobbyPlan.text);

	// Local JAR missing-dep resolution must not try to download Sodium and must warn cleanly.
	const localDep = await api.resolveMissingJarDependencies([
		{ filename: "local-sodium-addon.jar", modMeta: { ok: true, modId: "local-addon", name: "Local Addon", externalDepends: ["sodium"], rawDepends: { sodium: "*" }, provides: [], embeddedIds: [] } }
	], { loader: "fabric", installed: [] });
	check(localDep.items.length === 0 && localDep.warnings.some((w) => /sodium/i.test(w)),
		"M13: resolveMissingJarDependencies skips Sodium and warns", JSON.stringify(localDep.warnings));
}

// Local imports use Java's already inspected metadata. Count API calls too, since
// satisfied imports must not contact Modrinth even for a project lookup.
{
	const localApi = loadApi();
	function localJar(modId, deps, extra = {}) {
		return {
			filename: modId + ".jar",
			modMeta: {
				modId, name: "Local " + modId, loader: "fabric",
				externalDepends: deps, rootExternalDepends: deps,
				rawDepends: Object.fromEntries(deps.map(id => [id, "*"])),
				provides: [], embeddedIds: [], allProvidedIds: [modId], ...extra
			}
		};
	}
	const initial = requestCount;
	const disabled = {
		filename: "stored.jar", projectType: "mod", modId: "stored", enabled: false, running: false,
		provides: ["alias"], embeddedIds: ["nested"]
	};
	const enable = await localApi.resolveMissingJarDependencies([localJar("consumer", ["stored", "nested", "alias"])],
		{ installed: [disabled] });
	check(enable.requiredInstalled?.length === 1 && enable.requiredInstalled[0].filename === disabled.filename
		&& !enable.items.length && !enable.missingUnresolved.length && requestCount === initial,
		"Local disabled provider is returned once without a request", JSON.stringify(enable));

	const batch = await localApi.resolveMissingJarDependencies([
		localJar("consumer", ["provider", "from-provider", "inside-provider", "self-alias", "bundled", "minecraft", "javafml"],
			{ provides: ["self-alias"], embeddedIds: ["bundled"] }),
		localJar("provider", [], { provides: ["from-provider"], embeddedIds: ["inside-provider"] })
	], { installed: [{ ...disabled, provides: ["from-provider"] }] });
	check(!batch.items.length && !batch.missingUnresolved.length && batch.requiredInstalled?.length === 0 && requestCount === initial,
		"Local batch registers later JARs, provided IDs and nested JARs before resolving", JSON.stringify(batch));
	const mixed = await localApi.resolveMissingJarDependencies([
		{ filename: "raw.jar", bytes: buildZip([{ name: "fabric.mod.json", data: JSON.stringify({
			schemaVersion: 1, id: "raw", version: "1", depends: { meta: "*", alias: "*", nested: "*" }
		}) }]) },
		{ filename: "meta.jar", modMeta: { modId: "meta" } }
	], { installed: [{ ...disabled, enabled: true, running: true }] });
	check(mixed.inspectedMods[0].ok && !mixed.items.length && !mixed.missingUnresolved.length
		&& !mixed.requiredInstalled?.length && requestCount === initial,
		"Raw JAR and compact metadata share enabled installed providers without network traffic", JSON.stringify(mixed));

	const softIds = ["sodium", "indium", "embeddium", "rubidium"];
	const skipped = await localApi.resolveMissingJarDependencies([localJar("visual", softIds)]);
	check(!skipped.items.length && !skipped.missingUnresolved.length && !skipped.incompatibleDeps?.length
		&& softIds.every(id => skipped.warnings.some(w => w.includes(id))) && requestCount === initial,
		"Local renderer dependencies including Sodium are skipped with warnings", JSON.stringify(skipped));
	const impossible = await localApi.resolveMissingJarDependencies([localJar("addon", ["iris", "vulkanmod"])]);
	check(!impossible.items.length && ["iris", "vulkanmod"].every(id => impossible.incompatibleDeps?.includes(id))
		&& requestCount === initial, "Local imports survive impossible requirements without downloads", JSON.stringify(impossible));
	const native = await localApi.resolveMissingJarDependencies([localJar("iris", ["fabric-api"]), localJar("normal", [])]);
	check(native.inspectedMods.length === 2 && native.incompatibleDeps.includes("iris") && !native.items.length
		&& requestCount === initial, "Impossible local JARs stay in the inspection results without pulling libraries", JSON.stringify(native));
	const before = jarDownloadCount;
	const blocked = await localApi.resolveMissingJarDependencies([localJar("addon", [UNLISTED_IRIS_ADDON.slug])]);
	check(!blocked.items.length && blocked.incompatibleDeps?.includes(IRIS_IMP.id) && jarDownloadCount === before,
		"Local resolution preflights an impossible transitive dependency before fetching its JAR", JSON.stringify(blocked));

	const leaf = project("localbase", {});
	version(leaf, "1.0", ["26.3"], { id: leaf.slug });
	const lib = project("locallibrary", {});
	version(lib, "2.0", ["26.3"], { id: lib.slug });
	version(lib, "1.0", ["26.3"], { id: lib.slug, depends: { localbase: "*" } });
	const resolved = await localApi.resolveMissingJarDependencies([
		localJar("consumer", [lib.slug], { rawDepends: { locallibrary: "<2.0" } })
	]);
	check(resolved.items.map(i => i.slug).join(",") === "localbase,locallibrary"
		&& resolved.items[1].versionNumber === "1.0" && resolved.items.every(i => i.isDependency)
		&& !resolved.missingUnresolved.length && !resolved.incompatibleDeps?.length,
		"Local metadata resolves a versioned dependency and its transitive library in order", JSON.stringify(resolved));
	const missing = await localApi.resolveMissingJarDependencies([localJar("consumer", ["nomodrinthmatch", lib.slug])]);
	check(missing.missingUnresolved.join(",") === "nomodrinthmatch" && missing.warnings.some(w => w.includes("nomodrinthmatch"))
		&& has(missing, lib.slug), "Unknown IDs are reported without losing other local dependencies", JSON.stringify(missing));
	const offline = loadApi(() => { throw new Error("Offline"); });
	const failedLookup = await offline.resolveMissingJarDependencies([localJar("consumer", ["unreachable", "alias"])],
		{ installed: [disabled] });
	check(!failedLookup.items.length && failedLookup.missingUnresolved.includes("unreachable")
		&& failedLookup.requiredInstalled[0]?.filename === disabled.filename && failedLookup.inspectedMods[0].modId === "consumer",
		"Offline lookup preserves the local mod and still recognizes a disabled provider", JSON.stringify(failedLookup));
}

// F: Fabric version predicates, checked directly against the resolver's matcher.
{
	const src = fs.readFileSync(MODRINTH_JS, "utf8");
	const from = src.indexOf("function parseFabricVersion");
	const to = src.indexOf("function pickMatchingDepVersion");
	const pctx = vm.createContext({});
	vm.runInContext(src.slice(from, to), pctx);
	const cases = [
		[">=1.1.0", "1.1.8-fabric-mc26.3", true], [">=1.1.8", "1.1.8-fabric-mc26.3", true],
		[">=26.3-3.6.30+refabricated", "26.3-3.6.31+refabricated", true], [">=26.3-3.6.30+refabricated", "1.20.1-2.5.8", false],
		[">=2.0.0", "1.9.4", false], ["~1.2.3", "1.2.9", true], ["~1.2.3", "1.3.0", false], ["^1.2.3", "1.9.0", true],
		["^1.2.3", "2.0.0", false], ["1.2.x", "1.2.7", true], ["1.2.x", "1.3.0", false], [["<1.0", ">=2.0"], "2.5", true],
		[">=1.0 <2.0", "2.0", false], [">=1.0.0-beta.2", "1.0.0-beta.10", true], [">=1.0.0", "1.0.0-beta.1", false],
		["*", "anything", true], [">=1.0", "1.1.8a", null],
	];
	const bad = cases.filter(([r, v, want]) => pctx.fabricVersionMatches(r, v) !== want).map(([r, v, want]) => JSON.stringify(r) + " vs " + v + " expected " + want);
	check(!bad.length, "F: Fabric version predicates match like Fabric Loader (" + cases.length + " cases)", bad.join("; "));
}

console.log("\nMODRINTH_DEPS: " + passed + " passed, " + failed + " failed");
process.exit(failed ? 1 : 0);
