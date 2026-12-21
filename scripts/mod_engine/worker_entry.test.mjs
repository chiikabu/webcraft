import {strict as assert} from "node:assert";
import test from "node:test";
import vm from "node:vm";
import {readFileSync} from "node:fs";

// Exercise the translated instructions, including the branches around cancellation.
// Access the private binding only in the test context.
const file=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
const src=readFileSync(file,"utf8");
const start="function startWorkerMods(";
assert.ok(src.includes(start));
const script=new vm.Script(src.replace(start,"globalThis.launch=startWorkerMods;\n"+start));
const owner="net/minecraft/server/Main", key="main([Ljava/lang/String;)V";
const callback="org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
const args="[Ljava/lang/String;";
const desc="(L"+callback+";)V",full="("+args+"L"+callback+";)V";
const settings="net/minecraft/server/dedicated/DedicatedServerSettings";

function fixture({cancel=false,fail=false}={}) {
    const ctx=vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
    ctx.self=ctx.window=ctx;
    script.runInContext(ctx);
    const engine={table:{allocs:[],strings:[],classes:[]},keepStandIns:true,classBytes:()=>null,ported:{}};
    const rt=ctx.EaglerJvmTranslator.createRuntime({engine});
    const seen=[];
    rt.registerNativeClass(callback,{superName:"java/lang/Object",methods:{
        "<init>(Ljava/lang/String;Z)V"(id,canCancel) {
            assert.equal(rt.asJsString(id),"main");
            this.canCancel=canCancel;
        },
        "isCancelled()Z"() { return this.cancelled ? 1 : 0; }
    }});
    const method=(name,descriptor,target=owner)=>({tag:10,name,descriptor,owner:target});
    const cp=[null,method("bootStrap","()V","net/minecraft/server/Bootstrap"),
        method("handler$first",desc),{tag:7,name:callback},{tag:8,value:"main"},
        method("<init>","(Ljava/lang/String;Z)V",callback),method("handler$second",full),
        method("isCancelled","()Z",callback),method("handler$last",full),{tag:7,name:settings},
        method("timer","()V","fixture/Desktop")];
    const bytes=Uint8Array.of(
        0xb8,0,1,                             // original bootstrap
        1,0xb8,0,2,                           // handler with an unused CallbackInfo
        0xb8,0,10,                            // original desktop code
        0xbb,0,3,0x59,0x13,0,4,4,0xb7,0,5,    // new CallbackInfo("main",true)
        0x3a,40,0x2a,0x19,40,0xb8,0,6,
        0x19,40,0xb6,0,7,0x99,0,4,0xb1,      // return if cancelled
        0x2a,1,0xb8,0,8,                      // final handler
        0xbb,0,9,0x57,0xb1);                  // desktop settings
    const code={bytes,maxStack:4,maxLocals:41,exceptionTable:[]};
    const methods=[{name:"main",descriptor:"("+args+")V",accessFlags:9,code},
        ...[2,6,8].map(i=>({...cp[i],accessFlags:10,code:null}))];
    const c=rt.defineClass({name:owner,superName:"java/lang/Object",interfaces:[],accessFlags:1,
        fields:[],cp,methods});
    c._fromMcPack=true;
    c.methods["handler$first"+desc]=ci=>{
        assert.equal(ci,null);
        seen.push("first");
        if (fail) throw Error("handler failure");
    };
    let passedArgs;
    c.methods["handler$second"+full]=(array,ci)=>{
        seen.push("second");
        assert.equal(array.length,0);
        assert.equal(ci.canCancel,1);
        ci.cancelled=cancel;
        passedArgs=array;
    };
    c.methods["handler$last"+full]=(array,ci)=>{
        assert.equal(array,passedArgs);
        assert.equal(ci,null);
        seen.push("last");
    };
    const mixins={targets:new Set([owner]),launcher:[key,key,"=1+2=1+16=3"]};
    return {rt,seen,c,cp,bytes,mixins,hooks:rt._engine.mixins,run:(start=()=>{})=>ctx.launch(rt,mixins,start)};
}

