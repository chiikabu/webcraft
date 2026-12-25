import assert from "node:assert/strict";
import {createReadStream,readFileSync} from "node:fs";
import {createInterface} from "node:readline";
import test from "node:test";
import vm from "node:vm";
import {deflateSync} from "node:zlib";

const source=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url),"utf8");
const allocation="const m=engineMods({side,table:p.table,jars:p.jars,";
assert.equal(source.split(allocation).length,2);
const script=new vm.Script(source.replace(allocation,allocation.replace("engineMods(","testEngine(")));
const first=["BOOT",5,1,0xfe,0xdc,0xba,0x98,0x76,0x01];
const second=["BOOT",5,2,0xff,0xdc,0xba,0x98,0x76,0x01];
const parts={table:"table",classes:"classes",mixins:"mixins",wasm:"wasm"};

// Exercise the production download and load sequencing. Replace the Wasm
// instance at the module boundary to control failure before and after attach.
function fixture(failure) {
    const events=[],reports=[];
    let millis=0x017698badcfe;
    const module={instance:{exports:{}}};
    const runtime={load:async()=>{events.push("wasm"); return module;}};
    const context=vm.createContext({
        TextEncoder,TextDecoder,console:{warn(){},log(){},error(){}},Response,ReadableStream,
        DecompressionStream,URL,performance,setTimeout,clearTimeout,atob,btoa,Uint8Array,
        postMessage:({ch,dat,__webcraftModFailure:issue})=>{
            if (issue) reports.push({...issue});
            else events.push([ch,...new Uint8Array(dat)]);
        },
        fetch:async url=>new Response("{}",{status:url===failure ? 404 : 200}),
        TeaVM:{wasmGC:runtime},
        Date:class extends Date { static now(){return millis;} },
        testEngine:({onError})=>({
            attach(){events.push("attached");},configs(){return 0;},runtime:{},
            load(){
                events.push("load"); millis++;
                if (failure==="load") throw Error("broken class");
                if (failure==="init") {
                    for(let i=0;i<300;i++) onError("example","Entrypoint main",{
                        __cls:"java/lang/IllegalStateException",
                        cause:{__cls:"java/io/IOException",detailMessage:"bad data"}
                    });
                    return [{name:"Missing requirement",version:"4",runtimeStatus:"inactive",runtimeReason:"Needs a library"}];
                }
                return [];
            }
        })
    });
    context.self=context;
    script.runInContext(context);
    return {events,reports,module,runtime,begin:worker=>context.EaglerJvmTranslator.engineBegin({worker,parts})};
}

test("the mod worker reports downloads and class loading but never transport readiness",async()=>{
    const {events,reports,begin,runtime,module}=fixture();
    assert.equal((await begin(true)).wasm,"wasm");
    assert.deepEqual(events,[first]);
    assert.equal(await runtime.load("wasm"),module);
    assert.deepEqual(events,[first,"wasm","attached","load",second]);
    assert.deepEqual(reports,[]);
});

test("worker failures prevent reporting the affected phase",async()=>{
    const download=fixture("mixins");
    await assert.rejects(download.begin(true),/HTTP 404/);
    assert.deepEqual(download.events,[]);
    assert.equal(download.reports.length,1);
    assert.equal(download.reports[0].stage,"Preparing mods");
    assert.match(download.reports[0].detail,/mixins: HTTP 404/);
    const start=fixture("load");
    await start.begin(true);
    await assert.rejects(start.runtime.load("wasm"),/broken class/);
    assert.deepEqual(start.events,[first,"wasm","attached","load"]);
    assert.deepEqual(start.reports,[{side:"server",mod:"Mod loader",version:"",stage:"Starting mod engine",detail:"broken class"}]);
    const page=fixture();
    assert.equal(await page.begin(false),null);
    assert.deepEqual(page.events,[]);
    assert.deepEqual(page.reports,[]);
});

test("server failures include causes, stay out of BOOT and repeat only once",async()=>{
    const {begin,events,runtime,reports}=fixture("init");
    await begin(true);
    await runtime.load("wasm");
    assert.deepEqual(events,[first,"wasm","attached","load",second]);
    assert.deepEqual(reports,[
        {side:"server",mod:"example",version:"",stage:"Entrypoint main",
            detail:"java.lang.IllegalStateException [caused by java.io.IOException: bad data]"},
        {side:"server",mod:"Missing requirement",version:"4",stage:"Checking requirements",detail:"Needs a library"}
    ]);
});

test("the transport forwards an error once and keeps ordinary messages working",()=>{
    const java=readFileSync(new URL("../../target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerTransport.java",import.meta.url),"utf8");
    const start=java.indexOf('"worker.onmessage = function(e) {"');
    const end=java.indexOf("private static native void attach(",start);
    assert.ok(start>0&&end>start);
    const script=java.slice(start,end).match(/"(?:[^"\\]|\\.)*"/g).map(x=>JSON.parse(x)).join("");
    const worker={},issues=[],packets=[];
    vm.runInNewContext(script,{worker,window:{MinecraftWeb:{modFailure:issue=>issues.push(issue)}},
        handler:(ch,dat)=>packets.push([ch,dat])});
    const issue={mod:"example",side:"server",detail:"I/O error"};
    worker.onmessage({data:{__webcraftModFailure:issue}});
    worker.onmessage({data:{ch:"BOOT",dat:7}});
    worker.onmessage({data:{ch:"DATA",dat:8}});
    assert.deepEqual(issues,[issue]);
    assert.deepEqual(packets,[["BOOT",7],["DATA",8]]);
});

