"""Exercise the save transactions, shader storage and profile boot boundaries."""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web"
JDK = Path(os.environ.get("JDK25_HOME", Path.home() / "Tools/jdk-25"))
JAVA = shutil.which("java", path=str(JDK / "bin")) or shutil.which("java")


def source(name):
    return (WEB / (name + ".java")).read_text(encoding="utf8")


SAVES = source("WebSaves")
SHADERS = source("shaderpack/ShaderPacks")
MAIN = source("WebMain")
PROFILE = source("WebProfile")


def method(src, name, signature=""):
    start = re.search(r"(?m)^\t(?:(?:private|public) )?static [^\n]*? " + name +
                      r"\(" + re.escape(signature), src)
    if not start:
        raise AssertionError("Missing method " + name)
    return src[start.start():src.index("\n\t}", start.end()) + 3]


def methods(src, *names):
    return "\n".join(method(src, name) for name in names)


def js_body(name):
    end = re.search(r"private static native \w+ " + name + r"\(", SAVES).start()
    annotation = SAVES[SAVES.rindex("@JSBody", 0, end):end]
    params, script = annotation.split("script =", 1)
    args = ",".join(re.findall(r'"(\w+)"', params))
    if '"""' in script:
        code = textwrap.dedent(script.split('"""')[1])
    else:
        code = "".join(json.loads(s) for s in re.findall(r'"(?:[^"\\]|\\.)*"', script))
    return f"function {name}({args}) {{\n{code}\n}}\n"


