import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const path=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
const src=readFileSync(path,"utf8");
const ctx=vm.createContext({console,TextEncoder,TextDecoder,performance,URL,setTimeout,clearTimeout,atob,btoa});
ctx.self=ctx.window=ctx;
vm.runInContext(src
    .replace("function planClass(","globalThis.plan=planClass; function planClass(")
    .replace("function findAtMatches(","globalThis.matches=findAtMatches; function findAtMatches("),ctx);

function fixture({side="A",mutate=()=>{}}={}) {
    const name="fixture/Host",descriptor="(J)I",key="work"+descriptor;
    const hook="web$capture0(JLfixture/Host;D)V";
    const cp=[null,{tag:10,owner:"fixture/Action",name:"use",descriptor:"()V"},
        {tag:10,owner:name,name:"handler$test",descriptor:"(JLjava/lang/Object;Lfixture/Host;D)V"}];
    // The enclosing method keeps a reference and a double at slots 5 and 6.
    // The hook receives them at slots 3 and 4, after the long parameter.
    const prefix=[0x2a,0x3a,5,0x0f,0x39,6],call=[0xb8,0,1],end=[6,0xac,0x57,5,0xac];
    const injected=[0x2a,0x1f,1,0x19,5,0x18,6,0xb6,0,2];
    function host(body) {
        const code={bytes:new Uint8Array([...prefix,...body,...end]),maxLocals:8,maxStack:7,exceptionTable:[
            {startPc:prefix.length,endPc:prefix.length+body.length,handlerPc:prefix.length+body.length+2,catchType:null}
        ]};
        return {name,cp:cp.map(c=>c&&{...c}),methods:[{name:"work",descriptor,accessFlags:1,code}]};
    }
    const before=host(call),after=host(side==="A"?[...call,...injected]:[...injected,...call]);
    const md=after.methods[0],code=md.code;
    const row=[4,side+"Mfixture/Action.use()V",hook,[5,6]];
    const info={returns:2,maker:null,captures:[row]};
    mutate({before,after,md,code,row,info,at:prefix.length+(side==="A"?call.length:0)});
    const edits=[key,key,side==="A"?"=5+6=5":"=4+6=6"];
    const result=ctx.plan(before,after,edits,()=>info);
    return {name,before,after,md,code,result};
}

for (const side of ["B","A"]) test("callbacks "+side+" a protected call receive sparse and wide local slots",()=>{
    const {name,after,result}=fixture({side});
    assert.equal(result.split,1);
    assert.equal(result.left.length,0);
    assert.equal(result.whole.length,0);
    assert.equal(result.placed[0][1],"handler$test");
    const [hook]=result.site;
    assert.equal(hook.code.maxLocals,6);
    assert.deepEqual(Array.from(hook.code.bytes),[0x19,0,0x16,1,1,0x19,3,0x18,4,0xb6,0,2,0xb1]);
    const rt=ctx.EaglerJvmTranslator.createRuntime();
    const handler=after.cp[2];
    after.methods=[hook,{name:handler.name,descriptor:handler.descriptor,accessFlags:1,code:null}];
    const c=rt.defineClass({...after,superName:"java/lang/Object",interfaces:[],accessFlags:1,fields:[]});
    const self={__cls:name},local={__cls:name},calls=[];
    c.methods[handler.name+handler.descriptor]=function(...args){
        assert.equal(this,self);
        calls.push(args);
        if (args[0]<0) throw rt.makeException("java/lang/IllegalArgumentException","negative");
    };
    const fn=rt.compileMethod(c,hook);
    fn(rt,[self,12n,local,4.5]);
    fn.__direct(rt,self,17n,local,6.5);
    assert.deepEqual(calls,[[12n,null,local,4.5],[17n,null,local,6.5]]);
    // The caller still owns the exception. The lifted code cannot consume it.
    assert.throws(()=>fn(rt,[self,-1n,local,4.5]),e=>e.__cls==="java/lang/IllegalArgumentException");
});

