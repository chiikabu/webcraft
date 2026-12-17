import assert from "node:assert/strict";
import fs from "node:fs";
import test from "node:test";
import vm from "node:vm";

const TRANSLATOR_SRC = fs.readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8",
);
const BRIDGE_SRC = fs.readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js", import.meta.url),
    "utf8",
);

function createRuntime(withBridge = true) {
    const ctx = vm.createContext({
        console,
        TextEncoder,
        TextDecoder,
        URL,
        URLSearchParams,
        performance,
        setTimeout,
        clearTimeout,
        atob,
        btoa,
        crypto: globalThis.crypto,
    });
    ctx.window = ctx.self = ctx;
    vm.runInContext(TRANSLATOR_SRC, ctx, { filename: "minecraft-web-jvm-translator.js" });
    if (withBridge) {
        vm.runInContext(BRIDGE_SRC, ctx, { filename: "minecraft-web-jvm-bridge.js" });
    }
    return ctx.EaglerJvmTranslator.getSharedRuntime();
}

/** Minimal JVM classfile builder supporting ConstantDynamic, InvokeDynamic, BootstrapMethods, NestHost, and exception tables. */
class MiniClassWriter {
    constructor(name, superName = "java/lang/Object", interfaces = [], accessFlags = 0x0021, major = 61) {
        this.name = name;
        this.superName = superName;
        this.interfaces = interfaces;
        this.accessFlags = accessFlags;
        this.major = major;
        this.cp = [null];
        this.cpKey = new Map();
        this.fields = [];
        this.methods = [];
        this.bsms = [];
        this.nestHost = null;
    }
    _add(key, bytes) {
        if (this.cpKey.has(key)) return this.cpKey.get(key);
        const idx = this.cp.length;
        this.cp.push(bytes);
        this.cpKey.set(key, idx);
        return idx;
    }
    u1(v) { return [v & 0xff]; }
    u2(v) { return [(v >> 8) & 0xff, v & 0xff]; }
    u4(v) { return [(v >>> 24) & 0xff, (v >>> 16) & 0xff, (v >>> 8) & 0xff, v & 0xff]; }
    utf8(s) {
        const b = Buffer.from(s, "utf8");
        return this._add("U:" + s, [1, ...this.u2(b.length), ...b]);
    }
    intVal(v) { return this._add("I:" + (v | 0), [3, ...this.u4(v | 0)]); }
    longVal(v) {
        const key = "J:" + v.toString();
        if (this.cpKey.has(key)) return this.cpKey.get(key);
        const idx = this.cp.length;
        const hi = Number((BigInt(v) >> 32n) & 0xffffffffn);
        const lo = Number(BigInt(v) & 0xffffffffn);
        this.cp.push([5, ...this.u4(hi), ...this.u4(lo)]);
        this.cp.push(null);
        this.cpKey.set(key, idx);
        return idx;
    }
    cls(name) { const u = this.utf8(name); return this._add("C:" + name, [7, ...this.u2(u)]); }
    str(s) { const u = this.utf8(s); return this._add("S:" + s, [8, ...this.u2(u)]); }
    nat(name, desc) {
        const n = this.utf8(name), d = this.utf8(desc);
        return this._add("N:" + name + ":" + desc, [12, ...this.u2(n), ...this.u2(d)]);
    }
    fieldref(owner, name, desc) {
        const c = this.cls(owner), nt = this.nat(name, desc);
        return this._add("F:" + owner + "." + name + ":" + desc, [9, ...this.u2(c), ...this.u2(nt)]);
    }
    methodref(owner, name, desc) {
        const c = this.cls(owner), nt = this.nat(name, desc);
        return this._add("M:" + owner + "." + name + desc, [10, ...this.u2(c), ...this.u2(nt)]);
    }
    ifaceMethodref(owner, name, desc) {
        const c = this.cls(owner), nt = this.nat(name, desc);
        return this._add("IM:" + owner + "." + name + desc, [11, ...this.u2(c), ...this.u2(nt)]);
    }
    mh(kind, refIdx) {
        return this._add("MH:" + kind + ":" + refIdx, [15, kind & 0xff, ...this.u2(refIdx)]);
    }
    mt(desc) {
        const u = this.utf8(desc);
        return this._add("MT:" + desc, [16, ...this.u2(u)]);
    }
    addBsm(mhIdx, args = []) {
        const idx = this.bsms.length;
        this.bsms.push({ mhIdx, args });
        return idx;
    }
    condy(bsmIdx, name, desc) {
        const nt = this.nat(name, desc);
        return this._add("CD:" + bsmIdx + ":" + name + ":" + desc, [17, ...this.u2(bsmIdx), ...this.u2(nt)]);
    }
    indy(bsmIdx, name, desc) {
        const nt = this.nat(name, desc);
        return this._add("ID:" + bsmIdx + ":" + name + ":" + desc, [18, ...this.u2(bsmIdx), ...this.u2(nt)]);
    }
    setNestHost(hostName) {
        this.nestHost = hostName;
    }
    addField(access, name, desc) {
        this.fields.push({ access, nameIdx: this.utf8(name), descIdx: this.utf8(desc) });
    }
    addMethod(access, name, desc, codeBytes, maxStack = 6, maxLocals = 6, exTable = []) {
        const codeAttrName = this.utf8("Code");
        this.methods.push({
            access,
            nameIdx: this.utf8(name),
            descIdx: this.utf8(desc),
            codeAttrName,
            codeBytes,
            maxStack,
            maxLocals,
            exTable,
        });
    }
    build() {
        const thisIdx = this.cls(this.name);
        const superIdx = this.cls(this.superName);
        const ifaceIdxs = this.interfaces.map(i => this.cls(i));
        const bsmAttrName = this.bsms.length > 0 ? this.utf8("BootstrapMethods") : 0;
        const nestAttrName = this.nestHost ? this.utf8("NestHost") : 0;
        const nestHostIdx = this.nestHost ? this.cls(this.nestHost) : 0;

        const out = [];
        out.push(0xca, 0xfe, 0xba, 0xbe, ...this.u2(0), ...this.u2(this.major));
        out.push(...this.u2(this.cp.length));
        for (let i = 1; i < this.cp.length; i++) {
            if (this.cp[i]) out.push(...this.cp[i]);
        }
        out.push(...this.u2(this.accessFlags), ...this.u2(thisIdx), ...this.u2(superIdx));
        out.push(...this.u2(ifaceIdxs.length));
        for (const ii of ifaceIdxs) out.push(...this.u2(ii));

        out.push(...this.u2(this.fields.length));
        for (const f of this.fields) {
            out.push(...this.u2(f.access), ...this.u2(f.nameIdx), ...this.u2(f.descIdx), ...this.u2(0));
        }

        out.push(...this.u2(this.methods.length));
        for (const m of this.methods) {
            const exBytes = [];
            for (const e of m.exTable) {
                exBytes.push(...this.u2(e.startPc), ...this.u2(e.endPc), ...this.u2(e.handlerPc), ...this.u2(e.catchIdx));
            }
            const codeLen = 2 + 2 + 4 + m.codeBytes.length + 2 + exBytes.length + 2;
            out.push(...this.u2(m.access), ...this.u2(m.nameIdx), ...this.u2(m.descIdx), ...this.u2(1));
            out.push(...this.u2(m.codeAttrName), ...this.u4(codeLen));
            out.push(...this.u2(m.maxStack), ...this.u2(m.maxLocals), ...this.u4(m.codeBytes.length));
            out.push(...m.codeBytes, ...this.u2(m.exTable.length), ...exBytes, ...this.u2(0));
        }

        const attrs = [];
        if (this.bsms.length > 0) {
            const body = [...this.u2(this.bsms.length)];
            for (const b of this.bsms) {
                body.push(...this.u2(b.mhIdx), ...this.u2(b.args.length));
                for (const a of b.args) body.push(...this.u2(a));
            }
            attrs.push([...this.u2(bsmAttrName), ...this.u4(body.length), ...body]);
        }
        if (this.nestHost) {
            attrs.push([...this.u2(nestAttrName), ...this.u4(2), ...this.u2(nestHostIdx)]);
        }
        out.push(...this.u2(attrs.length));
        for (const a of attrs) out.push(...a);
        return Int8Array.from(out.map(x => (x > 127 ? x - 256 : x)));
    }
}