test("client-only and support-library mod sets skip server mod engine while content mods enable it",()=>{
    function makeMiniJar(modJson) {
        const name=Buffer.from("fabric.mod.json","utf8");
        const data=Buffer.from(JSON.stringify(modJson),"utf8");
        const lfh=Buffer.alloc(30+name.length);
        lfh.writeUInt32LE(0x04034b50,0); lfh.writeUInt16LE(20,4);
        lfh.writeUInt32LE(data.length,18); lfh.writeUInt32LE(data.length,22);
        lfh.writeUInt16LE(name.length,26); name.copy(lfh,30);
        const cdh=Buffer.alloc(46+name.length);
        cdh.writeUInt32LE(0x02014b50,0); cdh.writeUInt16LE(20,4); cdh.writeUInt16LE(20,6);
        cdh.writeUInt32LE(data.length,20); cdh.writeUInt32LE(data.length,24);
        cdh.writeUInt16LE(name.length,28); name.copy(cdh,46);
        const eocd=Buffer.alloc(22);
        eocd.writeUInt32LE(0x06054b50,0); eocd.writeUInt16LE(1,8); eocd.writeUInt16LE(1,10);
        eocd.writeUInt32LE(cdh.length,12); eocd.writeUInt32LE(lfh.length+data.length,16);
        return new Uint8Array(Buffer.concat([lfh,data,cdh,eocd]));
    }
    const ctx=vm.createContext({TextEncoder,TextDecoder,console:{warn(){},log(){},error(){}},Uint8Array,URL,performance});
    ctx.self=ctx;
    new vm.Script(source).runInContext(ctx);
    const {engineJarsNeedServer,createRuntime}=ctx.EaglerJvmTranslator;
    const fapi={filename:"fabric-api-0.169.0+26.3.jar",bytes:makeMiniJar({schemaVersion:1,id:"fabric-api",version:"0.169.0",environment:"*",depends:{minecraft:"26.3"}})};
    const xaero={filename:"xaerominimap-26.3.jar",bytes:makeMiniJar({schemaVersion:1,id:"xaerominimap",version:"26.6.3",environment:"*",depends:{minecraft:"26.3"}})};
    const zoom={filename:"zoomify-26.3.jar",bytes:makeMiniJar({schemaVersion:1,id:"zoomify",version:"2.0",environment:"client",depends:{minecraft:"26.3"}})};
    const way={filename:"waystones-26.3.jar",bytes:makeMiniJar({schemaVersion:1,id:"waystones",version:"26.3.0",environment:"*",depends:{minecraft:"26.3"}})};
    assert.equal(engineJarsNeedServer([fapi]),false);
    assert.equal(engineJarsNeedServer([fapi,xaero,zoom]),false);
    assert.equal(engineJarsNeedServer([fapi,xaero,way]),true);
    // DedicatedServer assignability for WebWorkerServer in server-alone mode
    const rt=createRuntime();
    rt.registerNativeClass("net/minecraft/server/MinecraftServer",{superName:"java/lang/Object"});
    rt.registerNativeClass("net/minecraft/server/dedicated/DedicatedServer",{superName:"net/minecraft/server/MinecraftServer"});
    rt.registerNativeClass("net/minecraft/client/web/WebWorkerServer",{superName:"net/minecraft/server/MinecraftServer"});
    assert.equal(rt._isAssignableFrom("net/minecraft/client/web/WebWorkerServer","net/minecraft/server/dedicated/DedicatedServer"),false);
    rt._workerIsDedicatedServer=true;
    rt._invalidateCaches(false);
    assert.equal(rt._isAssignableFrom("net/minecraft/client/web/WebWorkerServer","net/minecraft/server/dedicated/DedicatedServer"),true);

    // Regression: bundled Fabric API satisfies content mod dependency on server fast-path check
    const bundledFapi={filename:"fabric-api.jar",bundled:true,bytes:makeMiniJar({schemaVersion:1,id:"fabric-api",version:"0.169.0",environment:"*",depends:{minecraft:"26.3"}})};
    const depContent={filename:"my-blocks-1.0.jar",bytes:makeMiniJar({schemaVersion:1,id:"my_blocks",version:"1.0.0",environment:"*",depends:{minecraft:"26.3","fabric-api":"*"}})};
    assert.equal(engineJarsNeedServer([depContent,bundledFapi]),true);
    assert.equal(engineJarsNeedServer([xaero,bundledFapi]),false);

    // Regression: nested JiJ server content mod inside a library bundle enables server mod engine
    function makeZip(entries) {
        const parts=[], cds=[];
        let off=0;
        for (const [entryName, rawBytes] of entries) {
            const name=Buffer.from(entryName,"utf8");
            const data=Buffer.isBuffer(rawBytes)?rawBytes:Buffer.from(rawBytes);
            const lfh=Buffer.alloc(30+name.length);
            lfh.writeUInt32LE(0x04034b50,0); lfh.writeUInt16LE(20,4);
            lfh.writeUInt32LE(data.length,18); lfh.writeUInt32LE(data.length,22);
            lfh.writeUInt16LE(name.length,26); name.copy(lfh,30);
            const cdh=Buffer.alloc(46+name.length);
            cdh.writeUInt32LE(0x02014b50,0); cdh.writeUInt16LE(20,4); cdh.writeUInt16LE(20,6);
            cdh.writeUInt32LE(data.length,20); cdh.writeUInt32LE(data.length,24);
            cdh.writeUInt16LE(name.length,28); cdh.writeUInt32LE(off,42); name.copy(cdh,46);
            parts.push(lfh,data); cds.push(cdh); off+=lfh.length+data.length;
        }
        const cdBuf=Buffer.concat(cds);
        const eocd=Buffer.alloc(22);
        eocd.writeUInt32LE(0x06054b50,0); eocd.writeUInt16LE(entries.length,8); eocd.writeUInt16LE(entries.length,10);
        eocd.writeUInt32LE(cdBuf.length,12); eocd.writeUInt32LE(off,16);
        return new Uint8Array(Buffer.concat([...parts,cdBuf,eocd]));
    }
    const nestedSrvBytes=makeMiniJar({schemaVersion:1,id:"nested_content",version:"1.0.0",environment:"server",depends:{minecraft:"26.3"}});
    const archBundle={filename:"architectury-bundle.jar",bytes:makeZip([
        ["fabric.mod.json",JSON.stringify({schemaVersion:1,id:"architectury",version:"15.0.0",environment:"*",depends:{minecraft:"26.3"},jars:[{file:"META-INF/jars/nested.jar"}]})],
        ["META-INF/jars/nested.jar",Buffer.from(nestedSrvBytes)]
    ])};
    assert.equal(engineJarsNeedServer([archBundle]),true);

    // Regression: explicit environment:"server" mod with fabric-*-v1 ID is NOT misclassified as Fabric API
    const fabricHouses={filename:"fabric-houses-v1.jar",bytes:makeMiniJar({schemaVersion:1,id:"fabric-houses-v1",version:"1.0.0",environment:"server",depends:{minecraft:"26.3"}})};
    assert.equal(engineJarsNeedServer([fabricHouses]),true);
    const fabricHousesCommon={filename:"fabric-houses-v1-common.jar",bytes:makeMiniJar({schemaVersion:1,id:"fabric-houses-v1",version:"1.0.0",environment:"*",depends:{minecraft:"26.3"}})};
    assert.equal(engineJarsNeedServer([fabricHousesCommon]),true);
});

