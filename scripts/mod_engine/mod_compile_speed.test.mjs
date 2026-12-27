import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import vm from "node:vm";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const translatorPath = path.join(root, "target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js");
const translatorSrc = fs.readFileSync(translatorPath, "utf8");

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
		lh.writeUInt16LE(method, 8);
		lh.writeUInt32LE(crc, 14);
		lh.writeUInt32LE(compBuf.length, 18);
		lh.writeUInt32LE(rawBuf.length, 22);
		lh.writeUInt16LE(nameBuf.length, 26);
		locals.push(lh, nameBuf, compBuf);

		const ch = Buffer.alloc(46);
		ch.writeUInt32LE(0x02014b50, 0);
		ch.writeUInt16LE(20, 4);
		ch.writeUInt16LE(20, 6);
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

function makeClassWithUtf8(internalName, utf8Strings = []) {
	const parts = [];
	const hdr = Buffer.alloc(10);
	hdr.writeUInt32BE(0xcafebabe, 0);
	hdr.writeUInt16BE(0, 4);
	hdr.writeUInt16BE(61, 6);
	const allUtf8 = [internalName, "java/lang/Object", ...utf8Strings];
	hdr.writeUInt16BE(1 + allUtf8.length + 2, 8);
	parts.push(hdr);
	for (const s of allUtf8) {
		const sb = Buffer.from(s, "utf8");
		const ent = Buffer.alloc(3 + sb.length);
		ent[0] = 1;
		ent.writeUInt16BE(sb.length, 1);
		sb.copy(ent, 3);
		parts.push(ent);
	}
	const c1 = Buffer.alloc(3); c1[0] = 7; c1.writeUInt16BE(1, 1);
	const c2 = Buffer.alloc(3); c2[0] = 7; c2.writeUInt16BE(2, 1);
	const tail = Buffer.alloc(14);
	tail.writeUInt16BE(0x0021, 0);
	tail.writeUInt16BE(allUtf8.length + 1, 2);
	tail.writeUInt16BE(allUtf8.length + 2, 4);
	parts.push(c1, c2, tail);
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
		Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array,
		Float32Array, Float64Array, BigInt64Array, ArrayBuffer, DataView,
		...extra,
	});
	ctx.window = ctx.self = ctx.globalThis = ctx;
	new vm.Script(translatorSrc).runInContext(ctx);
	return ctx;
}

test("single-pass Aho-Corasick remap262ClassBytes skips clean 26.3 classes and remaps 26.2/1.21 entries accurately", () => {
	let decodeCalls = 0;
	const RealTD = TextDecoder;
	class CountingTD extends RealTD {
		decode(input, opts) {
			decodeCalls++;
			return super.decode(input, opts);
		}
	}
	const { EaglerJvmTranslator: T } = loadTranslator({ TextDecoder: CountingTD });

	// Clean 26.3 class: returns original buffer reference with 0 UTF-8 decodes
	const clean = makeClassWithUtf8("org/example/Clean263", [
		"net/minecraft/client/Minecraft",
		"net/minecraft/resources/Identifier",
		"(Lnet/minecraft/client/gui/screens/Screen;IIF)V",
		"normalMethodName",
	]);
	const beforeClean = decodeCalls;
	const outClean = T.remap262ClassBytes(clean, false, false);
	assert.strictEqual(outClean, clean, "clean 26.3 class returns exact original Uint8Array");
	assert.equal(decodeCalls, beforeClean, "clean 26.3 class triggers 0 TextDecoder.decode calls");

	// Already-migrated GuiGraphicsExtractor stays unchanged
	const migrated = makeClassWithUtf8("org/example/Migrated263", [
		"(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V",
	]);
	assert.strictEqual(T.remap262ClassBytes(migrated, false, false), migrated);

	// Legacy 26.2 + 1.21 class: remaps blaze3d, ResourceLocation, GuiGraphics, MODIFY_ENTRIES_ALL
	const legacy = makeClassWithUtf8("org/example/LegacyMod", [
		"com/mojang/blaze3d/pipeline/RenderPipeline",
		"net/minecraft/resources/ResourceLocation",
		"net/minecraft/client/gui/GuiGraphics",
		"MODIFY_ENTRIES_ALL",
	]);
	const outLegacy = T.remap262ClassBytes(legacy, true, false);
	assert.notStrictEqual(outLegacy, legacy, "legacy class bytes must be remapped");
	// Verify parsed class is still valid bytecode and contains the exact remapped UTF-8 strings
	assert.equal(T.parseClass(outLegacy).name, "org/example/LegacyMod");
	const outStr = Buffer.from(outLegacy).toString("utf8");
	assert.ok(outStr.includes("com/mojang/renderpearl/api/pipeline/RenderPipeline"));
	assert.ok(outStr.includes("net/minecraft/resources/Identifier"));
	assert.ok(outStr.includes("net/minecraft/client/gui/GuiGraphicsExtractor"));
	assert.ok(outStr.includes("MODIFY_OUTPUT_ALL"));
});

