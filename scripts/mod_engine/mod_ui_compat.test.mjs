import { strict as assert } from "node:assert";
import test from "node:test";
import { existsSync, readFileSync } from "node:fs";
import { gunzipSync } from "node:zlib";
import vm from "node:vm";

const translatorUrl = new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url);
const bridgeUrl = new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js", import.meta.url);
const mixinsUrl = new URL("./mixins.txt", import.meta.url);

const translatorSrc = readFileSync(translatorUrl, "utf8");
const bridgeSrc = readFileSync(bridgeUrl, "utf8");

function makeTranslatorRuntime(withBridge = false) {
    const ctx = vm.createContext({
        console,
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
        Int16Array,
        Uint16Array,
        Int32Array,
        Float32Array,
        Float64Array,
        BigInt64Array,
        DataView,
        ArrayBuffer,
    });
    ctx.self = ctx.window = ctx;
    vm.runInContext(translatorSrc, ctx);
    if (withBridge) {
        vm.runInContext(bridgeSrc, ctx);
    }
    const rt = ctx.EaglerJvmTranslator.createRuntime();
    return { ctx, rt };
}

const layerClass = "net/minecraft/client/renderer/chunk/ChunkSectionLayer";
const fluidClass = "net/minecraft/client/renderer/block/FluidModel";
const stateClass = "net/minecraft/world/level/material/FluidState";
const quadClass = "net/minecraft/client/resources/model/geometry/BakedQuad";
const infoClass = quadClass + "$MaterialInfo";
const transparencyClass = "com/mojang/blaze3d/platform/Transparency";
const directionClass = "net/minecraft/core/Direction";
const bakedClass = "net/minecraft/client/resources/model/sprite/Material$Baked";
const layerDesc = "()L" + layerClass + ";";
const enginePack = process.env.WEBCRAFT_ENGINE_CLASSES || new URL("../../site/engine/engine-classes.wcp.gz", import.meta.url);
const clientJar = ["build/client-26.3-patched.jar", "game263/build/libs/game263-reconstructed-flipped.jar"]
    .map(path => new URL("../../" + path, import.meta.url)).find(path => existsSync(path));

function fluidFixture(pack) {
    const { ctx } = makeTranslatorRuntime(true);
    if (pack) ctx.__minecraftMcClassPack = pack;
    const rt = ctx.EaglerJvmTranslator.getSharedRuntime();
    const minecraft = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
    const manager = rt.invokeVirtual(minecraft, "getModelManager", "()Lnet/minecraft/client/resources/model/ModelManager;", []);
    const models = rt.invokeVirtual(manager, "getFluidStateModelSet", "()Lnet/minecraft/client/renderer/block/FluidStateModelSet;", []);
    const state = name => ({ __cls: stateClass, _fluid: { _id: "minecraft:" + name } });
    const model = name => rt.invokeVirtual(models, "get", "(L" + stateClass + ";)L" + fluidClass + ";", [state(name)]);
    const layer = name => rt.getStatic(layerClass, name, "L" + layerClass + ";");
    return { ctx, rt, state, model, layer };
}

test("chunk layers and bridge fluid records agree on water, lava and empty fluid", () => {
    const { rt, model, layer } = fluidFixture();
    const values = rt.invokeStatic(layerClass, "values", "()[L" + layerClass + ";", []);
    assert.equal(values.length, 3);
    for (const [i, name] of ["SOLID", "CUTOUT", "TRANSLUCENT"].entries()) {
        const l = layer(name);
        assert.equal(values[i], l);
        assert.equal(rt.invokeStatic(layerClass, "valueOf", "(Ljava/lang/String;)L" + layerClass + ";", [name]), l);
        for (const method of ["name", "toString"]) assert.equal(rt.invokeVirtual(l, method, "()Ljava/lang/String;", []), name);
        assert.equal(rt.invokeVirtual(l, "ordinal", "()I", []), i);
        assert.equal(rt.invokeVirtual(l, "label", "()Ljava/lang/String;", []), name.toLowerCase());
        assert.equal(rt.invokeVirtual(l, "bufferSize", "()I", []), i === 2 ? 786432 : 4194304);
        assert.equal(rt.invokeVirtual(l, "translucent", "()Z", []), i === 2 ? 1 : 0);
        assert.ok(rt.invokeVirtual(l, "vertexFormat", "()Lcom/mojang/renderpearl/api/vertex/VertexFormat;", []));
        for (const flag of [0, 1]) {
            const pipe = rt.invokeVirtual(l, "pipeline", "(Z)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;", [flag]);
            assert.equal(pipe._name, name + "_TERRAIN" + (flag ? "_MULTIDRAW" : ""));
        }
    }
    for (const name of ["water", "flowing_water", "lava", "empty"]) {
        const m = model(name), l = rt.invokeVirtual(m, "layer", layerDesc, []);
        assert.equal(l, layer(name.includes("water") ? "TRANSLUCENT" : "SOLID"));
        assert.equal(m._layer, l);
        assert.equal(rt.getField(m, fluidClass, "layer", "L" + layerClass + ";"), l);
        assert.equal(rt.invokeVirtual(l, "translucent", "()Z", []), name.includes("water") ? 1 : 0);
    }
    const desc = "(L" + layerClass + ";" + ("L" + bakedClass + ";").repeat(3) + "Lnet/minecraft/client/color/block/BlockTintSource;)V";
    const empty = rt.newInstance(fluidClass, desc, [null, null, null, null, null]);
    assert.equal(empty.layer, layer("SOLID"));
    assert.equal(rt.invokeVirtual(empty, "layer", layerDesc, []), layer("SOLID"));
});

test("real 26.3 FluidModel record bytecode reads layer on bridge-created models", t => {
    // The client and class pack are local build inputs, never checked into Git.
    const pack = existsSync(enginePack) ? gunzipSync(readFileSync(enginePack)) :
        clientJar ? readFileSync(clientJar) : null;
    if (!pack) return t.skip("Requires the staged engine class pack or reconstructed client JAR");
    const { rt, model, layer } = fluidFixture(pack);
    const getter = rt._shadowInstanceMethod(rt.loadClass(fluidClass), "layer", layerDesc);
    const translucent = rt._shadowInstanceMethod(rt.loadClass(layerClass), "translucent", "()Z");
    assert.ok(getter?.fn.__shadowInstance, "must execute the actual MC getter");
    assert.ok(translucent?.fn.__shadowInstance);
    for (const name of ["water", "lava", "empty"]) {
        const l = getter.fn.call(model(name));
        assert.equal(l, layer(name === "water" ? "TRANSLUCENT" : "SOLID"));
        assert.equal(translucent.fn.call(l), name === "water" ? 1 : 0);
        assert.equal(rt.invokeVirtual(l, "translucent", "()Z", []), name === "water" ? 1 : 0);
    }
    assert.equal(rt._shadowFallbacks | 0, 0);
});

test("baked quad material keeps the layer, flags, vertices and default direction", () => {
    const { rt, layer } = fluidFixture();
    const desc = "(L" + bakedClass + ";L" + transparencyClass + ";IL" + directionClass + ";I)L" + infoClass + ";";
    for (const [name, expected] of [["NONE", "SOLID"], ["TRANSPARENT", "CUTOUT"], ["TRANSLUCENT", "TRANSLUCENT"],
        ["TRANSPARENT_AND_TRANSLUCENT", "TRANSLUCENT"]]) {
        const tr = rt.getStatic(transparencyClass, name, "L" + transparencyClass + ";");
        const info = rt.invokeStatic(infoClass, "of", desc, [null, tr, 2, null, 7]);
        const l = rt.invokeVirtual(info, "layer", layerDesc, []);
        assert.equal(l, layer(expected));
        assert.equal(rt.invokeVirtual(l, "translucent", "()Z", []), expected === "TRANSLUCENT" ? 1 : 0);
        assert.equal(rt.invokeVirtual(info, "flags", "()I", []), expected === "TRANSLUCENT" ? 1 : 0);
        assert.equal(rt.invokeVirtual(info, "isTinted", "()Z", []), 1);
        assert.equal(rt.invokeVirtual(info, "lightEmission", "()I", []), 7);
    }
    const positions = Array.from({ length: 4 }, () => ({ __cls: "org/joml/Vector3f" }));
    const quad = rt.newInstance(quadClass, "(" + "Lorg/joml/Vector3fc;".repeat(4) + "JJJJL" + directionClass + ";L" + infoClass + ";)V",
        [...positions, 0n, 1n, 2n, 3n, null, null]);
    const info = rt.invokeVirtual(quad, "materialInfo", "()L" + infoClass + ";", []);
    assert.equal(rt.invokeVirtual(info, "layer", layerDesc, []), layer("SOLID"));
    assert.equal(rt.invokeVirtual(info, "isTinted", "()Z", []), 0);
    assert.equal(rt.invokeVirtual(quad, "direction", "()L" + directionClass + ";", []), rt.getStatic(directionClass, "UP", "L" + directionClass + ";"));
    for (let i = 0; i < 4; i++) {
        assert.equal(rt.invokeVirtual(quad, "position", "(I)Lorg/joml/Vector3fc;", [i]), positions[i]);
        assert.equal(rt.invokeVirtual(quad, "position" + i, "()Lorg/joml/Vector3fc;", []), positions[i]);
        assert.equal(rt.invokeVirtual(quad, "packedUV", "(I)J", [i]), BigInt(i));
        assert.equal(rt.invokeVirtual(quad, "packedUV" + i, "()J", []), BigInt(i));
    }
});

