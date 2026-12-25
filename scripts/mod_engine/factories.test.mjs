import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

// Exercise the real splitter and bytecode compiler without publishing private
// translator internals to the browser or requiring a local client installation.
const context = vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
context.window = context.self = context;
const file = new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
const source = readFileSync(file,"utf8");
const start = "function splitMethod(";
assert.ok(source.includes(start));
vm.runInContext(source.replace(start,"globalThis.split = splitMethod;\n" + start),context);
const rt = context.EaglerJvmTranslator.getSharedRuntime();

test("restoring Minecraft's constructor keeps the unique post-loader registry callback",()=>{
    const name="net/minecraft/client/Minecraft", thread="java/lang/Thread";
    const init="(Lnet/minecraft/client/main/GameConfig;)V";
    const handler="handler$fixture$fabric-registry-sync-v0$afterModInit";
    const pool=[null,{tag:10,owner:"java/lang/Object",name:"<init>",descriptor:"()V"},
        {tag:10,owner:thread,name:"currentThread",descriptor:"()Ljava/lang/Thread;"},
        {tag:10,owner:name,name:handler,descriptor:"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"}];
    const ctor=bytes=>({name:"<init>",descriptor:init,accessFlags:1,
        code:{bytes:Uint8Array.from(bytes),maxLocals:2,maxStack:3,exceptionTable:[]}});
    const prefix=[0x2a,0xb7,0,1,0x2a], suffix=[0xb8,0,2,0x57,0x57,0xb1];
    const old=ctor([...prefix,...suffix]);
    const injected=ctor([...prefix,0x2a,1,0xb6,0,3,...suffix]);
    const anchor="Mjava/lang/Thread.currentThread()Ljava/lang/Thread;";
    const sites=["BFfixture/Extra.value:I","AFfixture/Extra.value:I","B"+anchor,"A"+anchor];
    const plan=(sites,edits="=3+3=4")=>context.split({name,cp:pool},old,injected,edits,
        {oldCp:pool,sites,partial:true,returns:1});
    const result=plan(sites);
    assert.equal(result.sites.length,1);
    assert.equal(result.sites[0].site,2);
    assert.ok(result.sites[0].calls.includes(handler));
    assert.equal(plan([...sites,"B"+anchor]).sites.length,0);
    assert.equal(plan(sites.slice(0,2)).sites.length,0);
    assert.equal(plan(sites,"=3+4-1=3").sites.length,0);
});
const owner = "sample/Box", args = "[Lsample/Box;";
const cp = [null,{tag:7,name:owner},{tag:10,owner,name:"<init>",descriptor:"("+args+")V"}];
const target = {name:"sample/Host",cp};
const method = bytes => ({name:"make",descriptor:"("+args+")Lsample/Box;",accessFlags:1,
    code:{bytes:Uint8Array.from(bytes),maxLocals:3,maxStack:6,exceptionTable:[]}});
const suffix = [0x5b,0x57,0x57,0x57]; // DUP_X2 POP POP POP removes both placeholders.
function split(factory) {
    const old = method([0xbb,0,1,0x59,0x2b,0xb7,0,2,0xb0]);
    const md = method([1,0x59,0x2b,0x4d,0x2c,3,0x32,...suffix,0xb0]);
    const make = "M"+owner+".<init>("+args+")V";
    return context.split({...target,cp:[...cp]},old,md,"+1-1=2+8-1=1",{
        oldCp:cp,sites:["BN"+owner,"B"+make,"A"+make],returns:1,partial:true,factory
    });
}

test("a constructor wrapper consumes its operand, independent of enclosing parameters",()=>{
    const plan = split((ordinal,descriptor)=>{
        assert.equal(ordinal,0);
        assert.equal(descriptor,"("+args+args+")Lsample/Box;");
        return "web$site0$new0";
    });
    assert.equal(plan.sites.length,0);
    assert.equal(plan.left.length,0);
    assert.equal(plan.factories.length,1);
    const run = rt.compileMethod(target,plan.factories[0].method);
    const box = {__cls:owner};
    assert.equal(run(rt,[{},[null],[box]]),box);
    assert.throws(()=>run(rt,[{},[box],null]),e=>e.__cls==="java/lang/NullPointerException");
});

test("a table without the hook reports a missing wrapper instead of calling it with a null stack",()=>{
    const plan = split(undefined);
    assert.equal(plan.sites.length,0);
    assert.equal(plan.factories.length,0);
    assert.equal(plan.left.length,1);
});

