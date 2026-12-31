#!/usr/bin/env python3
"""Regression tests for shader clouds and hand lighting, Nether mob spawning, WebLOD masking,
audio voice management, and terrain/F3 crosshair/glint rendering fixes.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


def find_java() -> str | None:
    for env_key in ("JDK25_HOME", "JDK17_HOME", "JAVA_HOME"):
        home = os.getenv(env_key)
        if home:
            found = shutil.which("java", path=str(Path(home) / "bin"))
            if found:
                return found
    for candidate in (Path(r"C:\Users\PC\Tools\jdk-25\bin\java.exe"), Path(r"C:\Users\PC\Tools\jdk-17\bin\java.exe")):
        if candidate.is_file():
            return str(candidate)
    return shutil.which("java")


def patch_inserted_text(rel_patch: str) -> str:
    edits = json.loads((ROOT / rel_patch).read_text(encoding="utf-8"))
    parts: list[str] = []
    for ed in edits:
        ins = ed.get("insert")
        if isinstance(ins, str):
            parts.append(ins)
        elif isinstance(ins, list):
            for piece in ins:
                if isinstance(piece, str):
                    parts.append(piece)
    return "\n".join(parts)


class ShaderCloudsTests(unittest.TestCase):
    def test_pack_properties_and_backend_contract(self):
        shader_pack = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPack.java").read_text(encoding="utf-8")
        pack_programs = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/PackPrograms.java").read_text(encoding="utf-8")
        backend = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPackBackend.java").read_text(encoding="utf-8")
        shader_packs = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPacks.java").read_text(encoding="utf-8")
        cloud_renderer = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderCloudRenderer.java").read_text(encoding="utf-8")

        self.assertIn("public String clouds;", shader_pack)
        self.assertIn('case "clouds":', pack_programs)
        self.assertIn("this.cloudsDisabled =", pack_programs)
        for method in ("setCloudDrawState(", "cloudsSetting(", "isCloudsDisabled("):
            self.assertIn(method, backend)
        for method in ("beginCloudDraw(", "endCloudDraw(", "cloudsSetting(", "isCloudsDisabled("):
            self.assertIn(method, shader_packs)
        self.assertIn("ShaderPacks.beginCloudDraw()", cloud_renderer)
        self.assertIn("ShaderPacks.endCloudDraw()", cloud_renderer)
        self.assertIn("RenderPipelines.ENTITY_TRANSLUCENT_CULL", cloud_renderer)
        self.assertIn("RenderPipelines.ENTITY_TRANSLUCENT", cloud_renderer)

    def test_webgl2_and_webgpu_runtimes_route_clouds_to_gbuffers_clouds(self):
        gl_rt = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPackRuntime.java").read_text(encoding="utf-8")
        wgpu_rt = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/WebGpuShaderPackRuntime.java").read_text(encoding="utf-8")
        lvl_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/LevelRenderer.json")

        for rt_name, src in (("WebGL2", gl_rt), ("WebGPU", wgpu_rt)):
            with self.subTest(runtime=rt_name):
                self.assertIn("this.cloudDrawActive", src)
                self.assertIn('resolveWorldGroup("gbuffers_clouds")', src)
                self.assertIn("ShaderUniforms.STAGE_CLOUDS", src)
                self.assertIn("public void setCloudDrawState(", src)
                self.assertIn("public boolean isCloudsDisabled(", src)

        self.assertIn("web263ShaderCloudRenderer", lvl_patch)
        self.assertIn("web263EffectiveCloudStatus", lvl_patch)

    def test_shader_cloud_color_quantization_java(self):
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        src = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderCloudRenderer.java").read_text(encoding="utf-8")
        m = re.search(r"static int quantizeCloudColor\(.*?\n\t\}", src, re.S)
        self.assertIsNotNone(m)
        fixture = f"""
