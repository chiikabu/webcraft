"""Discord #144. Run directly after TeaVM bootstrap with JDK17_HOME, JDK25_HOME and Node 24.

TEAVM_MAVEN can point to a read-only build/<version>/teavm/maven from another checkout.
"""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
import zipfile


if __package__:
    from .buildlib import paths
else:
    from buildlib import paths

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / "target_teavm_263"
MAVEN = Path(os.environ.get("TEAVM_MAVEN", ROOT / paths.MAVEN)).resolve()
VERSION = json.loads((ROOT / "patches/manifest.json").read_text(encoding="utf-8"))["compiler"]["version"]
VALUES = ("Double.NaN", "Double.NEGATIVE_INFINITY", "-1.0", "-0.0", "0.0", "1.0", "Double.POSITIVE_INFINITY")
OPS = ("<", "<=", ">", ">=", "==", "!=")


def fixture():
    """Keep each branch in its own method so both JVM opcodes can feed each condition."""
    methods, labels = [], []
    for kind in ("float", "double"):
        calls = []
        args = f"{kind} a, {kind} b"
        expressions = [f"a {op} b" for op in OPS]
        for bias in ("l", "g"):
            name = f"{kind[0]}cmp{bias}"
            methods.append(f"static native int {name}({args});")
            cmp = f"{name}(a, b)"
            for raw in (cmp, f"{name}(a, -0.0F)", f"{name}(Float.NaN, -1.0F)"):
                calls.append(f"System.out.println({raw});")
                labels.append(raw)
            expressions.extend(f"{cmp} {op} 0" for op in OPS)
            expressions.extend(f"0 {op} {cmp}" for op in OPS)
        for expr in expressions:
            for test in (expr, f"!({expr})"):
                name = f"branch{len(labels)}"
                methods.append(f"static int {name}({args}) {{ if ({test}) return 1; return 0; }}")
                calls.append(f"System.out.println({name}(a, b));")
                labels.append(f"{kind} {test}")
        methods.append(f"static void check({args}) {{ {' '.join(calls)} }}")
    declarations = "\n    ".join(methods)
    return f"""
public class Comparisons {{
    {declarations}

    static int boat(float sum, int count) {{
        float friction = sum / count;
        if (friction > 0.0F) return 1;
        return 0;
    }}

    static int tick(float yHeadRot, float yHeadRotO) {{
        int iterations = 0;
        while (yHeadRot - yHeadRotO < -180.0F) {{
            yHeadRotO -= 360.0F;
            iterations++;
        }}
        while (yHeadRot - yHeadRotO >= 180.0F) {{
            yHeadRotO += 360.0F;
            iterations++;
        }}
        return iterations;
    }}

    public static void main(String[] args) {{
        double[] values = {{ {', '.join(VALUES)} }};
        for (double a : values) for (double b : values) {{
            check((float) a, (float) b);
            check(a, b);
        }}
        System.out.println(boat(0, 0));
        System.out.println(boat(1, 2));
        System.out.println(tick(Float.NaN, 0));
        System.out.println(tick(-541, 0));
        System.out.println(tick(180, 0));
    }}
}}
""", labels


def artifact(name):
    return MAVEN / "org/teavm" / name / VERSION / f"{name}-{VERSION}.jar"


@unittest.skipUnless(__name__ == "__main__" or (artifact("teavm-core").is_file()
                     and os.getenv("JDK17_HOME") and os.getenv("JDK25_HOME")),
                     "requires bootstrapped TeaVM, JDK17_HOME and JDK25_HOME")
