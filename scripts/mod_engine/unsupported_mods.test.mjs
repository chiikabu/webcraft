import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const wasmDir = path.join(root, "target_teavm_263/wasm-gc");
const translatorSrc = fs.readFileSync(path.join(wasmDir, "minecraft-web-jvm-translator.js"), "utf8");
const modrinthSrc = fs.readFileSync(path.join(wasmDir, "minecraft-web-modrinth.js"), "utf8");
const shellSrc = fs.readFileSync(path.join(wasmDir, "minecraft-web-shell.js"), "utf8");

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
		lh.writeUInt16LE(0, 6);
		lh.writeUInt16LE(0, 8);
		lh.writeUInt32LE(0, 14);
		lh.writeUInt32LE(dataBuf.length, 18);
		lh.writeUInt32LE(dataBuf.length, 22);
		lh.writeUInt16LE(nameBuf.length, 26);
		lh.writeUInt16LE(0, 28);
		locals.push(lh, nameBuf, dataBuf);

		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0);
		ch.writeUInt16LE(20, 4);
		ch.writeUInt16LE(20, 6);
		ch.writeUInt16LE(0, 8);
		ch.writeUInt16LE(0, 10);
		ch.writeUInt32LE(0, 16);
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

function loadModrinth() {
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
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(modrinthSrc).runInContext(ctx);
	return ctx.MinecraftWebModrinth;
}