test("unsupported code and stale layouts keep the entire transformed method",()=>{
    for (const mutate of [
        ({info})=>delete info.captures,
        ({info})=>info.other=true,
        ({row})=>row[0]--,
        ({row})=>row[1]="AMfixture/Other.use()V",
        ({md})=>md.accessFlags|=8,
        ({after})=>after.cp[1].name="different",
        ({code})=>code.bytes[6]=0xb6,
        ({before,code})=>{
            before.methods[0].code.bytes.set([0xa7,0,3],0);
            code.bytes.set([0xa7,0,4],0);
        },
        ({row})=>row[2]=row[2].replace("Host","Bogus"),
        ({row})=>row[2]=row[2].replace("D","J"),
        ({row})=>row[3]=[4,6],
        ({row})=>row[3]=[5,7],
        ({row})=>row[3]=[1,6],
        ({row})=>row[3]=[5,5],
        ({row})=>row[3]=[5],
        ({code,at})=>code.bytes[at+3]=0x3a,
        ({code,at})=>code.bytes[at+4]=6,
        ({code,at})=>code.bytes[at+2]=0xb1,
        ({code,at})=>code.bytes[at+2]=3,
        ({code,at})=>code.bytes[at+5]=0x16,
        ({code,at})=>code.bytes.set([0xa7,0,at],0),
        ({after})=>after.cp[2].descriptor=after.cp[2].descriptor.slice(0,-1)+"I",
        ({after})=>after.cp[2].owner="fixture/Other",
        ({code})=>code.exceptionTable=[],
        ({code})=>code.exceptionTable[0].endPc--,
        ({code})=>code.exceptionTable[0].handlerPc--,
        ({code})=>code.exceptionTable[0].catchType="java/lang/Exception"
    ]) {
        const {result,md,code}=fixture({mutate});
        assert.equal(result.split,0,String(mutate));
        assert.equal(result.whole.length,1,String(mutate));
        assert.equal(result.left.length,0);
        assert.equal(result.site.length,0);
        assert.equal(md.code,code);
    }
});

test("a capture does not authorize changes to a restricted method",()=>{
    const {result}=fixture({mutate:({info})=>info.blocked=true});
    assert.equal(result.split,0);
    assert.equal(result.site.length,0);
    assert.equal(result.left[0][1],"not for mods");
});

