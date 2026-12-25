import {strict as assert} from "node:assert";
import test from "node:test";
import vm from "node:vm";
import {readFileSync} from "node:fs";

// Use the translator's real bytecode walker and binding code without exposing private functions in the browser.
const context = vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
context.window = context.self = context;
const file = new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
const start = "function serverStart(";
const loopHooks = "function serverLoopHooks(";
const src = readFileSync(file,"utf8");
assert.ok(src.includes(start));
assert.ok(src.includes(loopHooks));
vm.runInContext(src
    .replace(start,"globalThis.bindStartup=serverStart;\n"+start)
    .replace(loopHooks,"globalThis.bindLoopHooks=serverLoopHooks;\n"+loopHooks),context);

const worker = "net/minecraft/client/web/WebWorkerServer";
const owner = "net/minecraft/server/dedicated/DedicatedServer";
const key = "initServer()Z";
const callback = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
const descriptor = "(L"+callback+";)V";
const before = "handler$before";
const after = "handler$after";

function fixture({body=true,first=descriptor,hook=()=>{},badResult=false,launcherOnly=false}={}) {
    const calls=[], warnings=[], unhooked=[];
    const cp = [null,{owner,name:before,descriptor:first},{owner,name:"loadLevel",descriptor:"()V"},
        {owner,name:after,descriptor}];
    const bytes = Uint8Array.of(0x2a,0x2b,0xb7,0,1,0x2a,0xb6,0,2,0x2a,0x2b,0xb7,0,3,0x04,0xac);
    const bindings={};
    const bind = kind => (cls,k,fn)=>{
        assert.equal(cls,worker);
        assert.equal(k,key);
        assert.equal(bindings[kind],undefined);
        bindings[kind]=fn;
    };
    const self = {};
    const rt = {
        _modLoader:launcherOnly?{mixins:{targets:new Set(["net/minecraft/server/Main"])}}:null,
        _engine:{
            own:(cls,k)=>{
                assert.equal(cls,worker);
                assert.equal(k,key);
                return body ? (r,target)=>{
                    assert.equal(r,rt);
                    assert.equal(self,target);
                    calls.push("world");
                    return 1;
                } : null;
            },
            replace:bind("native"),answer:bind("translated"),mixins:{unhooked}
        },
        _resolveClassNoInit(cls) {
            assert.equal(cls,owner);
            return {methodDefs:{[key]:{code:{bytes:launcherOnly?Uint8Array.of(4,0xac):bytes}}},cp};
        },
        newInstance(cls) { assert.equal(cls,callback); return {}; },
        invokeSpecial(target,cls,name,desc,args) {
            if (name==="<init>") {
                assert.equal(cls,callback);
                assert.equal(args[0],"initServer");
                target.value=args[2];
                return;
            }
            assert.equal(cls,owner);
            assert.equal(target,self);
            assert.equal(desc,descriptor);
            calls.push(name);
            hook(name,args[0]);
        },
        invokeVirtual(cir,name) {
            if (name==="isCancelled") return cir.cancelled;
            assert.equal(name,"getReturnValueZ");
            if (badResult) throw Error("invalid result");
            return cir.value;
        }
    };
    const count=context.bindStartup(rt,(message,error)=>warnings.push({message,error}));
    if (launcherOnly) rt._workerServices=target=>{
        assert.equal(target,self);
        calls.push("services");
    };
    return {calls,warnings,unhooked,count,bindings,invoke:route=>bindings[route](rt,self)};
}

