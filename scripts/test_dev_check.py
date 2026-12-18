"""Regression tests for fast check selection, diagnostics and packaging audits."""

from contextlib import redirect_stdout
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import dev_check, java_es5_audit as audit
else:
    import dev_check
    import java_es5_audit as audit


class DevCheckTests(unittest.TestCase):
    def test_list(self):
        output = subprocess.check_output(
            [sys.executable, dev_check.__file__, "--list"], text=True)
        self.assertEqual(output.splitlines(), [
            "py-compile", "js-syntax", "patches-composition", "java-es5-audit",
            "webgpu-selfcheck", "translator-wiring", "relay-privacy", "python-unit-tests",
            "node-selfchecks", "mod-engine-node-tests",
        ])

    def test_failure_exit_and_output_with_untracked_syntax_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / "scripts"
            scripts.mkdir()
            shutil.copyfile(dev_check.__file__, scripts / "dev_check.py")
            (scripts / "test_relay_privacy.py").write_text(
                "import sys\nprint('fixture stdout')\nprint('fixture stderr', file=sys.stderr)\n"
                "sys.exit(7)\n", encoding="utf-8")
            # Never inherit an alternate index or a hook's worktree in this fixture.
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            subprocess.run(["git", "init", "-q"], cwd=root, check=True, env=env)
            subprocess.run(["git", "-c", "core.autocrlf=false", "add", "scripts"],
                           cwd=root, check=True, env=env)
            (scripts / "test_untracked.py").write_text("syntax error!", encoding="utf-8")
            result = subprocess.run(
                [sys.executable, "scripts/dev_check.py", "--workers", "2", "--only",
                 "relay-privacy", "py-compile"], cwd=root, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertEqual(result.stderr, "")
            self.assertLess(result.stdout.index("PASS  py-compile"), result.stdout.index("FAIL  relay-privacy"))
            self.assertIn("exit 7", result.stdout)
            self.assertIn("fixture stdout", result.stdout)
            self.assertIn("fixture stderr", result.stdout)
            self.assertFalse(list(root.rglob("*.pyc")))

    def test_python_discovery(self):
        files = ["scripts/test_build_pipeline.py", "scripts/test_flip_class_versions.py",
                 "scripts/test_dev_check.py", "scripts/mod_engine/probe/example_test.py"]
        self.assertEqual(dev_check.python_tests(files + ["build/test_other.py", "scripts/other.py"]),
                         files + ["scripts.mod_engine.test_prepare", "scripts.mod_engine.test_offline"])

    def test_python3_fixtures_are_required_in_ubuntu_ci(self):
        with patch.object(shutil, "which", return_value=None), redirect_stdout(io.StringIO()) as output:
            with patch.object(os, "name", "nt"):
                local = dev_check.mod_tests(ci=False)
            with patch.object(os, "name", "posix"):
                ci = dev_check.mod_tests(ci=True)
        for name in ("class_pack", "translation_scan"):
            path = f"scripts/mod_engine/{name}.test.mjs"
            self.assertNotIn(path, local)
            self.assertIn(f"{name}.test.mjs SKIP (no python3)", output.getvalue())
            self.assertIn(path, ci)
        self.assertIn("scripts/mod_engine/campaign.test.mjs", ci)
        self.assertIn("scripts/mod_engine/game_input.test.mjs", local)
        self.assertIn("scripts/mod_engine/game_input.test.mjs", ci)
        self.assertNotIn("scripts/mod_engine/run_packs.test.mjs", ci)

    def test_missing_fixture_fails_before_execution(self):
        with self.assertRaisesRegex(RuntimeError, "Missing tracked mod-engine fixtures"):
            dev_check.run_mod_batch(["scripts/mod_engine/missing.test.mjs"], [])


class WiringTests(unittest.TestCase):
    stage = """
ENGINE_FILES = ("classes263.wasm", "classes263.wasm-runtime.js")
engine = out / "wasm-gc"
for name in ENGINE_FILES + ENGINE_DEBUG_FILES:
    shutil.copyfile(args.engine / name, engine / name)
"""
    offline = """
wasm_dir = os.path.join(SRC, "wasm-gc")
runtime_raw = read(os.path.join(wasm_dir, "classes263.wasm-runtime.js"))
"""

    def warnings(self, stage=stage, offline=offline):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "index.html").write_text(
                '<script src="wasm-gc/classes263.wasm-runtime.js"></script>', encoding="utf-8")
            (root / "minecraft-web.css").write_text("", encoding="utf-8")
            (root / "stage_site.py").write_text(stage, encoding="utf-8")
            (root / "make_offline.py").write_text(offline, encoding="utf-8")
            with patch.object(audit, "WASM_GC_DIR", root), patch.object(audit, "SCRIPTS_DIR", root):
                _, errors, warnings = audit.audit_js_and_packers(None)
            self.assertEqual(errors, [])
            return warnings

    def test_split_runtime_paths(self):
        self.assertEqual(self.warnings(), [])
        direct = 'runtime_raw = read(os.path.join(SRC, "wasm-gc", "classes263.wasm-runtime.js"))'
        self.assertEqual(self.warnings(offline=direct), [])

    def test_stage_requires_engine_file_and_destination(self):
        for stage in (self.stage.replace("classes263.wasm-runtime.js", "other.js"),
                      self.stage.replace("wasm-gc", "wrong"),
                      self.stage.replace("engine / name)", "elsewhere / name)")):
            with self.subTest(stage=stage):
                warnings = self.warnings(stage=stage + '\nhelp_text = "classes263.wasm-runtime.js"')
                self.assertEqual(warnings, [
                    "index.html script 'wasm-gc/classes263.wasm-runtime.js' not referenced in stage_site.py"])

    def test_offline_requires_runtime_under_wasm_gc(self):
        for offline in (self.offline.replace("classes263.wasm-runtime.js", "other.js"),
                        self.offline.replace("wasm-gc", "wrong")):
            with self.subTest(offline=offline):
                warnings = self.warnings(offline=offline + '\nneedle = "classes263.wasm-runtime.js"')
                self.assertEqual(warnings, [
                    "index.html script 'wasm-gc/classes263.wasm-runtime.js' not referenced in make_offline.py"])