function atValidation(opts) {
    const f=fixture(opts);
    f.cp[10]={tag:10,name:"validate",descriptor:"()V",owner:"net/minecraft/server/Bootstrap"};
    return f;
}

test("registration setup precedes entrypoints and ordinary initialization still follows them",()=>{
    const f=atValidation();
    f.run(()=>f.seen.push("register"));
    assert.deepEqual(f.seen,["first","register","second","last"]);
    assert.equal(f.hooks.left.length,0);
    assert.equal(f.hooks.placed.length,2);
});

test("only the exact static validation call moves its preceding injection before entrypoints",()=>{
    for (const change of [
        f=>f.cp[10].owner="fixture/Other",f=>f.cp[10].descriptor="()Z",
        f=>f.cp[10].name="check",f=>f.bytes[7]=0xb6
    ]) {
        const f=atValidation();
        change(f);
        f.run(()=>f.seen.push("register"));
        assert.deepEqual(f.seen,["register","first","second","last"]);
    }
});

test("registration runs once when no launcher callbacks apply",()=>{
    for (const noTarget of [true,false]) {
        const f=fixture();
        if (noTarget) f.mixins.targets.clear();
        else f.mixins.launcher[2]="=23";
        f.run(()=>f.seen.push("register"));
        assert.deepEqual(f.seen,["register"]);
    }
});

test("an explicitly dropped Main transform still starts mods before the worker freeze guard",()=>{
    const f=fixture();
    f.mixins.launcher=null;
    f.mixins.dropped=[{target:"net.minecraft.server.Main"}];
    f.run(()=>f.seen.push("register"));
    assert.deepEqual(f.seen,["register"]);
    assert.equal(f.hooks.left.length,1);
});

test("failed setup stops registration and failed registration stops later callbacks",()=>{
    let f=atValidation({fail:true});
    assert.throws(()=>f.run(()=>f.seen.push("register")),/handler failure/);
    assert.deepEqual(f.seen,["first"]);
    f=atValidation();
    assert.throws(()=>f.run(()=>{throw Error("registration failed");}),/registration failed/);
    assert.deepEqual(f.seen,["first"]);
});

function withDirectory({load=24,arg=0x2a}={}) {
    const f=fixture(),{c,cp,bytes,mixins}=f;
    const disco="com/mojang/authlib/services/MinecraftServicesDiscoveryService";
    cp.push({tag:7,name:"java/io/File"},
        {tag:10,owner:"joptsimple/OptionSet",name:"valueOf",descriptor:"(Ljoptsimple/OptionSpec;)Ljava/lang/Object;"},
        {tag:7,name:"java/lang/String"},
        {tag:10,owner:"java/io/File",name:"<init>",descriptor:"(Ljava/lang/String;)V"},
        {tag:9,owner:"java/net/Proxy",name:"NO_PROXY",descriptor:"Ljava/net/Proxy;"},
        {tag:10,owner:disco,name:"create",descriptor:"(Ljava/net/Proxy;)L"+disco+";"},
        {tag:10,owner:"net/minecraft/server/Services",name:"create",
            descriptor:"(L"+disco+";Ljava/io/File;)Lnet/minecraft/server/Services;"});
    c.methodDefs[key].code.bytes=Uint8Array.of(...bytes.slice(0,-1),
        0xbb,0,11,0x59,0x19,18,0x19,11,0xb6,0,12,0xc0,0,13,
        arg,1,0xb8,0,8,
        0xb7,0,14,0x3a,24,0xb2,0,15,0xb8,0,16,0x19,load,0xb8,0,17,0x3a,25,0xb1);
    mixins.launcher[2]="=1+2=1+16=8+3=8";
    return f;
}