test("Collections empty sorted/navigable views are non-null, empty, and unmodifiable", () => {
    const { ctx } = makeTranslatorRuntime(true);
    const rt = ctx.EaglerJvmTranslator.getSharedRuntime();

    const nm = rt.invokeStatic("java/util/Collections", "emptyNavigableMap", "()Ljava/util/NavigableMap;", []);
    assert.ok(nm && typeof nm === "object", "emptyNavigableMap must not be null");
    assert.equal(rt.invokeInterface(nm, "java/util/NavigableMap", "isEmpty", "()Z", []), 1);
    const es = rt.invokeInterface(nm, "java/util/NavigableMap", "entrySet", "()Ljava/util/Set;", []);
    assert.ok(es, "entrySet on emptyNavigableMap must not be null");
    assert.equal(rt.invokeInterface(es, "java/util/Set", "size", "()I", []), 0);
    assert.throws(
        () => rt.invokeInterface(nm, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", ["k", "v"]),
        e => e && e.__cls === "java/lang/UnsupportedOperationException"
    );

    const sm = rt.invokeStatic("java/util/Collections", "emptySortedMap", "()Ljava/util/SortedMap;", []);
    assert.ok(sm && typeof sm === "object", "emptySortedMap must not be null");
    assert.equal(rt.invokeInterface(sm, "java/util/SortedMap", "size", "()I", []), 0);

    const ns = rt.invokeStatic("java/util/Collections", "emptyNavigableSet", "()Ljava/util/NavigableSet;", []);
    assert.ok(ns && typeof ns === "object", "emptyNavigableSet must not be null");
    assert.equal(rt.invokeInterface(ns, "java/util/NavigableSet", "isEmpty", "()Z", []), 1);
    assert.throws(
        () => rt.invokeInterface(ns, "java/util/Set", "add", "(Ljava/lang/Object;)Z", ["x"]),
        e => e && e.__cls === "java/lang/UnsupportedOperationException"
    );

    const ss = rt.invokeStatic("java/util/Collections", "emptySortedSet", "()Ljava/util/SortedSet;", []);
    assert.ok(ss && typeof ss === "object", "emptySortedSet must not be null");
    assert.equal(rt.invokeInterface(ss, "java/util/SortedSet", "size", "()I", []), 0);
});

test("Reflection on bare _jvmBool native methods resolves boolean return type and boxes to java.lang.Boolean", () => {
    const { rt } = makeTranslatorRuntime(false);
    const boolFn = function (id) { return id === "loaded" ? 1 : 0; };
    boolFn._jvmBool = true;
    const rawBoolFn = function () { return true; };

    rt.registerNativeClass("sample/NativeLoader", {
        isInterface: true,
        methods: {
            isModLoaded: boolFn,
            rawFlag: rawBoolFn,
        },
        staticMethods: {
            staticCheck: boolFn,
        },
    });

    const loaderCls = rt.getClassObject("sample/NativeLoader");
    const strCls = rt.getClassObject("java/lang/String");
    const paramArr = rt._newObjectArray("java/lang/Class", 1);
    paramArr[0] = strCls;

    const m = rt.invokeVirtual(
        loaderCls,
        "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
        ["isModLoaded", paramArr]
    );
    assert.equal(m._descriptor, "(Ljava/lang/String;)Z");

    const inst = { __cls: "sample/NativeLoader" };
    const args0 = rt._newObjectArray("java/lang/Object", 1);
    args0[0] = "missing";
    const rFalse = rt.invokeVirtual(m, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [inst, args0]);
    assert.equal(rt._getClassName(rFalse), "java/lang/Boolean");
    assert.equal(rt.isInstanceOf(rFalse, "java/lang/Boolean"), true);
    assert.equal(rt.invokeVirtual(rFalse, "booleanValue", "()Z", []), 0);

    const args1 = rt._newObjectArray("java/lang/Object", 1);
    args1[0] = "loaded";
    const rTrue = rt.invokeVirtual(m, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [inst, args1]);
    assert.equal(rt._getClassName(rTrue), "java/lang/Boolean");
    assert.equal(rt.invokeVirtual(rTrue, "booleanValue", "()Z", []), 1);

    const sm = rt.invokeVirtual(
        loaderCls,
        "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
        ["staticCheck", paramArr]
    );
    assert.equal(sm._descriptor, "(Ljava/lang/String;)Z");
    const sr = rt.invokeVirtual(sm, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [null, args1]);
    assert.equal(rt._getClassName(sr), "java/lang/Boolean");
    assert.equal(rt.invokeVirtual(sr, "booleanValue", "()Z", []), 1);

    const mRaw = rt.invokeVirtual(
        loaderCls,
        "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
        ["rawFlag", rt._newObjectArray("java/lang/Class", 0)]
    );
    const rRaw = rt.invokeVirtual(mRaw, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [inst, null]);
    assert.equal(rt._getClassName(rRaw), "java/lang/Boolean");
    assert.equal(rt.invokeVirtual(rRaw, "booleanValue", "()Z", []), 1);
});

test("repeated Class.forName still observes new aliases and access restrictions", () => {
    const { ctx, rt } = makeTranslatorRuntime();
    const lookup = () => rt.invokeStatic("java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", ["sample.View"]);
    rt.registerNativeClass("sample/View", {});
    rt.registerNativeClass("sample/Replacement", {});
    assert.equal(lookup(), rt.getClassObject("sample/View"));
    rt.registerAlias("sample/View", "sample/Replacement");
    assert.equal(lookup(), rt.getClassObject("sample/Replacement"));
    ctx.__webcraftAuthGuard = { isProtectedClass: name => name === "sample/View" };
    assert.throws(lookup, e => e.__cls === "java/lang/SecurityException");
});

test("direct reflection skips traversal sets, keeps accessibility local and reuses empty arguments", () => {
    const { ctx, rt } = makeTranslatorRuntime();
    rt.registerNativeClass("sample/Base", { fields: { inherited: 0 }, methods: { "parent()V"() {} } });
    rt.registerNativeClass("sample/View", { superName: "sample/Base", fields: { x: 0 }, staticMethods: { "draw()V"() {} } });
    const cls = rt.getClassObject("sample/View");
    const method = (name, op = "getDeclaredMethod") => rt.invokeVirtual(cls, op,
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", [name, null]);
    const field = (name, op = "getField") => rt.invokeVirtual(cls, op, "(Ljava/lang/String;)Ljava/lang/reflect/Field;", [name]);
    const draw = method("draw"), x = field("x");
    for (const member of [draw, x]) rt.invokeVirtual(member, "setAccessible", "(Z)V", [1]);
    let traversalSets = 0;
    ctx.Set = class extends Set {
        constructor(values) { super(values); if (!values) traversalSets++; }
    };
    assert.equal(method("draw")._accessible, false);
    assert.equal(field("x")._accessible, false);
    assert.equal(traversalSets, 0);
    assert.equal(field("inherited")._owner, "sample/Base");
    assert.equal(method("parent", "getMethod")._owner, "sample/Base");
    assert.throws(() => method("parent"), e => e.__cls === "java/lang/NoSuchMethodException");
    assert.throws(() => field("inherited", "getDeclaredField"), e => e.__cls === "java/lang/NoSuchFieldException");
    const seen = [], invoke = rt.invokeStatic;
    rt.invokeStatic = function (owner, name, desc, args) {
        if (owner === "sample/View") seen.push(args);
        return invoke.call(this, owner, name, desc, args);
    };
    for (let i = 0; i < 2; i++)
        rt.invokeVirtual(draw, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [null, null]);
    assert.equal(seen.length, 2);
    assert.equal(seen[0], seen[1]);
    assert.ok(Object.isFrozen(seen[0]));
});

test("held item map lookups reuse dispatch but recompute the hash and equality", () => {
    const { ctx } = makeTranslatorRuntime();
    const name = "sample/ItemId";
    const table = {
        strings: [name, "hashCode", "()I", "equals", "(Ljava/lang/Object;)Z"],
        classes: [[0, -1, 17, 0, [], [1, 2, 1, 1, 3, 4, 1, 1], []]], allocs: []
    };
    const rt = ctx.EaglerJvmTranslator.createRuntime({
        engine: { table, classBytes: () => null, ported: {}, keepStandIns: true }
    });
    let hashes = 0, comparisons = 0;
    rt._engine.attach({
        x_thread: () => ({}), c_0: () => ({}), x_initializeClass() {},
        t__I_0(slot, obj) { hashes++; return obj.hash; },
        t_L_I_0(slot, obj, other) { comparisons++; return +(obj.id === other.id); }
    });
    rt.loadClass(name);
    const map = rt.newInstance("java/util/HashMap", []);
    const key = () => ({ __cls: name, __e: { id: "stick", hash: 7 } });
    const stored = key(), probe = key();
    rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [stored, "profile"]);
    const get = () => rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [probe]);
    assert.equal(get(), "profile");
    hashes = comparisons = 0;
    let resolutions = 0;
    const resolve = rt._getClassName;
    rt._getClassName = function (obj) {
        if (obj === stored || obj === probe) resolutions++;
        return resolve.call(this, obj);
    };
    assert.equal(get(), "profile");
    probe.__e.id = "bow";
    assert.equal(get(), null);
    probe.__e.hash++;
    assert.equal(get(), null);
    assert.deepEqual([hashes, comparisons, resolutions], [3, 2, 0]);
    probe.__samMethodMap = { "hashCode()I": () => 7 };
    assert.equal(get(), null);
    assert.deepEqual([hashes, comparisons], [3, 3]);
    delete probe.__samMethodMap;
    rt._invalidateCaches(false);
    probe.__e = { id: "stick", hash: 7 };
    assert.equal(get(), "profile");
    assert.ok(resolutions >= 2);
});

