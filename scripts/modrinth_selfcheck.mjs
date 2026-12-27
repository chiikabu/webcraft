#!/usr/bin/env node
/**
 * Comprehensive Modrinth, Modpack (.mrpack), and Batch Removal self-check.
 *
 * Modes:
 *   --baseline   Run checks that work on baseline + report pending Pass 1 requirements as INFO
 *   --strict     Require all Pass 1 Modrinth / Modpacks / .mrpack / Batch-Removal contracts to PASS
 *   --offline    Skip live https://api.modrinth.com network probes (use mock HTTP only)
 */

import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import zlib from "node:zlib";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, "..");
const MODRINTH_JS = path.join(REPO, "target_teavm_263", "wasm-gc", "minecraft-web-modrinth.js");
const MODS_JAVA_DIR = path.join(REPO, "target_teavm_263", "src", "main", "java", "net", "minecraft", "client", "web", "mods");

const args = new Set(process.argv.slice(2));
const STRICT = args.has("--strict");
const OFFLINE = args.has("--offline");

let passed = 0;
let failed = 0;
let warned = 0;
const failures = [];

function pass(name, detail = "") {
	passed++;
	console.log(`  [PASS] ${name}${detail ? " (" + detail + ")" : ""}`);
}

function fail(name, detail = "") {
	failed++;
	const msg = `${name}${detail ? ": " + detail : ""}`;
	failures.push(msg);
	console.error(`  [FAIL] ${msg}`);
}

function warn(name, detail = "") {
	warned++;
	console.log(`  [WARN] ${name}${detail ? " (" + detail + ")" : ""}`);
}

function check(cond, name, detail = "", strictOnly = false) {
	if (cond) {
		pass(name, detail);
	} else if (strictOnly && !STRICT) {
		warn(name + " [pending Pass 1]", detail);
	} else {
		fail(name, detail);
	}
}

// =========================================================================
// Minimal ZIP builder for synthetic .mrpack and .jar fixtures
// =========================================================================
function crc32(buf) {
	let crc = 0xffffffff;
	for (let i = 0; i < buf.length; i++) {
		crc ^= buf[i];
		for (let b = 0; b < 8; b++) {
			crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0);
		}
	}
	return (crc ^ 0xffffffff) >>> 0;
}

function buildZip(entries) {
	// entries: [{ name: string, data: Buffer|Uint8Array|string, deflate?: boolean }]
	const localParts = [];
	const centralParts = [];
	let offset = 0;

	for (const e of entries) {
		const nameBuf = Buffer.from(e.name, "utf8");
		const raw = Buffer.isBuffer(e.data)
			? e.data
			: e.data instanceof Uint8Array
				? Buffer.from(e.data)
				: Buffer.from(String(e.data), "utf8");
		const method = e.deflate ? 8 : 0;
		const comp = e.deflate ? zlib.deflateRawSync(raw) : raw;
		const crc = crc32(raw);

		const lh = Buffer.alloc(30);
		lh.writeUInt32LE(0x04034b50, 0);
		lh.writeUInt16LE(20, 4);
		lh.writeUInt16LE(0, 6);
		lh.writeUInt16LE(method, 8);
		lh.writeUInt16LE(0, 10);
		lh.writeUInt16LE(0, 12);
		lh.writeUInt32LE(crc, 14);
		lh.writeUInt32LE(comp.length, 18);
		lh.writeUInt32LE(raw.length, 22);
		lh.writeUInt16LE(nameBuf.length, 26);
		lh.writeUInt16LE(0, 28);

		localParts.push(lh, nameBuf, comp);

		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0);
		ch.writeUInt16LE(20, 4);
		ch.writeUInt16LE(20, 6);
		ch.writeUInt16LE(0, 8);
		ch.writeUInt16LE(method, 10);
		ch.writeUInt16LE(0, 12);
		ch.writeUInt16LE(0, 14);
		ch.writeUInt32LE(crc, 16);
		ch.writeUInt32LE(comp.length, 20);
		ch.writeUInt32LE(raw.length, 24);
		ch.writeUInt16LE(nameBuf.length, 28);
		ch.writeUInt16LE(0, 30);
		ch.writeUInt16LE(0, 32);
		ch.writeUInt16LE(0, 34);
		ch.writeUInt16LE(0, 36);
		ch.writeUInt32LE(0, 38);
		ch.writeUInt32LE(offset, 42);

		centralParts.push(ch, nameBuf);
		offset += lh.length + nameBuf.length + comp.length;
	}

	const centralBuf = Buffer.concat(centralParts);
	const eocd = Buffer.alloc(22);
	eocd.writeUInt32LE(0x06054b50, 0);
	eocd.writeUInt16LE(0, 4);
	eocd.writeUInt16LE(0, 6);
	eocd.writeUInt16LE(entries.length, 8);
	eocd.writeUInt16LE(entries.length, 10);
	eocd.writeUInt32LE(centralBuf.length, 12);
	eocd.writeUInt32LE(offset, 16);
	eocd.writeUInt16LE(0, 20);

	return Buffer.concat([...localParts, centralBuf, eocd]);
}

function sha1Hex(buf) {
	return crypto.createHash("sha1").update(buf).digest("hex");
}

function sha512Hex(buf) {
	return crypto.createHash("sha512").update(buf).digest("hex");
}

// =========================================================================
// Load minecraft-web-modrinth.js inside a controlled VM sandbox
// =========================================================================
function loadModrinthSandbox(customFetch) {
	const src = fs.readFileSync(MODRINTH_JS, "utf8");
	const recordedUrls = [];
	const sandboxFetch = async (url, init) => {
		const urlStr = String(url);
		recordedUrls.push(urlStr);
		if (customFetch) {
			return customFetch(urlStr, init);
		}
		return globalThis.fetch(urlStr, init);
	};

	const ctxObj = {
		console,
		setTimeout,
		clearTimeout,
		setInterval,
		clearInterval,
		URL,
		URLSearchParams,
		TextEncoder,
		TextDecoder,
		Uint8Array,
		Int8Array,
		Uint16Array,
		Int32Array,
		Uint32Array,
		Float32Array,
		Float64Array,
		ArrayBuffer,
		DataView,
		Promise,
		Map,
		Set,
		WeakMap,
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
		parseInt,
		parseFloat,
		isNaN,
		isFinite,
		encodeURIComponent,
		decodeURIComponent,
		atob: (s) => Buffer.from(s, "base64").toString("binary"),
		btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		crypto: globalThis.crypto,
		fetch: sandboxFetch,
		AbortController: globalThis.AbortController,
		DecompressionStream: globalThis.DecompressionStream,
		ReadableStream: globalThis.ReadableStream,
		Response: globalThis.Response,
		Headers: globalThis.Headers,
		navigator: { userAgent: "Mozilla/5.0 (Windows NT 10.0)", hardwareConcurrency: 8, deviceMemory: 8 },
		location: { href: "https://localhost:8000/", protocol: "https:", hostname: "localhost" },
	};
	ctxObj.globalThis = ctxObj;
	ctxObj.window = ctxObj;
	ctxObj.self = ctxObj;

	const ctx = vm.createContext(ctxObj);
	vm.runInContext(src, ctx, { filename: "minecraft-web-modrinth.js" });
	return {
		api: ctxObj.MinecraftWebModrinth,
		ctx: ctxObj,
		recordedUrls,
		src,
	};
}

// =========================================================================
// 1. Static safety & export contract checks
// =========================================================================
console.log("=== 1. Modrinth JS Static & Safety Checks ===");
const rawJs = fs.readFileSync(MODRINTH_JS, "utf8");
check(!rawJs.toLowerCase().includes("</script"), "modrinth_no_close_script");
check(!rawJs.includes("<!--"), "modrinth_no_html_comment");
check(!rawJs.includes("]]>"), "modrinth_no_cdata_end");
check(!/\.innerHTML\b/.test(rawJs), "modrinth_no_innerHTML");

// =========================================================================
// 2. Mocked Facet / Search / Pagination / Modpack Contract Tests
// =========================================================================
console.log("=== 2. Mocked Search, Facets, Pagination & Modpack Contract Tests ===");

