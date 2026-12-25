import assert from "node:assert/strict";
import test from "node:test";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const context=vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
context.window=context.self=context;
const source=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
vm.runInContext(readFileSync(source,"utf8"),context);

// Method and static field share a Wasm signature. Slot 0 is the ordinary
// accessor. Slot 1 is the getter for its live backing field.
function fixture({enumType=true,readable=true,final=true}={}) {
    const name="fixture/Axis",type="[L"+name+";",descriptor="()"+type;
    const table={strings:[name,"values",descriptor,"all",type],allocs:[],
        classes:[[0,0,enumType?0x4000:0,0,[],[1,2,9,1],[3,4,final?0x101a:0x100a,+readable]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    const c={name,_eng:0,_engFields:new Map([["all\0"+type,0]]),cp:[
        null,{tag:9,owner:name,name:"all",descriptor:type},
        {tag:10,owner:type,name:"clone",descriptor:"()Ljava/lang/Object;"},{tag:7,name:type}
    ]};
    const md={name:"values",descriptor,accessFlags:9,
        code:{bytes:Uint8Array.from([178,0,1,182,0,2,192,0,3,176]),exceptionTable:[]}};
    const calls=[],live=rt._newObjectArray(name,2),fallback={};
    live[0]={id:1};live[1]={id:2};live.__e={};
    let field=live;
    rt._engine.attach({x_thread:()=>({}),t__L_0(slot,self){
        assert.equal(self,null);
        calls.push(slot);
        return slot===0?fallback:field;
    }});
    return {calls,rt,live,fallback,c,md,compile:()=>rt._engine.compile(c,md),clear:()=>{field=null;}};
}

test("compiled enum values return separate, correctly typed copies of the current constants",()=>{
    const f=fixture(),read=f.compile();
    const first=read(f.rt,[]),second=read.__direct(f.rt);
    assert.notStrictEqual(first,f.live);
    assert.notStrictEqual(first,second);
    assert.strictEqual(first[1],f.live[1]);
    assert.equal(first.__cls,f.live.__cls);
    assert.equal(first.__elemType,f.live.__elemType);
    assert.equal(first.__e,undefined);
    first[0]=null;
    assert.strictEqual(f.live[0],second[0]);
    f.live[0]=f.live[1];
    assert.strictEqual(read(f.rt,[])[0],first[1]);
    assert.notStrictEqual(second[0],f.live[0]);
    f.clear();
    assert.strictEqual(read(f.rt,[]),f.fallback);
    assert.deepEqual(f.calls,[1,1,1,1,0]);
});

test("unknown, changed or unavailable accessor bodies stay on the ordinary method path",()=>{
    for (const mutate of [f=>f.md.code.bytes[0]=180,f=>f.md.code.bytes[3]=184,
        f=>f.md.code.bytes[6]=0,f=>f.md.code.bytes[9]=177,f=>f.md.code.exceptionTable.push({}),
        f=>f.md.accessFlags|=32,f=>f.c.cp[1].owner="other/Axis",f=>f.c.cp[1].name="second",
        f=>f.c.cp[1].descriptor="I",f=>f.c.cp[2].name="other",f=>f.c.cp[2].owner="other/Type",
        f=>f.c.cp[2].descriptor="()I",f=>f.c.cp[3].name="[Ljava/lang/Object;",f=>f.c.cp=null]) {
        const f=fixture();
        mutate(f);
        assert.strictEqual(f.compile()(f.rt,[]),f.fallback,String(mutate));
        assert.deepEqual(f.calls,[0]);
    }
    for (const fields of [{enumType:false},{readable:false},{final:false}]) {
        const f=fixture(fields);
        assert.strictEqual(f.compile()(f.rt,[]),f.fallback);
        assert.deepEqual(f.calls,[0]);
    }
});

test("wrap() does not freeze ordinal=0/name=null on uninitialized engine enum constants",()=>{
    const name="fixture/Dir";
    const table={strings:[name,"java/lang/Enum","<init>","(Ljava/lang/String;I)V"],allocs:[],
        classes:[[0,1,0x4031,0,[],[2,3,2,3],[]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    const state=new Map();
    const rawA={}, rawB={};
    state.set(rawA,{name:null,ordinal:0});     // uninitialized (entering redirected <init>)
    state.set(rawB,{name:"UP",ordinal:1});     // already initialized
    const exports={
        x_thread:()=>({}),
        x_name:x=>state.get(x).name,
        x_ordinal:x=>state.get(x).ordinal,
        x_js:()=>null
    };
    const imports={};
    rt._engine.install(imports);
    rt._engine.attach(exports);
    const wrappedA=imports.webeng.wrap(0,rawA);
    const wrappedB=imports.webeng.wrap(0,rawB);
    // Simulate engine web$own$<init> completing Enum.<init>("NORTH", 2) on rawA.
    state.set(rawA,{name:"NORTH",ordinal:2});
    assert.equal(wrappedA._ordinal,2);
    assert.equal(wrappedA._enumName,"NORTH");
    assert.equal(wrappedB._ordinal,1);
    assert.equal(wrappedB._enumName,"UP");
});

test("attach() disables StateHolder.$assertionsDisabled when writable in engine table",()=>{
    const sh="net/minecraft/world/level/block/state/StateHolder";
    const table={strings:[sh,"$assertionsDisabled","Z"],allocs:[],
        classes:[[0,-1,0x421,0,[],[],[1,2,0x1018,3]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    let written=null;
    rt._engine.attach({
        x_thread:()=>({}),
        t_I_V_0(slot,self,val){ written={slot,self,val}; }
    });
    assert.deepEqual(written,{slot:0,self:null,val:1});
});

test("LinkedTransferQueue implements TransferQueue/BlockingQueue operations",()=>{
    const rt=context.EaglerJvmTranslator.getSharedRuntime();
    const q=rt.newInstance("java/util/concurrent/LinkedTransferQueue");
    rt.invokeSpecial(q,"java/util/concurrent/LinkedTransferQueue","<init>","()V",[]);
    assert.equal(rt.isInstanceOf(q,"java/util/concurrent/TransferQueue"),true);
    assert.equal(rt.isInstanceOf(q,"java/util/concurrent/BlockingQueue"),true);
    assert.equal(rt.invokeVirtual(q,"hasWaitingConsumer","()Z",[]),0);
    assert.equal(rt.invokeVirtual(q,"getWaitingConsumerCount","()I",[]),0);
    assert.equal(rt.invokeVirtual(q,"tryTransfer","(Ljava/lang/Object;)Z",["a"]),0);
    rt.invokeVirtual(q,"transfer","(Ljava/lang/Object;)V",["a"]);
    rt.invokeVirtual(q,"offer","(Ljava/lang/Object;)Z",["b"]);
    assert.equal(rt.invokeVirtual(q,"poll","()Ljava/lang/Object;",[]),"a");
    assert.equal(rt.invokeVirtual(q,"take","()Ljava/lang/Object;",[]),"b");
    assert.equal(rt.invokeVirtual(q,"poll","()Ljava/lang/Object;",[]),null);
    assert.throws(()=>rt.invokeVirtual(q,"transfer","(Ljava/lang/Object;)V",[null]),e=>e.__cls==="java/lang/NullPointerException");
});