test("run argument-only handlers at the server directory boundary with no desktop setup",()=>{
    const f=withDirectory();
    f.run();
    assert.deepEqual(f.seen,["first","second","last","last"]);
    assert.equal(f.hooks.left.length,0);
    assert.equal(f.hooks.placed.length,3);
});

test("a different path, factory, cast, constructor or captured desktop local remains unplaced",()=>{
    for (const f of [withDirectory({load:23}),withDirectory({arg:0x2b}),
        ...[11,12,13,14,17].map(i=>{
            const test=withDirectory();
            test.cp[i].name="other";
            return test;
        })]) {
        f.run();
        assert.deepEqual(f.seen,["first","second","last"]);
        assert.equal(f.hooks.left.length,1);
    }
});

function withServices({load=25,store=0x3a,factory="create",fail=false}={}) {
    const f=fixture(),{rt,c,cp,bytes,mixins,seen}=f;
    const services="net/minecraft/server/Services",type="L"+services+";";
    const desc="(L"+callback+";"+type+")V",name="handler$withLocal";
    cp.push({tag:10,owner:services,name:factory,
        descriptor:"(Lcom/mojang/authlib/services/MinecraftServicesDiscoveryService;Ljava/io/File;)"+type},
        {tag:10,owner,name,descriptor:desc});
    c.methodDefs[name+desc]={name,descriptor:desc,accessFlags:10,code:null};
    c.methods[name+desc]=(ci,value)=>{
        assert.equal(ci,null);
        if (fail) throw Error("service callback failure");
        seen.push(value);
    };
    c.methodDefs[key].code.bytes=Uint8Array.of(...bytes.slice(0,-1),
        0xb8,0,11,store,25,1,0x19,load,0xb8,0,12,0xb1);
    mixins.launcher[2]="=1+2=1+16=4+3=1";
    rt.registerNativeClass("fixture/Server",{superName:"java/lang/Object",methods:{
        ["services()"+type](){return this.current;}
    }});
    return {...f,deliver:current=>rt._workerServices({__cls:"fixture/Server",current})};
}

test("captured Services comes from each worker and remains unverified until the callback runs",()=>{
    const f=withServices();
    f.run();
    assert.deepEqual(f.seen,["first","second","last"]);
    assert.equal(f.hooks.left.length,0);
    const counts=()=>Object.values(f.hooks.bytecodeOnly);
    assert.deepEqual(counts(),[0]);
    assert.throws(()=>f.deliver(null),/Missing worker/);
    assert.deepEqual(counts(),[0]);
    for (const world of [1,2]) {
        const current={__cls:"net/minecraft/server/Services",world};
        f.deliver(current);
        assert.equal(f.seen.at(-1),current);
        assert.deepEqual(counts(),[world]);
    }
});

test("service captures reject unrelated factories, locals, primitive stores and failing callbacks",()=>{
    for (const options of [{load:24},{store:0x36},{factory:"other"}]) {
        const f=withServices(options);
        f.run();
        assert.equal(f.hooks.left.length,1);
        assert.equal(f.rt._workerServices,undefined);
    }
    const f=withServices({fail:true});
    f.run();
    assert.throws(()=>f.deliver({__cls:"net/minecraft/server/Services"}),/service callback failure/);
    assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
});

test("worker executes the injected handlers in order without executing the desktop launcher",()=>{
    const f=fixture();
    f.run();
    assert.deepEqual(f.seen,["first","second","last"]);
    assert.equal(f.hooks.left.length,0);
    assert.equal(f.hooks.placed.length,2);
});

test("a cancelled callback stops the remaining handlers and fails startup",()=>{
    const f=fixture({cancel:true});
    assert.throws(f.run,/cancelled/);
    assert.deepEqual(f.seen,["first","second"]);
});

test("an exception from a launcher handler fails startup",()=>{
    const f=fixture({fail:true});
    assert.throws(f.run,/handler failure/);
    assert.deepEqual(f.seen,["first"]);
});