class TeaVMComparisons(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jdk = Path(os.environ.get("JDK17_HOME") or os.environ["JAVA_HOME"])
        gradle = os.environ.get("GRADLE") or ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
        paths = [str(cls.jdk), os.environ.get("JDK25_HOME", "")]
        subprocess.run([gradle, "--offline", f"-Dmaven.repo.local={MAVEN}",
                        "-Porg.gradle.java.installations.paths=" + ",".join(filter(None, paths)),
                        ":target_teavm_263:checkCompilerRuntime"], cwd=ROOT, check=True,
                       env=dict(os.environ, JAVA_HOME=str(cls.jdk)), timeout=180)

    def test_edit_hunks(self):
        # The Gradle regex can silently skip a malformed or unterminated hunk.
        edits = TARGET / "compiler-core/edits"
        core = artifact("teavm-core")
        with zipfile.ZipFile(core.with_name(core.stem + "-sources.jar")) as sources:
            for edit in edits.rglob("*.edit"):
                path = edit.relative_to(edits).with_suffix(".java")
                text = sources.read(path.as_posix()).decode()
                changes = edit.read_text(encoding="utf-8")
                hunks = re.findall(r"(?ms)^<<<<<<<\n(.*?)^=======\n(.*?)^>>>>>>>\n", changes)
                self.assertTrue(hunks, edit)
                self.assertEqual(len(hunks), changes.count("<<<<<<<"), edit)
                for before, after in hunks:
                    self.assertEqual(text.count(before), 1, edit)
                    text = text.replace(before, after)
                generated = TARGET / "build/compiler-dispatch-source" / path
                self.assertEqual(generated.read_text(encoding="utf-8"),
                                 text.replace("import com.carrotsearch.hppc.", "import org.teavm.hppc."), edit)

    def test_nan(self):
        jars = [TARGET / f"build/patched-teavm-{name}/teavm-{name}-{VERSION}-patched.jar"
                for name in ("core", "tooling")]
        jars.extend(artifact(p.name) for p in sorted((MAVEN / "org/teavm").iterdir())
                    if p.name.startswith("teavm-relocated-libs-"))
        jars.extend(artifact("teavm-" + name) for name in (
            "classlib", "interop", "platform", "jso", "jso-apis", "jso-impl",
            "metaprogramming-api", "metaprogramming-impl"))
        cp = os.pathsep.join([".", *map(str, jars)])
        with tempfile.TemporaryDirectory(dir=TARGET / "build") as tmp:
            source, labels = fixture()
            Path(tmp, "Comparisons.java").write_text(source, encoding="utf-8")
            subprocess.run([self.jdk / "bin/javac", "-cp", cp, "-d", ".", "Comparisons.java",
                            ROOT / "scripts/teavm/CompileComparisons.java"], cwd=tmp, check=True)
            java = self.jdk / "bin/java"
            subprocess.run([java, "-cp", cp, "CompileComparisons"], cwd=tmp, check=True, timeout=120)
            with zipfile.ZipFile(jars[0]) as jar:
                runtime = jar.read("org/teavm/backend/wasm/wasm-gc-runtime.js")
            Path(tmp, "run.cjs").write_bytes(runtime + b"""
TeaVM.wasmGC.load(require('fs').readFileSync('test.wasm')).then(vm => vm.exports.main([]));
""")
            expected = subprocess.check_output([java, "-cp", ".", "Comparisons"], cwd=tmp, timeout=15).splitlines()
            cases = [f"{label} for ({a}, {b})" for a in VALUES for b in VALUES for label in labels]
            cases.extend(("void boat", "grounded boat", "NaN head rotation", "negative wrap", "positive wrap"))
            self.assertEqual(len(expected), len(cases))
            self.assertEqual(expected[-5:], [b"0", b"1", b"0", b"2", b"1"])
            for target, command in (("WasmGC", ["node", "run.cjs"]),
                                    ("JS", ["node", "-e", "require('./test.cjs').main([])"])):
                with self.subTest(target=target):
                    # A regression in the unguarded rotation loop must fail instead of hanging CI.
                    actual = subprocess.check_output(command, cwd=tmp, timeout=15).splitlines()
                    for label, want, got in zip(cases, expected, actual):
                        self.assertEqual(got, want, label)
                    self.assertEqual(len(actual), len(expected))


if __name__ == "__main__":
    unittest.main()
