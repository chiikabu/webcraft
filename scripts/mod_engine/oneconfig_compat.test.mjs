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

/** Build a minimal valid TTF binary with head, hhea, maxp, hmtx, and cmap format 4. */
function buildMinimalTtf({ unitsPerEm = 1000, ascent = 800, descent = -200, lineGap = 0, codepoint = 65, glyphId = 1, advance = 600, lsb = 40 } = {}) {
	const cmapSub = Buffer.alloc(32);
	cmapSub.writeUInt16BE(4, 0); // format 4
	cmapSub.writeUInt16BE(32, 2); // length
	cmapSub.writeUInt16BE(0, 4); // language
	cmapSub.writeUInt16BE(4, 6); // segCountX2 (2 segments: [cp..cp], [0xFFFF..0xFFFF])
	cmapSub.writeUInt16BE(4, 8); // searchRange
	cmapSub.writeUInt16BE(1, 10); // entrySelector
	cmapSub.writeUInt16BE(0, 12); // rangeShift
	cmapSub.writeUInt16BE(codepoint, 14); // endCount[0]
	cmapSub.writeUInt16BE(0xffff, 16); // endCount[1]
	cmapSub.writeUInt16BE(0, 18); // reservedPad
	cmapSub.writeUInt16BE(codepoint, 20); // startCount[0]
	cmapSub.writeUInt16BE(0xffff, 22); // startCount[1]
	cmapSub.writeInt16BE(glyphId - codepoint, 24); // idDelta[0]
	cmapSub.writeInt16BE(1, 26); // idDelta[1]
	cmapSub.writeUInt16BE(0, 28); // idRangeOffset[0]
	cmapSub.writeUInt16BE(0, 30); // idRangeOffset[1]

	const cmap = Buffer.alloc(4 + 8 + cmapSub.length);
	cmap.writeUInt16BE(0, 0);
	cmap.writeUInt16BE(1, 2);
	cmap.writeUInt16BE(3, 4); // platformID = Windows
	cmap.writeUInt16BE(1, 6); // encodingID = Unicode BMP
	cmap.writeUInt32BE(12, 8);
	cmapSub.copy(cmap, 12);

	const head = Buffer.alloc(54);
	head.writeUInt16BE(unitsPerEm, 18);

	const hhea = Buffer.alloc(36);
	hhea.writeInt16BE(ascent, 4);
	hhea.writeInt16BE(descent, 6);
	hhea.writeInt16BE(lineGap, 8);
	hhea.writeUInt16BE(2, 34); // numOfLongHorMetrics

	const maxp = Buffer.alloc(6);
	maxp.writeUInt16BE(2, 4); // numGlyphs

	const hmtx = Buffer.alloc(8);
	hmtx.writeUInt16BE(0, 0);
	hmtx.writeInt16BE(0, 2);
	hmtx.writeUInt16BE(advance, 4);
	hmtx.writeInt16BE(lsb, 6);

	const tables = [
		["cmap", cmap],
		["head", head],
		["hhea", hhea],
		["hmtx", hmtx],
		["maxp", maxp],
	];
	const headerLen = 12 + tables.length * 16;
	let off = headerLen;
	const header = Buffer.alloc(headerLen);
	header.writeUInt32BE(0x00010000, 0);
	header.writeUInt16BE(tables.length, 4);
	tables.forEach(([tag, buf], i) => {
		const rec = 12 + i * 16;
		header.write(tag, rec, 4, "ascii");
		header.writeUInt32BE(0, rec + 4);
		header.writeUInt32BE(off, rec + 8);
		header.writeUInt32BE(buf.length, rec + 12);
		off += buf.length;
	});
	return Buffer.concat([header, ...tables.map((t) => t[1])]);
}

function makeByteBuffer(rt, buf) {
	const arr = new Int8Array(buf.length);
	for (let i = 0; i < buf.length; i++) arr[i] = buf[i];
	arr.__cls = "[B";
	arr.__elemType = "B";
	return rt.invokeStatic("java/nio/ByteBuffer", "wrap", "([B)Ljava/nio/ByteBuffer;", [arr]);
}

test("jcocoa optional native is allowed in both translator and modrinth while desktop dylibs stay blocked", () => {
	const T = loadTranslator().EaglerJvmTranslator;
	const M = loadModrinth();

	assert.equal(T.detectUnsupportedNativePayload(["META-INF/jars/java-objc-bridge-1.3.0.jar", "libjcocoa.dylib"], "oneconfig"), "");
	assert.equal(M.detectUnsupportedNativePayload(["libjcocoa.dylib"], "oneconfig"), "");
	assert.match(T.detectUnsupportedNativePayload(["natives/libgla.dylib"], "gla"), /libgla\.dylib/);
	assert.match(M.detectUnsupportedNativePayload(["natives/macos_input_fixes.dylib"], "macos-input-fixes"), /macos_input_fixes\.dylib/);
});