class VersionTests(unittest.TestCase):
    def setUp(self):
        self.release = {"version": "26.3.4-rc.1", "date": "2026-12-17",
                        "changes": ["Fixed relay selection in offline builds"]}
        self.feed = {
            "schemaVersion": 1, "version": self.release["version"], "releaseDate": self.release["date"],
            "minecraftVersion": "26.3", "feedUrl": "https://example.com/feed",
            "downloadUrl": "https://example.com/download", "offlineHtmlUrl": "https://example.com/offline",
            "releases": [self.release, dict(self.release, version="26.3.4-beta.44")],
        }

    def test_prereleases(self):
        self.assertEqual(audit.validate_webcraft_version(self.feed), [])

    def test_missing_or_malformed_fields(self):
        for key, value in self.feed.items():
            with self.subTest(missing=key):
                feed = self.feed.copy()
                del feed[key]
                self.assertTrue(audit.validate_webcraft_version(feed))
            if isinstance(value, str):
                for bad in (None, 42, "  "):
                    with self.subTest(field=key, bad=bad):
                        self.assertTrue(audit.validate_webcraft_version({**self.feed, key: bad}))

    def test_bad_schema_dates_and_top_entry(self):
        for invalid in ({"schemaVersion": True}, {"schemaVersion": 2}, {"releases": []},
                        {"releases": {}}, {"releases": [None]}, {"version": "26.3.4"},
                        {"version": "26.3.99-rc-1"},
                        {"releaseDate": "20261217"}, {"releaseDate": "2026-02-30"}):
            with self.subTest(invalid=invalid):
                self.assertTrue(audit.validate_webcraft_version({**self.feed, **invalid}))

    def test_historical_entries(self):
        for invalid in ({"date": "12/17/2026"}, {"date": None}, {"version": 10},
                        {"changes": []}, {"changes": "Fixed"}, {"changes": None},
                        {"changes": ["  "]}, {"changes": ["Fixed a bug", 1]}):
            with self.subTest(invalid=invalid):
                releases = [self.release, {**self.release, **invalid}]
                self.assertTrue(audit.validate_webcraft_version(dict(self.feed, releases=releases)))


if __name__ == "__main__":
    unittest.main()
