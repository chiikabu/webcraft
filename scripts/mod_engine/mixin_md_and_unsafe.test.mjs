import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const translatorSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8"
);
const bridgeSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js", import.meta.url),
    "utf8"
);

function makeRuntime({withBridge = false} = {}) {
    const ctx = vm.createContext({
        console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout, atob, btoa,
        Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array,
        BigInt64Array, ArrayBuffer, DataView
    });
    ctx.self = ctx.window = ctx.globalThis = ctx;
    vm.runInContext(translatorSrc, ctx);
    if (withBridge) {
        vm.runInContext(bridgeSrc, ctx);
    }
    const rt = ctx.EaglerJvmTranslator.createRuntime();
    return {ctx, rt};
}

test("Mixin $md$ lookup resolves cross-session hex mismatch, counter drift, and interface defaults", () => {
    const {rt} = makeRuntime();
    const targetName = "net/minecraft/network/syncher/EntityDataSerializers";
    const mapDesc = "Lnet/minecraft/util/CrudeIncrementalIntIdentityHashBiMap;";
    const desc = "()" + mapDesc;
    const sentinel = {__cls: "net/minecraft/util/CrudeIncrementalIntIdentityHashBiMap", tag: "live-serializers"};

    // Target has session B's $md$3efbe9$0 (and a second class tests counter drift $1 + interface default)
    const targetCls = rt.defineClass({
        name: targetName,
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x0021,
        fields: [{name: "SERIALIZERS", descriptor: mapDesc, accessFlags: 0x001A}],
        methods: [{
            name: "fabric_getDataHandlers$fabric-object-builder-api-v1_$md$3efbe9$0",
            descriptor: desc,
            accessFlags: 0x1009,
            code: {bytes: new Uint8Array([0xB2, 0, 1, 0xB0]), maxLocals: 1, maxStack: 2, exceptionTable: []}
        }],
        cp: [null, {tag: 9, owner: targetName, name: "SERIALIZERS", descriptor: mapDesc}],
        bootstrapMethods: [],
        annotations: []
    });
    targetCls.staticFields.SERIALIZERS = sentinel;

    // Caller asks for session A's $md$885255$0 (hex mismatch)
    const resHex = rt.invokeStatic(targetName, "fabric_getDataHandlers$fabric-object-builder-api-v1_$md$885255$0", desc, []);
    assert.equal(resHex, sentinel);

    // Caller asks for session A's $md$885255$1 (hex + counter drift)
    const resDrift = rt.invokeStatic(targetName, "fabric_getDataHandlers$fabric-object-builder-api-v1_$md$885255$1", desc, []);
    assert.equal(resDrift, sentinel);

    // Interface default $md$ method lookup across session hex mismatch
    const ifaceName = "test/MdIface";
    const implName = "test/MdImpl";
    rt.defineClass({
        name: ifaceName,
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x0601,
        fields: [],
        methods: [{
            name: "helper$mod_$md$abcdef$0",
            descriptor: "()I",
            accessFlags: 0x0001,
            code: {bytes: new Uint8Array([0x10, 42, 0xAC]), maxLocals: 1, maxStack: 2, exceptionTable: []}
        }],
        cp: [null],
        bootstrapMethods: [],
        annotations: []
    });
    rt.defineClass({
        name: implName,
        superName: "java/lang/Object",
        interfaces: [ifaceName],
        accessFlags: 0x0021,
        fields: [],
        methods: [{
            name: "<init>",
            descriptor: "()V",
            accessFlags: 0x0001,
            code: {bytes: new Uint8Array([0x2A, 0xB7, 0, 1, 0xB1]), maxLocals: 1, maxStack: 1, exceptionTable: []}
        }],
        cp: [null, {tag: 10, owner: "java/lang/Object", name: "<init>", descriptor: "()V"}],
        bootstrapMethods: [],
        annotations: []
    });
    const inst = rt.newInstance(implName, []);
    assert.equal(rt.invokeVirtual(inst, "helper$mod_$md$123456$0", "()I", []), 42);
});