function buildContainerClass(name) {
    const cw = new MiniClassWriter(name);
    cw.addField(0x0001, "owner", "Ljava/lang/Object;");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const ownerField = cw.fieldref(name, "owner", "Ljava/lang/Object;");
    cw.addMethod(0x0001, "<init>", "(Ljava/lang/Object;)V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff,
        0x2a, 0x2b, 0xb5, (ownerField >> 8) & 0xff, ownerField & 0xff,
        0xb1,
    ], 4, 2);
    return cw.build();
}

function buildHiddenFactoryTemplate(templateName, { nestHost = null } = {}) {
    const cw = new MiniClassWriter(templateName);
    if (nestHost) cw.setNestHost(nestHost);
    cw.addField(0x000a, "cached", "[Ljava/lang/Object;");
    // Unrelated class whose descriptor contains `L${templateName};` as a suffix must NOT be rewritten.
    cw.addField(0x0001, "otherField", `Lother/L${templateName};`);
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const cachedRef = cw.fieldref(templateName, "cached", "[Ljava/lang/Object;");
    const arrCloneRef = cw.methodref(`[L${templateName};`, "clone", "()Ljava/lang/Object;");
    const thisCls = cw.cls(templateName);
    const cdBsmRef = cw.methodref(
        "java/lang/invoke/MethodHandles",
        "classData",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",
    );
    const cdBsm = cw.addBsm(cw.mh(6, cdBsmRef), []);
    const cdIdx = cw.condy(cdBsm, "_", "[Ljava/lang/Object;");
    const mhCls = cw.cls("java/lang/invoke/MethodHandle");
    const strCls = cw.cls("java/lang/String");
    const invokeExactRef = cw.methodref("java/lang/invoke/MethodHandle", "invokeExact", "(Ljava/lang/Object;)Ljava/lang/Object;");

    cw.addMethod(0x0008, "<clinit>", "()V", [
        0x13, (cdIdx >> 8) & 0xff, cdIdx & 0xff,
        0xb3, (cachedRef >> 8) & 0xff, cachedRef & 0xff,
        0xb1,
    ], 2, 0);

    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);

    cw.addMethod(0x0001, "create", "(Ljava/lang/Object;)Ljava/lang/Object;", [
        0xb2, (cachedRef >> 8) & 0xff, cachedRef & 0xff,
        0x03,
        0x32,
        0xc0, (mhCls >> 8) & 0xff, mhCls & 0xff,
        0x2b,
        0xb6, (invokeExactRef >> 8) & 0xff, invokeExactRef & 0xff,
        0xb0,
    ], 4, 2);

    cw.addMethod(0x0001, "tag", "()Ljava/lang/String;", [
        0xb2, (cachedRef >> 8) & 0xff, cachedRef & 0xff,
        0x04,
        0x32,
        0xc0, (strCls >> 8) & 0xff, strCls & 0xff,
        0xb0,
    ], 4, 1);

    // Clone an array of self to verify array-valued member owners `[Lorig;` are rewritten cleanly.
    cw.addMethod(0x0009, "cloneSelfArray", "()Ljava/lang/Object;", [
        0x04, // iconst_1
        0xbd, (thisCls >> 8) & 0xff, thisCls & 0xff, // anewarray self
        0xb6, (arrCloneRef >> 8) & 0xff, arrCloneRef & 0xff, // invokevirtual [Lself;.clone()Object
        0xb0,
    ], 4, 0);

    return cw.build();
}

function buildClassDataAtTemplate(templateName, index) {
    const cw = new MiniClassWriter(templateName);
    const cdAtRef = cw.methodref(
        "java/lang/invoke/MethodHandles",
        "classDataAt",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
    );
    const bsm = cw.addBsm(cw.mh(6, cdAtRef), [cw.intVal(index)]);
    const cdIdx = cw.condy(bsm, "_", "Ljava/lang/String;");
    cw.addMethod(0x0009, "readSlot", "()Ljava/lang/String;", [
        0x13, (cdIdx >> 8) & 0xff, cdIdx & 0xff,
        0xb0,
    ], 2, 0);
    return cw.build();
}

function buildIndyHiddenTemplate(templateName) {
    const cw = new MiniClassWriter(templateName);
    const bsmRef = cw.methodref(
        "test/IndyBsmHelper",
        "bootstrap",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
    );
    const bsm = cw.addBsm(cw.mh(6, bsmRef), []);
    const indyIdx = cw.indy(bsm, "fetch", "()Ljava/lang/String;");
    cw.addMethod(0x0009, "readViaIndy", "()Ljava/lang/String;", [
        0xba, (indyIdx >> 8) & 0xff, indyIdx & 0xff, 0x00, 0x00,
        0xb0,
    ], 2, 0);
    return cw.build();
}

function buildSleepingLoopRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "stop", "Z");
    cw.addField(0x0001, "ticks", "I");
    cw.addField(0x0001, "interrupted", "Z");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const stopRef = cw.fieldref(name, "stop", "Z");
    const ticksRef = cw.fieldref(name, "ticks", "I");
    const intrRef = cw.fieldref(name, "interrupted", "Z");
    const sleepRef = cw.methodref("java/lang/Thread", "sleep", "(J)V");
    const sixLong = cw.longVal(6n);
    const ieCls = cw.cls("java/lang/InterruptedException");

    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);

    // while (!stop) { ticks++; try { Thread.sleep(6L); } catch (InterruptedException e) { interrupted = true; return; } }
    // pc 0:  aload_0 (1)
    // pc 1:  getfield stop (3)
    // pc 4:  ifne +22 -> pc 26 (3)
    // pc 7:  aload_0 (1)
    // pc 8:  dup (1)
    // pc 9:  getfield ticks (3)
    // pc 12: iconst_1 (1)
    // pc 13: iadd (1)
    // pc 14: putfield ticks (3)
    // pc 17: ldc2_w 6L (3)
    // pc 20: invokestatic Thread.sleep(J)V (3)
    // pc 23: goto -23 -> pc 0 (3)
    // pc 26: return (1)
    // pc 27: astore_1 (1) [handler for InterruptedException on [17, 23)]
    // pc 28: aload_0 (1)
    // pc 29: iconst_1 (1)
    // pc 30: putfield interrupted (3)
    // pc 33: return (1)
    cw.addMethod(0x0001, "run", "()V", [
        0x2a,
        0xb4, (stopRef >> 8) & 0xff, stopRef & 0xff,
        0x9a, 0x00, 22,
        0x2a, 0x59,
        0xb4, (ticksRef >> 8) & 0xff, ticksRef & 0xff,
        0x04, 0x60,
        0xb5, (ticksRef >> 8) & 0xff, ticksRef & 0xff,
        0x14, (sixLong >> 8) & 0xff, sixLong & 0xff,
        0xb8, (sleepRef >> 8) & 0xff, sleepRef & 0xff,
        0xa7, 0xff, 0xe9,
        0xb1,
        0x4c,
        0x2a, 0x04,
        0xb5, (intrRef >> 8) & 0xff, intrRef & 0xff,
        0xb1,
    ], 4, 2, [{ startPc: 17, endPc: 23, handlerPc: 27, catchIdx: ieCls }]);
    return cw.build();
}

function buildReentrantShutdownRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "exec", "Ljava/util/concurrent/ExecutorService;");
    cw.addField(0x0001, "interrupted", "Z");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const execRef = cw.fieldref(name, "exec", "Ljava/util/concurrent/ExecutorService;");
    const intrRef = cw.fieldref(name, "interrupted", "Z");
    const shutdownNowRef = cw.ifaceMethodref("java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;");
    const sleepRef = cw.methodref("java/lang/Thread", "sleep", "(J)V");
    const sixLong = cw.longVal(6n);
    const ieCls = cw.cls("java/lang/InterruptedException");

    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);

    // exec.shutdownNow(); try { Thread.sleep(6L); } catch (InterruptedException e) { interrupted = true; }
    // pc 0:  aload_0 (1)
    // pc 1:  getfield exec (3)
    // pc 4:  invokeinterface shutdownNow (5)
    // pc 9:  pop (1)
    // pc 10: ldc2_w 6L (3)
    // pc 13: invokestatic Thread.sleep (3)
    // pc 16: return (1)
    // pc 17: astore_1 (1)
    // pc 18: aload_0 (1)
    // pc 19: iconst_1 (1)
    // pc 20: putfield interrupted (3)
    // pc 23: return (1)
    cw.addMethod(0x0001, "run", "()V", [
        0x2a,
        0xb4, (execRef >> 8) & 0xff, execRef & 0xff,
        0xb9, (shutdownNowRef >> 8) & 0xff, shutdownNowRef & 0xff, 0x01, 0x00,
        0x57,
        0x14, (sixLong >> 8) & 0xff, sixLong & 0xff,
        0xb8, (sleepRef >> 8) & 0xff, sleepRef & 0xff,
        0xb1,
        0x4c,
        0x2a, 0x04,
        0xb5, (intrRef >> 8) & 0xff, intrRef & 0xff,
        0xb1,
    ], 4, 2, [{ startPc: 10, endPc: 16, handlerPc: 17, catchIdx: ieCls }]);
    return cw.build();
}

function buildShortRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "ran", "I");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const ranRef = cw.fieldref(name, "ran", "I");
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    cw.addMethod(0x0001, "run", "()V", [
        0x2a, 0x59,
        0xb4, (ranRef >> 8) & 0xff, ranRef & 0xff,
        0x04, 0x60,
        0xb5, (ranRef >> 8) & 0xff, ranRef & 0xff,
        0xb1,
    ], 4, 1);
    return cw.build();
}

function buildThrowingRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const exCls = cw.cls("java/lang/IllegalStateException");
    const exInit = cw.methodref("java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V");
    const msg = cw.str("boom-from-pool");
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    cw.addMethod(0x0001, "run", "()V", [
        0xbb, (exCls >> 8) & 0xff, exCls & 0xff,
        0x59,
        0x13, (msg >> 8) & 0xff, msg & 0xff,
        0xb7, (exInit >> 8) & 0xff, exInit & 0xff,
        0xbf,
    ], 4, 1);
    return cw.build();
}

function buildCtorRefHarness(name, targetName) {
    const tcw = new MiniClassWriter(targetName);
    tcw.addField(0x0009, "constructed", "I");
    const objInit = tcw.methodref("java/lang/Object", "<init>", "()V");
    const countRef = tcw.fieldref(targetName, "constructed", "I");
    tcw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff,
        0xb2, (countRef >> 8) & 0xff, countRef & 0xff,
        0x04, 0x60,
        0xb3, (countRef >> 8) & 0xff, countRef & 0xff,
        0xb1,
    ], 4, 1);

    const hcw = new MiniClassWriter(name);
    const lmfRef = hcw.methodref(
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
    );
    const targetCtorRef = hcw.methodref(targetName, "<init>", "()V");
    const voidMt = hcw.mt("()V");
    // REF_newInvokeSpecial (kind 8)
    const bsm = hcw.addBsm(hcw.mh(6, lmfRef), [voidMt, hcw.mh(8, targetCtorRef), voidMt]);
    const indyIdx = hcw.indy(bsm, "run", "()Ljava/lang/Runnable;");
    hcw.addMethod(0x0009, "makeCtorRunnable", "()Ljava/lang/Runnable;", [
        0xba, (indyIdx >> 8) & 0xff, indyIdx & 0xff, 0x00, 0x00,
        0xb0,
    ], 2, 0);
    return [tcw.build(), hcw.build()];
}

function buildFutureTaskSubclass(name) {
    const cw = new MiniClassWriter(name, "java/util/concurrent/FutureTask");
    cw.addField(0x0001, "entries", "I");
    const ftInit = cw.methodref("java/util/concurrent/FutureTask", "<init>", "(Ljava/lang/Runnable;Ljava/lang/Object;)V");
    const superRun = cw.methodref("java/util/concurrent/FutureTask", "run", "()V");
    const entriesRef = cw.fieldref(name, "entries", "I");
    const sleepRef = cw.methodref("java/lang/Thread", "sleep", "(J)V");
    const sixLong = cw.longVal(6n);
    cw.addMethod(0x0001, "<init>", "(Ljava/lang/Runnable;Ljava/lang/Object;)V", [
        0x2a, 0x2b, 0x2c, 0xb7, (ftInit >> 8) & 0xff, ftInit & 0xff, 0xb1,
    ], 4, 3);
    // entries++; Thread.sleep(6L); super.run();
    cw.addMethod(0x0001, "run", "()V", [
        0x2a, 0x59,
        0xb4, (entriesRef >> 8) & 0xff, entriesRef & 0xff,
        0x04, 0x60,
        0xb5, (entriesRef >> 8) & 0xff, entriesRef & 0xff,
        0x14, (sixLong >> 8) & 0xff, sixLong & 0xff,
        0xb8, (sleepRef >> 8) & 0xff, sleepRef & 0xff,
        0x2a,
        0xb7, (superRun >> 8) & 0xff, superRun & 0xff,
        0xb1,
    ], 4, 1);
    return cw.build();
}

function buildQueueTakerRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "queue", "Ljava/util/concurrent/LinkedBlockingQueue;");
    cw.addField(0x0001, "interrupted", "Z");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const qRef = cw.fieldref(name, "queue", "Ljava/util/concurrent/LinkedBlockingQueue;");
    const intrRef = cw.fieldref(name, "interrupted", "Z");
    const takeRef = cw.methodref("java/util/concurrent/LinkedBlockingQueue", "take", "()Ljava/lang/Object;");
    const ieCls = cw.cls("java/lang/InterruptedException");
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    // try { queue.take(); } catch (InterruptedException e) { interrupted = true; }
    // pc 0: aload_0 (1)
    // pc 1: getfield queue (3)
    // pc 4: invokevirtual take (3)
    // pc 7: pop (1)
    // pc 8: return (1)
    // pc 9: astore_1 (1)
    // pc 10: aload_0 (1)
    // pc 11: iconst_1 (1)
    // pc 12: putfield interrupted (3)
    // pc 15: return (1)
    cw.addMethod(0x0001, "run", "()V", [
        0x2a,
        0xb4, (qRef >> 8) & 0xff, qRef & 0xff,
        0xb6, (takeRef >> 8) & 0xff, takeRef & 0xff,
        0x57,
        0xb1,
        0x4c,
        0x2a, 0x04,
        0xb5, (intrRef >> 8) & 0xff, intrRef & 0xff,
        0xb1,
    ], 3, 2, [{ startPc: 0, endPc: 8, handlerPc: 9, catchIdx: ieCls }]);
    return cw.build();
}

function buildValueReturningRefClass(name) {
    const cw = new MiniClassWriter(name);
    cw.addField(0x0009, "ran", "I");
    const ranRef = cw.fieldref(name, "ran", "I");
    const sleepRef = cw.methodref("java/lang/Thread", "sleep", "(J)V");
    const sixLong = cw.longVal(6n);
    const lmfRef = cw.methodref(
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
    );
    const implRef = cw.methodref(name, "sleepAndReturnInt", "()I");
    const voidMt = cw.mt("()V");
    const bsm = cw.addBsm(cw.mh(6, lmfRef), [voidMt, cw.mh(6, implRef), voidMt]);
    const indyIdx = cw.indy(bsm, "run", "()Ljava/lang/Runnable;");
    // static int sleepAndReturnInt() { Thread.sleep(6L); ran++; return 42; }
    cw.addMethod(0x0009, "sleepAndReturnInt", "()I", [
        0x14, (sixLong >> 8) & 0xff, sixLong & 0xff,
        0xb8, (sleepRef >> 8) & 0xff, sleepRef & 0xff,
        0xb2, (ranRef >> 8) & 0xff, ranRef & 0xff,
        0x04, 0x60,
        0xb3, (ranRef >> 8) & 0xff, ranRef & 0xff,
        0x10, 42,
        0xac,
    ], 4, 0);
    cw.addMethod(0x0009, "makeValueRunnable", "()Ljava/lang/Runnable;", [
        0xba, (indyIdx >> 8) & 0xff, indyIdx & 0xff, 0x00, 0x00,
        0xb0,
    ], 2, 0);
    return cw.build();
}