const mockSearchHandler = async (urlStr) => {
	const u = new URL(urlStr);
	if (u.pathname === "/v2/search") {
		const q = u.searchParams.get("query") || "";
		const facets = u.searchParams.get("facets") || "[]";
		const offset = Number(u.searchParams.get("offset") || 0);
		const limit = Number(u.searchParams.get("limit") || 20);
		const isPack = facets.includes("project_type:modpack");
		const isRp = facets.includes("project_type:resourcepack");
		const pType = isPack ? "modpack" : (isRp ? "resourcepack" : "mod");
		const hits = [];
		if (pType === "mod" && offset === 0 && q === "__impossible_mix__") {
			hits.push(
				{ project_id: "bQhBuv7x", slug: "rinku", title: "Rinku", project_type: "mod", versions: ["26.3"], categories: ["fabric"] },
				{ project_id: "AANobbMI", slug: "sodium", title: "Sodium", description: "Native renderer", author: "jellysquid3", project_type: "mod", icon_url: "", downloads: 999999, follows: 10000, latest_version: "v_sod", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "required", server_side: "unsupported" },
				{ project_id: "YL57xq9U", slug: "iris", title: "Iris Shaders", description: "Native shaders", author: "coderbot", project_type: "mod", icon_url: "", downloads: 888888, follows: 9000, latest_version: "v_iris", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "required", server_side: "unsupported" },
				{ project_id: "uCdwusMi", slug: "distanthorizons", title: "Distant Horizons", description: "LOD", author: "seibel", project_type: "mod", icon_url: "", downloads: 777777, follows: 8000, latest_version: "v_dh", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "required", server_side: "optional" },
				{ project_id: "gvQqBUqZ", slug: "lithium", title: "Lithium", description: "Perf", author: "jellysquid3", project_type: "mod", icon_url: "", downloads: 666666, follows: 7000, latest_version: "v_li", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "optional", server_side: "required" }
			);
		} else if (pType === "mod" && offset === 0 && q === "__impossible_page0__") {
			hits.push(
				{ project_id: "AANobbMI", slug: "sodium", title: "Sodium", description: "Native renderer", author: "jellysquid3", project_type: "mod", icon_url: "", downloads: 999999, follows: 10000, latest_version: "v_sod", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "required", server_side: "unsupported" },
				{ project_id: "YL57xq9U", slug: "iris", title: "Iris Shaders", description: "Native shaders", author: "coderbot", project_type: "mod", icon_url: "", downloads: 888888, follows: 9000, latest_version: "v_iris", versions: ["26.3"], categories: ["fabric"], display_categories: ["optimization"], client_side: "required", server_side: "unsupported" }
			);
		} else {
			for (let i = 0; i < Math.min(limit, 5); i++) {
				const idx = offset + i;
				hits.push({
					project_id: (isPack ? "pack" : (isRp ? "rp" : "mod")) + "_" + idx,
					slug: (isPack ? "sample-pack-" : (isRp ? "sample-rp-" : "sample-mod-")) + idx,
					title: (isPack ? "Sample Pack " : (isRp ? "Sample RP " : "Sample Mod ")) + idx + (q ? " [" + q + "]" : ""),
					description: "Synthetic hit #" + idx,
					author: "tester",
					project_type: pType,
					icon_url: "",
					downloads: 10000 - idx * 100,
					follows: 500 - idx,
					latest_version: "ver_" + idx,
					versions: ["1.21.4", "26.1", "26.3"],
					categories: isPack ? ["fabric", "optimization"] : (isRp ? ["vanilla-like", "16x"] : ["fabric", "utility"]),
					display_categories: isRp ? ["vanilla-like", "16x"] : ["optimization"],
					client_side: "required",
					server_side: "optional",
				});
			}
		}
		const payload = JSON.stringify({
			hits,
			offset,
			limit,
			total_hits: 250,
		});
		return new Response(payload, { status: 200, headers: { "content-type": "application/json" } });
	}
	return new Response(JSON.stringify({ error: "not_found", path: u.pathname }), {
		status: 404,
		headers: { "content-type": "application/json" },
	});
};

const { api: mockApi, recordedUrls } = loadModrinthSandbox(mockSearchHandler);
check(!!mockApi && typeof mockApi.search === "function", "modrinth_api_exports", Object.keys(mockApi || {}).length + " exports");

try {
	// Test broad mod search + pagination
	const page0 = await mockApi.search({ query: "sodium", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 0, limit: 20 });
	const page1 = await mockApi.search({ query: "sodium", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 20, limit: 20 });
	check(page0.hits.length > 0 && page0.totalHits === 250, "mock_mod_search_page0", `hits=${page0.hits.length} total=${page0.totalHits}`);
	const ids0 = new Set(page0.hits.map((h) => h.id));
	const overlap = page1.hits.filter((h) => ids0.has(h.id));
	check(page1.hits.length > 0 && overlap.length === 0, "mock_pagination_disjoint", `page1=${page1.hits.length} overlap=${overlap.length}`);

	// Check URL facet encoding for modpack search!
	recordedUrls.length = 0;
	const packRes = await mockApi.search({ query: "", projectType: "modpack", mcVersion: "any", sort: "downloads", offset: 0, limit: 20 });
	const packUrl = recordedUrls[recordedUrls.length - 1] || "";
	const decodedPackUrl = decodeURIComponent(packUrl);
	check(
		decodedPackUrl.includes("project_type:modpack"),
		"mock_modpack_search_facet",
		`url=${decodedPackUrl}`,
		true,
	);
	check(
		packRes.hits.length > 0 && packRes.hits[0].projectType === "modpack",
		"mock_modpack_search_results",
		`type=${packRes.hits[0]?.projectType}`,
		true,
	);

	// Check URL facet encoding for resourcepack search with category + MC version!
	recordedUrls.length = 0;
	const rpRes = await mockApi.search({ query: "", projectType: "resourcepack", mcVersion: "26.3", category: "vanilla-like", sort: "downloads", offset: 0, limit: 20 });
	const rpUrl = recordedUrls[recordedUrls.length - 1] || "";
	const decodedRpUrl = decodeURIComponent(rpUrl);
	check(
		decodedRpUrl.includes("project_type:resourcepack")
			&& decodedRpUrl.includes("categories:vanilla-like")
			&& decodedRpUrl.includes("versions:26.3"),
		"mock_resourcepack_search_facet",
		`url=${decodedRpUrl}`,
		true,
	);
	check(
		rpRes.hits.length > 0 && rpRes.hits[0].projectType === "resourcepack",
		"mock_resourcepack_search_results",
		`type=${rpRes.hits[0]?.projectType}`,
		true,
	);

	// Check impossible mods are filtered out of search while blanket-patched / compatible mods & nextOffset stay intact.
	const mixRes = await mockApi.search({ query: "__impossible_mix__", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 0, limit: 20 });
	const mixSlugs = mixRes.hits.map((h) => h.slug);
	check(
		!mixSlugs.includes("sodium") && !mixSlugs.includes("iris") && !mixSlugs.includes("rinku")
			&& mixSlugs.includes("distanthorizons") && mixSlugs.includes("lithium")
			&& mixRes.nextOffset === 5,
		"mock_impossible_mods_filtered_preserve_pagination",
		`slugs=${mixSlugs.join(",")} nextOffset=${mixRes.nextOffset}`,
		true,
	);
	check(
		mockApi.isImpossibleMod("sodium") && mockApi.isImpossibleMod("vulkanmod") && mockApi.isImpossibleMod("physicsmod")
			&& !mockApi.isImpossibleMod("distanthorizons") && !mockApi.isImpossibleMod("bobby")
			&& !mockApi.isImpossibleMod("lithium") && !mockApi.isImpossibleMod("vivecraft", "wGoQDPN5"),
		"mock_impossible_mod_classifier",
		"verified impossible vs blanket-patched & vivecraft",
		true,
	);
	const nativeProjects = [
		["xtym7fz7", "se-leafculling", "seleafculling"],
		["vqqx0QiE", "sodium-extras", "sodium_extras"],
		["ONZm0H7Y", "better-block-entities", "betterblockentities"],
		["ndHYMY2K", "iris-flw-compat", "irisflw"],
		["BzHgFoGz", "colorwheel"],
		["G922NeHS", "watermedia"],
		["4997XcoK", "watermedia-binaries", "watermedia_binaries"],
		["yv6sGJzN", "iris-shader-folder", "iris_shader_folder"],
		["G8yJPRdl", "sodium-core-shader-support", "sodiumcoreshadersupport"],
		["nSRLvOHG", "fism", "fastershadowmapper"],
		["696WgnvT", "sodium-extra-information", "sodiumextrainformation"],
		["WTVzusYD", "reflex-antilag", "reflex"],
		["iVSjpXol", "sodium-fullbright"],
		["tu2FohxL", "better-sodium-video-settings-button", "bsvsb"],
		["bkAgg84v", "irissearch", "iris_search"],
		["iuZL1bXB", "not-enough-vulkan"],
		["qtPMklut", "c2me-ocl", "c2me-opts-accel-opencl"],
		["rYeGeBaO", "beryl"],
		["yUGpMO4t", "ggtu", "resolutionscaler"],
		["XTzhksrl", "waygl"],
		["bQhBuv7x", "rinku"],
		["2Q6jUEQa", "glfw-x11-fix", "glfw_x11_fix"],
		["9eGKb6K1", "simple-voice-chat", "voicechat"],
		["1bZhdhsH", "plasmo-voice", "plasmovoice"],
		["k2ZPuTBm", "essential", "essential-mod"],
		["T9PomCSv", "sable", "sable-rapier"],
		["ectCH3sk", "auto-sable-physics"],
		["oWaK0Q19", "create-aeronautics"],
		["V5ujR2yw", "valkyrien-skies", "valkyrienskies"],
		["qANg5Jrr", "e4mc", "e4mc-minecraft"],
		["DFqQfIBR", "craftpresence", "craft-presence"],
		["ObXSoyrn", "simple-discord-rpc", "simplerpc"],
		["lR1OCEJP", "discord-rich-presence"],
		["gglzOxJ8", "vulkanmod-extra"],
	];
	for (const [id, slug, alias] of nativeProjects) {
		const reason = mockApi.getImpossibleModReason(slug);
		check(reason && mockApi.getImpossibleModReason("", id) === reason
			&& (!alias || mockApi.getImpossibleModReason(alias) === reason),
			"mock_native_" + slug, [id, slug, alias].filter(Boolean).join(" / "), true);
	}
	const supported = ["continuity", "particle-rain", "entity-model-features", "entity-texture-features",
		"replaymod", "flashback", "distanthorizons", "bobby", "vivecraft", "create-fly"];
	check(supported.every((slug) => !mockApi.isImpossibleMod(slug)), "mock_supported_mods", supported.join(", "), true);
	// When an entire search page is filtered out as impossible while more hits exist, auto-advance to next page.
	const advRes = await mockApi.search({ query: "__impossible_page0__", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 0, limit: 20 });
	check(
		advRes.hits.length > 0 && advRes.hits.every((h) => !mockApi.isImpossibleMod(h.slug, h.id)) && advRes.nextOffset > 2,
		"mock_impossible_full_page_auto_advances",
		`hits=${advRes.hits.length} nextOffset=${advRes.nextOffset}`,
		true,
	);
} catch (err) {
	fail("mock_search_suite_threw", String(err && err.stack ? err.stack : err));
}

