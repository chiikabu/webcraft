import { strict as assert } from "node:assert";
import test from "node:test";
import { readFileSync } from "node:fs";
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