test("inlined primitive & object array stores work identically in engine mode and preserve arraySet notifications", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	const rt = T.createRuntime();
	const mirroredWrites = [];
	// Simulate active WASM-GC engine mode so inline stores emit the __e guard
	rt._engine = {
		given() { return null; },
		allocFor() { return null; },
		arraySet(arr, idx) {
			mirroredWrites.push([arr.__cls, idx, arr[idx]]);
		},
	};

	const clsName = "test/ArrayStoreOps";
	rt.defineClass({
		name: clsName,
		superName: "java/lang/Object",
		interfaces: [],
		accessFlags: 0x0021,
		fields: [],
		methods: [
			{
				name: "storeByte",
				descriptor: "([BII)V",
				accessFlags: 0x0009,
				// aload_0; iload_1; iload_2; bastore; return
				code: { bytes: new Uint8Array([0x2A, 0x1B, 0x1C, 0x54, 0xB1]), maxLocals: 3, maxStack: 3, exceptionTable: [] },
			},
			{
				name: "storeBool",
				descriptor: "([ZIZ)V",
				accessFlags: 0x0009,
				code: { bytes: new Uint8Array([0x2A, 0x1B, 0x1C, 0x54, 0xB1]), maxLocals: 3, maxStack: 3, exceptionTable: [] },
			},
			{
				name: "storeChar",
				descriptor: "([CII)V",
				accessFlags: 0x0009,
				code: { bytes: new Uint8Array([0x2A, 0x1B, 0x1C, 0x55, 0xB1]), maxLocals: 3, maxStack: 3, exceptionTable: [] },
			},
			{
				name: "storeInt",
				descriptor: "([III)V",
				accessFlags: 0x0009,
				code: { bytes: new Uint8Array([0x2A, 0x1B, 0x1C, 0x4F, 0xB1]), maxLocals: 3, maxStack: 3, exceptionTable: [] },
			},
			{
				name: "storeObj",
				descriptor: "([Ljava/lang/String;ILjava/lang/Object;)V",
				accessFlags: 0x0009,
				code: { bytes: new Uint8Array([0x2A, 0x1B, 0x1C, 0x53, 0xB1]), maxLocals: 3, maxStack: 3, exceptionTable: [] },
			},
		],
		cp: [null],
		bootstrapMethods: [],
		annotations: [],
	});

	// 1. Local JVM arrays (__e === undefined): fast path stores coerced values with 0 arraySet calls
	const ba = rt._newPrimitiveArray(8, 4);
	rt.invokeStatic(clsName, "storeByte", "([BII)V", [ba, 1, 200]);
	assert.equal(ba[1], -56);

	const za = rt._newPrimitiveArray(4, 4);
	rt.invokeStatic(clsName, "storeBool", "([ZIZ)V", [za, 2, 3]);
	assert.equal(za[2], 1, "boolean array masks to 0/1 via H.bastore fallback");

	const ca = rt._newPrimitiveArray(5, 4);
	rt.invokeStatic(clsName, "storeChar", "([CII)V", [ca, 0, -1]);
	assert.equal(ca[0], 65535);

	const sa = rt._newObjectArray("java/lang/String", 3);
	rt.invokeStatic(clsName, "storeObj", "([Ljava/lang/String;ILjava/lang/Object;)V", [sa, 0, "hello"]);
	rt.invokeStatic(clsName, "storeObj", "([Ljava/lang/String;ILjava/lang/Object;)V", [sa, 1, null]);
	assert.equal(sa[0], "hello");
	assert.equal(sa[1], null);
	assert.throws(
		() => rt.invokeStatic(clsName, "storeObj", "([Ljava/lang/String;ILjava/lang/Object;)V", [sa, 2, { __cls: "java/lang/Integer" }]),
		(err) => err && err.__cls === "java/lang/ArrayStoreException",
	);
	assert.throws(
		() => rt.invokeStatic(clsName, "storeInt", "([III)V", [rt._newPrimitiveArray(10, 2), 5, 1]),
		(err) => err && err.__cls === "java/lang/ArrayIndexOutOfBoundsException",
	);
	assert.equal(mirroredWrites.length, 0);

	// 2. Engine-mirrored arrays (__e !== undefined): must fall back to H.*store and call arraySet
	const mia = rt._newPrimitiveArray(10, 4);
	mia.__e = 42;
	rt.invokeStatic(clsName, "storeInt", "([III)V", [mia, 2, 12345]);
	assert.equal(mia[2], 12345);
	assert.deepEqual(mirroredWrites, [["[I", 2, 12345]]);
});