test("ImageReader destination read honors negative destination offsets and subsampling",()=>{
    const bridgeSrc=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js",import.meta.url),"utf8");
    const ctx=vm.createContext({TextEncoder,TextDecoder,console:{warn(){},log(){},error(){}},Uint8Array,Int8Array,Int32Array,Uint32Array,DataView,ArrayBuffer,URL,performance});
    ctx.self=ctx;
    new vm.Script(source).runInContext(ctx);
    new vm.Script(bridgeSrc).runInContext(ctx);
    const rt=ctx.EaglerJvmTranslator.createRuntime();
    // Build a valid 3x1 RGBA PNG: [Red, Green, Blue]
    function crc32(buf){
        let c=0xffffffff;
        for(let i=0;i<buf.length;i++){c^=buf[i];for(let k=0;k<8;k++)c=(c>>>1)^(c&1?0xedb88320:0);}
        return (c^0xffffffff)>>>0;
    }
    function chunk(type,data){
        const t=Buffer.from(type,"ascii");
        const len=Buffer.alloc(4); len.writeUInt32BE(data.length,0);
        const body=Buffer.concat([t,data]);
        const crc=Buffer.alloc(4); crc.writeUInt32BE(crc32(body),0);
        return Buffer.concat([len,body,crc]);
    }
    const ihdr=Buffer.alloc(13);
    ihdr.writeUInt32BE(3,0); ihdr.writeUInt32BE(1,4); ihdr[8]=8; ihdr[9]=6;
    const rawRow=Buffer.from([0, 255,0,0,255, 0,255,0,255, 0,0,255,255]);
    const idat=deflateSync(rawRow);
    const pngBytes=Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]),chunk("IHDR",ihdr),chunk("IDAT",idat),chunk("IEND",Buffer.alloc(0))]);
    function makeObj(cn,desc,args){const o=rt.newInstance(cn);rt.invokeSpecial(o,cn,"<init>",desc,args);return o;}
    const jBytes=new ctx.Int8Array(pngBytes.length);
    for(let i=0;i<pngBytes.length;i++)jBytes[i]=(pngBytes[i]<<24)>>24;
    jBytes.__cls="[B";
    const bais=makeObj("java/io/ByteArrayInputStream","([B)V",[jBytes]);
    const iis=rt.invokeStatic("javax/imageio/ImageIO","createImageInputStream","(Ljava/lang/Object;)Ljavax/imageio/stream/ImageInputStream;",[bais]);
    const it=rt.invokeStatic("javax/imageio/ImageIO","getImageReaders","(Ljava/lang/Object;)Ljava/util/Iterator;",[iis]);
    const reader=rt.invokeInterface(it,"java/util/Iterator","next","()Ljava/lang/Object;",[]);
    rt.invokeVirtual(reader,"setInput","(Ljava/lang/Object;ZZ)V",[iis,1,1]);
    // Also verify getImageTypes(0) yields a valid ImageTypeSpecifier (Xaero minimap block colors)
    const typesIt=rt.invokeVirtual(reader,"getImageTypes","(I)Ljava/util/Iterator;",[0]);
    assert.equal(rt.invokeInterface(typesIt,"java/util/Iterator","hasNext","()Z",[]),1);
    // 1. Negative destOffset (-1, 0) into 2x1 dest -> expects [Green, Blue]
    const dest1=makeObj("java/awt/image/BufferedImage","(III)V",[2,1,2]);
    const p1=rt.invokeVirtual(reader,"getDefaultReadParam","()Ljavax/imageio/ImageReadParam;",[]);
    rt.invokeVirtual(p1,"setDestination","(Ljava/awt/image/BufferedImage;)V",[dest1]);
    const pt=makeObj("java/awt/Point","(II)V",[-1,0]);
    rt.invokeVirtual(p1,"setDestinationOffset","(Ljava/awt/Point;)V",[pt]);
    rt.invokeVirtual(reader,"read","(ILjavax/imageio/ImageReadParam;)Ljava/awt/image/BufferedImage;",[0,p1]);
    assert.equal(rt.invokeVirtual(dest1,"getRGB","(II)I",[0,0])>>>0, 0xff00ff00);
    assert.equal(rt.invokeVirtual(dest1,"getRGB","(II)I",[1,0])>>>0, 0xff0000ff);
    // 2. Horizontal subsampling xSub=2 into 2x1 dest -> expects [Red, Blue]
    const dest2=makeObj("java/awt/image/BufferedImage","(III)V",[2,1,2]);
    const p2=rt.invokeVirtual(reader,"getDefaultReadParam","()Ljavax/imageio/ImageReadParam;",[]);
    rt.invokeVirtual(p2,"setDestination","(Ljava/awt/image/BufferedImage;)V",[dest2]);
    rt.invokeVirtual(p2,"setSourceSubsampling","(IIII)V",[2,1,0,0]);
    rt.invokeVirtual(reader,"read","(ILjavax/imageio/ImageReadParam;)Ljava/awt/image/BufferedImage;",[0,p2]);
    assert.equal(rt.invokeVirtual(dest2,"getRGB","(II)I",[0,0])>>>0, 0xffff0000);
    assert.equal(rt.invokeVirtual(dest2,"getRGB","(II)I",[1,0])>>>0, 0xff0000ff);
});

test("dormant hook regexes reject third-party ModifyConstant, ModifyArgs, and unknown Mixin handlers",()=>{
    const mHandler=source.match(/const DORMANT_HANDLER_RE=(\/[^;\n]+\/);/);
    const mAny=source.match(/const DORMANT_ANY_MIXIN_RE=(\/[^;\n]+\/);/);
    assert.ok(mHandler&&mAny);
    const handlerRe=new RegExp(mHandler[1].slice(1,-1));
    const anyMixinRe=new RegExp(mAny[1].slice(1,-1));
    assert.equal(handlerRe.exec("handler$zba000$fabric-lifecycle-events-v1$onEndTick")?.[1],"fabric-lifecycle-events-v1");
    assert.equal(handlerRe.exec("constant$zba000$thirdparty$tweakVal")?.[1],"thirdparty");
    assert.equal(handlerRe.exec("args$zba000$thirdparty$tweakArgs")?.[1],"thirdparty");
    assert.equal(anyMixinRe.test("futureInjector$zba000$thirdparty$hook"),true);
    assert.equal(anyMixinRe.test("lambda$tick$0"),false);
    assert.ok(source.includes("DORMANT_WAKE_ON_MOD_MIXIN"),"DORMANT_WAKE_ON_MOD_MIXIN missing");
    assert.ok(source.includes('"net/minecraft/client/resources/model/cuboid/CuboidModel.<clinit>()V"'),"CuboidModel.<clinit> wake rule missing");
    assert.ok(source.includes("function solelyFabricMixin("),"solelyFabricMixin helper missing");
    assert.ok(source.includes('c.methodDefs["web$enumMade()V"]=d.enumMade;'),"enumMade post-clinit enum constructor initializer hook missing");
});

test("bridge Window singleton supplies getGuiScaledWidth even in _engine mode",()=>{
    const bridge=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js",import.meta.url),"utf8");
    const winSection=bridge.match(/function ensureWindowJsMethods\(ctx,w\)\{[\s\S]*?return ensureWindowJsMethods\(ctx,ctx\.windowSingleton\);\}/);
    assert.ok(winSection,"ensureWindowJsMethods missing");
    assert.ok(/typeof w\.getGuiScaledWidth==="function"/.test(winSection[0]));
    assert.ok(/w\.getGuiScaledWidth=/.test(winSection[0]));
    assert.ok(/w\.getGuiScaledHeight=/.test(winSection[0]));
});

test("translator prepareMixinCache includes incremental v16 per-target reuse with mixin interface pairing",()=>{
    assert.ok(source.includes('const incKey="v16:"+side+":"+pd[0]+":"+pd[1]+":"+pd[2];'));
    assert.ok(source.includes("function analyzeStaticTargets()"));
    assert.ok(source.includes("function collectMixinInterfaceClasses()"));
    assert.ok(source.includes("function isWebUiTakeoverMixin(parsedMx)"));
    assert.ok(source.includes("function engineRecoverFromFailure(error,stage,opts)"));
    assert.ok(source.includes('if(name.indexOf("$md$")>=0)'));
});

test("client and server retain separate bounded full and incremental Mixin cache entries", async()=>{
    const data=new Map([["v13:client:old",{}],["v14:server:old",{}]]);
    const request=result=>{
        const rq={result};
        queueMicrotask(()=>rq.onsuccess());
        return rq;
    };
    const store={
        getAllKeys:()=>request([...data.keys()]),
        getAll({low,high}){
            const values=[...data].filter(([k])=>k>=low&&k<=high).map(([,v])=>v);
            assert.equal(values.length,5, "only read the overflowing bucket");
            return request(values);
        },
        put:(value,key)=>data.set(key,value),
        delete:key=>data.delete(key)
    };
    const db={transaction:()=>({objectStore:()=>store}),close(){}};
    const ctx=vm.createContext({TextEncoder,TextDecoder,Uint8Array,performance,setTimeout,clearTimeout,
        IDBKeyRange:{bound:(low,high)=>({low,high})},indexedDB:{open:()=>request(db)}});
    ctx.self=ctx.window=ctx;
    vm.runInContext(source.replace("function writeMixinCache(",
        "globalThis.save=writeMixinCache; function writeMixinCache("),ctx);
    for(const prefix of ["v15:client:", "v16:client:", "v15:server:", "v16:server:"]){
        for(let i=0;i<6;i++){
            ctx.save(prefix+i,{ts:i});
            await new Promise(resolve=>setImmediate(resolve));
        }
    }
    assert.equal(data.size,16);
    for(const prefix of ["v15:client:", "v16:client:", "v15:server:", "v16:server:"]){
        assert.deepEqual([...data.keys()].filter(k=>k.startsWith(prefix)),[2,3,4,5].map(i=>prefix+i));
    }
});