test("a constructor WrapOperation gets the live manager and listener exactly once at its ordinal",()=>{
    const host="fixture/Client",manager="net/minecraft/server/packs/resources/ReloadableResourceManager";
    const listener="Lnet/minecraft/server/packs/resources/PreparableReloadListener;";
    const operation="Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    const desc="(Ljava/lang/Object;)V",key="<init>"+desc,call="registerReloadListener",sig="("+listener+")V";
    const handler="wrapOperation$test$register",args="(L"+manager+";"+listener+operation+")V";
    const cp=[null,{tag:10,owner:"java/lang/Object",name:"<init>",descriptor:"()V"},
        {tag:9,owner:host,name:"resourceManager",descriptor:"L"+manager+";"},
        {tag:9,owner:host,name:"languageManager",descriptor:listener},
        {tag:10,owner:manager,name:call,descriptor:sig},
        {tag:18,name:"call",descriptor:"()"+operation,bootstrapMethodAttrIndex:0},
        {tag:10,owner:host,name:handler,descriptor:args}];
    // ALOAD 0, GETFIELD twice. The seven replacement instructions start
    // with two ASTOREs consuming those operands, before invoking the handler.
    const prefix=[0x2a,0xb7,0,1,0x2a,0xb4,0,2,0x2a,0xb4,0,3];
    const wrap=[0x3a,31,0x3a,30,0x2a,0x19,30,0x19,31,0xba,0,5,0,0,0xb6,0,6];
    const body=middle=>({name:host,cp:[...cp],methods:[{name:"<init>",descriptor:desc,accessFlags:1,
        code:{bytes:Uint8Array.from([...prefix,...middle,0xb1]),exceptionTable:[],maxStack:4,maxLocals:32}}]});
    const keys=["F"+host+".resourceManager:L"+manager+";","F"+host+".languageManager:"+listener,
        "M"+manager+"."+call+sig].flatMap(k=>["B"+k,"A"+k]);
    const hook="web$site0",hookSig="(Ljava/lang/Object;I)V";
    const table={strings:[host,hook,hookSig,manager,call,sig,"<init>",desc],allocs:[],classes:[
        [0,-1,1,0,[],[1,2,1,3,6,7,1,3],[]],[3,-1,1,0,[],[4,5,1,3],[]]]};
    const rt=ctx.EaglerJvmTranslator.createRuntime({engine:{table,ported:{},classBytes:()=>null}});
    const em=rt._engine,enabled=new Set(),seen=[];
    const aborted=new Error("receiver was null");
    em.attach({x_thread:()=>({}),x_flag(){},x_replace(id,on){if(on)enabled.add(id);else enabled.delete(id);},
        t_L_V_0(){site(4);throw aborted;}});
    const plan=callee=>ctx.plan(body([0xb6,0,4]),body(wrap),[key,key,"=6+7-1=1"],
        ()=>({maker:null,returns:1,partial:true,sites:{hook:hook+hookSig,keys,callee}}));
    const result=plan(()=>2);
    assert.equal(result.left.length,0);
    const c=rt._resolveClassNoInit(host);
    c.cp=cp;
    c.methodDefs[hook+hookSig]=result.site[0];
    const type={descriptor:"([Ljava/lang/Object;)Ljava/lang/Object;"};
    const impl={referenceKind:6,owner:"fixture/Bridge",name:"original",descriptor:type.descriptor};
    c.bootstrapMethods=[{methodRef:{name:"metafactory",owner:"java/lang/invoke/LambdaMetafactory"},args:[type,impl,type]}];
    const self={__cls:host,__e:{}},receiver={__cls:manager},first={},second={};
    rt.registerNativeClass(impl.owner,{staticMethods:{original(pair){
        if(enabled.has(2))em.imports.r_L_V(2,pair[0],pair[1]);
        else seen.push(["native",...pair]);
        return null;
    }}});
    c.methods[handler+args]=function(r,l,op){
        seen.push(["wrapper",this,r,l]);
        op.__jsCallable([r,l]);
    };
    em.redirect(host,[hook+hookSig]);
    const site=n=>em.imports.r_LI_V(0,self,{},n);
    site(4);
    assert.deepEqual(seen,[]);
    assert.ok(enabled.has(2));
    em.imports.r_L_V(2,receiver,first);
    assert.deepEqual(seen,[["wrapper",self,receiver,first],["native",receiver,first]]);
    assert.ok(!enabled.has(2));
    const own=em.compile(c,{name:"web$own$<init>",descriptor:desc,_own:key});
    assert.throws(()=>own(rt,[self,null]),e=>e===aborted);
    assert.ok(!enabled.has(2),"an aborted constructor must disarm an unconsumed call");
    seen.length=0;
    em.replace(manager,call+sig,(_,r,l)=>seen.push(["original",r,l]));
    site(4);
    em.imports.r_L_V(2,receiver,first);
    site(5);
    em.imports.r_L_V(2,receiver,second);
    assert.deepEqual(seen,[["wrapper",self,receiver,first],["original",receiver,first],["original",receiver,second]]);
    const missing=plan(()=>null);
    assert.equal(missing.site.length,0);
    assert.ok(missing.left.some(([,name])=>name===handler));
});