test("nested constructor sites preserve JVM slots for long and double arguments",()=>{
    const outer = "(JDLsample/Box;)V";
    const pool = [...cp.slice(0,3),{tag:10,owner,name:"<init>",descriptor:outer}];
    const old = method([0xbb,0,1,0x59,0x09,0x0e,0xbb,0,1,0x59,0x2b,0xb7,0,2,0xb7,0,3,0xb0]);
    // Return the inner result. Store it in a fresh local, pop the double and
    // long, then discard the two outer placeholders below the result.
    const md = method([1,0x59,0x09,0x0e,1,0x59,0x2b,0x4d,0x2c,3,0x32,...suffix,
        0x4d,0x58,0x58,0x2c,...suffix,0xb0]);
    const make = "M"+owner+".<init>";
    const ops = ["BN"+owner,"BN"+owner, ...[cp[2].descriptor,outer].flatMap(d=>["B"+make+d,"A"+make+d])];
    const plan = context.split({...target,cp:pool},old,md,"+1-1=3+1-1=2+8-1+8-1=1",
        {oldCp:pool,sites:ops,returns:1,partial:true,factory:i=>"site"+i});
    assert.equal(plan.factories.length,2);
    const get = name => plan.factories.find(f=>f.method.name===name).method;
    assert.equal(get("site0").descriptor,"("+args+"JDLsample/Box;)Lsample/Box;");
    const box = {__cls:owner};
    const inner = rt.compileMethod(target,get("site1"))(rt,[{},[],[box]]);
    assert.equal(rt.compileMethod(target,get("site0"))(rt,[{},[],2n,3.75,inner]),box);
});

const putI4 = (arr, v) => { arr.push((v >>> 24) & 255, (v >>> 16) & 255, (v >>> 8) & 255, v & 255); };

test("splitMethod relocates tableswitch in a constructor injection across 4-byte alignment shifts",()=>{
    const dir = "sample/Dir";
    const pool = [
        null,
        {tag:10,owner:"java/lang/Enum",name:"<init>",descriptor:"(Ljava/lang/String;I)V"},
        {tag:10,owner:dir,name:"ordinal",descriptor:"()I"},
        {tag:9,owner:dir,name:"axis",descriptor:"I"},
        {tag:10,owner:dir,name:"web$own$<init>",descriptor:"(Ljava/lang/String;I)V"}
    ];
    // Original enum constructor: aload_0; aload_1; iload_2; invokespecial Enum.<init>; return
    const oldBytes = [0x2a, 0x2b, 0x1c, 0xb7, 0, 1, 0xb1];
    // Injected after super(): aload_0; aload_0; invokevirtual ordinal(); tableswitch(0..2) { 0->10, 1->20, 2->30, def->99 }; putfield axis
    // Start at pc=6 (aload_0=6, aload_0=7, invokevirtual=8..10, tableswitch=11 -> pad 0 bytes, q=12).
    const inj = [0x2a, 0x2a, 0xb6, 0, 2];
    const swPc = 6 + inj.length; // 11 -> (11+4)&~3 = 12 (0 pad bytes)
    inj.push(0xaa);
    while ((6 + inj.length) & 3) inj.push(0);
    const swBase = 6 + inj.length;
    // 3 cases (0..2) -> 12 + 12 = 24 bytes header, first case starts at swBase + 24 = 36
    // case 0 (pc 36): bipush 10 (2B), goto end (3B) -> next pc 41
    // case 1 (pc 41): bipush 20 (2B), goto end (3B) -> next pc 46
    // case 2 (pc 46): bipush 30 (2B), goto end (3B) -> next pc 51
    // def    (pc 51): bipush 99 (2B)               -> end pc 53
    // end    (pc 53): putfield axis (3B)
    const c0 = swBase + 24, c1 = c0 + 5, c2 = c1 + 5, def = c2 + 5, end = def + 2;
    putI4(inj, def - swPc);
    putI4(inj, 0);
    putI4(inj, 2);
    putI4(inj, c0 - swPc);
    putI4(inj, c1 - swPc);
    putI4(inj, c2 - swPc);
    inj.push(0x10, 10, 0xa7, ((end - (c0 + 2)) >> 8) & 255, (end - (c0 + 2)) & 255);
    inj.push(0x10, 20, 0xa7, ((end - (c1 + 2)) >> 8) & 255, (end - (c1 + 2)) & 255);
    inj.push(0x10, 30, 0xa7, ((end - (c2 + 2)) >> 8) & 255, (end - (c2 + 2)) & 255);
    inj.push(0x10, 99);
    inj.push(0xb5, 0, 3);
    const mdBytes = [...oldBytes.slice(0, 6), ...inj, 0xb1];
    // Instruction count of inj: aload_0, aload_0, invokevirtual, tableswitch, bipush, goto, bipush, goto, bipush, goto, bipush, putfield = 12
    const ctor = bytes => ({name:"<init>",descriptor:"(Ljava/lang/String;I)V",accessFlags:2,
        code:{bytes:Uint8Array.from(bytes),maxLocals:3,maxStack:3,exceptionTable:[]}});
    const cls = {name:dir,cp:[...pool]};
    const plan = context.split(cls, ctor(oldBytes), ctor(mdBytes), "=4+12=1", {returns:1});
    assert.ok(plan !== null, "tableswitch block must split cleanly instead of falling back to whole");
    assert.equal(plan.left.length, 0);

    // Compile and run the split constructor on a mock class to verify every switch arm after relocation.
    rt.registerNativeClass(dir, {
        methods: {
            "web$own$<init>(Ljava/lang/String;I)V"(name, ord) { this._ordinal = ord; this._name = name; },
            "ordinal()I"() { return this._ordinal; }
        }
    });
    const run = rt.compileMethod(cls, {name:"<init>",descriptor:"(Ljava/lang/String;I)V",accessFlags:2,code:plan});
    for (const [ord, expected] of [[0, 10], [1, 20], [2, 30], [5, 99]]) {
        const obj = {__cls:dir, axis:0};
        run(rt, [obj, "D" + ord, ord]);
        assert.equal(obj.axis, expected);
    }
});