// =========================================================================
// 3. Synthetic .mrpack Parsing, Hash Verification & Path-Traversal Security
// =========================================================================
console.log("=== 3. Synthetic .mrpack Parsing & Security Checks ===");
// Alternate dynamic and fixed trees to catch stale counts or lookup entries.
const varied = Buffer.alloc(192 * 1024);
let seed = 731;
for (let i = 0; i < varied.length; i++) {
	seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
	varied[i] = (seed >>> 24) & (i < 65536 ? 63 : 15);
}
for (const strategy of [zlib.constants.Z_DEFAULT_STRATEGY, zlib.constants.Z_FIXED, zlib.constants.Z_HUFFMAN_ONLY]) {
	const compressed = zlib.deflateRawSync(varied, { strategy });
	const bytes = mockApi._crypto.inflateRaw(compressed, varied.length);
	check(varied.equals(Buffer.from(bytes)), "inflate_reused_trees_" + strategy, "multiblock DEFLATE", true);
}
const modABytes = buildZip([
	{
		name: "fabric.mod.json",
		data: JSON.stringify({
			schemaVersion: 1,
			id: "pack_mod_a",
			version: "1.0.0",
			name: "Pack Mod A",
			environment: "*",
			depends: { fabricloader: ">=0.16.0" },
		}),
		deflate: true,
	},
]);
const modBServerOnlyBytes = buildZip([
	{
		name: "fabric.mod.json",
		data: JSON.stringify({
			schemaVersion: 1,
			id: "server_only_mod",
			version: "1.0.0",
			name: "Server Only Mod",
			environment: "server",
		}),
		deflate: true,
	},
]);

const mrpackIndex = {
	formatVersion: 1,
	game: "minecraft",
	versionId: "1.2.3",
	name: "SelfCheck Test Modpack",
	summary: "Synthetic modpack verifying overrides, env filtering, hashes, and traversal guard",
	dependencies: {
		minecraft: "26.3",
		"fabric-loader": "0.16.10",
	},
	files: [
		{
			path: "mods/pack_mod_a-1.0.0.jar",
			hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
			env: { client: "required", server: "optional" },
			downloads: ["https://cdn.modrinth.com/data/packA/versions/v1/pack_mod_a-1.0.0.jar"],
			fileSize: modABytes.length,
		},
		{
			path: "mods/server_only_mod-1.0.0.jar",
			hashes: { sha1: sha1Hex(modBServerOnlyBytes), sha512: sha512Hex(modBServerOnlyBytes) },
			env: { client: "unsupported", server: "required" },
			downloads: ["https://cdn.modrinth.com/data/srvB/versions/v1/server_only_mod-1.0.0.jar"],
			fileSize: modBServerOnlyBytes.length,
		},
		{
			path: "../escape_attempt.jar",
			hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
			env: { client: "required", server: "optional" },
			downloads: ["https://cdn.modrinth.com/data/evil/versions/v1/evil.jar"],
			fileSize: modABytes.length,
		},
	],
};

const syntheticMrpack = buildZip([
	{ name: "modrinth.index.json", data: JSON.stringify(mrpackIndex), deflate: true },
	{ name: "overrides/config/test_mod.json", data: '{"enabled":true}', deflate: true },
	{ name: "overrides/config/shared.json", data: '{"from":"overrides"}', deflate: true },
	{ name: "client-overrides/config/shared.json", data: '{"from":"client-overrides"}', deflate: true },
	{ name: "client-overrides/options.txt", data: "gamma:1.0\n", deflate: true },
	{ name: "overrides/resourcepacks/tiny_pack.zip", data: buildZip([{ name: "pack.mcmeta", data: '{"pack":{"pack_format":46}}' }]), deflate: false },
	{ name: "overrides/../../evil_escape.txt", data: "pwned", deflate: true },
	{ name: "overrides\\..\\..\\win_escape.txt", data: "pwned", deflate: true },
	{ name: "overrides/C:/Windows/evil.dll", data: "pwned", deflate: true },
	{ name: "overrides/config/null\x00byte.json", data: "pwned", deflate: true },
]);

const mrpackParserFn =
	mockApi &&
	(mockApi.parseMrpack ||
		mockApi.inspectMrpack ||
		mockApi.parseModpackArchive ||
		mockApi.inspectModpackArchive ||
		mockApi.extractMrpack);

check(typeof mrpackParserFn === "function", "mrpack_parser_exported", typeof mrpackParserFn, true);

if (typeof mrpackParserFn === "function") {
	try {
		const parsed = await mrpackParserFn(new Uint8Array(syntheticMrpack), "test-pack.mrpack");
		check(parsed && parsed.ok !== false, "mrpack_parse_ok", JSON.stringify({ name: parsed?.name, files: parsed?.files?.length, overrides: parsed?.overrides?.length }));
		const files = Array.isArray(parsed?.files) ? parsed.files : [];
		const hasClientMod = files.some((f) => String(f.path || f.filename || "").includes("pack_mod_a"));
		const hasServerOnly = files.some(
			(f) => String(f.path || f.filename || "").includes("server_only_mod") && f.clientSide !== "unsupported" && !f.skipped,
		);
		const hasEscapeFile = files.some((f) => String(f.path || "").includes(".."));
		check(hasClientMod, "mrpack_includes_client_required_mod");
		check(!hasServerOnly, "mrpack_filters_client_unsupported_mod", "server-only mod must be excluded or flagged skipped");
		check(!hasEscapeFile, "mrpack_rejects_file_path_traversal");

		const overrides = Array.isArray(parsed?.overrides) ? parsed.overrides : [];
		const hasConfigOverride = overrides.some((o) => String(o.path || o.targetPath || "").includes("config/test_mod.json"));
		const hasClientOverride = overrides.some((o) => String(o.path || o.targetPath || "").includes("options.txt"));
		const hasEscapeOverride = overrides.some((o) => {
			const p = String(o.path || o.targetPath || "");
			return p.includes("..") || p.includes("evil_escape") || p.includes("win_escape") || p.includes("Windows") || p.includes("\x00");
		});
		const sharedOv = overrides.find((o) => String(o.path || o.targetPath || "") === "config/shared.json");
		const sharedWins = !!(sharedOv && (sharedOv.source === "client-overrides" || String(sharedOv.zipEntryName || "").startsWith("client-overrides/")));
		check(hasConfigOverride, "mrpack_extracts_overrides_config", `overrides=${overrides.length}`);
		check(hasClientOverride, "mrpack_extracts_client_overrides");
		check(sharedWins, "mrpack_client_overrides_win_over_overrides", JSON.stringify(sharedOv));
		check(!hasEscapeOverride, "mrpack_blocks_override_path_traversal_and_drive_and_null");
	} catch (err) {
		fail("mrpack_parser_threw", String(err && err.stack ? err.stack : err));
	}
}

