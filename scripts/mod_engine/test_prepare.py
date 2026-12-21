"""Mod link selection and cache invalidation, without a game or Binaryen."""
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

from scripts.jvm_translator_selfcheck import CodeBuilder, JvmClassBuilder
from scripts.mod_engine import prepare


class PreparedClassPack(unittest.TestCase):
    def test_minecraft_constructor_sites_must_match_in_order(self):
        owner, method = prepare.MINECRAFT_INIT.split(".", 1)

        def minecraft(order):
            cls = JvmClassBuilder(owner)
            code = CodeBuilder(cls)
            code.emit(0x2a)
            code.invokespecial("java/lang/Object", "<init>", "()V")
            for name in order:
                code.invokestatic("fixture/Actions", name, "()I")
                code.emit(0x3d)  # istore_2 adds a store site between before and after
            code.emit(0xb1)
            cls.add_method(cls.ACC_PUBLIC, "<init>", method[len("<init>"):], code)
            return cls.to_bytes()

        with tempfile.TemporaryDirectory() as directory:
            table = Path(directory) / "engine-table.json"
            pack = Path(directory) / "engine-classes.zip"
            expected = [f"{prefix}Mfixture/Actions.{name}()I"
                        for name in ("one", "two") for prefix in ("B", "S", "A")]
            table.write_text(json.dumps({"sites": {prepare.MINECRAFT_INIT: ["web$site0(I)V", *expected]}}),
                             encoding="utf-8")
            def write_pack(order):
                with zipfile.ZipFile(pack, "w") as archive:
                    archive.writestr("port/classes.json", json.dumps({owner: [[method], [], {}, 0]}))
                    archive.writestr(owner + ".class", minecraft(["one", "two"]))
                    archive.writestr("port/" + owner + ".class", minecraft(order))

            write_pack(["one", "two"])
            prepare._check_class_pack(pack, table)
            # A correct vanilla copy must not mask a stale port with just as many sites.
            write_pack(["two", "one"])
            with self.assertRaisesRegex(ValueError, r"Minecraft\.<init>.*site 0"):
                prepare._check_class_pack(pack, table)