test("native ASM ClassReader and ByteVector fast paths match ASM 9.10.1 semantics", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	const rt = T.createRuntime();
	const P = T._perfInternals;

	// Define minimal ClassReader & ByteVector classes with exact ASM field names
	rt.defineClass({
		name: "org/objectweb/asm/ClassReader",
		superName: "java/lang/Object",
		interfaces: [],
		accessFlags: 0x0021,
		fields: [
			{ name: "classFileBuffer", descriptor: "[B", accessFlags: 0x0010 },
			{ name: "cpInfoOffsets", descriptor: "[I", accessFlags: 0x0012 },
			{ name: "constantUtf8Values", descriptor: "[Ljava/lang/String;", accessFlags: 0x0012 },
		],
		methods: [],
		cp: [null],
		bootstrapMethods: [],
		annotations: [],
	});
	rt.defineClass({
		name: "org/objectweb/asm/ByteVector",
		superName: "java/lang/Object",
		interfaces: [],
		accessFlags: 0x0021,
		fields: [
			{ name: "data", descriptor: "[B", accessFlags: 0x0000 },
			{ name: "length", descriptor: "I", accessFlags: 0x0000 },
		],
		methods: [],
		cp: [null],
		bootstrapMethods: [],
		annotations: [],
	});

	P.installAsmFastPaths(rt);

	// Test ClassReader fast paths
	const raw = new Int8Array(32);
	// offset 2: short 0x0001 (cpIdx=1) -> cpInfoOffsets[1]=10 -> len=5, "Hello"
	raw[2] = 0; raw[3] = 1;
	// offset 4: short -2 (0xFFFE), int 0x12345678 at offset 6
	raw[4] = -1; raw[5] = -2;
	raw[6] = 0x12; raw[7] = 0x34; raw[8] = 0x56; raw[9] = 0x78;
	// offset 10: utf8 len=5, "Hello"
	raw[10] = 0; raw[11] = 5;
	raw[12] = 72; raw[13] = 101; raw[14] = 108; raw[15] = 108; raw[16] = 111;
	// offset 18: class ref -> cpIdx 2 -> cpInfoOffsets[2] = 2 (points to utf8 cpIdx 1)
	raw[18] = 0; raw[19] = 2;

	const cr = {
		__cls: "org/objectweb/asm/ClassReader",
		classFileBuffer: raw,
		cpInfoOffsets: new Int32Array([0, 10, 2]),
		constantUtf8Values: [null, null, null],
	};
	assert.equal(rt.invokeVirtual(cr, "readByte", "(I)I", [4]), 0xff);
	assert.equal(rt.invokeVirtual(cr, "readUnsignedShort", "(I)I", [4]), 0xfffe);
	assert.equal(rt.invokeVirtual(cr, "readShort", "(I)S", [4]), -2);
	assert.equal(rt.invokeVirtual(cr, "readInt", "(I)I", [6]), 0x12345678);
	assert.equal(rt.invokeVirtual(cr, "readUTF8", "(I[C)Ljava/lang/String;", [0, null]), null);
	assert.equal(rt.invokeVirtual(cr, "readUTF8", "(I[C)Ljava/lang/String;", [2, null]), "Hello");
	assert.equal(cr.constantUtf8Values[1], "Hello");
	assert.equal(rt.invokeVirtual(cr, "readClass", "(I[C)Ljava/lang/String;", [18, null]), "Hello");

	// Test ByteVector fast paths (auto-enlarge, primitives, null/non-null putByteArray, modified UTF-8)
	const bv = { __cls: "org/objectweb/asm/ByteVector", data: rt._newPrimitiveArray(8, 4), length: 0 };
	rt.invokeVirtual(bv, "putByte", "(I)Lorg/objectweb/asm/ByteVector;", [0xab]);
	rt.invokeVirtual(bv, "put11", "(II)Lorg/objectweb/asm/ByteVector;", [1, 2]);
	rt.invokeVirtual(bv, "putShort", "(I)Lorg/objectweb/asm/ByteVector;", [0x0304]);
	rt.invokeVirtual(bv, "put12", "(II)Lorg/objectweb/asm/ByteVector;", [5, 0x0607]);
	rt.invokeVirtual(bv, "putInt", "(I)Lorg/objectweb/asm/ByteVector;", [0x08090a0b]);
	rt.invokeVirtual(bv, "putUTF8", "(Ljava/lang/String;)Lorg/objectweb/asm/ByteVector;", ["abc"]);
	const srcBytes = rt._newPrimitiveArray(8, 3);
	srcBytes[0] = 9; srcBytes[1] = 10; srcBytes[2] = 11;
	rt.invokeVirtual(bv, "putByteArray", "([BII)Lorg/objectweb/asm/ByteVector;", [srcBytes, 1, 2]);
	rt.invokeVirtual(bv, "putByteArray", "([BII)Lorg/objectweb/asm/ByteVector;", [null, 0, 2]);
	assert.equal(bv.length, 1 + 2 + 2 + 3 + 4 + 5 + 2 + 2);
	assert.deepEqual(
		Array.from(bv.data.subarray(0, 19), (v) => v & 0xff),
		[0xab, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0, 3, 97, 98, 99, 10, 11],
	);

	rt.invokeVirtual(bv, "putUTF8", "(Ljava/lang/String;)Lorg/objectweb/asm/ByteVector;", ["hi\u00e9"]);
	assert.equal(bv.length, 27);
	assert.deepEqual(Array.from(bv.data.subarray(21, 27), (v) => v & 0xff),
		[0, 4, 104, 105, 195, 169]);
	rt.invokeVirtual(bv, "putUTF8", "(Ljava/lang/String;)Lorg/objectweb/asm/ByteVector;", ["A\u0000\u00e9\ud83d\ude00"]);
	assert.deepEqual(Array.from(bv.data.subarray(27, 40), (v) => v & 0xff),
		[0, 11, 65, 192, 128, 195, 169, 237, 160, 189, 237, 184, 128]);
});