class SaveTests(unittest.TestCase):
    def run_java(self, body):
        with tempfile.TemporaryDirectory() as tmp:
            harness = Path(tmp) / "Harness.java"
            harness.write_text("""
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.*;
class Harness {
""" + body + "\n}\n", encoding="utf8")
            run = subprocess.run([JAVA, "-ea", str(harness)], cwd=tmp, capture_output=True, text=True, timeout=90)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def run_node(self, names, test):
        script = "const assert = require('node:assert/strict');\n" + "".join(map(js_body, names)) + test
        run = subprocess.run(["node", "-"], input=script, text=True, capture_output=True, timeout=30)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def test_flush_final_follows_mutations_and_waits_for_recovery(self):
        # Keep the real diff, dirty tracking, transaction completion and waiter
        # code. Stand in for the VFS walk and control each commit independently.
        batch = SAVES[SAVES.index("private static int pendingTransactions;"):
                      SAVES.index("private static final byte[] pieceBuffer")]
        self.run_java(batch + methods(SAVES, "diff", "addTrackedDirtyChanges", "pieceCount") + r"""
    static final String DB = "minecraft_web263";
    static final String[] roots = {"/config"};
    static final int PIECE = 262144;
    static int mutationCounter, lastFlushedMutation = -1;
    static boolean enabled = true;
    static Map<String,long[]> files = new HashMap<>(), snapshot = new HashMap<>();
    static Map<String,int[]> pieceHashes = new HashMap<>();
    static Map<String,Integer> restoredPieces = new HashMap<>(), mirroredSizes = new HashMap<>();
    static Map<String,BitSet> dirtyPieces = new HashMap<>();
    static Set<String> fullDirtyPaths = new HashSet<>();
    static List<String> writes = new ArrayList<>();
    static List<Boolean> attempts = new ArrayList<>(), results = new ArrayList<>();
    interface End { void done(boolean ok, boolean retry, String why); }
    static Queue<End> commits = new ArrayDeque<>();
    static boolean beginTx(String db, boolean recover, End cb) {
        attempts.add(recover);
        commits.add(cb);
        return true;
    }
    static void endTx() {}
    static void abortTx() {throw new AssertionError();}
    static void installFsTracker() {}
    static boolean mirrored(String s) {return true;}
    static void walk(String root, Map<String,long[]> target) {target.putAll(files);}
    static void forget(String s) {writes.add("delete " + s);}
    static boolean mirror(String s) {
        fullDirtyPaths.remove(s);
        writes.add(s);
        return true;
    }
    static void change(String s, int size) {files.put(s, new long[]{size, ++mutationCounter});}
    static void commit() {commits.remove().done(true, false, "");}
    static void save() {flushFinal(true, results::add);}
    public static void main(String[] args) {
        String zip = "/resourcepacks/Dramatic Skys Demo 1.5.3.36.6.zip";
        String options = "/config/shaderpacks/selected.txt";
        assert pieceCount(13912171) == 54;
        change(zip, 13912171);
        save();
        save();
        change(options, 32);
        commit();
        assert results.isEmpty() && commits.size() == 1;
        assert writes.equals(List.of(zip, options));
        commit();
        assert results.equals(List.of(true, true));
        results.clear();
        change(zip, 100);
        save();
        commits.remove().done(false, true, "QuotaExceededError");
        assert results.isEmpty() && failedTransactions == 0 && !attempts.getLast();
        assert writes.getLast().equals(zip);
        commit();
        assert results.remove(0);
        change(options, 0);
        save();
        commits.remove().done(false, true, "QuotaExceededError");
        commits.remove().done(false, false, "QuotaExceededError");
        assert !results.remove(0) && saveFailureReason().contains("full") && commits.isEmpty();
        save();
        for (int i = 0; i < 5; i++) {
            assert results.isEmpty();
            change(options, i);
            commit();
        }
        assert !results.remove(0) && commits.isEmpty();
        save();
        commit();
        assert results.remove(0);
        enabled = false;
        save();
        flushFinal(false, results::add);
        assert results.equals(List.of(false, true));
    }
""")

    def test_quota_evicts_only_shader_cache_and_reports_final_failure(self):
        self.assertIn('SHADER_CACHE_DB = "minecraft-web-shader-cache"', SHADERS)
        self.run_node(["beginTx", "put", "removeStoredKey", "endTx"], r"""
const logs = [], actions = [], done = [];
console.error = (...args) => logs.push(args);
const tx = {objectStore: () => ({
    put(buf, path) { actions.push([path, buf.byteLength]); },
    delete(path) { actions.push(path); }
})};
globalThis.__minecraftDb = { transaction: () => tx };
globalThis.__minecraftShaderCacheDb = { close() { actions.push("closed"); } };
const drop = {};
globalThis.indexedDB = { deleteDatabase(name) { actions.push(name); return drop; } };
const save = recover => beginTx("minecraft_web263", recover, (...args) => done.push(args));
assert(save(true));
assert(put("pack", new Int8Array(32).subarray(2, 12)));
assert(removeStoredKey("old"));
endTx();
const error = {name:"QuotaExceededError", message:"storage full"};
tx.onerror({target:{error}});
assert.equal(done.length, 0);
tx.error = error;
tx.onabort();
assert.equal(done.length, 0);
assert.equal(globalThis.__minecraftShaderCacheDb, null);
assert.deepEqual(actions, [["pack", 10], "old", "closed", "minecraft-web-shader-cache"]);
assert(logs.every(line => line[1] === error.name && line[2] === error.message));
drop.onsuccess();
drop.onerror();
assert.deepEqual(done, [[false, true, error.name]]);
assert(save(false));
tx.onabort();
assert.deepEqual(done[1], [false, false, error.name]);
assert.equal(actions.length, 4);
tx.error = {name:"AbortError", message:"aborted"};
assert(save(true));
tx.onabort();
assert.deepEqual(done[2], [false, false, "AbortError"]);
assert.equal(actions.length, 4);
""")

    def test_closed_database_reopens_once_and_releases_on_upgrade(self):
        self.run_node(["beginTx"], r"""
const callbacks = [], requests = [], timers = [];
globalThis.setTimeout = fn => { timers.push(fn); return timers.length; };
globalThis.clearTimeout = () => {};
globalThis.indexedDB = { open(name) {
    assert.equal(name, "minecraft_web263");
    const request = {};
    requests.push(request);
    return request;
}};
let closed = 0;
globalThis.__minecraftDb = { transaction() { throw {name:"InvalidStateError"}; }, close() {closed++;} };
const save = recover => beginTx("minecraft_web263", recover, (...args) => callbacks.push(args));
assert(!save(true));
timers.shift()();
assert.equal(globalThis.__minecraftDb, null);
assert.equal(closed, 1);
const tx = {}, db = { transaction: () => tx, close() {closed++;} };
requests[0].result = db;
requests[0].onsuccess();
timers.shift()();
assert.deepEqual(callbacks, [[false,true,"InvalidStateError"]]);
assert(save(false));
tx.oncomplete();
assert.deepEqual(callbacks[1], [true,false,""]);
db.onversionchange();
assert.equal(globalThis.__minecraftDb, null);
assert.equal(closed, 2);
assert(!save(false));
timers.shift()();
assert.deepEqual(callbacks[2], [false,false,"InvalidStateError"]);
assert.equal(requests.length, 1);
""")

    def test_streaming_restore_deadlines(self):
        self.run_node(["openAndRestore"], r"""
for (const [protocol, cap, stall] of [["file:",30000,4000],["https:",60000,8000]]) {
    for (const mode of ["complete", "stall", "limit"]) {
        let now = 0, key = 0;
        const timers = new Map(), results = [], entries = [];
        globalThis.location = {protocol};
        Date.now = () => now;
        globalThis.setTimeout = fn => {timers.set(++key, fn); return key;};
        globalThis.clearTimeout = k => timers.delete(k);
        const cursor = {};
        const request = {readyState:"done", result:{
            transaction: () => ({objectStore: () => ({openCursor: () => cursor})})
        }};
        globalThis.indexedDB = {open: () => request};
        function tick(ms) {
            now += ms;
            const [id, fn] = timers.entries().next().value;
            timers.delete(id);
            fn();
        }
        openAndRestore("minecraft_web263",1,false,"",k=>entries.push(k),ok=>results.push(ok));
        tick(0);
        request.onsuccess();
        for (let i = 0; i < 55; i++) {
            cursor.result = {key:"piece"+i, value:[i], continue(){}};
            cursor.onsuccess();
            tick(protocol === "file:" ? 500 : 1000);
        }
        assert.deepEqual(results, []);
        assert.equal(entries.length,55);
        if (mode === "limit") tick(cap - now);
        if (mode === "stall") tick(stall);
        cursor.result = null;
        cursor.onsuccess();
        assert.deepEqual(results, [mode === "complete"]);
        assert.equal(timers.size,0);
    }
}
""")

    def test_shader_install_selection_options_and_removal(self):
        methods_under_test = methods(SHADERS, "isValidInstalledPack", "selected", "lastSelected",
                                     "hasShaderKeybindsTarget", "select", "toggleSelected", "reloadSelected",
                                     "saveError", "persist", "remove", "saveOptionValues", "optionsFile", "sanitize")
        methods_under_test += method(SHADERS, "accept", "final String filename, final byte[] bytes, BiConsumer")
        self.run_java(methods_under_test.replace("net.minecraft.client.web.mods.ModrinthClient", "ModrinthClient") + r"""
    static String DIR = "packs", SELECTED = DIR + "/selected.txt", LS_SELECTED = "selected", LS_LAST_SELECTED = "lastSelected";
    static String selected, lastSelected, status, mirror = "old.zip", lastMirror = "", lastToast, lastActionBar, installed;
    static boolean loadedSelection, loadedLastSelected, renderScaleUserSet, forgotten;
    static int unloadCount, evictCount;
    static Runnable onAdded;
    static Map<String,String> optionsCache = new HashMap<>(), ramCache = new HashMap<>();
    static Set<String> installing = new HashSet<>();
    static class WebSaves {
        static boolean ready;
        static Queue<Consumer<Boolean>> pending = new ArrayDeque<>();
        static boolean restoreComplete() {return ready;}
        static boolean persistenceEnabled() {return ready;}
        static void restore(Runnable cb) {throw new AssertionError();}
        static void flushFinal(boolean require, Consumer<Boolean> cb) {assert require; pending.add(cb);}
        static void flush() {}
        static void complete(boolean ok) {while (!pending.isEmpty()) pending.remove().accept(ok);}
        static String saveFailureReason() {return "Browser storage is full.";}
        static void mkdirs(String dir) throws IOException {Files.createDirectories(Path.of(dir));}
        static void writeFile(String path, byte[] bytes) throws IOException {Files.write(Path.of(path), bytes);}
        static byte[] readFile(String path) {
            try {return Files.readAllBytes(Path.of(path));} catch (IOException e) {return null;}
        }
    }
    static class ShaderPack {static String findRoot(Set<String> entries) {return "shaders";}}
    static class WebZipPack {static Set<String> entryNames(byte[] bytes) {return Set.of("shaders/");}}
    static class PackOptions {static String writeValues(Map<String,String> v) {return v.toString();}}
    static class ModrinthClient {static void forgetInstalled(String id,String name) {forgotten = true;}}
    static class Web263SceneScale {static void set(float scale) {}}
    static void evictRamCache(String s) {evictCount++;}
    static void unload() {unloadCount++;}
    static float renderScale() {return 1;}
    static boolean hasQueryParam(String name) {return false;}
    static String lsGet(String key) {return LS_LAST_SELECTED.equals(key) ? lastMirror : mirror;}
    static void lsSet(String key, String value) {mirror = value;}
    static void lsSetRaw(String key, String value) {if (LS_LAST_SELECTED.equals(key)) lastMirror = value;}
    static void toast(String title, String message) {lastToast = message;}
    static void showActionBar(String message) {lastActionBar = message;}
    public static void main(String[] args) throws Exception {
        assert selected() == null && !loadedSelection && mirror.equals("old.zip");
        WebSaves.mkdirs(DIR);
        WebSaves.writeFile("packs/old.zip", new byte[]{1});
        WebSaves.ready = true;
        assert selected().equals("old.zip") && lastSelected().equals("old.zip") && hasShaderKeybindsTarget();
        accept("new.zip", new byte[]{2}, (err, name) -> {assert err == null; installed = name;});
        assert WebSaves.pending.size() == 1 && installed == null;
        WebSaves.complete(true);
        assert installed.equals("new.zip");
        select(installed);
        assert WebSaves.pending.size() == 1 && mirror.equals("old.zip") && lastMirror.equals("new.zip");
        WebSaves.complete(true);
        assert mirror.equals("new.zip");
        loadedSelection = false;
        mirror = "";
        assert selected().equals("new.zip") && mirror.equals(selected);
        // Toggle off keeps lastSelected and keybind visibility; toggle on restores it.
        assert toggleSelected() == null && selected() == null && "new.zip".equals(lastSelected()) && hasShaderKeybindsTarget();
        assert "Shaders: Off".equals(lastActionBar);
        WebSaves.complete(true);
        assert !reloadSelected();
        assert "new.zip".equals(toggleSelected()) && "new.zip".equals(selected()) && "Shaders: new.zip".equals(lastActionBar);
        WebSaves.complete(true);
        // Reload evicts caches, unloads runtime, and shows action bar feedback.
        optionsCache.put("new.zip", "cached");
        int u0 = unloadCount, e0 = evictCount;
        assert reloadSelected() && unloadCount == u0 + 1 && evictCount == e0 + 1 && !optionsCache.containsKey("new.zip");
        assert "Reloading shaderpack: new.zip".equals(lastActionBar);
        saveOptionValues(installed, Map.of("FOG", "0"));
        assert WebSaves.pending.size() == 1;
        WebSaves.complete(true);
        accept(installed, new byte[]{3}, (err, name) -> {assert err.contains("full");});
        WebSaves.complete(false);
        assert lastToast.contains("full") && WebSaves.readFile("packs/new.zip")[0] == 2;
        remove(installed);
        assert !WebSaves.pending.isEmpty() && !forgotten;
        WebSaves.complete(true);
        assert forgotten && mirror.isEmpty() && selected() == null && lastSelected() == null && !hasShaderKeybindsTarget();
        lastActionBar = null;
        assert toggleSelected() == null && !reloadSelected() && lastActionBar == null;
        assert !new File("packs/new.zip").exists() && !new File(optionsFile(installed)).exists();
        loadedSelection = false;
        mirror = "old.zip";
        assert selected() == null && mirror.isEmpty();
    }
""")
        plan = source("mods/ModrinthClient")
        self.assertRegex(plan, r"if \(shadersInstalled > 0 \|\| shaderOptionsWritten\) \{\s+WebSaves.flushFinal\(true,")
        shader = plan.split("void installPack(int batchId", 1)[1].split("// Retain", 1)[0]
        self.assertIn('"shader".equals(item.projectType)', shader)
        self.assertRegex(shader, r"(?s)ShaderPacks.accept\(.*?if \(error != null\).*?packFailed\(.*?return;.*?"
                                 r"record\(item, stored\);\s+apply\(batchId\)")
        self.assertIn("WebSaves::saveFailureReason", source("WebPacks"))

    def test_profile_before_and_after_construction_and_offline_switch(self):
        self.assertIn("WebAccountVault.restore(WebProfile::syncActiveSession)", PROFILE)
        self.assertIn("WebProfile.activeUser(WebProfile.activeName())", method(MAIN, "gameConfig"))
        boot = method(MAIN, "boot")
        self.assertLess(boot.index("new Minecraft(gameConfig(canvas))"), boot.index("WebProfile.syncActiveSession()"))
        self.assertLess(boot.index("WebProfile.syncActiveSession()"), boot.index("WebProfile.applySkin()"))
        self.run_java(methods(PROFILE, "activeName", "activeUser", "uuid", "applySession", "syncActiveSession",
                              "setMicrosoftMode", "filterName") + r"""
    static String username = "Offline", KEY_MODE = "mode", mode;
    static boolean microsoftMode, modeChosen, linked = true;
    static int MAX_NAME = 16;
    static UUID account = UUID.randomUUID(), offline = UUID.randomUUID();
    static class UUIDUtil {static UUID createOfflinePlayerUUID(String name) {return offline;}}
    static class WebAccountVault {
        static boolean hasSession() {return linked;}
        static String linkedName() {return linked ? "Linked" : "";}
        static UUID linkedUuid() {return linked ? account : null;}
        static String sessionSentinel() {return "sentinel";}
    }
    static class WebRelayAuth {
        static int LINKED = 2;
        static int state() {return 0;}
        static String linkedName() {return "";}
        static UUID linkedUuid() {return null;}
    }
    record User(String name, UUID id, String token, Optional<String> x, Optional<String> y) {}
    static class Minecraft {
        static Minecraft mc;
        User user;
        Object level;
        static Minecraft getInstance() {return mc;}
        void setUser(User active) {user = active;}
    }
    static void set(String key, String value) {mode = value;}
    static boolean signed(User user) {
        return user.name.equals("Linked") && user.id.equals(account) && user.token.equals("sentinel");
    }
    public static void main(String[] args) {
        syncActiveSession();
        assert signed(activeUser(activeName()));
        Minecraft mc = Minecraft.mc = new Minecraft();
        syncActiveSession();
        assert signed(mc.user);
        setMicrosoftMode(false);
        assert mode.equals("0") && mc.user.id.equals(offline) && mc.user.token.isEmpty();
        syncActiveSession();
        assert mc.user.name.equals("Offline") && WebAccountVault.hasSession();
        setMicrosoftMode(true);
        assert mode.equals("1") && signed(mc.user);
        linked = false;
        syncActiveSession();
        assert mc.user.id.equals(offline);
        linked = true;
        syncActiveSession();
        assert signed(mc.user);
        mc.level = new Object();
        setMicrosoftMode(false);
        assert signed(mc.user);
    }
""")

    def test_gpu_guard_and_private_mod_reload(self):
        boot = method(MAIN, "boot")
        self.assertRegex(boot, r"WebGpuBackend.live\(\)\s+&& graphicsConstructionFailure")
        self.assertIn("WebMods.engineHoldAndReload(String.valueOf(e))", boot)
        reload_code = source("mods/WebMods").split("private void finish(boolean saved)", 1)[1].split("private void fail", 1)[0]
        self.assertIn("WebAccountVault.prepareForReload(() -> jsReloadPage(recoveryUrl))", reload_code)
        self.assertIn("h.thenSafe(h.prepareForReload()", source("WebAccountVault"))
        self.run_java(method(MAIN, "graphicsConstructionFailure") + r"""
    public static void main(String[] args) {
        assert !graphicsConstructionFailure(new IllegalStateException("mod failed"), true);
        assert !graphicsConstructionFailure(new ExceptionInInitializerError("Mod entrypoint"), true);
        assert !graphicsConstructionFailure(new RuntimeException("WebGPU", new Exception("registry freeze")), true);
        assert !graphicsConstructionFailure(new RuntimeException("mixin into WebGPU renderer"), false);
        assert !graphicsConstructionFailure(new IllegalArgumentException("bad metadata"), false);
        assert !graphicsConstructionFailure(new RuntimeException("renderer failed"), true);
        assert graphicsConstructionFailure(new RuntimeException("renderer failed"), false);
        assert graphicsConstructionFailure(new ExceptionInInitializerError(new Exception("WebGPU device lost")), true);
        var err = new RuntimeException();
        err.setStackTrace(new StackTraceElement[]{
            new StackTraceElement("com.mojang.blaze3d.webgpu.WebGpuDevice","init","WebGpuDevice.java",17)});
        assert graphicsConstructionFailure(err, true);
    }
""")

    def test_shader_armor_glint_routing_texmat_and_blend(self):
        rt_src = source("shaderpack/ShaderPackRuntime")
        wgpu_src = source("shaderpack/WebGpuShaderPackRuntime")
        uni_src = source("shaderpack/ShaderUniforms")

        # Verify per-draw uniform & unconditional blend application wiring
        self.assertIn('"iris_UseDynTextureMat"', rt_src)
        self.assertIn("this.applyBlend(want, defaultBlend);", rt_src)
        self.assertIn("this.worldUniforms.setUseDynTextureMat(useDynTextureMat);", rt_src)
        self.assertIn("this.worldUniforms.setUseDynTextureMat(!this.cloudDrawActive && route.useDynTextureMat);", wgpu_src)
        self.assertIn("|| s == this.useDynTextureMatSlot", uni_src)

        # 1. Execute real GlslTranslator.java against entity vs terrain shaders
        javac = shutil.which("javac", path=str(JDK / "bin")) or shutil.which("javac")
        with tempfile.TemporaryDirectory() as tmp:
            driver = Path(tmp) / "GlslGlintCheck.java"
            driver.write_text(r"""
import net.minecraft.client.web.shaderpack.GlslTranslator;
public class GlslGlintCheck {
    public static void main(String[] args) {
        String compatVert = "varying vec2 tc;\nvoid main() { tc = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy; gl_Position = gl_ModelViewProjectionMatrix * gl_Vertex; }\n";
        String entCompat = GlslTranslator.translate(compatVert, true, 120, true, false, true).source;
        assert entCompat.contains("iris_entityTextureMatrix0()") : entCompat;
        assert entCompat.contains("uniform float iris_UseDynTextureMat;") : entCompat;
        assert !entCompat.contains("(iris_DynTextureMat *") : entCompat;

        String coreVert = "uniform mat4 textureMatrix;\nin vec2 vaUV0;\nin vec3 vaPosition;\nout vec2 tc;\nvoid main() { tc = (textureMatrix * vec4(vaUV0, 0.0, 1.0)).xy; gl_Position = vec4(vaPosition, 1.0); }\n";
        String entCore = GlslTranslator.translate(coreVert, true, 330, true, false, true).source;
        assert entCore.contains("iris_entityTextureMatrix0()") : entCore;
        assert entCore.contains("uniform float iris_UseDynTextureMat;") : entCore;

        String terrCompat = GlslTranslator.translate(compatVert, true, 120, true, false, false).source;
        assert terrCompat.contains("iris_TextureMatrix0") : terrCompat;
        assert !terrCompat.contains("iris_UseDynTextureMat") : terrCompat;
    }
}
""", encoding="utf8")
            glsl_java = WEB / "shaderpack/GlslTranslator.java"
            pre_java = WEB / "shaderpack/GlslPreprocessor.java"
            comp = subprocess.run([javac, "-d", tmp, str(pre_java), str(glsl_java), str(driver)], capture_output=True, text=True, timeout=90)
            self.assertEqual(comp.returncode, 0, comp.stdout + comp.stderr)
            run = subprocess.run([JAVA, "-ea", "-cp", tmp, "GlslGlintCheck"], capture_output=True, text=True, timeout=90)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

        # 2. Execute extracted real routing + applyBlend methods from ShaderPackRuntime
        classify_gl = method(rt_src, "classifyWorldPipelineProgram")
        uses_texmat_gl = method(rt_src, "usesDynTextureMatrix")
        # Extract instance blend helpers from ShaderPackRuntime
        m_dis = re.search(r"(?m)^\tprivate void disableAllBlend\(\).*?\n\t}", rt_src, re.S)
        m_can = re.search(r"(?m)^\tprivate boolean canBlendTarget\(.*?\n\t}", rt_src, re.S)
        m_app = re.search(r"(?m)^\tprivate void applyBlend\(final Pass p, final int\[\] defaultBlend\).*?\n\t}", rt_src, re.S)
        self.assertTrue(m_dis and m_can and m_app, "Missing blend methods in ShaderPackRuntime")

        # Normalize package-qualified Minecraft types to local test stubs
        gl_methods = (classify_gl + "\n" + uses_texmat_gl).replace(
            "com.mojang.renderpearl.api.pipeline.RenderPipeline", "RenderPipeline"
        ).replace(
            "com.mojang.blaze3d.pipeline.RenderPipeline", "RenderPipeline"
        ).replace(
            "com.mojang.renderpearl.api.pipeline.ShaderType", "ShaderType"
        ).replace(
            "net.minecraft.resources.Identifier", "Identifier"
        )
        blend_methods = m_dis.group(0) + "\n" + m_can.group(0) + "\n" + m_app.group(0)

        self.run_java(r"""
    enum ShaderType { VERTEX }
    static final class Identifier {
        final String path;
        Identifier(String p) { this.path = p; }
        String getPath() { return path; }
    }
    static final class ShaderDefines {
        final Set<String> f;
        ShaderDefines(String... fs) { this.f = new HashSet<>(Arrays.asList(fs)); }
        Set<String> flags() { return f; }
    }
    static final class RenderPipeline {
        final Identifier loc;
        final Map<ShaderType, Identifier> shaders = new HashMap<>();
        final ShaderDefines defines;
        RenderPipeline(String loc, String vs, String... defs) {
            this.loc = new Identifier(loc);
            this.shaders.put(ShaderType.VERTEX, new Identifier(vs));
            this.defines = new ShaderDefines(defs);
        }
        Identifier getLocation() { return loc; }
        Map<ShaderType, Identifier> getShaders() { return shaders; }
        ShaderDefines getShaderDefines() { return defines; }
    }
    static final class ShaderPack { static final int MAX_COLOR_TARGETS = 16; }
    static final int FLOAT = 5126, FUNC_ADD = 32774;
    static final class Format {
        final int intKind, type;
        Format(int intKind, int type) { this.intKind = intKind; this.type = type; }
    }
    static final class Target {
        final Format format;
        Target(int intKind, int type) { this.format = new Format(intKind, type); }
    }
    static final class Pass {
        boolean hasCustomBlend, blendOff;
        int[] globalBlend;
        int[][] perBufferBlendByIdx;
        int[] drawBuffers;
    }
    static final class GlApi {
        static boolean floatBlend = false;
        static int[][] bufFunc = new int[8][4];
        static boolean hasFloatBlend() { return floatBlend; }
        static void glBlendFuncSeparate(int a, int b, int c, int d) {
            for (int i = 0; i < 8; i++) bufFunc[i] = new int[]{a, b, c, d};
        }
        static void glBlendFuncSeparateiARB(int i, int a, int b, int c, int d) {
            bufFunc[i] = new int[]{a, b, c, d};
        }
    }
    static final class GlStateManager {
        static final GlStateManager INSTANCE = new GlStateManager();
        static GlStateManager current() { return INSTANCE; }
        static boolean[] enabled = new boolean[8];
        static int[] cached = new int[]{-1, -1, -1, -1};
        static void _enableBlend(int i) { enabled[i] = true; }
        static void _disableBlend(int i) { enabled[i] = false; }
        static void _blendEquationSeparate(int a, int b) {}
        static void _blendFuncSeparate(int a, int b, int c, int d) {
            if (cached[0] != a || cached[1] != b || cached[2] != c || cached[3] != d) {
                cached = new int[]{a, b, c, d};
                GlApi.glBlendFuncSeparate(a, b, c, d);
            }
        }
    }
    int maxDrawBuffers = 5;
    boolean hasIndexedBlend = true;
    boolean indexedBlendFuncDirty = false;
    Target[] targets = new Target[16];
""" + gl_methods + "\n" + blend_methods + r"""
    public static void main(String[] args) {
        // Routing + useDynTextureMat checks
        RenderPipeline armorGlint = new RenderPipeline("pipeline/armor_cutout_no_cull_glint", "core/entity", "GLINT");
        assert "gbuffers_entities".equals(classifyWorldPipelineProgram(armorGlint));
        assert !usesDynTextureMatrix(armorGlint, "core/entity", "pipeline/armor_cutout_no_cull_glint");

        RenderPipeline entitySolidGlint = new RenderPipeline("pipeline/entity_solid_glint", "core/entity", "GLINT");
        assert "gbuffers_entities".equals(classifyWorldPipelineProgram(entitySolidGlint));
        assert !usesDynTextureMatrix(entitySolidGlint, "core/entity", "pipeline/entity_solid_glint");

        RenderPipeline itemTransGlint = new RenderPipeline("pipeline/item_translucent_glint", "core/item", "GLINT");
        assert "gbuffers_entities_translucent".equals(classifyWorldPipelineProgram(itemTransGlint));
        assert !usesDynTextureMatrix(itemTransGlint, "core/item", "pipeline/item_translucent_glint");

        RenderPipeline breeze = new RenderPipeline("pipeline/breeze_wind", "core/entity", "APPLY_TEXTURE_MATRIX");
        assert "gbuffers_entities_translucent".equals(classifyWorldPipelineProgram(breeze));
        assert usesDynTextureMatrix(breeze, "core/entity", "pipeline/breeze_wind");

        RenderPipeline standaloneGlint = new RenderPipeline("pipeline/glint", "core/glint");
        assert "gbuffers_armor_glint".equals(classifyWorldPipelineProgram(standaloneGlint));
        assert usesDynTextureMatrix(standaloneGlint, "core/glint", "pipeline/glint");

        // Indexed MRT blend checks
        Harness h = new Harness();
        h.targets[0] = new Target(0, 5121); // RGBA8
        h.targets[1] = new Target(0, 5131); // RGBA16F
        h.targets[2] = new Target(1, 5124); // RGBA16I (integer -> must not blend)
        h.targets[3] = new Target(0, FLOAT); // RGBA32F (float -> unblendable when hasFloatBlend=false)

        int[] alpha = {770, 771, 1, 771};
        int[] oneOne = {1, 1, 1, 1};
        int[] glint = {768, 1, 0, 1};

        // 1) Custom per-buffer override on buffers 0,1,2
        Pass custom = new Pass();
        custom.hasCustomBlend = true;
        custom.globalBlend = alpha;
        custom.perBufferBlendByIdx = new int[16][];
        custom.perBufferBlendByIdx[1] = oneOne;
        custom.drawBuffers = new int[]{0, 1, 2};
        h.applyBlend(custom, null);
        assert GlStateManager.enabled[0] && GlStateManager.enabled[1] && !GlStateManager.enabled[2] && !GlStateManager.enabled[3] && !GlStateManager.enabled[4];
        assert Arrays.equals(GlStateManager.cached, alpha);
        assert Arrays.equals(GlApi.bufFunc[0], alpha) && Arrays.equals(GlApi.bufFunc[1], oneOne);
        assert h.indexedBlendFuncDirty;

        // 2) Next opaque pass (!hasCustomBlend, defaultBlend=null) must clear stale indexed blends on 0..4
        Pass opaque = new Pass();
        opaque.drawBuffers = new int[]{0, 1, 2};
        h.applyBlend(opaque, null);
        for (int i = 0; i < 5; i++) assert !GlStateManager.enabled[i];

        // 3) Next vanilla-blended pass (!hasCustomBlend, defaultBlend=alpha) must restore buffer 1 from stale oneOne!
        Pass trans = new Pass();
        trans.drawBuffers = new int[]{0, 1, 2, 3};
        h.applyBlend(trans, alpha);
        assert GlStateManager.enabled[0] && GlStateManager.enabled[1] && !GlStateManager.enabled[2] && !GlStateManager.enabled[3] && !GlStateManager.enabled[4];
        assert Arrays.equals(GlApi.bufFunc[0], alpha) && Arrays.equals(GlApi.bufFunc[1], alpha);
        assert !h.indexedBlendFuncDirty;

        // 4) Vanilla GLINT pass (!hasCustomBlend) applies GLINT factors to all blendable buffers and keeps scene-marker slot 2 off
        Pass glintPass = new Pass();
        glintPass.drawBuffers = new int[]{0, 1};
        h.applyBlend(glintPass, glint);
        assert GlStateManager.enabled[0] && GlStateManager.enabled[1] && !GlStateManager.enabled[2];
        assert Arrays.equals(GlStateManager.cached, glint);
        assert Arrays.equals(GlApi.bufFunc[0], glint) && Arrays.equals(GlApi.bufFunc[1], glint);
    }
""")

        # 3. Execute extracted real classifyVanillaPipeline from WebGpuShaderPackRuntime
        m_vr = re.search(r"(?m)^\tprivate static final class VanillaRoute \{.*?\n\t}", wgpu_src, re.S)
        classify_wgpu = method(wgpu_src, "classifyVanillaPipeline")
        self.assertTrue(m_vr, "Missing VanillaRoute in WebGpuShaderPackRuntime")
        self.run_java(r"""
    static final class ShaderUniforms {
        static final int STAGE_NONE = 0, STAGE_TERRAIN_SOLID = 1, STAGE_TERRAIN_CUTOUT = 2, STAGE_TERRAIN_TRANSLUCENT = 3,
            STAGE_ENTITIES = 4, STAGE_BLOCK_ENTITIES = 5, STAGE_RAIN_SNOW = 6, STAGE_PARTICLES = 7,
            STAGE_SUNSET = 8, STAGE_STARS = 9, STAGE_SUN = 10, STAGE_SKY = 11, STAGE_CLOUDS = 12;
    }
    static final class WorldProgramGroup {}
""" + m_vr.group(0) + "\n" +
            "\tprivate static final VanillaRoute VANILLA_PASSTHROUGH = new VanillaRoute(null, false, false, false, false, 0, 0.0F, true, \"\", false, false, false);\n" +
            classify_wgpu + r"""
    public static void main(String[] args) {
        String vtx = "[{\"attributes\":[{\"shaderLocation\":0}]}]";
        VanillaRoute rArmorGlint = classifyVanillaPipeline("minecraft:pipeline/armor_cutout_no_cull_glint", vtx, false, null, false, true, "greater-equal", 0, 0.0F);
        assert "gbuffers_entities".equals(rArmorGlint.role) && !rArmorGlint.translucent && !rArmorGlint.useDynTextureMat;

        VanillaRoute rSolidGlint = classifyVanillaPipeline("minecraft:pipeline/entity_solid_glint", vtx, false, null, true, true, "greater-equal", 0, 0.0F);
        assert "gbuffers_entities".equals(rSolidGlint.role) && !rSolidGlint.translucent && rSolidGlint.alphaTestRef == 0.0F && !rSolidGlint.useDynTextureMat;

        VanillaRoute rItemTransGlint = classifyVanillaPipeline("minecraft:pipeline/item_translucent_glint", vtx, true, null, true, true, "greater-equal", 0, 0.0F);
        assert "gbuffers_entities_translucent".equals(rItemTransGlint.role) && rItemTransGlint.translucent && !rItemTransGlint.useDynTextureMat;

        VanillaRoute rBreeze = classifyVanillaPipeline("minecraft:pipeline/breeze_wind", vtx, true, null, false, true, "greater-equal", 0, 0.0F);
        assert "gbuffers_entities_translucent".equals(rBreeze.role) && rBreeze.translucent && rBreeze.useDynTextureMat;

        VanillaRoute rGlint = classifyVanillaPipeline("minecraft:pipeline/glint", vtx, true, new String[]{"src","one","zero","one"}, false, false, "equal", 0, 0.0F);
        assert "gbuffers_armor_glint".equals(rGlint.role) && rGlint.translucent && rGlint.useDynTextureMat;
    }
""")