test("repeated missing component accessors keep fresh errors, live guards and late methods", () => {
    const { ctx, rt } = makeTranslatorRuntime();
    const base = "sample/ModelBase", name = "sample/ModelData";
    rt.registerNativeClass(base, { methods: { "value(Ljava/lang/String;)I": s => s.length } });
    rt.defineClass({ name, superName: base, accessFlags: 1, interfaces: [], fields: [], cp: [], methods: [] });
    const cls = rt.getClassObject(name);
    const lookup = (method, params = []) => rt.invokeVirtual(cls, "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", [method, params]);
    const errors = new Set();
    const missing = method => assert.throws(() => lookup(method), e => {
        errors.add(e);
        return e.__cls === "java/lang/NoSuchMethodException" && e.detailMessage === name + "." + method + "()";
    });
    missing("value");
    missing("getValue");
    let walks = 0;
    ctx.Set = class extends Set {
        constructor(values) { super(values); if (!values) walks++; }
    };
    missing("value");
    missing("getValue");
    assert.equal(walks, 0);
    assert.equal(errors.size, 4);
    assert.equal(lookup("value", [rt.getClassObject("java/lang/String")])._descriptor, "(Ljava/lang/String;)I");
    ctx.__webcraftAuthGuard = { isProtectedMember: (owner, m) => owner === base && m === "value" };
    assert.throws(() => lookup("value"), e => e.__cls === "java/lang/SecurityException");
    delete ctx.__webcraftAuthGuard;
    rt.registerNativeClass(base, { methods: { "value()I": () => 7 } });
    assert.equal(lookup("value")._owner, base);
});

test("cached GUI reflection checks both owner and Object without a traversal set", () => {
    const { ctx, rt } = makeTranslatorRuntime();
    rt.registerNativeClass("sample/Gui", { staticMethods: { "active()Z": () => 1 } });
    const cls = rt.getClassObject("sample/Gui");
    const active = rt.invokeVirtual(cls, "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", ["active", null]);
    const invoke = () => rt.invokeVirtual(active, "invoke",
        "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [null, null]);
    invoke();
    let traversals = 0;
    ctx.Set = class extends Set {
        constructor(values) { super(values); if (this.has("sample/Gui")) traversals++; }
    };
    assert.equal(invoke(), rt._boolTrue);
    assert.equal(traversals, 0);
    for (const denied of ["sample/Gui", "java/lang/Object"]) {
        ctx.__webcraftAuthGuard = { isProtectedMember: (owner, name) => owner === denied && name === "active" };
        assert.throws(invoke, e => e.__cls === "java/lang/SecurityException");
    }
});

test("the integrated server is stopped on leave and running before rejoin callbacks", () => {
    const { ctx, rt } = makeTranslatorRuntime(true);
    const bridge = ctx.EaglerJvmBridge;
    bridge.install(rt);
    const mc = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
    const running = () => {
        const server = rt.invokeVirtual(mc, "getSingleplayerServer", "()Lnet/minecraft/client/server/IntegratedServer;", []);
        return !!rt.invokeVirtual(server, "isRunning", "()Z", []);
    };
    const seen = [];
    const off = rt.registerHook("test", "worldJoin", () => seen.push(running()));
    const leave = rt.registerHook("test", "worldLeave", () => seen.push(running()));
    bridge.dispatchSimpleEvent("worldJoin", {});
    bridge.dispatchSimpleEvent("worldLeave", {});
    bridge.resetWorldSingletons();
    bridge.dispatchSimpleEvent("worldJoin", {});
    assert.deepEqual(seen, [true, false, true]);
    off();
    leave();
    bridge.dispatchSimpleEvent("worldLeave", {});
    bridge.resetWorldSingletons();
    assert.equal(running(), false);
    bridge.dispatchSimpleEvent("worldJoin", {});
    assert.equal(running(), true);
});

test("Bridge overlay mouse dispatch rejects stale screen, passes modifiers, handles boxed Boolean, and ignores non-allow hooks", () => {
    const { ctx, rt } = makeTranslatorRuntime(true);
    const debugState = { inWorld: true, screen: "PauseScreen", debugOverlay: false };
    ctx.EaglerMods = {
        getState() { return debugState; },
    };
    const bridge = ctx.EaglerJvmBridge;
    bridge.install(rt);

    // 1. Render an InventoryScreen overlay so _overlayScreenObj is InventoryScreen
    bridge.renderModScreenOverlayNative(
        "net.minecraft.client.gui.screens.inventory.InventoryScreen",
        427, 240, 100, 80, 1.0,
        125, 37, 176, 166, -1, "", 0, 0, 0, 0, 0, false, false
    );

    const mc = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
    const invScr = rt.getField(mc, "net/minecraft/client/Minecraft", "screen", "Lnet/minecraft/client/gui/screens/Screen;");
    assert.ok(invScr, "overlay screen should be active");

    // Register allowMouseClick returning boxed Boolean.FALSE on InventoryScreen
    const allowEv = rt.invokeStatic(
        "net/fabricmc/fabric/api/client/screen/v1/ScreenMouseEvents",
        "allowMouseClick",
        "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/fabricmc/fabric/api/event/Event;",
        [invScr]
    );
    let lastModifiers = -1;
    let allowReturn = rt._boolFalse;
    const listener = {
        __cls: "sample/AllowClickListener",
        allowMouseClick(scr, mbe) {
            lastModifiers = mbe ? (mbe.modifiers | 0) : -1;
            return allowReturn;
        },
    };
    rt.invokeVirtual(allowEv, "register", "(Ljava/lang/Object;)V", [listener]);

    // Click on InventoryScreen with boxed Boolean.FALSE -> cancelled (true) and receives modifiers=2
    assert.equal(
        bridge.dispatchModOverlayMouse("down", 100, 80, 1, 0, 0, 2, "net.minecraft.client.gui.screens.inventory.InventoryScreen"),
        true
    );
    assert.equal(lastModifiers, 2);

    // Click on InventoryScreen with boxed Boolean.TRUE -> NOT cancelled (false)
    allowReturn = rt._boolTrue;
    assert.equal(
        bridge.dispatchModOverlayMouse("down", 100, 80, 1, 0, 0, 4, "net.minecraft.client.gui.screens.inventory.InventoryScreen"),
        false
    );
    assert.equal(lastModifiers, 4);

    // Stale screen mismatch (PauseScreen click while _overlayScreenObj is still InventoryScreen) -> must NOT swallow click!
    allowReturn = rt._boolFalse;
    assert.equal(
        bridge.dispatchModOverlayMouse("down", 213, 180, 1, 0, 0, 0, "net.minecraft.client.gui.screens.PauseScreen"),
        false
    );

    // clearOverlayScreen clears _overlayScreenObj cleanly
    bridge.renderModScreenOverlayNative(
        "net.minecraft.client.gui.screens.PauseScreen",
        427, 240, 213, 180, 1.0,
        0, 0, 0, 0, -1, "", 0, 0, 0, 0, 0, false, false
    );
    bridge.clearOverlayScreen();
    assert.equal(
        bridge.dispatchModOverlayMouse("down", 213, 180, 1, 0, 0, 0, "net.minecraft.client.gui.screens.PauseScreen"),
        false
    );

    // DebugScreenOverlay & DebugScreenEntryList track debugOverlay state and expose boolean methods
    const dbg = rt.invokeVirtual(
        rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []),
        "getDebugOverlay",
        "()Lnet/minecraft/client/gui/components/DebugScreenOverlay;",
        []
    );
    assert.equal(rt.invokeVirtual(dbg, "showDebugScreen", "()Z", []), 0);
    debugState.debugOverlay = true;
    assert.equal(rt.invokeVirtual(dbg, "showDebugScreen", "()Z", []), 1);
    assert.equal(rt.invokeVirtual(dbg, "isOverlayVisible", "()Z", []), 1);
});

test("engineFabric answers Fabric API 0.170 StableInvoker targetLoop/install and scheduleUpgrade", () => {
    assert.match(translatorSrc, /scheduleUpgrade\(L"\+CIF\+"\)V|scheduleUpgrade\(L"\+CIF\+";\)V/);
    assert.match(translatorSrc, /targetLoop\("\+LA\+"L"\+CIF\+";\)V/);
    assert.match(translatorSrc, /install\("\+L\+"\)V/);
});

test("mixins.txt stays sorted and includes first-person hand & animation hooks", () => {
    const lines = readFileSync(mixinsUrl, "utf8").trimEnd().split("\n");
    const body = lines.slice(1);
    const sorted = [...body].sort();
    assert.deepEqual(body, sorted, "mixins.txt entries must stay alphabetically sorted");
    const set = new Set(body);
    for (const required of [
        "mixin net/minecraft/client/gui/Hud tick",
        "mixin net/minecraft/client/model/HumanoidModel poseLeftArm",
        "mixin net/minecraft/client/model/HumanoidModel poseRightArm",
        "mixin net/minecraft/client/model/HumanoidModel setupAttackAnimation",
        "mixin net/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer applyItemArmAttackTransform",
        "mixin net/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer applyItemArmTransform",
        "mixin net/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer renderPlayerHand",
        "mixin net/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer submitArmWithItem",
        "mixin net/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer submitHandsWithItems",
        "mixin net/minecraft/client/renderer/GameRenderer renderItemInHand",
    ]) {
        assert.ok(set.has(required), "missing mixins.txt entry: " + required);
    }
});

