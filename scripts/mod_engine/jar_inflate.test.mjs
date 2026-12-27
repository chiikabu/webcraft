import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import {test} from "node:test";
import vm from "node:vm";
import {deflateRawSync} from "node:zlib";

const base=new URL("../../target_teavm_263/wasm-gc/",import.meta.url);
const ctx=vm.createContext({console,TextEncoder,TextDecoder,atob,btoa,performance,Uint8Array});
ctx.self=ctx.window=ctx;
const source=readFileSync(new URL("minecraft-web-jvm-translator.js",base),"utf8");
const marker="function classDirectory(bytes){";
vm.runInContext(source.replace(marker,
    "globalThis.zip={extractZipEntry,materializeLazyBuffer,get consumed(){return _lastInflateConsumed;}};\n"+marker),ctx);
const {extractZipEntry,materializeLazyBuffer}=ctx.zip;
vm.runInContext(readFileSync(new URL("minecraft-web-simd-kernels.js",base),"utf8"),ctx);
const kernels=ctx.__mcWebSimd;

function fixture(n) {
    const raw=Uint8Array.from({length:n},(_,i)=>(i*i+17*i+139)&255);
    const compressed=deflateRawSync(raw);
    const bytes=new Uint8Array(compressed.length+19).fill(255);
    bytes.set(compressed,8);
    const meta={method:8,uncompSize:n,dataStart:8,dataEnd:8+compressed.length};
    const lazy={method:8,uncompSize:n,comp:bytes.subarray(meta.dataStart,meta.dataEnd)};
    return {raw,dir:{bytes},meta,lazy};
}

test("the embedded Wasm kernel expands sliced ZIP members and lazy classes, preserving the cache and streaming counter",()=>{
    const calls=[];
    ctx.__mcWebSimd={inflateJs(...args){
        const result=kernels.inflateJs(...args);
        calls.push([args[0].byteOffset,...args.slice(1),result?.byteLength]);
        return result;
    }};
    for(const n of [2048,8192]) {
        const {raw,dir,meta,lazy}=fixture(n);
        calls.length=0;
        ctx.EaglerJvmTranslator.inflateRaw(Uint8Array.of(3,0),0);
        const copied=extractZipEntry(dir,meta,true);
        assert.deepEqual(copied,raw);
        copied[0]^=255;
        const first=extractZipEntry(dir,meta,false);
        assert.deepEqual(first,raw);
        if(n>=4096) assert.equal(first,extractZipEntry(dir,meta,false));
        assert.deepEqual(materializeLazyBuffer(lazy),raw);
        assert.equal(calls.length,n>=4096 ? 2 : 3);
        for(const call of calls) assert.deepEqual(call,[8,0,lazy.comp.length,2,n,n]);
        assert.equal(ctx.zip.consumed,2,"no JS fallback");
        ctx.EaglerJvmTranslator.inflateRaw(lazy.comp,n);
        assert.equal(ctx.zip.consumed,lazy.comp.length);
        assert.equal(calls.length,n>=4096 ? 2 : 3,"stream decode uses JS");
    }
});

test("unavailable, failed and mismatched kernels fall back to the JS decoder",()=>{
    const {raw,dir,meta,lazy}=fixture(300);
    for(const simd of [undefined,{}, {inflateJs:()=>null}, {inflateJs(){throw Error("kernel unavailable");}},
        {inflateJs:()=>new Int8Array(2)}]) {
        ctx.__mcWebSimd=simd;
        assert.deepEqual(extractZipEntry(dir,meta,true),raw);
        assert.deepEqual(materializeLazyBuffer(lazy),raw);
    }
    ctx.__mcWebSimd=kernels;
    for(const size of [0,raw.length-1,raw.length+1]) {
        assert.deepEqual(materializeLazyBuffer({...lazy,uncompSize:size}),raw);
    }
    assert.throws(()=>materializeLazyBuffer({...lazy,comp:Uint8Array.of(7)}),/Invalid DEFLATE block type/);
});

test("stored members bypass Wasm and respect copy ownership",()=>{
    let calls=0;
    ctx.__mcWebSimd={inflateJs(){calls++;}};
    const src=Uint8Array.of(1,2,3);
    const meta={method:0,dataStart:0,dataEnd:3,uncompSize:3};
    const dir={bytes:src};
    assert.equal(extractZipEntry(dir,meta,false).buffer,src.buffer);
    assert.notEqual(extractZipEntry(dir,meta,true).buffer,src.buffer);
    assert.equal(materializeLazyBuffer({...meta,comp:src}),src);
    assert.equal(calls,0);
});
