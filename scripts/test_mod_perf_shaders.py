"""Mod hot paths and runtime shader regression tests. Optional integration uses local build assets."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "target_teavm_263/src/main/java/com/mojang"
GPU = JAVA / "blaze3d/webgpu/WebGpuNatives.java"
SHADER = JAVA / "renderpearl/frontend/shaders/RuntimeModShader.java"
TRANSLATOR = ROOT / "target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js"


def run(*args, data=None, **kw):
    result = subprocess.run(args, input=data, capture_output=True, encoding="utf-8", **kw)
    if result.returncode:
        raise AssertionError(result.stderr + result.stdout[-500:])
    return result.stdout


# Exercise the real front end, both back ends, Minecraft's includes and the shipped
# WGSL translator in an isolated temporary directory. No game initialization.
HARNESS = r"""
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.frontend.shaders.RuntimeModShader;
import java.util.*;
import java.nio.file.*;
class Emit {
 public static void main(String[] args) throws Exception {
  for (String name : args) {
   var type = name.endsWith(".vsh") ? ShaderType.VERTEX : ShaderType.FRAGMENT;
   var source = Files.readString(Path.of(name));
   try {
    var shader = RuntimeModShader.compile(name, source, type, null, null, name).runtimeShader;
    if (name.startsWith("TRANSMITTANCE_") && shader.reflection().outputs().isEmpty())
        throw new AssertionError("unreflected coefficient array " + name);
    int binding = 0;
    for (var d : shader.reflection().descriptors()) d.binding(binding++);
    Files.writeString(Path.of(name+".es"), shader.emitWebGlEs());
    Files.writeString(Path.of(name+".vk"), shader.emitVulkanGlsl450(new HashMap<>()));
   } catch (Exception ex) { Files.writeString(Path.of(name+".error"), ex.toString()); }
  }
 }
}
"""
ASSETS = r"""
package net.minecraft.client.web;
public class WebPackResources {
 public static byte[] rawAsset(String name) {
  try (var s = WebPackResources.class.getClassLoader().getResourceAsStream(name)) {
   return s == null ? null : s.readAllBytes();
  } catch(java.io.IOException ex) { throw new RuntimeException(ex); }
 }
}
"""
WGSL = r"""
const fs=require("fs"), w=new WebAssembly.Instance(new WebAssembly.Module(fs.readFileSync(process.argv[1])),{}).exports;
const sources=JSON.parse(fs.readFileSync(0,"utf8")),result={};
const input=w.mcw_alloc(1024*1024);
for(const [name,source] of Object.entries(sources)){
 const b=Buffer.from(source);
 new Uint8Array(w.memory.buffer,input,b.length).set(b);
 const p=w.mcw_translate(+name.endsWith(".fsh"),input,b.length,0,0);
 const size=new DataView(w.memory.buffer).getUint32(p,true);
 const r=JSON.parse(Buffer.from(w.memory.buffer,p+4,size).toString());
 result[name]=r.ok?r.stage.wgsl:{error:r.error};
 w.mcw_free_result(p);
}
process.stdout.write(JSON.stringify(result));
"""
BROWSER = r"""
async ([glsl,wgsl])=>{
 const gl=document.createElement("canvas").getContext("webgl2");
 const device=await navigator.gpu.requestAdapter(); const gpu=device && await device.requestDevice();

 const errors=gpu?{}:{WebGPU:"adapter unavailable"};
 for(const [key,source] of Object.entries(glsl)){
  const sh=gl.createShader(key.endsWith(".fsh")?gl.FRAGMENT_SHADER:gl.VERTEX_SHADER);
  gl.shaderSource(sh,source); gl.compileShader(sh);
  if(!gl.getShaderParameter(sh,gl.COMPILE_STATUS)) errors[key+' ES']=gl.getShaderInfoLog(sh);
  gl.deleteShader(sh);
  if(wgsl[key].error){errors[key+' Naga']=wgsl[key].error;continue;}
  if(!gpu)continue;
  gpu.pushErrorScope('validation');
  const mod=gpu.createShaderModule({code:wgsl[key]});
  const err=await gpu.popErrorScope();
  if(err) errors[key+' WGSL']=err.message;
 }
 return errors;
}
"""


def stages(archive, mc):
    yield "screenquad.vsh", mc.read("assets/minecraft/shaders/core/screenquad.vsh").decode()
    for path in archive.namelist():
        if not path.endswith((".vsh", ".fsh")):
            continue
        name = path.split("/")[-1]
        src = archive.read(path).decode()
        if name == "vfx_surface.fsh":
            src = "#define FOAM\n" + src
        if name == "vfx_bloom_up.fsh":
            src = "#define BLOOM_SCALE 1.0\n#define BLOOM_CAP 1.0\n" + src
        yield name, src
        if name in ("vfx_shadow_caster.vsh", "vfx_shadow_caster.fsh"):
            yield "leaves_" + name, "#define VFX_SOLID_LEAVES\n" + src
        if name in ("vfx_block.fsh", "vfx_entity.fsh", "vfx_item.fsh", "vfx_surface.fsh", "vfx_terrain.fsh", "vfx_gpu_grass.fsh"):
            yield "fog_" + name, "#define VFX_SELF_FOG\n#define VFX_LIGHT\n" + src
        if name == "vfx_terrain.fsh":
            yield "sway_" + name, "#define VFX_SWAY\n#define VFX_SHADOWS\n" + src
        if "minecraft:oit.glsl" in src and name.endswith(".fsh") and "sodium" not in name:
            for stage in ("DEPTH_BOUNDS", "TRANSMITTANCE", "ACCUMULATE"):
                defs = f"#define OIT\n#define OIT_{stage}\n"
                if stage != "ACCUMULATE":
                    defs += "#define OIT_ALPHA_ONLY\n"
                for rank in ((1, 2, 3) if name == "vfx_fire.fsh" else (2,)):
                    count = 2 << rank
                    coeffs = (f"#define OIT_COEFF_COUNT {count}\n#define OIT_COEFF_ATTACHMENT_COUNT {count // 4}\n"
                              f"#define OIT_WAVELET_RANK {rank}\n")
                    yield f"{stage}_{count}_" + name, defs + coeffs + src


class GlslEsImplicitCastTests(unittest.TestCase):
    def test_glsl_es_implicit_int_to_float_casts(self):
        jdk_home = os.getenv("JDK25_HOME") or os.getenv("JAVA_HOME") or ""
        jdk_bin = str(Path(jdk_home) / "bin") if jdk_home else None
        javac = (shutil.which("javac", path=jdk_bin) if jdk_bin else None) or shutil.which("javac")
        java = (shutil.which("java", path=jdk_bin) if jdk_bin else None) or shutil.which("java")
        if not javac or not java:
            self.skipTest("JDK needed for GlslEs unit test")
        glsl_es = ROOT / "game263-teavm/src/main/java/com/mojang/blaze3d/webgl/GlslEs.java"
        probe = r"""