test("OneConfig reflection prerequisites: AccessibleObject.override, IMPL_LOOKUP, AnnotationInvocationHandler, and headless AWT", () => {
	const rt = loadTranslator().EaglerJvmTranslator.createRuntime({});

	// AccessibleObject.override syncs with setAccessible / trySetAccessible / isAccessible
	const ao = rt.newInstance("java/lang/reflect/AccessibleObject", "()V");
	assert.equal(Boolean(ao.override), false);
	assert.equal(rt.invokeVirtual(ao, "isAccessible", "()Z", []), 0);
	rt.invokeVirtual(ao, "setAccessible", "(Z)V", [1]);
	assert.equal(Boolean(ao.override), true);
	assert.equal(rt.invokeVirtual(ao, "isAccessible", "()Z", []), 1);
	rt.invokeVirtual(ao, "setAccessible", "(Z)V", [0]);
	assert.equal(Boolean(ao.override), false);
	assert.equal(rt.invokeVirtual(ao, "trySetAccessible", "()Z", []), 1);
	assert.equal(Boolean(ao.override), true);

	// MethodHandles$Lookup.IMPL_LOOKUP is present
	const lkCls = rt._resolveClassNoInit("java/lang/invoke/MethodHandles$Lookup");
	assert.ok(lkCls && lkCls.staticFields && lkCls.staticFields.IMPL_LOOKUP, "IMPL_LOOKUP must exist");
	assert.equal(lkCls.staticFields.IMPL_LOOKUP._lookupModes, 0x7f);

	// AnnotationInvocationHandler is registered with memberValues map field
	const aihCls = rt._resolveClassNoInit("sun/reflect/annotation/AnnotationInvocationHandler");
	assert.ok(aihCls, "AnnotationInvocationHandler must be registered");
	assert.equal(aihCls.fieldDescriptors.memberValues, "Ljava/util/Map;");

	// Headless java.awt stubs needed by PolyCompose ComposeSupport.probe()
	const toolkit = rt.invokeStatic("java/awt/Toolkit", "getDefaultToolkit", "()Ljava/awt/Toolkit;", []);
	assert.ok(toolkit, "Toolkit.getDefaultToolkit() must return stub instance");
	const clip = rt.invokeVirtual(toolkit, "getSystemClipboard", "()Ljava/awt/datatransfer/Clipboard;", []);
	assert.ok(clip, "getSystemClipboard() must return Clipboard stub");
	assert.ok(rt._resolveClassNoInit("java/awt/event/KeyEvent"), "KeyEvent must exist");
	assert.ok(rt._resolveClassNoInit("java/awt/Cursor"), "Cursor must exist");
	assert.ok(rt._resolveClassNoInit("java/awt/Component"), "Component must exist");
});

test("PolyCompose STBTruetype pure-JS parser reads TTF tables and disables SDF dilation by default", () => {
	const rt = loadTranslator().EaglerJvmTranslator.createRuntime({});

	assert.equal(rt.invokeStatic("java/lang/System", "getProperty", "(Ljava/lang/String;)Ljava/lang/String;", ["polycompose.hud.textDilate"]), "0");

	const ttf = buildMinimalTtf({ unitsPerEm: 2048, ascent: 1984, descent: -494, lineGap: 0, codepoint: 65, glyphId: 1, advance: 1380, lsb: 80 });
	const bb = makeByteBuffer(rt, ttf);
	const fi = rt.invokeStatic("org/lwjgl/stb/STBTTFontinfo", "malloc", "()Lorg/lwjgl/stb/STBTTFontinfo;", []);
	assert.ok(fi);

	assert.equal(rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_GetFontOffsetForIndex", "(Ljava/nio/ByteBuffer;I)I", [bb, 0]), 0);
	assert.equal(rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_InitFont", "(Lorg/lwjgl/stb/STBTTFontinfo;Ljava/nio/ByteBuffer;I)Z", [fi, bb, 0]), 1);

	const scale = rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_ScaleForMappingEmToPixels", "(Lorg/lwjgl/stb/STBTTFontinfo;F)F", [fi, 16]);
	assert.ok(Math.abs(scale - 16 / 2048) < 1e-6);

	const asc = new Int32Array(1);
	const desc = new Int32Array(1);
	const gap = new Int32Array(1);
	rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_GetFontVMetrics", "(Lorg/lwjgl/stb/STBTTFontinfo;[I[I[I)V", [fi, asc, desc, gap]);
	assert.equal(asc[0], 1984);
	assert.equal(desc[0], -494);
	assert.equal(gap[0], 0);

	const gid = rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_FindGlyphIndex", "(Lorg/lwjgl/stb/STBTTFontinfo;I)I", [fi, 65]);
	assert.equal(gid, 1);
	assert.equal(rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_FindGlyphIndex", "(Lorg/lwjgl/stb/STBTTFontinfo;I)I", [fi, 90]), 0);

	const adv = new Int32Array(1);
	const lsb = new Int32Array(1);
	rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_GetGlyphHMetrics", "(Lorg/lwjgl/stb/STBTTFontinfo;I[I[I)V", [fi, gid, adv, lsb]);
	assert.equal(adv[0], 1380);
	assert.equal(lsb[0], 80);

	// Free cleanly without throwing
	rt.invokeVirtual(fi, "free", "()V", []);
	assert.equal(rt.invokeStatic("org/lwjgl/stb/STBTruetype", "stbtt_FindGlyphIndex", "(Lorg/lwjgl/stb/STBTTFontinfo;I)I", [fi, 65]), 0);
});

test("KeptMeshes.capture no-op and partial-constructor invokestatic WrapOperation support are present", () => {
	assert.match(translatorSrc, /org\/polyfrost\/compose\/minecraft\/render\/blaze\/KeptMeshes/);
	assert.match(translatorSrc, /capture\(Lorg\/polyfrost\/compose\/minecraft\/render\/blaze\/BlazeRenderer\$Mesh;JI\)V/);
	assert.match(translatorSrc, /const opCode=x\[ox\[i\]\],isStaticCall=opCode===0xB8;/);
	assert.match(translatorSrc, /placed\.push\(\[s,block,\{call,id,isStatic:isStaticCall\}\]\);/);
});
