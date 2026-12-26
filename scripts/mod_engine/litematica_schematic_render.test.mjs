import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

function createRuntime() {
    const ctx = vm.createContext({
        console: {log() {}, debug() {}, info() {}, warn() {}, error: console.error},
        TextEncoder, TextDecoder, Uint8Array, Int8Array, Int16Array, Int32Array,
        Float32Array, Float64Array, DataView, ArrayBuffer, BigInt64Array, BigUint64Array,
        URL, URLSearchParams, performance, setTimeout, clearTimeout, atob, btoa,
    });
    ctx.self = ctx;
    ctx.window = ctx;
    for (const part of ["translator", "bridge"]) {
        const url = new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-" + part + ".js", import.meta.url);
        vm.runInContext(readFileSync(url, "utf8"), ctx, {filename: part + ".js"});
    }
    const T = ctx.EaglerJvmTranslator;
    const rt = T.getSharedRuntime();
    function newObj(cls, desc = "()V", args = []) {
        const o = rt.newInstance(cls);
        rt.invokeSpecial(o, cls, "<init>", desc, args);
        return o;
    }
    return {T, B: ctx.EaglerJvmBridge, rt, newObj};
}

test("Thread.getState reports NEW, TIMED_WAITING, WAITING, RUNNABLE, and TERMINATED accurately for daemon fibers", () => {
    const {rt} = createRuntime();
    // Build a minimal Runnable bytecode class? Even simpler: define a fiber whose state transitions match Thread.sleep/wait/park.
    const builder = rt.invokeStatic("java/lang/Thread", "ofPlatform", "()Ljava/lang/Thread$Builder$OfPlatform;", []);
    rt.invokeInterface(builder, "java/lang/Thread$Builder$OfPlatform", "name", "(Ljava/lang/String;)Ljava/lang/Thread$Builder$OfPlatform;", ["Litematica Placement Manager 1"]);
    rt.invokeInterface(builder, "java/lang/Thread$Builder$OfPlatform", "daemon", "(Z)Ljava/lang/Thread$Builder$OfPlatform;", [1]);
    const thread = rt.invokeInterface(builder, "java/lang/Thread$Builder$OfPlatform", "unstarted", "(Ljava/lang/Runnable;)Ljava/lang/Thread;", [null]);

    const stateName = () => rt.invokeVirtual(thread, "getState", "()Ljava/lang/Thread$State;", [])._enumName;
    assert.equal(rt.invokeVirtual(thread, "getName", "()Ljava/lang/String;", []), "Litematica Placement Manager 1");
    assert.equal(stateName(), "NEW");

    // Simulate cooperative fiber states created by _bgYieldSleep, _bgYieldWait, _bgYieldPark, _bgInterruptThread
    thread._bgFiber = {state: "SLEEPING", done: false, wakeAtMs: 1800000, waitObj: null, waitQueue: null, _interruptibleWait: "sleep interrupted"};
    assert.equal(stateName(), "TIMED_WAITING");

    thread._bgFiber.state = "WAITING";
    thread._bgFiber.wakeAtMs = 0;
    assert.equal(stateName(), "WAITING");

    thread._bgFiber.wakeAtMs = 5000;
    assert.equal(stateName(), "TIMED_WAITING");

    thread._bgFiber.state = "PARKED";
    thread._bgFiber.wakeAtMs = 0;
    assert.equal(stateName(), "WAITING");

    // Interrupting a sleeping daemon thread transitions it back to RUNNABLE with pending InterruptedException
    thread._bgFiber.state = "SLEEPING";
    thread._bgFiber.wakeAtMs = 1800000;
    thread._bgFiber._interruptibleWait = "sleep interrupted";
    rt.invokeVirtual(thread, "interrupt", "()V", []);
    assert.equal(stateName(), "RUNNABLE");
    assert.equal(thread._bgFiber.wakeAtMs, 0);
    assert.equal(thread._bgFiber._pendingInterrupt, "sleep interrupted");

    thread._bgFiber.done = true;
    assert.equal(stateName(), "TERMINATED");
});