package com.mojang.blaze3d.webgl;

public class GlslEsCastProbe {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    public static void main(String[] args) {
        String shader =
            "#version 330\n"
            + "#define HALF 2\n"
            + "#if HALF / 2 == 1\n"
            + "uniform sampler2D DiffuseSampler0;\n"
            + "uniform sampler3D VolumeSampler;\n"
            + "layout(std140) uniform DiagramConfig {\n"
            + "    vec2 InSize;\n"
            + "    float FadeScale;\n"
            + "} _uniform_instance_00_00;\n"
            + "in vec2 texCoord;\n"
            + "out vec4 fragColor;\n"
            + "const float offset = 2;\n"
            + "int keepInt(int size) {\n"
            + "    int halfInt = size / 2;\n"
            + "    return halfInt + (gl_VertexID & 1);\n"
            + "}\n"
            + "float sdScene(vec2 pos, vec2 size) {\n"
            + "    int n = 4;\n"
            + "    // size / 2 comment stays untouched\n"
            + "    vec2 a = pos - (size / 2);\n"
            + "    vec2 b = 2 * size + size / n;\n"
            + "    vec2 c = size + 1 / 2;\n"
            + "    vec2 d = _uniform_instance_00_00.InSize / 2;\n"
            + "    float e = 1 - _uniform_instance_00_00.FadeScale;\n"
            + "    a /= 2;\n"
            + "    return a.x + b.y + c.x + d.x + e;\n"
            + "}\n"
            + "void main() {\n"
            + "    vec2 already = vec2(textureSize(DiffuseSampler0, 0));\n"
            + "    ivec2 rawInt = textureSize(DiffuseSampler0, 0);\n"
            + "    vec2 size = textureSize(DiffuseSampler0, 0);\n"
            + "    vec2 halfSize = textureSize(DiffuseSampler0, 0) / 2;\n"
            + "    vec3 vol = textureSize(VolumeSampler, 0);\n"
            + "    size = textureSize(DiffuseSampler0, 0);\n"
            + "    float arr[4];\n"
            + "    int idx = keepInt(4);\n"
            + "    float v = arr[idx + 1] + sdScene(texCoord * size, size);\n"
            + "    fragColor = vec4(already + halfSize + vol.xy, v + offset + float(rawInt.x), 1.0);\n"
            + "}\n"
            + "#endif\n";

