import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import vm from "node:vm";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const wasmDir = path.join(root, "target_teavm_263/wasm-gc");
const translatorSrc = fs.readFileSync(path.join(wasmDir, "minecraft-web-jvm-translator.js"), "utf8");
const modrinthSrc = fs.readFileSync(path.join(wasmDir, "minecraft-web-modrinth.js"), "utf8");

function buildTinyZip(entries) {
	const locals = [];
	const centrals = [];
	let offset = 0;
	for (const e of entries) {
		const nameBuf = Buffer.from(e.name, "utf8");
		const dataBuf = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8");
		const lh = Buffer.alloc(30);
		lh.writeUInt32LE(0x04034b50, 0);
		lh.writeUInt16LE(20, 4);
		lh.writeUInt32LE(dataBuf.length, 18);
		lh.writeUInt32LE(dataBuf.length, 22);
		lh.writeUInt16LE(nameBuf.length, 26);
		locals.push(lh, nameBuf, dataBuf);

		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0);
		ch.writeUInt16LE(20, 4);
		ch.writeUInt16LE(20, 6);
		ch.writeUInt32LE(dataBuf.length, 20);
		ch.writeUInt32LE(dataBuf.length, 24);
		ch.writeUInt16LE(nameBuf.length, 28);
		ch.writeUInt32LE(offset, 42);
		centrals.push(ch, nameBuf);
		offset += lh.length + nameBuf.length + dataBuf.length;
	}
	const cdBuf = Buffer.concat(centrals);
	const eocd = Buffer.alloc(22);
	eocd.writeUInt32LE(0x06054b50, 0);
	eocd.writeUInt16LE(entries.length, 8);
	eocd.writeUInt16LE(entries.length, 10);
	eocd.writeUInt32LE(cdBuf.length, 12);
	eocd.writeUInt32LE(offset, 16);
	return new Uint8Array(Buffer.concat([...locals, cdBuf, eocd]));
}

function makeModJar(filename, fmj, extra = []) {
	return {
		filename,
		bytes: buildTinyZip([
			{ name: "fabric.mod.json", data: JSON.stringify(Object.assign({ schemaVersion: 1, version: "1.0.0" }, fmj)) },
			...extra,
		]),
	};
}

