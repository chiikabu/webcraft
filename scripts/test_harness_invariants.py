"""Offline regression cases for fixture selection, parity evidence and patch verification."""

from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import chrome_smoke_gate, dev_check, java_es5_audit
else:
    import chrome_smoke_gate
    import dev_check
    import java_es5_audit


ROOT = Path(__file__).resolve().parents[1]


class HarnessInvariants(unittest.TestCase):
    def test_tracked_mod_fixtures(self):
        tracked = {Path(p).name.removesuffix(".test.mjs") for p in dev_check.tracked_files()
                   if p.startswith(dev_check.MOD + "/") and p.endswith(".test.mjs") and p.count("/") == 2}
        included = set(dev_check.MOD_FIXTURES)
        excluded = dev_check.EXCLUDED_MOD_FIXTURES
        self.assertEqual(len(included), len(dev_check.MOD_FIXTURES))
        self.assertFalse(included.intersection(excluded))
        self.assertTrue(all(reason.strip() for reason in excluded.values()))
        self.assertEqual(tracked, included.union(excluded))

    def test_es5_tokens(self):
        for code in ("const{x}=window;", "let[a]=buf;", "a?.b", "fn?.()", "a?.[0]"):
            self.assertTrue(java_es5_audit.check_es5_script(code), code)
        for code in ("a ? .5 : 1", "a?.5:1", "obj.let[0]", "'a?.b' /* const{x} */"):
            self.assertEqual(java_es5_audit.check_es5_script(code), [], code)

    def test_smoke_gate_requires_active_audio_and_specific_console_exceptions(self):
        healthy = dict(hasCtx=True, active=True, err=0, alcErr=0, errorCount=0)
        self.assertTrue(chrome_smoke_gate._healthy_openal(healthy))
        for bad in (None, {}, dict(healthy, hasCtx=False), dict(healthy, active=False),
                    dict(healthy, err=1), dict(healthy, alcErr=1), dict(healthy, errorCount=1)):
            self.assertFalse(chrome_smoke_gate._healthy_openal(bad), bad)
        allowed = chrome_smoke_gate._allowed_console_error
        message = "Failed to load resource: the server responded with a status of 404 (Not Found)"
        self.assertTrue(allowed(message, "http://localhost/favicon.ico"))
        self.assertFalse(allowed(message, "http://localhost/engine.js"))
        self.assertFalse(allowed("unexpected 404", "http://localhost/favicon.ico"))

    def test_unavailable_media_tools_cannot_report_success(self):
        if __package__:
            from . import offline_size_selfcheck as offline
        else:
            import offline_size_selfcheck as offline
        with tempfile.TemporaryDirectory() as tmp:
            bundle = Path(tmp) / "broken.html"
            bundle.write_text("<html></html>", encoding="utf-8")
            missing = Path(tmp) / "missing"
            with patch.object(offline, "NODE_BIN", missing), patch.object(offline, "FFMPEG_BIN", missing):
                self.assertEqual(offline.probe_audio_bytes(b"")[0], "SKIP")
                with redirect_stdout(io.StringIO()) as output:
                    ok, report = offline.verify_bundle(bundle)
            self.assertFalse(ok)
            self.assertEqual(report["status"], "FAIL")
            self.assertIn("[SKIP] node --check", output.getvalue())
            self.assertNotIn("[PASS]", output.getvalue())

    def test_parity_requires_root_reports_on_each_applicable_side(self):
        subprocess.run(["node", "--input-type=module", "-e", """
            import assert from 'node:assert/strict';
            import {summarizeReport, verdictFor} from './scripts/mod_parity_harness.mjs';
            const side = {steps:{errors:[]}, reports:{root:summarizeReport({ok:true})}};
            const items = env => [{filename:'root', isRoot:true, env}];
            const good = {items:items('*'), client:side, server:side};
            for (const patch of [{fatal:'worker crashed'}, {items:[]}, {items:null},
                {client:null,server:null}, {client:null}, {server:null},
                {client:{...side,reports:{}}}, {server:{...side,reports:{root:null}}},
                {client:{...side,reports:{dep:side.reports.root}}}, {client:{fatal:'bad'}}]) {
                const result = verdictFor({...good,...patch});
                assert.equal(result.pass, false, JSON.stringify(patch));
                assert.ok(result.problems.length);
            }
            assert.equal(verdictFor({fatal:'failed before loading',items:[]}).pass,false);
            assert.equal(verdictFor(good).pass,true);
            assert.equal(verdictFor({items:items('client'),client:side}).pass,true);
            assert.equal(verdictFor({items:items('server'),server:side}).pass,true);
            assert.equal(verdictFor({items:items('*'),client:side},true).pass,true);
            assert.equal(verdictFor({items:items('server')},true).pass,false);
        """], cwd=ROOT, check=True, timeout=20)

    def test_parity_rejects_incomplete_report_counters(self):
        subprocess.run(["node", "--input-type=module", "-e", """
            import assert from 'node:assert/strict';
            import {summarizeReport, verdictFor} from './scripts/mod_parity_harness.mjs';
            const report = summarizeReport({ok:true, stubMethodCalls:1});
            const check = root => {
                const result = verdictFor({items:[{filename:'root',env:'client'}],
                    client:{steps:{errors:[]}, reports:{root}}});
                assert.equal(result.pass, false);
                assert.ok(result.problems.some(p => p.includes('incomplete report')), result.problems);
            };
            const missing = {...report};
            delete missing.stubFieldWrites;
            check(missing);
            for (const key of ['stubMethodCalls','stubStaticFields','nativeStubCalls','stubFieldReads',
                               'stubFieldWrites','mixinsUnsupported','hookSkips']) {
                for (const value of [NaN, Infinity, -1, 0.5, '0', null, Number.MAX_SAFE_INTEGER + 1]) {
                    check({...report, stubMethodCalls:0, [key]:value});
                }
            }
        """], cwd=ROOT, check=True, timeout=20)

    def test_filtered_parity_resume_preserves_other_completed_targets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            targets = {slug: {"slug": slug, "rank": rank, "items": [{"sha1": slug * 40}]}
                       for rank, slug in enumerate("ab")}
            (root / "corpus.json").write_text(json.dumps({"targets": targets}), encoding="utf-8")
            cache = root / "results.jsonl"

            def resume(*filters):
                # Missing JARs produce real, fingerprinted failure records without booting a game.
                result = subprocess.run(["node", "scripts/mod_parity_harness.mjs", "--corpus", tmp,
                                         "--out", tmp, "--resume", "--workers", "1", *filters],
                                        cwd=ROOT, capture_output=True, encoding="utf-8", timeout=30, check=True)
                report = json.loads((root / "report.json").read_text(encoding="utf-8"))
                records = [json.loads(line) for line in cache.read_text(encoding="utf-8").splitlines()]
                self.assertCountEqual([r["slug"] for r in records], ["a", "b"])
                if filters:
                    self.assertIn("resuming: 1 target(s)", result.stdout)
                    self.assertEqual([r["slug"] for r in report["results"]], ["a"])
                    self.assertEqual(report["targets"], 1)
                return next(r for r in records if r["slug"] == "b")

            previous = resume()
            self.assertEqual(resume("--only", "a"), previous)
            self.assertEqual(resume("--limit", "1"), previous)

    def test_parity_resume_requires_selected_matching_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jars = root / "jars"
            jars.mkdir()
            # Bad archives exercise the real worker fatal path without booting a game.
            items = [{"sha1": hash_char * 40, "slug": hash_char} for hash_char in "ab"]
            for item in items:
                (jars / (item["sha1"] + ".jar")).write_bytes(b"broken")
            corpus = root / "corpus.json"
            cache = root / "results.jsonl"

            def run(*args):
                return subprocess.run(["node", "scripts/mod_parity_harness.mjs", "--corpus", tmp,
                                       "--out", tmp, "--resume", "--min-pass", "1", *args],
                                      cwd=ROOT, capture_output=True, encoding="utf-8", timeout=30)

            def attempt(*args, hits=0):
                corpus.write_text(json.dumps({"targets": {"a": {"slug": "a", "items": items}}}), encoding="utf-8")
                resuming = cache.exists()
                result = run(*args)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("MOD_PARITY: 0/1", result.stdout)
                if resuming:
                    self.assertIn(f"resuming: {hits} target(s)", result.stdout)
                record = json.loads(cache.read_text(encoding="utf-8"))
                self.assertFalse(record["verdict"]["pass"])
                self.assertTrue(record["fatal"])
                return record

            first = attempt()
            first["verdict"]["pass"] = True
            cache.write_text(json.dumps(first) + "\n" + json.dumps(dict(first, slug="other")) + "\n{",
                             encoding="utf-8")
            self.assertEqual(attempt(hits=1)["fingerprint"], first["fingerprint"])
            items.reverse()
            reordered = attempt()
            self.assertNotEqual(reordered["fingerprint"], first["fingerprint"])
            (jars / (items[0]["sha1"] + ".jar")).write_bytes(b"changed")
            changed = attempt()
            self.assertNotEqual(changed["fingerprint"], reordered["fingerprint"])
            self.assertNotEqual(attempt("--no-server")["fingerprint"], changed["fingerprint"])
            corpus.write_text('{"targets":{}}', encoding="utf-8")
            self.assertNotEqual(run().returncode, 0)

    def test_committed_patch_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / "scripts"
            patches = root / "patches"
            scripts.mkdir()
            patches.mkdir()
            for name in ("source_edits.py", "verify_patches_composition.py"):
                shutil.copyfile(ROOT / "scripts" / name, scripts / name)
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            env["PYTHONDONTWRITEBYTECODE"] = "1"

            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=Fixture", "-c",
                    "user.email=fixture@example.invalid", "-c", "commit.gpgsign=false", *args],
                    env=env, cwd=root, encoding="utf-8").strip()

            def commit(text, delete, sha):
                edits = [{"start": 0, "delete": delete, "insert": text}]
                output = {"path": "Example.java", "edits": "example.json", "sha256": sha * 64}
                manifest = {"classes": {"Example": {"raw": "0" * 64, "outputs": [output]}}}
                for name, data in (("manifest", manifest), ("example", edits)):
                    (patches / (name + ".json")).write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
                git("add", "patches")
                git("commit", "-qm", sha)

            def verify(base):
                return subprocess.run([sys.executable, "scripts/verify_patches_composition.py", "--base", base],
                                      env=env, cwd=root, capture_output=True, encoding="utf-8", timeout=30)

            git("init", "-q")
            commit("base \u2601", 2, "a")
            base = git("rev-parse", "HEAD")
            commit("changed", 2, "b")
            self.assertEqual(git("diff", "HEAD", "--", "patches"), "")
            good = verify(base)
            self.assertEqual(good.returncode, 0, good.stderr)
            self.assertIn("1 modified patches double-sentinel proven", good.stdout)
            commit("leaks a deleted byte", 1, "c")
            bad = verify(base)
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn("DOUBLE-SENTINEL INVARIANCE FAILED", bad.stderr)
            self.assertNotEqual(verify("does-not-exist").returncode, 0)


if __name__ == "__main__":
    unittest.main()