function buildTinyZip(entries) {
    const crcTable=new Uint32Array(256);
    for (let i=0;i<256;i++) {
        let c=i;
        for (let b=0;b<8;b++) c=(c>>>1)^(c&1?0xedb88320:0);
        crcTable[i]=c>>>0;
    }
    const crc32=buf=>{
        let crc=0xffffffff;
        for (let i=0;i<buf.length;i++) crc=(crc>>>8)^crcTable[(crc^buf[i])&0xff];
        return (crc^0xffffffff)>>>0;
    };
    const local=[],central=[];
    let off=0;
    for (const e of entries) {
        const name=Buffer.from(e.name,"utf8");
        const raw=Buffer.from(e.data,"utf8");
        const crc=crc32(raw);
        const lh=Buffer.alloc(30);
        lh.writeUInt32LE(0x04034b50,0);lh.writeUInt16LE(20,4);lh.writeUInt16LE(0,8);
        lh.writeUInt32LE(crc,14);lh.writeUInt32LE(raw.length,18);lh.writeUInt32LE(raw.length,22);
        lh.writeUInt16LE(name.length,26);
        local.push(lh,name,raw);
        const ch=Buffer.alloc(46);
        ch.writeUInt32LE(0x02014b50,0);ch.writeUInt16LE(20,4);ch.writeUInt16LE(20,6);ch.writeUInt16LE(0,10);
        ch.writeUInt32LE(crc,16);ch.writeUInt32LE(raw.length,20);ch.writeUInt32LE(raw.length,24);
        ch.writeUInt16LE(name.length,28);ch.writeUInt32LE(off,42);
        central.push(ch,name);
        off+=30+name.length+raw.length;
    }
    const cd=Buffer.concat(central);
    const eocd=Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50,0);eocd.writeUInt16LE(entries.length,8);eocd.writeUInt16LE(entries.length,10);
    eocd.writeUInt32LE(cd.length,12);eocd.writeUInt32LE(off,16);
    return new Uint8Array(Buffer.concat([...local,cd,eocd]));
}

function makeMockStorage() {
    const m=new Map();
    return {
        getItem:k=>m.has(k)?m.get(k):null,
        setItem:(k,v)=>{m.set(k,String(v));},
        removeItem:k=>{m.delete(k);}
    };
}

test("successful offline starts never trigger safe mode, three unfinished starts still do",async()=>{
    const bundle=new URL("../make_offline.py",import.meta.url);
    let beforeMain="";
    for await (const line of createInterface({input:createReadStream(bundle)})) {
        if (line.trim()==="var mainResult;") break;
        if (line.trim()==="shell.engineStarting();") beforeMain="\n";
        else if (beforeMain) beforeMain+=line+"\n";
    }
    assert.ok(beforeMain);
    const localStorage=makeMockStorage();
    const jar=buildTinyZip([{name:"fabric.mod.json",data:'{"id":"tiny","version":"1","environment":"client"}'}]);
    const reply=result=>{
        const req={result};
        queueMicrotask(()=>req.onsuccess());
        return req;
    };
    const key="/config/mods/tiny.jar";
    const store={getAllKeys:p=>reply(p==="/config/mods/"?[key]:[]),getAll:p=>reply(p==="/config/mods/"?[jar]:[])};
    const db={transaction:()=>({objectStore:()=>store}),close(){}};
    const boot=async success=>{
        const events=new Map();
        const ctx=vm.createContext({TextEncoder,TextDecoder,performance,Uint8Array,URL,atob,btoa,setTimeout,clearTimeout,
            localStorage,sessionStorage:makeMockStorage(),shell:{on:(k,fn)=>events.set(k,fn)},
            indexedDB:{open:()=>reply(db)},IDBKeyRange:{bound:p=>p}});
        ctx.self=ctx.window=ctx;
        script.runInContext(ctx);
        ctx.engineMods=await ctx.EaglerJvmTranslator.engineBegin({parts,raw:{
            table:new TextEncoder().encode("{}"),classes:Uint8Array.of(1),mixins:Uint8Array.of(2)}});
        vm.runInContext(beforeMain,ctx);
        if (success) events.get("title")?.();
        return ctx.__minecraftEngineSite.mode==="safe";
    };
    for(let i=1;i<=5;i++) assert.equal(await boot(true),false,"successful launch "+i);
    for(let i=0;i<3;i++) assert.equal(await boot(false),false);
    assert.equal(await boot(false),true);
});