function buildInterfaceClassBytes(name, superInterfaces, methodsSpec, mixinTarget = null) {
    const cp = [];
    const u2 = (v) => [(v >> 8) & 0xff, v & 0xff];
    const u4 = (v) => [(v >>> 24) & 0xff, (v >>> 16) & 0xff, (v >>> 8) & 0xff, v & 0xff];
    const utf8Map = new Map();
    const clsMap = new Map();
    const ntMap = new Map();
    const addUtf8 = (s) => {
        if (utf8Map.has(s)) return utf8Map.get(s);
        const bytes = Array.from(Buffer.from(s, "utf8"));
        cp.push([1, ...u2(bytes.length), ...bytes]);
        const idx = cp.length;
        utf8Map.set(s, idx);
        return idx;
    };
    const addClass = (s) => {
        if (clsMap.has(s)) return clsMap.get(s);
        const nIdx = addUtf8(s);
        cp.push([7, ...u2(nIdx)]);
        const idx = cp.length;
        clsMap.set(s, idx);
        return idx;
    };
    const addNt = (n, d) => {
        const k = n + "\0" + d;
        if (ntMap.has(k)) return ntMap.get(k);
        const ni = addUtf8(n), di = addUtf8(d);
        cp.push([12, ...u2(ni), ...u2(di)]);
        const idx = cp.length;
        ntMap.set(k, idx);
        return idx;
    };
    const addIfaceMethodRef = (owner, n, d) => {
        const ci = addClass(owner), nti = addNt(n, d);
        cp.push([11, ...u2(ci), ...u2(nti)]);
        return cp.length;
    };
    const addMethodRef = (owner, n, d) => {
        const ci = addClass(owner), nti = addNt(n, d);
        cp.push([10, ...u2(ci), ...u2(nti)]);
        return cp.length;
    };

    const thisIdx = addClass(name);
    const superIdx = addClass("java/lang/Object");
    const ifaceIdxs = superInterfaces.map(addClass);
    const codeNameIdx = addUtf8("Code");

    const methodBytes = [];
    for (const m of methodsSpec) {
        const nIdx = addUtf8(m.name);
        const dIdx = addUtf8(m.desc);
        const flags = m.flags;
        if (m.buildCode) {
            const code = m.buildCode({ addClass, addIfaceMethodRef, addMethodRef, u2 });
            const attrLen = 2 + 2 + 4 + code.length + 2 + 2;
            methodBytes.push(
                ...u2(flags), ...u2(nIdx), ...u2(dIdx), ...u2(1),
                ...u2(codeNameIdx), ...u4(attrLen),
                ...u2(m.maxStack || 4), ...u2(m.maxLocals || 4),
                ...u4(code.length), ...code,
                ...u2(0), ...u2(0)
            );
        } else {
            methodBytes.push(...u2(flags), ...u2(nIdx), ...u2(dIdx), ...u2(0));
        }
    }

    const attrs = [];
    if (mixinTarget) {
        // @Mixin(targets = {mixinTarget}) for the incremental target scanner.
        const annotation = [
            ...u2(1), ...u2(addUtf8("Lorg/spongepowered/asm/mixin/Mixin;")), ...u2(1),
            ...u2(addUtf8("targets")), 0x5b, ...u2(1), 0x73, ...u2(addUtf8(mixinTarget))
        ];
        attrs.push(...u2(addUtf8("RuntimeVisibleAnnotations")), ...u4(annotation.length), ...annotation);
    }
    const out = [
        0xca, 0xfe, 0xba, 0xbe,
        ...u2(0), ...u2(61),
        ...u2(cp.length + 1),
        ...cp.flat(),
        ...u2(0x0601), // ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT
        ...u2(thisIdx),
        ...u2(superIdx),
        ...u2(ifaceIdxs.length),
        ...ifaceIdxs.flatMap(u2),
        ...u2(0), // fields
        ...u2(methodsSpec.length),
        ...methodBytes,
        ...u2(attrs.length ? 1 : 0), ...attrs,
    ];
    return new Uint8Array(out);
}

test("mixin plugins initialize on every boot and re-evaluate cached targets", () => {
    const ctx = vm.createContext({ TextEncoder, TextDecoder, Uint8Array, performance, setTimeout, clearTimeout });
    ctx.window = ctx.self = ctx;
    vm.runInContext(translatorSrc.replace("function createEngineMixins(",
        "globalThis.createEngineMixins=createEngineMixins; function createEngineMixins("), ctx);
    ctx.__minecraftMixinPack = Uint8Array.of(87, 67, 80, 1, 0, 0, 0, 0, 0, 0, 0, 0); // empty WCP
    const target = "example/Game";
    const mixin = buildInterfaceClassBytes("example/mixins/Hook", [], [], target);
    const json = value => new TextEncoder().encode(JSON.stringify(value));

    function boot(pluginName, apply, hit, incHit, hook = "", extra = false, parent = false) {
        const dynamic = !!pluginName?.trim();
        const other = "example/Other";
        const resources = new Map([
            ["hooks.json", json({ package: "example.mixins", client: ["Hook"] })],
            ["example/mixins/Hook.class", mixin],
            ["example/options/Choice.class", buildInterfaceClassBytes("example/options/Choice", [], [], target)],
            ["example/options/Extra.class", buildInterfaceClassBytes("example/options/Extra", [], [], target)],
            ["options.json", json({ package: "example.options", plugin: pluginName, parent: parent ? "parent.json" : undefined })],
        ]);
        if (dynamic) {
            resources.set(pluginName.replaceAll(".", "/") + ".class", buildInterfaceClassBytes("example/Plugin", [],
                ["preApply", "postApply"].map(name => ({ name, flags: 1, desc: "()V",
                    buildCode: () => name === hook ? [0x03, 0x57, 0xb1] : [0xb1] }))));
        }
        const state = { loads: 0, starts: 0, reads: 0, config: null, decisions: 0, hooks: 0,
            accepted: 0, queries: 0, weaves: [] };
        const plugin = {
            onLoad() { state.loads++; state.config = { apply }; },
            acceptTargets() { state.accepted++; },
            getMixins() { state.queries++; return extra ? ["example.options.Extra"] : []; },
            shouldApplyMixin() {
                state.decisions++;
                if (!state.config) throw Error("Config not loaded yet");
                return state.config.apply;
            }
        };
        const mod = { id: "example", file: "example.jar", errors: [] };
        const configs = ["hooks.json", "options.json"].map(name => ({ name, mod, level: 0 }));
        const mixinCache = {
            key: "full", incKey: "partial", hit, incHit, jarHashes: { "example.jar": "hash" },
            save(key, value) { state[key] = structuredClone(value); }
        };
        const prepared = [
            { name: "hooks.json", targets: { "example.Game": ["example.mixins.Hook"] } },
            { name: "options.json", targets: {} }
        ];
        // The test library exposes its prepared mixin lists only after its
        // plugin lifecycle. Weaving itself must never evaluate a second time.
        const host = {
            options: {}, isTable: name => name === target || name === other, restoreCallers() {},
            classBytes: name => resources.get(name + ".class") || Uint8Array.of(1)
        };
        const rt = {
            _engine: host, nativeClasses: new Map(), _registerServiceProvider() {}, addMethod() {},
            _invalidateCaches() {}, newInstance: () => ({}), isAuthProtectedClass: () => false,
            getResourceBytes(name) { state.reads++; return resources.get(name); },
            _resolveClassNoInit(name) {
                if (host.isTable(name)) {
                    const bytes = host.options.transform(name, host.classBytes(name));
                    if (name === target) {
                        state.bytes = bytes;
                        state.edits = Array.from(host.options.edits() || []);
                        state.base = host.options.base()?.[0];
                        state.restored = Array.from(host.options.restored() || []);
                    }
                }
            },
            getStatic(owner, field) { assert.equal(field, "CONFIGS"); return prepared; },
            invokeVirtual(obj, method, desc, [name]) {
                assert.equal(method, "getMixinsFor");
                return obj.targets[name];
            },
            invokeInterface(obj, owner, method) {
                if (method === "toArray" || method === "getClassName") return obj;
                if (method === "getName") return obj.name;
                if (method === "getTargets") return Object.keys(obj.targets);
                assert.fail(method);
            },
            invokeStatic(owner, method, desc, args) {
                switch (method) {
                    case "start": state.starts++; break;
                    case "addConfig": {
                        const cfg = JSON.parse(new TextDecoder().decode(resources.get(args[0])));
                        if (cfg.plugin?.trim()) plugin.onLoad();
                        break;
                    }
                    case "finish":
                        if (dynamic) {
                            prepared[0].targets = { "example.Game": ["example.mixins.Hook"], "example.Other": ["example.mixins.Hook"] };
                            const selected = plugin.shouldApplyMixin() ? ["example.options.Choice"] : [];
                            plugin.acceptTargets();
                            selected.push(...plugin.getMixins());
                            if (selected.length) prepared[1].targets["example.Game"] = selected;
                        }
                        break;
                    case "targets": return dynamic ? [target, other] : [target];
                    case "packages": return ["example.mixins.", "example.options."];
                    case "edits": return ["handler()V"];
                    case "base": return Uint8Array.of(9);
                    case "restored": return ["original()V"];
                    case "transform": {
                        if (args[0] === "net.minecraft.SharedConstants") return args[1];
                        state.weaves.push(args[0]);
                        if (args[0] !== "example.Game") return Uint8Array.of(7);
                        const active = prepared[1].targets[args[0]] || [];
                        if (hook && active.length) state.hooks++;
                        return !dynamic || active.length ? Uint8Array.of(2 + Math.max(0, active.length - 1)) : args[1];
                    }
                }
                return null;
            }
        };
        const engine = ctx.createEngineMixins(rt, { side: "client", configs, mixinCache, say: assert.fail });
        engine.arm();
        state.reused = engine.times.reused;
        return state;
    }

    const plain = boot(undefined, true);
    assert.equal(plain.partial.byKey.length, 1);
    const fast = boot(undefined, true, plain.full);
    assert.equal(fast.starts, 0);
    assert.equal(fast.reads, 0, "full hits need no config reads for a plugin-free mod set");
    assert.equal(fast.bytes[0], 2);
    assert.equal(boot("  ", true, null, plain.partial).starts, 0);

    for (const name of ["example.DynamicPlugin", "net.fabricmc.fabric.impl.client.indigo.IndigoMixinConfigPlugin",
        "net.raphimc.immediatelyfast.injection.ImmediatelyFastMixinPlugin"]) {
        const cold = boot(name, true);
        assert.equal(cold.bytes[0], 2);
        assert.equal(cold.full, undefined, "a plugin must never create a plugin-free full hit");
        assert.equal(cold.partial.byKey.length, 2);
        const warm = boot(name, true, null, cold.partial);
        assert.equal(warm.reused, 2);
        assert.deepEqual(warm.weaves, []);
        assert.equal(warm.bytes[0], 2);
        assert.deepEqual(warm.edits, ["handler()V"]);
        assert.equal(warm.base, 9);
        assert.deepEqual(warm.restored, ["original()V"]);
        const changed = boot(name, false, null, cold.partial);
        assert.equal(changed.reused, 1);
        assert.deepEqual(changed.weaves, ["example.Game"]);
        assert.equal(changed.bytes[0], 1);
        const added = boot(name, true, null, cold.partial, "", true);
        assert.equal(added.reused, 1);
        assert.equal(added.bytes[0], 3);
        for (const run of [cold, warm, changed, added]) {
            assert.equal(run.loads, 1);
            assert.equal(run.decisions, 1);
            assert.equal(run.accepted, 1);
            assert.equal(run.queries, 1);
            assert.equal(run.config.apply, run !== changed);
        }
        const old = { v: 4, side: "client", targets: [target], owned: [], transformed: [[target, cold.bytes]] };
        for (const replay of [boot(name, false, old), boot(name, false, null, plain.partial)]) {
            assert.equal(replay.loads, 1);
            assert.equal(replay.config.apply, false);
            assert.equal(replay.bytes[0], 1, "shouldApplyMixin changed since the previous launch");
        }
        for (const hook of ["preApply", "postApply"]) {
            const first = boot(name, true, null, null, hook);
            assert.equal(first.hooks, 1);
            assert.equal(first.partial.byKey.length, 1, "only the unaffected class can be saved");
            for (const run of [boot(name, true, null, first.partial, hook), boot(name, true, null, cold.partial, hook)]) {
                assert.equal(run.hooks, 1);
                assert.equal(run.reused, 1, "mutators veto only their target");
                assert.deepEqual(run.weaves, ["example.Game"]);
            }
        }
        const unknown = boot(name, true, null, cold.partial, "", false, true);
        assert.deepEqual(unknown.weaves, ["example.Game"]);
    }
});

