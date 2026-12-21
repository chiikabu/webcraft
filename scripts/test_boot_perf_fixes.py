"""Offline startup races, packer inputs, and client timing regressions."""

import base64
import gzip
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import make_offline as offline
import serve_minecraft_web as server
import stage_site


def node(script, **data):
    subprocess.run(["node", "-e", 'const fixture = JSON.parse(require("fs").readFileSync(0,"utf8"));'
                    'const assert = require("node:assert/strict"); process.exitCode=1;\n' + script],
                   input=json.dumps(data).encode(), check=True, timeout=20)


class Boot(unittest.TestCase):
    def test_extra_assets_require_records_even_without_hints(self):
        loader = offline._strip_site_only_loader((HERE / "minecraft_xz_loader.js").read_text(encoding="utf8"))
        scripts = {"js_translator": b"window.translator=1", "js_bridge": b"window.bridge=1", "runtime": b"run"}
        with patch.object(offline, "OFFLINE_CACHE", None):
            packed = offline._split_jvm_scripts(scripts, 6)
        self.assertEqual(scripts, {"runtime": b"run"})
        node(r"""
const vm = require("node:vm");
async function boot(missingHints, evicted, ota) {
    const ready = Promise.withResolvers(), reads = [], tags = new Map();
    const ctx = vm.createContext({
        Uint8Array, TextDecoder, TextEncoder, atob, ReadableStream, DecompressionStream,
        navigator:{}, addEventListener(){}, console, setTimeout, location:{search:""},
        document:{getElementById:id=>tags.get(id), querySelector:()=>({getAttribute:()=>"v"})},
        MinecraftWeb:{bootFailed:ready.reject, bootStage(){}}, finish:ready.resolve
    });
    ctx.window = ctx;
    vm.runInContext(fixture.loader,ctx);
    const wasm = Buffer.from("0061736d01000000","hex");
    const misc = ctx.__minecraftArchivePack({js_boot_main:Buffer.from("window.__minecraftBootMain=window.finish")});
    const records = {wasm,misc,assets:[1],index:[2],xassets:[3],xindex:[4],rest:misc};
    const chunks = {"p-wasm":wasm,"p-rest":misc,"p-limg":Buffer.of(8),"p-jvm":Buffer.from(fixture.jvm,"base64")};
    for (const [id, value] of Object.entries(chunks)) {
        tags.set(id,{textContent:value.toString("base64"), parentNode:{removeChild:()=>tags.delete(id)}});
    }
    if (ota) ctx.__webcraftOtaActive = {cacheKey:"v",chunks,readChunk:async id=>chunks[id]||null};
    ctx.__minecraftInstallOfflineCache = ()=>({get(key){
        const k = key.slice(2);
        reads.push(k);
        return evicted.includes(k) ? null : records[k];
    }});
    ctx.__minecraftHasCacheHints = (_,keys)=>!keys.some(k=>missingHints.includes(k.slice(2)));
    let rebuilt = false;
    ctx.__minecraftParallelUnpack = async ()=>{
        rebuilt = true;
        assert(tags.has("p-limg"));
        return {wasm,rest:ctx.__minecraftArchiveUnpack(misc)};
    };
    vm.runInContext(fixture.shell,ctx);
    const result = await ready.promise;
    assert(reads.includes("xassets") && reads.includes("xindex"));
    assert.equal(result.warmHit, !evicted.length);
    assert.equal(rebuilt, !!evicted.length);
    assert.equal(tags.has("p-limg"), rebuilt);
    assert.equal(tags.has("p-jvm"), false);
    assert.equal(Buffer.from(result.rest.js_translator).toString(), "window.translator=1");
    assert.equal(Buffer.from(result.rest.js_bridge).toString(), "window.bridge=1");
    assert.equal(ctx.translator, undefined);
    if (!rebuilt) {
        assert.equal(result.extraAssets,records.xassets);
        assert.equal(result.extraIndex,records.xindex);
    }
}
(async function(){
    const cases = [[],["xassets"],["xindex"],["xassets","xindex"]];
    for (const ota of [false,true]) for (const hints of cases) for (const lost of cases) {
        await boot(hints,lost,ota);
    }
})().then(()=>{process.exitCode=0},e=>{console.error(e)});
""", loader=loader, shell=offline.BOOT_SHELL, jvm=base64.b64encode(packed).decode())

    def test_engine_stream_waits_for_parser_unless_ota(self):
        main = offline.BOOT_MAIN
        section = main[main.index("var engineParsed ="):main.index("function startEngineWasmCompile")]
        node(r"""
const load = new Function("document","window","readOtaPayload","payload","b64","engineMetaObj","hasPayload",
    fixture.section + "return engineData('classes');");
(async function(){
    let parsed, text = "partial";
    const doc = {readyState:"loading",getElementById(){return {getAttribute(){return "b64"}}},
        addEventListener(event,fn){assert.equal(event,"DOMContentLoaded");parsed=fn}};
    const result = load(doc,{},async()=>null,()=>text,v=>v,{});
    const onEmbedded = parsed;
    const active = {__webcraftOtaActive:{}};
    const unchanged = load(doc,active,async()=>null,()=>text,v=>v,{},id=>id==="p-engine-classes");
    await new Promise(resolve=>setImmediate(resolve));
    text = "complete";
    onEmbedded();
    parsed();
    assert.equal(await result,"complete");
    assert.equal(await unchanged,"complete");
    await assert.rejects(load(doc,active,async()=>null,()=>text,v=>v,{},()=>false),/Missing OTA/);
    const ota = load(doc,{__webcraftOtaActive:{}},async()=>"ota",()=>assert.fail(),v=>v,{});
    assert.equal(await Promise.race([ota,new Promise(resolve=>setImmediate(resolve))]),"ota");
})().then(()=>{process.exitCode=0},e=>{console.error(e)});
""", section=section)

    def test_synchronous_face_read_during_background_decode_and_after_reload(self):
        main = offline.BOOT_MAIN
        code = main[main.index("function extraStore()"):main.index("async function unpackUhex03Parallel")]
        node(r"""
const pending = [], decoded = [];
const api = {decodeLimg6ToPng(ex, bytes) {decoded.push(bytes[0]);return {png:bytes}}};
class Worker {
    postMessage({tasks}) { pending.push(()=>{
        for (const t of tasks) this.onmessage({data:{path:t.path,png:new Uint8Array(t.buf)}});
        this.onmessage({data:{done:true}});
    }); }
    terminate(){}
}
const run = new Function("Worker","apLib","predecodePanorama",fixture.code+
    "return [extraStore(), unpackPanoLimgParallel];");
(async function(){
    const [store, unpack] = run(Worker,api,()=>{});
    const items = Array.from({length:6},(_,i)=>({path:"face"+i,blob:Uint8Array.of(i+1,7)}));
    const done = unpack({items},Buffer.from("0061736d01000000","hex"),{},store,"");
    assert.equal(store.bytes,null);
    assert.deepEqual([...store.read("face1")],[2,7]);
    assert.deepEqual(decoded,[2]);
    while (!pending.length) await new Promise(resolve=>setImmediate(resolve));
    for (const reply of pending) reply();
    await done;
    store.finish();
    for (const it of items) {
        assert.deepEqual([...store.read(it.path)],[...it.blob]);
        assert.equal(store.read(it.path).buffer,store.bytes.buffer);
    }
    assert.deepEqual(decoded,[2]);
})().then(()=>{process.exitCode=0},e=>{console.error(e)});
""", code=code)

    def test_native_assets_and_wasm_round_trip(self):
        blobs = {path: bytes([i, 255, 0]) * 100 for i, path in enumerate(offline.PANO_PATHS + offline.UNIFONT_PATHS)}
        self.assertEqual(offline.unpack_container(offline._native_archive(blobs, 6)), blobs)
        packed, fmt = offline._native_wasm(b"\0asm\1\0\0\0", 6)
        self.assertEqual(fmt, "deflate")
        self.assertEqual(offline.unpack_container(packed)["wasm"], b"\0asm\1\0\0\0")


