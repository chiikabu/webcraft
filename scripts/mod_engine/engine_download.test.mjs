import assert from "node:assert/strict";
import {createReadStream,readFileSync} from "node:fs";
import {createInterface} from "node:readline";
import {test} from "node:test";
import vm from "node:vm";
import {gzipSync} from "node:zlib";

const src=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url),"utf8");
const env=vm.createContext({Response,ReadableStream,TextDecoder,Uint8Array,DecompressionStream,URL,
    TextEncoder,console,performance,atob,btoa,setTimeout,clearTimeout});
env.self=env.window=env;
const marker="function engineGunzip(u){";
assert.equal(src.split(marker).length,2);
vm.runInContext(src.replace(marker,"globalThis.readPart=enginePart;globalThis.saveMixin=writeMixinCache;\n"+marker),env);

function chunks(pieces) {
    return new ReadableStream({start(c) {
        for (const p of pieces) c.enqueue(p);
        c.close();
    }});
}
const bytes=Buffer.from("abcdef".repeat(80000));
const zipped=gzipSync(bytes);

test("Mixin cache reads class payloads for eviction only when over capacity",async()=>{
    const rows=new Map();
    let reads=0;
    const request=result=>{
        const req={result};
        queueMicrotask(()=>req.onsuccess());
        return req;
    };
    const store={
        put:(v,k)=>rows.set(k,v),delete:k=>rows.delete(k),
        getAllKeys:()=>request([...rows.keys()]),
        getAll(){reads++;return request([...rows.values()]);}
    };
    const db={transaction:()=>({objectStore:()=>store}),close(){}};
    env.indexedDB={open:()=>request(db)};
    try {
        for (const ts of [3,1,2,4,4]) env.saveMixin("k"+ts,{ts});
        await new Promise(resolve=>setImmediate(resolve));
        assert.equal(rows.size,4);
        assert.equal(reads,0);
        env.saveMixin("k5",{ts:5});
        await new Promise(resolve=>setImmediate(resolve));
        assert.equal(reads,1);
        assert.deepEqual([...rows.keys()].sort(),["k2","k3","k4","k5"]);
    } finally {
        delete env.indexedDB;
    }
});

test("offline boot caches late Wasm, retains mappings on asset refresh and isolates engine builds",async()=>{
    // Run the packager's boot and title-cache code with Wasm finishing after all other parts.
    const file=new URL("../make_offline.py",import.meta.url);
    let code="",copy=false;
    for await (const line of createInterface({input:createReadStream(file)})) {
        const s=line.trim();
        if (s.startsWith("var cacheKey = getCacheKey()") || s.startsWith("function startEngineWasmCompile(")
            || s.startsWith("var offlineCacheFlushed =")) copy=true;
        if (s.startsWith("var skipCache =") || s.startsWith('shell.mark("engine")')) copy=false;
        if (copy && s.startsWith('if (shell && typeof shell.on ===')) break;
        if (copy) code+=line+"\n";
    }
    const boot=new vm.Script("(async()=>{"+code+"\nflushOfflineCache();})()");
    const store=new Map(), decoded=[];
    const offlineCache={get:key=>store.get(key),putMany:entries=>entries.forEach(([k,v])=>store.set(k,v))};
    const wasm=Uint8Array.of(0,97,115,109,1,0,0,0);
    async function run(cacheTag,refresh=false) {
        const meta={cacheTag,intermediary:true,fabric:true};
        let release,finish;
        const flushed=new Promise(resolve=>{finish=resolve;});
        const wait=new Promise(resolve=>{release=resolve;});
        const window={
            set __minecraftPendingAssetsCache(value){if (!value) finish();},
            __minecraftEnsureJvmMods:async()=>true,
            EaglerJvmTranslator:{engineBegin(){release(gzipSync(wasm));return {};}},
            __minecraftPruneStore(_,keep){for (const key of store.keys()) if (!keep.includes(key)) store.delete(key);}
        };
        const context={window,Blob,Response,DecompressionStream,console,offlineCache,
            engineMeta:{textContent:JSON.stringify(meta)},getCacheKey:()=>"same-vanilla",
            engineWanted:true,engineOff:false,splitWasm:false,engineWasmBytes:null,jvmModSources:{},
            document:{getElementById(){}},removeEl(){},payload:()=>JSON.stringify(meta),
            isWasmMagic:b=>b && Buffer.from(b).equals(wasm),notifyOfflineTitle(){},
            engineData(name){decoded.push(name);return name==="wasm"?wait:Uint8Array.of(1);},
            pendingOfflineCacheWrite:refresh?{cache:offlineCache,wasmKey:"plain",wasm}:null};
        await boot.runInNewContext(context);
        // The captured side of stream.tee() may still be draining at title.
        await flushed;
    }
    await run("first");
    assert.equal(store.size,6);
    decoded.length=0;
    await run("first",true);
    await run("first");
    assert.deepEqual(decoded,[]);
    await run("second");
    assert.ok(decoded.includes("wasm"));
});

test("a split gzip magic, empty chunks and an already decoded response return identical bytes",async()=>{
    for (const data of [bytes,zipped]) {
        const pieces=[data.subarray(0,0),data.subarray(0,1),data.subarray(1,2),data.subarray(2,37),data.subarray(37)];
        env.fetch=async()=>({
            ok:true,body:chunks(pieces),arrayBuffer(){assert.fail("buffered the compressed response");}
        });
        assert.equal(Buffer.compare(await env.readPart("local",false,bytes.length),bytes),0);
    }
});

test("streaming checks expanded length, transport and gzip integrity",async()=>{
    for (const data of [bytes,zipped]) {
        env.fetch=async()=>new Response(chunks([data]));
        await assert.rejects(env.readPart("local",false,bytes.length-1),/Oversized/);
        await assert.rejects(env.readPart("local",false,bytes.length+1),/Truncated/);
    }
    for (const data of [zipped.subarray(0,-5),Buffer.alloc(0),Buffer.from([31])]) {
        env.fetch=async()=>new Response(chunks([data]));
        await assert.rejects(env.readPart("local",false,bytes.length));
    }
    env.fetch=async()=>new Response(new ReadableStream({start(c){c.error(new Error("transport error"));}}));
    await assert.rejects(env.readPart("local",false,bytes.length),/transport error/);
    env.fetch=async()=>new Response(null,{status:404});
    await assert.rejects(env.readPart("local",false,bytes.length),/HTTP 404/);
});

test("old pages and the new streamed JSON reader both handle a multi-byte character",async()=>{
    const json=Buffer.from('{"name":"ε☔"}');
    for (const data of [json,gzipSync(json)]) {
        env.fetch=async()=>new Response(chunks([...data].map(b=>Uint8Array.of(b))));
        for (const size of [undefined,json.length])
            assert.equal((await env.readPart("local",true,size)).name,"ε☔");
    }
});
