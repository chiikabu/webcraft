import assert from "node:assert/strict";
import crypto from "node:crypto";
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

function crc32(buf) {
	let c = 0xffffffff;
	for (let i = 0; i < buf.length; i++) {
		c ^= buf[i];
		for (let b = 0; b < 8; b++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1));
	}
	return (c ^ 0xffffffff) >>> 0;
}

function buildZip(entries) {
	const locals = [];
	const centrals = [];
	let offset = 0;
	for (const e of entries) {
		const nameBuf = Buffer.from(e.name, "utf8");
		const rawBuf = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8");
		const method = e.deflate ? 8 : 0;
		const compBuf = e.deflate ? zlib.deflateRawSync(rawBuf) : rawBuf;
		const crc = crc32(rawBuf);

		const lh = Buffer.alloc(30);
		lh.writeUInt32LE(0x04034b50, 0);
		lh.writeUInt16LE(20, 4);
		lh.writeUInt16LE(0, 6);
		lh.writeUInt16LE(method, 8);
		lh.writeUInt32LE(crc, 14);
		lh.writeUInt32LE(compBuf.length, 18);
		lh.writeUInt32LE(rawBuf.length, 22);
		lh.writeUInt16LE(nameBuf.length, 26);
		lh.writeUInt16LE(0, 28);
		locals.push(lh, nameBuf, compBuf);

		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0);
		ch.writeUInt16LE(20, 4);
		ch.writeUInt16LE(20, 6);
		ch.writeUInt16LE(0, 8);
		ch.writeUInt16LE(method, 10);
		ch.writeUInt32LE(crc, 16);
		ch.writeUInt32LE(compBuf.length, 20);
		ch.writeUInt32LE(rawBuf.length, 24);
		ch.writeUInt16LE(nameBuf.length, 28);
		ch.writeUInt32LE(offset, 42);
		centrals.push(ch, nameBuf);
		offset += lh.length + nameBuf.length + compBuf.length;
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

function makeMinimalClass(internalName, accessFlags, utf8Strings = []) {
	const parts = [];
	const hdr = Buffer.alloc(10);
	hdr.writeUInt32BE(0xcafebabe, 0);
	hdr.writeUInt16BE(0, 4);
	hdr.writeUInt16BE(61, 6);
	const allUtf8 = [internalName, "java/lang/Object", ...utf8Strings];
	// cp entries: 1..allUtf8.length are UTF8, next 2 are Class refs for this & super
	const cpCount = 1 + allUtf8.length + 2;
	hdr.writeUInt16BE(cpCount, 8);
	parts.push(hdr);
	for (const s of allUtf8) {
		const sb = Buffer.from(s, "utf8");
		const ent = Buffer.alloc(3 + sb.length);
		ent[0] = 1;
		ent.writeUInt16BE(sb.length, 1);
		sb.copy(ent, 3);
		parts.push(ent);
	}
	const thisCls = Buffer.alloc(3);
	thisCls[0] = 7;
	thisCls.writeUInt16BE(1, 1);
	const superCls = Buffer.alloc(3);
	superCls[0] = 7;
	superCls.writeUInt16BE(2, 1);
	parts.push(thisCls, superCls);

	const tail = Buffer.alloc(14);
	tail.writeUInt16BE(accessFlags, 0);
	tail.writeUInt16BE(allUtf8.length + 1, 2);
	tail.writeUInt16BE(allUtf8.length + 2, 4);
	// interfaces=0, fields=0, methods=0, attrs=0
	parts.push(tail);
	return new Uint8Array(Buffer.concat(parts));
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

function loadModrinth(fetchFn) {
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
		fetch: fetchFn || (async () => { throw new Error("unexpected fetch"); }),
		Response,
		Headers,
		AbortController,
		crypto: { subtle: crypto.webcrypto.subtle },
		localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(modrinthSrc).runInContext(ctx);
	return ctx.MinecraftWebModrinth;
}

function sha1Hex(buf) {
	return crypto.createHash("sha1").update(buf).digest("hex");
}

function sha512Hex(buf) {
	return crypto.createHash("sha512").update(buf).digest("hex");
}

test("bounded class-bytes cache retains >4096 classes and evicts oldest cleanly at cap", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	const P = T._perfInternals;
	assert.ok(P && typeof P.createBoundedBytesCache === "function", "_perfInternals.createBoundedBytesCache exported");
	assert.ok(P.ENGINE_CLASS_BYTES_CACHE_MAX_ENTRIES >= 16384, "default entry cap raised well past 4096");

	// Past 4096 entries: >4096th class stays cached instead of falling through to ZIP reads
	const largeCache = P.createBoundedBytesCache(
		P.ENGINE_CLASS_BYTES_CACHE_MAX_ENTRIES,
		P.ENGINE_CLASS_BYTES_CACHE_MAX_BYTES,
	);
	let zipReads = 0;
	function getOrRead(key) {
		let v = largeCache.get(key);
		if (v !== undefined) return v;
		zipReads++;
		v = new Uint8Array(64);
		v[0] = key.length & 255;
		largeCache.set(key, v);
		return v;
	}
	for (let i = 0; i < 5000; i++) getOrRead(`pkg/Cls_${i}`);
	assert.equal(zipReads, 5000);
	// Re-reading classes past the old 4096 cliff must hit cache with 0 ZIP reads
	for (let i = 4096; i < 5000; i++) getOrRead(`pkg/Cls_${i}`);
	assert.equal(zipReads, 5000, "classes 4096..4999 must stay cached without re-reading ZIP");

	// Eviction at entry cap + LRU touch on get()
	const small = P.createBoundedBytesCache(4, 0);
	small.set("a", new Uint8Array(4));
	small.set("b", new Uint8Array(4));
	small.set("c", new Uint8Array(4));
	small.set("d", new Uint8Array(4));
	assert.ok(small.get("a") !== undefined, "accessing 'a' at cap promotes it");
	small.set("e", new Uint8Array(4));
	assert.equal(small.size, 4);
	assert.ok(small.has("a"), "recently-used 'a' survived eviction");
	assert.equal(small.has("b"), false, "oldest unused 'b' evicted");
	assert.ok(small.has("e"), "newest 'e' cached");

	// Eviction at byte cap
	const byBytes = P.createBoundedBytesCache(100, 1024);
	for (let i = 0; i < 10; i++) byBytes.set(`k${i}`, new Uint8Array(256));
	assert.ok(byBytes.bytes <= 1024, `byte footprint stays bounded (${byBytes.bytes})`);
	assert.equal(byBytes.has("k0"), false, "oldest entries evicted under byte cap");
	assert.ok(byBytes.has("k9"), "newest entry retained under byte cap");

	// Fast accessFlags reader distinguishes interface vs class without full parseClass
	const ifaceBytes = makeMinimalClass("com/example/MyAccessor", 0x0601); // PUBLIC | INTERFACE | ABSTRACT
	const clsBytes = makeMinimalClass("com/example/MyMixin", 0x0021); // PUBLIC | SUPER
	assert.equal((P.readClassAccessFlags(ifaceBytes) & 0x0200) !== 0, true);
	assert.equal((P.readClassAccessFlags(clsBytes) & 0x0200) !== 0, false);
	assert.equal(P.readClassAccessFlags(new Uint8Array(4)), 0);
});

test("dropped-mixin suffix index matches full-scan precedence without rescanning mod entries", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	const P = T._perfInternals;

	const mods = [];
	for (let mi = 0; mi < 20; mi++) {
		const entries = new Map();
		for (let ei = 0; ei < 300; ei++) {
			entries.set(`com/mod${mi}/sub/Class_${ei}.class`, { tag: `m${mi}_c${ei}` });
		}
		if (mi === 3) entries.set("com/shared/mixin/CommonMixin.class", { tag: "mod3_shared" });
		if (mi === 14) {
			entries.set("com/shared/mixin/CommonMixin.class", { tag: "mod14_preferred" });
			entries.set("org/other/mixin/UniqueDroppedMixin.class", { tag: "mod14_unique" });
		}
		mods.push({ id: `mod${mi}`, dir: { entries } });
	}

	const suffixIndex = P.buildDroppedMixinSuffixIndex(mods);
	// Preferred mod wins over earlier mod with same simple class name
	const hitPref = P.lookupDroppedMixinEntry(suffixIndex, "CommonMixin.class", "com/shared/mixin", mods[14]);
	assert.equal(hitPref && hitPref.meta.tag, "mod14_preferred");

	// Without preferred mod match, falls back across mods in mod order
	const hitOther = P.lookupDroppedMixinEntry(suffixIndex, "CommonMixin.class", "com/shared/mixin", mods[0]);
	assert.equal(hitOther && hitOther.meta.tag, "mod3_shared");

	// Package prefix filter respected
	const hitWrongPkg = P.lookupDroppedMixinEntry(suffixIndex, "UniqueDroppedMixin.class", "com/wrong", mods[14]);
	assert.equal(hitWrongPkg, null);
	const hitRightPkg = P.lookupDroppedMixinEntry(suffixIndex, "UniqueDroppedMixin.class", "org/other", mods[0]);
	assert.equal(hitRightPkg && hitRightPkg.meta.tag, "mod14_unique");

	// Missing entry returns null
	assert.equal(P.lookupDroppedMixinEntry(suffixIndex, "NoSuchMixin.class", "", mods[0]), null);
});