class Stage(unittest.TestCase):
    def test_offline_only_keeps_packer_inputs(self):
        with tempfile.TemporaryDirectory() as work, patch.object(server, "precompress") as http, \
                patch.object(stage_site, "br_cached", return_value=b"brotli") as br, \
                patch.object(stage_site, "gz", side_effect=lambda raw, _: gzip.compress(raw)):
            out = Path(work)
            (out / "wasm-gc").mkdir()
            (out / "wasm-gc/classes263m.wasm").write_bytes(b"mod")
            args = SimpleNamespace(offline_only=True, mod_engine=True, no_precompress=False, brotli_quality=11)
            shards = {k: k.encode() for k in ("assets.bin", "assets_index.json", "structures.bin", "structures_index.json")}
            outputs = {}
            stage_site._compress_shards(args, out, dict(shards), b"objects", outputs, None)
            http.assert_not_called()
            br.assert_not_called()
            expected = {**shards, "wasm-gc/classes263m.wasm": b"mod", "objects.bin": b"objects"}
            self.assertEqual({k.removesuffix(".gz"): gzip.decompress(v) for k, v in outputs.items()}, expected)
            args.offline_only = False
            stage_site._compress_shards(args, out, shards, b"objects", {}, None)
            http.assert_called_once()
            self.assertEqual(http.call_args.args[1], 11)
            self.assertEqual(br.call_count, len(shards))


