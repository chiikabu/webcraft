"""Build pipeline regression tests with tiny fixtures and no installed toolchains."""

import gzip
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
import zlib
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
import make_offline as offline
import minecraft_xz as mx
import ogvp_v7
import serve_minecraft_web as server
import webgpu_stage_wgsl as wgsl
from buildlib import artifacts, engine_cache, io_utils, sources as source_cache, tools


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
    def test_retired_cleanup_uses_active_topology_roots(self):
        patches = self.root / "patches"
        patches.mkdir()
        raw = {"p/A": "p/A\n"}
        edits = [{"start": 0, "delete": 0, "insert": "+"}]
        io_utils.write_stamp(patches / "a.json", edits)
        output = {"path": "legacy/java/p/A.java", "edits": "a.json",
                  "sha256": io_utils.text_sha256("+p/A\n")}
        manifest = {"classes": {"p/A": {"raw": io_utils.text_sha256(raw["p/A"]),
                                           "outputs": [output]}}}
        io_utils.write_stamp(patches / "manifest.json", manifest)
        stamp = self.root / "sources.json"
        source_cache.apply_patches(manifest, raw, self.root, patches, stamp,
                                   managed_roots={"legacy/java"})
        legacy = self.root / output["path"]
        self.assertTrue(legacy.exists())
        source_cache.apply_patches({"classes": {}}, raw, self.root, patches, stamp,
                                   managed_roots={"legacy/java"})
        self.assertFalse(legacy.exists())

    def test_inline_js_minifier_discards_stale_cache_without_strict(self):
        source = '"use strict";\n(function () { return 1; }());\n'
        key = ("js", io_utils.text_sha256(source))
        stale = 'function(){return 1}'
        with patch.dict(offline._MINIFY_CACHE, {key: stale}, clear=True), \
                patch.object(offline, "_find_node", return_value=None), \
                patch.object(offline, "_minify_net_js", return_value=source + "\n") as minify:
            result = offline._minify_inline_js(source)
        self.assertIn('"use strict"', result)
        minify.assert_called_once_with(source)

    def test_glsl_minification_preserves_operator_boundaries(self):
        pairs = ("++", "--", "//", "/*", "==", "&&", "||", "<<", ">>", "^^",
                 "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "!=", "<=", ">=")
        for pair in pairs:
            with self.subTest(pair=pair):
                expression = "float f = a %s %sb; // strip me\n" % tuple(pair)
                stripped = offline.ap.strip_glsl_bytes(expression.encode()).decode()
                self.assertEqual(stripped, "float f=a%s %sb;\n" % tuple(pair))
        source = b"#define TEST(x) x - -x\n    a++ + ++b; v -/* gap */-x; a >>= 1;\n"
        self.assertEqual(offline.ap.strip_glsl_bytes(source),
                         b"#define TEST(x) x - -x\na++ + ++b;v- -x;a>>=1;\n")

    def test_png_baseline_deduplicates_before_compression(self):
        items = [(7, b"png"), (3, b"png+palette"), (1, b"png")]
        with patch.object(offline.ap, "_xz_est", side_effect=lambda data: data) as encode:
            self.assertEqual(offline.ap._png_baseline_sizes(items, 2), {7: 3, 3: 11, 1: 3})
            self.assertEqual(encode.call_count, 2)

    def test_tool_identity_survives_move_and_touch(self):
        binary = self.write("old", b"tool")
        with patch.object(subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout="v1")) as run:
            first = tools.tool_fingerprint(binary)
            other = binary.rename(self.root / "new")
            os.utime(other, (1, 1))
            self.assertEqual(first, tools.tool_fingerprint(other))
            run.return_value.stdout = "v2"
            self.assertNotEqual(first, tools.tool_fingerprint(other))
            run.return_value.stdout = "v1"
            other.write_bytes(b"edit")
            self.assertNotEqual(first, tools.tool_fingerprint(other))

    def test_shader_cache_tracks_jdk_version_and_ordered_libraries(self):
        java = self.write("jdk/java")
        meta = self.write("launcher.json", b"{}")
        libs = [self.write("a.jar", b"a"), self.write("b.jar", b"b")]
        script = self.write("bake_shaders_263.py", b"v1")
        def keys(version=b"version"):
            return stage_site._shader_cache_paths(SimpleNamespace(libraries=self.root), java, meta,
                                                  "client", version, "manifest")

        with patch.object(stage_site, "HERE", self.root), patch.object(stage_site, "library_classpath", return_value=libs), \
                patch.object(tools, "tool_fingerprint", return_value="25") as jdk:
            original = keys()
            changes = [keys(b"next")]
            jdk.return_value = "26"
            changes.append(keys())
            jdk.return_value = "25"
            libs.reverse()
            changes.append(keys())
            libs.reverse()
            libs[0].write_bytes(b"new")
            changes.append(keys())
            libs[0].write_bytes(b"a")
            script.write_bytes(b"v2")
            changes.append(keys())
            script.write_bytes(b"v1")
            meta.write_bytes(b'{"changed":true}')
            changes.append(keys())
            for bake, pipes in changes:
                self.assertNotEqual(bake, original[0])
                self.assertNotEqual(pipes, original[1])

    def test_wgsl_restage_invalidates_compressed_siblings(self):
        self.write("pipelines.json", b"[]")
        self.write("shard_meta.json", b'{"bakedSha256":"same","assetsV2":{}}')
        for name, raw in (("assets.bin", b"x"), ("assets_index.json", b'{"other":1}')):
            self.write(name, raw)
            self.write(name + ".gz", gzip.compress(raw))
        stale = [self.write(name + suffix, b"old") for suffix in (".br", ".zst")
                 for name in ("assets.bin", "assets_index.json", "shard_meta.json")]
        stale.append(self.write("shard_meta.json.gz", b"old"))

        def generate(shaders, out, *args, **kwargs):
            out.mkdir(parents=True)
            (out / "manifest.json").write_bytes(b"{}")

        with patch.object(sys, "argv", ["wgsl", "--site", str(self.root), "--naga", "fake"]), \
                patch.object(wgsl, "generate", side_effect=generate):
            wgsl.main()
        self.assertFalse(any(path.exists() for path in stale))
        meta = io_utils.read_stamp(self.root / "shard_meta.json")
        self.assertTrue(meta["hasWgsl"])
        self.assertNotIn("assetsV2", meta)
        self.assertEqual(meta["bakedSha256"], "same")
        for name, key in (("assets.bin", "assetsSha256"), ("assets_index.json", "indexSha256")):
            data = gzip.decompress((self.root / (name + ".gz")).read_bytes())
            self.assertEqual(data, (self.root / name).read_bytes())
            self.assertEqual(meta[key], io_utils.bytes_sha256(data))

    def test_hashes_and_text(self):
        data = b"x" * (2 ** 20 + 3)
        path = self.write("data", data)
        self.assertEqual(build.sha(path, "sha1"), hashlib.sha1(data).hexdigest())
        self.assertEqual(io_utils.file_sha256(path), hashlib.sha256(data).hexdigest())
        io_utils.write_text_atomic(path, "caf\xe9\r\n")
        self.assertEqual(path.read_bytes(), b"caf\xc3\xa9\n")
        self.assertEqual(io_utils.text_sha256(build.read_text(path)), build.sha(path))
        path.write_bytes(b"hello\r\n")
        self.assertEqual(build.read_text(path), "hello\n")

    def test_file_hash_reuses_unchanged_metadata_and_invalidates_edits(self):
        path = self.write("digest", b"first")
        io_utils._FILE_HASH_CACHE.clear()
        first = io_utils.file_sha256(path)
        with patch("builtins.open", side_effect=AssertionError("unchanged file was reread")):
            self.assertEqual(io_utils.file_sha256(path), first)
        path.write_bytes(b"second")
        self.assertNotEqual(io_utils.file_sha256(path), first)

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

    def test_standalone_jar_uses_launcher_metadata(self):
        jar = self.write("other/client.jar")
        args = SimpleNamespace(jar=jar, assets=self.root / "assets", version_json=None)
        profile = self.write("versions/26.4.1/26.4.1.json", b'{"id":"26.4.1"}')
        self.assertEqual(stage_site.launcher_metadata(args), ({"id": "26.4.1"}, profile))
        sibling = self.write("other/client.json", b'{}')
        self.assertEqual(stage_site.launcher_metadata(args), ({}, sibling))
        args.version_json = profile
        self.assertEqual(stage_site.launcher_metadata(args)[1], profile)
        args.version_json = self.root / "missing.json"
        with self.assertRaisesRegex(stage_site.StageError, "version JSON not found"):
            stage_site.launcher_metadata(args)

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
            "minecraft": {"sha1": build.sha(jar, "sha1"), "size": jar.stat().st_size, "version": "26.4.1"},
            "decompiler": {"url": "unused/vine.jar", "sha256": io_utils.bytes_sha256(b"vine")},
            "classes": {}, "libraries": ["a.jar", "b.jar"], "jar_sources": 4,
        }
        self.texts = {}
        for name in ("p/B", "p/A", "p/D", "p/C"):
            self.family(name, isolated=name in ("p/C", "p/D"))
        self.save()
        self.inputs = build.Inputs(SimpleNamespace(minecraft_dir=self.root, jar=jar, jdk17=None,
                                                   jdk25="fake", topology=None))
        # Keep the fixture's cache layout compact while retaining the real
        # 26.4 topology checks above.
        self.inputs.build_root = self.build
        self.inputs.patched_jar = str(self.build / "client-26.4.1-patched.jar")
        self.inputs.maven = str(self.build / "teavm/maven")
        self.stack.enter_context(patch.object(build, "java", return_value="java"))
        self.tool = self.stack.enter_context(patch.object(tools, "tool_fingerprint", return_value="25"))
        self.calls = []
        self.run = self.stack.enter_context(patch.object(build, "run", side_effect=self.invoke))
        self.barrier = None
        self.fail_on = None
        self.raw = self.build / "raw"
        self.root.joinpath("port264/java").mkdir(parents=True)
        self.root.joinpath("target_teavm_264/src/main/java").mkdir(parents=True)
        self.out = self.root / "port264/java/p"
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
        output = {"path": "port264/java/" + name + ".java", "edits": edits, "sha256": io_utils.text_sha256("+" + raw)}
        self.manifest["classes"][name] = {"isolated": isolated, "raw": io_utils.text_sha256(raw), "outputs": [output]}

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

    def test_three_patch_edits_and_tool_touch_do_not_decompile(self):
        self.tool.return_value = {"sha256": "jdk", "mtime": 1, "version": "25"}
        self.reconstruct()
        self.tool.return_value["mtime"] += 1
        for name in ("p/A", "p/B", "p/C"):
            output = self.manifest["classes"][name]["outputs"][0]
            io_utils.write_stamp(self.patches / output["edits"], [{"start": 0, "delete": 0, "insert": "-"}])
            output["sha256"] = io_utils.text_sha256("-" + name + "\n")
        self.save()
        self.assertEqual(self.reconstruct(), [])
        self.assertEqual((self.out / "C.java").read_bytes(), b"-p/C\n")
        self.tool.return_value["sha256"] = "new-jdk"
        self.assertEqual(len(self.reconstruct()), 3)

    def test_upgrade_retires_only_unchanged_sources_from_unversioned_build(self):
        self.reconstruct()
        old_stamp = self.stamp.read_bytes()
        (self.out / "D.java").write_bytes(b"local edits")
        for family in ("p/C", "p/D"):
            del self.manifest["classes"][family]
        self.save()
        self.inputs.build_root = self.build / "26.4.1"
        self.write("build/26.4.1/tools/vine.jar", b"vine")
        self.reconstruct()
        self.assertFalse((self.out / "C.java").exists())
        self.assertEqual((self.out / "D.java").read_bytes(), b"local edits")
        self.assertEqual(self.stamp.read_bytes(), old_stamp)
        self.assertEqual(len(io_utils.read_stamp(self.inputs.build_root / "sources.json")["outputs"]), 2)

    def test_retire_only_unchanged_generated_outputs(self):
        self.reconstruct()
        (self.out / "D.java").write_bytes(b"local edits")
        for family in ("p/C", "p/D"):
            del self.manifest["classes"][family]
        self.save()
        self.assertEqual(self.reconstruct(), [])
        self.assertFalse((self.out / "C.java").exists())
        self.assertEqual((self.out / "D.java").read_bytes(), b"local edits")
        self.assertEqual(len(io_utils.read_stamp(self.stamp)["outputs"]), 2)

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
        self.manifest["classes"]["p/B"]["outputs"][0]["sha256"] = io_utils.text_sha256("-p/B\n")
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


