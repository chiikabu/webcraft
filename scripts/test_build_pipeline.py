"""Build pipeline regression tests with tiny fixtures and no installed toolchains."""

import hashlib
import io
import json
import os
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile
from contextlib import ExitStack, redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import build
import optimize_engine
import source_edits
import stage_site
from buildlib import engine_cache, io_utils, tools


class Workspace(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.root = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.build = self.root / "build"
        self.log = self.stack.enter_context(redirect_stdout(io.StringIO()))

    def write(self, name, data=b""):
        path = self.root / name
        io_utils.write_bytes_atomic(path, data)
        return path


class Helpers(Workspace):
    def test_hashes_and_text(self):
        data = b"x" * (2 ** 20 + 3)
        path = self.write("data", data)
        self.assertEqual(build.sha(path, "sha1"), hashlib.sha1(data).hexdigest())
        self.assertEqual(io_utils.file_sha256(path), hashlib.sha256(data).hexdigest())
        io_utils.write_text_atomic(path, "caf\xe9\r\n")
        self.assertEqual(path.read_bytes(), b"caf\xc3\xa9\n")
        self.assertEqual(build.text_sha(build.read_text(path)), build.sha(path))
        path.write_bytes(b"hello\r\n")
        self.assertEqual(build.read_text(path), "hello\n")

    def test_atomic_replacement_and_stamp_recovery(self):
        path = self.write("old", b"old")
        with self.assertRaises(OSError), patch.object(os, "replace", side_effect=OSError):
            io_utils.write_bytes_atomic(path, b"new")
        self.assertEqual(list(self.root.iterdir()), [path])
        copy = self.root / "sub" / "file"
        io_utils.copy_file_atomic(path, copy)
        self.assertEqual(copy.read_bytes(), b"old")
        for data in (b"old", b'{"k":', b"\xff", b"[]"):
            path.write_bytes(data)
            self.assertEqual(io_utils.read_stamp(path), {})
        io_utils.write_stamp(path, {"z": 1, "a": 2})
        self.assertEqual(path.read_bytes(), b'{"a":2,"z":1}\n')
        self.assertEqual(io_utils.read_stamp(path), {"a": 2, "z": 1})

    def test_png(self):
        def chunk(name):
            return struct.pack(">I", 1) + name + b"X" + b"\0" * 4

        start = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR")
        data = b"".join(map(chunk, [b"PLTE", b"tRNS", b"IDAT", b"IEND"]))
        png = start + chunk(b"tEXt") + data
        self.assertEqual(io_utils.strip_png_ancillary(png), start + data)
        for malformed in (b"", png[:-1], png + b"?", b"!" + png[1:]):
            self.assertEqual(io_utils.strip_png_ancillary(malformed), malformed)

    def test_tool_precedence(self):
        explicit, env, path = (str(self.write(x)) for x in ("explicit", "env", "path"))
        cargo = self.write("cargo/bin/naga" + (".exe" if os.name == "nt" else ""))
        java = self.write("jdk/bin/java" + (".exe" if os.name == "nt" else ""))
        self.assertEqual(tools.resolve_java_tool(self.root / "jdk"), str(java))
        with patch.dict(os.environ, NAGA=env, CARGO_HOME=str(self.root / "cargo")), \
                patch("shutil.which", side_effect=lambda x: path if x == "naga" else None):
            self.assertEqual(build.find_naga(explicit), explicit)
            self.assertEqual(build.find_naga(), env)
            self.assertEqual(build.find_tool("NAGA", "naga", [explicit]), env)
            os.environ["NAGA"] = ""
            self.assertEqual(build.find_naga(), path)
            self.assertEqual(build.find_tool("NAGA", "missing", [explicit]), explicit)
            with patch("shutil.which", return_value=None):
                self.assertEqual(build.find_naga(), str(cargo))
        with patch("subprocess.run", return_value=SimpleNamespace(returncode=0, stdout="25\n")) as run:
            self.assertEqual(tools.tool_fingerprint(java, "-version")["version"], "25")
            self.assertEqual(run.call_args.args[0], [java, "-version"])

    def test_staging_inputs(self):
        # Staging's full asset packer normally imports numpy and Pillow.
        with patch.dict(sys.modules, {"asset_pack": Mock()}):
            import stage_site
        with patch.object(stage_site, "HERE", self.root), patch.object(stage_site, "naga_fingerprint", return_value="1"):
            for name in ("limg04.c", "limg05.c", "limg06.c", "uhex03.c"):
                before = stage_site._asset_pack_tag()
                self.write(name, b"changed")
                self.assertNotEqual(stage_site._asset_pack_tag(), before)
            before = stage_site._wgsl_cache_key("client", "manifest", "naga")
            self.write("webgpu_shader_audit.py", b"changed")
            self.assertNotEqual(stage_site._wgsl_cache_key("client", "manifest", "naga"), before)


class Reconstruction(Workspace):
    def setUp(self):
        super().setUp()
        self.patches = self.root / "patches"
        for key, value in (("ROOT", self.root), ("PATCHES", self.patches), ("BUILD", self.build)):
            self.stack.enter_context(patch.object(build, key, str(value)))
        jar = self.root / "client.jar"
        with zipfile.ZipFile(jar, "w") as zf:
            for family in ("p/B", "p/A", "p/C", "p/D", "p/E"):
                zf.writestr(family + ".class", family)
                zf.writestr(family + "$Nested.class", family)
            for ext in ("SF", "RSA", "DSA", "EC"):
                zf.writestr("META-INF/test." + ext, ext)
            zf.writestr("META-INF/services/x", b"ok")
        self.write("build/tools/vine.jar", b"vine")
        self.lib = self.write("libraries/a.jar", b"first")
        self.write("libraries/b.jar", b"second")
        self.manifest = {
            "minecraft": {"sha1": build.sha(jar, "sha1"), "size": jar.stat().st_size, "version": "test"},
            "decompiler": {"url": "unused/vine.jar", "sha256": io_utils.bytes_sha256(b"vine")},
            "classes": {}, "libraries": ["a.jar", "b.jar"], "jar_sources": 4,
        }
        self.texts = {}
        for name in ("p/B", "p/A", "p/D", "p/C"):
            self.family(name, isolated=name in ("p/C", "p/D"))
        self.save()
        self.inputs = build.Inputs(SimpleNamespace(minecraft_dir=self.root, jar=jar, jdk17=None, jdk25="fake"))
        self.stack.enter_context(patch.object(build, "java", return_value="java"))
        self.tool = self.stack.enter_context(patch.object(tools, "tool_fingerprint", return_value="25"))
        self.calls = []
        self.run = self.stack.enter_context(patch.object(build, "run", side_effect=self.invoke))
        self.barrier = None
        self.fail_on = None
        self.raw = self.build / "raw"
        self.out = self.root / "port263/java/p"
        self.stamp = self.build / "sources.json"

    def save(self):
        io_utils.write_stamp(self.patches / "manifest.json", self.manifest)
        if hasattr(self, "inputs"):
            self.inputs.manifest = self.manifest

    def family(self, name, isolated, suffix=""):
        raw = name + suffix + "\n"
        self.texts[name] = raw
        edits = name + ".json"
        io_utils.write_stamp(self.patches / edits, [{"start": 0, "delete": 0, "insert": "+"}])
        output = {"path": "port263/java/" + name + ".java", "edits": edits, "sha256": build.text_sha("+" + raw)}
        self.manifest["classes"][name] = {"isolated": isolated, "raw": build.text_sha(raw), "outputs": [output]}

    def invoke(self, cmd, stdout, stderr):
        self.assertIn("-Xmx4g", cmd)
        with zipfile.ZipFile(cmd[-2]) as subset:
            names = tuple(n[:-6] for n in subset.namelist() if "$" not in n)
            for name in names:
                self.assertIn(name + "$Nested.class", subset.namelist())
        self.calls.append(names)
        if len(names) == 1 and self.barrier:
            self.barrier.wait(timeout=5)
        stdout.write((" ".join(names) + "\n").encode())
        for name in names:
            if name == self.fail_on:
                raise subprocess.CalledProcessError(1, cmd)
            path = Path(cmd[-1]) / (name + ".java")
            self.write(path, self.texts[name].replace("\n", "\r\n").encode())

    def reconstruct(self, *, force=False, workers=2):
        self.calls.clear()
        self.inputs.force = force
        self.inputs.source_workers = workers
        build.step_sources(self.inputs)
        return sorted(self.calls)

    def test_cold_warm_and_force(self):
        expected = [("p/A", "p/B"), ("p/C",), ("p/D",)]
        self.assertEqual(self.reconstruct(), expected)
        self.assertEqual(self.calls[0], expected[0])
        self.assertEqual((self.out / "C.java").read_bytes(), b"+p/C\n")
        with patch("source_edits.apply_edits", side_effect=AssertionError), \
                patch("os.replace", side_effect=AssertionError):
            self.assertEqual(self.reconstruct(), [])
        self.assertIn("sources up to date (4 outputs verified)", self.log.getvalue())
        with patch("source_edits.apply_edits", wraps=source_edits.apply_edits) as replay:
            self.assertEqual(self.reconstruct(force=True), expected)
            self.assertEqual(replay.call_count, 4)

    def test_one_client_scan_and_private_subsets(self):
        with patch.object(zipfile, "ZipFile", wraps=zipfile.ZipFile) as opened:
            self.reconstruct()
        clients = [call for call in opened.call_args_list if call.args[0] == self.inputs.jar]
        self.assertEqual(len(clients), 1)
        subsets = [call.args[0][-2] for call in self.run.call_args_list]
        self.assertEqual(len(set(subsets)), 3)
        self.assertTrue(all(not Path(path).exists() for path in subsets))

    def test_parallel_matches_serial_and_log_order(self):
        self.reconstruct(workers=1)
        log = self.build / "decompile.log"
        expected = b"p/A p/B\np/C\np/D\n"
        self.assertEqual(log.read_bytes(), expected)
        outputs = {p: p.read_bytes() for p in self.out.glob("*.java")}
        for path in outputs:
            path.unlink()
        self.barrier = threading.Barrier(2)
        self.reconstruct(force=True)
        self.assertEqual(log.read_bytes(), expected)
        self.assertEqual({p: p.read_bytes() for p in outputs}, outputs)

    def test_group_invalidation(self):
        self.reconstruct()
        self.family("p/C", True, suffix=" changed")
        self.save()
        self.assertEqual(self.reconstruct(), [("p/C",)])
        self.family("p/E", False)
        self.save()
        self.assertEqual(self.reconstruct(), [("p/A", "p/B", "p/E")])
        self.manifest["classes"]["p/B"]["isolated"] = True
        self.save()
        self.assertEqual(self.reconstruct(), [("p/A", "p/E"), ("p/B",)])

    def test_jar_and_toolchain_invalidation(self):
        self.reconstruct()
        self.lib.write_bytes(b"other")
        self.assertEqual(len(self.reconstruct()), 3)
        self.inputs.manifest["libraries"].reverse()
        self.assertEqual(len(self.reconstruct()), 3)
        self.tool.return_value = "25.1"
        self.assertEqual(len(self.reconstruct()), 3)
        Path(self.inputs.jar).write_bytes(b"invalid")
        with self.assertRaisesRegex(SystemExit, "not the official"):
            self.reconstruct()
        self.assertFalse(self.calls)

    def test_edit_and_output_recovery(self):
        self.reconstruct()
        (self.out / "A.java").write_bytes(b"local")
        (self.out / "D.java").unlink()
        with patch("source_edits.apply_edits", wraps=source_edits.apply_edits) as replay:
            self.assertFalse(self.reconstruct())
            self.assertEqual(replay.call_count, 2)
        self.assertIn("locally modified", self.log.getvalue())
        for name in ("A", "D"):
            self.assertEqual((self.out / (name + ".java")).read_bytes(), ("+p/" + name + "\n").encode())
        io_utils.write_stamp(self.patches / "p/B.json", [{"start": 0, "delete": 0, "insert": "-"}])
        before = self.stamp.read_bytes()
        with self.assertRaisesRegex(SystemExit, "patch for"):
            self.reconstruct()
        self.assertEqual(self.stamp.read_bytes(), before)
        self.manifest["classes"]["p/B"]["outputs"][0]["sha256"] = build.text_sha("-p/B\n")
        self.save()
        with patch("source_edits.apply_edits", wraps=source_edits.apply_edits) as replay:
            self.assertFalse(self.reconstruct())
            self.assertEqual(replay.call_count, 1)
        self.assertEqual((self.out / "B.java").read_bytes(), b"-p/B\n")

    def test_patch_keys_without_output_changes(self):
        self.reconstruct()
        edit = self.patches / "p/B.json"
        edit.write_bytes(json.dumps(json.loads(edit.read_bytes()), indent=4).encode())
        with patch("source_edits.apply_edits", wraps=source_edits.apply_edits) as replay, \
                patch.object(build.source_cache, "write_bytes_atomic", side_effect=AssertionError):
            self.assertFalse(self.reconstruct())
            self.assertEqual(replay.call_count, 1)
            replay.reset_mock()
            with patch.object(source_edits, "__file__", str(self.write("patcher.py", b"new"))):
                self.assertFalse(self.reconstruct())
                self.assertEqual(replay.call_count, 4)

    def test_corruption(self):
        self.reconstruct()
        (self.raw / "p/C.java").write_bytes(b"\xff")
        self.assertEqual(self.reconstruct(), [("p/C",)])
        (self.raw / ".stamps/shared.json").write_bytes(b"{")
        self.assertEqual(self.reconstruct(), [("p/A", "p/B")])
        self.stamp.write_bytes(b'{"outputs":null}')
        with patch("source_edits.apply_edits", wraps=source_edits.apply_edits) as replay:
            self.assertFalse(self.reconstruct())
            self.assertEqual(replay.call_count, 4)
        self.assertFalse(self.reconstruct())

    def test_failed_decompile_publishes_nothing(self):
        self.fail_on = "p/D"
        with self.assertRaises(subprocess.CalledProcessError):
            self.reconstruct()
        self.fail_on = None
        self.texts["p/C"] = "bad raw"
        with self.assertRaisesRegex(SystemExit, "decompiled p/C"):
            self.reconstruct()
        self.assertFalse(self.stamp.exists())
        self.assertFalse(list(self.raw.rglob("*")))
        self.assertFalse(self.out.exists())

    def test_jar_stamp_and_integrity(self):
        self.reconstruct()
        self.run.reset_mock()
        def fake_javac(cmd):
            lines = Path(cmd[1][1:]).read_text(encoding="utf-8").splitlines()
            out_dir = Path(lines[lines.index("-d") + 1].strip('"'))
            io_utils.write_bytes_atomic(out_dir / "p/A.class", b"patched")

        self.run.side_effect = fake_javac
        build.step_jar(self.inputs)
        with zipfile.ZipFile(self.inputs.patched_jar) as jar:
            self.assertEqual(jar.read("p/A.class"), b"patched")
            self.assertEqual(jar.read("META-INF/services/x"), b"ok")
            self.assertFalse(any(n.startswith("META-INF/test.") for n in jar.namelist()))
        build.step_jar(self.inputs)
        self.assertEqual(self.run.call_count, 1)
        Path(self.inputs.patched_jar).write_bytes(b"truncated")
        build.step_jar(self.inputs)
        self.lib.write_bytes(b"other")
        build.step_jar(self.inputs)
        self.tool.return_value = "25.1"
        build.step_jar(self.inputs)
        (self.out / "C.java").write_bytes(b"changed")
        build.step_jar(self.inputs)
        self.assertEqual(self.run.call_count, 5)


# A valid Wasm module with one empty function and an empty import section.
MODULE = (b"\0asm\1\0\0\0\1\4\1\x60\0\0\2\1\0\3\2\1\0"
          b"\x0a\4\1\2\0\x0b")
CUSTOM = b"\0\2\1x"


class Engine(Workspace):
    def setUp(self):
        super().setUp()
        self.linked = self.root / "linked"
        self.linked_wasm = self.write("linked/classes263.wasm", MODULE)
        self.runtime = self.write("linked/classes263.wasm-runtime.js", b"first")
        self.splitter = self.write("port263/split_huge_wasm.py")
        self.optimizer = self.write("scripts/optimize_engine.py")
        self.canon = self.write("scripts/wsc03.py")
        self.cache = self.build / "engine-cache"
        self.wasm = self.build / "engine/classes263.wasm"
        self.mapping = self.wasm.with_suffix(".wasm.funcmap")
        self.stack.enter_context(patch.object(tools, "find_wasm_opt", return_value="fake"))
        self.stack.enter_context(patch("shutil.which", return_value="node"))
        self.identity = self.stack.enter_context(patch.object(tools, "tool_fingerprint", return_value="v1"))
        self.success = True
        self.calls = []

    def invoke(self, cmd):
        script, src, dst = map(Path, cmd[1:4])
        if script == self.splitter:
            self.calls.append("split")
            # Exercise the real splitter with a tiny synthetic module.
            subprocess.run([sys.executable, ROOT / "port263/split_huge_wasm.py", src, dst],
                           capture_output=True, check=True)
        else:
            self.assertEqual(script, self.optimizer)
            self.calls.append("size" if "--size" in cmd else "speed")
            dst.write_bytes(src.read_bytes() + (CUSTOM if self.success else b""))
            if self.success:
                dst.with_suffix(".wasm.funcmap").write_bytes(b"0:main\n")
            report = cmd[cmd.index("--result-json") + 1]
            io_utils.write_stamp(report, engine_cache.describe_output(dst, self.success))

    def process(self, **kwargs):
        self.calls.clear()
        engine_cache.process_engine(self.root, self.build, self.linked, self.invoke, **kwargs)
        return self.calls

    def test_warm_fast_restore_and_force(self):
        self.assertEqual(self.process(), ["split", "speed"])
        self.assertEqual(self.wasm.read_bytes(), MODULE + CUSTOM)
        self.runtime.write_bytes(b"second")
        self.assertEqual(self.process(wasm_opt=False), [])
        self.assertEqual(self.wasm.read_bytes(), MODULE)
        self.assertFalse(self.mapping.exists())
        self.assertEqual((self.wasm.parent / self.runtime.name).read_bytes(), b"second")
        self.assertEqual(self.process(), [])
        self.assertEqual(self.mapping.read_bytes(), b"0:main\n")
        self.assertEqual(self.process(force=True), ["split", "speed"])
        self.assertEqual(self.process(force=True, wasm_opt=False), ["split"])
        self.assertFalse(self.mapping.exists())

    def test_independent_keys(self):
        self.assertEqual(self.process(wasm_opt=False), ["split"])
        self.assertEqual(self.process(), ["speed"])
        self.assertEqual(self.process(size=True), ["size"])
        self.assertEqual(self.process(), [])
        self.splitter.write_bytes(b"changed")
        self.assertEqual(self.process(), ["split", "speed"])
        self.optimizer.write_bytes(b"changed")
        self.assertEqual(self.process(), ["speed"])
        self.canon.write_bytes(b"changed")
        self.assertEqual(self.process(), ["speed"])
        self.identity.return_value = "v2"
        self.assertEqual(self.process(), ["speed"])
        self.linked_wasm.write_bytes(MODULE + CUSTOM)
        self.assertEqual(self.process(), ["split", "speed"])

    def test_snapshot_isolates_concurrent_link(self):
        # Mutate the shared linked Wasm inside the splitter callback to verify
        # the cache hashed and split the snapshotted bytes, not the mutated file.
        orig_invoke = self.invoke

        def mutating_invoke(cmd, **_kwargs):
            if Path(cmd[1]).name == "split_huge_wasm.py":
                self.linked_wasm.write_bytes(MODULE + CUSTOM)
                self.runtime.write_bytes(b"mutated-runtime")
            orig_invoke(cmd)

        self.calls.clear()
        engine_cache.process_engine(self.root, self.build, self.linked, mutating_invoke, wasm_opt=False)
        self.assertEqual(self.calls, ["split"])
        self.assertEqual(self.wasm.read_bytes(), MODULE)
        self.assertEqual((self.wasm.parent / self.runtime.name).read_bytes(), b"first")

    def test_wgsl_translator_stamp_distinguishes_fast_and_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            crate = Path(tmp)
            (crate / "Cargo.toml").write_text('[package]\nname = "x"\n', encoding="utf-8")
            (crate / "Cargo.lock").write_text("version = 3\n", encoding="utf-8")
            fast_stamp = build._wgsl_translator_stamp(str(crate), wasm_opt=False, wopt_identity=None)
            rel_stamp = build._wgsl_translator_stamp(str(crate), wasm_opt=True, wopt_identity={"sha256": "aaa"})
            rel_stamp2 = build._wgsl_translator_stamp(str(crate), wasm_opt=True, wopt_identity={"sha256": "bbb"})
            self.assertNotEqual(fast_stamp, rel_stamp)
            self.assertNotEqual(rel_stamp, rel_stamp2)
            (crate / "Cargo.lock").write_text("version = 4\n", encoding="utf-8")
            lock_stamp = build._wgsl_translator_stamp(str(crate), wasm_opt=True, wopt_identity={"sha256": "aaa"})
            self.assertNotEqual(rel_stamp, lock_stamp)

    def test_naga_fingerprint_distinguishes_same_version_binaries(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = Path(tmp) / "naga-a"
            b = Path(tmp) / "naga-b"
            a.write_bytes(b"binary-a")
            b.write_bytes(b"binary-b")
            with patch.object(tools, "tool_fingerprint", side_effect=[
                {"version": "naga 30.0.1", "size": 8, "mtime": 1, "sha256": "a" * 64},
                {"version": "naga 30.0.1", "size": 8, "mtime": 1, "sha256": "b" * 64},
            ]):
                self.assertNotEqual(stage_site.naga_fingerprint(str(a)), stage_site.naga_fingerprint(str(b)))

    def test_fallback_is_retried(self):
        self.success = False
        self.assertEqual(self.process(), ["split", "speed"])
        self.assertEqual(self.process(), ["speed"])
        self.assertFalse(self.mapping.exists())
        self.assertFalse(list(self.cache.glob("optimize-*")))
        self.success = True
        self.assertEqual(self.process(), ["speed"])
        self.assertEqual(self.process(), [])
        self.success = False
        self.assertEqual(self.process(force=True), ["split", "speed"])
        self.assertFalse(self.mapping.exists())
        self.assertEqual(self.process(), ["speed"])

    def test_integrity_checks(self):
        self.process()
        split = next(self.cache.glob("split-*/classes263.wasm"))
        opt = next(self.cache.glob("optimize-*/classes263.wasm"))
        symbols = opt.with_suffix(".wasm.funcmap")
        symbols.write_bytes(b"0:oops\n")
        self.assertEqual(self.process(), ["speed"])
        symbols.unlink()
        self.assertEqual(self.process(), ["speed"])
        opt.write_bytes(MODULE + b"\0\2\1z")
        self.assertEqual(self.process(), ["speed"])
        split.write_bytes(b"")
        self.assertEqual(self.process(), ["split"])
        split.write_bytes(b"X" + MODULE[1:])
        self.assertEqual(self.process(), ["split"])
        (opt.parent / "stamp.json").write_bytes(b"{")
        self.assertEqual(self.process(), ["speed"])

    def test_oversized_function_cannot_be_published(self):
        from port263.split_huge_wasm import encode_uleb
        size = 7_000_001
        code = b"\1" + encode_uleb(size) + bytes(size)
        huge = MODULE[:8] + b"\x0a" + encode_uleb(len(code)) + code
        with self.assertRaisesRegex(ValueError, "7,000,000"):
            engine_cache.process_engine(self.root, self.build, self.linked,
                                        lambda cmd: Path(cmd[3]).write_bytes(huge), wasm_opt=False)
        self.assertFalse(self.wasm.exists())
        self.assertFalse(list(self.cache.rglob("stamp.json")))

    def test_optimizer_standalone_and_outcome(self):
        report = self.root / "report.json"
        output = self.root / "out.wasm"
        args = ["optimize_engine.py", str(self.linked_wasm), str(output), "--open-world",
                "--no-canon", "--no-traps-never-happen"]

        def binaryen(cmd, **kwargs):
            out = Path(cmd[cmd.index("-o") + 1])
            out.write_bytes(MODULE)
            symbol = next(arg.split("=", 1)[1] for arg in cmd if arg.startswith("--symbolmap="))
            Path(symbol).write_bytes(b"0:main\n")
            return SimpleNamespace(returncode=0)

        with patch.object(sys, "argv", args), patch("shutil.which", return_value=None), \
                patch("subprocess.run", return_value=SimpleNamespace(returncode=1)) as run:
            optimize_engine.main()
            self.assertEqual(output.read_bytes(), MODULE)
            self.assertFalse(report.exists())
            args.extend(["--result-json", str(report)])
            optimize_engine.main()
            self.assertEqual(io_utils.read_stamp(report), engine_cache.describe_output(output, False))
            run.side_effect = binaryen
            optimize_engine.main()
            self.assertEqual(io_utils.read_stamp(report), engine_cache.describe_output(output, True))


class CommandLine(Workspace):
    def options(self, *args):
        step = Mock()
        with patch.object(sys, "argv", ["build.py", "link", *args]), \
                patch.object(build, "Inputs", return_value=SimpleNamespace()), \
                patch.object(build, "find_naga", return_value=None), patch.dict(build.STEPS, link=step):
            build.main()
        return step.call_args.args[0]

    def test_defaults_and_fast(self):
        default = self.options()
        self.assertEqual((default.source_workers, default.wasm_opt, default.daemon, default.brotli_quality),
                         (2, True, False, 11))
        fast = self.options("--daemon", "--fast", "--source-workers", "1")
        self.assertEqual((fast.source_workers, fast.wasm_opt, fast.daemon, fast.brotli_quality),
                         (1, False, True, 4))
        self.assertFalse(self.options("--no-wasm-opt").wasm_opt)
        self.assertEqual(self.options("--brotli-quality", "9", "--fast").brotli_quality, 9)
        self.assertEqual(self.options("--fast", "--brotli-quality", "0").brotli_quality, 0)
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            self.options("--source-workers", "0")

    def test_link_daemon_and_mode(self):
        for flags, daemon, size in (([], "--no-daemon", False), (["--size", "--daemon"], "--daemon", True),
                                    (["--experiment", "compact-textures"], "--no-daemon", True)):
            options = self.options(*flags)
            options.need = lambda name: name
            options.jdk17 = "17"
            options.maven = "maven"
            options.patched_jar = str(self.write("client.jar"))
            with patch.object(build, "run") as run, patch.object(engine_cache, "process_engine") as process:
                build.step_link(options)
            self.assertIn(daemon, run.call_args.args[0])
            self.assertEqual(process.call_args.kwargs["size"], size)

    def test_fast_site_arguments(self):
        options = self.options("--fast", "--force")
        options.check_jar = Mock()
        options.need = lambda name: name
        options.jar = "client.jar"
        options.minecraft_dir = str(self.root)
        with patch.object(build, "ROOT", str(self.root)), patch.object(build, "java", return_value="java"), \
                patch.object(build, "build_wgsl_translator", return_value=None) as translator, \
                patch.object(build, "run") as run, patch.object(build, "find_naga", return_value=None):
            build.step_site(options)
        translator.assert_called_once_with(force=True, wasm_opt=False, optional=True)
        args = run.call_args.args[0]
        self.assertEqual(args[args.index("--brotli-quality") + 1], "4")
        self.assertIn("--no-cache", args)


if __name__ == "__main__":
    unittest.main()