// Host allowlist spoofing, plain HTTP, mirror failover, and cross-host redirect checks
try {
	const spoofSandbox = loadModrinthSandbox(async (urlStr) => {
		if (urlStr.includes("mirror1")) {
			return new Response("server err", { status: 500 });
		}
		if (urlStr.includes("mirror2")) {
			return new Response(modABytes, { status: 200 });
		}
		if (urlStr.includes("open-redirect")) {
			const r = new Response(modABytes, { status: 200 });
			Object.defineProperty(r, "url", { value: "https://evil.attacker.com/hijacked.jar" });
			return r;
		}
		return new Response(modABytes, { status: 200 });
	});
	// 1. Subdomain spoofing MUST be rejected
	let spoofBlocked = false;
	try {
		await spoofSandbox.api.downloadFile("https://cdn.modrinth.com.evil.com/data/x/v/a.jar", null, sha1Hex(modABytes), "");
	} catch (e) { spoofBlocked = true; }
	check(spoofBlocked, "download_blocks_subdomain_spoof_host");

	// 2. Plain HTTP MUST be rejected
	let httpBlocked = false;
	try {
		await spoofSandbox.api.downloadFile("http://cdn.modrinth.com/data/x/v/a.jar", null, sha1Hex(modABytes), "");
	} catch (e) { httpBlocked = true; }
	check(httpBlocked, "download_blocks_plain_http");

	// 3. Mirror failover: mirror1 500 -> mirror2 200 with valid SHA-512 succeeds
	if (typeof spoofSandbox.api.downloadFiles === "function") {
		const resList = await spoofSandbox.api.downloadFiles(
			[{
				filename: "pack_mod_a.jar",
				downloads: [
					"https://cdn.modrinth.com/data/x/v/mirror1.jar",
					"https://cdn.modrinth.com/data/x/v/mirror2.jar",
				],
				sha1: sha1Hex(modABytes),
				sha512: sha512Hex(modABytes),
			}],
			null,
			{ requireHash: true },
		);
		check(Array.isArray(resList) && resList[0] && resList[0].ok === true, "download_mirror_failover_succeeds", JSON.stringify(resList && resList[0] && resList[0].error));

		// 4. Missing hash with requireHash: true MUST reject
		const noHashList = await spoofSandbox.api.downloadFiles(
			[{ filename: "nohash.jar", fileUrl: "https://cdn.modrinth.com/data/x/v/mirror2.jar", sha1: "", sha512: "" }],
			null,
			{ requireHash: true },
		);
		check(Array.isArray(noHashList) && noHashList[0] && noHashList[0].ok === false, "download_requireHash_rejects_missing_hash", noHashList && noHashList[0] && noHashList[0].error);
	}

	// 5. Cross-host redirect check on directHttpGet
	let redirectBlocked = false;
	try {
		await spoofSandbox.api.downloadFile("https://cdn.modrinth.com/data/x/v/open-redirect.jar", null, sha1Hex(modABytes), "");
	} catch (e) {
		redirectBlocked = true;
	}
	check(redirectBlocked, "download_blocks_cross_host_redirect_to_evil_domain", "directHttpGet must verify resp.url against isAllowedUrl after redirect", true);
} catch (err) {
	fail("security_download_suite_threw", String(err && err.stack ? err.stack : err));
}

// Also verify download hash mismatch rejection on mockApi.downloadFile
try {
	const tamperedSandbox = loadModrinthSandbox(async () => {
		return new Response(Buffer.from("CORRUPTED_JAR_BYTES"), {
			status: 200,
			headers: { "content-type": "application/java-archive" },
		});
	});
	let rejected = false;
	try {
		await tamperedSandbox.api.downloadFile(
			"https://cdn.modrinth.com/data/test/versions/v1/test.jar",
			null,
			sha1Hex(modABytes),
			sha512Hex(modABytes),
		);
	} catch (e) {
		rejected = /sha|hash|checksum|mismatch|integrity/i.test(String(e && e.message ? e.message : e));
	}
	check(rejected, "download_rejects_corrupt_sha1_sha512");
} catch (err) {
	fail("download_hash_check_threw", String(err));
}

