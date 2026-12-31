"""Run Webcraft's pack transactions and cache logic with deterministic browser boundaries."""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "target_teavm_263/src/main/java"
WEB = JAVA / "net/minecraft/client/web"
PACKS = (WEB / "WebPacks.java").read_text(encoding="utf8")
JDK = Path(os.environ.get("JDK25_HOME", Path.home() / "Tools/jdk-25"))
RUNTIME = shutil.which("java", path=str(JDK / "bin")) or shutil.which("java")


def patch(name):
    entries = json.loads((ROOT / "patches" / (name + ".json")).read_text(encoding="utf8"))
    return "\n".join(part for e in entries
                     for part in ([e["insert"]] if isinstance(e["insert"], str) else e["insert"])
                     if isinstance(part, str))


def method(text, name, indent="\t"):
    found = re.search(r"(?m)^" + indent + r"(?:private|public) [^\n]*? " + name + r"\(.*?\n" + indent + "}", text, re.S)
    if not found:
        raise AssertionError("Missing method " + name)
    return found.group().replace("@Nullable ", "")


def methods(text, *names):
    return "\n".join(method(text, name) for name in names)


def run_java(source, directory, cp=None):
    path = directory / "Harness.java"
    path.write_text(source, encoding="utf8")
    result = subprocess.run([RUNTIME, "-ea", *(["-cp", cp] if cp else []), str(path)],
                            cwd=directory, text=True, capture_output=True, timeout=120)
    if result.returncode:
        raise AssertionError((result.stdout + result.stderr)[-4500:])


def fixture(path, entries, compression=zipfile.ZIP_DEFLATED):
    with zipfile.ZipFile(path, "w", compression=compression) as out:
        for name, body in entries.items():
            entry = zipfile.ZipInfo(name)
            entry.filename = name  # Windows normally canonicalizes separators on write.
            out.writestr(entry, body, compress_type=compression)


IMPORTS = """
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.zip.*;
"""