test("MixinMerged frames attribute failures across Wasm and recover only the crashing mod",()=>{
    const session=new Map(),reports=[];
    const tctx=vm.createContext({console,TextEncoder,TextDecoder,performance,URL,setTimeout,clearTimeout,atob,btoa,
        sessionStorage:{getItem:k=>session.get(k),setItem:(k,v)=>session.set(k,v),removeItem:k=>session.delete(k)},
        MinecraftWeb:{modFailure:x=>reports.push(x)}});
    tctx.self=tctx.window=tctx;
    vm.runInContext(src,tctx);
    const host="fixture/Client",manager="fixture/Manager",sig="(L"+manager+";)V";
    const handler="wrapOperation$abc000$example$register";
    const cp=[null,{tag:10,owner:manager,name:"registerReloadListener",descriptor:"()V"}];
    const merged={name:handler,descriptor:sig,accessFlags:1,
        annotations:[{internalName:"org/spongepowered/asm/mixin/transformer/meta/MixinMerged",values:{mixin:"fixture.mixins.Register"}}],
        code:{bytes:Uint8Array.from([0x2b,0xb6,0,1,0xb1]),maxLocals:2,maxStack:1,exceptionTable:[]}};
    const table={allocs:[],strings:[host,handler,sig,manager,"registerReloadListener","()V"],
        classes:[[0,-1,1,0,[],[1,2,1,3],[]],[3,-1,1,0,[],[4,5,1,1],[]]],sites:{}};
    const r=tctx.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true,ported:{},notHere:()=>true}});
    r._classResourceSlices.set("fixture/mixins/Register",{modId:"example"});
    const mods=["example","other"].map(id=>({id,file:id+".jar",json:{name:id+" mod"}}));
    r._modLoader={mods,byId:new Map(mods.map(m=>[m.id,m]))};
    tctx.__minecraftEngineParts={wasm:"game.wasm"};
    tctx.__minecraftEngineSite={mode:"engine",side:"client",asked:{"example.jar":true,"other.jar":true},engine:{runtime:r}};
    const tag=new WebAssembly.Tag({parameters:["externref"]});
    const em=r._engine;
    em.attach({x_thread:()=>({}),"teavm.javaException":tag,x_js:x=>x,x_exception:(_c,_m,_k,j)=>j,x_flag(){},x_replace(){}});
    const cls=r._resolveClassNoInit(host);
    cls.cp=cp;
    cls.methodDefs[handler+sig]=merged;
    em.redirect(host,[handler+sig]);
    assert.throws(()=>em.imports.r_L_V(0,{__cls:host,__e:{}},null),
        e=>e.is?.(tag)&&e.getArg(tag,0).__cls==="java/lang/NullPointerException");
    assert.equal(tctx.__minecraftLastModCulprit.userModId,"example");
    const java=readFileSync(new URL("../../target_teavm_263/src/main/java/net/minecraft/client/web/mods/WebMods.java",import.meta.url),"utf8");
    const prefix=java.slice(0,java.indexOf("private static native boolean jsEngineLeaveHeld("));
    const body=prefix.slice(prefix.lastIndexOf('@JSBody(params = "why"')).split("script =")[1];
    const js=body.match(/"(?:[^"\\]|\\.)*"/g).map(s=>JSON.parse(s)).join("");
    const hold=vm.runInContext("(function(why){"+js+"})",tctx);
    assert.equal(hold("java.lang.NullPointerException: Cannot invoke registerReloadListener()V on null"),true);
    assert.equal(reports[0].mod,"example mod");
    const saved=JSON.parse(session.get("minecraft.webmods.session"));
    assert.deepEqual(saved.set,{"example.jar":false,"other.jar":true});
    assert.deepEqual(Object.keys(saved.failedMods),["example.jar"]);
});

test("MIXINEXTRAS:EXPRESSION ordinal addresses the outer call independent of definition order",()=>{
    const bridge=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js",import.meta.url),"utf8");
    vm.runInContext(bridge.replace("function extractDefinitions(",
        "globalThis.specs=extractAtSpecs;globalThis.defs=extractDefinitions;function extractDefinitions("),ctx);
    const rt=ctx.EaglerJvmTranslator.createRuntime();
    const host="fixture/Client",manager="fixture/Manager",key="registerReloadListener()V";
    const cp=[null,{tag:9,owner:host,name:"manager",descriptor:"L"+manager+";"},
        {tag:10,owner:manager,name:"registerReloadListener",descriptor:"()V"}];
    const prefix="com/llamalad7/mixinextras/expression/";
    const defs=[{values:{id:"manager",field:["L"+host+";manager:L"+manager+";"]}},
        {values:{id:"register",method:["L"+manager+";"+key]}}];
    const insns=[{op:0xb5,idx:1},{op:0xb4,idx:1},{op:0xb6,idx:2},{op:0xb6,idx:2}];
    for (const definitions of [defs,defs.slice().reverse()]) {
        const meth={annotations:[{internalName:prefix+"Definitions",values:{value:definitions}},
            {internalName:prefix+"Expression",values:{value:["this.manager.register(?)"]}}]};
        const ann={values:{at:[{values:{value:"MIXINEXTRAS:EXPRESSION"}}]}};
        const [at]=ctx.specs(ann,null,ctx.defs(meth,null),"WrapOperation",meth);
        for (const ordinal of [0,1]) assert.deepEqual(Array.from(ctx.matches(rt,{...at,ordinal},insns,cp,null,0,4)),[2+ordinal]);
    }
});