// =========================================================================
// 3b. Pass 2 Adversarial Tests: Range Peek, Non-Range 200 Fallback, Dedup,
//     Omitted env.server, Strict Modpack SHA Abort, Thumbnail Queue Cancel
// =========================================================================
console.log("=== 3b. Pass 2 Modpack Range Peek, Dedup, Integrity Abort & Thumbnail Queue ===");
try {
	// 1. Omitted env.server MUST stay "" (NOT falsely stamped as "required")
	const omittedEnvIndex = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "2.0.0",
		name: "Omitted Env Server Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.16.10" },
		files: [{
			path: "mods/lithium-client.jar",
			hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
			env: { client: "required" }, // NO env.server key!
			downloads: ["https://cdn.modrinth.com/data/gvQqBUqZ/versions/v1/lithium-client.jar"],
			fileSize: modABytes.length,
		}],
	};
	const omittedZip = buildZip([
		{ name: "modrinth.index.json", data: Buffer.from(JSON.stringify(omittedEnvIndex)), deflate: true },
		{ name: "overrides/big_blob.bin", data: Buffer.alloc(300 * 1024, 0x42), deflate: false }, // 300 KB > 128 KB Range tail cap!
	]);
	const parsedOmit = mockApi.parseMrpack(omittedZip, "omitted.mrpack");
	check(parsedOmit.ok && parsedOmit.clientFiles.length === 1 && parsedOmit.clientFiles[0].envServer === "",
		"pass2_mrpack_omitted_env_server_stays_empty", JSON.stringify(parsedOmit.clientFiles && parsedOmit.clientFiles[0] && parsedOmit.clientFiles[0].envServer));

	// 2. Fast HTTP 206 Range peek reads only tiny slices (<20 KB) of a 300+ KB .mrpack
	let rangeBytesServed = 0;
	const rangeSandbox = loadModrinthSandbox(async (urlStr, opts) => {
		const rHdr = opts && opts.headers && (opts.headers["Range"] || opts.headers["range"]);
		if (rHdr && /^bytes=(\d+)-(\d+)$/.test(rHdr)) {
			const m = /^bytes=(\d+)-(\d+)$/.exec(rHdr);
			const s = parseInt(m[1], 10);
			const e = Math.min(omittedZip.length - 1, parseInt(m[2], 10));
			const slice = omittedZip.subarray(s, e + 1);
			rangeBytesServed += slice.length;
			return new Response(slice, {
				status: 206,
				headers: {
					"content-type": "application/octet-stream",
					"content-range": `bytes ${s}-${e}/${omittedZip.length}`,
					"content-length": String(slice.length),
				},
			});
		}
		rangeBytesServed += omittedZip.length;
		return new Response(omittedZip, { status: 200 });
	});
	const rangeSum = await rangeSandbox.api.inspectModpackVersion(
		"https://cdn.modrinth.com/data/test/versions/v1/omitted.mrpack",
		sha1Hex(omittedZip), sha512Hex(omittedZip), "omitted.mrpack", omittedZip.length,
	);
	check(rangeSum && rangeSum.ok && rangeSum.modCount === 1 && rangeBytesServed < 70000,
		"pass2_range_peek_206_reads_minimal_bytes", `served=${rangeBytesServed}/${omittedZip.length}B mods=${rangeSum && rangeSum.modCount}`);

	// 3. ADVERSARIAL: Server ignores Range header and returns HTTP 200 with 300 KB .mrpack (> 128 KB tail cap)!
	//    inspectModpackVersion MUST fall back cleanly to full download instead of failing with "response too large"!
	const noRangeSandbox = loadModrinthSandbox(async () => {
		return new Response(omittedZip, {
			status: 200,
			headers: { "content-type": "application/octet-stream", "content-length": String(omittedZip.length) },
		});
	});
	let noRangeOk = false;
	let noRangeDetail = "";
	try {
		const fallbackSum = await noRangeSandbox.api.inspectModpackVersion(
			"https://cdn.modrinth.com/data/test/versions/v2/omitted.mrpack",
			sha1Hex(omittedZip), sha512Hex(omittedZip), "omitted.mrpack", omittedZip.length,
		);
		noRangeOk = !!(fallbackSum && fallbackSum.ok && fallbackSum.modCount === 1);
		noRangeDetail = `modCount=${fallbackSum && fallbackSum.modCount}`;
	} catch (e) {
		noRangeDetail = String(e && e.message ? e.message : e);
	}
	check(noRangeOk, "pass2_range_ignored_200_falls_back_cleanly_on_gt_128kb_pack", noRangeDetail, true);

	// 4. Strict integrity abort in prepareModpackInstall when ANY mod fails SHA verification
	const corruptModpackSandbox = loadModrinthSandbox(async () => {
		return new Response(Buffer.from("TAMPERED_MOD_BYTES"), { status: 200 });
	});
	let abortedIntegrity = false;
	let abortMsg = "";
	try {
		await corruptModpackSandbox.api.prepareModpackInstall(omittedZip, "omitted.mrpack", {});
	} catch (e) {
		abortMsg = String(e && e.message ? e.message : e);
		abortedIntegrity = /integrity check failed|sha|hash/i.test(abortMsg);
	}
	check(abortedIntegrity, "pass2_prepare_modpack_aborts_on_sha_mismatch", abortMsg, true);

	// 5. Concurrent download deduplication (downloadInflight): 2 parallel calls -> 1 fetch!
	let dedupFetches = 0;
	const dedupSandbox = loadModrinthSandbox(async () => {
		dedupFetches++;
		await new Promise((r) => setTimeout(r, 40));
		return new Response(modABytes, { status: 200 });
	});
	const dlUrl = "https://cdn.modrinth.com/data/dedup/versions/v1/dedup.jar";
	const [d1, d2] = await Promise.all([
		dedupSandbox.api.downloadFile(dlUrl, null, sha1Hex(modABytes), ""),
		dedupSandbox.api.downloadFile(dlUrl, null, sha1Hex(modABytes), ""),
	]);
	check(dedupFetches === 1 && d1.length === modABytes.length && d2.length === modABytes.length,
		"pass2_concurrent_download_deduplicated", `fetches=${dedupFetches} len=${d1.length}`);

	// 6. Thumbnail queue concurrency cap & cancelPendingThumbnails()
	let thumbActiveNow = 0;
	let thumbPeak = 0;
	const thumbResolvers = [];
	const thumbSandbox = loadModrinthSandbox(async () => {
		thumbActiveNow++;
		if (thumbActiveNow > thumbPeak) thumbPeak = thumbActiveNow;
		return await new Promise((resolve) => {
			thumbResolvers.push(() => {
				thumbActiveNow--;
				resolve(new Response(Buffer.from([0x89, 0x50, 0x4E, 0x47]), { status: 404 }));
			});
		});
	});
	const thumbPs = [];
	for (let ti = 0; ti < 8; ti++) {
		thumbPs.push(
			thumbSandbox.api.fetchThumbnailRgba(`https://cdn.modrinth.com/data/p${ti}/icon.png`, 64)
				.then(() => "ok", (e) => String(e && e.message || e)),
		);
	}
	await new Promise((r) => setTimeout(r, 25));
	const droppedCount = thumbSandbox.api.cancelPendingThumbnails();
	while (thumbResolvers.length) thumbResolvers.shift()();
	const thumbOutcomes = await Promise.all(thumbPs);
	const cancelledCount = thumbOutcomes.filter((o) => /cancelled/i.test(o)).length;
	check(thumbPeak <= 4 && droppedCount >= 4 && cancelledCount >= 4,
		"pass2_thumbnail_queue_bounded_and_cancellable", `peak=${thumbPeak} dropped=${droppedCount} cancelled=${cancelledCount}`);

	// 7. Pass 3: Duplicate case-insensitive .mrpack relPath deduplication (last entry wins!)
	const dupPathIndex = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "3.0.0",
		name: "Duplicate Path Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.16.10" },
		files: [
			{
				path: "mods/Lithium.jar",
				hashes: { sha1: sha1Hex(Buffer.from("OLD_V1")), sha512: sha512Hex(Buffer.from("OLD_V1")) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/gvQqBUqZ/versions/v1/Lithium.jar"],
				fileSize: 6,
			},
			{
				path: "mods/lithium.jar",
				hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/gvQqBUqZ/versions/v2/lithium.jar"],
				fileSize: modABytes.length,
			},
		],
	};
	const dupZip = buildZip([{ name: "modrinth.index.json", data: Buffer.from(JSON.stringify(dupPathIndex)), deflate: true }]);
	const parsedDup = mockApi.parseMrpack(dupZip, "dup.mrpack");
	check(parsedDup.ok && parsedDup.clientFiles.length === 1 && parsedDup.clientFiles[0].sha1 === sha1Hex(modABytes),
		"pass3_mrpack_case_insensitive_duplicate_path_dedup_last_wins",
		`count=${parsedDup.clientFiles && parsedDup.clientFiles.length} sha1=${parsedDup.clientFiles && parsedDup.clientFiles[0] && parsedDup.clientFiles[0].sha1}`);

	// 8. Pass 3: Partial required file 503 failure MUST strictly abort prepareModpackInstall!
	const partialReqIndex = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "3.0.0",
		name: "Partial Failure Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.16.10" },
		files: [
			{
				path: "mods/good.jar",
				hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
				env: { client: "required", server: "required" },
				downloads: ["https://cdn.modrinth.com/data/p1/versions/v1/good.jar"],
				fileSize: modABytes.length,
			},
			{
				path: "mods/down-503.jar",
				hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
				env: { client: "required", server: "required" },
				downloads: ["https://cdn.modrinth.com/data/p2/versions/v1/down-503.jar"],
				fileSize: modABytes.length,
			},
		],
	};
	const partialReqZip = buildZip([{ name: "modrinth.index.json", data: Buffer.from(JSON.stringify(partialReqIndex)), deflate: true }]);
	const partialReqSb = loadModrinthSandbox(async (u) => {
		if (String(u).includes("down-503.jar")) return new Response("Service Unavailable", { status: 503 });
		return new Response(modABytes, { status: 200 });
	});
	let reqAborted = false;
	let reqAbortMsg = "";
	try {
		await partialReqSb.api.prepareModpackInstall(partialReqZip, "partial.mrpack", {});
	} catch (e) {
		reqAbortMsg = String(e && e.message || e);
		reqAborted = /incomplete|required/i.test(reqAbortMsg);
	}
	check(reqAborted, "pass3_prepare_modpack_aborts_on_required_file_503", reqAbortMsg, true);

	// 9. Pass 3: Optional file (env.client="optional") 503 failure skips cleanly with warning!
	const partialOptIndex = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "3.0.0",
		name: "Optional Failure Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.16.10" },
		files: [
			{
				path: "mods/good.jar",
				hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
				env: { client: "required", server: "required" },
				downloads: ["https://cdn.modrinth.com/data/p1/versions/v1/good.jar"],
				fileSize: modABytes.length,
			},
			{
				path: "mods/opt-503.jar",
				hashes: { sha1: sha1Hex(modABytes), sha512: sha512Hex(modABytes) },
				env: { client: "optional", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/p3/versions/v1/opt-503.jar"],
				fileSize: modABytes.length,
			},
		],
	};
	const partialOptZip = buildZip([{ name: "modrinth.index.json", data: Buffer.from(JSON.stringify(partialOptIndex)), deflate: true }]);
	const partialOptSb = loadModrinthSandbox(async (u) => {
		if (String(u).includes("opt-503.jar")) return new Response("Service Unavailable", { status: 503 });
		return new Response(modABytes, { status: 200 });
	});
	const optRes = await partialOptSb.api.prepareModpackInstall(partialOptZip, "opt.mrpack", {});
	check(optRes && optRes.entries && optRes.entries.length === 1 && Array.isArray(optRes.warnings) && optRes.warnings.some((w) => /opt-503\.jar/i.test(w)),
		"pass3_prepare_modpack_skips_optional_file_503_with_warning",
		`entries=${optRes && optRes.entries && optRes.entries.length} warns=${optRes && optRes.warnings && optRes.warnings.length}`, true);

	// 10. Pass 4: prepareModpackInstall rejects missing-hash entries on external hosts BEFORE any network fetch!
	const noHashExtIndex = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "4.0.0",
		name: "Missing Hash External Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.16.10" },
		files: [{
			path: "mods/unverified-ext.jar",
			hashes: {},
			env: { client: "required", server: "required" },
			downloads: ["https://github.com/example/mod/releases/download/v1/unverified-ext.jar"],
			fileSize: modABytes.length,
		}],
	};
	const noHashExtZip = buildZip([{ name: "modrinth.index.json", data: Buffer.from(JSON.stringify(noHashExtIndex)), deflate: true }]);
	let extNoHashFetches = 0;
	const noHashExtSb = loadModrinthSandbox(async () => {
		extNoHashFetches++;
		return new Response(modABytes, { status: 200 });
	});
	let noHashRejected = false;
	let noHashErr = "";
	try {
		await noHashExtSb.api.prepareModpackInstall(noHashExtZip, "nohash.mrpack", {});
	} catch (e) {
		noHashErr = String(e && e.message || e);
		noHashRejected = /hash|integrity/i.test(noHashErr);
	}
	check(noHashRejected && extNoHashFetches === 0,
		"pass4_prepare_modpack_rejects_missing_hash_external_host_zero_fetches",
		`fetches=${extNoHashFetches} err=${noHashErr}`, true);

	// 11. Pass 5: Non-CORS GitHub URL on file:// & static https:// with 0 relays MUST return a rejected Promise (never sync throw!)
	{
		const ghUrl = "https://github.com/omo50/l4jnext3/releases/download/26.3-1.9.1.0/Legacy4J-26.3-1.9.1-fabric.jar";
		let noSyncThrowAll = true;
		let detail = "";
		for (const loc of [
			{ protocol: "file:", hostname: "", host: "", href: "file:///C:/mc.html" },
			{ protocol: "https:", hostname: "static.example.com", host: "static.example.com", href: "https://static.example.com/" },
		]) {
			const ctx = {
				console, setTimeout, clearTimeout, setInterval, clearInterval,
				URL, URLSearchParams, TextEncoder, TextDecoder,
				Uint8Array, Int8Array, Uint16Array, Uint32Array, Int32Array, ArrayBuffer, DataView,
				Promise, Map, Set, Symbol, Error, TypeError, Math, Date, JSON, Object, Array, Number, String, Boolean, RegExp, parseInt, isNaN, encodeURIComponent, decodeURIComponent,
				WebSocket, crypto: globalThis.crypto, DecompressionStream, CompressionStream, ReadableStream, Response, AbortController,
				document: {}, location: loc,
				localStorage: { getItem: () => null, setItem: () => {} },
				fetch: () => Promise.reject(new TypeError("Failed to fetch")),
			};
			ctx.window = ctx; ctx.globalThis = ctx; ctx.self = ctx;
			vm.runInNewContext(fs.readFileSync(MODRINTH_JS, "utf8"), ctx, { filename: "minecraft-web-modrinth.js" });
			const apiB = ctx.MinecraftWebModrinth;
			try {
				const p1 = apiB.relayHttpGet(ghUrl, { allowExternalMrpack: true });
				const p2 = apiB.downloadFile(ghUrl, null, { allowExternalMrpack: true });
				if (!(p1 && typeof p1.then === "function" && p2 && typeof p2.then === "function")) {
					noSyncThrowAll = false; detail = "not a promise";
				}
				const e1 = await p1.then(() => "", (e) => String(e && e.message || e));
				const e2 = await p2.then(() => "", (e) => String(e && e.message || e));
				if (!/GitHub CORS/i.test(e1) || !/GitHub CORS/i.test(e2)) {
					noSyncThrowAll = false; detail = `e1=${e1} e2=${e2}`;
				}
			} catch (syncErr) {
				noSyncThrowAll = false;
				detail = "SYNC THROW: " + String(syncErr && syncErr.message || syncErr);
			}
		}
		check(noSyncThrowAll, "pass5_non_cors_host_no_sync_throw_and_crisp_error", detail, true);
	}

	// 12. Pass 5: Stall timeout resets on trickling chunks AND aborts/cancels hung ReadableStream ignoring AbortSignal
	{
		let stallCancelled = false;
		let bigReads = 0;
		let bigCancelled = false;
		const sbStream = loadModrinthSandbox(async (u) => {
			const s = String(u);
			if (s.includes("stall-hung.jar")) {
				const body = new ReadableStream({
					start(c) { c.enqueue(new Uint8Array([1, 2, 3])); },
					cancel() { stallCancelled = true; },
				});
				return new Response(body, { status: 200 });
			}
			if (s.includes("trickle-ok.jar")) {
				let i = 0;
				const body = new ReadableStream({
					async pull(c) {
						if (i >= 5) { c.close(); return; }
						await new Promise((r) => setTimeout(r, 55));
						c.enqueue(new Uint8Array([65 + i++]));
					},
				});
				return new Response(body, { status: 200 });
			}
			if (s.includes("short-cl.jar")) {
				const body = new ReadableStream({
					start(c) {
						c.enqueue(new Uint8Array([1, 2, 3, 4]));
						c.enqueue(new Uint8Array([5, 6, 7, 8, 9, 10]));
						c.close();
					},
				});
				return new Response(body, { status: 200, headers: { "Content-Length": "5" } });
			}
			if (s.includes("giant-600mb.jar")) {
				return {
					status: 200, url: s,
					headers: new Headers({ "Content-Length": String(600 * 1024 * 1024) }),
					body: {
						getReader() { return { read() { bigReads++; return Promise.resolve({ done: true }); } }; },
						cancel() { bigCancelled = true; return Promise.resolve(); },
					},
				};
			}
			return new Response(modABytes, { status: 200 });
		});
		const t0 = Date.now();
		const stallErr = await sbStream.api.relayHttpGet("https://cdn.modrinth.com/data/x/v/stall-hung.jar", { timeoutMs: 150, maxBytes: 1024 }).then(() => "", (e) => String(e && e.message || e));
		const stallDt = Date.now() - t0;
		check(/timed out|stalled/i.test(stallErr) && stallDt < 1200 && stallCancelled,
			"pass5_stall_timeout_cancels_hung_stream", `dt=${stallDt}ms cancelled=${stallCancelled} err=${stallErr}`, true);
		const trickleRes = await sbStream.api.relayHttpGet("https://cdn.modrinth.com/data/x/v/trickle-ok.jar", { timeoutMs: 150, maxBytes: 1024 });
		check(trickleRes && trickleRes.body && trickleRes.body.length === 5,
			"pass5_stall_timeout_resets_on_trickle", `len=${trickleRes && trickleRes.body && trickleRes.body.length}`, true);
		const shortClRes = await sbStream.api.downloadFile("https://cdn.modrinth.com/data/x/v/short-cl.jar", null);
		check(shortClRes && shortClRes.length === 10 && shortClRes[9] === 10,
			"pass5_single_buf_short_cl_overflow_fallback", `len=${shortClRes && shortClRes.length}`, true);
		const bigErr = await sbStream.api.downloadFile("https://cdn.modrinth.com/data/x/v/giant-600mb.jar", null).then(() => "", (e) => String(e && e.message || e));
		check(/too large|512 MB/i.test(bigErr) && bigReads === 0 && bigCancelled,
			"pass5_oversized_cl_fast_fail_zero_reads", `reads=${bigReads} cancelled=${bigCancelled} err=${bigErr}`, true);
	}
} catch (err) {
	fail("pass2_modrinth_suite_threw", String(err && err.stack ? err.stack : err));
}