test("splitMethod relocates lookupswitch with crossing branch and rejects escaping switch target",()=>{
    const host = "sample/SwitchHost";
    const pool = [
        null,
        {tag:9,owner:host,name:"out",descriptor:"I"},
        {tag:10,owner:host,name:"web$own$run",descriptor:"(I)V"}
    ];
    // Original: return (1 insn)
    const oldBytes = [0xb1];
    // Head injection at pc=0:
    // pc 0: iload_1 (1B)
    // pc 1: iflt -> done (3B)  -- crosses the lookupswitch whose padding shifts when relocated!
    // pc 4: aload_0 (1B)
    // pc 5: iload_1 (1B)
    // pc 6: lookupswitch (pad 1B -> q=8; default + npairs=2 + 2*(match,off) = 24B -> ends at 32)
    // pc 32 (case 10): bipush 42 (2B), goto store (3B)
    // pc 37 (case 20): bipush 84 (2B), goto store (3B)
    // pc 42 (default): iconst_m1 (1B)
    // pc 43 (store): putfield out (3B)
    // pc 46 (done): (target == end of injected block!)
    const inj = [0x1b, 0x9b, 0, 45, 0x2a, 0x1b, 0xab, 0];
    putI4(inj, 42 - 6); // default
    putI4(inj, 2);      // npairs
    putI4(inj, 10); putI4(inj, 32 - 6);
    putI4(inj, 20); putI4(inj, 37 - 6);
    inj.push(0x10, 42, 0xa7, 0, 9);
    inj.push(0x10, 84, 0xa7, 0, 4);
    inj.push(0x02);
    inj.push(0xb5, 0, 1);
    assert.equal(inj.length, 46);
    const mdBytes = [...inj, 0xb1];
    // Place the injection before the return (at pc=0 of old, i.e., head) and test compiling it.
    const m = bytes => ({name:"run",descriptor:"(I)V",accessFlags:1,
        code:{bytes:Uint8Array.from(bytes),maxLocals:2,maxStack:2,exceptionTable:[]}});
    const cls = {name:host,cp:[...pool]};
    const plan = context.split(cls, m(oldBytes), m(mdBytes), "+11=1", {returns:1});
    assert.ok(plan !== null);
    let ownCalls = 0;
    rt.registerNativeClass(host, {
        methods: { "web$own$run(I)V"() { ownCalls++; } }
    });
    const run = rt.compileMethod(cls, {name:"run",descriptor:"(I)V",accessFlags:1,code:plan});
    for (const [arg, expected] of [[10, 42], [20, 84], [7, -1], [-3, 777]]) {
        const obj = {__cls:host, out:777};
        run(rt, [obj, arg]);
        assert.equal(obj.out, expected);
    }
    assert.equal(ownCalls, 4);

    // Escaping target: switch default jumps past the injected block (to pc 47 > 46).
    const bad = [...inj];
    bad[8] = 0; bad[9] = 0; bad[10] = 0; bad[11] = 47 - 6;
    const badPlan = context.split({name:host,cp:[...pool]}, m(oldBytes), m([...bad, 0xb1, 0xb1]), "+11=1", {returns:1});
    assert.equal(badPlan, null);
});
