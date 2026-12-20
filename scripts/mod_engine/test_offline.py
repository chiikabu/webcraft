"""Offline packaging checks on small synthetic stage files, without game assets."""

import base64
import gzip
import hashlib
import json
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from mod_engine import offline


class EnginePayload(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.site = Path(tmp.name)
        self.files = {
            "wasm": ("wasm-gc/classes263m.wasm", b"\0asm\x01\0\0\0"),
            "translator": ("minecraft-web-jvm-translator.js", b"translator"),
            "bridge": ("minecraft-web-jvm-bridge.js", b"bridge"),
            "classes": ("engine/engine-classes.wcp.gz", offline.MAGIC + b"classes"),
            "mixins": ("engine/mixin-classes.wcp.gz", offline.MAGIC + b"mixins"),
            "table": ("engine/engine-table.json.gz", b'{"chunk":256}'),
            "fabric": ("engine/fabric-api.jar", b"test-archive"),
        }
        self.parts = {"sizes": {}, "runtime": "wasm-gc/classes263.wasm-runtime.js",
                      "simd": "minecraft-web-simd-kernels.js"}
        for key, (filename, raw) in self.files.items():
            data = raw
            if filename.endswith(".gz"):
                self.parts["sizes"][key] = len(raw)
                data = gzip.compress(raw)
            tag = hashlib.sha256(raw if key == "table" else data).hexdigest()[:12]
            if key == "wasm":
                engine = tag
            if filename.endswith(".gz"):
                tag = engine + "-" + tag
            self.parts[key] = filename + "?v=" + tag
            path = self.site / filename
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(data)

    def write_page(self, value):
        (self.site / "index.html").write_text("window.__minecraftEngineParts = " + value + ";")

    def test_no_engine(self):
        # Even a stale engine directory must not activate a vanilla stage.
        self.write_page("null")
        self.assertIsNone(offline.collect(self.site))

    def test_round_trip(self):
        for minified in (True, False):
            for fabric in (True, False):
                parts = self.parts.copy()
                if not fabric:
                    del parts["fabric"]
                literal = json.dumps(parts, separators=(",", ":"))
                if minified:
                    literal = re.sub(r'"([a-z]+)":', r"\1:", literal)
                self.write_page(literal)
                meta, result = offline.collect(self.site)
                info = json.loads(meta)
                self.assertTrue(info.pop("cacheTag"))
                self.assertEqual(info, {"sizes": parts["sizes"], "fabric": fabric})
                self.assertEqual(set(result), {"classes", "mixins", "wasm", "table"} | ({"fabric"} if fabric else set()))
                for key, data in result.items():
                    self.assertIsInstance(data, bytes)
                    self.assertEqual(data if key == "fabric" else gzip.decompress(data), self.files[key][1])

    def test_engine_cache_distinguishes_equal_size_builds(self):
        self.write_page(json.dumps(self.parts))
        original = json.loads(offline.collect(self.site)[0])
        for key in ("classes", "mixins", "table", "fabric"):
            filename, data = self.files[key]
            changed = data[:-2] + bytes([data[-2] ^ 1]) + data[-1:]
            packed = gzip.compress(changed) if filename.endswith(".gz") else changed
            path = self.site / filename
            before = path.read_bytes()
            path.write_bytes(packed)
            tag = hashlib.sha256(changed if key == "table" else packed).hexdigest()[:12]
            self.write_page(json.dumps({**self.parts, key: self.parts[key][:-12] + tag}))
            updated = json.loads(offline.collect(self.site)[0])
            self.assertEqual(original["sizes"], updated["sizes"])
            self.assertNotEqual(original.get("cacheTag"), updated.get("cacheTag"), key)
            path.write_bytes(before)

    def test_reproducible_archive_timestamp(self):
        import make_offline as bundle
        with patch.dict(bundle.os.environ, {"SOURCE_DATE_EPOCH": "172801"}):
            self.assertEqual(bundle._archive_timestamp(), "1970-01-03T00:00:01")

    def test_skip_second_pass_over_dense_release_scripts(self):
        import make_offline as bundle
        dense = b"const s=`" + (b"a" * 8192 + b"\n") * 40 + b"`;"
        source = b"function example() {\n    return 1;\n}\n" * 8000
        with patch.object(bundle, "_minify_inline_js", return_value="min") as compress:
            self.assertIs(bundle._maybe_minify_js_bytes(dense), dense)
            compress.assert_not_called()
            self.assertEqual(bundle._maybe_minify_js_bytes(source), b"min")
            compress.assert_called_once()

    def test_only_reuse_matching_module(self):
        path = self.site / self.files["wasm"][0]
        module = path.read_bytes() + bytes(4096)
        valid = gzip.compress(module, compresslevel=9, mtime=123)
        fallback = gzip.compress(module, compresslevel=6, mtime=0)
        for sidecar in (valid, valid[:-1], valid + bytes(5), b"garbage",
                        gzip.compress(module + b"more"), gzip.compress(b"old")):
            path.with_suffix(".wasm.gz").write_bytes(sidecar)
            self.assertEqual(offline._compress_module(path, module), valid if sidecar == valid else fallback)

    def test_packed_page_transports(self):
        import make_offline as bundle
        self.write_page(json.dumps(self.parts))
        engine = offline.collect(self.site)
        page = {"css": "", "logo": "", "icon": "", "scripts": [], "mod_engine": engine}
        raw = self.files["wasm"][1]
        archive = {"version": "fixture", "meta": {"wasmSha256": hashlib.sha256(raw).hexdigest()},
                   "loader": base64.b64encode(raw).decode("ascii"), "wasm_packed": raw, "rest_packed": b"test"}
        # Avoid optional minifiers and the native codec on this tiny fixture.
        with patch.object(bundle, "_minify_inline_js", lambda s: s), \
                patch.object(bundle, "_pack_p_boot", lambda slots: "AA=="):
            for fmt, encoding in (("html", "uutf4"), ("xhtml", "xutf3"), ("html", "b64")):
                for has_loader in (True, False):
                    doc = bundle.render(fmt, page, dict(archive, loader=archive["loader"] if has_loader else ""),
                                        "test", html_encoding=encoding, xml_encoding=encoding, zig=None)
                    for name, expected in engine[1].items():
                        payload, enc = bundle._extract_script_payload_with_enc(doc, "p-engine-" + name)
                        self.assertEqual(enc, encoding if has_loader else "b64")
                        self.assertEqual(bundle._decode_payload_text(payload, enc), expected)

    def test_stale_or_external_parts(self):
        for key in self.files:
            self.write_page(json.dumps({**self.parts, key: self.parts[key] + "0"}))
            with self.assertRaisesRegex(ValueError, "mismatched"):
                offline.collect(self.site)
        for bad in ["../file", "https://example.invalid/classpack"]:
            self.write_page(json.dumps({**self.parts, "classes": bad}))
            with self.assertRaisesRegex(ValueError, "mismatched"):
                offline.collect(self.site)
        self.parts["sizes"]["mixins"] += 1
        self.write_page(json.dumps(self.parts))
        with self.assertRaisesRegex(ValueError, "size"):
            offline.collect(self.site)

    def test_missing_or_bad_input(self):
        self.write_page("getOtherEngine()")
        with self.assertRaisesRegex(ValueError, "declaration"):
            offline.collect(self.site)
        self.write_page(json.dumps(self.parts))
        (self.site / self.files["mixins"][0]).write_bytes(b"truncated")
        with self.assertRaises(gzip.BadGzipFile):
            offline.collect(self.site)


if __name__ == "__main__":
    unittest.main()