// =========================================================================
// 4. Live Modrinth v2 API Probes (optional via --offline)
// =========================================================================
if (!OFFLINE) {
	console.log("=== 4. Live Modrinth v2 API Probes ===");
	const { api: liveApi, recordedUrls: liveUrls } = loadModrinthSandbox(null);
	try {
		// Broad empty query for mods (impossible mods like sodium/iris are hidden)
		const broad = await liveApi.search({ query: "", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 0, limit: 20 });
		check(broad.hits.length >= 10 && broad.totalHits > 1000 && broad.hits.every((h) => !liveApi.isImpossibleMod(h.slug, h.id)),
			"live_mod_search_broad_any", `hits=${broad.hits.length} total=${broad.totalHits}`);

		// Specific popular compatible mod query: lithium; impossible mod query: sodium hidden
		const lith = await liveApi.search({ query: "lithium", projectType: "mod", mcVersion: "any", sort: "relevance", offset: 0, limit: 15 });
		const foundLithium = lith.hits.some((h) => h.slug === "lithium" || /lithium/i.test(h.title));
		check(foundLithium, "live_mod_search_lithium", `hits=${lith.hits.length} total=${lith.totalHits}`);
		const sod = await liveApi.search({ query: "sodium", projectType: "mod", mcVersion: "any", sort: "relevance", offset: 0, limit: 15 });
		check(!sod.hits.some((h) => h.slug === "sodium" || h.id === "AANobbMI"), "live_mod_search_sodium_hidden", `hits=${sod.hits.length}`);

		// Pagination pages 2 & 3 (60 unique items)
		const page2 = await liveApi.search({ query: "", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 20, limit: 20 });
		const page3 = await liveApi.search({ query: "", projectType: "mod", mcVersion: "any", sort: "downloads", offset: 40, limit: 20 });
		const p1Ids = new Set(broad.hits.map((h) => h.id));
		const p2Ids = new Set(page2.hits.map((h) => h.id));
		const dupes = page2.hits.filter((h) => p1Ids.has(h.id)).length + page3.hits.filter((h) => p1Ids.has(h.id) || p2Ids.has(h.id)).length;
		check(page2.hits.length >= 15 && page3.hits.length >= 15 && dupes === 0, "live_mod_pagination_3_pages_disjoint", `p2=${page2.hits.length} p3=${page3.hits.length} dupes=${dupes}`);

		// Category facet search (optimization)
		const optCat = await liveApi.search({ query: "", projectType: "mod", mcVersion: "any", category: "optimization", sort: "downloads", offset: 0, limit: 10 });
		check(optCat.hits.length >= 5, "live_mod_search_category_optimization", `hits=${optCat.hits.length} top=${optCat.hits[0]?.slug}`);

		// 26.3 / 26.x version query (check what Modrinth returns for 26.x mods!)
		const mc263 = await liveApi.search({ query: "", projectType: "mod", mcVersion: "26.3", sort: "downloads", offset: 0, limit: 20 });
		console.log(`  [INFO] live_mod_search_26_3: hits=${mc263.hits.length} totalHits=${mc263.totalHits} url=${liveUrls[liveUrls.length - 1]}`);
		check(mc263.hits.length > 0, "live_mod_search_26_3_nonempty", `hits=${mc263.hits.length} total=${mc263.totalHits}`, true);

		// Live modpack search across real-world common modpacks + live Range peek on Fabulously Optimized!
		for (const packQuery of ["fabulously optimized", "simply optimized", "additive", "adrenaline"]) {
			const packs = await liveApi.search({ query: packQuery, projectType: "modpack", mcVersion: "any", sort: "relevance", offset: 0, limit: 10 });
			const token = packQuery.split(" ")[0];
			const foundPack = packs.hits.some((h) => h.projectType === "modpack" && h.title.toLowerCase().includes(token));
			check(foundPack, `live_modpack_search_${packQuery.replace(/\s+/g, "_")}`, `hits=${packs.hits.length} top=${packs.hits[0]?.title}/${packs.hits[0]?.projectType}`, true);
		}
		const foVers = await liveApi.getVersions("fabulously-optimized", { mcVersion: "any", projectType: "modpack" });
		if (Array.isArray(foVers) && foVers.length > 0 && foVers[0].fileUrl) {
			const v0 = foVers[0];
			const peek = await liveApi.inspectModpackVersion(v0.fileUrl, v0.sha1 || "", v0.sha512 || "", v0.filename || "fo.mrpack", v0.fileSize || 0);
			check(peek && peek.ok && peek.modCount >= 10, "live_range_peek_fabulously_optimized", `mods=${peek && peek.modCount} overrides=${peek && peek.overrideCount}`);
		}
		// Direct Modrinth URL paste lookup (compatible mod found, impossible mod hidden)
		const urlMod = await liveApi.search({ query: "https://modrinth.com/mod/lithium", projectType: "mod", mcVersion: "any", sort: "relevance", offset: 0, limit: 5 });
		check(urlMod.hits.some((h) => h.slug === "lithium"), "live_search_direct_modrinth_url_paste", `hits=${urlMod.hits.length} top=${urlMod.hits[0]?.slug}`, true);
		const urlImp = await liveApi.search({ query: "https://modrinth.com/mod/sodium", projectType: "mod", mcVersion: "any", sort: "relevance", offset: 0, limit: 5 });
		check(!urlImp.hits.some((h) => h.slug === "sodium"), "live_search_direct_modrinth_url_impossible_hidden", `hits=${urlImp.hits.length} note=${urlImp.fallbackNote}`, true);

		// Live resource pack search + category facet + URL paste
		const rpBroad = await liveApi.search({ query: "", projectType: "resourcepack", mcVersion: "any", category: "vanilla-like", sort: "downloads", offset: 0, limit: 10 });
		check(rpBroad.hits.length > 0 && rpBroad.hits.every((h) => h.projectType === "resourcepack"), "live_resourcepack_search_vanilla_like", `hits=${rpBroad.hits.length} top=${rpBroad.hits[0]?.slug}`, true);
		const rpQuery = await liveApi.search({ query: "fresh animations", projectType: "resourcepack", mcVersion: "any", sort: "relevance", offset: 0, limit: 10 });
		check(rpQuery.hits.some((h) => h.projectType === "resourcepack" && h.title.toLowerCase().includes("fresh")), "live_resourcepack_search_fresh_animations", `hits=${rpQuery.hits.length} top=${rpQuery.hits[0]?.title}`, true);
		const rpUrlHit = await liveApi.search({ query: "https://modrinth.com/resourcepack/fresh-animations", projectType: "resourcepack", mcVersion: "any", sort: "relevance", offset: 0, limit: 5 });
		check(rpUrlHit.hits.some((h) => h.slug === "fresh-animations"), "live_resourcepack_url_paste", `hits=${rpUrlHit.hits.length} top=${rpUrlHit.hits[0]?.slug}`, true);
	} catch (err) {
		fail("live_modrinth_api_error", String(err && err.message ? err.message : err));
	}
}