class ResourcePackTests(unittest.TestCase):
    def test_zip_integrity_windows_nested_roots_and_capabilities(self):
        file_pack = patch("twins/net/minecraft/server/packs/FilePackResources")
        harness = IMPORTS + "class Harness {\n" + method(file_pack, "findRootPrefix", "   ")
        harness += PACKS[PACKS.index("public record Capabilities"):PACKS.index("public static Capabilities inspect")]
        harness += methods(PACKS, "directory", "checkEntry", "u16", "u32")
        harness += r"""
    static Map<String,Integer> verify(String file) throws Exception {
        byte[] zip = Files.readAllBytes(Path.of(file));
        var contents = directory(zip);
        for (int at : contents.values()) checkEntry(zip, at, new byte[4096], null);
        return contents;
    }
    public static void main(String[] args) throws Exception {
        var paths = verify("windows.zip").keySet();
        assert findRootPrefix(paths).equals("Outer/Inner");
        assert findRootPrefix(List.of("Outer\\Inner\\pack.mcmeta")).equals("Outer/Inner");
        assert findRootPrefix(List.of("pack.mcmeta", "b/pack.mcmeta")) == null;
        assert findRootPrefix(List.of("a/pack.mcmeta", "b/pack.mcmeta")) == null;
        assert findRootPrefix(List.of("pack.mcmeta", "__MACOSX/pack.mcmeta")).isEmpty();
        assert !detect(paths, "Outer/Inner/", List.of()).needsFeatures();
        var features = detect(paths, "Outer/Inner/", List.of("match"));
        assert features.needsEmf() && features.needsEtf();
        for (String ext : List.of("jem", "jpm"))
            assert detect(List.of("assets/other/optifine/cem/foo." + ext), "", List.of()).needsEmf();
        for (String path : List.of("optifine/random/entity/cow/x.png", "optifine/emissive.properties", "textures/entity/pig_e.png"))
            assert detect(List.of("assets/minecraft/" + path), "", List.of()).needsEtf();
        assert !detect(List.of("assets/foo/textures/block/lamp_e.png"), "", List.of()).needsEtf();
        for (String file : List.of("truncated", "bad-crc", "bad-offset", "unsupported", "ambiguous", "bad-deflate")) {
            try {
                verify(file);
                throw new AssertionError(file + " must be rejected");
            } catch (IOException expected) {
                if (file.equals("unsupported")) assert expected.getMessage().contains("compression");
            }
        }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            fixture(base / "windows.zip", {
                r"Outer\Inner\pack.mcmeta": "{}",
                r"Outer\Inner\match\assets\minecraft\optifine\cem\cow.jem": "A" * 15000,
                r"Outer\Inner\match\assets\foo\textures\entity\cow_e.png": "B"})
            zip_bytes = (base / "windows.zip").read_bytes()
            (base / "truncated").write_bytes(zip_bytes[:-5])
            damaged = bytearray(zip_bytes)
            damaged[zip_bytes.index(b"pack.mcmeta") + 11] ^= 127
            (base / "bad-deflate").write_bytes(damaged)
            damaged = bytearray(zip_bytes)
            pos = damaged.index(b"PK\x01\x02") + 42
            damaged[pos:pos+4] = b"\xff" * 4
            (base / "bad-offset").write_bytes(damaged)
            fixture(base / "bad-crc", {"x": "payload"}, zipfile.ZIP_STORED)
            (base / "bad-crc").write_bytes((base / "bad-crc").read_bytes().replace(b"payload", b"changed"))
            fixture(base / "unsupported", {"pack.mcmeta": "{}"}, zipfile.ZIP_BZIP2)
            fixture(base / "ambiguous", {"a/b": "", "c/b": ""})
            (base / "ambiguous").write_bytes((base / "ambiguous").read_bytes().replace(b"c/b", b"a\\b"))
            run_java(harness, base)

    def test_transaction_rollback_priority_revision_and_removal(self):
        harness = IMPORTS + "class Harness {\n"
        harness += PACKS[PACKS.index("private static final String FILE_PACK_PREFIX"):PACKS.index("private WebPacks()")]
        harness += methods(PACKS, "installResourcePack", "installZip", "restore", "selectionChanged", "needsEntityFeatures",
                           "removeResourcePack", "deleteRecursive", "removableFileName", "persist",
                           "nextWrite", "sanitizeFilename")
        harness += r"""
    static final String DIR = "packs";
    static final Capabilities NONE = new Capabilities();
    static final Map<String,Capabilities> capabilities = new HashMap<>();
    record Capabilities() { boolean needsFeatures() {return false;} }
    enum PackType {CLIENT_RESOURCES}
    static void notifyLocalFeatures() { throw new AssertionError(); }
    static Capabilities inspect(byte[] bytes, Object... args) throws IOException {
        if (bytes.length == 0) throw new IOException("bad zip");
        return NONE;
    }
    static boolean isResourcePackDir(Path dir) {return true;}
    static class PackSelectionScreen { void reload() {} Path packDir() {return Path.of(DIR);} }
    static PackSelectionScreen current;
    static PackSelectionScreen openPackScreen() {return current;}
    static String notice;
    static void toast(String title, String message) {notice = title;}
    static class WebSaves {
        static Consumer<Boolean> pending;
        static void flush() {}
        static void flushFinal(boolean require, Consumer<Boolean> cb) {
            assert require && pending == null;
            pending = cb;
        }
        static void finish(boolean ok) {
            var cb = pending;
            pending = null;
            cb.accept(ok);
        }
        static void mkdirs(String dir) throws IOException { Files.createDirectories(Path.of(dir)); }
        static byte[] readFile(String path) {
            try {return Files.readAllBytes(Path.of(path));} catch (IOException e) {return null;}
        }
        static void writeFile(String path, byte[] bytes) throws IOException {Files.write(Path.of(path),bytes);}
    }
    static class ModrinthClient {
        static boolean forgotten;
        static void forgetInstalled(String id, String file) {forgotten = true;}
        static boolean isInstallInProgress() {return false;}
        static void bumpInstallRevision() {}
    }
    static class PackRepository {
        List<String> selected = List.of("vanilla", "file/base.zip", "file/extension.zip");
        Set<String> available = new HashSet<>();
        boolean rejectDiscovery, rejectSelection;
        void reload() {
            available.clear();
            available.add("vanilla");
            for (String file : new File(DIR).list()) available.add("file/" + file);
            if (rejectDiscovery) available.remove("file/new.zip");
            selected = selected.stream().filter(available::contains).toList();
        }
        List<String> getSelectedIds() {return selected;}
        Set<String> getAvailableIds() {return available;}
        void setSelected(List<String> next) {
            selected = next.stream().filter(available::contains)
                .filter(s -> !rejectSelection || !s.equals("file/new.zip")).toList();
        }
    }
    static class Minecraft {
        static Minecraft instance = new Minecraft();
        static Minecraft getInstance() {return instance;}
        PackRepository repo = new PackRepository();
        PackRepository getResourcePackRepository() {return repo;}
        Minecraft options = this;
        List<String> applied = repo.selected;
        int reloads;
        void updateResourcePacks(PackRepository r) {
            boolean files = selectionChanged(applied,r.selected);
            if (files || !applied.equals(r.selected)) reloads++;
            applied = r.selected;
        }
    }
    static String result;
    static void install(String file, String previous, int value) {
        result = "pending";
        installResourcePack(file,new byte[]{(byte)value},previous,(error,features) -> result = error);
    }
    public static void main(String[] args) throws Exception {
        assert !sanitizeFilename("n".repeat(70)+"A.zip").equals(sanitizeFilename("n".repeat(70)+"B.zip"));
        WebSaves.mkdirs(DIR);
        Path base = Path.of("packs/base.zip"), update = Path.of("packs/new.zip");
        Files.write(base,new byte[]{1});
        Files.write(Path.of("packs/extension.zip"),new byte[]{3});
        Minecraft mc = Minecraft.instance;
        PackRepository repo = mc.repo;
        List<String> before = repo.selected;
        for (int error = 0; error < 3; error++) {
            repo.rejectDiscovery = error == 0;
            repo.rejectSelection = error == 1;
            install("new.zip","base.zip",2);
            if (error == 2) {
                assert result.equals("pending");
                WebSaves.finish(false);
            }
            assert result != null && !result.equals("pending");
            assert repo.selected.equals(before) && Files.readAllBytes(base)[0] == 1;
            assert !Files.exists(update) && pendingInstalledPackIds.isEmpty() && mc.reloads == 0;
        }
        install("base.zip",null,7);
        WebSaves.finish(false);
        assert result.contains("IndexedDB") && Files.readAllBytes(base)[0] == 1;
        install("new.zip","base.zip",2);
        assert result.equals("pending") && mc.reloads == 0;
        WebSaves.finish(true);
        assert result == null && !Files.exists(base) && mc.reloads == 1;
        assert repo.selected.equals(List.of("vanilla","file/new.zip","file/extension.zip"));
        current = new PackSelectionScreen();
        installZip("new.zip",new byte[]{4},null,current,(err,c) -> result = err);
        WebSaves.finish(true);
        assert mc.reloads == 1;
        mc.updateResourcePacks(repo);
        mc.updateResourcePacks(repo);
        assert mc.reloads == 2 && Files.readAllBytes(update)[0] == 4;
        assert removeResourcePack("new.zip",true);
        WebSaves.finish(false);
        assert notice != null && !ModrinthClient.forgotten && Files.exists(update);
        assert removeResourcePack("new.zip",true);
        WebSaves.finish(true);
        assert ModrinthClient.forgotten && !Files.exists(update) && mc.reloads == 3;
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            run_java(harness, Path(tmp))

    def test_audio_winner_cache_invalidation_and_resize(self):
        audio = (WEB / "WebAudio.java").read_text(encoding="utf8")
        cache = (WEB / "LruByteCache.java").read_text(encoding="utf8")
        harness = IMPORTS + "class Harness {\n"
        harness += audio[audio.index("private static final long DEFAULT_CACHE"):audio.index("\t@JSBody")]
        harness += methods(audio, "setLowEnd", "pcmBytes", "url", "bind", "winner", "packUrl",
                           "objectPath", "load", "startFetchAndDecode", "forget", "flushDeferredLoadsAsNull")
        harness += r"""
    static boolean isLowRamDevice() {return false;}
    record Resource(String sourcePackId) {
        InputStream open() throws IOException {
            assert !sourcePackId.equals("vanilla");
            return new ByteArrayInputStream(sourcePackId.getBytes(StandardCharsets.UTF_8));
        }
    }
    record Identifier(String ns, String path) {
        static Identifier tryBuild(String ns, String path) {return new Identifier(ns,path);}
    }
    interface ResourceProvider { Optional<Resource> getResource(Identifier id); }
    static ResourceProvider provider;
    static class Minecraft {
        static Minecraft getInstance() {throw new AssertionError();}
        ResourceProvider getResourceManager() {return null;}
    }
    static class Int8Array {static byte[] copyFromJavaArray(byte[] bytes) {return bytes;}}
    static String createPackUrl(byte[] data) {return "blob:"+new String(data,StandardCharsets.UTF_8);}
    static String objectUrl(String path) {return path;}
    static int indexReads, loadGeneration, decodeCount, failCount;
    static String key = "minecraft/sounds/click.ogg";
    static Map<String,String> hashes() {indexReads++; return Map.of(key,"abcd");}
    static void revokePackUrl(String path) {}
    record AudioBuffer(String path, int getLength) {int getNumberOfChannels() {return 1;}}
    record AudioContext() {}
    static AudioContext ctx = new AudioContext();
    static boolean audioAvailable = true;
    static Map<String,List<Consumer<AudioBuffer>>> pending = new HashMap<>();
    static Map<String,String> deferredLoads = new HashMap<>(), packStreams = new HashMap<>();
    static void ensureArmed() {}
    static void fetchAndDecode(AudioContext c,String path,Consumer<AudioBuffer> done) {done.accept(new AudioBuffer(path,1));}
    static String source;
    public static void main(String[] args) {
        bind(id -> Optional.ofNullable(source).map(Resource::new));
        for (String pack : List.of("file/user.zip","file/__mcweb_mod_assets.zip","vanilla")) {
            source = pack;
            forget();
            String expected = pack.equals("vanilla") ? "objects/ab/abcd" : "blob:" + pack;
            assert url(key).equals(expected);
            load(key,b -> { assert b.path().equals(expected); });
            assert decoded.get(key).path().equals(expected);
            if (!pack.equals("vanilla")) assert indexReads == 0;
        }
        source = null;
        forget();
        assert url(key) == null;
        var block = new AudioBuffer("pcm", 2*1024*1024);
        decoded.put("a", block);
        setLowEnd(true);
        decoded.put("b",block);
        decoded.get("a");
        decoded.put("c",block);
        assert decoded.bytes() == 16777216 && decoded.get("b") == null;
        setLowEnd(false);
        decoded.put("d",block);
        assert decoded.size() == 3;
        decoded.get("a");
        setLowEnd(true);
        assert decoded.get("a") != null && decoded.get("d") != null && decoded.size() == 2;
    }
}
""" + cache[cache.index("final class LruByteCache"):]
        with tempfile.TemporaryDirectory() as tmp:
            run_java(harness.replace("WebAudio::", "Harness::"), Path(tmp))
        library = patch("twins/net/minecraft/client/sounds/SoundBufferLibrary")
        self.assertIn("WebAudio.forget()", library)
        self.assertIn("WebAudio.bind(this.resourceProvider)", library)

    def test_options_compatibility_and_recovery(self):
        options = patch("port263/net/minecraft/client/Options")
        recovery = patch("port263/net/minecraft/client/Minecraft")
        self.assertIn("filesChanged || (!newPacks.equals(oldPacks)", options)
        self.assertIn("this.lastGoodPacks = loadingPacks", recovery)
        self.assertIn("this.retryingLastGood ? this.lastGoodPacks : ", recovery)
        self.assertIn("&& this.retryingLastGood)", recovery)
        generated = ROOT / "port263/java/net/minecraft/client/Options.java"
        if not generated.exists():
            self.skipTest("Options runtime test requires reconstructed sources")
        game = (generated.parent / "Minecraft.java").read_text(encoding="utf8")
        self.assertIn("if (isRecovery && this.retryingLastGood)", game)
        self.assertIn("this.retryingLastGood ? this.lastGoodPacks : Collections.emptyList()", game)
        harness = IMPORTS + """
class Harness {
    List<String> resourcePacks = new ArrayList<>(List.of("restored","still-incompatible","changed","missing","extra"));
    List<String> incompatibleResourcePacks = new ArrayList<>(List.of("restored","still-incompatible"));
    static class Sets {static Set<String> newLinkedHashSet() {return new LinkedHashSet<>();}}
    static Harness LOGGER = new Harness();
    void warn(String s, String id) {}
    void info(String s, String id) {}
    record Pack(String getId) {
        boolean isFixedPosition() {return false;}
        Pack getCompatibility() {return this;}
        boolean isCompatible() {return !getId.equals("still-incompatible") && !getId.equals("changed");}
    }
    static class PackRepository {
        List<Pack> packs;
        Pack getPack(String id) {return id.endsWith("missing") ? null : new Pack(id);}
        void setSelected(Set<String> ids) {packs = ids.stream().map(Pack::new).toList();}
        List<Pack> getSelectedPacks() {return packs;}
    }
    public static void main(String[] args) {
        Harness h = new Harness();
        h.loadSelectedResourcePacks(new PackRepository());
        assert h.resourcePacks.equals(List.of("restored","still-incompatible","extra"));
        assert h.incompatibleResourcePacks.equals(List.of("still-incompatible"));
    }
""" + method(generated.read_text(encoding="utf8"), "loadSelectedResourcePacks", "   ") + "\n}"
        with tempfile.TemporaryDirectory() as tmp:
            run_java(harness, Path(tmp))

    def test_modrinth_dependency_reporting_and_version_selection(self):
        result = subprocess.run(["node", "scripts/modrinth_deps_selfcheck.mjs"], cwd=ROOT,
                                text=True, capture_output=True, timeout=90)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        for case in range(1, 8):
            self.assertIn("[PASS] H%d:" % case, result.stdout)
        bridge = (WEB / "mods/ModrinthClient.java").read_text(encoding="utf8")
        self.assertIn('"missingUnresolved"', bridge)
        self.assertIn("done.accept(failures.isEmpty()", bridge)
        self.assertIn("WebMods.setEnabled(file, true)", bridge)
        self.assertNotIn("rpl.contains(slug", bridge)

    def test_shader_winner_and_nested_include_override(self):
        src = (JAVA / "com/mojang/renderpearl/frontend/shaders/BakedShaders.java").read_text(encoding="utf8")
        guard = src[src.index("private static final Pattern INCLUDE"):src.index("/** A resource pack can publish")]
        harness = IMPORTS + "import java.util.regex.*;\nclass Harness {\n" + guard.replace("BakedShaders.class", "Harness.class").replace("net.minecraft.resources.FileToIdConverter", "FileToIdConverter")
        harness += r"""
    record Identifier(String getNamespace, String getPath) {
        static Identifier tryParse(String name) {return new Identifier("minecraft", name.split(":")[1]);}
        static Identifier tryBuild(String ns, String path) {return new Identifier(ns,path);}
    }
    static class FileToIdConverter {
        final String dir, ext;
        FileToIdConverter(String dir, String ext) {this.dir = dir; this.ext = ext;}
        Identifier idToFile(Identifier id) {return new Identifier(id.getNamespace(), dir+"/"+id.getPath()+ext);}
    }
    static class ShaderType {
        String getExtension() {return ".vsh";}
        ShaderType idConverter() {return this;}
        Identifier idToFile(Identifier id) {return new Identifier(id.getNamespace(), "shaders/"+id.getPath()+".vsh");}
    }
    static String source = "#include <minecraft:outer.glsl>\nvoid main() {}";
    static String outer = "  #include <minecraft:inner.glsl>\n";
    static String inner = "float x = 1.;";
    static class WebPackResources {
        static byte[] rawAsset(String path) {
            return switch (path) {
                case "assets/minecraft/shaders/core/test.vsh" -> source.getBytes(StandardCharsets.UTF_8);
                case "assets/minecraft/shaders/include/outer.glsl" -> outer.getBytes(StandardCharsets.UTF_8);
                case "assets/minecraft/shaders/include/inner.glsl" -> inner.getBytes(StandardCharsets.UTF_8);
                default -> null;
            };
        }
    }
    static class ShaderSource {
        record CachedIncludeSource(String includeResultPtr) {}
        CachedIncludeSource getInclude(Identifier id) {return new CachedIncludeSource(id.getPath());}
    }
    static class RuntimeModShader {
        static String changed;
        static String lookupInclude(String path) {
            if (path.equals(changed)) return "float x = 2.;";
            return path.equals("inner.glsl") ? inner : outer;
        }
    }
    public static void main(String[] args) {
        String key = "minecraft:core/test|VERTEX||";
        Harness h = new Harness();
        var type = new ShaderType();
        var includes = new ShaderSource();
        assert h.matchesSource(key,source,type,includes);
        assert !h.matchesSource(key,source + "\n#error altered",type,includes);
        String unknown = "minecraft:core/unknown|VERTEX||";
        assert Harness.class.getResourceAsStream("/assets/minecraft/shaders/core/unknown.vsh") != null;
        assert !h.matchesSource(unknown,"shadowed",type,includes);
        for (String path : List.of("inner.glsl","outer.glsl")) {
            RuntimeModShader.changed = path;
            assert !h.matchesSource(key,source,type,includes);
        }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            shadow = Path(tmp) / "assets/minecraft/shaders/core/unknown.vsh"
            shadow.parent.mkdir(parents=True)
            shadow.write_text("shadowed", encoding="utf8")
            run_java(harness, Path(tmp), tmp)
        compiler = patch("twins/com/mojang/blaze3d/pipeline/GlslCompiler")
        self.assertIn("!baked.matchesSource(key, source, type, shaderSource)", compiler)
        self.assertIn("RuntimeModShader.compile", compiler)

    def test_entity_features_offline_disabled_and_running(self):
        src = (WEB / "mods/ModrinthClient.java").read_text(encoding="utf8")
        body = src[src.index("private static final String[] FEATURE_IDS"):src.index("/** Return tracked Modrinth")]
        harness = IMPORTS + "class Harness {\n" + body.replace("@Nullable ", "") + method(src, "running")
        harness += """
    interface InstallProgressListener {}
    static final List<String> requested = new ArrayList<>();
    static void resolveAndInstallInternal(String id,String slug,String title,String type,String version,String client,
            String server,InstallProgressListener progress,BiConsumer<Boolean,String> done) {
        requested.add(slug);
        done.accept(false,"Check your connection");
    }
    static class WebMods {
        static final int ENGINE_ROW_NONE = 0, ENGINE_ROW_STARTS = 1;
        static final List<InstalledMod> stored = new ArrayList<>();
        static class InstalledMod {
            String file, id, runtimeError = "", jvmRuntimeStatus = "";
            boolean enabled, jvmImpossible, jsRunning, jvmTranslated;
            InstalledMod info = this;
            InstalledMod(String id) {this.id = id; this.file = id + ".jar";}
            boolean canRunViaTranslator() {return true;}
            boolean canRunInBrowser() {return false;}
            boolean canExtractPack() {return true;}
        }
        static List<InstalledMod> listMods() {return stored;}
        static int engineRowState(InstalledMod mod, boolean active) {return mod.jvmTranslated ? ENGINE_ROW_NONE : ENGINE_ROW_STARTS;}
        static boolean isModInBootedProfile(String file,String id) {return false;}
        static boolean profileNeedsReload() {return false;}
        static void setEnabled(String file, boolean enabled) {
            for (var mod : stored) if (file.equals(mod.file)) mod.enabled = enabled;
        }
    }
    public static void main(String[] args) {
        List<String> errors = new ArrayList<>();
        int[] done = {0};
        ensureEntityFeatures(0,null,errors,() -> done[0]++);
        assert requested.equals(List.of("entitytexturefeatures","entity-model-features"));
        assert errors.size() == 2 && done[0] == 1 && entityFeatureNotice().contains("Install");
        requested.clear();
        for (String id : FEATURE_IDS) WebMods.stored.add(new WebMods.InstalledMod(id));
        enableEntityFeatures();
        ensureEntityFeatures(0,null,errors,() -> done[0]++);
        assert requested.isEmpty() && done[0] == 2;
        assert WebMods.stored.stream().allMatch(m -> m.enabled);
        assert !entityFeaturesRunning() && entityFeaturesNeedReload() && entityFeatureNotice().contains("Reload");
        WebMods.stored.get(0).jvmTranslated = true;
        assert !entityFeaturesRunning();
        WebMods.stored.get(1).jvmTranslated = true;
        assert entityFeaturesRunning() && !entityFeaturesNeedReload();
        WebMods.stored.get(1).jvmRuntimeStatus = "error";
        assert !entityFeaturesRunning();
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            run_java(harness, Path(tmp))

    def test_bootstrapped_metadata_overlays_and_file_pack_lookup(self):
        classes = ROOT / "target_teavm_263/build/classes/java/main"
        if __package__:
            from .buildlib import paths, tools
        else:
            from buildlib import paths, tools
        jar = ROOT / paths.CLIENT
        libraries = Path(tools.default_minecraft_dir()) / "libraries"
        if not (jar.exists() and libraries.is_dir() and (classes / "net/minecraft/client/web/WebPacks.class").exists()):
            self.skipTest("Requires the compiled client and launcher libraries")
        manifest = json.loads((ROOT / "patches/manifest.json").read_text(encoding="utf8"))
        cp = os.pathsep.join(map(str, [classes, jar, *(libraries / path for path in manifest["libraries"]),
            *(ROOT / paths.MAVEN).glob("org/teavm/teavm-jso*/*/*browserport.1.jar")]))
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            meta = {"pack": {"description": "Test", "min_format": 84, "max_format": 999},
                    "overlays": {"entries": [{"directory": "active", "min_format": 84, "max_format": 999},
                                             {"directory": "inactive", "min_format": 900, "max_format": 999}]}}
            fixture(base / "valid.zip", {
                r"Outer\Inner\pack.mcmeta": json.dumps(meta),
                r"Outer\Inner\assets\minecraft\sounds\click.ogg": "override",
                r"Outer\Inner\active\assets\minecraft\optifine\cem\foo.jem": "{}",
                r"Outer\Inner\inactive\assets\minecraft\optifine\emissive.properties": "suffix.emissive=_e"})
            for index, invalid in enumerate(["{", "{}", '{"pack": []}', '{"pack": {}}', json.dumps(meta) + " garbage"]):
                fixture(base / ("%d.zip" % index), {"pack.mcmeta": invalid})
            run_java(IMPORTS + """
import net.minecraft.client.web.WebPacks;
import net.minecraft.server.packs.*;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.resources.Identifier;
import net.minecraft.network.chat.Component;
class Harness {
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        // A format-12 cmap with A-C and a supplementary-plane symbol.
        var font = java.nio.ByteBuffer.allocate(80);
        font.putChar(4,(char)1).putInt(12,0x636d6170).putInt(20,28);
        font.putChar(30,(char)1).putChar(32,(char)3).putChar(34,(char)10).putInt(36,12);
        font.putChar(40,(char)12).putInt(52,2);
        font.putInt(56,65).putInt(60,67).putInt(64,5);
        font.putInt(68,0x1f308).putInt(72,0x1f308).putInt(76,12);
        var coverage = net.minecraft.client.gui.font.providers.TrueTypeGlyphProviderDefinition.class
            .getDeclaredMethod("coverage",byte[].class,String.class);
        coverage.setAccessible(true);
        var chars = (Set<?>)coverage.invoke(null,font.array(),"B");
        assert chars.equals(Set.of(65,67,0x1f308));
        var features = WebPacks.inspect(Files.readAllBytes(Path.of("valid.zip")));
        assert features.needsEmf() && !features.needsEtf();
        var supplier = new FilePackResources.FileResourcesSupplier(new File("valid.zip"));
        var info = new PackLocationInfo("test", Component.literal("Test"), PackSource.DEFAULT, Optional.empty());
        try (var pack = (PackResources)supplier.openMetadata(info)) {
            assert pack.getNamespaces(PackType.CLIENT_RESOURCES).contains("minecraft");
            var id = Identifier.parse("minecraft:sounds/click.ogg");
            try (var in = pack.getResource(PackType.CLIENT_RESOURCES, id).get()) {
                assert new String(in.readAllBytes(), StandardCharsets.UTF_8).equals("override");
            }
            Set<Identifier> listed = new HashSet<>();
            pack.listResources(PackType.CLIENT_RESOURCES, "minecraft", "sounds", (key, stream) -> listed.add(key));
            assert listed.equals(Set.of(id));
        }
        for (int i = 0; i < 5; i++) {
            try {
                WebPacks.inspect(Files.readAllBytes(Path.of(i+".zip")));
                throw new AssertionError("Malformed metadata accepted: " + i);
            } catch (IOException expected) {}
        }
    }
}
""", base, cp)


if __name__ == "__main__":
    unittest.main()
