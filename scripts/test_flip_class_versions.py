"""Exercise the class flipper without the game, using the same ASM jars as Gradle."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / "scripts/fabric_bake"
EXCLUDES = ROOT / "gradle/game263/flipped-jar-excludes.txt"
MANIFEST = "META-INF/MANIFEST.MF"


def simple_class(name, major=69):
    """Minimal public class extending Object, with a four-entry constant pool."""
    def utf8(value):
        return struct.pack(">BH", 1, len(value)) + value.encode("ascii")

    return (struct.pack(">IHHH", 0xCAFEBABE, 0, major, 5)
            + utf8(name) + struct.pack(">BH", 7, 1)
            + utf8("java/lang/Object") + struct.pack(">BH", 7, 3)
            + struct.pack(">7H", 0x21, 2, 4, 0, 0, 0, 0))


def with_major(data, major):
    return data[:6] + struct.pack(">H", major) + data[8:]


def isolated_twins():
    prefix = "target_teavm_263/src/main/java/"
    manifest = json.loads((ROOT / "patches/manifest.json").read_text(encoding="utf-8"))
    return {out["path"]: out["path"][len(prefix):-len(".java")]
            for entry in manifest["classes"].values() if entry.get("isolated") is True
            for out in entry["outputs"] if out["path"].startswith(prefix) and out["path"].endswith(".java")}


class InputChecks(unittest.TestCase):
    def test_isolated_twins(self):
        twins = isolated_twins()
        self.assertTrue(twins)
        records = subprocess.check_output(
            ["git", "check-ignore", "--no-index", "-v", "-z", "--stdin"], cwd=ROOT,
            input=b"".join(path.encode("utf-8") + b"\0" for path in twins)).decode("utf-8").split("\0")
        # -v -z emits source, line number, matched pattern, path.
        ignored = {path for source, pattern, path in zip(records[::4], records[2::4], records[3::4])
                   if source == ".gitignore" and not pattern.startswith("!")}
        self.assertEqual(set(twins) - ignored, set(), "Isolated twin missing from .gitignore")

        # test_exclusions restricts this file to literals and single '*'.
        # FlipClassVersions.antPattern confines '*' to a segment, matches
        # case-sensitively and excludes children of a matched directory.
        lines = EXCLUDES.read_text(encoding="utf-8").splitlines()
        patterns = [re.escape(s).replace(r"\*", "[^/]*") for line in lines
                    if (s := line.strip()) and not s.startswith("#")]
        excluded = re.compile("(?:" + "|".join(patterns) + ")(?:/.*)?")
        for name in twins.values():
            for suffix in (".class", "$Inner$Nested.class"):
                self.assertIsNotNone(excluded.fullmatch(name + suffix), name + suffix)

    def test_exclusions(self):
        lines = EXCLUDES.read_text(encoding="utf-8").splitlines()
        patterns = [line for line in lines if line.strip() and not line.lstrip().startswith("#")]
        self.assertEqual(len(patterns), 224)
        self.assertEqual(len(set(patterns)), len(patterns))
        for pattern in patterns:
            self.assertRegex(pattern, r"^(?:\w+/)+\w+(?:\*|(?:\*|\$\*)?\.class)$")
        # Original Gradle exclude arguments, in order, joined with LF (no final newline).
        self.assertEqual(hashlib.sha256("\n".join(patterns).encode()).hexdigest(),
                         "3636981b14f1e746a5dd1b3ea63387aca310418a6a8c01cd5b95d6c425fa27b4")

    def test_class_headers(self):
        data = simple_class("example/Sample")
        self.assertEqual(data[:10], bytes.fromhex("ca fe ba be 00 00 00 45 00 05"))
        for major in (61, 68, 70, 0x1234):
            self.assertEqual(with_major(data, major), simple_class("example/Sample", major))


def find_jdk():
    for home in (os.getenv("JDK25_HOME"), os.getenv("JAVA_HOME"), None):
        path = str(Path(home) / "bin") if home else None
        javac = shutil.which("javac", path=path)
        java = shutil.which("java", path=path)
        if javac and java:
            result = subprocess.run([javac, "-version"], capture_output=True, text=True)
            version = re.search(r"javac (\d+)", result.stdout)
            if version and int(version.group(1)) >= 17:
                return javac, java
    raise unittest.SkipTest("JDK 17+ required for JVM tests (set JDK25_HOME or JAVA_HOME)")


def asm_jars():
    gradle = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle"))
    cache = gradle / "caches/modules-2/files-2.1/org.ow2.asm"
    for module in ("asm", "asm-tree"):
        jar = Path(module) / "9.10.1" / f"{module}-9.10.1.jar"
        local = Path.home() / ".m2/repository/org/ow2/asm" / jar
        found = next((cache / jar.parent).glob(f"*/{jar.name}"), local)
        if not found.is_file():
            raise unittest.SkipTest(f"Run :game263:compileDefaultMethodTool to cache {jar.name}")
        yield str(found)


class FlipClassVersionsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        javac, cls.java = find_jdk()
        jars = list(asm_jars())
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        root = Path(tmp.name)
        classes = root / "classes"
        cls.classpath = os.pathsep.join([str(classes), *jars])
        subprocess.run([javac, "-cp", os.pathsep.join(jars), "-d", classes,
                        TOOLS / "BakeDefaultMethods.java", TOOLS / "FlipClassVersions.java"], check=True)

        # Base inherits Root.f, but Leaf must call Specific.f through its direct interface.
        source = root / "Leaf.java"
        source.write_text("""
            package bridge;
            interface Root { default long f(long x) { return x; } }
            interface Specific extends Root { default long f(long x) { return x + 1; } }
            class Base implements Root {}
            class Leaf extends Base implements Specific {}
        """, encoding="utf-8")
        cls.fixtures = root / "fixtures"
        subprocess.run([javac, "--release", "17", "-d", cls.fixtures, source], check=True)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "input.jar"
        self.output = self.root / "output.jar"

    def tool(self, main, *args, success=True):
        result = subprocess.run([self.java, "-cp", self.classpath, main, *args],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        return result.stdout if success else result.stderr

    def flip(self, *args, success=True):
        return self.tool("FlipClassVersions", "--source-major", "69", "--target-major", "68",
                         *args, success=success)

    def test_stored_jar_and_versions(self):
        with zipfile.ZipFile(self.source, "w") as jar:
            for major in (69, 68, 61):
                jar.writestr(f"V{major}.class", simple_class(f"V{major}", major))
            jar.writestr("assets/ignore", b"not a class")
        args = ("--in-jar", self.source, "--out-jar", self.output)
        self.flip(*args)
        with zipfile.ZipFile(self.output) as jar:
            self.assertEqual(jar.namelist(), [MANIFEST, "V61.class", "V68.class", "V69.class"])
            self.assertEqual(jar.read(MANIFEST), b"Manifest-Version: 1.0\r\n\r\n")
            for major in (61, 68, 69):
                self.assertEqual(jar.read(f"V{major}.class"), simple_class(f"V{major}", min(major, 68)))
            for entry in jar.infolist():
                self.assertEqual(entry.compress_type, zipfile.ZIP_STORED)
                self.assertEqual(entry.date_time, (1980, 2, 1, 0, 0, 0))
        first = self.output.read_bytes()
        self.flip(*args)
        self.assertEqual(self.output.read_bytes(), first)
        with zipfile.ZipFile(self.source, "w") as jar:
            jar.writestr("Future.class", simple_class("Future", 70))
        self.assertIn("unexpected class major 70 in Future.class; expected 69",
                      self.flip(*args, success=False))
        self.assertEqual(self.output.read_bytes(), first)
        self.assertFalse(list(self.root.glob("*.part")))

    def test_exclusion_patterns(self):
        api = "net/minecraft/client/PreferredGraphicsApi"
        gui = "net/minecraft/server/gui/MinecraftServerGui"
        audio = "net/minecraft/client/sounds/JOrbisAudioStream"
        excluded = [api, api + "$1", api + "$Inner$Nested", gui, gui + "$1", gui + "Helper", audio + "Impl"]
        # Also exercise the actual Java predicate for every isolated twin.
        excluded.extend(name + suffix for name in isolated_twins().values()
                        for suffix in ("", "$1", "$Inner$Nested") if name + suffix not in excluded)
        kept = [api + "Extra", api + "Extra$1", api.lower(), "other/MinecraftServerGui", audio[:-1]]
        with zipfile.ZipFile(self.source, "w") as jar:
            for name in excluded + kept:
                jar.writestr(name + ".class", simple_class(name))
        self.flip("--in-jar", self.source, "--out-jar", self.output, "--excludes", EXCLUDES)
        with zipfile.ZipFile(self.output) as jar:
            self.assertEqual(set(jar.namelist()), {MANIFEST, *(name + ".class" for name in kept)})

    def test_bridge_before_exclusion_and_directory_cli(self):
        expected = self.root / "expected"
        shutil.copytree(self.fixtures, expected)
        leaf = expected / "bridge/Leaf.class"
        with zipfile.ZipFile(self.source, "w") as jar:
            for file in expected.rglob("*.class"):
                jar.writestr(file.relative_to(expected).as_posix(), with_major(file.read_bytes(), 69))
                file.write_bytes(with_major(file.read_bytes(), 68))
        original = leaf.read_bytes()
        report = self.tool("BakeDefaultMethods", "--report", expected)
        self.assertIn("DEFAULT_METHODS found 1 in 1 of 4 classes, 0 unbridged", report)
        self.assertEqual(leaf.read_bytes(), original)
        summary = self.tool("BakeDefaultMethods", expected)
        self.assertIn("BRIDGE bridge/Leaf.f(J)J -> bridge/Specific", summary)
        self.assertNotEqual(leaf.read_bytes(), original)
        excludes = self.root / "excludes.txt"
        excludes.write_text("  # Exclude the bridge target only\n\nbridge/Specific.class\n", encoding="utf-8")
        actual = self.flip("--in-jar", self.source, "--out-jar", self.output, "--excludes", excludes)
        self.assertEqual(actual, summary)
        with zipfile.ZipFile(self.output) as jar:
            self.assertNotIn("bridge/Specific.class", jar.namelist())
            self.assertEqual(jar.read("bridge/Leaf.class"), leaf.read_bytes())

    def test_jar_to_directory_and_unsafe_entry(self):
        output = self.root / "classes"
        with zipfile.ZipFile(self.source, "w") as jar:
            jar.writestr("pkg/Keep.class", simple_class("pkg/Keep"))
            jar.writestr("info.txt", b"ignored")
        args = ("--in-jar", self.source, "--out-dir", output)
        self.flip(*args)
        keep = output / "pkg/Keep.class"
        self.assertEqual(keep.read_bytes(), simple_class("pkg/Keep", 68))
        self.assertFalse((output / "info.txt").exists())
        with zipfile.ZipFile(self.source, "w") as jar:
            jar.writestr("../Escape.class", simple_class("Escape"))
        self.assertIn("Unsafe class entry", self.flip(*args, success=False))
        self.assertFalse((self.root / "Escape.class").exists())
        self.assertTrue(keep.exists())

    def test_directory_cleanup_and_resources(self):
        source, output = self.root / "input", self.root / "output"
        (source / "stale").mkdir(parents=True)
        stale = source / "stale/Gone.class"
        stale.write_bytes(simple_class("stale/Gone"))
        (source / "Keep.class").write_bytes(simple_class("Keep"))
        (source / "info.txt").write_bytes(b"resource")
        (source / "META-INF").mkdir()
        manifest = b"Manifest-Version: 1.0\r\nCreated-By: test\r\n\r\n"
        (source / MANIFEST).write_bytes(manifest)
        args = ("--in-dir", source, "--out-dir", output)
        self.flip(*args)
        self.assertTrue((output / "stale/Gone.class").is_file())
        keep = output / "Keep.class"
        os.utime(keep, (1000000000, 1000000000))
        before = keep.stat().st_mtime_ns
        stale.unlink()
        self.flip(*args)
        self.assertFalse((output / "stale").exists())
        self.assertEqual(keep.stat().st_mtime_ns, before)
        self.assertEqual(keep.read_bytes(), simple_class("Keep", 68))
        self.assertEqual((output / "info.txt").read_bytes(), b"resource")
        self.flip("--in-dir", source, "--out-jar", self.output)
        with zipfile.ZipFile(self.output) as jar:
            self.assertEqual(jar.read(MANIFEST), manifest)
            self.assertEqual(jar.read("info.txt"), b"resource")
            self.assertEqual(jar.read("Keep.class"), keep.read_bytes())


if __name__ == "__main__":
    unittest.main()
