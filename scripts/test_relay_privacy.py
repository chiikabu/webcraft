"""Keep local relay entries out of the source tree and public build paths."""
import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import encode_relays as relays
import make_offline
import stage_site


class RelayPrivacy(unittest.TestCase):
    def setUp(self):
        self.template = Path(relays.TARGET).read_text(encoding="utf-8")
        self.assertIn("@@RELAYS-BEGIN", self.template)
        self.assertEqual(relays.current(self.template), ("", []))
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.file = self.root / "relays.local.txt"
        self.file.write_text("test.invalid?token=local-fixture\n", encoding="utf-8")
        self.entries = relays.load_file(self.file)

    def encode(self, *args):
        with patch.object(relays, "ROOT", str(self.root)), patch.object(sys, "argv", ["encode", *args]), \
                contextlib.redirect_stdout(io.StringIO()):
            return relays.main()

    def stage(self, source, no_relays=False, explicit=None):
        args = type("Args", (), {"no_relays": no_relays, "relays": explicit})
        with patch.object(stage_site, "REPO", self.root):
            script, count, _, _ = stage_site._apply_relays_to_net_js(args, source.encode())
        self.assertEqual(count, relays.count_relays(script.decode()))
        return script.decode()

    def test_encoder_uses_ignored_table_and_leaves_template_empty(self):
        self.encode("--file", str(self.file))
        self.file.unlink()
        self.assertEqual(relays.local_entries(self.root)[0], self.entries)
        staged = self.stage(self.template)
        self.assertEqual(relays.decode(*relays.current(staged)), self.entries)
        self.assertNotIn("local-fixture", staged)
        self.encode("--clear")
        self.assertEqual(relays.local_entries(self.root)[0], [])
        self.assertEqual(Path(relays.TARGET).read_text(encoding="utf-8"), self.template)

    def test_cannot_bake_into_tracked_template(self):
        # Use a temporary copy so even a regression cannot edit a tracked file.
        file = self.root / "minecraft-web-net.js"
        file.write_text(self.template, encoding="utf-8")
        with patch.object(relays, "TARGET", str(file)):
            with self.assertRaisesRegex(SystemExit, "tracked template"):
                self.encode("--target", str(file), "--file", str(self.file))
        self.assertEqual(file.read_text(encoding="utf-8"), self.template)

    def test_no_relays_excludes_local_and_previously_staged_values(self):
        private = self.stage(self.template)
        self.assertEqual(relays.count_relays(private), 1)
        for source in (self.template, private):
            self.assertEqual(relays.current(self.stage(source, True)), ("", []))
        with self.assertRaises(stage_site.StageError):
            self.stage(self.template, True, self.file)
        staged = self.root / "minecraft-web-net.js"
        for newline in ("\n", "\r\n"):
            with self.subTest(newline=newline), patch.object(make_offline, "SRC", str(self.root)), \
                    patch.object(make_offline, "_minify_inline_js", lambda s: s):
                expected = private.replace("\r\n", "\n").replace("\n", newline)
                staged.write_bytes(expected.encode("utf-8"))
                self.assertEqual(make_offline._resolve_net_js(), expected)
                self.assertEqual(relays.current(make_offline._resolve_net_js(auto_relays=False)), ("", []))

    def test_invalid_input_does_not_leak_values_to_build_logs(self):
        with self.assertRaises(SystemExit) as caught:
            relays.canonical("test.invalid?token=local-fixture&unknown=1")
        self.assertNotIn("local-fixture", str(caught.exception))
        self.assertNotIn("test.invalid", str(caught.exception))


if __name__ == "__main__":
    unittest.main()