test("engineRecoverFromFailure clears stale held session on in-place vanilla fallback and preserves root cause over secondary init errors",()=>{
    const ss=makeMockStorage(),ls=makeMockStorage(),issues=[];
    const ctx=vm.createContext({
        console:{log(){},warn(){},error(){}},TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL,
        sessionStorage:ss,localStorage:ls,
        MinecraftWeb:{modFailure:i=>issues.push(i)}
    });
    ctx.window=ctx.self=ctx.globalThis=ctx;
    new vm.Script(source).runInContext(ctx);
    ctx.__minecraftEngineParts={wasm:"classes263m.wasm"};

    // 1. In-place vanilla fallback must clear stale held session (never poison next reload) and avoid duplicate reports.
    ss.setItem("minecraft.webmods.session",JSON.stringify({held:"stale previous error"}));
    ctx.__minecraftEngineSite={mode:"engine",detail:"",side:"client",files:{},asked:{"broken.jar":true},open:"",fabric:false};
    ctx.__minecraftLastModError="java.lang.IllegalStateException: Config not yet available";
    const secondaryErr={__cls:"java/lang/NoClassDefFoundError",detailMessage:"Class initialization previously failed"};
    const rec=ctx.EaglerJvmTranslator.engineRecoverFromFailure(secondaryErr,"Starting game with mods");
    assert.equal(rec.action,"vanilla");
    assert.equal(rec.persisted,false);
    assert.equal(ss.getItem("minecraft.webmods.session"),null);
    assert.ok(rec.detail.includes("IllegalStateException: Config not yet available"),rec.detail);
    assert.ok(!rec.detail.includes("Class initialization previously failed"),rec.detail);
    assert.equal(issues.length,1,"engineAbandon must not duplicate modFailure report");

    // 2. Secondary exception from mod beta must still disable originating culprit alpha (not beta), and skip Mixin left-out warnings.
    issues.length=0;
    const modA={id:"alpha",file:"alpha.jar",version:"1.0",json:{name:"Alpha Mod"}};
    const modB={id:"beta",file:"beta.jar",version:"1.0",json:{name:"Beta Mod"}};
    const byId=new Map([["alpha",modA],["beta",modB]]);
    ctx.__minecraftLastModError=null;
    ctx.__minecraftLastModCulprit={modId:"alpha",userModId:"alpha",frames:["com.alpha.Init.<clinit>"],detail:"java.lang.NoSuchMethodError: net/foo/Bar.baz()V",ts:Date.now()};
    ctx.__minecraftEngineSite={
        mode:"engine",detail:"",side:"client",files:{},asked:{"alpha.jar":true,"beta.jar":true},open:"",fabric:false,
        engine:{
            runtime:{_modLoader:{byId,mods:[modA,modB]}},
            records:[
                {filename:"alpha.jar",id:"alpha",name:"Alpha Mod",version:"1.0",errors:["Mixin a.json:Foo left out: optional","java.lang.NoSuchMethodError: net/foo/Bar.baz()V"]},
                {filename:"beta.jar",id:"beta",name:"Beta Mod",version:"1.0",errors:[]}
            ]
        }
    };
    const secFromBeta={__cls:"java/lang/NoClassDefFoundError",detailMessage:"Class initialization previously failed",_culpritModId:"beta"};
    const rec2=ctx.EaglerJvmTranslator.engineRecoverFromFailure(secFromBeta,"Starting game with mods");
    assert.equal(rec2.action,"reload");
    assert.equal(rec2.culprit,"Alpha Mod");
    assert.equal(rec2.filename,"alpha.jar");
    assert.ok(rec2.detail.includes("NoSuchMethodError: net/foo/Bar.baz()V"),rec2.detail);
    assert.ok(!rec2.detail.includes("Mixin a.json"),rec2.detail);

    // 3. Console fallback must scrub auth tokens before storing in detail/failedMods/sessionStorage.
    issues.length=0;
    ctx.__minecraftLastModError=null;
    ctx.__minecraftLastModCulprit=null;
    ctx.__minecraftLastConsoleError="java.lang.IllegalStateException: bearer secret_tok_1234567890 failed";
    ctx.__minecraftEngineSite={mode:"engine",detail:"",side:"client",files:{},asked:{"broken.jar":true},open:"",fabric:false};
    const rec3=ctx.EaglerJvmTranslator.engineRecoverFromFailure(secondaryErr,"Starting game with mods",{persistHeld:true});
    assert.equal(rec3.action,"vanilla");
    assert.equal(rec3.persisted,true);
    assert.ok(!rec3.detail.includes("secret_tok_1234567890"),rec3.detail);
    const saved=JSON.parse(ss.getItem("minecraft.webmods.session"));
    assert.ok(saved&&typeof saved.held==="string"&&!saved.held.includes("secret_tok_1234567890"),saved&&saved.held);

    // 4. Offline persistHeld when both storages fail returns persisted=false and preserves engineTries.
    const brokenStorage={getItem(){return null;},setItem(){throw new Error("quota");},removeItem(){}};
    const ctxFail=vm.createContext({
        console:{log(){},warn(){},error(){}},TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL,
        sessionStorage:brokenStorage,localStorage:{
            getItem:k=>k==="minecraft.webmods.engineTries"?"2":null,
            setItem(){throw new Error("quota");},
            removeItem(k){if(k==="minecraft.webmods.engineTries")triesCleared=true;}
        },
        MinecraftWeb:{modFailure(){}}
    });
    let triesCleared=false;
    ctxFail.window=ctxFail.self=ctxFail.globalThis=ctxFail;
    new vm.Script(source).runInContext(ctxFail);
    ctxFail.__minecraftEngineParts={wasm:"classes263m.wasm"};
    ctxFail.__minecraftEngineSite={mode:"engine",detail:"",side:"client",files:{},asked:{"broken.jar":true},open:"",fabric:false};
    const recFail=ctxFail.EaglerJvmTranslator.engineRecoverFromFailure(new Error("fatal"),"Starting game with mods",{persistHeld:true});
    assert.equal(recFail.action,"vanilla");
    assert.equal(recFail.persisted,false);
    assert.equal(triesCleared,false,"engineTries must not reset when held session could not be persisted");
});

test("an unattributed construction error is reported once and does not mark every held jar broken",()=>{
    const issues=[];
    const ctx=vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL,
        sessionStorage:makeMockStorage(),localStorage:makeMockStorage(),MinecraftWeb:{modFailure:i=>issues.push(i)}});
    ctx.window=ctx.self=ctx;
    script.runInContext(ctx);
    ctx.__minecraftEngineParts=parts;
    const jars=["alpha","beta"].map(id=>({filename:id+".jar",bytes:buildTinyZip([
        {name:"fabric.mod.json",data:JSON.stringify({schemaVersion:1,id,version:"1.0"})}])}));
    const t=ctx.EaglerJvmTranslator;
    const detail="java.lang.NullPointerException: Cannot invoke registerReloadListener(Lnet/minecraft/server/packs/resources/PreparableReloadListener;)V on null";
    ctx.__minecraftEngineSite={side:"client",mode:"engine",asked:{"alpha.jar":true,"beta.jar":true}};
    const result=t.engineRecoverFromFailure(detail,"Starting game with mods",{persistHeld:true});
    assert.deepEqual(Object.keys(result.failedMods),[]);
    assert.equal(issues.length,1);
    assert.equal(issues[0].mod,"Mod loader");
    assert.equal(issues[0].detail,detail);
    // WebMain's constructor failure path saves just the held message.
    ctx.__minecraftEngineSite={side:"client",mode:"failed",detail};
    for(const row of t.loadJarBatch(jars)){
        assert.equal(row.runtimeStatus,"restart");
        assert.equal(row.errors.length,0);
        assert.ok(!row.runtimeReason.includes(detail));
    }
    ctx.__minecraftEngineSite.failedMods={"alpha.jar":{detail}};
    const [bad,other]=t.loadJarBatch(jars);
    assert.equal(bad.runtimeStatus,"error");
    assert.equal(bad.runtimeReason,detail);
    assert.equal(other.runtimeStatus,"restart");
});

test("shell extractBootErrorDetail prefers specific root cause over secondary Class initialization previously failed",()=>{
    const shellSrc=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-shell.js",import.meta.url),"utf8");
    const reported=[];
    const noop=()=>{};
    const doc={
        documentElement:{style:{setProperty:noop}},
        body:{appendChild:noop},
        getElementById:()=>null,
        querySelector:()=>null,
        createElement:()=>({style:{},classList:{add:noop,remove:noop,contains:()=>false},setAttribute:noop,appendChild:noop,addEventListener:noop}),
        addEventListener:noop
    };
    const ctx=vm.createContext({
        console:{log:noop,info:noop,warn:noop,error:noop},document:doc,URL,URLSearchParams,Map,Set,
        navigator:{userAgent:"Mozilla/5.0"},location:{search:"",href:"https://example.test/",origin:"https://example.test",protocol:"https:"},
        history:{replaceState:noop},localStorage:makeMockStorage(),sessionStorage:makeMockStorage(),
        innerWidth:1280,innerHeight:720,devicePixelRatio:1,
        performance:{now:()=>0},fetch:()=>Promise.resolve({ok:true}),
        requestAnimationFrame:()=>1,cancelAnimationFrame:noop,
        setTimeout:()=>1,clearTimeout:noop,addEventListener:noop,removeEventListener:noop
    });
    ctx.window=ctx.self=ctx.globalThis=ctx;
    new vm.Script(shellSrc).runInContext(ctx);
    ctx.MinecraftWeb.modFailure=issue=>reported.push(issue);

    ctx.__minecraftLastModError="java.lang.UnsupportedOperationException: sun.misc.Unsafe.putFloat raw address access is disabled";
    ctx.MinecraftWeb.modBootFailure("Starting game with mods",{__cls:"java/lang/NoClassDefFoundError",detailMessage:"Class initialization previously failed"});
    assert.equal(reported.length,1);
    assert.ok(reported[0].detail.includes("UnsupportedOperationException"),reported[0].detail);
    assert.ok(!reported[0].detail.includes("Class initialization previously failed"),reported[0].detail);

    // Fallback when only secondary error is present (including plain JS Error with stack trace).
    reported.length=0;
    ctx.__minecraftLastModError=null;
    ctx.__minecraftLastConsoleError=null;
    ctx.MinecraftWeb.modBootFailure("Starting game with mods",new Error("Class initialization previously failed"));
    assert.equal(reported.length,1);
    assert.ok(reported[0].detail.includes("Class initialization previously failed"),reported[0].detail);

    // Prefixed console secondary error must not overwrite an existing root cause.
    ctx.console.error("java.lang.IllegalStateException: real root cause");
    ctx.console.error("[mods] beta","java.lang.NoClassDefFoundError: Could not initialize class pkg.Box");
    assert.ok(ctx.__minecraftLastConsoleError.includes("real root cause"),ctx.__minecraftLastConsoleError);
});

