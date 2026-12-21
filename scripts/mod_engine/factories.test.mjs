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
