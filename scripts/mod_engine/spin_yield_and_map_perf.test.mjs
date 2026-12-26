import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const translatorSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8"
);
const bridgeSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js", import.meta.url),
    "utf8"
);

function makeRuntime(extraGlobals = {}) {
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
        ...extraGlobals,
    });
    ctx.self = ctx.window = ctx;
    vm.runInContext(translatorSrc, ctx);
    vm.runInContext(bridgeSrc, ctx);
    const rt = ctx.EaglerJvmTranslator.createRuntime();
    return { ctx, rt };
}

function u16(v) {
    return [(v >> 8) & 0xff, v & 0xff];
}

function i16(v) {
    return u16(v & 0xffff);
}

test("main-thread spin-wait cooperatively steps runnable and sleeping background fibers", () => {
    const { rt } = makeRuntime();

    // Shared state holder: class test/SpinBox { int ready; }
    // Worker Runnable: run() { [optional Thread.sleep(40)]; box.ready = 1; }
    // Main loop: waitForReady(SpinBox box) { while (box.ready == 0) {} return box.ready; }
    rt.defineClass({
        name: "test/SpinBox",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [{ name: "ready", descriptor: "I", accessFlags: 1 }],
        methods: [],
        cp: [],
    }, true);

    const makeWorkerClass = (clsName, sleepMs) => {
        const cp = [
            null,
            { tag: 9, owner: clsName, name: "box", descriptor: "Ltest/SpinBox;" },
            { tag: 9, owner: "test/SpinBox", name: "ready", descriptor: "I" },
            { tag: 10, owner: "java/lang/Thread", name: "sleep", descriptor: "(J)V" },
            { tag: 5, value: BigInt(sleepMs) },
        ];
        const bytes = [];
        if (sleepMs > 0) {
            // ldc2_w #4; invokestatic Thread.sleep(J)V
            bytes.push(0x14, ...u16(4), 0xb8, ...u16(3));
        }
        // aload_0; getfield #1; iconst_1; putfield #2; return
        bytes.push(0x2a, 0xb4, ...u16(1), 0x04, 0xb5, ...u16(2), 0xb1);
        rt.defineClass({
            name: clsName,
            superName: "java/lang/Object",
            interfaces: ["java/lang/Runnable"],
            accessFlags: 1,
            fields: [{ name: "box", descriptor: "Ltest/SpinBox;", accessFlags: 1 }],
            methods: [{
                name: "run",
                descriptor: "()V",
                accessFlags: 1,
                code: { maxStack: 4, maxLocals: 2, bytes: new Uint8Array(bytes), exceptionTable: [] },
            }],
            cp,
        }, true);
    };

    makeWorkerClass("test/ImmediateWorker", 0);
    makeWorkerClass("test/SleepingWorker", 40);

    // while (box.ready == 0) {} return box.ready;
    // 0: aload_0
    // 1: getfield #1 (ready)
    // 4: ifeq 0 (branch offset -4)
    // 7: aload_0
    // 8: getfield #1
    // 11: ireturn
    const spinCp = [null, { tag: 9, owner: "test/SpinBox", name: "ready", descriptor: "I" }];
    const spinBytes = new Uint8Array([
        0x2a, 0xb4, ...u16(1), 0x99, ...i16(-4),
        0x2a, 0xb4, ...u16(1), 0xac,
    ]);
    rt.defineClass({
        name: "test/SpinWaiter",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [{
            name: "waitReady",
            descriptor: "(Ltest/SpinBox;)I",
            accessFlags: 9,
            code: { maxStack: 2, maxLocals: 1, bytes: spinBytes, exceptionTable: [] },
        }],
        cp: spinCp,
    }, true);

    for (const workerCls of ["test/ImmediateWorker", "test/SleepingWorker"]) {
        const box = rt.newInstance("test/SpinBox");
        box.ready = 0;
        const worker = rt.newInstance(workerCls);
        worker.box = box;
        const thread = rt.newInstance("java/lang/Thread");
        rt.invokeSpecial(thread, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;)V", [worker]);
        rt.invokeVirtual(thread, "start", "()V", []);
        const res = rt.invokeStatic("test/SpinWaiter", "waitReady", "(Ltest/SpinBox;)I", [box]);
        assert.equal(res, 1, `${workerCls} should unblock main-thread spin loop`);
        assert.equal(box.ready, 1);
    }
});