test("Transformed static @Accessor interface falls back cleanly if target lacks $md$ method", () => {
    const {rt} = makeRuntime();
    const targetName = "net/minecraft/network/syncher/EntityDataSerializers";
    const accName = "net/fabricmc/fabric/mixin/object/builder/EntityDataSerializersAccessor";
    const mapDesc = "Lnet/minecraft/util/CrudeIncrementalIntIdentityHashBiMap;";
    const desc = "()" + mapDesc;
    const sentinel = {__cls: "net/minecraft/util/CrudeIncrementalIntIdentityHashBiMap", tag: "fallback-serializers"};

    // Target was resolved untransformed (no $md$ method at all, e.g. dropped or early-used)
    const targetCls = rt.defineClass({
        name: targetName,
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x0021,
        fields: [{name: "SERIALIZERS", descriptor: mapDesc, accessFlags: 0x001A}],
        methods: [],
        cp: [null],
        bootstrapMethods: [],
        annotations: []
    });
    targetCls.staticFields.SERIALIZERS = sentinel;

    // Accessor interface was already rewritten by Mixin to invokestatic target.<...$md$885255$0>
    rt.defineClass({
        name: accName,
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x0601,
        fields: [],
        methods: [{
            name: "fabric_getDataHandlers",
            descriptor: desc,
            accessFlags: 0x0009,
            annotations: [{
                internalName: "org/spongepowered/asm/mixin/gen/Accessor",
                type: "Lorg/spongepowered/asm/mixin/gen/Accessor;",
                values: {value: "SERIALIZERS"}
            }],
            code: {bytes: new Uint8Array([0xB8, 0, 1, 0xB0]), maxLocals: 0, maxStack: 2, exceptionTable: []}
        }],
        cp: [null, {
            tag: 10,
            owner: targetName,
            name: "fabric_getDataHandlers$fabric-object-builder-api-v1_$md$885255$0",
            descriptor: desc
        }],
        bootstrapMethods: [],
        annotations: [{
            internalName: "org/spongepowered/asm/mixin/Mixin",
            type: "Lorg/spongepowered/asm/mixin/Mixin;",
            values: {value: [{className: targetName}]}
        }]
    });

    const out = rt.invokeStatic(accName, "fabric_getDataHandlers", desc, []);
    assert.equal(out, sentinel);
});

test("incremental cache restores $md$ owners atomically with matching interfaces and generated classes", () => {
    const ctx = vm.createContext({TextEncoder, TextDecoder, Uint8Array, performance, setTimeout, clearTimeout});
    ctx.self = ctx.window = ctx;
    vm.runInContext(translatorSrc.replace("function restoreMixinTarget(",
        "globalThis.restore=restoreMixinTarget; globalThis.key=mixinTargetKey; function restoreMixinTarget("), ctx);
    const bytes = s => new TextEncoder().encode(s);
    const owner = "test/Owner", iface = "test/Accessor", method = "access$md$123456$1";
    const deps = [["test/Owner$Anonymous$123", bytes("generated")]];
    const target = [bytes(method), ["edit"], bytes("base"), ["restored"], deps];
    const accessor = [bytes(method)];
    const cached = new Map(), extras = new Map();
    const restore = (rec, pairs, expected, live = true, sig = "Aa") =>
        ctx.restore([ctx.key(owner, "Aa"), rec, 1, "Aa", pairs], owner, sig, new Set(expected), live, cached, extras);
    assert.equal(ctx.key(owner, "BB"), ctx.key(owner, "Aa"), "fixture must collide");
    assert.equal(restore(target, [], []), false, "unpaired $md$ must never replay");
    assert.equal(restore(target, [], [iface]), false);
    assert.equal(restore(target, [[iface, null]], [iface]), false);
    assert.equal(restore(target, [[iface, accessor]], [iface], false), false, "no cross-profile session reuse");
    assert.equal(restore(target, [[iface, accessor]], [iface], true, "BB"), false, "compare full decisions");
    for (const name of ["$Args$1", "org/spongepowered/asm/synthetic/args/Args$1", "$mixinextras$bridge$1", "$Anonymous$1"]) {
        assert.equal(restore([bytes(name)], [], []), false, name);
    }
    assert.equal(cached.size, 0);
    assert.equal(extras.size, 0);
    assert.equal(restore(target, [[iface, accessor]], [iface]), true);
    assert.deepEqual(cached.get(owner).bytes, cached.get(iface).bytes);
    assert.deepEqual(cached.get(owner).edits, ["edit"]);
    assert.deepEqual(cached.get(owner).base, bytes("base"));
    assert.deepEqual(cached.get(owner).restored, ["restored"]);
    assert.deepEqual(extras.get(deps[0][0]), bytes("generated"));
    assert.match(translatorSrc, /const key="v15:"\+side\+":"\+keyHex;/);
    assert.match(translatorSrc, /const incKey="v16:"\+side\+":"\+pd\[0\]\+":"\+pd\[1\]\+":"\+pd\[2\];/);
});