test("raw mod loot uses provider codecs without changing predicate and limit bounds", () => {
    const {ctx} = makeTranslatorRuntime(true);
    const {runtime} = ctx.EaglerJvmTranslator.engineMods({side:"client", table:{allocs:[],strings:[],classes:[]}, jars:[]});
    const range = () => ({min:1, max:1});
    const entry = {type:"item", name:"example:reward", functions:[{function:"set_count",count:range()}]};
    const pool = {entries:[entry], rolls:{type:"binomial",n:range(),p:range()}, bonus_rolls:range()};
    const result = runtime._compatNormDataObj("loot_table",{pools:[pool]});
    assert.ok(result.ch);
    assert.equal(entry.modifier.type, "set_count");
    for (const n of [entry.modifier.count, pool.rolls.n, pool.rolls.p, pool.bonus_rolls]) {
        assert.equal(n.type, "minecraft:uniform");
    }
    assert.equal(runtime._compatNormDataObj("loot_table",result.val).ch,false);
    const limit = {type:"limit_count",limit:{min:range(),max:5},condition:{type:"match_tool",predicate:{count:range()}}};
    assert.ok(runtime._compatNormDataObj("item_modifier",limit).ch);
    assert.equal(limit.limit.min.type,"minecraft:uniform");
    assert.equal(limit.limit.type,undefined);
    assert.deepEqual(limit.condition.predicate.count,range());
});

test("InvocationHandler.invokeDefault executes interface default methods on Proxy instances", () => {
    const { ctx, rt } = makeTranslatorRuntime(false);
    // Base interface:
    //   int tick();
    //   default boolean fresh(int n) { return n >= this.tick(); }
    //   default int version() { return 1; }
    //   default void failDirect() { throw new IllegalStateException(); }
    const baseBytes = buildInterfaceClassBytes("sample/Signals", [], [
        { name: "tick", desc: "()I", flags: 0x0401 },
        {
            name: "fresh",
            desc: "(I)Z",
            flags: 0x0001,
            maxStack: 3,
            maxLocals: 2,
            buildCode({ addIfaceMethodRef, u2 }) {
                const tickRef = addIfaceMethodRef("sample/Signals", "tick", "()I");
                return [
                    0x1b,                               // iload_1 (n)
                    0x2a,                               // aload_0 (this)
                    0xb9, ...u2(tickRef), 0x01, 0x00,   // invokeinterface tick()I
                    0xa1, 0x00, 0x05,                   // if_icmplt +5 -> iconst_0
                    0x04,                               // iconst_1
                    0xac,                               // ireturn
                    0x03,                               // iconst_0
                    0xac,                               // ireturn
                ];
            },
        },
        {
            name: "version",
            desc: "()I",
            flags: 0x0001,
            maxStack: 1,
            maxLocals: 1,
            buildCode() { return [0x04, 0xac]; }, // iconst_1; ireturn
        },
        {
            name: "failDirect",
            desc: "()V",
            flags: 0x0001,
            maxStack: 2,
            maxLocals: 1,
            buildCode({ addClass, addMethodRef, u2 }) {
                const iseCls = addClass("java/lang/IllegalStateException");
                const iseInit = addMethodRef("java/lang/IllegalStateException", "<init>", "()V");
                return [
                    0xbb, ...u2(iseCls),
                    0x59,
                    0xb7, ...u2(iseInit),
                    0xbf,
                ];
            },
        },
    ]);
    // Sub-interface overriding default version() -> 2
    const subBytes = buildInterfaceClassBytes("sample/SubSignals", ["sample/Signals"], [
        {
            name: "version",
            desc: "()I",
            flags: 0x0001,
            maxStack: 1,
            maxLocals: 1,
            buildCode() { return [0x05, 0xac]; }, // iconst_2; ireturn
        },
    ]);
    rt.defineClass(ctx.EaglerJvmTranslator.parseClass(baseBytes));
    rt.defineClass(ctx.EaglerJvmTranslator.parseClass(subBytes));

    let tickVal = 10;
    let tickCalls = 0;
    const handlerCls = "sample/DefaultForwardingHandler";
    rt.registerNativeClass(handlerCls, {
        interfaces: ["java/lang/reflect/InvocationHandler"],
        methods: {
            "invoke(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;"(proxy, method, args) {
                if (rt.invokeVirtual(method, "isDefault", "()Z", [])) {
                    return rt.invokeStatic(
                        "java/lang/reflect/InvocationHandler",
                        "invokeDefault",
                        "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
                        [proxy, method, args]
                    );
                }
                const mName = rt.asJsString(rt.invokeVirtual(method, "getName", "()Ljava/lang/String;", []));
                if (mName === "tick") {
                    tickCalls++;
                    return rt._boxInt(tickVal);
                }
                return null;
            },
        },
    });
    const handler = { __cls: handlerCls };
    const ifaces = rt._newObjectArray("java/lang/Class", 1);
    ifaces[0] = rt.getClassObject("sample/Signals");
    const proxy = rt.invokeStatic(
        "java/lang/reflect/Proxy",
        "newProxyInstance",
        "(Ljava/lang/ClassLoader;[Ljava/lang/Class;Ljava/lang/reflect/InvocationHandler;)Ljava/lang/Object;",
        [null, ifaces, handler]
    );

    // Calling default boolean fresh(int) dispatches through InvocationHandler.invokeDefault,
    // which invokes the interface default body and routes this.tick() back to the proxy handler.
    assert.equal(rt.invokeInterface(proxy, "sample/Signals", "fresh", "(I)Z", [12]), 1);
    assert.equal(rt.invokeInterface(proxy, "sample/Signals", "fresh", "(I)Z", [5]), 0);
    assert.equal(tickCalls, 2);
    assert.equal(rt.invokeInterface(proxy, "sample/Signals", "version", "()I", []), 1);

    // Exceptions from default methods propagate directly (not wrapped in InvocationTargetException).
    assert.throws(
        () => rt.invokeInterface(proxy, "sample/Signals", "failDirect", "()V", []),
        (e) => e && e.__cls === "java/lang/IllegalStateException"
    );

    // Sub-interface overriding default method takes precedence when proxy implements SubSignals.
    const subIfaces = rt._newObjectArray("java/lang/Class", 1);
    subIfaces[0] = rt.getClassObject("sample/SubSignals");
    const subProxy = rt.invokeStatic(
        "java/lang/reflect/Proxy",
        "newProxyInstance",
        "(Ljava/lang/ClassLoader;[Ljava/lang/Class;Ljava/lang/reflect/InvocationHandler;)Ljava/lang/Object;",
        [null, subIfaces, handler]
    );
    assert.equal(rt.invokeInterface(subProxy, "sample/Signals", "version", "()I", []), 2);
    assert.equal(rt.invokeInterface(subProxy, "sample/Signals", "fresh", "(I)Z", [10]), 1);

    // Guard rails: non-proxy or abstract method throws IllegalArgumentException; null throws NPE.
    const tickMethod = rt.invokeVirtual(
        rt.getClassObject("sample/Signals"),
        "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
        ["tick", rt._newObjectArray("java/lang/Class", 0)]
    );
    const versionMethod = rt.invokeVirtual(
        rt.getClassObject("sample/Signals"),
        "getMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
        ["version", rt._newObjectArray("java/lang/Class", 0)]
    );
    assert.throws(
        () => rt.invokeStatic(
            "java/lang/reflect/InvocationHandler",
            "invokeDefault",
            "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
            [null, versionMethod, null]
        ),
        (e) => e && e.__cls === "java/lang/NullPointerException"
    );
    assert.throws(
        () => rt.invokeStatic(
            "java/lang/reflect/InvocationHandler",
            "invokeDefault",
            "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
            [{ __cls: "java/lang/Object" }, versionMethod, null]
        ),
        (e) => e && e.__cls === "java/lang/IllegalArgumentException"
    );
    assert.throws(
        () => rt.invokeStatic(
            "java/lang/reflect/InvocationHandler",
            "invokeDefault",
            "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
            [proxy, tickMethod, null]
        ),
        (e) => e && e.__cls === "java/lang/IllegalArgumentException"
    );
});