        String once = GlslEs.addExplicitIntToFloatCasts(shader);
        String twice = GlslEs.addExplicitIntToFloatCasts(once);
        check(once.equals(twice), "Not idempotent:\n" + once + "\n---\n" + twice);

        check(once.contains("#define HALF 2"), "Preprocessor define modified");
        check(once.contains("#if HALF / 2 == 1"), "Preprocessor #if modified");
        check(once.contains("const float offset = 2.0;"), "Bare float init not cast:\n" + once);
        check(once.contains("int halfInt = size / 2;"), "Shadowed int division corrupted:\n" + once);
        check(once.contains("(gl_VertexID & 1)"), "Bitwise op corrupted");
        check(once.contains("// size / 2 comment stays untouched"), "Comment corrupted");
        check(once.contains("vec2 a = pos - (size / 2.0);"), "vec2 / int literal not cast:\n" + once);
        check(once.contains("vec2 b = 2.0 * size + size / float(n);"), "int*vec2 or vec2/intVar not cast:\n" + once);
        check(once.contains("vec2 c = size + 1 / 2;"), "Precedence violated for size + 1 / 2:\n" + once);
        check(once.contains("vec2 d = _uniform_instance_00_00.InSize / 2.0;"), "UBO member / int not cast:\n" + once);
        check(once.contains("float e = 1.0 - _uniform_instance_00_00.FadeScale;"), "int - UBO float not cast:\n" + once);
        check(once.contains("a /= 2.0;"), "Compound /= int not cast:\n" + once);
        check(once.contains("vec2 already = vec2(textureSize(DiffuseSampler0, 0));"), "Already-cast textureSize double-wrapped:\n" + once);
        check(once.contains("ivec2 rawInt = textureSize(DiffuseSampler0, 0);"), "ivec2 textureSize corrupted:\n" + once);
        check(once.contains("vec2 size = vec2(textureSize(DiffuseSampler0, 0));"), "vec2 textureSize init not cast:\n" + once);
        check(once.contains("vec2 halfSize = vec2(textureSize(DiffuseSampler0, 0)) / 2.0;"), "Chained textureSize / 2 not cast:\n" + once);
        check(once.contains("vec3 vol = vec3(textureSize(VolumeSampler, 0));"), "vec3 textureSize init not cast:\n" + once);
        check(once.contains("size = vec2(textureSize(DiffuseSampler0, 0));"), "vec2 textureSize reassign not cast:\n" + once);
        check(once.contains("arr[idx + 1]"), "Array subscript index corrupted:\n" + once);
    }
}
"""
        with tempfile.TemporaryDirectory() as td:
            driver = Path(td) / "GlslEsCastProbe.java"
            driver.write_text(probe, encoding="utf-8", newline="\n")
            run(javac, "-encoding", "UTF-8", "-d", td, str(glsl_es), str(driver), cwd=td)
            run(java, "-cp", td, "com.mojang.blaze3d.webgl.GlslEsCastProbe", cwd=td)


class RealShaders(unittest.TestCase):
    @unittest.skipUnless(os.getenv("WEBCRAFT_SHADER_BUILD"), "requires local linked checkout and JARs")
    def test_immersive(self):
        from playwright.sync_api import sync_playwright
        from bake_shaders_263 import library_classpath
        from buildlib import paths, tools
        build = Path(os.environ["WEBCRAFT_SHADER_BUILD"])
        jdk = Path(os.environ["JDK25_HOME"]) / "bin"
        minecraft = Path(tools.default_minecraft_dir())
        vanilla = minecraft / "versions" / paths.VERSION / (paths.VERSION + ".jar")
        jar = Path(tempfile.gettempdir()) / "ImmersiveVFX-2.4.0-fabric.jar"
        browser = ROOT / "game263-teavm/src/main/java/com/mojang"
        wasm = build / paths.BUILD / "wgsl-translator/minecraft_web_wgsl.wasm"
        with tempfile.TemporaryDirectory() as td, zipfile.ZipFile(jar) as archive, zipfile.ZipFile(vanilla) as mc:
            base = Path(td)
            cp = os.pathsep.join(map(str, [td, build / "target_teavm_263/build/classes/java/main",
                vanilla, jar, *library_classpath(vanilla.with_suffix(".json"), minecraft / "libraries")]))
            (base / "Emit.java").write_text(HARNESS)
            (base / "WebPackResources.java").write_text(ASSETS)
            run(jdk / "javac", "-proc:none", "-cp", cp, "-d", td, SHADER, "Emit.java", "WebPackResources.java",
                browser / "blaze3d/webgl/GlslEs.java", browser / "renderpearl/backend/browser/RenderPearlGlslEs.java", cwd=td)
            files = dict(stages(archive, mc))
            for name, src in files.items():
                (base / name).write_text(src, encoding="utf-8", newline="\n")
            run(jdk / "java", "-cp", cp, "Emit", *files, cwd=td)
            errors = {p.stem: p.read_text() for p in base.glob("*.error")}
            for name in files:
                if name.startswith("vfx_sodium_"):
                    self.assertIn("unresolved include 'sodium:", errors.pop(name))
            es = {p.stem: p.read_text() for p in base.glob("*.es")}
            vk = {p.stem: p.read_text() for p in base.glob("*.vk")}
            self.assertEqual(es.keys(), vk.keys())
            self.assertEqual(len(es) + len(errors), len(files) - 2)
            wgsl = json.loads(run("node", "-e", WGSL, wasm, data=json.dumps(vk)))
            with sync_playwright() as pw:
                chrome = pw.chromium.launch(executable_path=os.getenv("CHROME_PATH"))
                page = chrome.new_page()
                page.route("https://localhost/**", lambda r: r.fulfill(body="ok"))
                page.goto("https://localhost/")
                errors.update(page.evaluate(BROWSER, [es, wgsl]))
                chrome.close()
            self.assertEqual(len(errors), 0, "\n".join(k+" "+str(v)[:550] for k,v in errors.items()))


def translator_probe(js, *args):
    run("node", "-e", r"""