test("HashMap and HashSet identity-key fast index preserves JDK semantics for identity, value, record, and made keys", () => {
    const { rt } = makeRuntime();

    // Plain identity-eq class (inherits Object.equals & Object.hashCode)
    rt.defineClass({
        name: "test/IdentKey",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [{ name: "id", descriptor: "I", accessFlags: 1 }],
        methods: [],
        cp: [],
    }, true);

    // Custom value-eq class (overrides equals & hashCode)
    let eqCalls = 0;
    let hashCalls = 0;
    rt.registerNativeClass("test/ValueKey", {
        superName: "java/lang/Object",
        methods: {
            "equals(Ljava/lang/Object;)Z"(o) {
                eqCalls++;
                return (o && o.__cls === "test/ValueKey" && o.val === this.val) ? 1 : 0;
            },
            "hashCode()I"() {
                hashCalls++;
                return (this.val | 0) * 31;
            },
        },
    });

    // Record subclass (must NOT be treated as identity-eq even if methodDefs lack equals)
    rt.defineClass({
        name: "test/SyntheticRecordKey",
        superName: "java/lang/Record",
        interfaces: [],
        accessFlags: 0x11,
        fields: [{ name: "v", descriptor: "I", accessFlags: 1 }],
        methods: [],
        cp: [],
    }, true);

    // Engine-made class without classfile bytes (must NOT be treated as identity-eq)
    const madeCls = rt.defineClass({
        name: "test/EngineMadeKey",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [],
        cp: [],
    }, true);
    madeCls._engMade = true;

    const map = rt.newInstance("java/util/HashMap");
    rt.invokeSpecial(map, "java/util/HashMap", "<init>", "()V", []);
    const set = rt.newInstance("java/util/HashSet");
    rt.invokeSpecial(set, "java/util/HashSet", "<init>", "()V", []);

    const keys = [];
    for (let i = 0; i < 12; i++) {
        const k = rt.newInstance("test/IdentKey");
        k.id = i;
        keys.push(k);
        rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [k, "v" + i]);
        assert.equal(rt.invokeVirtual(set, "add", "(Ljava/lang/Object;)Z", [k]), 1);
    }

    // Trigger lazy _idMap creation and verify lookups + overwrites + removals
    for (let i = 0; i < 12; i++) {
        assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [keys[i]]), "v" + i);
        assert.equal(rt.invokeVirtual(map, "containsKey", "(Ljava/lang/Object;)Z", [keys[i]]), 1);
        assert.equal(rt.invokeVirtual(set, "contains", "(Ljava/lang/Object;)Z", [keys[i]]), 1);
    }
    const missing = rt.newInstance("test/IdentKey");
    missing.id = 0;
    assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [missing]), null);
    assert.equal(rt.invokeVirtual(map, "getOrDefault", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [missing, "def"]), "def");
    assert.equal(rt.invokeVirtual(set, "contains", "(Ljava/lang/Object;)Z", [missing]), 0);

    // Overwrite existing identity key
    assert.equal(rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [keys[3], "v3_new"]), "v3");
    assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [keys[3]]), "v3_new");

    // Remove existing identity key and verify both map and _idMap stay in sync
    assert.equal(rt.invokeVirtual(map, "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", [keys[5]]), "v5");
    assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [keys[5]]), null);
    assert.equal(rt.invokeVirtual(map, "containsKey", "(Ljava/lang/Object;)Z", [keys[5]]), 0);
    assert.equal(rt.invokeVirtual(set, "remove", "(Ljava/lang/Object;)Z", [keys[5]]), 1);
    assert.equal(rt.invokeVirtual(set, "contains", "(Ljava/lang/Object;)Z", [keys[5]]), 0);
    assert.equal(rt.invokeVirtual(set, "remove", "(Ljava/lang/Object;)Z", [keys[5]]), 0);

    // Value-eq keys in the SAME map/set must still honor equals/hashCode
    const vk1 = Object.assign(rt.newInstance("test/ValueKey"), { val: 42 });
    const vk2 = Object.assign(rt.newInstance("test/ValueKey"), { val: 42 });
    rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [vk1, "answer"]);
    assert.equal(rt.invokeVirtual(set, "add", "(Ljava/lang/Object;)Z", [vk1]), 1);
    eqCalls = 0;
    hashCalls = 0;
    assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [vk2]), "answer");
    assert.equal(rt.invokeVirtual(set, "contains", "(Ljava/lang/Object;)Z", [vk2]), 1);
    assert.ok(eqCalls >= 2 && hashCalls >= 2, "value keys must invoke equals and hashCode");

    // Clear resets _idMap cleanly
    rt.invokeVirtual(map, "clear", "()V", []);
    rt.invokeVirtual(set, "clear", "()V", []);
    assert.equal(rt.invokeVirtual(map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [keys[0]]), null);
    assert.equal(rt.invokeVirtual(set, "contains", "(Ljava/lang/Object;)Z", [keys[0]]), 0);

    // Record and _engMade classes must never receive __idHash or bypass equals
    const rk = rt.newInstance("test/SyntheticRecordKey");
    const mk = rt.newInstance("test/EngineMadeKey");
    rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [rk, "rec"]);
    rt.invokeVirtual(map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", [mk, "made"]);
    assert.equal(rk.__idHash, undefined);
    assert.equal(mk.__idHash, undefined);
});