test("Guava Futures.allAsList, addCallback, and ListenableFutureTask complete and deliver callbacks", () => {
    const {rt, newObj} = createRuntime();
    const f1 = rt.invokeStatic("com/google/common/util/concurrent/Futures", "immediateFuture", "(Ljava/lang/Object;)Lcom/google/common/util/concurrent/ListenableFuture;", ["chunkA"]);
    const f2 = rt.invokeStatic("com/google/common/util/concurrent/Futures", "immediateFuture", "(Ljava/lang/Object;)Lcom/google/common/util/concurrent/ListenableFuture;", ["chunkB"]);
    const list = newObj("java/util/ArrayList");
    rt.invokeInterface(list, "java/util/List", "add", "(Ljava/lang/Object;)Z", [f1]);
    rt.invokeInterface(list, "java/util/List", "add", "(Ljava/lang/Object;)Z", [f2]);
    const combined = rt.invokeStatic("com/google/common/util/concurrent/Futures", "allAsList", "(Ljava/lang/Iterable;)Lcom/google/common/util/concurrent/ListenableFuture;", [list]);

    let received = null;
    let failed = null;
    rt.registerNativeClass("test/LitematicaFutureCb", {
        interfaces: ["com/google/common/util/concurrent/FutureCallback"],
        methods: {
            onSuccess(v) { received = v; },
            onFailure(e) { failed = e; },
        },
    });
    const cb = rt.newInstance("test/LitematicaFutureCb");
    const exec = rt.invokeStatic("com/google/common/util/concurrent/MoreExecutors", "directExecutor", "()Ljava/util/concurrent/Executor;", []);
    rt.invokeStatic("com/google/common/util/concurrent/Futures", "addCallback", "(Lcom/google/common/util/concurrent/ListenableFuture;Lcom/google/common/util/concurrent/FutureCallback;Ljava/util/concurrent/Executor;)V", [combined, cb, exec]);
    assert.equal(failed, null);
    assert.ok(received && received._arr);
    assert.deepEqual(Array.from(received._arr), ["chunkA", "chunkB"]);

    // ListenableFutureTask executes Runnable, resolves result, and fires registered listener
    let ranTask = false;
    let listenerFired = false;
    rt.registerNativeClass("test/LitematicaTaskRun", {
        interfaces: ["java/lang/Runnable"],
        methods: {run() { ranTask = true; }},
    });
    rt.registerNativeClass("test/LitematicaTaskDone", {
        interfaces: ["java/lang/Runnable"],
        methods: {run() { listenerFired = true; }},
    });
    const lft = rt.invokeStatic(
        "com/google/common/util/concurrent/ListenableFutureTask",
        "create",
        "(Ljava/lang/Runnable;Ljava/lang/Object;)Lcom/google/common/util/concurrent/ListenableFutureTask;",
        [rt.newInstance("test/LitematicaTaskRun"), "uploaded"],
    );
    rt.invokeInterface(lft, "com/google/common/util/concurrent/ListenableFuture", "addListener", "(Ljava/lang/Runnable;Ljava/util/concurrent/Executor;)V", [rt.newInstance("test/LitematicaTaskDone"), exec]);
    rt.invokeVirtual(lft, "run", "()V", []);
    assert.equal(ranTask, true);
    assert.equal(listenerFired, true);
    assert.equal(rt.invokeStatic("com/google/common/util/concurrent/Futures", "getDone", "(Ljava/util/concurrent/Future;)Ljava/lang/Object;", [lft]), "uploaded");

    // Failed future routes to FutureCallback.onFailure
    const errEx = rt.makeException("java/lang/IllegalStateException", "boom");
    const failFut = rt.invokeStatic("com/google/common/util/concurrent/Futures", "immediateFailedFuture", "(Ljava/lang/Throwable;)Lcom/google/common/util/concurrent/ListenableFuture;", [errEx]);
    rt.invokeStatic("com/google/common/util/concurrent/Futures", "addCallback", "(Lcom/google/common/util/concurrent/ListenableFuture;Lcom/google/common/util/concurrent/FutureCallback;Ljava/util/concurrent/Executor;)V", [failFut, cb, exec]);
    assert.equal(failed, errEx);
});

test("Util.makeEnumMap populates entries for mod-defined enums via getEnumConstants", () => {
    const {rt} = createRuntime();
    const vals = [
        {__cls: "test/ModOverlayType", _enumName: "OUTLINE", _ordinal: 0},
        {__cls: "test/ModOverlayType", _enumName: "QUAD", _ordinal: 1},
    ];
    rt.registerNativeClass("test/ModOverlayType", {
        superName: "java/lang/Enum",
        staticFields: {OUTLINE: vals[0], QUAD: vals[1]},
        staticMethods: {
            "values()[Ltest/ModOverlayType;"() {
                const a = rt._newObjectArray("test/ModOverlayType", 2);
                a[0] = vals[0];
                a[1] = vals[1];
                return a;
            },
        },
    });
    const enumCls = rt.getClassObject("test/ModOverlayType");
    const cs = rt.invokeVirtual(enumCls, "getEnumConstants", "()[Ljava/lang/Object;", []);
    assert.equal(cs.length, 2);
    const out = rt.newInstance("java/util/EnumMap");
    rt.invokeSpecial(out, "java/util/EnumMap", "<init>", "(Ljava/lang/Class;)V", [enumCls]);
    for (let i = 0; i < cs.length; i++) {
        rt.invokeVirtual(out, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [cs[i], "layer-" + cs[i]._enumName]);
    }
    assert.equal(rt.invokeVirtual(out, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [vals[0]]), "layer-OUTLINE");
    assert.equal(rt.invokeVirtual(out, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [vals[1]]), "layer-QUAD");
});