const assert=require("node:assert/strict"), fs=require("node:fs"), vm=require("node:vm");
const ctx={TextDecoder, TextEncoder, performance, console, setTimeout, clearTimeout, Uint8Array};
ctx.self=ctx.window=ctx;
vm.runInNewContext(fs.readFileSync(process.argv[1],"utf8").replace("const api={",
 "const api={engineSoundPhysics,compileJvmMethod,soundPhysicsBudget,spriteRolls,")
 .replace("const fn=factory(_CH,C,Math,BigInt,void 0);","self.constants=C;self.body=body;const fn=factory(_CH,C,Math,BigInt,void 0);"),ctx);
const T=ctx.EaglerJvmTranslator;
""" + js, TRANSLATOR, *args)


class ModHotPaths(unittest.TestCase):
    def test_direct_level_and_ignored_voxel(self):
        translator_probe(r"""
const hooks=new Map(), clips=[];
const rt={
 _classExists:()=>true,
 newInstance(name,desc,a){
  if(name.endsWith("UnsafeClientLevel"))return {__cls:name,clientLevel:a[0]};
  if(name.endsWith("Vec3"))return {x:a[0],y:a[1],z:a[2]};
  assert.ok(name.endsWith("ClipContext"));
  assert.deepEqual(Array.from(a.slice(2)),["COLLIDER","ANY","empty"]);
  return {from:a[0],to:a[1]};
 },
 getField:(obj,owner,name)=>obj[name], getStatic:(o,n)=>n, invokeStatic:(o,n)=>n,
 invokeVirtual(obj,name,d,args){
  if(name==="clip"){clips.push(args[0]);return obj.hits.shift();}
  if(name==="getBlockPos")return obj;
  if(name==="equals")return obj===args[0];
  return obj[name.slice(3).toLowerCase()];
 }
};
T.engineSoundPhysics(rt,{answer:(owner,key,fn)=>hooks.set(key.split("(")[0],fn)});
const ignored={x:-2,y:2,z:0},wall={x:-3,y:2,z:0};
const world={hits:[ignored,wall,wall,ignored,"miss"]};
hooks.get("updateLevelCache")(rt,world,null,0n);
const view=hooks.get("getClientLevelProxy")(rt,{level:world});
for(let i=0;i<2000;i++)hooks.get("tickLevelCache")(rt,world);
assert.equal(view,hooks.get("getClientLevelProxy")(rt,{level:world}));
assert.notEqual(view,hooks.get("getClientLevelProxy")(rt,{level:{}}));
assert.equal(null,hooks.get("getClientLevelProxy")(rt,{level:null}));
const cast=hooks.get("rayCast"),from={x:-1.25,y:2.2,z:0.1},to={...from,x:-70};
assert.equal(cast(rt,view,from,to,ignored),wall);
assert.equal(clips.length,2);
assert.ok(clips[1].from.x < -2 && clips[1].from.x > -2.001);
assert.equal(cast(rt,view,from,to,null),wall);
assert.equal(clips.length,3);
assert.equal(cast(rt,view,from,from,ignored),"miss");
assert.equal(clips[4].from,from);
""")

    def test_acoustic_burst_and_sprite_limits(self):
        translator_probe(r"""