test("dir-level memoization avoids redundant descriptor, client-only, and native rescans across loader calls", () => {
	let decodeCalls = 0;
	const RealTextDecoder = TextDecoder;
	class CountingTextDecoder extends RealTextDecoder {
		decode(input, options) {
			decodeCalls++;
			return super.decode(input, options);
		}
	}
	const { EaglerJvmTranslator: T } = loadTranslator({ TextDecoder: CountingTextDecoder });

	const clientClassEntries = [];
	for (let i = 0; i < 25; i++) {
		clientClassEntries.push({
			name: `com/example/clientmod/Widget${i}.class`,
			data: makeMinimalClass(`com/example/clientmod/Widget${i}`, 0x0021, ["net/minecraft/client/Minecraft"]),
			deflate: true,
		});
	}
	const nestedCleanJar = buildZip([
		{
			name: "fabric.mod.json",
			data: JSON.stringify({ schemaVersion: 1, id: "client_sub", version: "1.0.0", environment: "client" }),
			deflate: true,
		},
	]);
	const clientOnlyStarJar = {
		filename: "client-star-1.0.0.jar",
		bytes: buildZip([
			{
				name: "fabric.mod.json",
				data: JSON.stringify({
					schemaVersion: 1,
					id: "client_star",
					version: "1.0.0",
					environment: "*",
					depends: { minecraft: "26.3" },
					jars: [{ file: "META-INF/jars/client-sub.jar" }],
				}),
				deflate: true,
			},
			{ name: "META-INF/jars/client-sub.jar", data: Buffer.from(nestedCleanJar), deflate: false },
			...clientClassEntries,
		]),
	};

	// First pass across client + server populates dir-level caches
	T.engineLacksFabric([clientOnlyStarJar], { side: "client" });
	T.engineLacksFabric([clientOnlyStarJar], { side: "server" });
	const afterFirstPass = decodeCalls;
	assert.ok(afterFirstPass > 0, "initial scan must decode descriptor and class constant pools");

	// Repeated createEngineLoader calls (plan client, plan server, engineJarsNeedServer, lacksFabric)
	// must reuse cached descriptor, _detectedClientOnly, and _nativeReason on dir with ZERO extra decodes.
	const pClient = T.planEngineMods([clientOnlyStarJar], { side: "client" });
	const pServer = T.planEngineMods([clientOnlyStarJar], { side: "server" });
	const needsServer = T.engineJarsNeedServer([clientOnlyStarJar]);
	T.engineLacksFabric([clientOnlyStarJar], { side: "client" });
	T.engineLacksFabric([clientOnlyStarJar], { side: "server" });

	assert.equal(pClient[0].status, "active");
	assert.equal(pServer[0].status, "elsewhere", "detected client-only mod stays elsewhere on server");
	assert.equal(needsServer, false, "detected client-only mod must not trigger server mod engine");
	assert.equal(
		decodeCalls,
		afterFirstPass,
		`expected 0 redundant UTF-8 decodes after initial dir memoization, got ${decodeCalls - afterFirstPass}`,
	);

	// Native binary detection is also cached on dir and stays blocked across repeated plans
	const nativeInner = buildZip([{ name: "natives/win64/custom_native.dll", data: "MZ" }]);
	const nativeModJar = {
		filename: "custom-native-1.0.0.jar",
		bytes: buildZip([
			{
				name: "fabric.mod.json",
				data: JSON.stringify({ schemaVersion: 1, id: "custom_native", version: "1.0.0", depends: { minecraft: "26.3" } }),
				deflate: true,
			},
			{ name: "META-INF/jars/inner_native.jar", data: Buffer.from(nativeInner), deflate: false },
		]),
	};
	const nat1 = T.planEngineMods([nativeModJar], { side: "client" });
	const decodesAfterNat1 = decodeCalls;
	const nat2 = T.planEngineMods([nativeModJar], { side: "client" });
	assert.equal(nat1[0].status, "error");
	assert.equal(nat1[0].impossible, true);
	assert.equal(nat2[0].reason, nat1[0].reason);
	assert.equal(decodeCalls, decodesAfterNat1, "native-mod rescan must reuse dir cache");
});