function loadShell() {
	const listeners = new Map();
	const bodyChildren = [];
	const makeEl = (tag) => ({
		tagName: String(tag || "DIV").toUpperCase(),
		style: {},
		attributes: {},
		children: [],
		hidden: false,
		textContent: "",
		value: "",
		className: "",
		classList: {
			set: new Set(),
			add(c) { this.set.add(c); },
			remove(c) { this.set.delete(c); },
		},
		setAttribute(k, v) { this.attributes[k] = String(v); },
		appendChild(ch) { this.children.push(ch); return ch; },
		addEventListener(k, fn) { (listeners.get(k) || listeners.set(k, []).get(k)).push(fn); },
		focus() {},
		select() {},
		remove() {},
	});
	const doc = {
		readyState: "complete",
		hidden: false,
		body: {
			children: bodyChildren,
			contains: (n) => bodyChildren.includes(n),
			appendChild: (n) => { bodyChildren.push(n); return n; },
		},
		createElement: makeEl,
		getElementById: () => null,
		querySelector: (sel) => sel === 'meta[name="webcraft-version"]' ? { content: "26.3.3-beta.84" } : null,
		addEventListener(k, fn) { (listeners.get(k) || listeners.set(k, []).get(k)).push(fn); },
	};
	const ctx = vm.createContext({
		console: { log() {}, info() {}, warn() {}, error() {} },
		document: doc,
		location: { search: "", href: "https://example.test/", protocol: "https:" },
		navigator: { clipboard: { writeText: () => Promise.resolve() } },
		history: { replaceState() {} },
		performance,
		setTimeout,
		clearTimeout,
		addEventListener(k, fn) { (listeners.get(k) || listeners.set(k, []).get(k)).push(fn); },
		removeEventListener() {},
		URL,
		URLSearchParams,
		Map,
		Set,
		Date,
		Error,
		Promise,
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(shellSrc).runInContext(ctx);
	return { T: ctx.MinecraftWeb, doc, bodyChildren };
}

test("expanded impossible mods are flagged cleanly in both translator and modrinth without false positives", () => {
	const ctx = loadTranslator();
	const T = ctx.EaglerJvmTranslator;
	const M = loadModrinth();

	const mustBlock = [
		["simple-voice-chat", "9eGKb6K1", "voicechat", /UDP|audio/i],
		["plasmo-voice", "1bZhdhsH", "plasmovoice", /UDP|audio/i],
		["essential", "k2ZPuTBm", "essential-container", /PC-only|P2P/i],
		["sable", "T9PomCSv", "sable-rapier", /Rust|sable_rapier/i],
		["auto-sable-physics", "ectCH3sk", "", /Sable|Rust/i],
		["create-aeronautics", "oWaK0Q19", "create_aeronautics", /Sable|physics/i],
		["valkyrien-skies", "V5ujR2yw", "valkyrienskies", /Krunch|physics/i],
		["e4mc", "qANg5Jrr", "e4mc_minecraft", /QUIC|UDP/i],
		["craftpresence", "DFqQfIBR", "craft-presence", /Discord/i],
		["simple-discord-rpc", "ObXSoyrn", "simplerpc", /Discord/i],
		["discord-rich-presence", "lR1OCEJP", "", /Discord/i],
		["vulkanmod-extra", "gglzOxJ8", "", /Vulkan/i],
	];

	for (const [slug, pid, alias, pattern] of mustBlock) {
		const mReason = M.getImpossibleModReason(slug, pid);
		const tReason = T.getImpossibleModReason(slug);
		assert.ok(mReason && mReason === tReason, `${slug} must match across modrinth and translator`);
		assert.equal(M.getImpossibleModReason("", pid), mReason, `${pid} must resolve by project ID`);
		assert.match(mReason, pattern, `${slug} reason should be plain English`);
		assert.ok(!mReason.includes("\u2014"), `${slug} reason must not use em dashes`);
		assert.ok(mReason.length <= 135, `${slug} reason should fit without truncation (${mReason.length})`);
		if (alias) {
			assert.equal(T.getImpossibleModReason(alias), mReason, `${alias} must resolve in translator`);
			assert.equal(M.getImpossibleModReason(alias), mReason, `${alias} must resolve in modrinth`);
		}
	}

	const mustAllow = [
		"create-fly", "distanthorizons", "bobby", "vivecraft", "lithium",
		"ferritecore", "entityculling", "immediatelyfast", "c2me",
		"replaymod", "flashback", "sound-physics-remastered", "continuity", "zoomify",
	];
	for (const okId of mustAllow) {
		assert.equal(T.isImpossibleModId(okId), false, `${okId} must NOT be blocked in translator`);
		assert.equal(M.isImpossibleMod(okId), false, `${okId} must NOT be blocked in modrinth`);
	}

	// Query helper catches natural-language user searches with spaces or "mod"/"shaders" suffixes.
	assert.match(M.getImpossibleQueryReason("Simple Voice Chat"), /UDP|audio/i);
	assert.match(M.getImpossibleQueryReason("Essential Mod"), /PC-only|P2P/i);
	assert.match(M.getImpossibleQueryReason("Iris Shaders"), /Shader Packs/i);
	assert.match(M.getImpossibleQueryReason("Vulkan Mod"), /Vulkan/i);
	assert.match(M.getImpossibleQueryReason("Create Aeronautics"), /Sable/i);
	assert.equal(M.getImpossibleQueryReason("Create Fly"), "");
	assert.equal(M.getImpossibleQueryReason("Distant Horizons"), "");
});

test("static pre-load native binary detection flags desktop binaries without false positives on safe/optional libs", () => {
	const ctx = loadTranslator();
	const T = ctx.EaglerJvmTranslator;
	const M = loadModrinth();

	const fatalCases = [
		[["natives/sable_rapier/libsable_rapier.dll"], "custom_physics", /sable_rapier|Rust/i],
		[["gg/essential/loader/stage2/EssentialLoader.class"], "some_wrapper", /Essential/i],
		[["natives/linux/libcef.so"], "browser_mod", /Chromium|CEF/i],
		[["natives/win/libvlc.dll"], "video_mod", /VLC/i],
		[["bin/ffmpeg.exe"], "clip_mod", /FFmpeg/i],
		[["natives/KrunchJni64.dll"], "ship_mod", /Krunch/i],
		[["natives/libopus.so"], "chat_mod", /voice audio/i],
		[["natives/discord_game_sdk.dll"], "status_mod", /Discord/i],
		[["META-INF/native/libnetty_quiche_linux_x86_64.so"], "tunnel_mod", /QUIC|UDP/i],
		[["natives/custom_engine.dll"], "unlisted_native_mod", /custom_engine\.dll/i],
	];
	for (const [entries, modId, pattern] of fatalCases) {
		const tr = T.detectUnsupportedNativePayload(entries, modId);
		const mr = M.detectUnsupportedNativePayload(entries, modId);
		assert.ok(tr && tr === mr, `both detectors must match for ${entries[0]}`);
		assert.match(tr, pattern);
	}

	// Optional/shimmed libraries and safe/blanket-patched mods must NOT be flagged.
	assert.equal(T.detectUnsupportedNativePayload(["org/sqlite/native/Windows/x86_64/sqlitejdbc.dll"], "pure_java_mod"), "");
	assert.equal(T.detectUnsupportedNativePayload(["com/sun/jna/win32-x86-64/jnidispatch.dll"], "pure_java_mod"), "");
	assert.equal(T.detectUnsupportedNativePayload(["META-INF/native/libnetty_transport_native_epoll_x86_64.so"], "pure_java_mod"), "");
	assert.equal(T.detectUnsupportedNativePayload(["natives/openvr_api.dll"], "vivecraft"), "");
	assert.equal(T.detectUnsupportedNativePayload(["natives/anything.dll"], "distanthorizons"), "");
	assert.equal(T.detectUnsupportedNativePayload(["natives/anything.dll"], "create-fly"), "");

	// Full JAR planning catches both root native binaries AND nested JiJ native binaries before reload.
	const nestedNative = buildTinyZip([{ name: "natives/sable_rapier/sable_rapier.dll", data: "MZ" }]);
	const modWithNestedNative = makeModJar(
		"unlisted-ship-1.0.jar",
		{ id: "unlisted_ship", name: "Unlisted Ship", depends: { minecraft: "26.3" } },
		[{ name: "META-INF/jars/sable_rapier_natives.jar", data: Buffer.from(nestedNative) }],
	);
	const modWithRootNative = makeModJar(
		"mystery-native-1.0.jar",
		{ id: "mystery_native", name: "Mystery Native", depends: { minecraft: "26.3" } },
		[{ name: "natives/win64/my_solver.dll", data: "MZ" }],
	);
	const createFlyJar = makeModJar("create-fly-26.3.jar", { id: "create-fly", name: "Create Fly", depends: { minecraft: "26.3" } });

	const plan = T.planEngineMods([modWithNestedNative, modWithRootNative, createFlyJar], { side: "client" });
	assert.equal(plan[0].status, "error");
	assert.equal(plan[0].impossible, true);
	assert.match(plan[0].reason, /sable_rapier|Rust/i);
	assert.equal(plan[1].status, "error");
	assert.equal(plan[1].impossible, true);
	assert.match(plan[1].reason, /my_solver\.dll/i);
	assert.equal(plan[2].status, "active");

	// Modrinth inspectJarMetadata also surfaces nativeIssue for pre-install blocking.
	const inspected = M.inspectJarMetadata(modWithNestedNative.bytes, modWithNestedNative.filename);
	assert.match(inspected.nativeIssue, /sable_rapier|Rust/i);
});

test("non-mod archives, wrong Minecraft versions, and cascading dependencies report clear root causes without reload", () => {
	const reported = [];
	const ctx = loadTranslator({ MinecraftWeb: { modFailure: (issue) => reported.push(issue) } });
	const T = ctx.EaglerJvmTranslator;

	const oldForge = { filename: "oldmod-1.12.2.jar", bytes: buildTinyZip([{ name: "mcmod.info", data: "[]" }]) };
	const paperPlugin = { filename: "essentialsx.jar", bytes: buildTinyZip([{ name: "plugin.yml", data: "name: Essentials" }]) };
	const badForgeToml = { filename: "broken-forge.jar", bytes: buildTinyZip([{ name: "META-INF/mods.toml", data: "not valid toml [[[" }]) };
	const resourcePack = { filename: "textures.jar", bytes: buildTinyZip([{ name: "pack.mcmeta", data: "{}" }]) };
	const essentialWrapper = { filename: "Essential-container-1.3.jar", bytes: buildTinyZip([{ name: "README.txt", data: "wrapper" }]) };

	const sableJar = makeModJar("sable-1.0.jar", { id: "sable", name: "Sable", depends: { minecraft: "26.3" } });
	const offroadJar = makeModJar("offroad-1.0.jar", { id: "offroad", name: "Offroad", depends: { minecraft: "26.3", sable: "*" } });
	const oldLib = makeModJar("old-lib-1.16.jar", { id: "old_lib", name: "Old Lib", depends: { minecraft: "1.16.5" } });
	const oldLibUser = makeModJar("old-user-1.0.jar", { id: "old_user", name: "Old User", depends: { minecraft: "26.3", old_lib: "*" } });

	const plan = T.planEngineMods(
		[oldForge, paperPlugin, badForgeToml, resourcePack, essentialWrapper, sableJar, offroadJar, oldLib, oldLibUser],
		{ side: "client" },
	);
	assert.equal(plan[0].status, "error");
	assert.match(plan[0].reason, /old Forge.*1\.12/i);
	assert.equal(plan[1].status, "error");
	assert.match(plan[1].reason, /server plugin/i);
	assert.equal(plan[2].status, "error");
	assert.match(plan[2].reason, /Forge mod metadata/i);
	assert.equal(plan[3].status, "error");
	assert.match(plan[3].reason, /resource pack/i);
	assert.equal(plan[4].status, "error");
	assert.equal(plan[4].impossible, true);
	assert.match(plan[4].reason, /Essential/i);

	// Cascading impossible dependency carries the root cause of Sable.
	const offroadRec = plan.find((p) => p.id === "offroad");
	assert.equal(offroadRec.status, "error");
	assert.equal(offroadRec.impossible, true);
	assert.match(offroadRec.reason, /Requires Sable.*cannot run in a browser.*Rust/i);

	// Cascading wrong-version dependency carries the root cause of Old Lib.
	const oldLibRec = plan.find((p) => p.id === "old_lib");
	assert.equal(oldLibRec.status, "inactive");
	assert.equal(oldLibRec.blocked, true);
	assert.match(oldLibRec.reason, /Built for Minecraft 1\.16\.5/i);
	const oldUserRec = plan.find((p) => p.id === "old_user");
	assert.equal(oldUserRec.status, "inactive");
	assert.match(oldUserRec.reason, /Needs Old Lib.*could not load.*1\.16\.5/i);

	// Live engine mode: late-dropping wrong-MC-version or impossible JAR warns immediately without asking for reload.
	const zoomify = makeModJar("zoomify-2.14.0.jar", { id: "zoomify", name: "Zoomify", depends: { minecraft: "26.3" } });
	const loaded = T.engineMods({ side: "client", table: { allocs: [], strings: [], classes: [] }, jars: [zoomify] });
	ctx.__minecraftEngineParts = { wasm: "classes263m.wasm" };
	ctx.__minecraftEngineSite = { mode: "engine", detail: "", side: "client", files: { "zoomify-2.14.0.jar": true }, asked: { "zoomify-2.14.0.jar": true }, open: "", fabric: false, engine: loaded };
	loaded.load();
	reported.length = 0;

	const dropped = T.loadJarBatch([oldLib, sableJar]);
	assert.equal(dropped[0].needsRestart, false, "wrong-MC-version drop must not ask for reload");
	assert.equal(dropped[0].runtimeStatus, "inactive");
	assert.match(dropped[0].runtimeReason, /1\.16\.5/);
	assert.equal(dropped[1].needsRestart, false, "impossible mod drop must not ask for reload");
	assert.equal(dropped[1].runtimeStatus, "error");
	assert.equal(dropped[1].impossible, true);
	assert.equal(reported.length, 2, "both late-dropped broken mods should immediately report to Mod Errors");
});

test("shell modFailure explains cryptic native/UDP/Unsafe/renderer errors in plain English with badges", () => {
	const { T } = loadShell();

	T.modFailure({ mod: "Sable", version: "1.0.0", stage: "Client init", detail: "java.lang.UnsatisfiedLinkError: no sable_rapier in java.library.path" });
	T.modFailure({ mod: "VoiceMod", version: "2.0.0", stage: "Loading", detail: "java.net.SocketException: DatagramSocket disabled" });
	T.modFailure({ mod: "MemMod", version: "1.0.0", stage: "Mod init", detail: "java.lang.UnsupportedOperationException: sun.misc.Unsafe.putFloat raw address access is disabled in browser sandbox" });
	T.modFailure({ mod: "OldMod", version: "1.0.0", stage: "Checking requirements", detail: "Built for Minecraft 1.16.5 (Webcraft runs 26.3 with 1.21.x/1.20.x compat)" });
	T.modFailure({ mod: "Addon", version: "1.0.0", stage: "Checking requirements", detail: "Needs cloth-config, which is not installed" });

	const items = T.modFailures.items();
	assert.equal(items.length, 5);
	assert.equal(items[0].kind, "unsupported");
	assert.equal(items[0].badge, "Not supported");
	assert.match(items[0].detail, /desktop-only native code that browsers block/i);
	assert.match(items[0].detail, /UnsatisfiedLinkError/);

	assert.equal(items[1].kind, "unsupported");
	assert.match(items[1].detail, /raw UDP networking that browsers block/i);

	assert.equal(items[2].kind, "unsupported");
	assert.match(items[2].detail, /direct PC memory access that browsers block/i);

	assert.equal(items[3].kind, "version");
	assert.equal(items[3].badge, "Wrong version");

	assert.equal(items[4].kind, "missing");
	assert.equal(items[4].badge, "Missing mod");

	for (const it of items) {
		assert.ok(!it.detail.includes("\u2014"), "no em dashes in plain-English errors");
		assert.ok(!it.stage.includes("\u2014"), "no em dashes in stage labels");
	}
});