test("instructions outside the boundary and edits needing desktop locals stay visible",()=>{
    for (const change of [
        f=>{ f.bytes[4]=0xb6; },                       // not a static handler
        f=>{ f.cp[2].owner="fixture/Other"; },
        f=>{ f.cp[2].descriptor="(I)V"; },
        f=>{ f.mixins.launcher[2]="=1+3+16=3"; }    // includes a desktop instruction
    ]) {
        const f=fixture();
        change(f);
        f.run();
        assert.deepEqual(f.seen,["second","last"]);
        assert.equal(f.hooks.left.length,1);
    }
    const f=fixture();
    f.mixins.launcher[2]="=1+2=1-1+16=1+2";
    f.run();
    assert.equal(f.hooks.left.length,2);
    assert.deepEqual(f.seen,["first","second","last"]);
});

test("unsupported local reads and branches cannot escape the injected block",()=>{
    for (const change of [
        b=>{ b[23]=39; }, // aload of an unavailable desktop local
        b=>{ b[22]=0x15; }, // iload
        b=>{ b[b.indexOf(0x99)+2]=50; },
        b=>{ b[b.indexOf(0x99)+2]=2; }
    ]) {
        const f=fixture();
        change(f.bytes);
        f.run();
        assert.deepEqual(f.seen,["first"]);
        assert.equal(f.hooks.left.length,1);
    }
});

test("missing transforms, anchors or instruction counts fail explicitly",()=>{
    for (const change of [
        f=>{ f.mixins.launcher=null; },
        f=>{ f.c._fromMcPack=false; },
        f=>{ f.cp[1].name="missing"; },
        f=>{ f.cp[9].name="fixture/Other"; },
        f=>{ f.mixins.launcher[2]="=1+2=1+16=4"; },
        f=>{ f.mixins.launcher[2]="=1+2=1+16=3+"; }
    ]) {
        const f=fixture();
        change(f);
        assert.throws(f.run,/launcher|bootstrap/i);
        assert.deepEqual(f.seen,[]);
    }
    const f=fixture();
    f.mixins.targets.clear();
    f.run();
    assert.deepEqual(f.seen,[]);
});

const worker="net/minecraft/client/web/WebWorkerServer";
const source="net/minecraft/world/level/storage/LevelStorageSource";
const access="L"+source+"$LevelStorageAccess;", error="Ljava/lang/Exception;";
const shape=t=>"("+t+")"+t;
const warning="(Ljava/lang/String;Ljava/lang/Throwable;)V";

function withStorage({cancel=false,change=()=>{}}={}) {
    const f=fixture({cancel}),{rt,cp,bytes,c,mixins}=f;
    cp.push({tag:10,owner:"java/io/File",name:"toPath",descriptor:"()Ljava/nio/file/Path;"},
        {tag:10,owner:source,name:"createDefault",descriptor:"(Ljava/nio/file/Path;)L"+source+";"});
    // Move the two callbacks with a cancellation check in front of the storage factory.
    const code=c.methodDefs[key].code;
    code.bytes=Uint8Array.of(...bytes.slice(0,10),...bytes.slice(-5,-1),0x19,24,0xb6,0,11,
        ...bytes.slice(10,-5),0xb8,0,12,0x3a,29,0xb1);
    mixins.launcher[2]="=1+2=5+16=3";
    rt._engine.replace=(who,method,handler)=>{
        assert.equal(who,worker);
        assert.equal(method,"beforeWorldStorage()V");
        assert.equal(f.prepare,undefined);
        f.prepare=()=>handler(rt,null);
    };
    change({cp,b:code.bytes,c});
    return f;
}

test("the pre-storage launcher callbacks wait for the first open and run once per worker",()=>{
    const f=withStorage();
    f.run(()=>f.seen.push("register"));
    assert.deepEqual(f.seen,["register","first"]);
    assert.equal(f.hooks.left.length,0);
    assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
    f.prepare();
    f.prepare();
    assert.deepEqual(f.seen,["register","first","second","last"]);
    assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[1]);
});

