// Fabric's supported single-player handshake is a Boolean system property.
// Test public Java lookups with the production bridge installed and absent.
import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";
import {readFileSync} from "node:fs";

const file=name=>new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-"+name+".js",import.meta.url);
const translator=new vm.Script(readFileSync(file("translator"),"utf8"));
const bridge=new vm.Script(readFileSync(file("bridge"),"utf8"));

function environment(install) {
    const c=vm.createContext({console,TextEncoder,TextDecoder,URL,atob,btoa,performance,setTimeout,clearTimeout});
    c.self=c.window=c;
    translator.runInContext(c);
    if (install) bridge.runInContext(c);
    return c.EaglerJvmTranslator;
}

const checked=r=>r.invokeStatic("java/lang/Boolean","getBoolean","(Ljava/lang/String;)Z",["fabric.registry.debug"]);
const property=(r,k)=>r.invokeStatic("java/lang/System","getProperty","(Ljava/lang/String;)Ljava/lang/String;",[k]);
const table={allocs:[],strings:[],classes:[]};

for (const install of [true,false]) {
    test("independent client and server opt into the Fabric handshake, bridge="+install,()=>{
        const client=environment(install).engineMods({side:"client",table}).runtime;
        const server=environment(install).engineMods({side:"server",table}).runtime;
        for (const runtime of [client,server]) {
            assert.equal(checked(runtime),1);
            assert.equal(property(runtime,"fabric.registry.debug"),"true");
            assert.equal(property(runtime,"fabric.registry.debug.writeContentsAsCsv"),null);
        }
        client.invokeStatic("java/lang/System","clearProperty","(Ljava/lang/String;)Ljava/lang/String;",["fabric.registry.debug"]);
        assert.equal(checked(client),0);
        assert.equal(checked(server),1);
    });
}

test("standalone Java translation does not change Fabric properties",()=>{
    const runtime=environment(true).getSharedRuntime();
    assert.equal(checked(runtime),0);
    assert.equal(property(runtime,"fabric.registry.debug"),null);
});

test("Create 1.20.1 register forwards the original key, value and lifecycle through WritableRegistry",()=>{
    const writable="net/minecraft/core/WritableRegistry", mapped="net/minecraft/core/MappedRegistry";
    const defaulted="net/minecraft/core/DefaultedMappedRegistry", info="net/minecraft/core/RegistrationInfo";
    const legacy="(Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lcom/mojang/serialization/Lifecycle;)Lnet/minecraft/core/Holder$Reference;";
    const current=legacy.replace("com/mojang/serialization/Lifecycle",info);
    const mapping="(I"+legacy.slice(1);
    // Match the engine's abstract interface row and the two concrete overrides.
    const table={allocs:[],strings:[writable,mapped,defaulted,"register",current,"size","()I"],classes:[
        [0,-1,0x601,0,[],[3,4,0x401,1],[]],
        [1,-1,33,2,[0],[3,4,1,3,5,6,1,3],[]],
        [2,1,33,2,[],[3,4,1,3],[]]
    ]};
    const r=environment(false).createRuntime({engine:{table,classBytes:()=>null,ported:{},keepStandIns:true}});
    const builtin={__cls:info}, key={}, value={}, holder={}, lifecycle={};
    const ctor="(Ljava/util/Optional;Lcom/mojang/serialization/Lifecycle;)V";
    r.registerNativeClass(info,{engine:true,superName:"java/lang/Object",staticFields:{BUILT_IN:builtin},methods:{
        ["<init>"+ctor](knownPack,life) {
            assert.equal(r.invokeVirtual(knownPack,"isPresent","()Z",[]),0);
            this.life=life;
        }
    }});
    let calls=0,expected;
    r._engine.answer(writable,"register"+current,()=>assert.fail("dispatched to abstract interface"));
    r._engine.answer(mapped,"size()I",()=>3);
    for (const name of [mapped,defaulted]) {
        r._engine.answer(name,"register"+current,(_,self,k,v,meta)=>{
            assert.equal(self.__cls,name);
            assert.equal(k,key);
            assert.equal(v,value);
            if (expected) assert.equal(meta.life,expected);
            else assert.equal(meta,builtin);
            calls++;
            return holder;
        });
    }
    for (const owner of [writable,mapped,defaulted]) {
        assert.ok(r._resolveClassNoInit(owner).methodDefs["register"+legacy]);
    }
    for (const name of [mapped,defaulted]) {
        const self={__cls:name};
        for (expected of [lifecycle,null]) {
            const args=[key,value,expected];
            assert.equal(r.invokeInterface(self,writable,"register",legacy,args),holder);
            assert.equal(r.invokeVirtual(self,"register",legacy,args),holder);
            assert.equal(r.invokeVirtual(self,"registerMapping",mapping,[3,...args]),holder);
            assert.throws(()=>r.invokeInterface(self,writable,"registerMapping",mapping,[8,...args]),
                e=>e.__cls==="java/lang/IllegalArgumentException");
        }
    }
    assert.equal(calls,12);
});