class ClientTiming(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "JDK needed for frame probe")
    def test_budget_and_long_session(self):
        web = HERE.parent / "target_teavm_263/src/main/java/net/minecraft/client/web"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for source in ("WebFrameProbe.java", "WebChunkBuildQueue.java"):
                shutil.copyfile(web / source, root / source)
            sources = {
                "ClientPhaseProbe": """package net.minecraft.client;
                    public class ClientPhaseProbe {
                        public static final int PHASES = 1;
                        public static final String[] NAMES = {"draw"};
                        public static boolean enabled = true;
                    }""",
                "Trampoline": """package org.teavm.classlib.impl;
                    public class Trampoline { public static int collapseCount() { return 0; } }""",
                "Web263MeshOffload": """package net.minecraft.client.renderer.chunk;
                    public class Web263MeshOffload { public static boolean saturated() { return false; } }""",
                "WebWorkerLifecycle": """package net.minecraft.client.web;
                    public class WebWorkerLifecycle {
                        static java.util.List<String> serverDebugLines() {
                            return java.util.List.of("Server: 20.0 TPS, 5.0 ms/tick (worst 8 ms)");
                        }
                    }""",
                "Timing": """package net.minecraft.client.web;
                    public class Timing {
                        public static void main(String[] args) {
                            WebChunkBuildQueue.setLowEnd(true);
                            assert WebChunkBuildQueue.frameBudgetNanos(60,0) == 6000000L;
                            WebChunkBuildQueue.setLowEnd(false);
                            assert WebChunkBuildQueue.frameBudgetNanos(60,0) == 12000000L;
                            assert WebChunkBuildQueue.LOADING_BUDGET_MS == 50;
                            for (int i = 0; i < 5000; ++i) {
                                long t = i * 1100000000L;
                                WebFrameProbe.record(new long[]{t,t,t,t+1000000000L,t+1000002000L,t+1000003000L},
                                                     new int[]{500000});
                            }
                            System.out.println(WebFrameProbe.toJson());
                            WebFrameProbe.reset();
                            System.out.println(WebFrameProbe.toJson());
                        }
                    }""",
            }
            for name, source in sources.items():
                (root / (name + ".java")).write_text(source, encoding="utf8")
            subprocess.run(["javac", "-d", ".", *[p.name for p in root.glob("*.java")]],
                           cwd=root, check=True, timeout=30)
            output = subprocess.check_output(["java", "-ea", "-cp", ".", "net.minecraft.client.web.Timing"],
                                             cwd=root, text=True, timeout=30)
            sample, reset = map(json.loads, output.splitlines())
            self.assertEqual(sample["micros"]["runFrame"], 5_000_000_000)
            self.assertEqual(sample["innerMicros"], {"draw": 2_500_000_000, "unattributed": 2_500_000_000})
            self.assertEqual(sample["micros"]["postFrameChunks"], 10000)
            self.assertEqual(sample["micros"]["server"], 0)
            self.assertIn("20.0 TPS", sample["workerTicks"])
            self.assertEqual(reset["micros"]["frame"], 0)