class TestCloudQuant {{
    static class ARGB {{
        static int alpha(int c) {{ return (c >>> 24) & 0xFF; }}
        static int red(int c) {{ return (c >>> 16) & 0xFF; }}
        static int green(int c) {{ return (c >>> 8) & 0xFF; }}
        static int blue(int c) {{ return c & 0xFF; }}
    }}
    {m.group(0)}
    public static void main(String[] args) {{
        int day1 = quantizeCloudColor(0xCCFFFFFF);
        int day2 = quantizeCloudColor(0xCCFEFEFE);
        assert day1 == day2 : "Small 1-bit color drift should not force VB rebuild";
        int sunset = quantizeCloudColor(0xCCFF8844);
        int night = quantizeCloudColor(0xCC111828);
        assert day1 != sunset && sunset != night : "Distinct time-of-day tints must rebuild";
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestCloudQuant.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)


class ShaderHandLightTests(unittest.TestCase):
    def test_hand_light_is_scoped_to_submission(self):
        patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/GameRenderer.json")
        # The submit call and finally keyword are copied from vanilla source.
        save = patch.index("int savedLight = avatar.lightCoords;")
        apply = patch.index("ShaderPacks.handLightCoords(savedLight);")
        restore = patch.index("avatar.lightCoords = savedLight")
        self.assertLess(save, apply)
        self.assertLess(apply, restore)

    def test_shader_and_level_renderer_web_hooks_exported_in_engine_txt(self):
        only_map = {}
        keep_set = set()
        for raw in (ROOT / "scripts/mod_engine/engine.txt").read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if line.startswith("only "):
                parts = line.split()
                only_map.setdefault(parts[1], set()).update(parts[2:])
            elif line.startswith("keep "):
                keep_set.add(line.split()[1])

        sp_cls = "net/minecraft/client/web/shaderpack/ShaderPacks"
        self.assertIn(sp_cls, keep_set)
        sp_allowed = only_map.get(sp_cls, set())
        self.assertIn("handLightCoords", sp_allowed)
        # Every ShaderPacks.<method>() call injected into a non-backend Mojang patch must be
        # callable when a Fabric mod mixes into that Mojang method (otherwise translated bytecode
        # throws SecurityException: ShaderPacks.<method> is not for mods on the first world frame).
        call_re = re.compile(r"ShaderPacks\.([A-Za-z0-9_]+)\s*\(")
        for sub in ("twins", "port263"):
            for patch_file in sorted((ROOT / "patches" / sub).rglob("*.json")):
                rel = patch_file.relative_to(ROOT).as_posix()
                if "backend/opengl" in rel or "webgpu" in rel:
                    continue
                inserted = patch_inserted_text(rel)
                for method in call_re.findall(inserted):
                    self.assertIn(
                        method,
                        sp_allowed,
                        f"{rel} calls ShaderPacks.{method}() but scripts/mod_engine/engine.txt omits it from only {sp_cls}",
                    )

        # LevelRenderer.compileSections also calls WebMods.engineMode() and WebMeshWorker.isActive().
        self.assertIn("net/minecraft/client/web/WebMeshWorker", keep_set)
        self.assertIn("isActive", only_map.get("net/minecraft/client/web/WebMeshWorker", set()))
        self.assertIn("engineMode", only_map.get("net/minecraft/client/web/mods/WebMods", set()))

    def test_dynamic_hand_light_java(self):
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        src = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack"
        uniforms = (src / "ShaderUniforms.java").read_text(encoding="utf-8")
        packs = (src / "ShaderPacks.java").read_text(encoding="utf-8")
        flags = re.findall(r"private boolean needs\w+ = true;", uniforms)
        mark = re.search(r"private void markUniformNeeded\(.*?\n\t\}", uniforms, re.S)
        light = re.search(r"\bint handLightCoords\(.*?\n\t\}", uniforms, re.S)
        hook = re.search(r"public static int handLightCoords\(.*?\n\t\}", packs, re.S)
        self.assertIsNotNone(mark)
        self.assertIsNotNone(light)
        self.assertIsNotNone(hook)
        fixture = """
class TestHandLight {
    static boolean active = true;
    static boolean isActive() { return active; }
    static Uniforms uniforms = new Uniforms();
    static class Slot { float[] value = new float[1]; }
    static class Uniforms {
        Slot s_heldBlockLightValue = new Slot(), s_heldBlockLightValue2 = new Slot();
        """ + "\n".join([*flags, mark.group(0), light.group(0)]) + """
    }
    """ + hook.group(0) + """
    public static void main(String[] args) {
        uniforms.s_heldBlockLightValue2.value[0] = 14;
        uniforms.needsHeldLight = false;
        uniforms.markUniformNeeded("nightVision");
        assert handLightCoords(0) == 0 : "unrelated player uniform";
        uniforms.markUniformNeeded("heldBlockLightValue2");
        assert handLightCoords(0) == 224 : "offhand torch, unlit main arm";
        assert handLightCoords(0x00900030) == 0x009000E0 : "preserve sky light";
        assert handLightCoords(0x005000F0) == 0x005000F0 : "brighter world light";
        uniforms.s_heldBlockLightValue.value[0] = 15;
        assert handLightCoords(0) == 240 : "strongest source wins, no addition";
        uniforms.s_heldBlockLightValue2.value[0] = 0;
        uniforms.needsHeldLight = false;
        uniforms.markUniformNeeded("heldBlockLightValue");
        assert handLightCoords(0) == 240 : "main hand only";
        active = false;
        assert handLightCoords(0) == 0 : "pack off or broken";
        active = true;
        uniforms.s_heldBlockLightValue.value[0] = 0;
        assert handLightCoords(0) == 0 : "empty hands";
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TestHandLight.java"
            path.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(path)], check=True)


class NetherMobSpawningTests(unittest.TestCase):
    def test_spawn_biomes_uses_exact_biome_key_not_8x8x8_quantization(self):
        src = (ROOT / "target_teavm_263/src/main/java/net/minecraft/server/Web263SpawnBiomes.java").read_text(encoding="utf-8")
        self.assertNotIn(">> 3", src, "8x8x8 spatial quantization smears Nether biome spawn tables/costs")
        self.assertIn("IdentityHashMap<Biome, MobSpawnSettings>", src)
        self.assertIn("level.getBiome(pos).value()", src)
        self.assertIn("serverLevel.hasChunk(", src)
        self.assertNotIn("Long.MIN_VALUE", src, "signed overflow on gameTime - Long.MIN_VALUE prevents expiry")

    def test_natural_spawner_preserves_custom_chunk_generator_mobs_at(self):
        patch = patch_inserted_text("patches/twins/net/minecraft/world/level/NaturalSpawner.json")
        self.assertIn("NoiseBasedChunkGenerator", patch)
        self.assertIn("FlatLevelSource", patch)
        self.assertIn("Web263SpawnBiomes.naturalMobSpawns", patch)

    def test_server_load_spawn_throttling_does_not_starve_nether_java(self):
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        src = (ROOT / "port263/java/net/minecraft/server/Web263ServerLoad.java").read_text(encoding="utf-8")
        m_spawn = re.search(r"public static boolean spawnThisTick\(.*?\n\t\}", src, re.S)
        m_cap = re.search(r"public static int scaleMobCap\(.*?\n\t\}", src, re.S)
        self.assertIsNotNone(m_spawn)
        self.assertIsNotNone(m_cap)
        fixture = f"""
class TestServerLoadSpawn {{
    private static int level;
    {m_spawn.group(0)}
    {m_cap.group(0)}
    public static void main(String[] args) {{
        for (int lv = 0; lv <= 3; lv++) {{
            level = lv;
            int ticks = 0;
            for (long t = 0; t < 16; t++) {{
                if (spawnThisTick(t)) ticks++;
            }}
            assert ticks >= 4 : "Level " + lv + " starved spawning to " + ticks + "/16 ticks";
            assert scaleMobCap(0) == 0;
            assert scaleMobCap(70) >= 46 : "Level " + lv + " crushed monster cap to " + scaleMobCap(70);
            assert scaleMobCap(2) >= 1 : "Low sim-distance creature cap must stay >= 1";
        }}
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestServerLoadSpawn.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)


class WebLodMaskingTests(unittest.TestCase):
    def test_lod_mesher_scans_lower_sections_and_masks_macro_and_camera_chunks(self):
        mesher = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/lod/WebLodMesher.java").read_text(encoding="utf-8")
        engine = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/lod/WebLodEngine.java").read_text(encoding="utf-8")

        self.assertIn("for (int secY = topSecY - 2; secY >= minSecY; secY--)", mesher)
        self.assertIn("chunk.isEmpty() || distSq <= 2 || isVanillaChunkCompiled(", mesher)
        self.assertIn("if (checkVanillaOverlap)", mesher)
        self.assertIn("this.padSolidY[pIdx] = VANILLA_SKIP_Y;", mesher)
        self.assertIn("splitMacroTileIntoChildren(", engine)
        self.assertIn("macroEnterDist(lowEnd, vanillaRd)", engine)
        self.assertIn("macroExitDist(lowEnd, vanillaRd)", engine)

    def test_macro_distances_always_clear_high_vanilla_rd_java(self):
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        engine = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/lod/WebLodEngine.java").read_text(encoding="utf-8")
        m = re.search(r"static int macroEnterDist\(.*?static int macroExitDist\(.*?\n\t\}", engine, re.S)
        self.assertIsNotNone(m)
        fixture = f"""
class TestMacroDist {{
    static final int MACRO_REGION_ENTER_DESKTOP = 68;
    static final int MACRO_REGION_EXIT_DESKTOP = 60;
    static final int MACRO_REGION_ENTER_LOW_END = 52;
    static final int MACRO_REGION_EXIT_LOW_END = 44;
    static class WebLodMesher {{ static final int MACRO_REGION_CHUNKS = 16; }}
    {m.group(0)}
    public static void main(String[] args) {{
        for (boolean lowEnd : new boolean[]{{false, true}}) {{
            for (int rd : new int[]{{8, 16, 32, 48, 64, 96}}) {{
                int exit = macroExitDist(lowEnd, rd);
                int enter = macroEnterDist(lowEnd, rd);
                assert exit >= rd + 20 : "Macro exit " + exit + " too close to vanillaRd " + rd;
                assert enter >= exit + 8 : "Macro hysteresis too narrow: " + enter + " vs " + exit;
            }}
        }}
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestMacroDist.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)

    def test_lod_trees_sampler_chunkdata_and_foliage_cliff_color_java(self):
        sampler = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerLodSampler.java").read_text(encoding="utf-8")
        chunk_data = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/lod/WebLodChunkData.java").read_text(encoding="utf-8")
        mesher = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/lod/WebLodMesher.java").read_text(encoding="utf-8")

        for mat in (
            "MAT_OAK_LEAVES", "MAT_SPRUCE_LEAVES", "MAT_BIRCH_LEAVES", "MAT_JUNGLE_LEAVES",
            "MAT_ACACIA_LEAVES", "MAT_DARK_OAK_LEAVES", "MAT_CHERRY_LEAVES", "MAT_PALE_OAK_LEAVES",
            "MAT_MANGROVE_LEAVES", "MAT_SNOWY_LEAVES",
        ):
            self.assertIn(f"lastSampledMat = WebLodMaterials.{mat};", sampler)

        for sym in ("stampProceduralTree4x4Mip0(", "stampProceduralTree4x4Mip1(", "shouldStampTreeCell(", "mip2ForestBump(", "l4ForestHeightBoost("):
            self.assertIn(sym, chunk_data)

        java = find_java()
        if not java:
            self.skipTest("JDK required")
        m = re.search(r"static int cliffColor\(final int topRgb, final int dropHeight, final int topY\).*?\n\t\}", mesher, re.S)
        self.assertIsNotNone(m)
        fixture = f"""
class TestLodTreeCliffColor {{
    {m.group(0)}
    public static void main(String[] args) {{
        assert cliffColor(0x417F23, 4, 70) == 0x417F23 : "Oak canopy sides must stay foliage green";
        assert cliffColor(0x238908, 5, 76) == 0x238908 : "Jungle canopy sides must stay foliage green";
        assert cliffColor(0x5E7A3E, 4, 70) == 0x5E7A3E : "Birch canopy sides must stay foliage green";
        assert cliffColor(0x365322, 5, 70) == 0x365322 : "Dark oak canopy sides must stay foliage green";
        assert cliffColor(0x477047, 6, 72) == 0x477047 : "Spruce canopy sides must stay conifer green";
        assert cliffColor(0x80781F, 4, 70) == 0x80781F : "Acacia canopy sides must stay olive foliage";
        assert cliffColor(0x7CA24C, 4, 70) == 0x7F8286 : "Plains grass cliff must expose stone";
        assert cliffColor(0xA49D49, 4, 70) == 0x7F8286 : "Savanna grass cliff must expose stone";
        assert cliffColor(0x417F23, 10, 70) == 0x7F8286 : "Tall sheer cliff drop >= 8 must expose stone";
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestLodTreeCliffColor.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)


class AudioVoiceManagementTests(unittest.TestCase):
    def test_pack_sounds_decode_once_and_release_urls(self):
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        src = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebAudio.java").read_text(encoding="utf-8")
        # Run WebAudio's cache and lifetime logic on the JVM with an observable browser boundary.
        methods = []
        for name in ("url", "load", "startFetchAndDecode", "drainDeferredLoads", "flushDeferredLoadsAsNull", "forget"):
            method = re.search(r"\t(?:public|private) static [^\n]+ " + name + r"\(.*?\n\t\}", src, re.S)
            self.assertIsNotNone(method, name)
            methods.append(method.group().replace("@Nullable ", ""))
        fixture = """
import java.util.*;
import java.util.function.Consumer;
class WebAudio {
    record AudioBuffer(String path) {}
    record AudioContext() {}
    static AudioContext ctx;
    static boolean audioAvailable;
    static int loadGeneration, decodeCount, failCount, opened;
    static Map<String, AudioBuffer> decoded = new HashMap<>();
    static Map<String, String> packStreams = new HashMap<>(), deferredLoads = new HashMap<>();
    static Map<String, List<Consumer<AudioBuffer>>> pending = new HashMap<>();
    static List<String> revoked = new ArrayList<>();
    static void ensureArmed() { audioAvailable = true; }
    static String objectPath(String key) { return key.startsWith("minecraft/") ? "objects/ab/abc" : null; }
    static String objectUrl(String path) { return "https://example.org/" + path; }
    static String packUrl(String key) { return key.startsWith("example/") ? "blob:" + (++opened) : null; }
    static void revokePackUrl(String path) { revoked.add(path); }
    static void fetchAndDecode(AudioContext c, String path, Consumer<AudioBuffer> done) {
        done.accept(new AudioBuffer(path));
    }
    public static void main(String[] args) {
        String key = "example/sounds/noise.ogg";
        List<AudioBuffer> results = new ArrayList<>();
        load(key, results::add);
        load(key, results::add);
        assert opened == 1 && results.isEmpty();
        drainDeferredLoads(ctx = new AudioContext());
        load(key, results::add);
        assert results.equals(Collections.nCopies(3, new AudioBuffer("blob:1")));
        assert decodeCount == 1 && revoked.equals(List.of("blob:1"));
        load("minecraft/sounds/click.ogg", results::add);
        assert results.get(3).path().equals("objects/ab/abc");
        load("missing/sounds/absent.ogg", results::add);
        assert results.get(4) == null;
        assert url(key).equals("blob:2") && url(key).equals("blob:2");
        ctx = null;
        load("example/sounds/deferred.ogg", results::add);
        forget();
        assert results.get(5) == null && revoked.equals(List.of("blob:1", "blob:2", "blob:3"));
        assert url(key).equals("blob:4");
    }
""" + "\n".join(methods) + "\n}"
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "WebAudio.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)

    def test_library_channel_and_webaudio_invariants(self):
        lib_patch = patch_inserted_text("patches/twins/com/mojang/blaze3d/audio/Library.json")
        ch_patch = patch_inserted_text("patches/twins/com/mojang/blaze3d/audio/Channel.json")
        webaudio = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebAudio.java").read_text(encoding="utf-8")

        self.assertRegex(lib_patch, r"STATIC_CHANNEL_COUNT\s+96")
        self.assertIn("STREAMING_CHANNEL_COUNT = 12", lib_patch)
        self.assertIn("reapStoppedAndCount", lib_patch)
        self.assertIn("selectStealCandidate", lib_patch)
        self.assertIn("WebAudio.resumeIfSuspended()", ch_patch)
        self.assertIn("distanceSqTo(", ch_patch)
        self.assertIn("resumeIfSuspended()", webaudio)
        self.assertIn("statechange", webaudio)

    def test_library_voice_stealing_priority_java(self):
        java = find_java()
        lib_path = ROOT / "target_teavm_263/src/main/java/com/mojang/blaze3d/audio/Library.java"
        if not java or not lib_path.is_file():
            self.skipTest("JDK and reconstructed Library.java required")
        src = lib_path.read_text(encoding="utf-8")
        m = re.search(r"private Channel selectStealCandidate\(.*?\n\t\}", src, re.S)
        self.assertIsNotNone(m)
        fixture = f"""
import java.util.*;
class TestVoiceSteal {{
    static class Vec3 {{ final double x, y, z; Vec3(double x, double y, double z) {{ this.x=x; this.y=y; this.z=z; }} }}
    static class ListenerTransform {{ final Vec3 pos; ListenerTransform(Vec3 p) {{ this.pos=p; }} Vec3 position() {{ return pos; }} }}
    static class Listener {{ ListenerTransform getTransform() {{ return new ListenerTransform(new Vec3(0, 0, 0)); }} }}
    static class Library {{ enum Pool {{ STATIC, STREAMING }} }}
    static class Channel {{
        final String name;
        final boolean relative, looping, stopped;
        final float volume;
        final double distSq;
        final long seq;
        Channel(String n, boolean rel, boolean loop, boolean stop, float vol, double d2, long s) {{
            name=n; relative=rel; looping=loop; stopped=stop; volume=vol; distSq=d2; seq=s;
        }}
        boolean stopped() {{ return stopped; }}
        boolean isRelative() {{ return relative; }}
        boolean isLooping() {{ return looping; }}
        float currentVolume() {{ return volume; }}
        double distanceSqTo(double lx, double ly, double lz) {{ return distSq; }}
        long acquiredSeq() {{ return seq; }}
    }}
    final Listener listener = new Listener();
    final Map<Channel, Library.Pool> liveChannels = new IdentityHashMap<>();
    {m.group(0)}
    public static void main(String[] args) {{
        TestVoiceSteal t = new TestVoiceSteal();
        Channel ui = new Channel("ui", true, false, false, 1.0f, 0.0, 1);
        Channel nearCombat = new Channel("near", false, false, false, 1.0f, 4.0, 2);
        Channel farRain = new Channel("far", false, false, false, 0.2f, 900.0, 3);
        Channel loopAmb = new Channel("loop", false, true, false, 0.3f, 1600.0, 4);
        t.liveChannels.put(ui, Library.Pool.STATIC);
        t.liveChannels.put(nearCombat, Library.Pool.STATIC);
        t.liveChannels.put(farRain, Library.Pool.STATIC);
        t.liveChannels.put(loopAmb, Library.Pool.STATIC);
        assert t.selectStealCandidate(Library.Pool.STATIC) == farRain : "Should steal far quiet non-looping positional voice first";
        t.liveChannels.remove(farRain);
        assert t.selectStealCandidate(Library.Pool.STATIC) == nearCombat : "Should still preserve looping & UI voices over non-looping positional";
        t.liveChannels.remove(nearCombat);
        assert t.selectStealCandidate(Library.Pool.STATIC) == loopAmb : "Should preserve UI voice over positional looping";
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestVoiceSteal.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)


class GraphicsPresetTests(unittest.TestCase):
    def test_first_run_seeds_custom_before_minecraft_applies_its_preset(self):
        web = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        seed = web.split("private static String seedFastOptions()", 1)[1].split("\n\t}", 1)[0]
        # Parse the literal options.txt entries with the same JSON value types as Options.load.
        values = {}
        for literal in re.findall(r'^\s*\+ ("(?:\\.|[^"\\])*")', seed, re.M):
            key, raw = json.loads(literal).strip().split(":", 1)
            values[key] = json.loads(raw)
        self.assertEqual(values["graphicsPreset"], "custom")
        self.assertEqual(values["textureFiltering"], 0)
        self.assertEqual((values["maxAnisotropyBit"], values["cloudRange"]), (1, 64))
        self.assertIs(values["pauseOnLostFocus"], False)
        boot = web.split("private static void boot(", 1)[1]
        self.assertLess(boot.index("write(optionsFile, seedFastOptions())"), boot.index("new Minecraft("))
        # A returning player may have explicitly selected RGSS or anisotropic filtering.
        self.assertRegex(boot, r"if \(firstRun\) \{\s*minecraft\.options\.textureFiltering\(\)\.set\(net\.minecraft\.client\.TextureFilteringMethod\.NONE\);")
        self.assertEqual(web.count("textureFiltering().set("), 1)

    def test_preset_coalesces_section_tracker_rebuilds(self):
        patch = patch_inserted_text("patches/port263/net/minecraft/client/Options.json")
        # Cloud range, leaves, transparency, AO and biome blend all used to call allChanged.
        self.assertEqual(patch.count("this.web263RequestLevelRebuild"), 5)
        self.assertIn("web263LevelRebuildPending = true", patch)
        self.assertIn("boolean nested = this.isApplyingGraphicsPreset", patch)
        self.assertIn("} finally {", patch)
        self.assertIn("if (!nested && this.web263LevelRebuildPending)", patch)

    def test_rgss_sampler_respects_device_limit_and_replaces_before_close(self):
        patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/LevelRenderer.json")
        # The device expression is a copy reference to vanilla source. In particular,
        # the branch must not impose a minimum of 4 on a device reporting 1 or 2.
        self.assertRegex(patch, r"maxAnisotropy = Math\s*min\(8,\s*\.limits\(\)\.maxAnisotropy\(\)\);")
        replace = patch.split("GpuSampler previous = this.chunkLayerSampler;", 1)[1]
        self.assertLess(replace.index("magFilter"), replace.index("previous.close();"))

    def test_failed_draw_releases_encoder(self):
        patch = patch_inserted_text("patches/port263/com/mojang/renderpearl/frontend/FrontendRenderPass.json")
        # The original onFinish callback is a copy from vanilla. Check the patch
        # even on clean CI checkouts without reconstructed sources.
        self.assertRegex(patch, r"try \{\s+web263SweepClosedPairs\(\);[\s\S]*?while[\s\S]*?finally \{")

    def test_failed_draw_releases_encoder_java(self):
        java = find_java()
        source = ROOT / "port263/java/com/mojang/renderpearl/frontend/FrontendRenderPass.java"
        if not java or not source.is_file():
            self.skipTest("Requires Java and reconstructed FrontendRenderPass")
        close = re.search(r"public void close\(\) \{.*?\n   \}", source.read_text(encoding="utf-8"), re.S)
        self.assertIsNotNone(close)
        fixture = """
class TestPass implements AutoCloseable {
    static boolean encoderBusy;
    boolean isClosed, failPop;
    int web263UniformCount, pushedDebugGroups, pops, finishes;
    Object[] web263UniformKeys = {}, web263UniformVals = {};
    void web263SweepClosedPairs() {}
    TestPass backend = this;
    void popDebugGroup() {
        pops++;
        if (failPop) throw new IllegalStateException("backend pop");
    }
    TestPass() { assert !encoderBusy; encoderBusy = true; }
    Runnable onFinish = () -> { finishes++; encoderBusy = false; };
    """ + close.group(0) + """
    public static void main(String[] args) {
        for (boolean fail : new boolean[]{false, true}) {
            TestPass pass = new TestPass();
            try (pass) {
                pass.failPop = fail;
                pass.pushedDebugGroups = 2;
                throw new IllegalArgumentException("draw");
            } catch (IllegalArgumentException draw) {
                assert draw.getSuppressed().length == 1;
                assert draw.getSuppressed()[0] instanceof IllegalStateException;
            }
            assert !encoderBusy : "recovery blit blocked by an open pass";
            assert pass.pops == (fail ? 1 : 2);
            pass.close();
            assert pass.finishes == 1;
            TestPass next = new TestPass();
            next.close();
            assert !encoderBusy && next.finishes == 1 && next.pops == 0;
        }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestPass.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)


class CrispTerrainCrosshairGlintTests(unittest.TestCase):
    def test_level_renderer_uses_crisp_nearest_when_anisotropy_disabled(self):
        lvl_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/LevelRenderer.json")
        self.assertIn("FilterMode minFilter;", lvl_patch)
        self.assertIn("webgpu && maxAnisotropy <= 1", lvl_patch)
        self.assertIn("minFilter = FilterMode.NEAREST;", lvl_patch)
        self.assertIn("magFilter = FilterMode.NEAREST;", lvl_patch)

    def test_game_renderer_draws_f3_crosshair_at_native_resolution(self):
        gr_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/GameRenderer.json")
        self.assertIn("web263DeferDebugCrosshair", gr_patch)
        self.assertIn("web263RenderNativeDebugCrosshair()", gr_patch)

    def test_glint_alpha_test_and_sampler_rebind_parity(self):
        gl_rt = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPackRuntime.java").read_text(encoding="utf-8")
        wgpu_rt = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/WebGpuShaderPackRuntime.java").read_text(encoding="utf-8")
        enc_patch = patch_inserted_text("patches/twins/com/mojang/renderpearl/backend/opengl/GlCommandEncoder.json")
        ext_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/extract/LevelExtractor.json")

        m_gl = re.search(r"private static float classifyAlphaTestRef\(.*?\n\t\}", gl_rt, re.S)
        self.assertIsNotNone(m_gl)
        self.assertNotIn('loc.contains("glint")', m_gl.group(0))
        self.assertIn('new VanillaRoute("gbuffers_armor_glint", false, false, true, false, false,\n\t\t\t\tShaderUniforms.STAGE_ENTITIES, 0.1F', wgpu_rt)
        self.assertIn("prevAtlasSampler != 0 && net.minecraft.client.web.shaderpack.ShaderPacks.atlasSampler == 0", enc_patch)
        self.assertIn("entity.isCurrentlyGlowing()", ext_patch)


class NetherPerfAndMemoryTests(unittest.TestCase):
    def test_webgpu_copy_src_geometry_mirror_capped_for_chunk_uber_buffers(self):
        dev = (ROOT / "target_teavm_263/src/main/java/com/mojang/blaze3d/webgpu/WebGpuDevice.java").read_text(encoding="utf-8")
        res = (ROOT / "target_teavm_263/src/main/java/com/mojang/blaze3d/webgpu/WebGpuResources.java").read_text(encoding="utf-8")
        self.assertIn("static int geometryCopySrcMirrorCap(boolean lowEnd)", dev)
        self.assertIn("size <= WebGpuDevice.geometryCopySrcMirrorCap(WebGpuNatives.isLowEnd())", res)

        java = find_java()
        if not java:
            self.skipTest("JDK required")
        m = re.search(r"static int geometryCopySrcMirrorCap\(.*?\n\t\}", dev, re.S)
        self.assertIsNotNone(m)
        fixture = f"""
class TestGeomMirrorCap {{
    {m.group(0)}
    public static void main(String[] args) {{
        int low = geometryCopySrcMirrorCap(true);
        int hi = geometryCopySrcMirrorCap(false);
        assert low > 0 && low <= 65536 : "lowEnd cap too large: " + low;
        assert hi >= low && hi <= 262144 : "desktop cap too large: " + hi;
        assert (4 * 1024 * 1024) > hi : "4MB chunk uber buffer must stay unmirrored";
        assert (8 * 1024 * 1024) > hi : "8MB chunk uber buffer must stay unmirrored";
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestGeomMirrorCap.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)

    def test_nether_ambient_particle_cache_and_lowmem_particle_caps(self):
        cl_patch = patch_inserted_text("patches/port263/net/minecraft/client/multiplayer/ClientLevel.json")
        pg_patch = patch_inserted_text("patches/port263/net/minecraft/client/particle/ParticleGroup.json")
        qpg_patch = patch_inserted_text("patches/port263/net/minecraft/client/particle/QuadParticleGroup.json")

        self.assertIn("web263AmbientParticlesFromSection", cl_patch)
        self.assertIn("pc.web263SingleValue()", cl_patch)
        self.assertIn("this.web263TickUniformBiome", cl_patch)
        self.assertIn("WEB263_LOW_MEM ? 250 : 667", cl_patch)

        self.assertIn("WEB263_MAX_PARTICLES = WEB263_LOW_MEM ? 1024 : MAX_PARTICLES", pg_patch)
        self.assertIn("WEB263_LOW_MEM_DIST_SQR = 32.0 * 32.0", qpg_patch)

    def test_section_render_dispatcher_coalesces_single_threaded_pump_and_skips_cancelled(self):
        srd_patch = patch_inserted_text("patches/port263/net/minecraft/client/renderer/chunk/SectionRenderDispatcher.json")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")

        self.assertIn("public static boolean web263CoalescePump;", srd_patch)
        self.assertIn("private void web263EnqueuePump()", srd_patch)
        self.assertIn("this.web263PumpQueued = false;", srd_patch)
        self.assertIn("SectionRenderDispatcher.web263CoalescePump = true;", web_main)

    def test_level_extractor_fog_culls_entities_in_port263_and_twin(self):
        for rel in (
            "patches/port263/net/minecraft/client/renderer/extract/LevelExtractor.json",
            "patches/twins/net/minecraft/client/renderer/extract/LevelExtractor.json",
        ):
            patch = patch_inserted_text(rel)
            with self.subTest(patch=rel):
                self.assertIn("LOWMEM_LIVING_CULL_DIST_SQR = 64.0 * 64.0", patch)
                self.assertIn("Web263Culling.beyondFog(", patch)

    def test_gen_lane_blocking_wait_is_lazy_one_job_at_a_time(self):
        offload = (ROOT / "port263/java/net/minecraft/world/level/chunk/status/Web263GenOffload.java").read_text(encoding="utf-8")
        lane = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebGenLane.java").read_text(encoding="utf-8")
        bel_patch = patch_inserted_text("patches/port263/net/minecraft/util/thread/BlockableEventLoop.json")

        self.assertIn("public static boolean runOnePendingInline()", offload)
        self.assertIn("public boolean runOnePendingInline()", lane)
        self.assertIn("Web263GenOffload.runOnePendingInline()", bel_patch)


class ChunkLoadPacingTests(unittest.TestCase):
    def test_worker_net_frame_paced_drain_avoids_inter_frame_starvation_and_flushes_on_disable(self):
        net = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerNet.java").read_text(encoding="utf-8")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")

        self.assertIn("public static void setFramePacedDrain(final boolean enabled)", net)
        self.assertIn("if (!enabled && INBOUND.size() > 0 && !isInWorker())", net)
        self.assertIn("if (!framePacedDrain && !pageDrainScheduled)", net)
        self.assertIn("if (!framePacedDrain && !pageContinuationQueued && INBOUND.size() > 0)", net)
        self.assertIn("static int inboundSize()", net)
        self.assertIn("static int drainMessages(final long budgetNanos)", net)

        self.assertIn("WebWorkerNet.setFramePacedDrain(framePaced);", web_main)
        self.assertIn("WebWorkerNet.inboundSize()", web_main)
        self.assertIn("WebWorkerNet.drainMessages(netBudgetNanos);", web_main)
        self.assertIn("private static void suspendFrameLoop() {\n\t\tif (!frameLoopSuspended) {\n\t\t\tpauseForBackgroundTab();\n\t\t}\n\t\tframeLoopSuspended = true;\n\t\tWebWorkerNet.setFramePacedDrain(false);\n\t\tWebWorkerLifecycle.setTabHidden(true);\n\t}", web_main)
        self.assertIn("if (hidden) {\n\t\t\t\tmarkFocusLost();\n\t\t\t\tsuspendFrameLoop();\n\t\t\t\treturn;", web_main)
        self.assertIn("WebWorkerNet.setFramePacedDrain(false);\n\t\t\tSystem.out.println(\"[26.3-web] client stopped", web_main)

    def test_client_light_updates_and_light_engine_are_budgeted_without_breaking_server_lighting(self):
        cl_patch = patch_inserted_text("patches/port263/net/minecraft/client/multiplayer/ClientLevel.json")
        le_patch = patch_inserted_text("patches/port263/net/minecraft/world/level/lighting/LightEngine.json")

        self.assertIn("minUpdates = 1;", cl_patch)
        self.assertIn("LightEngine.web263ClientDeadlineNanos = lightDeadline;", cl_patch)
        self.assertIn("LightEngine.web263ClientDeadlineNanos = 0L;", cl_patch)
        self.assertIn("LevelLoadingScreen", cl_patch)

        self.assertIn("public static long web263ClientDeadlineNanos;", le_patch)
        self.assertIn("if (deadline == 0L || this.decreaseQueue.isEmpty())", le_patch)
        self.assertIn("count >= 128 && (count & 127) == 0 && System.nanoTime() >= deadline", le_patch)

    def test_minecraft_tick_catchup_budget_breaks_death_spiral_java(self):
        mc_patch = patch_inserted_text("patches/port263/net/minecraft/client/Minecraft.json")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")

        self.assertIn("public static long web263TickBudgetNanos;", mc_patch)
        self.assertIn("long tickDeadline = tickStart != 0L ? tickStart + tickBudget : 0L;", mc_patch)
        self.assertIn("if (i > 0 && tickDeadline != 0L && System.nanoTime() >= tickDeadline)", mc_patch)
        self.assertIn("tickBudgetAuto = queryInt(\"maxticks\", -1) < 0;", web_main)
        self.assertIn("long tickAllowance = frameDeadline - System.nanoTime() - lastRenderAndSaveNanos;", web_main)
        self.assertIn("Minecraft.web263TickBudgetNanos = Math.max(1L, tickAllowance);", web_main)

        java = find_java()
        if not java:
            self.skipTest("JDK required")
        fixture = """
class TestTickCatchupBudget {
    static int runLoop(int maxTicks, int ticksToDo, long tickBudget, long perTickCostNanos) {
        int tickCount = Math.min(maxTicks, ticksToDo);
        long tickStart = tickBudget > 0L && tickCount > 1 ? System.nanoTime() : 0L;
        long tickDeadline = tickStart != 0L ? tickStart + tickBudget : 0L;
        long elapsed = 0L;
        int ran = 0;
        for (int i = 0; i < tickCount; i++) {
            boolean pastDeadline = tickDeadline != 0L && System.nanoTime() >= tickDeadline;
            if (i > 0 && pastDeadline) {
                break;
            }
            ran++;
            elapsed += perTickCostNanos;
            if (perTickCostNanos > 0L) {
                try {
                    Thread.sleep(perTickCostNanos / 1_000_000L);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        }
        return ran;
    }
    public static void main(String[] args) {
        assert runLoop(4, 0, 12_000_000L, 25_000_000L) == 0 : "zero ticks due";
        assert runLoop(4, 4, 12_000_000L, 25_000_000L) == 1 : "slow tick must run once and break catchup spiral";
        assert runLoop(4, 4, 200_000_000L, 5_000_000L) == 4 : "fast ticks catch up within budget";
        assert runLoop(4, 4, 1L, 5_000_000L) == 1 : "frame-aware near-zero budget allows one tick only";
        assert runLoop(4, 4, 0L, 5_000_000L) == 4 : "zero budget disables cap";
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestTickCatchupBudget.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, "-ea", str(p)], check=True)

    def test_network_drain_yields_after_one_chunk_packet(self):
        net = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerNet.java").read_text(encoding="utf-8")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        inbox = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerInbox.java").read_text(encoding="utf-8")
        cl_patch = patch_inserted_text("patches/port263/net/minecraft/client/multiplayer/ClientPacketListener.json")

        self.assertIn("public static boolean web263ChunkPacketApplied;", cl_patch)
        self.assertIn("web263ChunkPacketApplied = true;", cl_patch)
        self.assertIn("public static void setChunkPacketYield(final boolean enabled)", net)
        self.assertIn("YIELD_AFTER_CHUNK_PACKET", net)
        self.assertIn("WebWorkerNet.setChunkPacketYield(framePaced);", web_main)
        self.assertIn("if (yieldCheck != null && yieldCheck.shouldYield()) {\n\t\t\t\tbreak;\n\t\t\t}", inbox)

        java = find_java()
        if not java:
            self.skipTest("JDK required")
        with tempfile.TemporaryDirectory() as tmp:
            pkg = Path(tmp) / "net/minecraft/client/web"
            pkg.mkdir(parents=True)
            (pkg / "WebWorkerInbox.java").write_text(inbox, encoding="utf-8")
            test = pkg / "TestChunkPacketYield.java"
            test.write_text("""
package net.minecraft.client.web;

public class TestChunkPacketYield {
    public static void main(String[] args) {
        WebWorkerInbox inbox = new WebWorkerInbox();
        inbox.offer("NET", new byte[] {1});
        inbox.offer("NET", new byte[] {2});
        inbox.offer("NET", new byte[] {3});
        boolean[] yieldFlag = new boolean[1];
        int[] seen = new int[1];
        int drained = inbox.drainSlices((ch, data, off, len) -> {
            seen[0]++;
            if (data[off] == 1) {
                yieldFlag[0] = true;
            }
        }, 0L, () -> {
            boolean y = yieldFlag[0];
            yieldFlag[0] = false;
            return y;
        });
        assert drained == 1 : "drain must stop after the yielding message, got " + drained;
        assert inbox.size() == 2 : "remaining messages must stay queued, got " + inbox.size();
        int rest = inbox.drainSlices((ch, data, off, len) -> seen[0]++, 0L, () -> false);
        assert rest == 2 && seen[0] == 3 : "remaining messages must drain later";
    }
}
""", encoding="utf-8")
            subprocess.run([java, "-ea", str(test), str(pkg / "WebWorkerInbox.java")], check=True)

    def test_mesh_publish_pacing_and_level_extractor_early_budget_skip(self):
        offload = (ROOT / "port263/java/net/minecraft/client/renderer/chunk/Web263MeshOffload.java").read_text(encoding="utf-8")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        ext_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/extract/LevelExtractor.json")

        self.assertIn("public static boolean web263LowEnd;", offload)
        self.assertIn("LOW_END_MAX_PUBLISHES_PER_FRAME = 4", offload)
        self.assertIn("LOW_END_MAX_PUBLISH_BYTES_PER_FRAME = 512 * 1024", offload)
        self.assertIn("published >= maxPublishes || publishedBytes >= maxBytes", offload)
        self.assertIn("Web263MeshOffload.web263LowEnd = lowEndChunks;", web_main)

        self.assertIn("web263SectionCopyBudgetMicros = LOWMEM ? 2000 : 3000;", ext_patch)
        skip_pos = ext_patch.index("if (copyBudgetSpent && !playerDirty)")
        light_pos = ext_patch.index("hasAllNeighborLights(lightEngine, chunkCache, sectionNode, uncompiled)")
        self.assertLess(skip_pos, light_pos, "copyBudgetSpent must short-circuit BEFORE neighbor light/chunk lookups")


class TabVisibilityPauseTests(unittest.TestCase):
    def test_hidden_tab_suspends_frame_loop_and_visible_resumes_it(self):
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")

        self.assertIn("private static final FrameCallback PUMP = WebMain::onFrameCallback;", web_main)
        self.assertIn("private static void onFrameCallback() {\n\t\tframeCallbackScheduled = false;\n\t\tif (pageHidden()) {\n\t\t\tsuspendFrameLoop();\n\t\t\treturn;\n\t\t}\n\t\tapplyLostFocusPause();\n\t\tpumpFrame();\n\t}", web_main)
        self.assertIn("if (!frameLoopSuspended) {\n\t\t\t\treturn;\n\t\t\t}\n\t\t\tframeLoopSuspended = false;\n\t\t\tWebWorkerLifecycle.setTabHidden(false);", web_main)
        self.assertIn("if (minecraft != null && minecraft.isRunning() && !frameCallbackScheduled) {\n\t\t\t\tscheduleFrame();", web_main)
        self.assertIn("private static void scheduleFrame() {\n\t\tif (pageHidden()) {\n\t\t\tsuspendFrameLoop();\n\t\t\treturn;\n\t\t}\n\t\tif (frameCallbackScheduled) {\n\t\t\treturn;\n\t\t}\n\t\tframeCallbackScheduled = true;", web_main)
        self.assertIn("private static void scheduleReadyFrame() {\n\t\tif (pageHidden()) {\n\t\t\tframeCallbackScheduled = false;\n\t\t\tsuspendFrameLoop();\n\t\t\treturn;\n\t\t}", web_main)
        self.assertIn("frameCallbackScheduled = true;\n\t\t\tsetTimeoutRaw(guardedPump(), 50);", web_main)
        self.assertIn("return !glContextLost && !WebMods.isReloading() && !pageHidden() && minecraft != null && minecraft.level == null", web_main)

    def test_hidden_tab_pauses_game_immediately_and_trims_memory(self):
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        backend = (ROOT / "target_teavm_263/src/main/java/com/mojang/blaze3d/webgpu/WebGpuBackend.java").read_text(encoding="utf-8")

        self.assertIn("private static void pauseForBackgroundTab() {\n"
            "\t\tfocusLostAtMs = 0L;\n"
            "\t\tif (minecraft != null && minecraft.isRunning()) {\n"
            "\t\t\tif (minecraft.level != null && minecraft.options.pauseOnLostFocus && !WebMods.isReloading()) {\n"
            "\t\t\t\tminecraft.pauseGame(false);\n"
            "\t\t\t\tWebWorkerLifecycle.setPaused(true);\n"
            "\t\t\t}\n"
            "\t\t\tminecraft.getSoundManager().pauseAllExcept();\n"
            "\t\t}\n"
            "\t\tWebSimdKernels.releaseTransientArenas();\n"
            "\t\tcom.mojang.blaze3d.webgpu.WebGpuBackend.trimForBackground();\n"
            "\t}", web_main)
        self.assertIn("frameLoopSuspended = false;\n"
            "\t\t\tWebWorkerLifecycle.setTabHidden(false);\n"
            "\t\t\tif (minecraft != null && minecraft.isRunning()) {\n"
            "\t\t\t\tminecraft.getSoundManager().resume();\n"
            "\t\t\t\tif (minecraft.gui.isPausing()) {\n"
            "\t\t\t\t\tminecraft.getSoundManager().pauseAllExcept(SoundSource.MUSIC, SoundSource.UI);\n"
            "\t\t\t\t}\n"
            "\t\t\t}", web_main)
        self.assertIn("public static void trimForBackground() {\n\t\tWebGpuBuffer.releaseMapScratch();\n\t}", backend)

    def test_background_hidden_tab_suspends_worker_and_prewarm(self):
        server = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerServer.java").read_text(encoding="utf-8")
        server_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebServerMain.java").read_text(encoding="utf-8")

        self.assertIn("setBackgroundSuspended(pauseBeforeOpen);", server)
        self.assertIn("static boolean backgroundInactive() {\n"
            "\t\tif (!backgroundSuspended) {\n"
            "\t\t\treturn false;\n"
            "\t\t}\n"
            "\t\tWebWorkerServer srv = current;\n"
            "\t\treturn srv == null || srv.isPaused();\n"
            "\t}", server)
        self.assertIn("private static void setBackgroundSuspended(final boolean suspended) {\n"
            "\t\tif (backgroundSuspended == suspended) {\n"
            "\t\t\treturn;\n"
            "\t\t}\n"
            "\t\tif (suspended) {\n"
            "\t\t\tboolean hadPrewarm = prewarm != null || prewarmAwaitingStructures || fallbackPrewarmWanted || clientTitleKnown;\n"
            "\t\t\tbackgroundSuspended = true;\n"
            "\t\t\tclearFallbackPrewarmTimer();\n"
            "\t\t\tdiscardPrewarm();", server)
        self.assertIn("if (backgroundSuspended) {\n"
            "\t\t\tresumePrewarmOnVisible = true;\n"
            "\t\t\treturn;\n"
            "\t\t}\n"
            "\t\tif (WebWorkerTransport.queryInt(\"prewarm\", 1) == 0) {", server)
        self.assertIn("private static final int BACKGROUND_IDLE_POLL_MS = 1000;", server_main)
        self.assertIn("backgroundIdle = WebWorkerServer.backgroundInactive();", server_main)
        self.assertIn("if (WebWorkerServer.backgroundInactive()) {\n"
            "\t\t\tscheduleTurn(LOOP, BACKGROUND_IDLE_POLL_MS);\n"
            "\t\t\treturn;\n"
            "\t\t}", server_main)

    def test_pause_on_lost_focus_is_turned_off_automatically_once(self):
        web = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        boot = web.split("private static void boot(", 1)[1]
        self.assertIn('private static final String KEY_PAUSE_FOCUS_DEFAULT = "minecraft_web:pause_focus_default";', web)
        self.assertIn('private static final String PAUSE_FOCUS_DEFAULT_VERSION = "1";', web)
        self.assertIn("private static void applyPauseFocusDefault(final net.minecraft.client.Options options) {\n"
            "\t\tif (PAUSE_FOCUS_DEFAULT_VERSION.equals(lsGet(KEY_PAUSE_FOCUS_DEFAULT))) {\n"
            "\t\t\treturn;\n"
            "\t\t}\n"
            "\t\tif (options.pauseOnLostFocus) {\n"
            "\t\t\toptions.pauseOnLostFocus = false;\n"
            "\t\t\toptions.save();\n"
            "\t\t\tSystem.out.println(\"[26.3-web] pause on lost focus: on -> off\");\n"
            "\t\t}\n"
            "\t\tlsSet(KEY_PAUSE_FOCUS_DEFAULT, PAUSE_FOCUS_DEFAULT_VERSION);\n"
            "\t}", web)
        self.assertEqual(web.count("applyPauseFocusDefault(minecraft.options)"), 1)
        self.assertLess(boot.index("applyLowEndCloudDefaults(minecraft.options);"), boot.index("applyPauseFocusDefault(minecraft.options);"))
        self.assertLess(boot.index("applyPauseFocusDefault(minecraft.options);"), boot.index("WebPacks.install();"))

    def test_pause_on_lost_focus_option_and_focus_hook(self):
        video_patch = patch_inserted_text("patches/port263/net/minecraft/client/gui/screens/options/VideoSettingsScreen.json")
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")

        self.assertIn("OptionInstance<Boolean> pauseOnLostFocusOption = OptionInstance.createBoolean(\"Pause on Lost Focus\", options.pauseOnLostFocus, value -> options.pauseOnLostFocus = value);", video_patch)
        self.assertIn("out[base.length] = pauseOnLostFocusOption;", video_patch)
        self.assertIn("out[base.length + 1] = pauseOnLostFocusOption;", video_patch)
        self.assertIn('Window.current().addEventListener("blur", event -> markFocusLost());', web_main)
        self.assertIn('Window.current().addEventListener("focus", event -> windowFocusedCached = queryWindowFocusRaw());', web_main)
        self.assertIn("private static void markFocusLost() {\n\t\twindowFocusedCached = false;\n\t\tif (focusLostAtMs == 0L) {\n\t\t\tfocusLostAtMs = System.currentTimeMillis();\n\t\t}\n\t}", web_main)
        self.assertIn("private static void applyLostFocusPause() {\n\t\tif (focusLostAtMs == 0L || pageHidden()) {\n\t\t\treturn;\n\t\t}\n\t\tlong elapsed = System.currentTimeMillis() - focusLostAtMs;\n\t\tif (elapsed < 500L) {\n\t\t\tif (windowFocusedCached) {\n\t\t\t\tfocusLostAtMs = 0L;\n\t\t\t}\n\t\t\treturn;\n\t\t}\n\t\tfocusLostAtMs = 0L;\n\t\tif (minecraft != null && minecraft.isRunning() && minecraft.level != null\n\t\t\t\t&& minecraft.options.pauseOnLostFocus && !WebMods.isReloading()) {\n\t\t\tminecraft.pauseGame(false);\n\t\t}\n\t}", web_main)

    def test_tab_and_manual_pause_share_one_state_machine_java(self):
        lifecycle = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerLifecycle.java").read_text(encoding="utf-8")
        match = re.search(
            r"\tpublic static void setTabHidden\(final boolean hidden\) \{.*?\n\t\}\n\n"
            r"\tpublic static void setPaused\(final boolean paused\) \{.*?\n\t\}\n\n"
            r"\tprivate static void sendPause\(final boolean paused\) \{.*?\n\t\}",
            lifecycle, re.S)
        self.assertIsNotNone(match)
        java = find_java()
        if not java:
            self.skipTest("JDK required")
        fixture = """
import java.util.ArrayList;
import java.util.List;
class TestTabPauseState {
    static final class Pipe { void post(byte[] message) { sent.add(message[0]); } }
    static final class WebLifecycleMsg { static byte[] encodePause(boolean paused) { return new byte[]{(byte)(paused ? 1 : 0)}; } }
    static final List<Byte> sent = new ArrayList<>();
    static Pipe pipe = new Pipe();
    static boolean open = true, stopping = false;
    static boolean tabHidden, clientPaused;
    static int pauseSent = -1;
    static void post(byte[] message) { pipe.post(message); }
""" + match.group(0) + """
    static void expect(String label, int start, int... expected) {
        if (sent.size() - start != expected.length) {
            throw new AssertionError(label + ": sent " + sent.subList(start, sent.size()) + ", expected " + java.util.Arrays.toString(expected));
        }
        for (int i = 0; i < expected.length; i++) {
            if (sent.get(start + i) != (byte) expected[i]) {
                throw new AssertionError(label + ": message " + i);
            }
        }
    }
    public static void main(String[] args) {
        int n = sent.size();
        setTabHidden(true);
        expect("tab hidden while playing pauses", n, 1);
        n = sent.size();
        setTabHidden(true);
        expect("repeat hidden is deduplicated", n);
        n = sent.size();
        setTabHidden(false);
        expect("tab visible resumes", n, 0);

        n = sent.size();
        setPaused(true);
        expect("manual pause pauses", n, 1);
        n = sent.size();
        setPaused(true);
        expect("repeat manual pause is deduplicated", n);
        n = sent.size();
        setTabHidden(true);
        expect("tab hidden while manually paused stays paused", n);
        n = sent.size();
        setTabHidden(false);
        expect("tab visible keeps manual pause", n);
        n = sent.size();
        setPaused(false);
        expect("back to game resumes after tab return", n, 0);

        n = sent.size();
        setTabHidden(true);
        expect("hide first", n, 1);
        n = sent.size();
        setPaused(true);
        expect("manual pause while hidden stays paused", n);
        n = sent.size();
        setPaused(false);
        expect("manual resume while hidden stays paused", n);
        n = sent.size();
        setTabHidden(false);
        expect("visible resumes once manual pause cleared", n, 0);

        open = false;
        pauseSent = -1;
        n = sent.size();
        setPaused(false);
        expect("title screen updates no worker pause state", n);
        n = sent.size();
        setTabHidden(true);
        expect("hidden before world open pauses the next server", n, 1);
        open = true;
        pauseSent = -1;
        n = sent.size();
        setPaused(false);
        expect("first frame of a world opened while hidden keeps it paused", n, 1);
        n = sent.size();
        setTabHidden(false);
        expect("visible unpauses new world", n, 0);
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "TestTabPauseState.java"
            p.write_text(fixture, encoding="utf-8")
            subprocess.run([java, str(p)], check=True)

    def test_tab_pause_lifecycle_worker_edges(self):
        lifecycle = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerLifecycle.java").read_text(encoding="utf-8")

        self.assertIn("public static void attach(final WebLifecycleMsg.Pipe out) {\n\t\tpipe = out;\n\t\tworkerModsRuntimeSent = false;\n\t\tif (tabHidden) {\n\t\t\tsendPause(true);\n\t\t}\n\t}", lifecycle)
        self.assertIn("if (tabHidden || clientPaused) {\n\t\t\tsendPause(tabHidden || clientPaused);\n\t\t}", lifecycle)
        self.assertIn("pauseSent = -1;\n\t\tclientPaused = false;\n\t\tsendPause(tabHidden);", lifecycle)
        self.assertIn("pauseSent = -1;\n\t\tclientPaused = false;\n\t\torg.slf4j.LoggerFactory.getLogger(\"26.3-web\").error(\"worker server failed: \" + message);", lifecycle)

    def test_hidden_tab_pauses_singleplayer_server_but_not_lan_host(self):
        server = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerServer.java").read_text(encoding="utf-8")
        sampler = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerLodSampler.java").read_text(encoding="utf-8")

        self.assertIn("private static boolean pauseBeforeOpen;", server)
        self.assertIn("server.pauseRequested = pauseBeforeOpen;", server)
        self.assertIn("pauseBeforeOpen = requested.booleanValue();", server)
        self.assertIn("current.pauseRequested = pauseBeforeOpen;", server)
        self.assertIn("static boolean shouldPause(final boolean requested, final boolean published) {\n\t\treturn requested && !published;\n\t}", server)
        tick = re.search(r"@Override\n\tprotected void tickServer\(.*?\n\t\}\n\n\tstatic boolean shouldPause", server, re.S)
        self.assertIsNotNone(tick)
        self.assertIn("this.paused = shouldPause(this.pauseRequested, this.published);", tick.group(0))
        self.assertIn("if (this.paused) {\n\t\t\tthis.tickPaused();", tick.group(0))
        self.assertIn("this.saveEverything(false, false, false);", tick.group(0))
        self.assertIn("super.tickServer(haveTime);", tick.group(0))
        tick_paused = re.search(r"private void tickPaused\(\) \{.*?\n\t\}", server, re.S)
        self.assertIsNotNone(tick_paused)
        self.assertIn("this.tickConnection();", tick_paused.group(0))
        self.assertIn("Stats.TOTAL_WORLD_TIME", tick_paused.group(0))
        self.assertNotIn("super.tickServer", tick_paused.group(0))
        self.assertIn("if (server == null || server.isPaused()) {\n\t\t\treturn false;\n\t\t}", sampler)

    def test_runtime_memory_threshold_reports_2048_mib_for_16gb_devices(self):
        runtime = (ROOT / "target_teavm_263/src/main/java/org/teavm/classlib/java/lang/TRuntime.java").read_text(encoding="utf-8")
        info = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMemoryInfo.java").read_text(encoding="utf-8")

        self.assertIn("private static final long DEFAULT_MAX_MEMORY = 512L * 1024L * 1024L;", runtime)
        self.assertIn("private static final long DESKTOP_MAX_MEMORY = 1024L * 1024L * 1024L;", runtime)
        self.assertIn("private static final long HIGH_MEMORY_MAX_MEMORY = 2048L * 1024L * 1024L;", runtime)
        self.assertIn("double deviceMemory = WebMemoryInfo.deviceMemoryGb();\n            if (deviceMemory >= 16.0) {\n                max = HIGH_MEMORY_MAX_MEMORY;\n            } else if (deviceMemory >= 8.0) {\n                max = DESKTOP_MAX_MEMORY;\n            }", runtime)
        self.assertIn("this.cachedMaxMemory = max;", runtime)
        self.assertIn("navigator.deviceMemory === navigator.deviceMemory ? navigator.deviceMemory : 0", info)


class NetherHitch261Tests(unittest.TestCase):
    def test_section_occlusion_graph_partial_update_is_budgeted_and_requeues_remaining(self):
        sog_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/SectionOcclusionGraph.json")
        self.assertIn("long budgetMicros = WebOcclusionProbe.budgetMicros;", sog_patch)
        self.assertIn("budgetMicros > 0L && !this.graphIsBlank ? System.nanoTime() + budgetMicros * 1000L : Long.MAX_VALUE", sog_patch)
        self.assertIn("state.sectionsToPropagateFrom.add(queue.poll()", sog_patch)
        self.assertIn("queue.clear();", sog_patch)

        sog_src_path = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/renderer/SectionOcclusionGraph.java"
        if sog_src_path.is_file():
            src = sog_src_path.read_text(encoding="utf-8")
            m = re.search(r"private void runPartialUpdate\(.*?\n   \}", src, re.S)
            self.assertIsNotNone(m)
            body = m.group(0)
            self.assertIn("this.runUpdates(state.storage, camera.pos, queue, camera.smartCull, this.web263PartialOnAdded, this.emptySections, this.loadedChunks, deadline)", body)
            self.assertIn("state.sectionsToPropagateFrom.add(queue.poll());", body)

    def test_webgpu_pace_gpu_frame_timeout_and_low_ram_device_memory_js(self):
        web_main = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        m_pace = re.search(r'@JSBody\(params = \{"cb"\}, script = """(.*?)"""\)\s*private static native void paceGpuFrame', web_main, re.S)
        self.assertIsNotNone(m_pace)
        pace_js = m_pace.group(1)
        self.assertIn("gpu.paceTimer", pace_js)
        self.assertIn("window.clearTimeout(gpu.paceTimer)", pace_js)
        self.assertIn(", 250);", pace_js)

        m_ram = re.search(r'@JSBody\(script = "([^\n]+)"\)\s*private static native boolean lowRamOrWeakGpu', web_main)
        self.assertIsNotNone(m_ram)
        ram_js = json.loads('"' + m_ram.group(1) + '"')

        node = shutil.which("node")
        if not node:
            self.skipTest("node required for JS behavioral checks")

        script = f"""
const assert = require('assert');
const paceFn = new Function('window', 'cb', {json.dumps(pace_js)});
const ramFn = new Function('window', 'navigator', {json.dumps(ram_js)});

// 1. paceGpuFrame: normal, fast-resolve, and 250ms stall-timeout with no double callback.
let nextTimerId = 1;
const timers = new Map();
const resolves = [];
const win = {{
  __mcgpu: {{
    errors: 0,
    dev: {{ queue: {{ onSubmittedWorkDone: () => ({{ then: (ok, err) => {{ resolves.push(ok); }} }}) }} }}
  }},
  setTimeout: (fn, ms) => {{ const id = nextTimerId++; timers.set(id, {{ fn, ms }}); return id; }},
  clearTimeout: (id) => {{ timers.delete(id); }}
}};
let cbCalls = 0;
const cb = () => {{ cbCalls++; }};
paceFn(win, cb); // inFlight 1 -> immediate
paceFn(win, cb); // inFlight 2 -> immediate
assert.strictEqual(cbCalls, 2);
assert.strictEqual(timers.size, 0);

// 3rd frame blocks and arms 250ms timer; fast resolve cancels timer and calls cb once.
paceFn(win, cb); // inFlight 3 -> waits
assert.strictEqual(cbCalls, 2);
assert.strictEqual(timers.size, 1);
assert.strictEqual([...timers.values()][0].ms, 250);
resolves.shift()(); // inFlight 2 -> resumes
assert.strictEqual(cbCalls, 3);
assert.strictEqual(timers.size, 0);

// Another 3rd frame stalls -> 250ms timer fires, resumes once, decrements inFlight, late resolve does not double-fire.
paceFn(win, cb); // inFlight 3 -> waits
assert.strictEqual(cbCalls, 3);
assert.strictEqual(timers.size, 1);
const [[tid, entry]] = [...timers.entries()];
timers.delete(tid);
entry.fn();
assert.strictEqual(cbCalls, 4);
assert.strictEqual(win.__mcgpu.inFlightCount, 2);
while (resolves.length) resolves.shift()();
assert.strictEqual(cbCalls, 4);
assert.strictEqual(win.__mcgpu.inFlightCount, 0);

// 2. lowRamOrWeakGpu: 8 GB CrOS with normal GPU is not locked to constrainedMemory, while weak GPU, 2-4 GB, and unknown CrOS stay constrained.
const weakWin = {{ __minecraftWebWeakGpu: () => true }};
const strongWin = {{ __minecraftWebWeakGpu: () => false }};
assert.strictEqual(ramFn(strongWin, {{ deviceMemory: 8, hardwareConcurrency: 4, userAgent: 'Mozilla/5.0 (X11; CrOS x86_64)' }}), false);
assert.strictEqual(ramFn(weakWin, {{ deviceMemory: 8, hardwareConcurrency: 4, userAgent: 'Mozilla/5.0 (X11; CrOS x86_64)' }}), true);
assert.strictEqual(ramFn(strongWin, {{ deviceMemory: 4, hardwareConcurrency: 8, userAgent: 'Mozilla/5.0 (X11; CrOS x86_64)' }}), true);
assert.strictEqual(ramFn({{}}, {{ deviceMemory: 2, hardwareConcurrency: 8, userAgent: 'Mozilla/5.0 (Linux; Android 14)' }}), true);
assert.strictEqual(ramFn(strongWin, {{ hardwareConcurrency: 8, userAgent: 'Mozilla/5.0 (X11; CrOS x86_64)' }}), true);
assert.strictEqual(ramFn(strongWin, {{ hardwareConcurrency: 8, userAgent: 'Mozilla/5.0 (Windows NT 10.0)' }}), false);
"""
        subprocess.run([node, "-e", script], check=True)

    def test_level_renderer_offloads_vanilla_edits_and_preserves_indirect_single_exit(self):
        lvl_patch = patch_inserted_text("patches/twins/net/minecraft/client/renderer/LevelRenderer.json")
        self.assertIn("boolean offloadPlayerEdit = rebuildSync && net.minecraft.client.web.WebMeshWorker.isActive();", lvl_patch)
        self.assertNotIn('"engine".equals(net.minecraft.client.web.mods.WebMods.engineMode())', lvl_patch)

        lvl_src_path = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/renderer/LevelRenderer.java"
        if lvl_src_path.is_file():
            src = lvl_src_path.read_text(encoding="utf-8")
            m = re.search(r"public ChunkSectionsToRender prepareChunkRendersIndirect\(.*?\n   \}", src, re.S)
            self.assertIsNotNone(m)
            returns = re.findall(r"\breturn\b", m.group(0))
            self.assertEqual(len(returns), 1, f"prepareChunkRendersIndirect must keep single exit for Litematica @At(TAIL), found {len(returns)}")

    def test_section_render_dispatcher_uploads_all_layers_without_early_resize_break(self):
        srd_patch = patch_inserted_text("patches/port263/net/minecraft/client/renderer/chunk/SectionRenderDispatcher.json")
        self.assertNotIn("brokeEarly", srd_patch)

        srd_src_path = ROOT / "port263/java/net/minecraft/client/renderer/chunk/SectionRenderDispatcher.java"
        if srd_src_path.is_file():
            src = srd_src_path.read_text(encoding="utf-8")
            m = re.search(r"public void uploadTerrainBuffersToGpu\(\) \{.*?\n   \}", src, re.S)
            self.assertIsNotNone(m)
            self.assertNotIn("break;", m.group(0), "uploadTerrainBuffersToGpu must not break early on resize and strand StagingBuffer usedBufferCount > 0")


class LowEndCloudDefaultsTests(unittest.TestCase):
    def test_low_end_flat_clouds_once_without_resetting_other_options(self):
        web = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebMain.java").read_text(encoding="utf-8")
        boot = web.split("private static void boot(", 1)[1]

        # The global defaults version must not change, or every player gets fast defaults again.
        self.assertIn('private static final String FAST_DEFAULTS_VERSION = "3";', web)
        self.assertIn('private static final String KEY_LOWEND_CLOUDS = "minecraft_web:lowend_clouds";', web)
        self.assertNotIn('KEY_LOWEND_CLOUDS = KEY_DEFAULTS', web)
        self.assertIn("applyLowEndCloudDefaults(minecraft.options);", boot)
        self.assertLess(boot.index("lsSet(KEY_DEFAULTS, FAST_DEFAULTS_VERSION);"), boot.index("applyLowEndCloudDefaults(minecraft.options);"))
        self.assertLess(boot.index("applyLowEndCloudDefaults(minecraft.options);"), boot.index("WebPacks.install();"))
        self.assertLess(boot.index("applyLowEndCloudDefaults(minecraft.options);"), boot.index("!com.mojang.blaze3d.webgpu.WebGpuBackend.live()"))
        self.assertEqual(web.count("applyLowEndCloudDefaults(minecraft.options)"), 1)

        method = re.search(r"\tprivate static void applyLowEndCloudDefaults\(.*?\n\t\}", web, re.S)
        rule = re.search(r"\tstatic net\.minecraft\.client\.CloudStatus lowEndCloudStatus\(.*?\n\t\}", web, re.S)
        self.assertIsNotNone(method)
        self.assertIsNotNone(rule)
        body = method.group(0)
        self.assertIn("options.cloudStatus().set(next);", body)
        self.assertIn("options.save();", body)
        self.assertIn("lsSet(KEY_LOWEND_CLOUDS, LOWEND_CLOUDS_VERSION);", body)
        version = re.search(r'LOWEND_CLOUDS_VERSION = "(\d+)"', web).group(1)
        self.assertIn("return current == net.minecraft.client.CloudStatus.FANCY ? net.minecraft.client.CloudStatus.FAST : current;", rule.group(0))

        java = find_java()
        if not java:
            self.skipTest("JDK required")
        javac = Path(java).with_name("javac" + (".exe" if java.lower().endswith(".exe") else ""))
        if not javac.is_file():
            self.skipTest("javac required")
        fixture = """
import java.util.HashMap;
import java.util.Map;

class TestLowEndCloudDefaults {
    static final String KEY_LOWEND_CLOUDS = "minecraft_web:lowend_clouds";
    static final String LOWEND_CLOUDS_VERSION = "__VERSION__";
    static boolean cachedLowEnd;
    static final Map<String, String> store = new HashMap<>();

    static String lsGet(String k) { return store.getOrDefault(k, ""); }
    static void lsSet(String k, String v) { store.put(k, v); }

__RULE__

__METHOD__

    public static void main(String[] args) {
        // First boot on an 8 GB 4-core or CrOS device: FANCY becomes FAST, the change is saved, and the marker is set.
        cachedLowEnd = true;
        store.clear();
        net.minecraft.client.Options o = new net.minecraft.client.Options(net.minecraft.client.CloudStatus.FANCY);
        applyLowEndCloudDefaults(o);
        assert o.cloudStatus().get() == net.minecraft.client.CloudStatus.FAST : "low-end fancy clouds must become flat";
        assert o.saves == 1 : "the one-time change must be saved so it survives reload";
        assert LOWEND_CLOUDS_VERSION.equals(store.get(KEY_LOWEND_CLOUDS));

        // User selects FANCY again later: marker keeps that choice on the next boot.
        o.cloudStatus().set(net.minecraft.client.CloudStatus.FANCY);
        applyLowEndCloudDefaults(o);
        assert o.cloudStatus().get() == net.minecraft.client.CloudStatus.FANCY : "a later cloud choice must be kept";
        assert o.saves == 1;

        // FAST or OFF already: no change and no save, marker still set.
        for (net.minecraft.client.CloudStatus kept : new net.minecraft.client.CloudStatus[]{net.minecraft.client.CloudStatus.FAST, net.minecraft.client.CloudStatus.OFF}) {
            store.clear();
            o = new net.minecraft.client.Options(kept);
            applyLowEndCloudDefaults(o);
            assert o.cloudStatus().get() == kept && o.saves == 0;
            assert LOWEND_CLOUDS_VERSION.equals(store.get(KEY_LOWEND_CLOUDS));
        }

        // Stale marker from an older rule version reapplies once.
        store.clear();
        store.put(KEY_LOWEND_CLOUDS, "0");
        o = new net.minecraft.client.Options(net.minecraft.client.CloudStatus.FANCY);
        applyLowEndCloudDefaults(o);
        assert o.cloudStatus().get() == net.minecraft.client.CloudStatus.FAST && o.saves == 1;

        // High-end device: nothing changes and no marker is written.
        cachedLowEnd = false;
        store.clear();
        o = new net.minecraft.client.Options(net.minecraft.client.CloudStatus.FANCY);
        applyLowEndCloudDefaults(o);
        assert o.cloudStatus().get() == net.minecraft.client.CloudStatus.FANCY && o.saves == 0;
        assert !store.containsKey(KEY_LOWEND_CLOUDS);

        // The pure rule keeps every non-FANCY value and ignores the marker only when asked.
        assert lowEndCloudStatus(true, "", net.minecraft.client.CloudStatus.FANCY) == net.minecraft.client.CloudStatus.FAST;
        assert lowEndCloudStatus(true, null, net.minecraft.client.CloudStatus.FANCY) == net.minecraft.client.CloudStatus.FAST;
        assert lowEndCloudStatus(true, LOWEND_CLOUDS_VERSION, net.minecraft.client.CloudStatus.FANCY) == net.minecraft.client.CloudStatus.FANCY;
        assert lowEndCloudStatus(false, "", net.minecraft.client.CloudStatus.FANCY) == net.minecraft.client.CloudStatus.FANCY;
        assert lowEndCloudStatus(true, "", net.minecraft.client.CloudStatus.FAST) == net.minecraft.client.CloudStatus.FAST;
        assert lowEndCloudStatus(true, "", net.minecraft.client.CloudStatus.OFF) == net.minecraft.client.CloudStatus.OFF;
    }
}
"""
        fixture = fixture.replace("__VERSION__", version).replace("__RULE__", rule.group(0)).replace("__METHOD__", body)
        cloud_enum = """package net.minecraft.client;
public enum CloudStatus { OFF, FAST, FANCY }
"""
        options_stub = """package net.minecraft.client;
public class Options {
    public int saves;
    private CloudStatus value;
    public Options(CloudStatus value) { this.value = value; }
    public Status cloudStatus() { return new Status(); }
    public void save() { this.saves++; }
    public class Status {
        public CloudStatus get() { return Options.this.value; }
        public void set(CloudStatus next) { Options.this.value = next; }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pkg = root / "net" / "minecraft" / "client"
            pkg.mkdir(parents=True)
            (pkg / "CloudStatus.java").write_text(cloud_enum, encoding="utf-8")
            (pkg / "Options.java").write_text(options_stub, encoding="utf-8")
            test_java = root / "TestLowEndCloudDefaults.java"
            test_java.write_text(fixture, encoding="utf-8")
            classes = root / "classes"
            classes.mkdir()
            subprocess.run([str(javac), "-d", str(classes), str(pkg / "CloudStatus.java"), str(pkg / "Options.java"), str(test_java)], check=True)
            subprocess.run([java, "-ea", "-cp", str(classes), "TestLowEndCloudDefaults"], check=True)


class ModRuntimeMemoryAndDeviceTests(unittest.TestCase):
    def test_mod_runtime_memory_beacons_follow_tuntime_thresholds(self):
        node = shutil.which("node")
        if not node:
            self.skipTest("node required for JS behavioral checks")
        script = r"""
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');
const TRANSLATOR = __TRANSLATOR__;
const BRIDGE = __BRIDGE__;
const MiB = 1024n * 1024n;
const translatorSrc = fs.readFileSync(TRANSLATOR, 'utf8');
const bridgeSrc = fs.readFileSync(BRIDGE, 'utf8');
function boot(dev, withBridge, cores) {
  const nav = { hardwareConcurrency: cores, userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/140.0' };
  if (dev !== undefined) nav.deviceMemory = dev;
  const sb = {
    navigator: nav,
    console: { log() {}, warn() {}, error() {} },
    performance: { now: () => 1 },
    setTimeout, clearTimeout, TextDecoder, TextEncoder, BigInt,
    atob: (s) => Buffer.from(s, 'base64').toString('binary'),
    btoa: (s) => Buffer.from(s, 'binary').toString('base64'),
    URL, URLSearchParams, crypto: require('crypto').webcrypto
  };
  sb.window = sb; sb.self = sb; sb.globalThis = sb;
  vm.createContext(sb);
  vm.runInContext(translatorSrc, sb, { filename: 'translator.js' });
  const rt = sb.EaglerJvmTranslator.getSharedRuntime();
  if (withBridge) {
    vm.runInContext(bridgeSrc, sb, { filename: 'bridge.js' });
    sb.EaglerJvmBridge.install(rt);
  }
  return rt;
}
function eq(label, actual, expected) {
  assert.strictEqual(BigInt(actual), expected, label + ': got ' + actual + ', expected ' + expected);
}
const cases = [
  { dev: 16, cap: 2048n * MiB },
  { dev: 8, cap: 1024n * MiB },
  { dev: 4, cap: 512n * MiB },
  { dev: undefined, cap: 512n * MiB }
];
for (const withBridge of [false, true]) {
  for (const c of cases) {
    const mode = (withBridge ? 'bridge' : 'translator') + ' deviceMemory=' + c.dev;
    const rt = boot(c.dev, withBridge, 6);
    const runtime = rt.invokeStatic('java/lang/Runtime', 'getRuntime', '()Ljava/lang/Runtime;', []);
    eq(mode + ' Runtime.maxMemory', rt.invokeVirtual(runtime, 'maxMemory', '()J', []), c.cap);
    eq(mode + ' Runtime.totalMemory', rt.invokeVirtual(runtime, 'totalMemory', '()J', []), c.cap / 2n);
    eq(mode + ' Runtime.freeMemory', rt.invokeVirtual(runtime, 'freeMemory', '()J', []), c.cap / 4n);
    eq(mode + ' Runtime.availableProcessors', rt.invokeVirtual(runtime, 'availableProcessors', '()I', []), 1n);

    const os = rt.invokeStatic('java/lang/management/ManagementFactory', 'getOperatingSystemMXBean', '()Ljava/lang/management/OperatingSystemMXBean;', []);
    eq(mode + ' OS total', rt.invokeVirtual(os, 'getTotalMemorySize', '()J', []), c.cap);
    eq(mode + ' OS total physical', rt.invokeVirtual(os, 'getTotalPhysicalMemorySize', '()J', []), c.cap);
    eq(mode + ' OS free', rt.invokeVirtual(os, 'getFreeMemorySize', '()J', []), c.cap / 2n);
    eq(mode + ' OS free physical', rt.invokeVirtual(os, 'getFreePhysicalMemorySize', '()J', []), c.cap / 2n);
    eq(mode + ' OS swap total', rt.invokeVirtual(os, 'getTotalSwapSpaceSize', '()J', []), 0n);
    eq(mode + ' OS swap free', rt.invokeVirtual(os, 'getFreeSwapSpaceSize', '()J', []), 0n);
    eq(mode + ' OS processors', rt.invokeVirtual(os, 'getAvailableProcessors', '()I', []), 6n);

    const mem = rt.invokeStatic('java/lang/management/ManagementFactory', 'getMemoryMXBean', '()Ljava/lang/management/MemoryMXBean;', []);
    const heap = rt.invokeVirtual(mem, 'getHeapMemoryUsage', '()Ljava/lang/management/MemoryUsage;', []);
    eq(mode + ' heap max', rt.invokeVirtual(heap, 'getMax', '()J', []), c.cap);
    eq(mode + ' heap used', rt.invokeVirtual(heap, 'getUsed', '()J', []), 128n * MiB);
    eq(mode + ' heap committed', rt.invokeVirtual(heap, 'getCommitted', '()J', []), 256n * MiB);

    const proxy = rt.invokeStatic('javax/management/JMX', 'newMXBeanProxy',
      '(Ljavax/management/MBeanServerConnection;Ljavax/management/ObjectName;Ljava/lang/Class;)Ljava/lang/Object;',
      [null, { _name: 'com.sun.management:type=OperatingSystem' }, { _internalName: 'com/sun/management/OperatingSystemMXBean' }]);
    assert.ok(proxy, mode + ' OS JMX proxy');
    eq(mode + ' proxy total', rt.invokeVirtual(proxy, 'getTotalMemorySize', '()J', []), c.cap);
    eq(mode + ' proxy total physical', rt.invokeVirtual(proxy, 'getTotalPhysicalMemorySize', '()J', []), c.cap);
    eq(mode + ' proxy free', rt.invokeVirtual(proxy, 'getFreeMemorySize', '()J', []), c.cap / 2n);
    eq(mode + ' proxy free physical', rt.invokeVirtual(proxy, 'getFreePhysicalMemorySize', '()J', []), c.cap / 2n);
    eq(mode + ' proxy swap total', rt.invokeVirtual(proxy, 'getTotalSwapSpaceSize', '()J', []), 0n);
    eq(mode + ' proxy swap free', rt.invokeVirtual(proxy, 'getFreeSwapSpaceSize', '()J', []), 0n);
  }
}
"""
        script = script.replace("__TRANSLATOR__", json.dumps(str(ROOT / "target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js")))
        script = script.replace("__BRIDGE__", json.dumps(str(ROOT / "target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js")))
        subprocess.run([node, "-e", script], check=True)

    def test_low_end_tick_culling_covers_non_player_living_entities(self):
        culling = (ROOT / "port263/java/net/minecraft/client/renderer/Web263Culling.java").read_text(encoding="utf-8")
        self.assertIn("public static boolean tickCulled", culling)
        self.assertIn("entity instanceof net.minecraft.world.entity.LivingEntity", culling)
        self.assertIn("!(entity instanceof net.minecraft.world.entity.player.Player)", culling)
        self.assertIn("entity instanceof net.minecraft.world.entity.item.ItemEntity", culling)
        self.assertIn("entity instanceof net.minecraft.world.entity.ExperienceOrb", culling)


if __name__ == "__main__":
    unittest.main()