test("minecraft-web-shell asks before closing tab by default, respects ?noconfirmclose=1, and allows intentional reloads",()=>{
    const shellSrc=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-shell.js",import.meta.url),"utf8");
    const makeShellEnv=(search="")=>{
        let now=10000;
        const listeners=new Map();
        const noop=()=>{};
        const doc={
            body:{appendChild:noop,contains:()=>false},
            documentElement:{},
            readyState:"complete",
            hidden:false,
            hasFocus:()=>true,
            querySelector:()=>null,
            getElementById:()=>null,
            createElement:()=>({setAttribute:noop,appendChild:noop,addEventListener:noop,classList:{add:noop,remove:noop},style:{}}),
            addEventListener:noop,
            removeEventListener:noop
        };
        const ctx=vm.createContext({
            console:{log:noop,info:noop,warn:noop,error:noop},document:doc,URL,URLSearchParams,Map,Set,
            Date:{now:()=>now},
            navigator:{userAgent:"Mozilla/5.0"},location:{search,href:"https://example.test/"+search,origin:"https://example.test",protocol:"https:"},
            history:{replaceState:noop},localStorage:makeMockStorage(),sessionStorage:makeMockStorage(),
            innerWidth:1280,innerHeight:720,devicePixelRatio:1,
            performance:{now:()=>0},fetch:()=>Promise.resolve({ok:true}),
            requestAnimationFrame:()=>1,cancelAnimationFrame:noop,
            setTimeout:()=>1,clearTimeout:noop,
            addEventListener:(type,fn)=>{if(!listeners.has(type))listeners.set(type,[]);listeners.get(type).push(fn);},
            removeEventListener:noop
        });
        ctx.window=ctx.self=ctx.globalThis=ctx;
        new vm.Script(shellSrc).runInContext(ctx);
        const fireUnload=()=>{
            const ev={defaultPrevented:false,returnValue:undefined,preventDefault(){this.defaultPrevented=true;}};
            for(const fn of listeners.get("beforeunload")||[])fn(ev);
            return ev;
        };
        const firePageShow=()=>{
            for(const fn of listeners.get("pageshow")||[])fn({});
        };
        return {ctx,fireUnload,firePageShow,advance:ms=>{now+=ms;}};
    };

    // Default: prompts even on Title Screen before entering any world.
    const a=makeShellEnv("");
    assert.equal(a.ctx.MinecraftWeb.isConfirmCloseEnabled(),true);
    const ev1=a.fireUnload();
    assert.equal(ev1.defaultPrevented,true);
    assert.equal(ev1.returnValue,"");

    // Compiled Wasm reload (WebMods.jsReloadPage sets __minecraftUnloadArmed = false right before reload):
    // immediate reload passes without prompt; 400ms later (Title Screen after leaving a world) prompts again!
    a.ctx.__minecraftUnloadArmed=true;
    assert.equal(a.ctx.__minecraftUnloadArmed,true);
    a.ctx.__minecraftUnloadArmed=false;
    assert.equal(a.fireUnload().defaultPrevented,false,"synchronous Wasm reload bypasses beforeunload");
    a.advance(400);
    assert.equal(a.fireUnload().defaultPrevented,true,"after grace window, Title Screen prompts again");

    // Explicit allowUnload() disarms both shell guard and __minecraftUnloadArmed (even while in-world).
    a.ctx.__minecraftUnloadArmed=true;
    a.ctx.MinecraftWeb.allowUnload();
    assert.equal(a.ctx.__minecraftUnloadArmed,false);
    assert.equal(a.fireUnload().defaultPrevented,false);
    a.firePageShow();
    assert.equal(a.fireUnload().defaultPrevented,true,"pageshow restores tab-close confirmation");

    // Query opt-out (?noconfirmclose=1) disables confirmation cleanly.
    const b=makeShellEnv("?noconfirmclose=1");
    assert.equal(b.ctx.MinecraftWeb.isConfirmCloseEnabled(),false);
    b.ctx.__minecraftUnloadArmed=true;
    assert.equal(b.ctx.__minecraftUnloadArmed,false);
    assert.equal(b.fireUnload().defaultPrevented,false);
});