for (const route of ["native","translated"]) {
    test(route+" startup delivers a late launcher capture before the world without initServer injections",()=>{
        const f=fixture({launcherOnly:true});
        assert.equal(f.count,0);
        assert.equal(f.invoke(route),1);
        assert.deepEqual(f.calls,["services","world"]);
        assert.deepEqual(f.warnings,[]);
    });
    test(route+" startup dispatches around the world body exactly once",()=>{
        const f=fixture({hook:(name,cir)=>{
            if (name===after) {
                assert.equal(cir.value,1);
                cir.value=0;
            }
        }});
        assert.equal(f.count,2);
        assert.equal(f.invoke(route),0);
        assert.deepEqual(f.calls,[before,"world",after]);
        assert.deepEqual(f.warnings,[]);
    });
    test(route+" cancellation returns the callback value without opening the world",()=>{
        const f=fixture({hook:(_,cir)=>{cir.cancelled=true;cir.value=1;}});
        assert.equal(f.invoke(route),1);
        assert.deepEqual(f.calls,[before]);
        assert.deepEqual(f.warnings,[]);
    });
}

test("all unsupported startup bindings are reported",()=>{
    const f=fixture({body:false});
    assert.equal(f.count,0);
    assert.equal(f.unhooked.length,2);
    assert.equal(f.warnings.length,2);
    assert.deepEqual(f.bindings,{});
    const partial=fixture({first:"(IL"+callback+";)V"});
    assert.equal(partial.count,1);
    assert.equal(partial.unhooked.length,1);
    assert.equal(partial.warnings.length,1);
    assert.equal(partial.invoke("translated"),1);
    assert.deepEqual(partial.calls,["world",after]);
});

test("report callback and result errors even if a world can still open",()=>{
    const f=fixture({badResult:true,hook:name=>{if (name===before) throw Error("bad callback");}});
    assert.equal(f.invoke("translated"),1);
    assert.deepEqual(f.calls,[before,"world",after]);
    assert.deepEqual(f.warnings.map(w=>w.error.message),["bad callback","invalid result"]);
});

function loopFixture({restored=true,startOk=1,hook=()=>{},extraBad=false}={}) {
    const serverCls = "net/minecraft/server/MinecraftServer";
    const ci = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
    const ciDesc = "(L"+ci+";)V";
    const calls = [], warnings = [], unhooked = [];
    const cp = [
        null,
        {owner:serverCls,name:"handler$beforeSetup",descriptor:ciDesc},           // 1
        {owner:serverCls,name:"initServer",descriptor:"()Z"},                     // 2
        {owner:serverCls,name:"handler$afterSetup",descriptor:ciDesc},            // 3
        {owner:serverCls,name:"running",descriptor:"Z"},                          // 4 (getfield)
        {owner:serverCls,name:"handler$inLoop",descriptor:ciDesc},                // 5
        {owner:serverCls,name:"stopped",descriptor:"Z"},                          // 6 (putfield)
        {owner:serverCls,name:"handler$beforeStop",descriptor:ciDesc},            // 7
        {owner:serverCls,name:"stopServer",descriptor:"()V"},                     // 8
        {owner:serverCls,name:"handler$onStop",descriptor:ciDesc},                // 9
        {owner:serverCls,name:"onServerExit",descriptor:"()V"},                   // 10
        {owner:serverCls,name:"handler$badSig",descriptor:"(IL"+ci+";)V"},        // 11
        {owner:serverCls,name:"onServerCrash",descriptor:"(Lnet/minecraft/CrashReport;)V"}, // 12
        {owner:serverCls,name:"handler$inCrash",descriptor:ciDesc},               // 13
    ];
    // Simulate restored Mojang runServer() with startup hooks, loop hook, crash block, and 2 duplicated finally blocks.
    const insns = [
        0xb7,0,1, // handler$beforeSetup (SERVER_STARTING)
        0xb6,0,2, // initServer
        0xb7,0,3, // handler$afterSetup (SERVER_STARTED)
        0xb4,0,4, // getfield running
    ];
    if (extraBad) insns.push(0xb7,0,5); // handler$inLoop
    // finally copy 1
    insns.push(0xb5,0,6, 0xb7,0,7, 0xb6,0,8, 0xb7,0,9, 0xb6,0,10);
    // catch Throwable crash block
    if (extraBad) insns.push(0xb6,0,12, 0xb7,0,13);
    // finally copy 2 (duplicate handlers must not fire twice)
    insns.push(0xb5,0,6, 0xb7,0,7, 0xb6,0,8, 0xb7,0,9, 0xb6,0,10);
    if (extraBad) insns.push(0xb7,0,11);
    insns.push(0xb1); // return

    const startBindings = {}, exitBindings = {};
    const self = {};
    const rt = {
        _engine:{
            restored:(cls,k)=>restored && cls===serverCls && k==="runServer()V",
            own:(cls,k)=>{
                assert.equal(cls,serverCls);
                if (k==="startServerLoop()Z") return (r,t)=>{assert.equal(r,rt);assert.equal(t,self);calls.push("startLoop");return startOk;};
                if (k==="exitServerLoop()V") return (r,t)=>{assert.equal(r,rt);assert.equal(t,self);calls.push("exitLoop");};
                return null;
            },
            replace:(cls,k,fn)=>{
                assert.equal(cls,serverCls);
                if (k==="startServerLoop()Z") startBindings.native=fn;
                else if (k==="exitServerLoop()V") exitBindings.native=fn;
            },
            answer:(cls,k,fn)=>{
                assert.equal(cls,serverCls);
                if (k==="startServerLoop()Z") startBindings.translated=fn;
                else if (k==="exitServerLoop()V") exitBindings.translated=fn;
            },
            mixins:{unhooked},
        },
        _resolveClassNoInit:(cls)=>{
            assert.equal(cls,serverCls);
            return {methodDefs:{"runServer()V":{code:{bytes:Uint8Array.from(insns)}}},cp};
        },
        newInstance:(cls)=>{assert.equal(cls,ci);return {};},
        invokeSpecial:(target,cls,name,desc,args)=>{
            if (name==="<init>") {
                assert.equal(cls,ci);
                assert.equal(args[0],"runServer");
                return;
            }
            assert.equal(cls,serverCls);
            assert.equal(target,self);
            assert.equal(desc,ciDesc);
            calls.push(name);
            hook(name,args[0]);
        },
        invokeVirtual:(obj,name)=>{
            assert.equal(name,"isCancelled");
            return !!obj.cancelled;
        },
    };
    const count = context.bindLoopHooks(rt,(message,error)=>warnings.push({message,error}));
    return {count,calls,warnings,unhooked,startBindings,exitBindings,
        start:(route)=>startBindings[route](rt,self),
        exit:(route)=>exitBindings[route](rt,self)};
}