function buildClinitTemplate(name, shouldThrow) {
    const cw = new MiniClassWriter(name);
    cw.addField(0x0009, "clinitRan", "I");
    const flagRef = cw.fieldref(name, "clinitRan", "I");
    if (!shouldThrow) {
        cw.addMethod(0x0008, "<clinit>", "()V", [
            0x04,
            0xb3, (flagRef >> 8) & 0xff, flagRef & 0xff,
            0xb1,
        ], 2, 0);
    } else {
        const exCls = cw.cls("java/lang/IllegalStateException");
        const exInit = cw.methodref("java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V");
        const msg = cw.str("clinit-boom");
        cw.addMethod(0x0008, "<clinit>", "()V", [
            0xbb, (exCls >> 8) & 0xff, exCls & 0xff,
            0x59,
            0x13, (msg >> 8) & 0xff, msg & 0xff,
            0xb7, (exInit >> 8) & 0xff, exInit & 0xff,
            0xbf,
        ], 4, 0);
    }
    return cw.build();
}

function buildExternalSigPair(helperName, tplName) {
    const hcw = new MiniClassWriter(helperName);
    hcw.addField(0x0009, "called", "I");
    const calledRef = hcw.fieldref(helperName, "called", "I");
    hcw.addMethod(0x0009, "accept", `(L${tplName};)V`, [
        0xb2, (calledRef >> 8) & 0xff, calledRef & 0xff,
        0x04, 0x60,
        0xb3, (calledRef >> 8) & 0xff, calledRef & 0xff,
        0xb1,
    ], 2, 1);

    const tcw = new MiniClassWriter(tplName);
    const acceptRef = tcw.methodref(helperName, "accept", `(L${tplName};)V`);
    tcw.addMethod(0x0009, "callExternal", "()V", [
        0x01,
        0xb8, (acceptRef >> 8) & 0xff, acceptRef & 0xff,
        0xb1,
    ], 2, 0);
    return [hcw.build(), tcw.build()];
}

function buildResubmitRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "exec", "Ljava/util/concurrent/Executor;");
    cw.addField(0x0001, "runs", "I");
    cw.addField(0x0001, "limit", "I");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const execRef = cw.fieldref(name, "exec", "Ljava/util/concurrent/Executor;");
    const runsRef = cw.fieldref(name, "runs", "I");
    const limitRef = cw.fieldref(name, "limit", "I");
    const execMethod = cw.ifaceMethodref("java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V");
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    // runs++; if (runs < limit) exec.execute(this);
    // pc 0:  aload_0 (1)
    // pc 1:  dup (1)
    // pc 2:  getfield runs (3)
    // pc 5:  iconst_1 (1)
    // pc 6:  iadd (1)
    // pc 7:  putfield runs (3)
    // pc 10: aload_0 (1)
    // pc 11: getfield runs (3)
    // pc 14: aload_0 (1)
    // pc 15: getfield limit (3)
    // pc 18: if_icmpge +12 -> pc 30 (3)
    // pc 21: aload_0 (1)
    // pc 22: getfield exec (3)
    // pc 25: aload_0 (1)
    // pc 26: invokeinterface execute (5) -> next pc 31! Wait: 18 + 13 = 31!
    cw.addMethod(0x0001, "run", "()V", [
        0x2a, 0x59,
        0xb4, (runsRef >> 8) & 0xff, runsRef & 0xff,
        0x04, 0x60,
        0xb5, (runsRef >> 8) & 0xff, runsRef & 0xff,
        0x2a,
        0xb4, (runsRef >> 8) & 0xff, runsRef & 0xff,
        0x2a,
        0xb4, (limitRef >> 8) & 0xff, limitRef & 0xff,
        0xa2, 0x00, 13,
        0x2a,
        0xb4, (execRef >> 8) & 0xff, execRef & 0xff,
        0x2a,
        0xb9, (execMethod >> 8) & 0xff, execMethod & 0xff, 0x02, 0x00,
        0xb1,
    ], 4, 1);
    return cw.build();
}

function buildNestedLongSupplierRunnable(name) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "result", "J");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const resRef = cw.fieldref(name, "result", "J");
    const intFnRef = cw.methodref(name, "fortyTwo", "()I");
    const lmfRef = cw.methodref(
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
    );
    const getAsLongRef = cw.ifaceMethodref("java/util/function/LongSupplier", "getAsLong", "()J");
    const longMt = cw.mt("()J");
    const bsm = cw.addBsm(cw.mh(6, lmfRef), [longMt, cw.mh(6, intFnRef), longMt]);
    const indyIdx = cw.indy(bsm, "getAsLong", "()Ljava/util/function/LongSupplier;");
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    cw.addMethod(0x0009, "fortyTwo", "()I", [0x10, 42, 0xac], 1, 0);
    // LongSupplier s = this::fortyTwo; result = s.getAsLong() + 1L;
    cw.addMethod(0x0001, "run", "()V", [
        0x2a,
        0xba, (indyIdx >> 8) & 0xff, indyIdx & 0xff, 0x00, 0x00,
        0xb9, (getAsLongRef >> 8) & 0xff, getAsLongRef & 0xff, 0x01, 0x00,
        0x0a,
        0x61,
        0xb5, (resRef >> 8) & 0xff, resRef & 0xff,
        0xb1,
    ], 5, 1);
    return cw.build();
}

function buildTimedSleepRunnable(name, sleepMs) {
    const cw = new MiniClassWriter(name, "java/lang/Object", ["java/lang/Runnable"]);
    cw.addField(0x0001, "done", "Z");
    const objInit = cw.methodref("java/lang/Object", "<init>", "()V");
    const doneRef = cw.fieldref(name, "done", "Z");
    const sleepRef = cw.methodref("java/lang/Thread", "sleep", "(J)V");
    const durLong = cw.longVal(BigInt(sleepMs));
    cw.addMethod(0x0001, "<init>", "()V", [
        0x2a, 0xb7, (objInit >> 8) & 0xff, objInit & 0xff, 0xb1,
    ], 2, 1);
    cw.addMethod(0x0001, "run", "()V", [
        0x14, (durLong >> 8) & 0xff, durLong & 0xff,
        0xb8, (sleepRef >> 8) & 0xff, sleepRef & 0xff,
        0x2a, 0x04,
        0xb5, (doneRef >> 8) & 0xff, doneRef & 0xff,
        0xb1,
    ], 4, 1);
    return cw.build();
}