// =========================================================================
// 5. Java UI & Batch Removal State Machine Structural Audit
// =========================================================================
console.log("=== 5. Java UI: Modpacks & Batch Mod Removal on Done Checks ===");
const modsScreenSrc = fs.readFileSync(path.join(MODS_JAVA_DIR, "ModsScreen.java"), "utf8");
const webModsSrc = fs.readFileSync(path.join(MODS_JAVA_DIR, "WebMods.java"), "utf8");
const modrinthClientSrc = fs.readFileSync(path.join(MODS_JAVA_DIR, "ModrinthClient.java"), "utf8");
const projectScreenSrc = fs.readFileSync(path.join(MODS_JAVA_DIR, "ModrinthProjectScreen.java"), "utf8");

check(/project_type|modpack/i.test(modsScreenSrc), "java_mods_screen_has_modpack_section", "", true);
check(/mrpack/i.test(modrinthClientSrc + webModsSrc + projectScreenSrc), "java_has_mrpack_install_support", "", true);
check(
	/pendingRemov|stagedRemov|queuedRemov|markedForRemov|removePending/i.test(modsScreenSrc),
	"java_mods_screen_stages_pending_removals",
	"ModsScreen should queue removals until Done instead of removing immediately",
	true,
);
check(
	/Undo Remove|undoRemov|cancelRemov|Pending Removal/i.test(modsScreenSrc),
	"java_mods_screen_has_undo_removal",
	"ModsScreen should expose explicit Undo Remove / Pending Removal badge",
	true,
);
check(
	/removeBatch|removeModsBatch|deleteModsBatch|unloadMods\(/i.test(webModsSrc + modsScreenSrc),
	"java_batch_removal_on_done",
	"WebMods/ModsScreen should execute pending removals in one single batch on Done",
	true,
);
check(
	/isClientSideOnly/i.test(webModsSrc) && /isModrinthServerUnsupported|getTrackedServerSide/i.test(modrinthClientSrc),
	"java_client_side_only_classification",
	"WebMods + ModrinthClient must classify client-only mods via fabric.mod.json + Modrinth server_side",
	true,
);
check(/applyEnabledChangesTransient/.test(webModsSrc) && /transientToggleMode/.test(webModsSrc),
	"java_pass2_transient_toggle_api", "", true);
check(/pendingModpackRemovals/.test(modsScreenSrc) && /keptPackFilesLow/.test(modsScreenSrc)
		&& /applyPendingChanges\(remBatch,\s*enableBatch,\s*packRemBatch\)/.test(modsScreenSrc),
	"java_pass2_atomic_modpack_batch_removal_preserves_shared", "", true);
check(/BrowseCategory/.test(modsScreenSrc) && /cancelPendingThumbnails/.test(modsScreenSrc),
	"java_pass2_category_filter_and_thumbnail_cancel", "", true);
check(/WebMods\.removeBatch\(newlyAddedMods\)/.test(modrinthClientSrc) && /sel\.fileSize/.test(projectScreenSrc),
	"java_pass2_modpack_rollback_and_filesize_range_hint", "", true);
check(/getExclusiveObsoleteModpackFiles/.test(webModsSrc) && /cleanupObsoleteModpackPacks/.test(webModsSrc)
		&& /getExclusiveObsoleteModpackFiles\(previousPack,\s*packModFiles\)/.test(modrinthClientSrc),
	"java_pass3_atomic_modpack_upgrade_obsolete_cleanup", "", true);
check(/acquireInstallSlot/.test(modrinthClientSrc) && /isInstallInProgress/.test(modrinthClientSrc)
		&& /isInstallInProgress\(\)/.test(modsScreenSrc) && /isInstallInProgress\(\)/.test(projectScreenSrc),
	"java_pass3_global_concurrent_install_lock", "", true);
check(/for\s*\(InstalledModpack\s+pack\s*:\s*modpacks\.values\(\)\)/.test(webModsSrc)
		&& /pack\.dataPacks/.test(webModsSrc),
	"java_pass3_world_datapacks_include_active_modpack_zips", "", true);
check(/getTextureManager\(\)\.release\(evicted\)/.test(modsScreenSrc)
		&& /getTextureManager\(\)\.release\(evicted\)/.test(modrinthClientSrc)
		&& /Retry Load More/.test(modsScreenSrc),
	"java_pass3_texture_release_and_retry_load_more", "", true);
check(/low\.equals\("\/config\/world-mods"\)/.test(modrinthClientSrc)
		&& /low\.startsWith\("\/config\/world-mods\/"\)/.test(modrinthClientSrc)
		&& /low\.startsWith\("\/config\/shaderpacks\/"\)/.test(modrinthClientSrc),
	"java_pass4_config_override_blocks_world_mods_and_shaderpacks", "", true);
check(/retargetModpackModFileReferences\(supersededFiles,\s*storedName\)/.test(webModsSrc),
	"java_pass4_superseded_mod_retargets_modpack_references", "", true);
const modJarInspectorSrc = fs.readFileSync(path.join(MODS_JAVA_DIR, "ModJarInspector.java"), "utf8");
check(/MAX_ZIP_ENTRIES\s*=\s*(?:98304|131072)/.test(modJarInspectorSrc)
		&& /MAX_UNCOMPRESSED_BYTES\s*=\s*(?:640|768)L\s*\*\s*1024L\s*\*\s*1024L/.test(modJarInspectorSrc)
		&& /ZIP_BOMB_MAX_ENTRY_RATIO/.test(modJarInspectorSrc)
		&& /buildStreamedAssetPackZip/.test(modJarInspectorSrc)
		&& /extractIconPng/.test(modJarInspectorSrc),
	"java_pass5_cobblemon_zip_limits_ratio_guard_and_streaming", "", true);
check(/event\.button\(\)\s*==\s*1/.test(modsScreenSrc)
		&& /mouseScrolled\(event\.x\(\),\s*event\.y\(\),\s*0\.0,\s*1\.0\)/.test(modsScreenSrc)
		&& /event\.button\(\)\s*==\s*1/.test(projectScreenSrc)
		&& /mouseScrolled\(event\.x\(\),\s*event\.y\(\),\s*0\.0,\s*1\.0\)/.test(projectScreenSrc),
	"java_pass5_right_click_reverse_cycle_buttons", "", true);
check(/sanitizeBiomeOptionalRefs/.test(modJarInspectorSrc)
		&& /definedRecipes/.test(modJarInspectorSrc)
		&& /droppedRecipes/.test(modJarInspectorSrc)
		&& /definedLootTables/.test(modJarInspectorSrc)
		&& /droppedAdvancements/.test(modJarInspectorSrc)
		&& /isDroppedOrMissingDynamicId/.test(modJarInspectorSrc),
	"java_bop_biome_and_advancement_recipe_sanitization",
	"ModJarInspector must sanitize optional biome refs and prune advancements referencing dropped recipes/loot/parents", true);
check(/class\s+ModConfigHostScreen/.test(modsScreenSrc)
		&& /renderModScreenNative/.test(webModsSrc)
		&& /EaglerJvmTranslator[\s\S]{0,140}EaglerJvmBridge\.install/.test(webModsSrc),
	"java_native_mod_config_host_screen_and_bridge_guard", "", true);
const indexHtmlSrc = fs.readFileSync(path.join(REPO, "target_teavm_263", "wasm-gc", "index.html"), "utf8");
check(/isTeaVmEngineModule/.test(indexHtmlSrc)
		&& /WebAssembly\.Module\.exports/.test(indexHtmlSrc),
	"html_shared_wasm_module_guard_blocks_helper_wasm_poisoning",
	"index.html must guard window.__minecraftWebSharedModule against helper WASM modules (xz_loader/limg/wgsl)", true);

const webPacksSrc = fs.readFileSync(path.join(REPO, "target_teavm_263", "src", "main", "java", "net", "minecraft", "client", "web", "WebPacks.java"), "utf8");
const rpScreenSrc = fs.readFileSync(path.join(REPO, "target_teavm_263", "src", "main", "java", "net", "minecraft", "client", "web", "ModrinthResourcePackScreen.java"), "utf8");
const packSelPatchSrc = fs.readFileSync(path.join(REPO, "patches", "port263", "net", "minecraft", "client", "gui", "screens", "packs", "PackSelectionScreen.json"), "utf8");
check(/canBrowseModrinthOverride\s*=\s*WebPacks::isResourcePackDir/.test(webPacksSrc)
		&& /browseModrinthOverride\s*=\s*WebPacks::openModrinthBrowser/.test(webPacksSrc)
		&& /isPackRemovableOverride\s*=\s*WebPacks::isRemovablePack/.test(webPacksSrc)
		&& /removePackOverride\s*=\s*WebPacks::removePack/.test(webPacksSrc)
		&& /drainPendingInstalledPacksOverride\s*=\s*WebPacks::drainPendingInstalledPacks/.test(webPacksSrc)
		&& /ModrinthClient\.forgetInstalled\("",\s*filename\)/.test(webPacksSrc)
		&& /WebSaves\.flushFinal\(true, ok ->/.test(webPacksSrc)
		&& /if \(!ok\)[\s\S]*restore\(repo, before/.test(webPacksSrc)
		&& /rel\.startsWith\("__mcweb_mod_"\)/.test(webPacksSrc)
		&& /before\.indexOf\(oldId\)/.test(webPacksSrc)
		&& /selected\.set\(index, id\)/.test(webPacksSrc)
		&& /supersede != null && !name\.equals\(supersede\)/.test(webPacksSrc),
	"java_resourcepack_removal_and_hooks_in_webpacks",
	"WebPacks must wire PackSelectionScreen removal + Modrinth hooks with traversal/internal-pack guards and ModrinthClient.forgetInstalled");
check(/findInstalledResourcePackFile/.test(modrinthClientSrc)
		&& /WebPacks\.sanitizeFilename\(item\.filename\)/.test(modrinthClientSrc)
		&& /String previous = INSTALLED_PROJECT_FILES\.get\(item\.projectId\);[\s\S]*files\.contains\(previous\)[\s\S]*name = previous;/.test(modrinthClientSrc)
		&& /else supersede = previous;/.test(modrinthClientSrc)
		&& /WebPacks\.installResourcePack\(file, raw, supersede, \(error, features\)/.test(modrinthClientSrc)
		&& /if \(error != null\)[\s\S]*packFailed\(batchId, item, error\)[\s\S]*record\(item, file\)/.test(modrinthClientSrc),
	"java_modrinth_client_resourcepack_tracking_and_supersede", "");
check(/strList\(result, "missingUnresolved"\)/.test(modrinthClientSrc)
		&& /strList\(result, "warnings"\)/.test(modrinthClientSrc)
		&& /failures\.add\(item\.title \+ ": " \+ error\)/.test(modrinthClientSrc)
		&& /done\.accept\(failures\.isEmpty\(\), message \+ details\(\)\)/.test(modrinthClientSrc)
		&& /"entitytexturefeatures", "entity-model-features"/.test(modrinthClientSrc)
		&& /WebMods\.setEnabled\(mod\.file, true\)/.test(modrinthClientSrc)
		&& /WebMods\.reloadNow\(\)/.test(rpScreenSrc),
	"java_modrinth_required_dependency_reporting_and_entity_features", "");
check(/"resourcepack"/.test(rpScreenSrc)
		&& /ModrinthClient\.quickInstall/.test(rpScreenSrc)
		&& /new ModrinthProjectScreen\(this,\s*hit\)/.test(rpScreenSrc)
		&& /ModrinthClient\.findInstalledResourcePackFile/.test(rpScreenSrc)
		&& /WebPacks\.isResourcePackSelected/.test(rpScreenSrc)
		&& /ModrinthClient\.cancelPendingThumbnails\(\)/.test(rpScreenSrc)
		&& /ModrinthClient\.isInstallInProgress\(\)/.test(rpScreenSrc)
		&& /event\.button\(\)\s*==\s*1/.test(rpScreenSrc),
	"java_modrinth_resourcepack_browser_screen", "");
check(/Browse Modrinth/.test(packSelPatchSrc)
		&& /Remove/.test(packSelPatchSrc)
		&& /syncListSelections/.test(packSelPatchSrc)
		&& /drainPendingInstalledPacksOverride/.test(packSelPatchSrc)
		&& /added\(\)/.test(packSelPatchSrc)
		&& /super\.added/.test(packSelPatchSrc),
	"java_pack_selection_screen_patch_remove_and_modrinth", "", true);

console.log(`\nMODRINTH_SELFCHECK_SUMMARY: passed=${passed} failed=${failed} warned=${warned} strict=${STRICT}`);
if (failed > 0) {
	console.error("FAILURES:\n  - " + failures.join("\n  - "));
	process.exit(1);
}
console.log("MODRINTH_SELFCHECK_PASS");