test("LevelRenderer.prepareChunkRendersIndirect patch has no early return bypassing @At(TAIL) mixins", () => {
    const patchUrl = new URL("../../patches/twins/net/minecraft/client/renderer/LevelRenderer.json", import.meta.url);
    const edits = JSON.parse(readFileSync(patchUrl, "utf8"));
    let cacheIdx = -1;
    let shadowIdx = -1;
    const insertText = (e) => {
        const ins = e.insert;
        if (typeof ins === "string") return ins;
        if (Array.isArray(ins)) return ins.map((p) => (typeof p === "string" ? p : "")).join("");
        return "";
    };
    for (let i = 0; i < edits.length; i++) {
        const txt = insertText(edits[i]);
        if (cacheIdx < 0 && txt.includes("web263CachedIndirectRespectTranslucent == respectTranslucentOrder")) {
            cacheIdx = i;
        }
        if (cacheIdx >= 0 && shadowIdx < 0 && txt.includes("web263ShadowViewBounds")) {
            shadowIdx = i;
            break;
        }
    }
    assert.ok(cacheIdx >= 0 && shadowIdx > cacheIdx, "prepareChunkRendersIndirect indirect-cache region must exist in LevelRenderer twin patch");
    for (let i = cacheIdx; i < shadowIdx; i++) {
        const txt = insertText(edits[i]);
        assert.equal(
            /\breturn\b/.test(txt),
            false,
            `Edit #${i} inside prepareChunkRendersIndirect must not introduce an early return (skips Litematica @At("TAIL") when stationary): ${txt.slice(0, 120)}`
        );
    }
});

test("@Inject(at=@At(TAIL)) runs on stationary cache-hit path only when target method has a single exit", () => {
    const {rt} = createRuntime();
    function buildAndRun(earlyReturnOnCacheHit) {
        const clsName = earlyReturnOnCacheHit ? "test/EarlyReturnIndirect" : "test/SingleExitIndirect";
        const calls = [];
        // int prepare(boolean cached):
        // earlyReturnOnCacheHit:  iload_1; ifeq +5; iconst_1; ireturn; iconst_2; ireturn
        // singleExit:             iload_1; ifeq +6; iconst_1; goto +4; iconst_2; ireturn
        const codeBytes = earlyReturnOnCacheHit
            ? new Uint8Array([0x1b, 0x99, 0x00, 0x05, 0x04, 0xac, 0x05, 0xac])
            : new Uint8Array([0x1b, 0x99, 0x00, 0x07, 0x04, 0xa7, 0x00, 0x04, 0x05, 0xac]);
        const md = {
            name: "prepare",
            descriptor: "(Z)I",
            accessFlags: 1,
            code: {bytes: codeBytes, maxLocals: 3, maxStack: 3, exceptionTable: []},
            _weaves: [{
                kind: "Inject",
                at: {value: "TAIL"},
                priority: 1000,
                cancellable: false,
                run(mCtx, retVal) {
                    calls.push(retVal === 1 ? "cached" : "rebuild");
                },
            }],
        };
        const cls = rt.defineClass({
            name: clsName,
            superName: "java/lang/Object",
            interfaces: [],
            accessFlags: 1,
            fields: [],
            cp: [null],
            methods: [md],
        });
        const inst = rt.newInstance(clsName);
        const fn = rt.compileMethod(cls, md);
        const rMiss = fn(rt, [inst, 0]);
        const rHit = fn(rt, [inst, 1]);
        return {rMiss, rHit, calls};
    }

    const broken = buildAndRun(true);
    assert.equal(broken.rMiss, 2);
    assert.equal(broken.rHit, 1);
    assert.deepEqual(broken.calls, ["rebuild"], "early return skips @At(TAIL) on stationary cache hit");

    const fixed = buildAndRun(false);
    assert.equal(fixed.rMiss, 2);
    assert.equal(fixed.rHit, 1);
    assert.deepEqual(fixed.calls, ["rebuild", "cached"], "single-exit control flow runs @At(TAIL) on both moving and stationary frames");
});