test("OneClient desktop/native mods are blocked with plain-English reasons and skipped in .mrpack before download", async () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	const fetchedUrls = [];
	const goodModBytes = Buffer.from("FAKE_VALID_MOD_JAR_BYTES");
	const M = loadModrinth(async (urlStr) => {
		fetchedUrls.push(String(urlStr));
		return new Response(goodModBytes, { status: 200 });
	});

	const oneClientBlocked = [
		["polydium", "hbSfT032", "", /Vulkan|Sodium|renderer/i],
		["gla", "I8Eiesvj", "", /macOS|OpenGL|libgla/i],
		["macos-input-fixes", "x9BrsVME", "macos-input-fixes-helper", /macOS|dylib/i],
		["windows-priority-boost", "7ZoK90Xo", "windowspriorityboost", /Windows|MMCSS/i],
		["cubes-without-borders", "ETlrkaYF", "cwb", /borderless|window/i],
		["slipstream", "XDGYMuZ6", "", /macOS|Metal|OpenGL/i],
		["irenehotwire", "6CCeZxnF", "hotwire", /hotswap|JVM|native/i],
	];

	for (const [slug, pid, alias, pattern] of oneClientBlocked) {
		const mReason = M.getImpossibleModReason(slug, pid);
		const tReason = T.getImpossibleModReason(slug);
		assert.ok(mReason && mReason === tReason, `${slug} reason must match across translator and modrinth`);
		assert.equal(M.getImpossibleModReason("", pid), mReason, `${pid} must resolve by project ID`);
		assert.match(mReason, pattern, `${slug} reason must be plain English`);
		assert.ok(!mReason.includes("\u2014"), `${slug} reason must not contain em dashes`);
		assert.ok(mReason.length <= 135, `${slug} reason must stay concise (${mReason.length})`);
		if (alias) {
			assert.equal(T.getImpossibleModReason(alias), mReason, `${alias} must resolve in translator`);
			assert.equal(M.getImpossibleModReason(alias), mReason, `${alias} must resolve in modrinth`);
		}
	}

	// Pure-Java C2ME remains allowed (its optional native JiJ is caught separately by native binary scan)
	assert.equal(T.isImpossibleModId("c2me"), false);
	assert.equal(M.isImpossibleMod("c2me"), false);

	// .mrpack pre-filter skips blocked mods by URL project ID, filename stem, and override filename BEFORE downloading
	const dummyBytes = Buffer.from("NEVER_DOWNLOADED");
	const index = {
		formatVersion: 1,
		game: "minecraft",
		versionId: "0.1.0",
		name: "OneClient Filter Test Pack",
		dependencies: { minecraft: "26.3", "fabric-loader": "0.19.5" },
		files: [
			{
				path: "mods/fabric-api-0.170.0+26.3.jar",
				hashes: { sha1: sha1Hex(goodModBytes), sha512: sha512Hex(goodModBytes) },
				env: { client: "required", server: "required" },
				downloads: ["https://cdn.modrinth.com/data/P7dR8mSH/versions/v1/fabric-api-0.170.0%2B26.3.jar"],
				fileSize: goodModBytes.length,
			},
			{
				path: "mods/polydium-1.5.3+26.3.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/hbSfT032/versions/tuKQNnFn/polydium-1.5.3%2B26.3.jar"],
				fileSize: 2289212,
			},
			{
				path: "mods/gla-1.3.0.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/I8Eiesvj/versions/tCtad8jZ/gla-1.3.0.jar"],
				fileSize: 4155539,
			},
			{
				path: "mods/macos-input-fixes-1.17.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/x9BrsVME/versions/wW5NeSuJ/macos-input-fixes-1.17.jar"],
				fileSize: 147636,
			},
			{
				path: "mods/WindowsPriorityBoost-1.0.0.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/7ZoK90Xo/versions/ZKOItDNB/WindowsPriorityBoost-1.0.0.jar"],
				fileSize: 3130093,
			},
			{
				path: "mods/cwb-5.0.1+26.3.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/ETlrkaYF/versions/CGyl1P7E/cwb-5.0.1%2B26.3.jar"],
				fileSize: 94784,
			},
			{
				path: "mods/slipstream-26.3-fabric-0.3.1.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/XDGYMuZ6/versions/b1sqU1ED/slipstream-26.3-fabric-0.3.1.jar"],
				fileSize: 215537,
			},
			{
				path: "mods/hotwire-0.9.8.3-beta.7+mc26.1-26.4.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://cdn.modrinth.com/data/6CCeZxnF/versions/Xdin8DZI/hotwire-0.9.8.3-beta.7%2Bmc26.1-26.4.jar"],
				fileSize: 5322699,
			},
			{
				// Filename-only fallback (no Modrinth project ID in URL)
				path: "mods/sodium-fabric-0.9.4+mc26.3.jar",
				hashes: { sha1: sha1Hex(dummyBytes), sha512: sha512Hex(dummyBytes) },
				env: { client: "required", server: "unsupported" },
				downloads: ["https://github.com/example/releases/download/v1/sodium-fabric-0.9.4+mc26.3.jar"],
				fileSize: 1918734,
			},
		],
	};
	const mrpackZip = buildZip([
		{ name: "modrinth.index.json", data: JSON.stringify(index), deflate: true },
		{ name: "overrides/mods/Ixeris-4.7.1+26.3-fabric.jar", data: "OVERRIDE_IXERIS", deflate: false },
	]);

	const parsed = M.parseMrpack(mrpackZip, "oneclient-test.mrpack");
	assert.equal(parsed.ok, true);
	assert.equal(parsed.clientFiles.length, 1, "only fabric-api should remain in clientFiles");
	assert.equal(parsed.clientFiles[0].filename, "fabric-api-0.170.0+26.3.jar");
	assert.equal(parsed.skippedIncompatible.length, 9, "all 8 blocked downloads + 1 blocked override skipped");
	assert.equal(parsed.overrides.length, 0, "blocked override mod must not be extracted");

	const prep = await M.prepareModpackInstall(mrpackZip, "oneclient-test.mrpack", {});
	assert.equal(prep.ok, true);
	assert.equal(fetchedUrls.length, 1, "must never fetch any blocked mod URL");
	assert.match(fetchedUrls[0], /fabric-api/);
	assert.equal(prep.entries.length, 1);
	assert.equal(prep.skippedIncompatible.length, 9);
	assert.equal(prep.manifest.skippedIncompatibleCount, 9);
	assert.ok(prep.warnings.length >= 9, "warnings should list skipped incompatible mods");
});