test("engineJarsNeedServer skips *-env mods with strictly client entrypoints & client-only mixins", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();

	const clientOnlyStar = {
		filename: "polysprint-test.jar",
		bytes: buildZip([
			{
				name: "fabric.mod.json",
				data: JSON.stringify({
					schemaVersion: 1,
					id: "polysprint_test",
					version: "1.0.0",
					environment: "*",
					entrypoints: { client: ["org.example.ClientEntry"] },
					mixins: ["mixins.polysprint_test.json"],
				}),
			},
			{
				name: "mixins.polysprint_test.json",
				data: JSON.stringify({
					package: "org.example.mixin",
					client: ["Mixin_Sprint"],
				}),
			},
			{
				name: "org/example/ClientEntry.class",
				data: makeClassWithUtf8("org/example/ClientEntry", ["net/minecraft/world/entity/player/Player"]),
			},
		]),
	};

	const serverContentMod = {
		filename: "real-server-mod.jar",
		bytes: buildZip([
			{
				name: "fabric.mod.json",
				data: JSON.stringify({
					schemaVersion: 1,
					id: "real_server_mod",
					version: "1.0.0",
					environment: "*",
					entrypoints: { main: ["org.example.MainEntry"] },
				}),
			},
		]),
	};

	assert.equal(T.engineJarsNeedServer([clientOnlyStar]), false);
	assert.equal(T.engineJarsNeedServer([clientOnlyStar, serverContentMod]), true);
});

test("detectUnsupportedNativePayload fast path keeps native binary detection exact", () => {
	const { EaglerJvmTranslator: T } = loadTranslator();
	assert.equal(
		T.detectUnsupportedNativePayload(["com/example/Foo.class", "assets/mod/logo.png", "META-INF/MANIFEST.MF"], "safe_mod"),
		"",
	);
	assert.match(
		T.detectUnsupportedNativePayload(["com/example/Foo.class", "natives/win64/physics_native.dll"], "phys_mod"),
		/physics_native\.dll/,
	);
	assert.match(
		T.detectUnsupportedNativePayload(["gg/essential/loader/stage2/EssentialLoader.class"], "essential_wrap"),
		/Essential/i,
	);
	assert.match(
		T.detectUnsupportedNativePayload(["natives/sable/libsable_rapier.so"], "sable_mod"),
		/sable_rapier/i,
	);
});