test("planEngineMods marks truly impossible mods as red errors with reason while keeping blanket-patched mods active",()=>{
    const ctx=vm.createContext({console:{log(){},warn(){},error(){}},TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
    ctx.window=ctx.self=ctx.globalThis=ctx;
    new vm.Script(source).runInContext(ctx);
    const makeModJar=(filename,fmj,extra=[])=>({filename,bytes:buildTinyZip([{name:"fabric.mod.json",data:JSON.stringify(Object.assign({schemaVersion:1,version:"1.0.0"},fmj))},...extra])});
    const nestedHelper=makeModJar("sodium-helper.jar",{id:"sodium-helper",name:"Sodium Helper",environment:"*",depends:{minecraft:"26.3"}});
    const sodiumJar=makeModJar("sodium-0.9.4.jar",{id:"sodium",name:"Sodium",environment:"client",depends:{minecraft:"26.3"},jars:[{file:"META-INF/jars/sodium-helper.jar"}]},[{name:"META-INF/jars/sodium-helper.jar",data:Buffer.from(nestedHelper.bytes)}]);
    const sodiumExtraJar=makeModJar("sodium-extra-0.9.7.jar",{id:"sodium-extra",name:"Sodium Extra",environment:"*",depends:{minecraft:"26.3",sodium:">=0.6.0","fabric-api":"*"}});
    const customSodiumDepMod=makeModJar("continuity-like-1.0.jar",{id:"continuity-like",name:"Continuity Like",environment:"client",depends:{minecraft:"26.3",sodium:"*"}});
    const customIrisAddon=makeModJar("custom-iris-addon.jar",{id:"custom-iris-addon",name:"Custom Iris Addon",environment:"*",depends:{minecraft:"26.3",iris:"*"}});
    const helperUserJar=makeModJar("helper-user-1.0.jar",{id:"helper-user",name:"Helper User",environment:"*",depends:{minecraft:"26.3","sodium-helper":"*"}});
    const irisJar=makeModJar("iris-1.8.0.jar",{id:"iris",name:"Iris",environment:"client",depends:{minecraft:"26.3"}});
    const voxyJar=makeModJar("voxy-0.2.0.jar",{id:"voxy",name:"Voxy",environment:"client",depends:{minecraft:"26.3"}});
    const physicsJar=makeModJar("physicsmod-3.0.jar",{id:"physicsmod",name:"Physics Mod",environment:"client",depends:{minecraft:"26.3"}});
    const axiomJar=makeModJar("axiom-4.0.jar",{id:"axiom",name:"Axiom",environment:"*",depends:{minecraft:"26.3"}});
    const dhJar=makeModJar("distanthorizons-2.3.jar",{id:"distanthorizons",name:"Distant Horizons",environment:"*",depends:{minecraft:"26.3"}});
    const bobbyJar=makeModJar("bobby-5.2.jar",{id:"bobby",name:"Bobby",environment:"client",depends:{minecraft:"26.3"}});
    const vivecraftJar=makeModJar("vivecraft-1.2.jar",{id:"vivecraft",name:"Vivecraft",environment:"*",depends:{minecraft:"26.3"}});
    const zoomifyJar=makeModJar("zoomify-2.14.0.jar",{id:"zoomify",name:"Zoomify",environment:"client",depends:{minecraft:"26.3"}});
    const depUserJar=makeModJar("dep-user-1.0.jar",{id:"dep-user",name:"Dep User",environment:"client",depends:{minecraft:"26.3",zoomify:"*"}});

    const plan=ctx.EaglerJvmTranslator.planEngineMods([sodiumJar,sodiumExtraJar,customSodiumDepMod,customIrisAddon,helperUserJar,irisJar,voxyJar,physicsJar,axiomJar,dhJar,bobbyJar,vivecraftJar,zoomifyJar],{side:"client"});
    const byId=Object.fromEntries(plan.map(r=>[r.id,r]));
    for(const impId of ["sodium","sodium-extra","custom-iris-addon","iris","voxy","physicsmod","axiom"]){
        assert.equal(byId[impId].status,"error",`${impId} must have error status (RED)`);
        assert.equal(byId[impId].impossible,true,`${impId} must be tagged impossible`);
        assert.equal(byId[impId].blocked,true);
        assert.ok(byId[impId].reason&&byId[impId].reason.length>15,`${impId} must include clear reason`);
    }
    assert.match(byId.sodium.reason,/OpenGL|browser renderer/i);
    assert.match(byId["custom-iris-addon"].reason,/Requires Iris.*browser/i);
    assert.match(byId.iris.reason,/Shader Packs/i);
    assert.match(byId.voxy.reason,/Distant Horizons|Bobby/i);
    assert.match(byId.physicsmod.reason,/JNI|C\+\+|browser/i);
    assert.match(byId.axiom.reason,/ImGui|JNI|browser/i);
    assert.equal(byId["helper-user"].status,"inactive","nested JiJ inside excluded Sodium must not leak");
    // Unlisted mods declaring Sodium as a dependency (like Continuity / Particle Rain) MUST try to run!
    assert.equal(byId["continuity-like"].status,"active","mod depending on Sodium should try to run without Sodium");
    assert.ok(!byId["continuity-like"].impossible);
    // Blanket-patched & compatible mods MUST stay active (including Vivecraft)!
    assert.equal(byId.distanthorizons.status,"active","Distant Horizons has WebLodEngine blanket patch and must remain active");
    assert.equal(byId.bobby.status,"active","Bobby has WebLodEngine blanket patch and must remain active");
    assert.equal(byId.vivecraft.status,"active","Vivecraft must not be blocked as impossible");
    assert.ok(!byId.vivecraft.impossible);
    assert.equal(byId.zoomify.status,"active");

    // Server side: explicit Sodium-only addon and Iris addon must also be marked error and must NOT trigger server engine or Fabric API.
    const srvPlan=ctx.EaglerJvmTranslator.planEngineMods([sodiumJar,sodiumExtraJar,customIrisAddon],{side:"server"});
    assert.equal(srvPlan.find(r=>r.id==="sodium-extra").status,"error");
    assert.equal(srvPlan.find(r=>r.id==="custom-iris-addon").status,"error");
    assert.equal(ctx.EaglerJvmTranslator.engineJarsNeedServer([sodiumJar,sodiumExtraJar,customIrisAddon]),false);
    assert.equal(ctx.EaglerJvmTranslator.engineLacksFabric([sodiumJar,sodiumExtraJar,customIrisAddon],{side:"client"}),"");

    // Held records (when user adds/drops impossible mod): must show RED (runtimeStatus="error", ok=false, errors=[reason], needsRestart=false).
    ctx.__minecraftEngineParts={wasm:"classes263m.wasm"};
    ctx.__minecraftEngineSite={mode:"none",detail:"",side:"client",files:{},asked:{},open:"",fabric:false};
    const held=ctx.EaglerJvmTranslator.loadJarBatch([sodiumJar,sodiumExtraJar,customIrisAddon,physicsJar]);
    for(const h of held){
        assert.equal(h.ok,false,`${h.id} must be ok=false`);
        assert.equal(h.runtimeStatus,"error",`${h.id} must be runtimeStatus=error (RED)`);
        assert.equal(h.impossible,true,`${h.id} must carry impossible=true`);
        assert.equal(h.needsRestart,false,`${h.id} must not ask for reload`);
        assert.ok(Array.isArray(h.errors)&&h.errors.length===1&&h.errors[0].length>15);
    }

    // Live engine mode: dragging an impossible mod while mods are running must also immediately return RED error instead of "Starts after a reload",
    // whereas a compatible mod depending on an already-running mod or soft-skipped Sodium must return "Starts after a reload" (NOT a false RED error).
    const loadedRecs=ctx.EaglerJvmTranslator.engineMods({side:"client",table:{allocs:[],strings:[],classes:[]},jars:[zoomifyJar,sodiumJar]});
    ctx.__minecraftEngineSite={mode:"engine",detail:"",side:"client",files:{"zoomify-2.14.0.jar":true},asked:{"zoomify-2.14.0.jar":true,"sodium-0.9.4.jar":true},open:"",fabric:false,engine:loadedRecs};
    loadedRecs.load();
    const droppedLate=ctx.EaglerJvmTranslator.loadJarBatch([physicsJar,customIrisAddon,customSodiumDepMod,depUserJar]);
    const latePhysics=droppedLate.find(r=>r.filename==="physicsmod-3.0.jar");
    const lateAddon=droppedLate.find(r=>r.filename==="custom-iris-addon.jar");
    const lateSodiumDep=droppedLate.find(r=>r.filename==="continuity-like-1.0.jar");
    const lateDepUser=droppedLate.find(r=>r.filename==="dep-user-1.0.jar");
    assert.equal(latePhysics.runtimeStatus,"error");
    assert.equal(latePhysics.ok,false);
    assert.equal(latePhysics.impossible,true);
    assert.equal(latePhysics.needsRestart,false);
    assert.match(latePhysics.errors[0],/JNI|C\+\+|browser/i);
    assert.equal(lateAddon.runtimeStatus,"error","late-dropped addon requiring impossible Iris must immediately show RED error");
    assert.equal(lateAddon.impossible,true);
    assert.equal(lateAddon.needsRestart,false);
    assert.equal(lateSodiumDep.runtimeStatus,"restart","late-dropped non-impossible mod depending on Sodium should queue to run");
    assert.equal(lateSodiumDep.needsRestart,true);
    assert.ok(!lateSodiumDep.impossible);
    assert.equal(lateDepUser.runtimeStatus,"restart","compatible late-dropped mod with active dep must not false-error");
    assert.equal(lateDepUser.needsRestart,true);
    assert.ok(!lateDepUser.impossible);

    // Real runtime crash must NOT falsely blame an already-excluded impossible mod record,
    // even when the live mod only threw a secondary NoClassDefFoundError.
    ctx.__minecraftEngineSite.asked={"zoomify-2.14.0.jar":true,"sodium-0.9.4.jar":true};
    const realRecs=loadedRecs.records;
    const sodRec=realRecs.find(r=>r.id==="sodium");
    const zooRec=realRecs.find(r=>r.id==="zoomify");
    assert.equal(sodRec.runtimeStatus,"error");
    assert.equal(sodRec.impossible,true);
    assert.equal(sodRec.ok,false);
    zooRec.errors.push("java.lang.NoClassDefFoundError: Class initialization previously failed");
    const rec=ctx.EaglerJvmTranslator.engineRecoverFromFailure(new Error("java.lang.NoClassDefFoundError: Class initialization previously failed"),"Starting game with mods");
    assert.equal(rec.culprit,"Zoomify","culprit attribution must ignore impossible:true records even on secondary errors");
    assert.doesNotMatch(rec.detail,/OpenGL|browser renderer/i,"recovery detail must not pull impossible mod reason");
});

test("adopted EntityType$Builder synthesizes 1.21 build(String) shim delegating to 26.3 build(ResourceKey)",()=>{
    const ctx=vm.createContext({console:{log(){},warn(){},error(){}},TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
    ctx.window=ctx.self=ctx.globalThis=ctx;
    new vm.Script(source).runInContext(ctx);
    const ETB="net/minecraft/world/entity/EntityType$Builder";
    const ID="net/minecraft/resources/Identifier";
    const RK="net/minecraft/resources/ResourceKey";
    const REG="net/minecraft/core/registries/Registries";
    const bNew="(Lnet/minecraft/resources/ResourceKey;)Lnet/minecraft/world/entity/EntityType;";
    const bOld="(Ljava/lang/String;)Lnet/minecraft/world/entity/EntityType;";
    const table={
        allocs:[],
        strings:[
            ETB,"build",bNew,
            ID,"tryParse","(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;","withDefaultNamespace",
            RK,"create","(Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/Identifier;)Lnet/minecraft/resources/ResourceKey;",
            REG,"ENTITY_TYPE","Lnet/minecraft/resources/ResourceKey;"
        ],
        classes:[
            [0,-1,1,0,[],[1,2,1,1],[]],
            [3,-1,17,0,[],[4,5,9,1,6,5,9,1],[]],
            [7,-1,1,0,[],[8,9,9,1],[]],
            [10,-1,1,0,[],[],[11,12,25,1]]
        ]
    };
    const r=ctx.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true,classBytes:()=>null,ported:{}}});
    const received=[];
    const regKeyObj={__cls:RK,__e:{reg:"entity_type"},kind:"ENTITY_TYPE"};
    const builtEntity={__cls:"net/minecraft/world/entity/EntityType",__e:{built:true}};
    const builderRef={builder:true};
    const builderObj={__cls:ETB,__e:builderRef};
    const eng={
        x_thread:()=>({}),
        c_0:i=>({cls:i}),
        x_initializeClass(){},
        x_js:e=>e&&e._js||e,
        x_text:s=>String(s),
        t__L_0:()=>regKeyObj,
        t_L_L_0(_slot,self,rk){received.push({self,rk});return builtEntity;},
        t_S_L_0(slot,_self,str){
            if (slot===0) return str==="bad space!"?null:{__cls:ID,__e:{id:str},id:str};
            return {__cls:ID,__e:{id:"minecraft:"+str},id:"minecraft:"+str};
        },
        t_LL_L_0(_slot,_self,reg,id){return {__cls:RK,__e:{reg,id},reg,id};}
    };
    r._engine.attach(eng);
    // Register the shim's target classes and invoke old 1.21 build(String) with plain String, wrapped java/lang/String, null, and invalid strings.
    const res1=r.invokeVirtual(builderObj,"build",bOld,["cave_dweller:cave_dweller"]);
    assert.equal(res1,builtEntity);
    const wrappedJavaStr={__cls:"java/lang/String",__value:"modname:mob"};
    const resWrapped=r.invokeVirtual(builderObj,"build",bOld,[wrappedJavaStr]);
    assert.equal(resWrapped,builtEntity);
    const res2=r.invokeVirtual(builderObj,"build",bOld,[null]);
    assert.equal(res2,builtEntity);
    const res3=r.invokeVirtual(builderObj,"build",bOld,["bad space!"]);
    assert.equal(res3,builtEntity);
    assert.equal(received.length,4);
    assert.equal(received[0].self,builderRef);
    assert.equal(received[0].rk.id.id,"cave_dweller:cave_dweller");
    assert.equal(received[1].rk.id.id,"modname:mob");
    assert.equal(received[2].rk.id.id,"minecraft:entity");
    assert.equal(received[3].rk.id.id,"minecraft:entity");

    // Reflection must also discover the synthesized build(String) overload.
    const etbClsObj=r.getClassObject(ETB);
    const strClsObj=r.getClassObject("java/lang/String");
    const paramsArr=r._newObjectArray("java/lang/Class",1);
    paramsArr[0]=strClsObj;
    const refM=r.invokeVirtual(etbClsObj,"getMethod","(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",["build",paramsArr]);
    assert.ok(refM!=null,"Class.getMethod('build', String.class) must succeed");
    const refDecl=r.invokeVirtual(etbClsObj,"getDeclaredMethod","(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",["build",paramsArr]);
    assert.ok(refDecl!=null,"Class.getDeclaredMethod('build', String.class) must succeed");
});

test("engineBegin skips native LOD mod JARs (Distant Horizons and Bobby) handled by WebLodEngine",async()=>{
    const makeModJar=(filename,fmj)=>({filename,bytes:buildTinyZip([{name:"fabric.mod.json",data:JSON.stringify(Object.assign({schemaVersion:1,version:"1.0.0"},fmj))}])});
    const dhByFile=makeModJar("DistantHorizons-2.3.2-b-1.21.4.jar",{id:"distanthorizons",name:"Distant Horizons",environment:"*",depends:{minecraft:"26.3"}});
    const dhRenamed=makeModJar("custom-lod-pack.jar",{id:"distanthorizons",name:"Distant Horizons",environment:"*",depends:{minecraft:"26.3"}});
    const bobbyJar=makeModJar("bobby-5.2.jar",{id:"bobby",name:"Bobby",environment:"client",depends:{minecraft:"26.3"}});
    const filesMap=new Map([
        ["/config/mods/"+dhByFile.filename,dhByFile.bytes],
        ["/config/mods/"+dhRenamed.filename,dhRenamed.bytes],
        ["/config/mods/"+bobbyJar.filename,bobbyJar.bytes]
    ]);
    const idb={
        open(){
            const rq={};
            queueMicrotask(()=>{
                rq.result={
                    close(){},
                    transaction(){
                        return{objectStore(){
                            const rangeMatch=(key,range)=>key>=range.lower&&key<range.upper;
                            return{
                                getAllKeys(range){
                                    const q={};
                                    queueMicrotask(()=>{q.result=[...filesMap.keys()].filter(k=>rangeMatch(k,range));q.onsuccess&&q.onsuccess();});
                                    return q;
                                },
                                getAll(range){
                                    const q={};
                                    queueMicrotask(()=>{q.result=[...filesMap.entries()].filter(([k])=>rangeMatch(k,range)).map(([,v])=>v);q.onsuccess&&q.onsuccess();});
                                    return q;
                                }
                            };
                        }};
                    }
                };
                rq.onsuccess&&rq.onsuccess();
            });
            return rq;
        }
    };
    const ctx=vm.createContext({
        console:{log(){},warn(){},error(){}},
        TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL,
        indexedDB:idb,
        IDBKeyRange:{bound:(lower,upper)=>({lower,upper})}
    });
    ctx.window=ctx.self=ctx.globalThis=ctx;
    new vm.Script(source).runInContext(ctx);
    const res=await ctx.EaglerJvmTranslator.engineBegin({parts:{wasm:"classes263m.wasm"}});
    assert.equal(res,null,"When only Distant Horizons / Bobby are installed, linked engine must not boot");
    assert.deepEqual(Object.keys(ctx.__minecraftEngineSite.asked),[],
        "Native LOD JARs must never enter engineSite.asked");
});