class Packaging(Workspace):
    def setUp(self):
        super().setUp()
        self.cache = self.root / "cache"
        self.stack.enter_context(patch.object(offline, "OFFLINE_CACHE", self.cache))
        self.stack.enter_context(patch.object(offline, "SRC", str(self.root)))

    def test_offline_ota_rejects_other_minecraft_target_before_signing(self):
        self.write("version.json", b'{"id":"26.4.1"}')
        self.write("webcraft-version.json", b'{"version":"26.3.3","minecraftVersion":"26.3"}')
        with patch.object(sys, "argv", ["offline", "--ota-out", str(self.root / "ota")]), \
                patch.object(offline.ota_sign, "load_signing_key") as key, \
                redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as failure:
            offline.main()
        self.assertEqual(failure.exception.code, 2)
        self.assertIn("--ota-out requires a release feed for Minecraft 26.4.1", err.getvalue())
        key.assert_not_called()

    def test_reuse_rejects_relay_changes_before_loading(self):
        for option in ("--reuse-archive", "--reuse-archive-from"):
            for flags in (["--no-relays"], ["--relays", "private"], ["--relay-file", "private"]):
                with self.subTest(option=option, flags=flags), patch.object(offline, "page_parts") as page, \
                        patch.object(sys, "argv", ["offline", option, "old.html", *flags]), \
                        redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as failure:
                    offline.main()
                self.assertEqual(failure.exception.code, 2)
                self.assertIn("cannot change packed relays", err.getvalue())
                page.assert_not_called()

    def test_shared_network_script_cache_keeps_relay_modes_separate(self):
        shared = {}
        with patch.object(offline, "_resolve_net_js", side_effect=["private", "clean"]) as resolve:
            self.assertEqual(offline._packed_net_js(None, True, shared), b"private")
            self.assertEqual(offline._packed_net_js(None, False, shared), b"clean")
            self.assertEqual(offline._packed_net_js(None, False, shared), b"clean")
            self.assertEqual(resolve.call_count, 2)

    def test_class_guard_requires_a_unique_placeholder_in_strict_mode(self):
        marker = 'const CLASS_GUARD_WASM="";'
        for source in ("no placeholder", marker + marker):
            with patch.dict(os.environ, WEBCRAFT_CLASS_GUARD="1"):
                with self.assertRaisesRegex(RuntimeError, "exactly one class guard placeholder"):
                    stage_site.inject_class_guard(source)
            with patch.dict(os.environ, WEBCRAFT_CLASS_GUARD="auto"):
                self.assertEqual(stage_site.inject_class_guard(source), source)

    def test_relay_and_class_guard_injection_precede_minification_and_obey_cache_flag(self):
        self.write("index.html", b'id="boot" __minecraftInstallWebStore ' + stage_site.ENGINE_PARTS_MARK.encode()
                   + b' ' + stage_site.TARGET_VERSION_MARK.encode())
        self.write("minecraft-web-net.js")
        translator = "minecraft-web-jvm-translator.js"
        self.write(translator, b"translator")
        self.write("minecraft_blobstore.js")
        out = self.root / "out"
        out.mkdir()
        calls = []
        def minify(node, cli, name, data, work, use_cache):
            if name == "minecraft-web-net.js":
                calls.append((data, use_cache))
            return name, data + b"-min", True
        with patch.object(stage_site, "TEMPLATES", self.root), patch.object(stage_site, "HERE", self.root), \
                patch.object(stage_site, "PAGE_FILES", ("index.html", "minecraft-web-net.js", translator)), \
                patch.object(stage_site, "UGLIFY_BIN", self.write("uglify")), patch("shutil.which", return_value="node"), \
                patch.object(stage_site, "page_images"), patch.object(stage_site, "_minify_js_one", side_effect=minify), \
                patch.object(stage_site, "inject_class_guard", return_value="embedded") as inject, \
                patch.object(stage_site, "_apply_relays_to_net_js", return_value=(b"patched", 1, "local", True)):
            for flag in (False, True):
                stage_site.stage_page(SimpleNamespace(no_cache=flag, engine=self.root), None, out, self.root)
                inject.assert_called_with("translator", cache_dir=None if flag else stage_site.STAGE_CACHE)
                self.assertEqual((out / translator).read_bytes(), b"embedded-min")
        self.assertEqual(calls, [(b"patched", True), (b"patched", False)])

    def reuse_inputs(self):
        page = {"css": "", "scripts": [], "logo": "", "icon": ""}
        self.write("version.json", b'{"id":"26.3"}')
        self.write("wasm-gc/classes263.wasm", MODULE)
        meta = {"version": "26.3", "wasmSha256": offline.sha256(MODULE), "sounds": "none",
                "profile": "fast", "experiments": ["compact-textures"], "hasStructures": True}
        rest = mx.container({"meta": io_utils.json_bytes(meta), "js_net": b"private fixture"},
                            compression="deflate-raw")[0]
        archive = {"version": "26.3", "meta": meta, "rest_packed": rest, "loader": "",
                   "wasm_packed": mx.container({"wasm": MODULE}, compression="deflate-raw")[0],
                   "experiments": meta["experiments"]}
        self.stack.enter_context(patch.object(offline, "_check_index_html"))
        self.stack.enter_context(patch.object(offline, "_minify_inline_js", side_effect=lambda s: s))
        self.stack.enter_context(patch.object(offline, "_deflate_raw_best", side_effect=lambda b: zlib.compress(b)[2:-4]))
        return page, archive

    def test_verify_archive_checks_wasm_payload_digest(self):
        page, archive = self.reuse_inputs()
        # Both the staged engine and the page match the manifest, but p-wasm holds a different valid module.
        archive["wasm_packed"] = mx.container({"wasm": MODULE[:8]}, compression="deflate-raw")[0]
        doc = offline.render("html", page, archive, "silent", html_encoding="b64")
        src = str(self.write("mismatch.html", doc.encode()))
        self.assertEqual(offline.load_archive_from_bundle(src)["meta"], archive["meta"])
        with self.assertRaisesRegex(ValueError, "p-wasm.*SHA-256"):
            offline.load_archive_from_bundle(src, verify_archive=True)

    def test_reuse_checks_packed_variant_engine_and_experiments(self):
        page, archive = self.reuse_inputs()
        meta = archive["meta"]
        doc = offline.render("html", page, archive, "silent", html_encoding="b64")
        src = str(self.write("old.html", doc.encode()))
        self.assertEqual(offline.load_archive_from_bundle(src, verify_archive=True)["meta"], meta)
        self.write("webcraft-version.json", b'{"version":"26.3.999"}')
        with self.assertRaisesRegex(ValueError, "Webcraft version"):
            offline.load_archive_from_bundle(src)
        (self.root / "webcraft-version.json").unlink()
        for flag in (["--variants", "sound"], ["--experiment", "english-only"], ["--profile", "extreme"]):
            with patch.object(offline, "page_parts", return_value=page), redirect_stderr(io.StringIO()), \
                    patch.object(sys, "argv", ["offline", "--reuse-archive", src, *flag]), \
                    self.assertRaises(SystemExit):
                offline.main()
        self.write("old.html", doc.replace("silent-exp-", "sound-exp-").encode())
        with self.assertRaisesRegex(ValueError, "variant"):
            offline.load_archive_from_bundle(src)
        self.write("old.html", doc.encode())
        self.write("wasm-gc/classes263.wasm", MODULE[:8])
        with self.assertRaisesRegex(ValueError, "engine"):
            offline.load_archive_from_bundle(src)

    def test_display_path_cross_drive_fallback(self):
        with patch.object(os.path, "relpath", side_effect=ValueError("different drives")):
            self.assertEqual(offline._display_path(r"D:\build\out.html"), r"D:\build\out.html")

    def test_no_cache_bypasses_experimental_audio_reads_and_writes(self):
        sha = "a" * 40
        src = self.write("source", b"OggS")
        old = self.write("cache/exp-audio-aac24k-m4a/" + sha + ".m4a", b"old-ftyp")
        def encode(cmd, **kwargs):
            Path(cmd[-1]).write_bytes(b"new-ftyp")
            return SimpleNamespace(returncode=0)
        with patch.object(offline, "STAGE_CACHE", self.cache), patch.object(offline, "_find_ffmpeg", return_value="fake"), \
                patch.object(subprocess, "run", side_effect=encode):
            result = offline._transcode_sfx_opus({sha: src}, "aac-audio", use_cache=False)
        self.assertEqual(result[1], b"new-ftyp")
        self.assertEqual(old.read_bytes(), b"old-ftyp")

    def test_fast_compact_language_offsets_cache_and_decoder(self):
        self.write("wasm-gc/classes263.wasm", MODULE)
        self.write("wasm-gc/classes263.wasm-runtime.js", b"function callInFiber(){}")
        self.write("version.json", b'{"id":"26.4.1"}')
        self.write("sounds.json", b'{"step":{"subtitle":"walk","sounds":["a"]}}')
        self.write("sounds_index.json", b"{}")
        self.write("objects.bin.gz", gzip.compress(b"\0"))
        self.write("objects_sha.json", b"{}")
        english = b'{ "x": "hello" }'
        french = b'{"x":"bonjour"}'
        sha = hashlib.sha1(french).hexdigest()
        self.write("launcher/assets/objects/%s/%s" % (sha[:2], sha), french)
        self.write("lang_index.json", io_utils.json_bytes({"files": {"fr_fr": sha}}))
        self.write("assets.bin.gz", gzip.compress(b"padding" + english))
        index = {"z.bin": 7, "assets/minecraft/lang/en_us.json": len(english)}
        self.write("assets_index.json.gz", gzip.compress(json.dumps(index).encode()))
        args = ["offline", "--formats", "html", "--variants", "silent", "--experiment", "compact-textures",
                "--encoding", "uutf4", "--no-cache", "--deflate-level", "3", "--zig", "fixture",
                "--minecraft-dir", str(self.root / "launcher"), "--out", str(self.root / "bundle.html")]
        store = offline.MC_OBJECTS
        with patch.object(sys, "argv", args), patch.object(offline, "_check_index_html"), \
                patch.object(offline, "page_parts", return_value={}), patch.object(offline, "render", return_value="") as render, \
                patch.object(offline, "_resolve_net_js", return_value=""), patch.object(offline, "_minify_inline_js", return_value=""), \
                patch.object(offline.build_xz_decoder, "cached", return_value=MODULE) as decoder, \
                patch.object(offline, "object_pack", wraps=offline.object_pack) as objects, \
                patch.object(offline.offline_lang, "pack_langs_container", wraps=offline.offline_lang.pack_langs_container) as pack:
            self.assertEqual(offline.main(), 0)
        self.assertEqual(store, offline.MC_OBJECTS)
        self.assertFalse(objects.call_args.kwargs["use_cache"])
        decoder.assert_called_once_with("fixture", None)
        self.assertEqual(pack.call_args.args[1], english)
        self.assertEqual(pack.call_args.kwargs["deflate_level"], 3)
        result = render.call_args.args[2]
        self.assertEqual(json.loads(result["meta"]["files"]["sounds.json"]), {"step": {"subtitle": "walk", "sounds": []}})
        rest = mx.unpack_container(result["rest_packed"])
        meta = json.loads(rest["meta"])
        self.assertEqual((meta["version"], meta["assetIndex"]), ("26.4.1", "36"))
        self.assertEqual(rest["assets"], b'{"x":"hello"}padding')
        decoded = offline.offline_lang.unpack_langs_d01(offline.offline_lang.unpack_langs_container(result["langs_packed"]))
        self.assertEqual(decoded, {"fr_fr": json.loads(french)})

    def test_stage_versioned_mod_runtime_and_offline_validation(self):
        self.write("mod/" + stage_site.MOD_ENGINE_WASM, MODULE)
        self.write("mod/engine-table.json", b"{}")
        for name in ("engine-classes.zip", "mixin-classes.zip"):
            with zipfile.ZipFile(self.root / "mod" / name, "w") as archive:
                archive.writestr("a.txt", b"a")
        runtime = self.write("site/wasm-gc/classes263.wasm-runtime.js", b"minified")
        site = self.root / "site"
        parts = stage_site.stage_mod_engine(SimpleNamespace(mod_engine=self.root / "mod", no_cache=True), site)
        self.assertEqual(parts["runtime"], "wasm-gc/" + runtime.name + "?v=" + build.sha(runtime)[:12])
        for key in ("translator", "bridge"):
            path = self.write(site / parts[key], key.encode())
            parts[key] += "?v=" + build.sha(path)[:12]
        self.write("site/index.html", b"window.__minecraftEngineParts=" + io_utils.json_bytes(parts))
        self.assertEqual(gzip.decompress(offline._collect_mod_engine(site)[1]["wasm"]), MODULE)
        runtime.write_bytes(b"stale")
        with self.assertRaisesRegex(ValueError, "runtime"):
            offline._collect_mod_engine(site)

    def test_atomic_integrity_and_swapped_records(self):
        a = artifacts.Entry(self.cache, "data", ["a"])
        b = artifacts.Entry(self.cache, "data", ["b"])
        payload = {"meta": b"hello", "audio": bytes(range(256)), "count": 3}
        a.save(payload)
        self.assertEqual(a.load(), payload)
        good = a.path.read_bytes()
        b.path.write_bytes(good)
        self.assertIsNone(b.load())
        for bad in (b"bad", good[:-1], good + b"x", good[:-1] + b"x"):
            a.path.write_bytes(bad)
            self.assertIsNone(a.load())
        with self.assertRaises(ValueError):
            a.get(lambda: payload, validate=Mock(side_effect=ValueError))
        self.assertIsNone(a.load())

    def test_verified_ogvp_hit_and_input_identity(self):
        encoder = self.write("encoder", b"v1")
        self.stack.enter_context(patch.object(ogvp_v7, "BUILD_DIR", str(self.cache)))
        compiler = self.stack.enter_context(patch.object(ogvp_v7, "_compiler_key", return_value="v1"))
        decoder = self.stack.enter_context(patch.object(ogvp_v7, "build_wasm_decoder", return_value=MODULE))
        self.stack.enter_context(patch.object(ogvp_v7, "build_native_encoder", return_value=str(encoder)))
        paths = {}
        for data in (b"a", b"b"):
            sha = hashlib.sha1(data).hexdigest()
            paths[sha] = self.write(sha, data)

        def encode(exe, items):
            self.assertEqual([sha for sha, _ in items], sorted(paths))
            return {"meta": b"OGVP7M01" + struct.pack("<III", 1, len(items), 1),
                    "audio": b"".join(blob for _, blob in items), "summary": "verified"}

        def pack(name="x"):
            return ogvp_v7.encode_ogg_pack(paths, sounds=[(name, min(paths))])

        with patch.object(ogvp_v7, "_encode_verified", side_effect=encode) as run:
            first = pack()
            paths = dict(reversed(list(paths.items())))
            self.assertEqual(pack(), first)
            run.assert_called_once()
            pack("renamed")
            encoder.write_bytes(b"v2")
            pack()
            compiler.return_value = "v2"
            pack()
            decoder.return_value = MODULE + CUSTOM
            pack()
            old = paths.pop(min(paths))
            old.write_bytes(b"c")
            paths[hashlib.sha1(b"c").hexdigest()] = old
            self.assertNotEqual(pack()[1], first[1])
            self.assertEqual(run.call_count, 6)
            old.write_bytes(b"d")
            with self.assertRaisesRegex(ValueError, "hash"):
                pack()
            self.assertEqual(run.call_count, 6)

    def test_encoder_exit_zero_without_verification_is_rejected(self):
        with patch.object(subprocess, "run", return_value=SimpleNamespace(stdout="Pass 1 done\n")):
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                ogvp_v7._encode_verified("fake", [("a" * 40, b"tone")])

    def test_lang_cache_covers_bytes_and_base_not_just_count(self):
        shared = {}
        def pack(data=b'{"x":"a"}', base=b'{"x":"X"}', preset=9):
            return offline._pack_langs_cached({"fr_fr": data}, base, shared, "extreme", preset, 6)

        with patch.object(offline.offline_lang, "pack_langs_container",
                          wraps=offline.offline_lang.pack_langs_container) as encode:
            packed = pack()
            shared.clear()
            self.assertEqual(pack(), packed)
            encode.assert_called_once()
            self.assertEqual(encode.call_args.kwargs["preset"], 6)
            pack(data=b'{"x":"b"}')
            pack(base=b'{"x":"Y"}')
            pack(preset=5)
            self.assertEqual(encode.call_count, 4)

    def test_ppmd_preserves_order_and_reuses_unchanged_members(self):
        codec = self.write("codec", b"v1")
        items = [("js_all", b"abc", 20, 64), ("index_bin", b"123", 32, 16)]
        with patch.object(mx, "_get_ppmd7_native_codec", return_value=codec), \
                patch.object(mx, "ppmd7_encode", side_effect=lambda raw, **kw: raw[::-1]) as encode:
            reference = mx.pack_ppmd7_pack(items)
            encode.reset_mock()
            for _ in range(2):
                self.assertEqual(mx.pack_ppmd7_pack(items, cache_dir=self.cache), reference)
            self.assertEqual(encode.call_count, 2)
            for item in (("js_all", b"abd", 20, 64), ("js_all", b"abc", 19, 64), ("js_all", b"abc", 20, 32)):
                mx.pack_ppmd7_pack([item, items[1]], cache_dir=self.cache)
            self.assertEqual(encode.call_count, 5)
            codec.write_bytes(b"v2")
            mx.pack_ppmd7_pack(items, cache_dir=self.cache)
            self.assertEqual(encode.call_count, 7)

    def test_extreme_wire_format_and_js_only_change(self):
        self.write("wasm-gc/classes263.wasm", MODULE)
        self.write("wasm-gc/minecraft_web_wgsl.wasm", MODULE)
        self.write("wasm-gc/classes263.wasm-runtime.js", b"function callInFiber(){}")
        self.write("version.json", b'{"id":"26.4.1"}')
        self.write("webcraft-version.json", b'{"releaseDate":"2026-12-20"}')
        self.write("sounds.json", b'{"test":{"subtitle":"name"}}')
        self.write("objects.bin.gz", gzip.compress(b"\0"))
        for name in ("sounds_index.json", "lang_index.json", "objects_sha.json"):
            self.write(name, b"{}")
        self.write("assets.bin.gz", gzip.compress(b"asset"))
        self.write("assets_index.json.gz", gzip.compress(b'{"file.bin":[0,5]}'))
        path = self.write("minecraft-web-jvm-translator.js", b"var a=1;")
        self.stack.enter_context(patch.object(offline, "_check_index_html"))
        self.stack.enter_context(patch.object(offline, "_resolve_net_js", return_value=""))
        self.stack.enter_context(patch.object(offline, "_minify_inline_js", side_effect=lambda s: s))
        self.stack.enter_context(patch.object(offline.ap, "get_js_decoder_source", return_value=""))
        self.stack.enter_context(patch.object(offline.ap, "_find_zig", return_value=None))
        self.stack.enter_context(patch.object(offline.ap, "_limg06_clang", return_value=None))
        for codec in ("get_limg04_decoder_wasm", "get_limg06_decoder_wasm"):
            self.stack.enter_context(patch.object(offline.ap, codec, return_value=MODULE))
        self.stack.enter_context(patch.object(mx, "_get_ppmd7_native_codec", return_value=self.write("codec")))
        self.stack.enter_context(patch.object(mx, "ppmd7_encode", side_effect=lambda raw, **kw: raw))
        self.stack.enter_context(patch.object(mx, "ppmd7_decode", side_effect=lambda raw, *a, **kw: raw))
        self.stack.enter_context(patch.object(offline.build_xz_decoder, "cached", return_value=MODULE))
        self.stack.enter_context(patch.dict(os.environ))
        os.environ.pop("SOURCE_DATE_EPOCH", None)
        def pack():
            return offline.build_archive("none", 9, True, "zig", profile="extreme")

        with patch.object(offline, "OFFLINE_CACHE", None):
            reference = pack()
        cold = pack()
        self.assertEqual(cold, reference)
        self.assertEqual(cold["meta"]["built"], "2026-12-20T00:00:00")
        self.assertEqual(cold["wasm_format"], "wsc05")
        wasm = mx.unpack_container(cold["wasm_packed"])
        self.assertEqual(offline.wsc05.unpack_wsc05(wasm["wsc05"]), MODULE)
        rest = mx.unpack_container(cold["rest_packed"])
        self.assertEqual(offline.wsc05.unpack_wsc05(rest["wgsl_wsc05"]), MODULE)
        self.assertEqual(mx.container(rest, 9, True, 128, "xz", True)[0], cold["rest_packed"])
        meta = offline.ap.unpack_meta_v2(rest["meta"])
        self.assertEqual((meta["version"], meta["assetIndex"]), ("26.4.1", "36"))
        self.assertEqual(meta["wsc"], "v5")
        self.assertTrue(cold["ppmd_packed"].startswith(mx.PPMD7_PACK_MAGIC))
        with patch.object(offline.wsc05, "pack_wsc05_parts", side_effect=AssertionError), \
                patch.object(offline.ap, "pack_assets_v2", side_effect=AssertionError), \
                patch.object(offline, "xz_container", side_effect=AssertionError), \
                patch.object(mx, "ppmd7_encode", side_effect=lambda raw, **kw: raw) as encode:
            self.assertEqual(pack(), cold)
            encode.assert_not_called()
            path.write_bytes(b"var a=2;")
            changed = pack()
            encode.assert_called_once()
        for key in ("wasm_packed", "rest_packed"):
            self.assertEqual(offline.sha256(changed[key]), offline.sha256(cold[key]))
        scripts = mx.unpack_archive(mx.unpack_ppmd7_pack(changed["ppmd_packed"])["js_all"])
        self.assertEqual(scripts["js_translator"], path.read_bytes())

    def test_xz_inputs_and_options(self):
        with patch.object(offline, "xz_container", wraps=mx.container) as encode:
            for entries, preset, extreme in (({"a": b"1"}, 9, True), ({"a": b"2"}, 9, True),
                                            ({"b": b"1"}, 9, True), ({"a": b"1"}, 8, True),
                                            ({"a": b"1"}, 9, False)):
                for _ in range(2):
                    data = offline._pack_xz("rest", entries, preset, extreme)
                    self.assertEqual(mx.unpack_container(data), entries)
            self.assertEqual(encode.call_count, 5)

    def test_precompress_reads_and_hashes_source_once(self):
        data = b"wasm" * 1024
        path = self.write("site/classes263.wasm", data)
        def plan(suffix, quality):
            return (lambda blob: suffix.encode() + blob), [quality]

        with patch("builtins.open", wraps=open) as opened, \
                patch.object(io_utils, "bytes_sha256", wraps=io_utils.bytes_sha256) as hashed, \
                patch.object(server, "compression_plan", side_effect=plan):
            server.precompress(path.parent, cache_dir=self.cache)
        self.assertEqual(sum(call.args[0] == str(path) for call in opened.call_args_list), 1)
        self.assertEqual(sum(call.args[0] == data for call in hashed.call_args_list), 1)
        for ext in (".gz", ".br", ".zst"):
            self.assertEqual(Path(str(path) + ext).read_bytes(), ext.encode() + data)

    def test_encoded_siblings_follow_same_priority_and_freshness(self):
        for name, shard in (("assets.bin", True), ("client.js", False)):
            raw = self.write(name, b"source")
            br = self.write(name + ".br", b"br")
            zst = self.write(name + ".zst", b"z")
            def choose():
                return server._encoded_sibling(str(raw), {"br", "zstd"}, shard=shard)
            self.assertEqual(choose()[1], "br")
            os.utime(br, (1, 1))
            self.assertEqual(choose()[1], "zstd")
            os.utime(zst, (1, 1))
            self.assertIsNone(choose())
            raw.unlink()
            if shard:
                self.assertEqual(choose()[1], "br")
            else:
                self.assertIsNone(choose())

    def test_corrupt_gzip_siblings_are_rejected(self):
        raw = self.write("index.html", b"<html>" + b"x" * 4096)
        packed = self.write("index.html.gz", b"bad-gzip")
        newer = raw.stat().st_mtime + 2
        os.utime(packed, (newer, newer))
        server._INDEX_CACHE.clear()
        server._SIBLING_VALIDATION_CACHE.clear()
        entry = server._get_cached_index(str(raw))
        self.assertNotIn("gzip", entry["siblings"])
        self.assertIsNone(server._encoded_sibling(str(raw), {"gzip"}))

        packed.write_bytes(gzip.compress(raw.read_bytes(), 9, mtime=0))
        os.utime(packed, (newer, newer))
        entry = server._get_cached_index(str(raw))
        self.assertEqual(entry["siblings"]["gzip"], packed.read_bytes())
        self.assertEqual(server._encoded_sibling(str(raw), {"gzip"})[1], "gzip")

    def test_index_cache_invalidates_same_size_rewrite(self):
        raw = self.write("index.html", b"old-content")
        server._INDEX_CACHE.clear()
        first = server._get_cached_index(str(raw))
        original_mtime = raw.stat().st_mtime
        replacement = self.write("index.html.tmp", b"new-content")
        os.utime(replacement, (original_mtime, original_mtime))
        os.replace(replacement, raw)
        second = server._get_cached_index(str(raw))
        self.assertIsNot(first, second)
        self.assertEqual(second["raw"], b"new-content")

    def test_sfx_cache_revalidates_header_and_mtime_under_lock(self):
        sha = "a" * 40
        spec = {"profile": "test", "ext": ".audio", "tag": "test", "ff_args": []}
        def valid(data):
            self.assertTrue(server._AUDIO_LOCKS[sha].locked())
            return data.startswith(b"valid")
        spec["valid"] = valid
        self.write("objects/aa/" + sha, b"original")
        cache = self.write("cache/exp-audio-test/" + sha + ".audio", b"invalid")
        def encode(cmd, **kwargs):
            Path(cmd[-1]).write_bytes(b"valid")
            return SimpleNamespace(returncode=0)
        with patch.object(server, "STAGE_CACHE", self.cache), patch.object(subprocess, "run", side_effect=encode) as run:
            self.assertEqual(server._transcode_cached_sfx(sha, self.root, spec, "fake"), str(cache))
            self.assertEqual(cache.read_bytes(), b"valid")
            self.assertEqual(server._transcode_cached_sfx(sha, self.root, spec, None), str(cache))
            os.utime(cache, (1, 1))
            self.assertIsNone(server._transcode_cached_sfx(sha, self.root, spec, None))
            run.assert_called_once()

    def test_quiet_request_logging_uses_handler_flag(self):
        handler = object.__new__(server.Handler)
        with patch.object(server.http.server.SimpleHTTPRequestHandler, "log_message") as log, \
                patch.object(sys, "argv", ["unrelated", "--quiet"]):
            handler.log_message("one")
            handler.quiet = True
            handler.log_message("two")
            log.assert_called_once_with("one")

    def test_precompress_fresh_stage_same_mtime_and_corruption(self):
        stage = self.root / "stage"
        path = self.write("stage/engine/intermediary-121.pack", b"1" * 2048)
        packed = Path(str(path) + ".gz")
        def compress():
            server.precompress(stage, cache_dir=self.cache)
            self.assertEqual(gzip.decompress(packed.read_bytes()), path.read_bytes())

        with patch.object(server, "gzip_best", wraps=server.gzip_best) as encode:
            compress()
            before = packed.read_bytes()
            packed.unlink()
            compress()
            self.assertEqual(packed.read_bytes(), before)
            encode.assert_called_once()
            path.write_bytes(b"2" * 2048)
            os.utime(path, (1, 1))
            compress()
            self.assertEqual(encode.call_count, 2)
            for file in self.cache.glob("http.gz-*"):
                file.write_bytes(b"damaged")
            compress()
            self.assertEqual(encode.call_count, 3)

    def test_brotli_quality_is_part_of_key(self):
        pack = Mock(side_effect=lambda data, quality, lgwin: bytes([quality, lgwin]) + data)
        fake = SimpleNamespace(compress=pack, __version__="1", __file__=__file__)
        with patch.dict(sys.modules, brotli=fake), patch.object(stage_site, "STAGE_CACHE", self.cache):
            for quality in (11, 11, 9):
                self.assertEqual(stage_site.br_cached(b"input", quality), bytes([quality, 24]) + b"input")
            self.assertEqual(pack.call_count, 2)
            fake.__version__ = "2"
            stage_site.br_cached(b"input", 11)
            self.assertEqual(pack.call_count, 3)

    def test_failed_7zip_compressor_falls_back_to_deterministic_gzip(self):
        with patch.object(server, "_find_7z", return_value=str(self.write("7z"))), \
                patch.object(server.subprocess, "run", side_effect=subprocess.TimeoutExpired("7z", 1)) as run:
            data = b"x" * 1000000
            plan = server.compression_plan(".gz")
            packed = server.compress_cached(data, ".gz", plan, self.cache)
            self.assertEqual(gzip.decompress(packed), data)
            self.assertEqual(server.compress_cached(data, ".gz", plan, self.cache), packed)
            self.assertEqual(run.call_count, 1)

    def test_stage_class_pack_reuses_only_matching_inputs(self):
        import mc_class_pack

        jar = self.root / "client.jar"
        args = SimpleNamespace(jar=jar, version_json=None, assets=self.root / "assets")
        out = self.root / "output"
        out.mkdir()
        with patch.object(stage_site, "STAGE_CACHE", self.cache), \
                patch.object(mc_class_pack, "build", wraps=mc_class_pack.build) as assemble:
            for i in range(2):
                with zipfile.ZipFile(jar, "w") as archive:
                    archive.writestr("unused.txt", str(i))
                stage_site.stage_class_pack(args, out, self.root)
                data = (out / "mc-classes.zip.gz").read_bytes()
                self.assertTrue(zipfile.is_zipfile(io.BytesIO(gzip.decompress(data))))
                (self.root / "mc-classes.zip").unlink()
                stage_site.stage_class_pack(args, out, self.root)
                self.assertEqual((out / "mc-classes.zip.gz").read_bytes(), data)
                self.assertEqual(assemble.call_count, i + 1)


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

    def test_wgsl_stamp_tracks_rustc_and_build_script(self):
        with patch.object(build, "find_tool", return_value="rustc"), \
                patch.object(subprocess, "check_output", return_value="rustc v1\n") as version:
            initial = build._wgsl_translator_stamp(self.root)
            self.assertEqual(version.call_args.args[0], ["rustc", "-V"])
            self.write("build.rs", b"fn main(){}")
            changed = build._wgsl_translator_stamp(self.root)
            self.assertNotEqual(initial, changed)
            version.return_value = "rustc v2\n"
            self.assertNotEqual(changed, build._wgsl_translator_stamp(self.root))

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

    def test_release_requires_verified_speed_build(self):
        self.success = False
        with self.assertRaisesRegex(ValueError, "verified -O3"):
            self.process(require_speed=True)
        self.assertFalse(self.wasm.exists())
        self.success = True
        self.assertEqual(self.process(require_speed=True), ["speed"])
        self.assertEqual(self.process(require_speed=True), [])
        with self.assertRaisesRegex(ValueError, "Binaryen"):
            self.process(require_speed=True, size=True)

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

    def test_stripping_alone_does_not_report_element_sort(self):
        output = self.root / "clean.wasm"
        self.linked_wasm.write_bytes(MODULE + CUSTOM)
        args = ["optimize_engine.py", str(self.linked_wasm), str(output), "--no-canon"]
        with patch.object(sys, "argv", args), patch.object(optimize_engine, "find_wasm_opt", return_value=None), \
                patch.object(optimize_engine, "strip_custom_sections", return_value=(MODULE, [("custom", 4)])), \
                patch.object(optimize_engine, "sort_declarative_elem", return_value=(MODULE, 1)), \
                patch.object(optimize_engine, "verify_output", return_value=(True, "", (1, 1))):
            optimize_engine.main()
        self.assertIn("stripped custom", self.log.getvalue())
        self.assertNotIn("sorted 1 declarative elem", self.log.getvalue())