test("narrow auth-protected ProfileScreen resolves its Screen hierarchy while keeping auth guards locked", () => {
    const context = vm.createContext({
        console: { log() {}, info() {}, warn() {}, error() {} },
        TextEncoder,
        TextDecoder,
        performance,
        setTimeout,
        clearTimeout,
        atob,
        btoa,
        URL
    });
    context.window = context.self = context;
    vm.runInContext(translatorSrc, context);

    const SCREEN = "net/minecraft/client/gui/screens/Screen";
    const PROFILE = "net/minecraft/client/web/ProfileScreen";
    const WIDE_AUTH = "net/minecraft/client/web/WebProfile";
    const SUB_AUTH = "net/minecraft/client/web/WebRelayAuth";
    const strings = [
        SCREEN,       // 0
        PROFILE,      // 1
        WIDE_AUTH,    // 2
        SUB_AUTH,     // 3
        "init",       // 4
        "(II)V",      // 5
        "width",      // 6
        "I",          // 7
        "secret",     // 8
        "java/lang/String" // 9
    ];
    const table = {
        allocs: [],
        strings,
        classes: [
            // 0: Screen (non-auth, has width field + init(II)V)
            [0, -1, 1, 0, [], [4, 5, 1, 1], [6, 7, 1, 1]],
            // 1: ProfileScreen (narrow auth-protected Screen subclass: flags=0, fields=[])
            [1, 0, 1, 0, [], [4, 5, 1, 1], []],
            // 2: WebProfile (non-narrow auth-protected class: has a field)
            [2, -1, 1, 0, [], [], [8, 9, 26, 1]],
            // 3: WebRelayAuth (auth-protected subclass of auth-protected class)
            [3, 2, 1, 0, [], [], []]
        ]
    };
    let inited = null;
    const widthStore = new WeakMap();
    const rt = context.EaglerJvmTranslator.createRuntime({
        engine: {
            table,
            keepStandIns: true,
            classBytes: (n) => {
                if (n === PROFILE || n === WIDE_AUTH || n === SUB_AUTH) {
                    throw new Error("must not read classBytes for auth-protected class: " + n);
                }
                return null;
            },
            ported: {}
        }
    });
    const engine = {
        x_thread: () => ({}),
        c_0: () => null,
        t_II_V_0(_slot, self, w, h) {
            inited = [w, h];
            widthStore.set(self, w);
        },
        t__I_0(_slot, self) {
            return widthStore.get(self) || 0;
        },
        p__I_0(_slot, self, v) {
            widthStore.set(self, v);
        }
    };
    rt._engine.attach(engine);

    const profileCls = rt._resolveClassNoInit(PROFILE);
    assert.equal(profileCls.isStub, false);
    assert.equal(profileCls.superName, SCREEN);
    assert.equal(profileCls._eng, 1);
    assert.equal(profileCls.instanceFieldDefs.length, 0);
    assert.equal(rt.isAuthProtectedClass(PROFILE), true);

    // Direct defineClass on auth-protected ProfileScreen must stay blocked.
    assert.throws(
        () => rt.defineClass({
            name: PROFILE,
            superName: SCREEN,
            interfaces: [],
            accessFlags: 1,
            fields: [],
            methods: [],
            cp: []
        }, true),
        (e) => e && e.__cls === "java/lang/SecurityException"
    );

    // Non-narrow and auth-subclass rows must still resolve to null.
    assert.equal(rt._engine.resolve(WIDE_AUTH), null);
    assert.equal(rt._engine.resolve(SUB_AUTH), null);

    // Wrapping a live ProfileScreen instance preserves Screen.init(II)V dispatch and width state.
    const live = { kind: "ProfileScreen" };
    const wrapped = rt._engine.imports.wrap(1, live);
    assert.equal(wrapped.__cls, PROFILE);
    rt.invokeVirtual(wrapped, "init", "(II)V", [427, 240]);
    assert.deepEqual(inited, [427, 240]);
    assert.equal(rt.getField(wrapped, PROFILE, "width", "I"), 427);
});

const recoveryKey = "minecraft.webmods.session";
function recoveryFixture() {
    function storage() {
        const data = new Map();
        return {
            getItem: key => data.get(key) ?? null,
            setItem: (key, value) => data.set(key, String(value)),
            removeItem: key => data.delete(key)
        };
    }
    const ss = storage(), ls = storage(), reports = [], files = new Map();
    const reply = result => {
        const request = { result };
        queueMicrotask(() => request.onsuccess());
        return request;
    };
    const store = {
        getAllKeys: prefix => reply(prefix === "/config/mods/" ? [...files.keys()] : []),
        getAll: prefix => reply(prefix === "/config/mods/" ? [...files.values()] : [])
    };
    const db = { transaction: () => ({ objectStore: () => store }), close() {} };
    const ctx = vm.createContext({
        TextEncoder, TextDecoder, Uint8Array, performance, URL, setTimeout, clearTimeout,
        sessionStorage: ss, localStorage: ls, MinecraftWeb: { modFailure: issue => reports.push(issue) },
        indexedDB: { open: () => reply(db) }, IDBKeyRange: { bound: prefix => prefix }
    });
    ctx.self = ctx.window = ctx;
    vm.runInContext(translatorSrc, ctx);
    const translator = ctx.EaglerJvmTranslator;
    ctx.__minecraftEngineParts = {};
    const fail = (names, persistHeld = true) => {
        ctx.__minecraftEngineSite = {
            side: "client", mode: "engine", asked: Object.fromEntries(names.map(name => [name, true])),
            engine: { records: [{ filename: "broken.jar", id: "broken", name: "Broken", errors: ["failure"] }] }
        };
        const result = translator.engineRecoverFromFailure("failure", "Starting mod", { persistHeld });
        reports.length = 0;
        return result;
    };
    async function boot(off = false) {
        await translator.engineBegin({ parts: {}, off });
        return translator.engineSite();
    }
    return { ctx, ss, ls, reports, files, fail, boot };
}

function viaFixture() {
    const fixture = recoveryFixture(), { ctx } = fixture;
    const via = { id: "viafabricplus", file: "ViaFabricPlus-5.1.5.jar", json: { name: "ViaFabricPlus" }, version: "5.1.5" };
    const sibling = { id: "xaerominimap", file: "xaerominimap-fabric-26.3-26.6.3.jar" };
    const bypass = "net/lenni0451/reflect/JavaBypass";
    const reflect = { id: "net_lenni0451_reflect", file: "Reflect-1.6.4.jar", parent: via,
        dir: { entries: new Map([[bypass + ".class", {}]]) } };
    const mods = [sibling, via, reflect];
    const rt = ctx.EaglerJvmTranslator.createRuntime();
    rt._modLoader = { mods, byId: new Map(mods.map(m => [m.id, m])) };
    const site = ctx.__minecraftEngineSite = {
        side: "client", mode: "engine", asked: { [via.file]: true, [sibling.file]: true },
        engine: { runtime: rt, records: [] }
    };
    return { ...fixture, site, rt, via, sibling, reflect, bypass };
}