test("polymorphic 9-arg virtual dispatch (icVirt9) and synchronized compiled methods unwind monitors cleanly", () => {
    const { rt } = makeRuntime();

    // Base + 3 subclasses implementing sum9(IIIIIIIII)I -> a0+a1+...+a8+bias
    rt.defineClass({
        name: "test/AdderBase",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 0x401,
        fields: [],
        methods: [{ name: "sum9", descriptor: "(IIIIIIIII)I", accessFlags: 0x401, code: null }],
        cp: [],
    }, true);

    for (let k = 0; k < 3; k++) {
        // locals: 0=this, 1..9=ints
        const bytes = new Uint8Array([
            0x1b, 0x1c, 0x60,       // iload_1, iload_2, iadd
            0x1d, 0x60,             // iload_3, iadd
            0x15, 4, 0x60,
            0x15, 5, 0x60,
            0x15, 6, 0x60,
            0x15, 7, 0x60,
            0x15, 8, 0x60,
            0x15, 9, 0x60,
            0x10, k * 10, 0x60,     // bipush k*10, iadd
            0xac,                   // ireturn
        ]);
        rt.defineClass({
            name: "test/Adder" + k,
            superName: "test/AdderBase",
            interfaces: [],
            accessFlags: 1,
            fields: [],
            methods: [{
                name: "sum9",
                descriptor: "(IIIIIIIII)I",
                accessFlags: 1,
                code: { maxStack: 4, maxLocals: 10, bytes, exceptionTable: [] },
            }],
            cp: [],
        }, true);
    }

    // Caller method calling AdderBase.sum9(1..9) polymorphically
    const callerCp = [null, { tag: 10, owner: "test/AdderBase", name: "sum9", descriptor: "(IIIIIIIII)I" }];
    const callerBytes = new Uint8Array([
        0x2a,                         // aload_0 (AdderBase)
        0x04, 0x05, 0x06, 0x07, 0x08, // iconst_1..5
        0x10, 6, 0x10, 7, 0x10, 8, 0x10, 9,
        0xb6, ...u16(1),              // invokevirtual AdderBase.sum9
        0xac,                         // ireturn
    ]);
    rt.defineClass({
        name: "test/PolyCaller",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [{
            name: "call",
            descriptor: "(Ltest/AdderBase;)I",
            accessFlags: 9,
            code: { maxStack: 12, maxLocals: 1, bytes: callerBytes, exceptionTable: [] },
        }],
        cp: callerCp,
    }, true);

    const instances = [0, 1, 2].map(k => rt.newInstance("test/Adder" + k));
    for (let round = 0; round < 5; round++) {
        for (let k = 0; k < 3; k++) {
            const out = rt.invokeStatic("test/PolyCaller", "call", "(Ltest/AdderBase;)I", [instances[k]]);
            assert.equal(out, 45 + k * 10);
        }
    }

    // Synchronized compiled method: verifies holdsLock inside and clean unwind on return & throw
    const syncCp = [
        null,
        { tag: 10, owner: "java/lang/Thread", name: "holdsLock", descriptor: "(Ljava/lang/Object;)Z" },
        { tag: 7, name: "java/lang/IllegalStateException" },
        { tag: 10, owner: "java/lang/IllegalStateException", name: "<init>", descriptor: "()V" },
    ];
    // synchronized int checkLock(int fail): if (fail != 0) throw new IllegalStateException(); return Thread.holdsLock(this) ? 1 : 0;
    const syncBytes = new Uint8Array([
        0x1b, 0x99, ...i16(11),       // iload_1; ifeq +11 (to offset 12)
        0xbb, ...u16(2), 0x59,        // new ISE; dup
        0xb7, ...u16(3), 0xbf,        // invokespecial <init>; athrow
        0x2a, 0xb8, ...u16(1), 0xac,  // aload_0; invokestatic Thread.holdsLock; ireturn
    ]);
    const syncCallerCp = [null, { tag: 10, owner: "test/SyncBox", name: "checkLock", descriptor: "(I)I" }];
    const syncCallerBytes = new Uint8Array([0x2a, 0x1b, 0xb6, ...u16(1), 0xac]);
    rt.defineClass({
        name: "test/SyncBox",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [
            {
                name: "checkLock",
                descriptor: "(I)I",
                accessFlags: 0x21, // public synchronized
                code: { maxStack: 4, maxLocals: 2, bytes: syncBytes, exceptionTable: [] },
            },
            {
                name: "callDirect",
                descriptor: "(Ltest/SyncBox;I)I",
                accessFlags: 9,
                code: { maxStack: 4, maxLocals: 2, bytes: syncCallerBytes, exceptionTable: [] },
            },
        ],
        cp: syncCp,
    }, true);
    // Separate caller class so invokevirtual uses compiled __direct path
    rt.defineClass({
        name: "test/SyncCaller",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [{
            name: "run",
            descriptor: "(Ltest/SyncBox;I)I",
            accessFlags: 9,
            code: { maxStack: 4, maxLocals: 2, bytes: syncCallerBytes, exceptionTable: [] },
        }],
        cp: syncCallerCp,
    }, true);

    const sb = rt.newInstance("test/SyncBox");
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [sb]), 0);
    assert.equal(rt.invokeStatic("test/SyncCaller", "run", "(Ltest/SyncBox;I)I", [sb, 0]), 1);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [sb]), 0);
    assert.throws(
        () => rt.invokeStatic("test/SyncCaller", "run", "(Ltest/SyncBox;I)I", [sb, 1]),
        err => err && err.__cls === "java/lang/IllegalStateException"
    );
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [sb]), 0);

    // Nested locks across two distinct monitors
    const lockA = {};
    const lockB = {};
    rt._monEnter(lockA);
    rt._monEnter(lockB);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockA]), 1);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockB]), 1);
    rt._monExit(lockA);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockA]), 0);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockB]), 1);
    rt._monEnter(lockB);
    rt._monExit(lockB);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockB]), 1);
    rt._monExit(lockB);
    assert.equal(rt.invokeStatic("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", [lockB]), 0);
});