const rt={};let next;
ctx.requestAnimationFrame=cb=>{next=cb;};
const rays=()=>T.soundPhysicsBudget(rt,"environmentEvaluationRayCount",32);
const bounce=()=>T.soundPhysicsBudget(rt,"environmentEvaluationRayBounces",4);
assert.equal(rays(),8);assert.equal(bounce(),3);assert.equal(rays(),8);
for(let i=0;i<100;i++){assert.equal(rays(),2);assert.equal(bounce(),2);}
next();assert.equal(rays(),8);
assert.equal(T.soundPhysicsBudget(rt,"maxOcclusionRays",16),8);
assert.equal(T.soundPhysicsBudget(rt,"maxOcclusionRays",3),3);
assert.equal(T.soundPhysicsBudget(rt,"soundUpdateInterval",5),10);
assert.equal(T.soundPhysicsBudget(rt,"soundUpdateInterval",30),30);
const single={__cls:"net/minecraft/client/renderer/block/dispatch/SingleVariant"};
for(const n of [512,4096]){
 assert.equal(T.spriteRolls(single,n),1);
 assert.equal(T.spriteRolls({},n),32);
 assert.equal(T.spriteRolls({},1),1);
}
""")

    def test_real_bytecode_when_installed(self):
        temp = Path(tempfile.gettempdir())
        jars = [temp / "ImmersiveVFX-2.4.0-fabric.jar", temp / "sound-physics-remastered-fabric-1.5.5+26.3.jar"]
        if not all(p.exists() for p in jars):
            self.skipTest("local mod JARs unavailable")
        translator_probe(r"""