test("serverLoopHooks is a no-op when MinecraftServer.runServer is not restored",()=>{
    const f = loopFixture({restored:false});
    assert.equal(f.count,0);
    assert.deepEqual(f.startBindings,{});
    assert.deepEqual(f.exitBindings,{});
    assert.deepEqual(f.warnings,[]);
});

for (const route of ["native","translated"]) {
    test(route+" serverLoopHooks replays SERVER_STARTING/SERVER_STARTED and deduplicated shutdown hooks",()=>{
        const f = loopFixture();
        assert.equal(f.count,4);
        assert.equal(f.start(route),1);
        f.exit(route);
        assert.deepEqual(f.calls,["handler$beforeSetup","startLoop","handler$afterSetup","handler$beforeStop","exitLoop","handler$onStop"]);
        assert.deepEqual(f.warnings,[]);
    });
    test(route+" serverLoopHooks skips afterInit when startServerLoop fails or beforeInit cancels",()=>{
        const failed = loopFixture({startOk:0});
        assert.equal(failed.start(route),0);
        assert.deepEqual(failed.calls,["handler$beforeSetup","startLoop"]);
        const cancelled = loopFixture({hook:(name,ciObj)=>{if (name==="handler$beforeSetup") ciObj.cancelled=true;}});
        assert.equal(cancelled.start(route),0);
        assert.deepEqual(cancelled.calls,["handler$beforeSetup"]);
    });
}

test("serverLoopHooks reports unhooked loop, crash, and unsupported-signature handlers",()=>{
    const f = loopFixture({extraBad:true});
    assert.equal(f.count,4);
    assert.equal(f.unhooked.length,3);
    assert.equal(f.warnings.length,3);
});