test("auth hierarchy cache preserves live external guard updates and built-in User member rules", () => {
    let blockBase = false;
    const guard = {
        isProtectedMember(cls, mem) {
            return blockBase && cls === "test/AuthBase" && mem === "secret";
        },
        isProtectedClass() {
            return false;
        },
    };
    const { rt } = makeRuntime({ __webcraftAuthGuard: guard });

    rt.defineClass({
        name: "test/AuthBase",
        superName: "java/lang/Object",
        interfaces: [],
        accessFlags: 1,
        fields: [{ name: "secret", descriptor: "Ljava/lang/String;", accessFlags: 1 }],
        methods: [],
        cp: [],
    }, true);
    rt.defineClass({
        name: "test/AuthSub",
        superName: "test/AuthBase",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [],
        cp: [],
    }, true);

    const obj = rt.newInstance("test/AuthSub");
    obj.secret = "ok";
    const f = { __cls: "java/lang/reflect/Field", _owner: "test/AuthSub", _name: "secret", _descriptor: "Ljava/lang/String;", _accessFlags: 1 };
    const fGet = rt.nativeClasses.get("java/lang/reflect/Field").methods["get(Ljava/lang/Object;)Ljava/lang/Object;"];

    assert.equal(fGet.call(f, obj), "ok");
    blockBase = true;
    assert.throws(() => fGet.call(f, obj), err => err && err.__cls === "java/lang/SecurityException");
    blockBase = false;
    assert.equal(fGet.call(f, obj), "ok");

    // Built-in User protection remains enforced
    const userCls = "net/minecraft/client/User";
    const safeField = { __cls: "java/lang/reflect/Field", _owner: userCls, _name: "name", _descriptor: "Ljava/lang/String;", _accessFlags: 1 };
    const tokenField = { __cls: "java/lang/reflect/Field", _owner: userCls, _name: "accessToken", _descriptor: "Ljava/lang/String;", _accessFlags: 1 };
    const userObj = { __cls: userCls, name: "Steve", accessToken: "redacted" };
    assert.equal(fGet.call(safeField, userObj), "Steve");
    assert.throws(() => fGet.call(tokenField, userObj), err => err && err.__cls === "java/lang/SecurityException");
});