test("defineHiddenClassWithClassData isolates self-references, rewrites array owners, preserves unrelated descriptors, and delivers Condy/Indy classData", () => {
    const rt = createRuntime(true);
    const lookup = rt.invokeStatic("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", []);

    const clsA = rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildContainerClass("test/DummyContainerA")]);
    const clsB = rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildContainerClass("test/DummyContainerB")]);

    const objCls = rt.getClassObject("java/lang/Object");
    const voidCls = rt.getStatic("java/lang/Void", "TYPE", "Ljava/lang/Class;");
    const ctorMt = rt.invokeStatic(
        "java/lang/invoke/MethodType",
        "methodType",
        "(Ljava/lang/Class;Ljava/lang/Class;)Ljava/lang/invoke/MethodType;",
        [voidCls, objCls],
    );
    const erasedMt = rt.invokeStatic(
        "java/lang/invoke/MethodType",
        "methodType",
        "(Ljava/lang/Class;Ljava/lang/Class;)Ljava/lang/invoke/MethodType;",
        [objCls, objCls],
    );
    const mhA = rt.invokeVirtual(
        rt.invokeVirtual(lookup, "findConstructor", "(Ljava/lang/Class;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", [clsA, ctorMt]),
        "asType",
        "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
        [erasedMt],
    );
    const mhB = rt.invokeVirtual(
        rt.invokeVirtual(lookup, "findConstructor", "(Ljava/lang/Class;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", [clsB, ctorMt]),
        "asType",
        "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
        [erasedMt],
    );

    // Template carries an inherited NestHost attribute that must be stripped without NESTMATE.
    const origHost = rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [new MiniClassWriter("test/TemplateNestHost").build()]);
    const templateBytes = buildHiddenFactoryTemplate("test/CcaFactoryTemplate", { nestHost: "test/TemplateNestHost" });
    const strongOpt = rt.getStatic("java/lang/invoke/MethodHandles$Lookup$ClassOption", "STRONG", "Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;");

    const lkA = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [templateBytes, [mhA, "alpha"], 1, [strongOpt]],
    );
    const lkB = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [templateBytes, [mhB, "beta"], 1, [strongOpt]],
    );

    const hiddenClsA = rt.invokeVirtual(lkA, "lookupClass", "()Ljava/lang/Class;", []);
    const hiddenClsB = rt.invokeVirtual(lkB, "lookupClass", "()Ljava/lang/Class;", []);
    assert.notEqual(hiddenClsA._internalName, hiddenClsB._internalName);
    assert.equal(rt.invokeVirtual(hiddenClsA, "isHidden", "()Z", []), 1);
    assert.equal(rt.invokeVirtual(clsA, "isHidden", "()Z", []), 0);

    // Without NESTMATE, inherited NestHost is stripped and hidden class is its own nest host.
    assert.equal(rt.invokeVirtual(hiddenClsA, "isNestmateOf", "(Ljava/lang/Class;)Z", [origHost]), 0);
    assert.equal(rt.invokeVirtual(hiddenClsA, "getNestHost", "()Ljava/lang/Class;", [])._internalName, hiddenClsA._internalName);

    // Unrelated descriptor `Lother/Ltest/CcaFactoryTemplate;` is NOT corrupted, while array owner `[Ltest/CcaFactoryTemplate;` IS rewritten.
    const defA = rt.getDefinedClass(hiddenClsA._internalName);
    const otherField = defA.parsed.fields.find(f => f.name === "otherField");
    assert.equal(otherField.descriptor, "Lother/Ltest/CcaFactoryTemplate;");
    const clonedArr = rt.invokeStatic(hiddenClsA._internalName, "cloneSelfArray", "()Ljava/lang/Object;", []);
    assert.equal(clonedArr.__cls, `[L${hiddenClsA._internalName};`);

    const facA = rt.newInstance(hiddenClsA._internalName);
    rt.invokeSpecial(facA, hiddenClsA._internalName, "<init>", "()V", []);
    const facB = rt.newInstance(hiddenClsB._internalName);
    rt.invokeSpecial(facB, hiddenClsB._internalName, "<init>", "()V", []);

    assert.equal(rt.invokeVirtual(facA, "tag", "()Ljava/lang/String;", []), "alpha");
    assert.equal(rt.invokeVirtual(facB, "tag", "()Ljava/lang/String;", []), "beta");
    const instA = rt.invokeVirtual(facA, "create", "(Ljava/lang/Object;)Ljava/lang/Object;", ["player1"]);
    const instB = rt.invokeVirtual(facB, "create", "(Ljava/lang/Object;)Ljava/lang/Object;", ["player2"]);
    assert.equal(instA.__cls, "test/DummyContainerA");
    assert.equal(rt.getField(instA, "test/DummyContainerA", "owner", "Ljava/lang/Object;"), "player1");
    assert.equal(instB.__cls, "test/DummyContainerB");
    assert.equal(rt.getField(instB, "test/DummyContainerB", "owner", "Ljava/lang/Object;"), "player2");

    // Lookup boundary isolation: Lookup.in(other), privateLookupIn(same), publicLookup(), invalid bytes, invalid name, incompatible type.
    const movedLookup = rt.invokeVirtual(lkA, "in", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandles$Lookup;", [hiddenClsB]);
    assert.equal(rt.invokeVirtual(movedLookup, "lookupModes", "()I", []) & 0x40, 0);
    assert.throws(
        () => rt.invokeStatic("java/lang/invoke/MethodHandles", "classData", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", [movedLookup, "_", objCls]),
        e => e && e.__cls === "java/lang/IllegalAccessException",
    );
    // Malformed class bytes must throw ClassFormatError and never grant ORIGINAL access on existing lookupClass.
    assert.throws(
        () => rt.invokeVirtual(
            movedLookup,
            "defineHiddenClassWithClassData",
            "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
            [new Int8Array(0), "hijack", 0, [strongOpt]],
        ),
        e => e && e.__cls === "java/lang/ClassFormatError",
    );
    assert.throws(
        () => rt.invokeVirtual(
            movedLookup,
            "defineHiddenClassWithClassData",
            "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
            [null, "hijack", 0, [strongOpt]],
        ),
        e => e && e.__cls === "java/lang/NullPointerException",
    );
    // privateLookupIn drops ORIGINAL access even when target == caller.lookupClass().
    const privSame = rt.invokeStatic(
        "java/lang/invoke/MethodHandles",
        "privateLookupIn",
        "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [hiddenClsA, lkA],
    );
    assert.equal(rt.invokeVirtual(privSame, "lookupModes", "()I", []) & 0x40, 0);
    assert.throws(
        () => rt.invokeStatic("java/lang/invoke/MethodHandles", "classData", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", [privSame, "_", objCls]),
        e => e && e.__cls === "java/lang/IllegalAccessException",
    );
    const pubLookup = rt.invokeStatic("java/lang/invoke/MethodHandles", "publicLookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", []);
    assert.equal(rt.invokeVirtual(pubLookup, "lookupModes", "()I", []) & 0x40, 0);
    assert.throws(
        () => rt.invokeStatic("java/lang/invoke/MethodHandles", "classData", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", [pubLookup, "_", objCls]),
        e => e && e.__cls === "java/lang/IllegalAccessException",
    );
    assert.throws(
        () => rt.invokeStatic("java/lang/invoke/MethodHandles", "classData", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", [lkA, "not_default", objCls]),
        e => e && e.__cls === "java/lang/IllegalArgumentException",
    );
    assert.throws(
        () => rt.invokeStatic("java/lang/invoke/MethodHandles", "classData", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", [lkA, "_", rt.getClassObject("java/lang/String")]),
        e => e && e.__cls === "java/lang/ClassCastException",
    );

    // Widening primitive conversion boxes to the requested primitive wrapper type, and classData/classDataAt run <clinit> when initialize=false.
    const intVal = rt.invokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", [42]);
    const longType = rt.getStatic("java/lang/Long", "TYPE", "Ljava/lang/Class;");
    const doubleType = rt.getStatic("java/lang/Double", "TYPE", "Ljava/lang/Class;");
    const clinitLk = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [buildClinitTemplate("test/ClinitFlagTpl", false), intVal, 0, [strongOpt]],
    );
    const clinitCls = rt.invokeVirtual(clinitLk, "lookupClass", "()Ljava/lang/Class;", []);
    assert.equal(rt.getDefinedClass(clinitCls._internalName).initState, 0);
    const widenedLong = rt.invokeStatic(
        "java/lang/invoke/MethodHandles",
        "classData",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",
        [clinitLk, "_", longType],
    );
    assert.equal(rt.getDefinedClass(clinitCls._internalName).initState, 2);
    assert.equal(rt.getStatic(clinitCls._internalName, "clinitRan", "I"), 1);
    assert.equal(widenedLong.__cls, "java/lang/Long");
    assert.equal(rt.invokeVirtual(widenedLong, "longValue", "()J", []), 42n);

    const clinitList = rt.newInstance("java/util/ArrayList");
    rt.invokeSpecial(clinitList, "java/util/ArrayList", "<init>", "()V", []);
    rt.invokeVirtual(clinitList, "add", "(Ljava/lang/Object;)Z", [intVal]);
    const clinitAtLk = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [buildClinitTemplate("test/ClinitAtTpl", false), clinitList, 0, [strongOpt]],
    );
    const clinitAtCls = rt.invokeVirtual(clinitAtLk, "lookupClass", "()Ljava/lang/Class;", []);
    assert.equal(rt.getDefinedClass(clinitAtCls._internalName).initState, 0);
    const widenedDouble = rt.invokeStatic(
        "java/lang/invoke/MethodHandles",
        "classDataAt",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
        [clinitAtLk, "_", doubleType, 0],
    );
    assert.equal(rt.getDefinedClass(clinitAtCls._internalName).initState, 2);
    assert.equal(widenedDouble.__cls, "java/lang/Double");
    assert.equal(rt.invokeVirtual(widenedDouble, "doubleValue", "()D", []), 42);

    const failClinitLk = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [buildClinitTemplate("test/ClinitFailTpl", true), clinitList, 0, [strongOpt]],
    );
    assert.throws(
        () => rt.invokeStatic(
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            [failClinitLk, "_", objCls, 0],
        ),
        e => e && e.__cls === "java/lang/ExceptionInInitializerError",
    );

    // Custom invokedynamic BSM receives hidden class lookup with its classData.
    rt.registerNativeClass("test/IndyBsmHelper", {
        staticMethods: {
            "bootstrap(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;"(lk) {
                const cd = rt.invokeStatic(
                    "java/lang/invoke/MethodHandles",
                    "classData",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",
                    [lk, "_", rt.getClassObject("java/lang/String")],
                );
                const mh = rt.invokeStatic(
                    "java/lang/invoke/MethodHandles",
                    "constant",
                    "(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;",
                    [rt.getClassObject("java/lang/String"), cd],
                );
                return { __cls: "java/lang/invoke/ConstantCallSite", _target: mh };
            },
        },
    });
    const indyTpl = buildIndyHiddenTemplate("test/IndyTpl");
    const indyLk = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [indyTpl, "from-indy-cd", 0, [strongOpt]],
    );
    const indyCls = rt.invokeVirtual(indyLk, "lookupClass", "()Ljava/lang/Class;", []);
    assert.equal(rt.invokeStatic(indyCls._internalName, "readViaIndy", "()Ljava/lang/String;", []), "from-indy-cd");

    // External member descriptors referencing template class name are NOT rewritten to the hidden class name.
    const [extHelperBytes, extTplBytes] = buildExternalSigPair("test/ExtSigHelper", "test/ExtSigTpl");
    rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [extHelperBytes]);
    const extLk = rt.invokeVirtual(
        lookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [extTplBytes, null, 0, [strongOpt]],
    );
    const extCls = rt.invokeVirtual(extLk, "lookupClass", "()Ljava/lang/Class;", []);
    rt.invokeStatic(extCls._internalName, "callExternal", "()V", []);
    assert.equal(rt.getStatic("test/ExtSigHelper", "called", "I"), 1);

    // Public lookup (even after .in(Host)) lacks full privilege access and cannot define a hidden class/nestmate.
    const pubMoved = rt.invokeVirtual(pubLookup, "in", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandles$Lookup;", [clsA]);
    assert.equal(rt.invokeVirtual(pubMoved, "hasFullPrivilegeAccess", "()Z", []), 0);
    const nestOpt0 = rt.getStatic("java/lang/invoke/MethodHandles$Lookup$ClassOption", "NESTMATE", "Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;");
    assert.throws(
        () => rt.invokeVirtual(
            pubMoved,
            "defineHiddenClassWithClassData",
            "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
            [extTplBytes, null, 0, [nestOpt0]],
        ),
        e => e && e.__cls === "java/lang/IllegalAccessException",
    );
});