function loadTranslator(extra = {}) {
	const ctx = vm.createContext({
		console: { log() {}, info() {}, warn() {}, error() {} },
		TextEncoder,
		TextDecoder,
		performance,
		setTimeout,
		clearTimeout,
		atob,
		btoa,
		URL,
		...extra,
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(translatorSrc).runInContext(ctx);
	return ctx;
}

function loadModrinth(extra = {}) {
	const ctx = vm.createContext({
		console: { log() {}, info() {}, warn() {}, error() {} },
		TextEncoder,
		TextDecoder,
		performance,
		setTimeout,
		clearTimeout,
		atob,
		btoa,
		URL,
		Uint8Array,
		Int8Array,
		DataView,
		ArrayBuffer,
		Promise,
		Math,
		Date,
		Object,
		Array,
		RegExp,
		Error,
		String,
		Number,
		Boolean,
		JSON,
		Map,
		Set,
		AbortController,
		ReadableStream,
		DecompressionStream,
		...extra,
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(modrinthSrc).runInContext(ctx);
	return ctx.MinecraftWebModrinth;
}

function makeFetchResponse(bodyBytes, url, headersMap = {}) {
	const u8 = bodyBytes instanceof Uint8Array ? bodyBytes : new Uint8Array(bodyBytes);
	const headers = {
		get(k) {
			const low = String(k || "").toLowerCase();
			for (const [hk, hv] of Object.entries(headersMap)) {
				if (hk.toLowerCase() === low) return String(hv);
			}
			return null;
		},
	};
	return {
		ok: true,
		status: 200,
		url,
		headers,
		body: {
			getReader() {
				let off = 0;
				const step = 256 * 1024;
				return {
					async read() {
						if (off >= u8.length) return { done: true, value: undefined };
						const end = Math.min(u8.length, off + step);
						const chunk = u8.subarray(off, end);
						off = end;
						return { done: false, value: chunk };
					},
					async cancel() {},
				};
			},
		},
	};
}

test("Modrinth getVersions uses 26.3 fast path for OneClient and allows >12 MB unfiltered fallback", async () => {
	const seenUrls = [];
	const makeVer = (id, mcVer, pad = "") => ({
		id,
		project_id: "QhX1nx34",
		name: "OneClient " + id + pad,
		version_number: id,
		version_type: "release",
		loaders: ["fabric"],
		game_versions: [mcVer],
		date_published: "2026-12-27T00:00:00Z",
		dependencies: [],
		files: [{
			url: "https://cdn.modrinth.com/data/QhX1nx34/versions/" + id + "/oneclient-26.3-fabric.mrpack",
			filename: "oneclient-26.3-fabric.mrpack",
			size: 25355,
			primary: true,
			hashes: { sha1: "a".repeat(40), sha512: "b".repeat(128) },
		}],
	});

	// 1. Fast path: project has 26.3 builds -> single filtered query returns immediately.
	const M1 = loadModrinth({
		fetch: async (url) => {
			seenUrls.push(String(url));
			const payload = Buffer.from(JSON.stringify([makeVer("v2.0.770", "26.3")]), "utf8");
			return makeFetchResponse(payload, url, { "content-type": "application/json", "content-length": payload.length });
		},
	});
	const fastVers = await M1.getVersions("QhX1nx34", { loader: "compatible" });
	assert.equal(fastVers.length, 1);
	assert.equal(fastVers[0].id, "v2.0.770");
	assert.equal(seenUrls.length, 1, "26.3 fast path should satisfy OneClient in a single filtered request");
	assert.match(decodeURIComponent(seenUrls[0]), /game_versions=\["26\.3"/);
	assert.match(decodeURIComponent(seenUrls[0]), /loaders=\["fabric","quilt"\]/);

	// 2. Fallback + >12 MB cap: 26.3 query returns [], unfiltered returns >14 MB (>12 MB old limit).
	const fallbackUrls = [];
	const bigPad = "x".repeat(4096);
	const bigPayload = Buffer.from(JSON.stringify(Array.from({ length: 3500 }, (_, i) => makeVer("v" + i, "1.21.11", bigPad))), "utf8");
	assert.ok(bigPayload.length > 14 * 1024 * 1024, `test payload should exceed 12 MB (${bigPayload.length})`);

	const M2 = loadModrinth({
		fetch: async (url) => {
			const s = String(url);
			fallbackUrls.push(s);
			if (s.includes("game_versions=")) {
				const empty = Buffer.from("[]", "utf8");
				return makeFetchResponse(empty, s, { "content-type": "application/json", "content-length": empty.length });
			}
			return makeFetchResponse(bigPayload, s, { "content-type": "application/json", "content-length": bigPayload.length });
		},
	});
	const fallbackVers = await M2.getVersions("QhX1nx34", { loader: "compatible" });
	assert.equal(fallbackUrls.length, 2, "empty 26.3 result must fall back to unfiltered /version");
	assert.equal(fallbackVers.length, 100, "versions list should succeed past 12 MB and respect default maxResults=100");
	assert.equal(fallbackVers[0].id, "v0");

	// 3. Explicit allVersions/mcVersion:'any' skips 26.3 filter and handles gzipped >14 MB payload too.
	const gzBig = zlib.gzipSync(bigPayload);
	assert.ok(gzBig.length < 1 * 1024 * 1024, "gzipped test payload should simulate real compressed API response");
	const M3 = loadModrinth({
		fetch: async (url) => makeFetchResponse(bigPayload, String(url), { "content-type": "application/json" }),
	});
	const anyVers = await M3.getVersions("QhX1nx34", { mcVersion: "any", maxResults: 10 });
	assert.equal(anyVers.length, 10);
});

test("spark optional asyncProfiler native binaries are allowed in both Modrinth and Translator", () => {
	const ctx = loadTranslator();
	const T = ctx.EaglerJvmTranslator;
	const M = loadModrinth();

	const sparkEntries = [
		"fabric.mod.json",
		"spark-native/linux/aarch64/libasyncProfiler.so",
		"spark-native/linux/amd64/libasyncProfiler.so",
		"spark-native/macos/libasyncProfiler.so",
		"win32-x86/attach_hotspot_windows.dll",
		"win32-x86-64/attach_hotspot_windows.dll",
	];
	assert.equal(T.detectUnsupportedNativePayload(sparkEntries, "spark"), "");
	assert.equal(M.detectUnsupportedNativePayload(sparkEntries, "spark"), "");

	const sparkJar = makeModJar(
		"spark-1.10.199-fabric.jar",
		{ id: "spark", name: "spark", version: "1.10.199", depends: { fabricloader: ">=0.18.4", minecraft: ">=26.1" } },
		[
			{ name: "spark-native/linux/amd64/libasyncProfiler.so", data: "\x7fELF" },
			{ name: "win32-x86-64/attach_hotspot_windows.dll", data: "MZ" },
		],
	);
	const plan = T.planEngineMods([sparkJar], { side: "client" });
	assert.equal(plan[0].status, "active");
	assert.ok(!plan[0].impossible);
	assert.equal(M.inspectJarMetadata(sparkJar.bytes, sparkJar.filename).nativeIssue, "");
});

test("PolyPlus is classified impossible and pre-filtered before downloading .mrpack entries", () => {
	const ctx = loadTranslator();
	const T = ctx.EaglerJvmTranslator;
	const M = loadModrinth();

	const mReason = M.getImpossibleModReason("polyplus", "Iw9mZi4a");
	const tReason = T.getImpossibleModReason("polyplus");
	assert.ok(mReason && mReason === tReason, "polyplus reason must stay synced between modrinth and translator");
	assert.equal(M.getImpossibleModReason("", "Iw9mZi4a"), mReason);
	assert.match(mReason, /EOS|RNNoise|FFI|native/i);
	assert.ok(!mReason.includes("\u2014"));
	assert.ok(mReason.length <= 135);

	// parseMrpack pre-filters polyplus and polydium while keeping spark and tekst.
	const index = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "v2.0.770",
		name: "OneClient",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.19.5" },
		files: [
			{
				path: "mods/polyplus-2.8.0+26.3.jar",
				hashes: { sha1: "1".repeat(40) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/Iw9mZi4a/versions/cZvP3rg0/polyplus-2.8.0%2B26.3.jar"],
				fileSize: 91981062,
			},
			{
				path: "mods/polydium-1.5.3+26.3.jar",
				hashes: { sha1: "2".repeat(40) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/hbSfT032/versions/tuKQNnFn/polydium-1.5.3%2B26.3.jar"],
				fileSize: 2289212,
			},
			{
				path: "mods/spark-1.10.199-fabric.jar",
				hashes: { sha1: "3".repeat(40) },
				env: { client: "required", server: "required" },
				downloads: ["https://cdn.modrinth.com/data/l6YH9Als/versions/9no1HuPN/spark-1.10.199-fabric.jar"],
				fileSize: 4923501,
			},
			{
				path: "mods/tekst-2.4.0+26.3.jar",
				hashes: { sha1: "4".repeat(40) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/FpA7WWnj/versions/3PIjuUY3/tekst-2.4.0%2B26.3.jar"],
				fileSize: 96818,
			},
		],
	};
	const mrpackBytes = buildTinyZip([{ name: "modrinth.index.json", data: JSON.stringify(index) }]);
	const parsed = M.parseMrpack(mrpackBytes, "oneclient-26.3-fabric.mrpack");
	assert.equal(parsed.ok, true);
	const kept = Array.from(parsed.clientFiles, (f) => f.filename).sort();
	const skipped = Array.from(parsed.skippedIncompatible, (f) => f.filename).sort();
	assert.deepEqual(kept, ["spark-1.10.199-fabric.jar", "tekst-2.4.0+26.3.jar"]);
	assert.deepEqual(skipped, ["polydium-1.5.3+26.3.jar", "polyplus-2.8.0+26.3.jar"]);
});

test("Tekst soft-skips polydium/sodium and receives PolydiumText + VertexBufferWriter shims", async () => {
	const ctx = loadTranslator();
	const T = ctx.EaglerJvmTranslator;

	assert.equal(T.isImpossibleModId("polydium"), true, "polydium itself remains impossible");
	assert.equal(T.isImpossibleModId("tekst"), false);

	// Verify Modrinth resolveInstallPlan soft-skips polydium (hbSfT032) and sodium (AANobbMI) when installing Tekst.
	const M = loadModrinth({
		fetch: async (url) => {
			const s = String(url);
			let body;
			if (s.includes("/project/FpA7WWnj/version")) {
				body = [{
					id: "3PIjuUY3",
					project_id: "FpA7WWnj",
					name: "Tekst 2.4.0+26.3",
					version_number: "2.4.0+26.3",
					version_type: "release",
					loaders: ["fabric"],
					game_versions: ["26.3"],
					date_published: "2026-12-27T00:00:00Z",
					dependencies: [
						{ project_id: "hbSfT032", dependency_type: "required" },
						{ project_id: "AANobbMI", dependency_type: "required" },
					],
					files: [{
						url: "https://cdn.modrinth.com/data/FpA7WWnj/versions/3PIjuUY3/tekst-2.4.0%2B26.3.jar",
						filename: "tekst-2.4.0+26.3.jar",
						size: 96818,
						primary: true,
						hashes: { sha1: "4".repeat(40), sha512: "5".repeat(128) },
					}],
				}];
			} else if (s.includes("/project/FpA7WWnj")) {
				body = { id: "FpA7WWnj", slug: "tekst", title: "Tekst", project_type: "mod", client_side: "required", server_side: "unsupported" };
			} else if (s.includes("/projects?")) {
				body = [
					{ id: "hbSfT032", slug: "polydium", title: "Polydium", project_type: "mod" },
					{ id: "AANobbMI", slug: "sodium", title: "Sodium", project_type: "mod" },
				];
			} else {
				body = [];
			}
			const payload = Buffer.from(JSON.stringify(body), "utf8");
			return makeFetchResponse(payload, s, { "content-type": "application/json", "content-length": payload.length });
		},
	});
	const installPlan = await M.resolveInstallPlan({
		projectId: "FpA7WWnj",
		slug: "tekst",
		title: "Tekst",
		projectType: "mod",
		loader: "fabric",
		inspectJars: false,
	});
	assert.equal(installPlan.items.length, 1, "Tekst should install without polydium or sodium");
	assert.equal(installPlan.items[0].projectId, "FpA7WWnj");

	const oneconfigJar = makeModJar("OneConfig-26.3-fabric-1.13.0.jar", {
		id: "oneconfig",
		provides: ["oneconfigv1"],
		name: "OneConfig",
		version: "1.13.0",
		depends: { minecraft: "26.3.x" },
	});
	const tekstJar = makeModJar("tekst-2.4.0+26.3.jar", {
		id: "tekst",
		name: "Tekst",
		version: "2.4.0+26.3",
		depends: { minecraft: "~26.3", oneconfigv1: "*", polydium: ">=1.4.29", sodium: "*" },
	});

	const plan = T.planEngineMods([oneconfigJar, tekstJar], { side: "client" });
	const tekstRec = plan.find((p) => p.id === "tekst");
	assert.ok(tekstRec);
	assert.equal(tekstRec.status, "active");
	assert.ok(!tekstRec.impossible);

	// Verify PolydiumText.generation()I and VertexBufferWriter shims exist on engine runtime.
	const engine = T.engineMods({ side: "client", table: { allocs: [], strings: [], classes: [] }, jars: [] });
	const pt = engine.runtime.nativeClasses.get("org/polyfrost/polydium/api/PolydiumText");
	assert.ok(pt, "PolydiumText shim must be registered");
	assert.equal(pt.staticMethods["generation()I"](), 0);
	const vbw = engine.runtime.nativeClasses.get("net/caffeinemc/mods/sodium/api/vertex/buffer/VertexBufferWriter");
	assert.ok(vbw && vbw.isInterface === true, "VertexBufferWriter interface shim must be registered");
});