test("Mixin plugin callbacks attribute escaping errors and isolate ViaFabricPlus on the next boot", async () => {
    const { ctx, rt, via, sibling, site, ss, reports, files, boot } = viaFixture();
    const api = ctx.EaglerJvmTranslator;
    const plugin = "example/ViaFabricPlusMixinPlugin";
    const itf = "org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin";
    const hooks = ["<init>", "onLoad", "shouldApplyMixin", "getMixins", "acceptTargets", "preApply", "postApply"];
    rt.registerNativeClass(itf, { isInterface: true });
    const seen = [];
    rt.registerNativeClass("example/Reflect", { staticMethods: {
        fail() {
            seen.push(rt.currentModId);
            throw rt.makeException("java/lang/ExceptionInInitializerError", "net.lenni0451.reflect.JavaBypass: Unable to get trusted lookup instance");
        }
    } });
    const bytes = buildInterfaceClassBytes(plugin, [itf], hooks.map(name => ({
        name, flags: 1, desc: "()V",
        buildCode: ({ addMethodRef, u2 }) => [0xb8, ...u2(addMethodRef("example/Reflect", "fail", "()V")), 0xb1]
    })));
    const parsed = api.parseClass(bytes);
    parsed.accessFlags = 1;
    rt.currentModId = via.id;
    rt.defineClass(parsed);
    rt.currentModId = sibling.id;
    const obj = rt.newInstance(plugin);
    let error;
    for (const hook of hooks) {
        assert.throws(() => hook === "<init>" ? rt.invokeSpecial(obj, plugin, hook, "()V", []) :
            rt.invokeInterface(obj, itf, hook, "()V", []), e => {
            error = e;
            return e._culpritModId === via.id && e.__cls === "java/lang/ExceptionInInitializerError";
        });
        assert.equal(rt.currentModId, sibling.id);
        assert.equal(ctx.__minecraftLastModCulprit.modId, via.id);
    }
    assert.deepEqual(seen, hooks.map(() => via.id));
    const plan = api.engineRecoverFromFailure(error, "Starting mod engine");
    assert.equal(plan.filename, via.file);
    assert.equal(plan.isolated, true);
    assert.equal(plan.action, "reload");
    assert.deepEqual(JSON.parse(ss.getItem(recoveryKey)).set, { [via.file]: false, [sibling.file]: true });
    assert.match(site.failedMods[via.file].detail, /Unable to get trusted lookup/);
    assert.equal(site.failedMods[sibling.file], undefined);
    assert.deepEqual(reports.map(r => r.mod), ["ViaFabricPlus"]);
    files.set("/config/mods/" + via.file, Uint8Array.of(1));
    files.set("/config/mods/" + sibling.file, Uint8Array.of(2));
    const next = await boot();
    assert.deepEqual(Object.keys(next.asked), [sibling.file]);
    assert.equal(next.failedMods[via.file].mod, "ViaFabricPlus");
});

test("nested JAR attribution resolves messages, Java frames, class owners and normalized IDs", () => {
    for (const kind of ["message", "stack", "java", "classes", "files", "jarDir", "normalized", "dashed"]) {
        const { ctx, rt, reflect, via, bypass } = viaFixture();
        const error = { __cls: "java/lang/ExceptionInInitializerError", detailMessage: "Unable to get trusted lookup instance" };
        if (kind === "stack") error.stack = "at net.lenni0451.reflect.JavaBypass.init(JavaBypass.java:17)";
        else if (kind === "java") error._stackTrace = [{ _className: "net.lenni0451.reflect.JavaBypass" }];
        else error.detailMessage = "net.lenni0451.reflect.JavaBypass: " + error.detailMessage;
        if (!["normalized", "dashed"].includes(kind)) {
            rt._modLoader.byId.delete(reflect.id);
            reflect.id = "unrelated_id";
            rt._modLoader.byId.set(reflect.id, reflect);
        }
        if (["classes", "files", "normalized", "dashed"].includes(kind)) delete reflect.dir;
        if (kind === "classes") rt.classes = new Map([[bypass, { _modId: reflect.id }]]);
        if (kind === "files") rt._modLoader.files = new Map([[bypass + ".class", reflect]]);
        if (kind === "jarDir") {
            reflect.jarDir = reflect.dir.entries;
            delete reflect.dir;
        }
        if (kind === "dashed") error._culpritModId = "net-lenni0451-reflect";
        const plan = ctx.EaglerJvmTranslator.engineRecoverFromFailure(error, "Starting mod engine");
        assert.equal(plan.filename, via.file, kind);
        assert.equal(plan.isolated, true);
    }
});

function webBody(ctx, sourceName, method) {
    const source = readFileSync(new URL("../../target_teavm_263/src/main/java/net/minecraft/client/web/" + sourceName + ".java", import.meta.url), "utf8");
    const end = source.search(new RegExp("private static native \\w+ " + method + "\\("));
    const start = source.lastIndexOf("@JSBody", end), script = source.indexOf("script =", start);
    assert.ok(start >= 0 && script > start && script < end, method);
    const params = [...source.slice(start, script).matchAll(/"(\w+)"/g)].map(m => m[1]);
    const code = source.slice(script, end).match(/"(?:[^"\\]|\\.)*"/g).map(s => JSON.parse(s)).join("");
    return vm.runInContext("(function(" + params + "){" + code + "})", ctx);
}

test("an active offline restore can finish a large mod after four seconds", () => {
    const timers = new Map(), restored = [], done = [];
    let now = 0, next = 0;
    const cursor = {};
    const request = { readyState: "done", result: {
        transaction: () => ({ objectStore: () => ({ openCursor: () => cursor }) })
    } };
    const ctx = vm.createContext({ indexedDB: { open: () => request }, location: { protocol: "file:" },
        Date: { now: () => now }, clearTimeout: key => timers.delete(key),
        setTimeout: (fn, ms) => { timers.set(++next, { fn, ms }); return next; } });
    webBody(ctx, "WebSaves", "openAndRestore")("minecraft_web263", 1, false, "", k => restored.push(k), ok => done.push(ok));
    request.onsuccess();
    for (let i = 0; i < 41; i++) {
        if (i % 5 === 0) {
            const [key, timer] = timers.entries().next().value;
            timers.delete(key);
            now += timer.ms;
            timer.fn();
        }
        cursor.result = { key: "\x01/config/mods/test.jar\x01" + i, value: [1], continue() {} };
        cursor.onsuccess();
    }
    assert.ok(now > 4000);
    cursor.result = null;
    cursor.onsuccess();
    assert.equal(restored.length, 41);
    assert.deepEqual(done, [true]);
    assert.equal(timers.size, 0);
});

test("mod storage probe and deletion handle piece-only files independently of the restore snapshot", async () => {
    const { ctx, ss, ls } = recoveryFixture();
    const path = "/config/mods/ViaFabricPlus.jar", piece = "\x01" + path + "\x01";
    const kept = ["/config/mods/state.txt", "/config/mods/modpacks.json", "/config/mods/datapacks/test.zip",
        "/config/mods/a.mrpack", "/config/mods/a.js", "/config/mods/b.mjs", "/config/mods/c.zip",
        "\x01" + path + ".jar\x010", "\x01/saves/a.jar\x010"];
    const keys = new Set([...kept, ...Array.from({ length: 41 }, (_, i) => piece + i)]);
    ctx.IDBKeyRange.bound = (lo, hi, openLo, openHi) => {
        assert.equal(openLo, false);
        assert.equal(openHi, true);
        return key => lo <= key && key < hi;
    };
    ctx.indexedDB.open = name => {
        assert.equal(name, "minecraft_web263");
        const db = { close() {}, transaction(store, mode) {
            assert.equal(store, "files");
            let pending = 0;
            const tx = { objectStore: () => ({
                openKeyCursor(range) {
                    assert.equal(mode, "readonly");
                    pending++;
                    const req = {}, entries = [...keys].filter(range);
                    const next = () => queueMicrotask(() => {
                        req.result = entries.length ? { key: entries.shift(), continue: next } : null;
                        req.onsuccess();
                        if (!req.result && --pending === 0) tx.oncomplete();
                    });
                    next();
                    return req;
                },
                delete(range) {
                    assert.equal(mode, "readwrite");
                    if (typeof range === "string") keys.delete(range);
                    else for (const k of keys) if (range(k)) keys.delete(k);
                }
            }) };
            return tx;
        } };
        const req = { result: db };
        queueMicrotask(() => req.onsuccess());
        return req;
    };
    const probe = webBody(ctx, "mods/WebMods", "jsProbeStoredModFiles");
    const found = JSON.parse(await new Promise(resolve => probe(resolve)));
    assert.deepEqual(found.sort(), ["ViaFabricPlus.jar", "ViaFabricPlus.jar.jar", "a.js", "b.mjs", "c.zip"]);
    keys.add(path);
    webBody(ctx, "WebSaves", "deleteStoredPath")("minecraft_web263", path);
    await Promise.resolve();
    assert.deepEqual([...keys], kept);

    const file = "ViaFabricPlus.jar", sibling = "other.jar";
    const site = ctx.__minecraftEngineSite = { mode: "engine", asked: { [file]: true, [sibling]: true },
        files: { [file]: true }, failedMods: { [file]: { detail: "startup failed" } }, set: { [file]: false } };
    ss.setItem(recoveryKey, JSON.stringify({ originFiles: [file] }));
    ls.setItem(recoveryKey + ".fb", JSON.stringify({ failedMods: site.failedMods }));
    const names = webBody(ctx, "mods/WebMods", "jsEngineModFiles");
    const failure = webBody(ctx, "mods/WebMods", "jsEngineFailure");
    assert.deepEqual(JSON.parse(names()), [file, sibling]);
    assert.equal(failure(file), "startup failed");
    webBody(ctx, "mods/WebMods", "jsForgetEngineFile")(file);
    assert.deepEqual(JSON.parse(names()), [sibling]);
    assert.equal(failure(file), "");
    assert.equal(site.set[file], undefined);
    assert.equal(ss.getItem(recoveryKey), null);
    assert.equal(ls.getItem(recoveryKey + ".fb"), null);
});

test("in-place vanilla recovery clears both session storage and the local fallback independently", () => {
    const { ss, ls, fail } = recoveryFixture();
    ss.setItem(recoveryKey, "{}");
    ls.setItem(recoveryKey + ".fb", "{}");
    assert.equal(fail(["broken.jar"], false).persisted, false);
    assert.equal(ss.getItem(recoveryKey), null);
    assert.equal(ls.getItem(recoveryKey + ".fb"), null);
    ss.removeItem = () => { throw new Error("storage unavailable"); };
    ls.setItem(recoveryKey + ".fb", "{}");
    fail(["broken.jar"], false);
    assert.equal(ls.getItem(recoveryKey + ".fb"), null);
});