const rt=T.createRuntime();
for(const [i,name,method,expected] of [
 [2,"VfxMaterials","build",["spriteRolls"]], [2,"VfxGrass","collect",["spriteRolls"]],
 [3,"SoundPhysics","evaluateEnvironment",["environmentEvaluationRayCount","environmentEvaluationRayBounces"]],
 [3,"SoundPhysics","runOcclusion",["maxOcclusionRays"]], [3,"SoundSystemMixin","tickNonPaused",["soundUpdateInterval"]]
]){
 const z=T.unzipJar(new Uint8Array(fs.readFileSync(process.argv[i])));
 const entry=Array.from(z.keys()).find(k=>k.endsWith("/"+name+".class"));
 const c=T.parseClass(z.get(entry)),md=c.methods.find(m=>m.name===method);
 const compiled=T.compileJvmMethod(rt,c,md);
 for(const marker of expected){
  if(marker==="spriteRolls")assert.ok(ctx.constants.includes(T.spriteRolls),name);
  else assert.ok(ctx.body.includes(marker),marker);
 }
 if(name==="VfxMaterials")assert.ok(ctx.body.includes("stepTrip"));
 if(name==="VfxGrass"){
  const mc="net/minecraft/", renderer=mc+"client/renderer/", dispatch=renderer+"block/dispatch/";
  const model=dispatch+"SingleVariant", part=dispatch+"BlockStateModelPart";
  const models=renderer+"block/BlockStateModelSet",quad=mc+"client/resources/model/geometry/BakedQuad";
  let rolls=0,faces=0;
  const sprite={__cls:renderer+"texture/TextureAtlasSprite"};
  const list=()=>rt.newInstance("java/util/ArrayList","()V",[]);
  const add=(l,v)=>rt.invokeVirtual(l,"add","(Ljava/lang/Object;)Z",[v]);
  const quads=list();add(quads,{__cls:quad});
  rt.registerNativeClass(mc+"util/RandomSource",{staticMethods:{create(){return {};}}});
  rt.registerNativeClass(c.name,{staticFields:{DIRECTIONS:Array(7).fill(null)}});
  rt.registerNativeClass(models,{methods:{get(){return {__cls:model};}}});
  rt.registerNativeClass(model,{methods:{collectParts(rng,parts){rolls++;add(parts,{__cls:part});}}});
  rt.registerNativeClass(part,{methods:{getQuads(){faces++;return quads;}}});
  rt.registerNativeClass(quad,{methods:{materialInfo(){return {__cls:quad+"$MaterialInfo"};}}});
  rt.registerNativeClass(quad+"$MaterialInfo",{methods:{sprite(){return sprite;}}});
  const sprites=list();
  compiled(rt,[{__cls:c.name,sprites},{__cls:models},{},rt.newInstance("java/util/HashSet","()V",[])]);
  assert.equal(rolls,1);
  assert.equal(faces,7);
  assert.equal(rt.invokeVirtual(sprites,"size","()I",[]),1);
  assert.equal(rt.invokeVirtual(sprites,"get","(I)Ljava/lang/Object;",[0]),sprite);
 }
}
""", *jars)

    def test_registry_cleanup_is_limited_to_mod_boundaries(self):
        edits = json.loads((ROOT / "patches/port263/net/minecraft/core/MappedRegistry.json").read_text())
        text = "".join(piece for e in edits for piece in
                       ([e["insert"]] if isinstance(e["insert"], str) else e["insert"]) if isinstance(piece, str))
        self.assertIn("pending != null && !pending.isEmpty()", text)
        self.assertIn("pending.clear()", text)
        self.assertIn("this.key(), pending.size()", text)
        self.assertIn("webDiscardOrphanIntrusiveHolders();\n      this.freeze()", text)
        self.assertEqual(text.count("webDiscardOrphanIntrusiveHolders();"), 2)
        self.assertNotIn("byKey.clear()", text)
        self.assertNotIn("byValue.clear()", text)
        tr = TRANSLATOR.read_text(encoding="utf-8")
        self.assertIn("discardOrphanIntrusiveHolders(rt);", tr)
        self.assertIn('"webDiscardOrphanIntrusiveHolders","()V"', tr)

    def test_error_scope_and_command_replay(self):
        from webgpu_selfcheck import extract_helper_js
        helper = extract_helper_js(GPU.read_text(encoding="utf-8"))
        run("node", "-e", r"""