class JavaPackCache(unittest.TestCase):
    def test_independent_inputs_corruption_and_validation_on_hits(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(prepare, "REPO", Path(directory)):
            root = Path(directory)
            def fixture(name):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(str(name).encode())
                return path

            args = SimpleNamespace(jdk=root / "jdk", jar=fixture("client.jar"))
            release = fixture("jdk/release")
            fixture("jdk/lib/modules")
            fixture("patches/manifest.json")
            browser = fixture("classes/test/Browser.class")
            game, table = fixture("flipped.jar"), fixture("engine-table.json")
            lib, mixin = fixture("game.jar"), fixture("asm-test.jar")
            runs = []

            def run(*cmd, **kwargs):
                if "-d" in cmd:
                    dest = cmd[cmd.index("-d") + 1]
                    runs.append(dest.name)
                    fixture(dest / "org/test/Helper.class")
                elif "--out" in cmd:
                    name = Path(cmd[1]).stem
                    runs.append(name)
                    if name == "mixin_pack":
                        self.assertTrue((cmd[cmd.index("--classes") + 1] / "org/test/Helper.class").is_file())
                    cmd[cmd.index("--out") + 1].write_bytes(name.encode())
                elif "JdkStubs" in cmd:
                    runs.append("stubs")
                    for path in cmd[-2:]:
                        path.write_bytes(b"stub")
                elif "JdkNames" in cmd:
                    runs.append("names")
                    cmd[-1].write_bytes(b"names")
                elif "Ported" in cmd:
                    runs.append("ported")
                    kwargs["stdout"].write(b"edits")
                elif "PortPack" in cmd:
                    runs.append("port-pack")
                    cmd[-4].write_bytes(b"pack")
                else:
                    self.assertEqual(cmd[1].name, "ranges.py")
                    cmd[-1].write_bytes(b"ranges")

            def build():
                runs.clear()
                with tempfile.TemporaryDirectory(dir=root) as work:
                    prepare._prepare_packs(args, Path(work), root / "classes", game, table, [mixin], [lib])
                    self.assertEqual((Path(work) / "engine-classes.zip").read_bytes(), b"engine_pack")
                return list(runs)

            with patch.object(prepare, "run", run), patch.object(prepare, "_check_class_pack") as check:
                cold = build()
                self.assertIn("mixin_pack", cold)
                self.assertIn("engine_pack", cold)
                self.assertEqual(build(), [])
                self.assertEqual(check.call_count, 2)
                for path in (table, lib, args.jar, game, browser, mixin, release):
                    path.write_bytes(path.read_bytes() + b"!")
                    if path in (table, lib):
                        self.assertEqual(build(), ["engine_pack"])
                    elif path in (mixin, release):
                        self.assertEqual(build(), cold)
                    else:
                        self.assertEqual(build(), ["ported", "port-pack", "engine_pack"])
                    self.assertEqual(build(), [])
                for path in (root / "build/mod-engine-cache").glob("engine-classes-*"):
                    path.write_bytes(b"bad")
                self.assertEqual(build(), ["engine_pack"])
                check.side_effect = ValueError("site mismatch")
                with self.assertRaisesRegex(ValueError, "site mismatch"):
                    build()
                self.assertFalse(runs)


class PreparedModule(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "classes263m.wasm"
        self.source.write_bytes(b"\0asm" + bytes(50))
        self.tool = self.root / "wasm-opt"
        self.tool.write_bytes(b"binaryen")
        self.out = self.root / "output"
        self.out.mkdir()
        self.module = self.out / self.source.name
        self.symbols = self.module.with_suffix(".wasm.funcmap")
        self.stamp = self.module.with_suffix(".wasm.sha256")

    def build(self, tool):
        with tempfile.TemporaryDirectory(dir=self.root) as directory:
            prepare._prepare_module(self.source, self.out, Path(directory), tool)

    def optimizer(self, *cmd):
        self.assertEqual(cmd[3], self.source)
        self.assertIn("--no-traps-never-happen", cmd)
        self.assertNotIn("--size", cmd)
        cmd[4].write_bytes(b"\0asmshort")
        cmd[4].with_suffix(".wasm.funcmap").write_bytes(b"0:method")

    def test_reuse_requires_exact_module_tool_output_and_map(self):
        with patch.object(prepare, "run", side_effect=self.optimizer) as optimize:
            self.build(self.tool)
            self.build(self.tool)
            self.assertEqual(optimize.call_count, 1)
            self.assertEqual(self.module.read_bytes(), b"\0asmshort")
            self.assertEqual(self.source.read_bytes(), b"\0asm" + bytes(50))
            for path in (self.tool, self.source, self.module, self.symbols, self.stamp):
                optimize.reset_mock()
                path.write_bytes(path.read_bytes() + b"mutation")
                self.build(self.tool)
                self.build(self.tool)
                optimize.assert_called_once()
            self.build(None)
            self.assertEqual(self.module.read_bytes(), self.source.read_bytes())
            self.assertFalse(self.symbols.exists())
            self.assertFalse(self.stamp.exists())

    def test_restore_after_switching_outputs_and_reject_corruption(self):
        cache = self.root / "cache"
        def cached():
            with tempfile.TemporaryDirectory(dir=self.root) as directory:
                prepare._prepare_module(self.source, self.out, Path(directory), self.tool, cache)
        with patch.object(prepare, "run", side_effect=self.optimizer) as optimize:
            cached()
            self.build(None)
            cached()
            self.assertEqual(self.module.read_bytes(), b"\0asmshort")
            self.assertEqual(self.symbols.read_bytes(), b"0:method")
            optimize.assert_called_once()
            self.build(None)
            next(cache.glob("mod-opt-*")).write_bytes(b"truncated")
            cached()
            self.assertEqual(optimize.call_count, 2)
            self.tool.write_bytes(b"other Binaryen")
            cached()
            self.assertEqual(optimize.call_count, 3)

    def test_failed_or_larger_result_never_cached(self):
        def candidate(*cmd):
            cmd[4].write_bytes(self.source.read_bytes() + b"more")
            cmd[4].with_suffix(".wasm.funcmap").write_bytes(b"0:method")

        with patch.object(prepare, "run", side_effect=candidate):
            self.build(self.tool)
        self.assertEqual(self.module.read_bytes(), self.source.read_bytes())
        self.assertFalse(self.stamp.exists())
        with patch.object(prepare, "run", side_effect=lambda *cmd: cmd[4].write_bytes(b"no-symbols")):
            self.build(self.tool)
        self.assertEqual(self.module.read_bytes(), self.source.read_bytes())
        self.assertFalse(self.stamp.exists())

    def test_output_cannot_replace_teavm_source(self):
        self.out = self.root
        with self.assertRaisesRegex(ValueError, "separate"):
            self.build(None)
        self.assertTrue(self.source.exists())