test("expired recovery records are consumed in both stores, including sessionStorage", async () => {
    const { ss, ls, reports, boot } = recoveryFixture();
    const expired = JSON.stringify({ held: "stale", _ts: Date.now() - 61000 });
    ss.setItem(recoveryKey, expired);
    ls.setItem(recoveryKey + ".fb", expired);
    assert.equal((await boot()).mode, "none");
    assert.equal(ss.getItem(recoveryKey), null);
    assert.equal(ls.getItem(recoveryKey + ".fb"), null);
    assert.deepEqual(reports, []);
    ss.setItem(recoveryKey, expired);
    ls.setItem(recoveryKey + ".fb", JSON.stringify({ held: "fresh", _ts: Date.now() }));
    assert.equal((await boot()).detail, "fresh");
    assert.equal(reports.length, 1);
});

test("?nomods=1 consumes the hold without replaying failedMods or leaving a fallback", async () => {
    const { ss, ls, files, reports, fail, boot } = recoveryFixture();
    files.set("/config/mods/broken.jar", Uint8Array.of(1));
    assert.ok(fail(["broken.jar"]).persisted);
    ls.setItem(recoveryKey + ".fb", ss.getItem(recoveryKey));
    const site = await boot(true);
    assert.equal(site.mode, "off");
    assert.equal(site.failedMods, undefined);
    assert.deepEqual(reports, []);
    assert.equal(ss.getItem(recoveryKey), null);
    assert.equal(ls.getItem(recoveryKey + ".fb"), null);
});

test("removed and ordinarily disabled JARs invalidate held and isolated recovery plans", async () => {
    const { ss, files, reports, fail, boot } = recoveryFixture();
    for (const names of [["broken.jar"], ["broken.jar", "other.jar"]]) {
        for (const disabled of [false, true]) {
            files.clear();
            if (disabled) {
                files.set("/config/mods/broken.jar", Uint8Array.of(1));
                files.set("/config/mods/state.txt", new TextEncoder().encode("disabled=broken.jar\n"));
            }
            assert.ok(fail(names).persisted);
            assert.deepEqual(JSON.parse(ss.getItem(recoveryKey)).originFiles, names);
            const site = await boot();
            assert.equal(site.mode, "none");
            assert.equal(site.failedMods, undefined);
            assert.equal(site.set, undefined);
            assert.deepEqual(reports, []);
        }
    }
    ss.setItem(recoveryKey, JSON.stringify({ held: "unattributed", originFiles: ["removed.jar"] }));
    assert.equal((await boot()).mode, "none");
    assert.deepEqual(reports, []);
});

test("an installed culprit reports once even when temporarily isolated or held", async () => {
    for (const isolated of [false, true]) {
        const { ss, files, reports, fail, boot } = recoveryFixture();
        files.set("/config/mods/broken.jar", Uint8Array.of(1));
        const plan = fail(isolated ? ["broken.jar", "other.jar"] : ["broken.jar"]);
        assert.equal(plan.action, isolated ? "reload" : "vanilla");
        const saved = JSON.parse(ss.getItem(recoveryKey));
        if (isolated) assert.equal(saved.set["broken.jar"], false);
        else assert.match(saved.held, /Broken failed to start/);
        const site = await boot();
        assert.equal(site.mode, isolated ? "none" : "failed");
        assert.equal(site.asked["broken.jar"], undefined);
        assert.equal(site.failedMods["broken.jar"].detail, "failure");
        assert.deepEqual(reports.map(issue => issue.mod), ["Broken"]);
        assert.equal(ss.getItem(recoveryKey), null);
        files.clear();
        assert.equal((await boot()).mode, "none");
        assert.equal(reports.length, 1);
    }
});

test("mod error reporting attributes onStart and held failures to the offending mod", () => {
    const reports = [];
    const sessionData = new Map();
    const context = vm.createContext({
        console: { log() {}, info() {}, warn() {}, error() {} },
        TextEncoder,
        TextDecoder,
        performance,
        setTimeout,
        clearTimeout,
        atob,
        btoa,
        URL,
        sessionStorage: {
            getItem: (k) => sessionData.get(k) || null,
            setItem: (k, v) => sessionData.set(k, String(v)),
            removeItem: (k) => sessionData.delete(k)
        },
        localStorage: {
            getItem: () => null,
            setItem() {},
            removeItem() {}
        },
        MinecraftWeb: {
            modFailure(issue) {
                reports.push(issue);
            }
        }
    });
    context.window = context.self = context;
    vm.runInContext(translatorSrc, context);
    const T = context.EaglerJvmTranslator;

    // 1. engineMods.onStart attributes entrypoint/cause errors instead of falling back to "Mod loader".
    const seen = [];
    const mods = T.engineMods({
        side: "client",
        table: { allocs: [], strings: [], classes: [] },
        jars: [],
        onError(id, stage, err) {
            seen.push({ id, stage, detail: String(err && (err.detailMessage || err.message || err)) });
        }
    });
    mods.runtime._modLoader = {
        mods: [],
        byId: new Map(),
        start() {
            const cause = { __cls: "java/lang/NullPointerException", detailMessage: "Config not loaded yet" };
            throw {
                __cls: "java/lang/RuntimeException",
                detailMessage: "Could not execute entrypoint stage 'client' due to errors, provided by 'cool_mod' at 'com.example.CoolMod'!",
                cause
            };
        }
    };
    assert.throws(() => context.__minecraftEngineMode.onStart("client"));
    assert.equal(seen.length, 1);
    assert.equal(seen[0].id, "cool_mod");

    // 2. engineBegin with a held message naming the mod preserves that mod name instead of "Mod loader".
    sessionData.set("minecraft.webmods.session", JSON.stringify({
        held: "Cool Mod failed to start: java.lang.NullPointerException: Config not loaded yet",
        _ts: Date.now()
    }));
    T.engineBegin({ parts: { wasm: "classes263m.wasm" } });
    return new Promise((resolve) => setTimeout(resolve, 25)).then(() => {
        assert.equal(reports.length, 1);
        assert.equal(reports[0].mod, "Cool Mod");
        assert.equal(reports[0].stage, "Mod failed to load");
    });
});

test("KeyMapping exposes defaultKey and key fields without recursion and memoizes options.keyMappings", () => {
    const { ctx } = makeTranslatorRuntime(true);
    const rt = ctx.EaglerJvmTranslator.getSharedRuntime();
    const ic = rt.nativeClasses.get("com/mojang/blaze3d/platform/InputConstants");
    assert.ok(ic);
    const km = rt.newInstance(
        "net/minecraft/client/KeyMapping",
        "(Ljava/lang/String;ILjava/lang/String;)V",
        ["key.punchy.inspect", 73, "key.categories.gameplay"]
    );
    const kmClsObj = rt.getClassObject("net/minecraft/client/KeyMapping");
    const defaultKeyField = rt.invokeVirtual(
        kmClsObj,
        "getDeclaredField",
        "(Ljava/lang/String;)Ljava/lang/reflect/Field;",
        ["defaultKey"]
    );
    assert.ok(defaultKeyField);
    const sdlI = rt.invokeStatic(
        "com/mojang/blaze3d/platform/InputConstants",
        "getKey",
        "(Ljava/lang/String;)Lcom/mojang/blaze3d/platform/InputConstants$Key;",
        ["key.keyboard.i"]
    );
    rt.invokeVirtual(defaultKeyField, "set", "(Ljava/lang/Object;Ljava/lang/Object;)V", [km, sdlI]);
    rt.invokeVirtual(km, "setKey", "(Lcom/mojang/blaze3d/platform/InputConstants$Key;)V", [sdlI]);
    assert.equal(rt.invokeVirtual(km, "getDefaultKey", "()Lcom/mojang/blaze3d/platform/InputConstants$Key;", []), sdlI);
    assert.equal(rt.invokeVirtual(km, "getKey", "()Lcom/mojang/blaze3d/platform/InputConstants$Key;", []), sdlI);
    assert.equal(rt.invokeVirtual(km, "isDefault", "()Z", []), 1);

    const opts = rt.getField(
        rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []),
        "net/minecraft/client/Minecraft",
        "options",
        "Lnet/minecraft/client/Options;"
    );
    const first = rt.getField(opts, "net/minecraft/client/Options", "keyMappings", "[Lnet/minecraft/client/KeyMapping;");
    const second = rt.getField(opts, "net/minecraft/client/Options", "keyMappings", "[Lnet/minecraft/client/KeyMapping;");
    assert.equal(first, second);
});


test("abandoned registration reports the original initializer frame and never retries", () => {
    const { rt } = makeTranslatorRuntime();
    const name = "sample/features/DyingTrees";
    const c = rt.defineClass({ name, superName: "java/lang/Object", accessFlags: 1, interfaces: [], fields: [], cp: [],
        methods: [{ name: "<clinit>", descriptor: "()V", accessFlags: 8 }] });
    const cause = rt.makeException("java/lang/IllegalStateException", null);
    cause._jvmFrames = ["sample.features.Decorator.register", "sample.features.DyingTrees.<clinit>"];
    let attempts = 0;
    c.methods["<clinit>()V"] = () => { attempts++; throw cause; };
    assert.throws(() => rt.loadClass(name), e => {
        assert.equal(e.__cls, "java/lang/ExceptionInInitializerError");
        assert.equal(e.cause, cause);
        assert.match(e.detailMessage, /sample\.features\.DyingTrees: java\.lang\.IllegalStateException/);
        assert.equal(e._jvmFrames[0], cause._jvmFrames[0]);
        return true;
    });
    assert.throws(() => rt.loadClass(name), e => e.__cls === "java/lang/NoClassDefFoundError" && e.cause === c.initError);
    assert.equal(attempts, 1);
});