const assert=require("node:assert/strict");
global.window=global; global.location={search:''};
const G=Function(require("fs").readFileSync(0,"utf8")+"\nreturn window.__mcgpu;")();
let depth=0,error=null,submits=0,guardedSubmits=0;
const invalid={message:"invalid"};
G.errors=0;
G.dev={
 pushErrorScope(k){assert.equal(k,"validation");depth++;},
 popErrorScope(){depth--;const e=error;error=null;return Promise.resolve(e);},
 createCommandEncoder(){return {finish(){return {};}};},
 queue:{submit(){submits++;if(depth>0)guardedSubmits++;}},
 createShaderModule({code}){
  assert.equal(depth,1);
  if(code==="throw")throw Error(code);
  if(code==="invalid")error=invalid;
  return {};
 },
 createRenderPipeline({label}){
  assert.equal(depth,1);
  if(label==="throw")throw Error(label);
  if(label==="bad")error=invalid;
  return {};
 },
 createRenderPipelineAsync(){assert.equal(depth,1);return Promise.reject(invalid);}
};
(async()=>{
 assert.equal(G.modModule("throw","broken"),null);
 const bad=G.modModule("invalid","bad"),good=G.modModule("ok","good");
 await Promise.resolve();
 assert.ok(bad.__invalid);
 const pipeline=(v,l)=>G.pipeline(v,null,{},"{}",l);
 assert.ok(pipeline(bad,"bad").__unavailable);
 assert.ok(pipeline(good,"throw").__unavailable);
 const broken=pipeline(good,"bad"), valid=pipeline(good,"good");
 // Valid one-shot mod pipelines must execute immediately on first draw (e.g. skin readback copy),
 // with submit wrapped in a validation error scope while pipeline validation is pending.
 assert.equal(valid.__unavailable,false);
 assert.equal(valid.__modPending,true);
 G.encoder();
 const firstCmds=new Int32Array([1,G.put(valid),7,3,1,0,0]);
 global.__teavmMemory=firstCmds;
 let firstDraws=0;
 G.replay({setPipeline(p){assert.equal(p,valid);},draw(){firstDraws++;}},0,firstCmds.length);
 assert.equal(firstDraws,1);
 assert.equal(G.encPendingMod,true);
 G.finishAndSubmit();
 assert.equal(submits,1);assert.equal(guardedSubmits,1);
 let ready=0;G.pipelineAsync(good,null,{},"{}","bad",()=>ready++);
 await new Promise(r=>setImmediate(r));
 assert.equal(ready,0);assert.equal(depth,0);assert.equal(G.errors,0);
 assert.ok(broken.__unavailable);assert.equal(broken.__modPending,false);
 assert.equal(valid.__unavailable,false);assert.equal(valid.__modPending,false);
 const cmds=new Int32Array([1,G.put(broken),2,0,1,10,6,0,0,0,0,0,7,0,0,0,0,8,0,0,0,9,0,0,10,0,0,0,11,0,0,
                            1,G.put(valid),7,3,1,0,0]);
 global.__teavmMemory=cmds;
 let draws=0;
 G.replay({setPipeline(p){assert.equal(p,valid);},draw(){draws++;}},0,cmds.length);
 assert.equal(draws,1);
})().catch(e=>{console.error(e);process.exitCode=1;});
""", data=helper)

    def test_glsl450_fragment_emits_derivative_uniformity_directive(self):
        lib_rs = (ROOT / "tools/wgsl-translator/src/lib.rs").read_text(encoding="utf-8")
        self.assertIn("stage == ShaderStage::Fragment", lib_rs)
        self.assertIn("translated.wgsl.insert_str(0, DIRECTIVES);", lib_rs)
        wgsl_js = (ROOT / "target_teavm_263/wasm-gc/minecraft-web-wgsl.js").read_text(encoding="utf-8")
        self.assertIn("diagnostic(off, derivative_uniformity);", wgsl_js)
        wasm = ROOT / "build/wgsl-translator/minecraft_web_wgsl.wasm"
        if wasm.is_file():
            frag = (
                "#version 450\n"
                "layout(set=0, binding=0) uniform texture2D ShadowMap_texture;\n"
                "layout(set=0, binding=1) uniform sampler ShadowMap_sampler;\n"
                "layout(location=0) in vec2 uv;\n"
                "layout(location=1) in float ndm;\n"
                "layout(location=0) out vec4 fragColor;\n"
                "void main() {\n"
                "    float lit = 1.0;\n"
                "    if (ndm > 0.0) { lit = texture(sampler2D(ShadowMap_texture, ShadowMap_sampler), uv).r; }\n"
                "    fragColor = vec4(lit);\n"
                "}\n"
            )
            out = json.loads(run("node", "-e", WGSL, str(wasm), data=json.dumps({"scene.fsh": frag})))
            self.assertIsInstance(out["scene.fsh"], str, out["scene.fsh"])
            self.assertTrue(
                out["scene.fsh"].startswith("diagnostic(off, derivative_uniformity);\n"),
                out["scene.fsh"][:200],
            )