test("sun.misc.Unsafe supports object-offset and static-offset primitive/object access plus array parity", () => {
    const {rt} = makeRuntime({withBridge: true});
    const clsName = "test/UnsafeFields";
    const cls = rt.defineClass({
        name: clsName,
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x0021,
        fields: [
            {name: "fVal", descriptor: "F", accessFlags: 0x0001},
            {name: "dVal", descriptor: "D", accessFlags: 0x0001},
            {name: "iVal", descriptor: "I", accessFlags: 0x0001},
            {name: "jVal", descriptor: "J", accessFlags: 0x0001},
            {name: "sVal", descriptor: "S", accessFlags: 0x0001},
            {name: "cVal", descriptor: "C", accessFlags: 0x0001},
            {name: "bVal", descriptor: "B", accessFlags: 0x0001},
            {name: "zVal", descriptor: "Z", accessFlags: 0x0001},
            {name: "oVal", descriptor: "Ljava/lang/Object;", accessFlags: 0x0001},
            {name: "SF", descriptor: "F", accessFlags: 0x0009},
            {name: "SD", descriptor: "D", accessFlags: 0x0009},
            {name: "SO", descriptor: "Ljava/lang/Object;", accessFlags: 0x0009}
        ],
        methods: [{
            name: "<init>",
            descriptor: "()V",
            accessFlags: 0x0001,
            code: {bytes: new Uint8Array([0x2A, 0xB7, 0, 1, 0xB1]), maxLocals: 1, maxStack: 1, exceptionTable: []}
        }],
        cp: [null, {tag: 10, owner: "java/lang/Object", name: "<init>", descriptor: "()V"}],
        bootstrapMethods: [],
        annotations: []
    });

    const unsafe = rt.getStatic("sun/misc/Unsafe", "theUnsafe", "Lsun/misc/Unsafe;");
    assert.ok(unsafe);
    const clsObj = rt.getClassObject(clsName);
    const getField = (name) => rt.invokeVirtual(clsObj, "getDeclaredField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;", [name]);
    const inst = rt.newInstance(clsName, []);

    const fOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("fVal")]);
    const dOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("dVal")]);
    const iOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("iVal")]);
    const jOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("jVal")]);
    const sOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("sVal")]);
    const cOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("cVal")]);
    const bOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("bVal")]);
    const zOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("zVal")]);
    const oOff = rt.invokeVirtual(unsafe, "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", [getField("oVal")]);

    // Every field must get a distinct offset
    assert.equal(new Set([fOff, dOff, iOff, jOff, sOff, cOff, bOff, zOff, oOff]).size, 9);

    rt.invokeVirtual(unsafe, "putFloat", "(Ljava/lang/Object;JF)V", [inst, fOff, 3.25]);
    assert.equal(rt.invokeVirtual(unsafe, "getFloat", "(Ljava/lang/Object;J)F", [inst, fOff]), Math.fround(3.25));
    assert.equal(rt.getField(inst, clsName, "fVal", "F"), Math.fround(3.25));

    // Bit-level int <-> float reinterpretation on float field
    assert.equal(rt.invokeVirtual(unsafe, "getInt", "(Ljava/lang/Object;J)I", [inst, fOff]), 0x40500000);
    rt.invokeVirtual(unsafe, "putInt", "(Ljava/lang/Object;JI)V", [inst, fOff, 0x3FC00000]);
    assert.equal(rt.invokeVirtual(unsafe, "getFloat", "(Ljava/lang/Object;J)F", [inst, fOff]), 1.5);

    rt.invokeVirtual(unsafe, "putDouble", "(Ljava/lang/Object;JD)V", [inst, dOff, 123.456]);
    assert.equal(rt.invokeVirtual(unsafe, "getDouble", "(Ljava/lang/Object;J)D", [inst, dOff]), 123.456);
    assert.equal(rt.getField(inst, clsName, "dVal", "D"), 123.456);

    rt.invokeVirtual(unsafe, "putInt", "(Ljava/lang/Object;JI)V", [inst, iOff, 77]);
    assert.equal(rt.invokeVirtual(unsafe, "compareAndSwapInt", "(Ljava/lang/Object;JII)Z", [inst, iOff, 77, 99]), 1);
    assert.equal(rt.invokeVirtual(unsafe, "compareAndSwapInt", "(Ljava/lang/Object;JII)Z", [inst, iOff, 77, 100]), 0);
    assert.equal(rt.invokeVirtual(unsafe, "getAndAddInt", "(Ljava/lang/Object;JI)I", [inst, iOff, 5]), 99);
    assert.equal(rt.getField(inst, clsName, "iVal", "I"), 104);

    rt.invokeVirtual(unsafe, "putLong", "(Ljava/lang/Object;JJ)V", [inst, jOff, 1234567890123n]);
    assert.equal(rt.invokeVirtual(unsafe, "getLong", "(Ljava/lang/Object;J)J", [inst, jOff]), 1234567890123n);
    assert.equal(rt.invokeVirtual(unsafe, "compareAndSwapLong", "(Ljava/lang/Object;JJJ)Z", [inst, jOff, 1234567890123n, 42n]), 1);
    assert.equal(rt.getField(inst, clsName, "jVal", "J"), 42n);

    rt.invokeVirtual(unsafe, "putShort", "(Ljava/lang/Object;JS)V", [inst, sOff, -321]);
    assert.equal(rt.invokeVirtual(unsafe, "getShort", "(Ljava/lang/Object;J)S", [inst, sOff]), -321);

    rt.invokeVirtual(unsafe, "putChar", "(Ljava/lang/Object;JC)V", [inst, cOff, 0x03A9]);
    assert.equal(rt.invokeVirtual(unsafe, "getChar", "(Ljava/lang/Object;J)C", [inst, cOff]), 0x03A9);

    rt.invokeVirtual(unsafe, "putByte", "(Ljava/lang/Object;JB)V", [inst, bOff, -42]);
    assert.equal(rt.invokeVirtual(unsafe, "getByte", "(Ljava/lang/Object;J)B", [inst, bOff]), -42);

    rt.invokeVirtual(unsafe, "putBoolean", "(Ljava/lang/Object;JZ)V", [inst, zOff, 1]);
    assert.equal(rt.invokeVirtual(unsafe, "getBoolean", "(Ljava/lang/Object;J)Z", [inst, zOff]), 1);

    const payload = {__cls: "java/lang/Object", k: "v"};
    rt.invokeVirtual(unsafe, "putObject", "(Ljava/lang/Object;JLjava/lang/Object;)V", [inst, oOff, payload]);
    assert.equal(rt.invokeVirtual(unsafe, "getObject", "(Ljava/lang/Object;J)Ljava/lang/Object;", [inst, oOff]), payload);
    assert.equal(rt.invokeVirtual(unsafe, "compareAndSwapObject", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", [inst, oOff, payload, "next"]), 1);
    assert.equal(rt.getField(inst, clsName, "oVal", "Ljava/lang/Object;"), "next");

    // Static field base + offset
    const sfField = getField("SF");
    const sfBase = rt.invokeVirtual(unsafe, "staticFieldBase", "(Ljava/lang/reflect/Field;)Ljava/lang/Object;", [sfField]);
    const sfOff = rt.invokeVirtual(unsafe, "staticFieldOffset", "(Ljava/lang/reflect/Field;)J", [sfField]);
    rt.invokeVirtual(unsafe, "putFloat", "(Ljava/lang/Object;JF)V", [sfBase, sfOff, 7.5]);
    assert.equal(rt.invokeVirtual(unsafe, "getFloat", "(Ljava/lang/Object;J)F", [sfBase, sfOff]), 7.5);
    assert.equal(cls.staticFields.SF, 7.5);

    const sdField = getField("SD");
    const sdBase = rt.invokeVirtual(unsafe, "staticFieldBase", "(Ljava/lang/reflect/Field;)Ljava/lang/Object;", [sdField]);
    const sdOff = rt.invokeVirtual(unsafe, "staticFieldOffset", "(Ljava/lang/reflect/Field;)J", [sdField]);
    rt.invokeVirtual(unsafe, "putDouble", "(Ljava/lang/Object;JD)V", [sdBase, sdOff, -9.125]);
    assert.equal(rt.invokeVirtual(unsafe, "getDouble", "(Ljava/lang/Object;J)D", [sdBase, sdOff]), -9.125);

    // Primitive & Object arrays
    const fArr = new Float32Array(4);
    const fBase = BigInt(rt.invokeVirtual(unsafe, "arrayBaseOffset", "(Ljava/lang/Class;)I", [rt.getClassObject("[F")]));
    const fScale = BigInt(rt.invokeVirtual(unsafe, "arrayIndexScale", "(Ljava/lang/Class;)I", [rt.getClassObject("[F")]));
    rt.invokeVirtual(unsafe, "putFloat", "(Ljava/lang/Object;JF)V", [fArr, fBase + 2n * fScale, 6.5]);
    assert.equal(rt.invokeVirtual(unsafe, "getFloat", "(Ljava/lang/Object;J)F", [fArr, fBase + 2n * fScale]), 6.5);
    assert.equal(fArr[2], 6.5);

    const oArr = [null, null];
    oArr.__cls = "[Ljava/lang/Object;";
    const oBase = BigInt(rt.invokeVirtual(unsafe, "arrayBaseOffset", "(Ljava/lang/Class;)I", [rt.getClassObject("[Ljava/lang/Object;")]));
    const oScale = BigInt(rt.invokeVirtual(unsafe, "arrayIndexScale", "(Ljava/lang/Class;)I", [rt.getClassObject("[Ljava/lang/Object;")]));
    rt.invokeVirtual(unsafe, "putObject", "(Ljava/lang/Object;JLjava/lang/Object;)V", [oArr, oBase + oScale, "hi"]);
    assert.equal(rt.invokeVirtual(unsafe, "getObject", "(Ljava/lang/Object;J)Ljava/lang/Object;", [oArr, oBase + oScale]), "hi");

    // Security boundaries: raw address access and unknown non-array offsets remain rejected
    assert.throws(
        () => rt.invokeVirtual(unsafe, "putFloat", "(JF)V", [0x1000n, 1.0]),
        (e) => e && e.__cls === "java/lang/UnsupportedOperationException"
    );
    assert.throws(
        () => rt.invokeVirtual(unsafe, "putFloat", "(Ljava/lang/Object;JF)V", [null, 16n, 1.0]),
        (e) => e && e.__cls === "java/lang/UnsupportedOperationException"
    );
    assert.throws(
        () => rt.invokeVirtual(unsafe, "putFloat", "(Ljava/lang/Object;JF)V", [inst, 16n, 1.0]),
        (e) => e && e.__cls === "java/lang/UnsupportedOperationException"
    );
});