test("a cancelled or throwing launcher cannot be bypassed by opening another world",()=>{
    for(const cancel of [false,true]){
        const f=withStorage({cancel});
        if(!cancel)f.c.methods["handler$last"+full]=()=>{f.seen.push("thrown");throw Error("storage error");};
        f.run();
        for(let i=0;i<2;i++)assert.throws(f.prepare,cancel?/cancelled/:/storage error/);
        assert.deepEqual(f.seen,cancel?["first","second"]:["first","second","thrown"]);
        assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
    }
});

test("pre-storage dispatch requires a proven site and an independent callback",()=>{
    for(const change of [
        ({cp})=>{cp[11].owner="fixture/File";},
        ({cp})=>{cp[12].name="other";},
        ({cp})=>{cp[12].descriptor="()L"+source+";";},
        ({b})=>{b[b.length-6]=0xb6;},
        ({b})=>{b[b.length-3]=0x19;},
        ({b})=>{b[32]=24;} // read the desktop File local
    ]){
        const f=withStorage({change});
        f.run();
        assert.equal(f.prepare,undefined);
        assert.equal(f.hooks.left.length,1);
        assert.deepEqual(f.seen,["first"]);
    }
});

function withWorld({cancel=false,fail="",change=()=>{}}={}) {
    const f=fixture(),{rt,c,cp,bytes,mixins,seen}=f,code=c.methodDefs[key].code;
    const handlers=new Map();
    rt._engine.replace=(who,key,fn)=>{
        assert.equal(who,worker);
        assert.equal(handlers.has(key),false);
        handlers.set(key,value=>fn(rt,null,value));
    };
    const on=(name,descriptor,fn)=>{
        cp.push({tag:10,owner,name,descriptor});
        c.methodDefs[name+descriptor]={name,descriptor,accessFlags:10,code:null};
        c.methods[name+descriptor]=fn;
    };
    cp.push({tag:10,owner:source,name:"validateAndCreateAccess",descriptor:"(Ljava/lang/String;)"+access});
    on("modifyExpressionValue$open",shape(access),value=>{
        if (fail==="open") throw Error("open failed");
        seen.push(["opened",value]);
        return value.next;
    });
    on("modifyExpressionValue$record",shape(access),value=>{
        seen.push(["recorded",value]);
        return value;
    });
    const pack="("+args+"L"+callback+";"+error+")V";
    cp.push({tag:10,owner,name:"loadOrCreateConfig",descriptor:"()Lnet/minecraft/server/WorldLoader$InitConfig;"},
        {tag:7,name:"net/minecraft/server/WorldStem"},
        {tag:9,owner,name:"LOGGER",descriptor:"Lorg/slf4j/Logger;"});
    on("handler$pack",pack,(array,ci,value)=>{
        assert.equal(array.length,0);
        assert.equal(ci.canCancel,1);
        seen.push(["pack",value]);
        if (fail==="pack") throw Error("pack failed");
        ci.cancelled=cancel;
    });
    cp.push({tag:11,owner:"org/slf4j/Logger",name:"warn",descriptor:warning});
    const opening=[...bytes.slice(0,-1),0xb6,0,11,0xb8,0,12,0xb8,0,13,0x3a,30];
    const config=[0xb8,0,14,0xc0,0,15,0x3a,34];
    code.bytes=Uint8Array.of(...opening,...config,0xa7,0,49,
        0x3a,35,0xb2,0,16,0x13,0,4,0x19,35,   // catch, LOGGER, string, exception
        0xbb,0,3,0x59,0x13,0,4,4,0xb7,0,5,
        0x3a,40,0x2a,0x19,40,0x19,35,0xb8,0,17,
        0x19,40,0xb6,0,7,0x99,0,4,0xb1,       // cancel
        0xb9,0,18,3,0,0xb1,0xb1);
    const endPc=opening.length+config.length;
    code.maxStack=7;
    assert.equal(endPc+code.bytes[endPc+2],code.bytes.length-1);
    const h={startPc:opening.length,endPc,handlerPc:endPc+3,catchType:"java/lang/Exception"};
    code.exceptionTable=[h];
    mixins.launcher[2]="=1+2=1+16=3+2=9+14=3";
    change({cp,h,b:code.bytes,p:h.handlerPc});
    return {...f,handlers,open:value=>handlers.get("worldAccess"+shape(access))(value),
        report:value=>handlers.get("packLoadFailure"+shape(error))(value)};
}