class CommandLine(Workspace):
    def options(self, *args):
        step = Mock()
        with patch.object(sys, "argv", ["build.py", "link", *args]), \
                patch.object(build, "Inputs", return_value=SimpleNamespace()), \
                patch.object(build, "find_naga", return_value=None), patch.dict(build.STEPS, link=step):
            build.main()
        options = step.call_args.args[0]
        options.topology = build.BuildTopology("26.4.1")
        options.build_root = self.build
        options.site_dir = self.root / "site-26.4.1"
        options.require_topology = lambda _step: None
        return options

    def test_custom_launcher_is_shared_by_build_and_bootstrapped_checks(self):
        args = SimpleNamespace(minecraft_dir=None, jar=None, jdk17=None, jdk25=None, topology=None)
        with patch.dict(os.environ, WEBCRAFT_MINECRAFT_DIR=str(self.root)):
            self.assertEqual(Path(tools.default_minecraft_dir()), self.root)
            self.assertEqual(Path(build.Inputs(args).minecraft_dir), self.root)
            args.minecraft_dir = self.root / "explicit"
            self.assertEqual(Path(build.Inputs(args).minecraft_dir), args.minecraft_dir)

    def test_preflight_and_staging_require_the_26_4_1_asset_index(self):
        inputs = build.Inputs(SimpleNamespace(minecraft_dir=self.root, jar=None, jdk17=None, jdk25=None, topology=None))
        inputs.check_jar = Mock()
        inputs.libraries = Mock(return_value=inputs.manifest["libraries"])
        self.write("assets/indexes/34.json", b'{}')
        args = SimpleNamespace(assets=self.root / "assets", asset_index=None)
        with self.assertRaisesRegex(SystemExit, "36.json"):
            build.step_preflight(inputs)
        with self.assertRaisesRegex(stage_site.StageError, "36.json"):
            stage_site.find_asset_index(args, None)
        expected = self.write("assets/indexes/36.json", b'{}')
        build.step_preflight(inputs)
        self.assertEqual(stage_site.find_asset_index(args, None), expected)
        with self.assertRaisesRegex(stage_site.StageError, "needs asset index 36"):
            stage_site.find_asset_index(args, {"assetIndex": {"id": "34"}})

    def test_port_uses_versioned_outputs_and_existing_gradle_modules(self):
        inputs = build.Inputs(SimpleNamespace(minecraft_dir=self.root, jar=None, jdk17=None, jdk25=None, topology=None))
        self.assertEqual(inputs.manifest["minecraft"]["version"], "26.4.1")
        self.assertEqual(inputs.port_version["asset_index_id"], "36")
        self.assertEqual(inputs.topology.minecraft_line, "26.4")
        self.assertEqual(inputs.topology.game_project, "game263")
        self.assertEqual(inputs.topology.classes_name, "classes263")
        self.assertEqual(inputs.topology.baked_name, Path(stage_site.BAKE_ASSET).name)
        self.assertEqual(Path(inputs.maven), ROOT / "build/26.4.1/teavm/maven")
        self.assertEqual(Path(inputs.patched_jar), ROOT / "build/26.4.1/client-26.4.1-patched.jar")
        self.assertEqual(inputs.site_dir, str(ROOT / "site-26.4.1"))
        self.assertEqual(inputs.site_dir, offline.SRC)
        self.assertEqual(inputs.site_dir, server.WEB)
        self.assertEqual(Path(offline.ap.DEFAULT_UGLIFY), stage_site.UGLIFY_BIN)
        self.assertTrue(stage_site.UGLIFY_BIN.is_relative_to(inputs.build_root))
        inputs.require_topology("sources")

    def test_defaults_and_fast(self):
        default = self.options()
        self.assertEqual((default.source_workers, default.wasm_opt, default.daemon, default.brotli_quality,
                          default.wasm_full), (2, True, False, 11, False))
        fast = self.options("--daemon", "--fast", "--source-workers", "1")
        self.assertEqual((fast.source_workers, fast.wasm_opt, fast.daemon, fast.brotli_quality),
                         (1, False, True, 4))
        self.assertFalse(self.options("--no-wasm-opt").wasm_opt)
        self.assertTrue(self.options("--wasm-full").wasm_full)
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

    def test_link_passes_aggressive_wasm_profile(self):
        options = self.options("--wasm-full")
        options.need = lambda name: name
        options.jdk17 = "17"
        options.maven = "maven"
        options.patched_jar = str(self.write("client.jar"))
        with patch.object(build, "run") as run, patch.object(build.engine_cache, "process_engine"):
            build.step_link(options)
        self.assertIn("-Pweb264.wasmFull=true", run.call_args.args[0])

    def test_link_preserves_java_tool_options(self):
        options = self.options()
        options.need = lambda name: name
        options.jdk17 = "17"
        options.maven = "maven"
        options.patched_jar = str(self.write("client.jar"))
        with patch.dict(os.environ, {"JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=4"}, clear=False), \
                patch.object(build, "run") as run, patch.object(engine_cache, "process_engine"):
            build.step_link(options)
        self.assertEqual(run.call_args.kwargs["env"]["JAVA_TOOL_OPTIONS"],
                         "-XX:ActiveProcessorCount=4 -Xss32m")

    def test_package_orders_stage_and_extreme_html_without_gradle(self):
        info = {"version": "26.4.1", "schemaVersion": 1, "minecraftVersion": "26.4.1",
                "releases": [{"version": "26.4.1"}]}
        feed = self.write("webcraft-version.json", io_utils.json_bytes(info))
        patches = self.root / "patches"
        patches.mkdir()
        io_utils.write_stamp(patches / "manifest.json", {
            "minecraft": {"version": "26.4.1", "sha1": "", "size": 0},
            "classes": {}, "libraries": [],
        })
        self.write("port_version.json", io_utils.json_bytes({"version": "26.4.1"}))
        (self.root / "port264/java").mkdir(parents=True)
        (self.root / "target_teavm_264/src/main/java").mkdir(parents=True)
        commands = []
        def stage(inputs):
            self.assertTrue(inputs.no_relays)
            commands.append("stage")
            self.write("site-26.4.1/webcraft-version.json", feed.read_bytes())

        with patch.object(build, "ROOT", str(self.root)), patch.object(build, "PATCHES", str(patches)), \
                patch.object(build, "PORT_VERSION", str(self.root / "port_version.json")), \
                patch.object(build, "step_site", stage), \
                patch.object(server, "compression_plan", return_value=(Mock(), [])) as compression, \
                patch.object(build.engine_cache, "process_engine", side_effect=lambda *a, **kw: commands.append("engine")), \
                patch.object(build, "run", side_effect=commands.append), \
                patch.object(sys, "argv", ["build.py", "package", "--minecraft-dir", str(self.root)]):
            build.main()
            self.assertEqual(commands[:2], ["engine", "stage"])
            self.assertEqual(len(commands), 3)
            cmd = commands[2]
            self.assertEqual(cmd[cmd.index("--minecraft-dir") + 1], str(self.root))
            self.assertTrue(cmd[1].endswith("make_offline.py"))
            for option, value in (("--profile", "extreme"), ("--formats", "html"), ("--xz-preset", "9")):
                self.assertEqual(cmd[cmd.index(option) + 1], value)
            for arg in ("sound", "silent", "--no-relays"):
                self.assertIn(arg, cmd)
            compression.return_value = (None, None)
            with self.assertRaisesRegex(SystemExit, "Brotli"):
                build.main()
            info["releases"][0]["version"] = "26.4.2"
            feed.write_bytes(io_utils.json_bytes(info))
            with self.assertRaisesRegex(SystemExit, "release feed"):
                build.main()
            self.assertEqual(len(commands), 3)
            for flag in ("--fast", "--size", "--wasm-full", "--no-wasm-opt", "--experiment=english-only", "--brotli-quality=9"):
                with patch.object(sys, "argv", ["build.py", "package", flag]), \
                        redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                    build.main()

    def test_forced_compiler_rebuild(self):
        patch_file = self.write("patches/compiler.patch", b"patch")
        recipe = {"patch_sha256": build.sha(patch_file), "version": "test", "repository": "test", "commit": "abc"}
        maven_marker = self.write("build/teavm/maven/org/teavm/teavm-core/test/teavm-core-test.jar")
        stamp = self.write("build/teavm/built.txt", io_utils.json_bytes({
            **recipe, "jar_sha256": build.sha(maven_marker)
        }) + b"\n")
        inputs = SimpleNamespace(manifest={"compiler": recipe}, maven=str(stamp.parent / "maven"),
                                 build_root=self.build, force=False, need=lambda _: "java")
        with patch.object(build, "BUILD", self.build), patch.object(build, "PATCHES", patch_file.parent), \
                patch.object(build, "run") as run:
            build.step_compiler(inputs)
            run.assert_not_called()
            inputs.force = True
            build.step_compiler(inputs)
            self.assertIn("publishToMavenLocal", run.call_args.args[0])
            self.assertEqual(io_utils.read_stamp(stamp), {
                **recipe, "jar_sha256": build.sha(maven_marker)
            })
            self.assertTrue(maven_marker.is_file())

    def test_compiler_stamp_rebuilds_when_recipe_changes(self):
        patch_file = self.write("patches/compiler.patch", b"patch")
        recipe = {"patch_sha256": build.sha(patch_file), "version": "test", "repository": "test", "commit": "abc"}
        maven_marker = self.write("build/teavm/maven/org/teavm/teavm-core/test/teavm-core-test.jar", b"jar")
        stamp = self.write("build/teavm/built.txt", io_utils.json_bytes({
            **recipe, "jar_sha256": build.sha(maven_marker)
        }) + b"\n")
        inputs = SimpleNamespace(manifest={"compiler": {**recipe, "commit": "changed"}},
                                 maven=str(stamp.parent / "maven"), build_root=self.build, force=False,
                                 need=lambda _: "java")
        with patch.object(build, "BUILD", self.build), patch.object(build, "PATCHES", patch_file.parent), \
                patch.object(build, "run") as run:
            build.step_compiler(inputs)
            run.assert_called()

    def test_compiler_reuses_pinned_checkout(self):
        patch_file = self.write("patches/compiler.patch", b"patch")
        recipe = {"patch_sha256": build.sha(patch_file), "version": "test",
                  "repository": "test", "commit": "abc"}
        maven_marker = self.write("build/teavm/maven/org/teavm/teavm-core/test/teavm-core-test.jar", b"jar")
        self.write("build/teavm/source/.git/config", b"gitdir")
        inputs = SimpleNamespace(manifest={"compiler": recipe}, maven=str(self.build / "teavm" / "maven"),
                                 build_root=self.build, force=True, need=lambda _: "java")
        with patch.object(build, "BUILD", self.build), patch.object(build, "PATCHES", patch_file.parent), \
                patch.object(subprocess, "check_output", return_value="abc\n"), \
                patch.object(build, "run") as run:
            build.step_compiler(inputs)
        commands = [call.args[0] for call in run.call_args_list]
        self.assertTrue(any("reset" in command for command in commands))
        self.assertTrue(any("clean" in command for command in commands))
        self.assertFalse(any(command[:2] == ["git", "init"] for command in commands))
        self.assertFalse(any("fetch" in command for command in commands))

    def site_options(self):
        options = self.options("--fast", "--force")
        options.check_jar = Mock()
        options.need = lambda name: name
        options.jar = "client.jar"
        options.minecraft_dir = str(self.root)
        return options

    def stage(self, cmd):
        staged = Path(cmd[cmd.index("--out") + 1])
        self.assertEqual(staged.parent, self.root)
        self.assertNotEqual(staged, self.root / "site")
        for name in ("index.html", "assets.bin.gz", "assets_index.json.gz", "objects.bin.gz",
                     "wasm-gc/classes264.wasm", "wasm-gc/classes264.wasm-runtime.js"):
            (staged / name).parent.mkdir(exist_ok=True)
            (staged / name).write_bytes(b"new")
        (staged / "shard_meta.json").write_bytes(b'{"bakedSha256":"same"}')

    def test_site_preserved_on_staging_and_rename_failures(self):
        options = self.site_options()
        old = self.write("site-26.4.1/index.html", b"working")
        replace = os.replace
        with patch.object(build, "ROOT", str(self.root)), patch.object(build, "java", return_value="java"), \
                patch.object(build, "build_wgsl_translator", return_value=None), patch.object(build, "run") as run:
            run.side_effect = subprocess.CalledProcessError(1, "stage")
            with self.assertRaises(subprocess.CalledProcessError):
                build.step_site(options)
            run.side_effect = None
            with self.assertRaisesRegex(SystemExit, "incomplete staged site"):
                build.step_site(options)
            run.side_effect = self.stage
            for locked in (1, 2):
                calls = []
                def rename(src, dst):
                    calls.append((src, dst))
                    if len(calls) == locked:
                        raise PermissionError("locked")
                    replace(src, dst)
                with patch.object(os, "replace", side_effect=rename), self.assertRaises(PermissionError):
                    build.step_site(options)
                self.assertEqual(old.read_bytes(), b"working")
                self.assertEqual(list(self.root.iterdir()), [old.parent])

    def test_fast_site_arguments(self):
        options = self.site_options()
        self.write("site-26.4.1/shard_meta.json", b'{"bakedSha256":"same"}')
        warm = self.write("site-26.4.1/shader-warm.json", b"warm")
        with patch.object(build, "ROOT", str(self.root)), patch.object(build, "java", return_value="java"), \
                patch.object(build, "build_wgsl_translator", return_value=None) as translator, \
                patch.object(build, "run", side_effect=self.stage) as run, patch.object(build, "find_naga", return_value=None):
            build.step_site(options)
        self.assertEqual(warm.read_bytes(), b"warm")
        self.assertEqual((self.root / "site-26.4.1/index.html").read_bytes(), b"new")
        self.assertEqual(list(self.root.iterdir()), [warm.parent])
        translator.assert_called_once_with(force=True, wasm_opt=False, optional=True,
                                           build_root=options.build_root)
        args = run.call_args.args[0]
        self.assertEqual(args[args.index("--brotli-quality") + 1], "4")
        self.assertIn("--no-cache", args)


if __name__ == "__main__":
    unittest.main()