test("classDataAt with java.util.List, strict Condy OOB BootstrapMethodError, and ClassOption.NESTMATE", () => {
    const rt = createRuntime(true);
    rt.strictLinkage = true;
    const hostBytes = new MiniClassWriter("test/HiddenNestHost").build();
    const baseLookup = rt.invokeStatic("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", []);
    const hostCls = rt.invokeVirtual(baseLookup, "defineClass", "([B)Ljava/lang/Class;", [hostBytes]);
    const hostLookup = rt.invokeVirtual(baseLookup, "in", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandles$Lookup;", [hostCls]);
    const nestOpt = rt.getStatic("java/lang/invoke/MethodHandles$Lookup$ClassOption", "NESTMATE", "Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;");

    const listData = rt.newInstance("java/util/ArrayList");
    rt.invokeSpecial(listData, "java/util/ArrayList", "<init>", "()V", []);
    rt.invokeVirtual(listData, "add", "(Ljava/lang/Object;)Z", ["zero"]);
    rt.invokeVirtual(listData, "add", "(Ljava/lang/Object;)Z", ["one"]);

    const okLk = rt.invokeVirtual(
        hostLookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [buildClassDataAtTemplate("test/DataAtTpl", 1), listData, 0, [nestOpt]],
    );
    const okCls = rt.invokeVirtual(okLk, "lookupClass", "()Ljava/lang/Class;", []);
    assert.equal(rt.invokeStatic(okCls._internalName, "readSlot", "()Ljava/lang/String;", []), "one");
    assert.equal(rt.invokeVirtual(okCls, "isNestmateOf", "(Ljava/lang/Class;)Z", [hostCls]), 1);
    assert.equal(rt.invokeVirtual(okCls, "getNestHost", "()Ljava/lang/Class;", [])._internalName, "test/HiddenNestHost");

    const oobLk = rt.invokeVirtual(
        hostLookup,
        "defineHiddenClassWithClassData",
        "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;",
        [buildClassDataAtTemplate("test/DataAtTpl", 5), listData, 0, [nestOpt]],
    );
    const oobCls = rt.invokeVirtual(oobLk, "lookupClass", "()Ljava/lang/Class;", []);
    assert.throws(
        () => rt.invokeStatic(oobCls._internalName, "readSlot", "()Ljava/lang/String;", []),
        e => e && e.__cls === "java/lang/BootstrapMethodError" && e.cause && e.cause.__cls === "java/lang/IndexOutOfBoundsException",
    );
});

for (const withBridge of [false, true]) {
    test(`ExecutorService.execute handles short tasks, cooperative shutdownNow, reentrant shutdown, ctor refs, FutureTask subclasses, ForkJoinPool UEH, and retention (bridge=${withBridge})`, () => {
        const rt = createRuntime(withBridge);
        const lookup = rt.invokeStatic("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", []);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildShortRunnable("test/ShortTask")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildSleepingLoopRunnable("test/SpringWorker")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildReentrantShutdownRunnable("test/ReentrantShutdownTask")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildThrowingRunnable("test/ThrowingTask")]);
        const [ctorTargetBytes, ctorHarnessBytes] = buildCtorRefHarness("test/CtorHarness", "test/CtorTarget");
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [ctorTargetBytes]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [ctorHarnessBytes]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildFutureTaskSubclass("test/SubFutureTask")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildQueueTakerRunnable("test/QueueTaker")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildValueReturningRefClass("test/ValueRefHarness")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildResubmitRunnable("test/ResubmitTask")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildNestedLongSupplierRunnable("test/NestedLongTask")]);
        rt.invokeVirtual(lookup, "defineClass", "([B)Ljava/lang/Class;", [buildTimedSleepRunnable("test/Sleep500Task", 500)]);

        const exec = rt.invokeStatic(
            "java/util/concurrent/Executors",
            "newScheduledThreadPool",
            "(I)Ljava/util/concurrent/ScheduledExecutorService;",
            [2],
        );

        // 1. Batch of 40 short tasks run synchronously and retain zero completed fibers.
        for (let i = 0; i < 40; i++) {
            const shortTask = rt.newInstance("test/ShortTask");
            rt.invokeSpecial(shortTask, "test/ShortTask", "<init>", "()V", []);
            rt.invokeInterface(exec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [shortTask]);
            assert.equal(rt.getField(shortTask, "test/ShortTask", "ran", "I"), 1);
        }
        assert.equal(rt._bgThreads.length, 0);
        assert.equal((exec._bgFibers || []).length, 0);

        const stepUntil = (pred, maxSteps = 20) => {
            for (let i = 0; i < maxSteps && !pred(); i++) {
                rt.stepBackgroundThreads(100);
            }
        };

        // 2. Sleeping daemon loop yields cooperatively and terminates via shutdownNow() -> InterruptedException (without setting stop=true).
        const worker = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(worker, "test/SpringWorker", "<init>", "()V", []);
        rt.invokeInterface(exec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [worker]);
        const ticksAfterStart = rt.getField(worker, "test/SpringWorker", "ticks", "I");
        assert.ok(ticksAfterStart >= 1);
        assert.equal(rt._bgThreads.length, 1);

        stepUntil(() => rt.getField(worker, "test/SpringWorker", "ticks", "I") > ticksAfterStart);
        assert.ok(rt.getField(worker, "test/SpringWorker", "ticks", "I") > ticksAfterStart);

        rt.invokeInterface(exec, "java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;", []);
        const msUnit = rt.getStatic("java/util/concurrent/TimeUnit", "MILLISECONDS", "Ljava/util/concurrent/TimeUnit;");
        assert.equal(rt.invokeInterface(exec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 0);
        assert.equal(rt.invokeInterface(exec, "java/util/concurrent/ExecutorService", "awaitTermination", "(JLjava/util/concurrent/TimeUnit;)Z", [0n, msUnit]), 0);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getField(worker, "test/SpringWorker", "interrupted", "Z"), 1);
        assert.equal(rt._bgThreads.length, 0);
        assert.equal((exec._bgFibers || []).length, 0);
        assert.equal(rt.invokeInterface(exec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 1);
        assert.equal(rt.invokeInterface(exec, "java/util/concurrent/ExecutorService", "awaitTermination", "(JLjava/util/concurrent/TimeUnit;)Z", [0n, msUnit]), 1);

        // 3. Reentrant shutdownNow() called during the first execution slice interrupts the current worker cleanly.
        const exec2 = rt.invokeStatic(
            "java/util/concurrent/Executors",
            "newFixedThreadPool",
            "(I)Ljava/util/concurrent/ExecutorService;",
            [1],
        );
        const reTask = rt.newInstance("test/ReentrantShutdownTask");
        rt.invokeSpecial(reTask, "test/ReentrantShutdownTask", "<init>", "()V", []);
        rt.putField(reTask, "test/ReentrantShutdownTask", "exec", "Ljava/util/concurrent/ExecutorService;", exec2);
        rt.invokeInterface(exec2, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [reTask]);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getField(reTask, "test/ReentrantShutdownTask", "interrupted", "Z"), 1);
        assert.equal(rt._bgThreads.length, 0);

        // 4. Constructor method reference (REF_newInvokeSpecial) works under execute(), and value-returning Runnable method ref stays cooperative.
        const freshExec = rt.invokeStatic(
            "java/util/concurrent/Executors",
            "newScheduledThreadPool",
            "(I)Ljava/util/concurrent/ScheduledExecutorService;",
            [2],
        );
        const ctorRun = rt.invokeStatic("test/CtorHarness", "makeCtorRunnable", "()Ljava/lang/Runnable;", []);
        rt.invokeInterface(freshExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [ctorRun]);
        assert.equal(rt.getStatic("test/CtorTarget", "constructed", "I"), 1);

        const valRef = rt.invokeStatic("test/ValueRefHarness", "makeValueRunnable", "()Ljava/lang/Runnable;", []);
        const valThread = rt.newInstance("java/lang/Thread");
        rt.invokeSpecial(valThread, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;)V", [valRef]);
        rt.invokeVirtual(valThread, "start", "()V", []);
        assert.equal(rt.getStatic("test/ValueRefHarness", "ran", "I"), 0);
        assert.equal(rt._bgThreads.length, 1);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getStatic("test/ValueRefHarness", "ran", "I"), 1);

        rt.invokeInterface(freshExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [valRef]);
        assert.equal(rt.getStatic("test/ValueRefHarness", "ran", "I"), 1);
        assert.equal(rt._bgThreads.length, 1);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getStatic("test/ValueRefHarness", "ran", "I"), 2);

        // 5. FutureTask subclass executes once (never re-entered on get()).
        // FutureTask itself is registered by minecraft-web-jvm-bridge.js.
        if (withBridge) {
            const inner = rt.newInstance("test/ShortTask");
            rt.invokeSpecial(inner, "test/ShortTask", "<init>", "()V", []);
            const subFt = rt.newInstance("test/SubFutureTask");
            rt.invokeSpecial(subFt, "test/SubFutureTask", "<init>", "(Ljava/lang/Runnable;Ljava/lang/Object;)V", [inner, "done-val"]);
            rt.invokeInterface(freshExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [subFt]);
            assert.equal(rt.invokeInterface(subFt, "java/util/concurrent/Future", "get", "()Ljava/lang/Object;", []), "done-val");
            assert.equal(rt.getField(subFt, "test/SubFutureTask", "entries", "I"), 1);
        }

        // 6. Single-thread executor preserves FIFO ordering across fiber yields and returns unstarted queued tasks on shutdownNow().
        const singleExec = rt.invokeStatic(
            "java/util/concurrent/Executors",
            "newSingleThreadExecutor",
            "()Ljava/util/concurrent/ExecutorService;",
            [],
        );
        const firstSlow = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(firstSlow, "test/SpringWorker", "<init>", "()V", []);
        const secondShort = rt.newInstance("test/ShortTask");
        rt.invokeSpecial(secondShort, "test/ShortTask", "<init>", "()V", []);
        rt.invokeInterface(singleExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [firstSlow]);
        rt.invokeInterface(singleExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [secondShort]);
        assert.equal(rt.getField(secondShort, "test/ShortTask", "ran", "I"), 0);
        rt.putField(firstSlow, "test/SpringWorker", "stop", "Z", 1);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getField(secondShort, "test/ShortTask", "ran", "I"), 1);

        const thirdSlow = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(thirdSlow, "test/SpringWorker", "<init>", "()V", []);
        const fourthQueued = rt.newInstance("test/ShortTask");
        rt.invokeSpecial(fourthQueued, "test/ShortTask", "<init>", "()V", []);
        rt.invokeInterface(singleExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [thirdSlow]);
        rt.invokeInterface(singleExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [fourthQueued]);
        const unstarted = rt.invokeInterface(singleExec, "java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;", []);
        assert.equal(rt.invokeInterface(unstarted, "java/util/List", "size", "()I", []), 1);
        assert.equal(rt.invokeInterface(singleExec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 0);
        assert.equal(rt.invokeInterface(singleExec, "java/util/concurrent/ExecutorService", "awaitTermination", "(JLjava/util/concurrent/TimeUnit;)Z", [100n, msUnit]), 1);
        assert.equal(rt.getField(thirdSlow, "test/SpringWorker", "interrupted", "Z"), 1);
        assert.equal(rt.getField(fourthQueued, "test/ShortTask", "ran", "I"), 0);
        assert.equal(rt._bgThreads.length, 0);

        // 7. Worker blocked in LinkedBlockingQueue.take() (WAITING_QUEUE) terminates cleanly on shutdownNow().
        const qExec = rt.invokeStatic(
            "java/util/concurrent/Executors",
            "newSingleThreadExecutor",
            "()Ljava/util/concurrent/ExecutorService;",
            [],
        );
        const lbq = rt.newInstance("java/util/concurrent/LinkedBlockingQueue");
        rt.invokeSpecial(lbq, "java/util/concurrent/LinkedBlockingQueue", "<init>", "()V", []);
        const taker = rt.newInstance("test/QueueTaker");
        rt.invokeSpecial(taker, "test/QueueTaker", "<init>", "()V", []);
        rt.putField(taker, "test/QueueTaker", "queue", "Ljava/util/concurrent/LinkedBlockingQueue;", lbq);
        rt.invokeInterface(qExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [taker]);
        assert.equal(rt._bgThreads.length, 1);
        rt.invokeInterface(qExec, "java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;", []);
        assert.equal(rt.invokeInterface(qExec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 0);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getField(taker, "test/QueueTaker", "interrupted", "Z"), 1);
        assert.equal(rt._bgThreads.length, 0);
        assert.equal(rt.invokeInterface(qExec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 1);

        // 6. ForkJoinPool routes uncaught exceptions to its UEH and interrupts sleeping workers on shutdownNow().
        const caught = [];
        const ueh = {
            __cls: "java/lang/Thread$UncaughtExceptionHandler",
            __interfaces: ["java/lang/Thread$UncaughtExceptionHandler"],
            __samMethodMap: {
                "uncaughtException(Ljava/lang/Thread;Ljava/lang/Throwable;)V"(_t, ex) {
                    caught.push(ex && ex.__cls);
                },
            },
        };
        const fjp = rt.newInstance("java/util/concurrent/ForkJoinPool");
        rt.invokeSpecial(
            fjp,
            "java/util/concurrent/ForkJoinPool",
            "<init>",
            "(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;Ljava/lang/Thread$UncaughtExceptionHandler;Z)V",
            [1, null, ueh, 0],
        );
        const badTask = rt.newInstance("test/ThrowingTask");
        rt.invokeSpecial(badTask, "test/ThrowingTask", "<init>", "()V", []);
        rt.invokeInterface(fjp, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [badTask]);
        assert.deepEqual(caught, ["java/lang/IllegalStateException"]);

        const fjpWorker = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(fjpWorker, "test/SpringWorker", "<init>", "()V", []);
        rt.invokeInterface(fjp, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [fjpWorker]);
        assert.equal(rt._bgThreads.length, 1);
        rt.invokeInterface(fjp, "java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;", []);
        stepUntil(() => rt._bgThreads.length === 0);
        assert.equal(rt.getField(fjpWorker, "test/SpringWorker", "interrupted", "Z"), 1);
        assert.equal(rt._bgThreads.length, 0);

        // 8. Nested LongSupplier adapting ()I inside an executor task preserves return adaptation (42 + 1 = 43n).
        const nestedExec = rt.invokeStatic("java/util/concurrent/Executors", "newSingleThreadExecutor", "()Ljava/util/concurrent/ExecutorService;", []);
        const nestedTask = rt.newInstance("test/NestedLongTask");
        rt.invokeSpecial(nestedTask, "test/NestedLongTask", "<init>", "()V", []);
        rt.invokeInterface(nestedExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [nestedTask]);
        assert.equal(rt.getField(nestedTask, "test/NestedLongTask", "result", "J"), 43n);

        // 9. Self-resubmitting Runnable on single-thread executor is bounded per drain slice (does not hang) and completes across steps.
        const resubExec = rt.invokeStatic("java/util/concurrent/Executors", "newSingleThreadExecutor", "()Ljava/util/concurrent/ExecutorService;", []);
        const resub = rt.newInstance("test/ResubmitTask");
        rt.invokeSpecial(resub, "test/ResubmitTask", "<init>", "()V", []);
        rt.putField(resub, "test/ResubmitTask", "exec", "Ljava/util/concurrent/Executor;", resubExec);
        rt.putField(resub, "test/ResubmitTask", "limit", "I", 20);
        rt.invokeInterface(resubExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [resub]);
        const runsImmediately = rt.getField(resub, "test/ResubmitTask", "runs", "I");
        assert.ok(runsImmediately < 20, `expected bounded initial drain (<20), got ${runsImmediately}`);
        stepUntil(() => rt.getField(resub, "test/ResubmitTask", "runs", "I") === 20);
        assert.equal(rt.getField(resub, "test/ResubmitTask", "runs", "I"), 20);

        // 10. RejectedExecutionException on execute/submit after shutdownNow, and submit respects single-thread worker capacity.
        const capExec = rt.invokeStatic("java/util/concurrent/Executors", "newSingleThreadExecutor", "()Ljava/util/concurrent/ExecutorService;", []);
        const capSlow = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(capSlow, "test/SpringWorker", "<init>", "()V", []);
        const capSub = rt.newInstance("test/ShortTask");
        rt.invokeSpecial(capSub, "test/ShortTask", "<init>", "()V", []);
        rt.invokeInterface(capExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [capSlow]);
        const subFut = rt.invokeInterface(capExec, "java/util/concurrent/ExecutorService", "submit", "(Ljava/lang/Runnable;Ljava/lang/Object;)Ljava/util/concurrent/Future;", [capSub, "sub-ok"]);
        assert.equal(rt.getField(capSub, "test/ShortTask", "ran", "I"), 0);
        assert.equal(rt.invokeInterface(subFut, "java/util/concurrent/Future", "isDone", "()Z", []), 0);
        rt.putField(capSlow, "test/SpringWorker", "stop", "Z", 1);
        stepUntil(() => rt.invokeInterface(subFut, "java/util/concurrent/Future", "isDone", "()Z", []) === 1);
        assert.equal(rt.getField(capSub, "test/ShortTask", "ran", "I"), 1);
        assert.equal(rt.invokeInterface(subFut, "java/util/concurrent/Future", "get", "()Ljava/lang/Object;", []), "sub-ok");
        rt.invokeInterface(capExec, "java/util/concurrent/ExecutorService", "shutdownNow", "()Ljava/util/List;", []);
        assert.throws(
            () => rt.invokeInterface(capExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [capSub]),
            e => e && e.__cls === "java/util/concurrent/RejectedExecutionException",
        );
        assert.throws(
            () => rt.invokeInterface(capExec, "java/util/concurrent/ExecutorService", "submit", "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;", [capSub]),
            e => e && e.__cls === "java/util/concurrent/RejectedExecutionException",
        );
        assert.equal(rt.invokeInterface(capExec, "java/util/concurrent/ExecutorService", "isTerminated", "()Z", []), 1);

        // 11. awaitTermination honors requested timeout (500ms sleeper completes within 1000ms timeout).
        const tExec = rt.invokeStatic("java/util/concurrent/Executors", "newSingleThreadExecutor", "()Ljava/util/concurrent/ExecutorService;", []);
        const sleep500 = rt.newInstance("test/Sleep500Task");
        rt.invokeSpecial(sleep500, "test/Sleep500Task", "<init>", "()V", []);
        rt.invokeInterface(tExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [sleep500]);
        rt.invokeInterface(tExec, "java/util/concurrent/ExecutorService", "shutdown", "()V", []);
        assert.equal(rt.invokeInterface(tExec, "java/util/concurrent/ExecutorService", "awaitTermination", "(JLjava/util/concurrent/TimeUnit;)Z", [100n, msUnit]), 0);
        assert.equal(rt.invokeInterface(tExec, "java/util/concurrent/ExecutorService", "awaitTermination", "(JLjava/util/concurrent/TimeUnit;)Z", [1000n, msUnit]), 1);
        assert.equal(rt.getField(sleep500, "test/Sleep500Task", "done", "Z"), 1);

        // 12. unregisterMod(modId) stops mod workers WITHOUT running their queued tasks and discards queued entries.
        const modExec = rt.invokeStatic("java/util/concurrent/Executors", "newSingleThreadExecutor", "()Ljava/util/concurrent/ExecutorService;", []);
        const prevMod = rt.currentModId;
        rt.currentModId = "mod_unload_test";
        const modSlow = rt.newInstance("test/SpringWorker");
        rt.invokeSpecial(modSlow, "test/SpringWorker", "<init>", "()V", []);
        const modQueued = rt.newInstance("test/ShortTask");
        rt.invokeSpecial(modQueued, "test/ShortTask", "<init>", "()V", []);
        rt.invokeInterface(modExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [modSlow]);
        rt.invokeInterface(modExec, "java/util/concurrent/Executor", "execute", "(Ljava/lang/Runnable;)V", [modQueued]);
        rt.currentModId = prevMod;
        rt.unregisterMod("mod_unload_test");
        assert.equal(rt.getField(modQueued, "test/ShortTask", "ran", "I"), 0);
        assert.equal(rt._bgThreads.length, 0);
        assert.equal((modExec._pendingQueue || []).length, 0);
    });
}