test("worker applies chained storage expressions exactly once per open and only at the real boundary",()=>{
    const f=withWorld();
    f.run();
    assert.equal(f.hooks.left.length,0);
    assert.equal(f.handlers.size,2);
    assert.deepEqual(f.seen,["first","second","last"]);
    assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
    for (const world of [1,2]) {
        const value={world,next:{world}};
        assert.equal(f.open(value),value.next);
        assert.deepEqual(f.seen.slice(-2),[["opened",value],["recorded",value.next]]);
        assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[world]);
    }
    assert.equal(f.hooks.packFailures,0);
});

test("a pack callback sees the caught exception and cannot turn startup failure into success",()=>{
    for (const cancel of [false,true]) {
        const f=withWorld({cancel});
        f.run();
        const e=f.rt.makeException("java/lang/Exception","bad pack");
        assert.equal(f.report(e),e);
        assert.equal(f.seen.at(-1)[0],"pack");
        assert.equal(f.seen.at(-1)[1],e);
        assert.equal(f.hooks.packFailures,1);
        assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
    }
});

test("launcher errors propagate without credit for a failed or empty dispatch",()=>{
    for (const fail of ["open","pack"]) {
        const f=withWorld({fail});
        f.run();
        assert.throws(()=>fail==="open"?f.open({}):f.report({}),new RegExp(fail+" failed"));
        assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
        assert.equal(f.hooks.packFailures,0);
    }
    const f=withWorld();
    f.run();
    assert.equal(f.open({next:null}),null);
    assert.deepEqual(Object.values(f.hooks.bytecodeOnly),[0]);
});

test("storage expressions reject a different source, store, handler type, owner or partial chain",()=>{
    for (const change of [
        ({cp})=>{cp[11].name="different";},
        ({cp})=>{cp[12].descriptor="()V";},
        ({cp})=>{cp[13].owner="fixture/Other";},
        ({cp})=>{cp[13].name="handler$other";},
        ({b,h})=>{b[h.startPc-2]=0x36;}
    ]) {
        const f=withWorld({change});
        f.run();
        assert.equal(f.hooks.left.length,1);
        assert.equal(f.handlers.has("worldAccess"+shape(access)),false);
        assert.equal(f.handlers.size,1);
    }
});

test("unrelated warnings, wrong catch ranges, incorrect locals and non-pack errors stay unplaced",()=>{
    for (const change of [
        ({h})=>{h.catchType="java/io/IOException";},
        ({h})=>{h.startPc+=3;},
        ({h})=>{h.endPc=h.startPc+3;},
        ({h})=>{h.handlerPc++;},
        ({cp})=>{cp[14].name="other";},
        ({cp})=>{cp[15].name="other/Stem";},
        ({cp})=>{cp[16].owner="other/Logger";},
        ({cp})=>{cp[18].name="error";},
        ({b,p})=>{b[p+1]=34;},
        ({b,p})=>{b[p+9]=34;},
        ({b,p})=>{b[p+27]=34;}
    ]) {
        const f=withWorld({change});
        f.run();
        assert.equal(f.hooks.left.length,1,String(change));
        assert.equal(f.handlers.has("packLoadFailure"+shape(error)),false);
        assert.equal(f.handlers.size,1);
    }
});
