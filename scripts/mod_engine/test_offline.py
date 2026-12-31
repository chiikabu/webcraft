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
        compact_encs = ("uutf4", "xutf3", "win1252")
        # Avoid optional minifiers and the native codec on this tiny fixture.
        with patch.object(bundle, "_minify_inline_js", lambda s: s), \
                patch.object(bundle, "_pack_p_boot", lambda slots: "AA=="):
            for fmt, encoding in (("html", "uutf4"), ("xhtml", "xutf3"), ("html", "win1252"), ("html", "b64")):
                for has_loader in (True, False):
                    doc = bundle.render(fmt, page, dict(archive, loader=archive["loader"] if has_loader else ""),
                                        "test", html_encoding=encoding, xml_encoding=encoding, zig=None)
                    if isinstance(doc, bytes):
                        doc = bundle.win1252_bytes_to_str(doc)
                    self.assertIn('name="webcraft-local-version" content="0"', doc)
                    compact = has_loader and encoding in compact_encs
                    meta_payload, _ = bundle._extract_script_payload_with_enc(doc, "p-engine")
                    meta_out = json.loads(meta_payload)
                    if compact:
                        self.assertEqual(meta_out["wasmFormat"], "xz")
                        self.assertEqual(meta_out["xzParts"], ["classes", "mixins", "table"])
                        self.assertEqual(meta_out["wasmSha256"], hashlib.sha256(raw).hexdigest())
                        self.assertEqual(meta_out["wasmRawSize"], len(raw))
                        self.assertNotEqual(meta_out["cacheTag"], json.loads(engine[0])["cacheTag"])
                    for name, expected in engine[1].items():
                        payload, enc = bundle._extract_script_payload_with_enc(doc, "p-engine-" + name)
                        self.assertEqual(enc, encoding if has_loader else "b64")
                        decoded = bundle._decode_payload_text(payload, enc)
                        if not compact or name in ("fabric", "intermediary"):
                            self.assertEqual(decoded, expected)
                        else:
                            self.assertEqual(bundle.unpack_container(decoded).get(name), gzip.decompress(expected))
                    if compact:
                        wasm_payload, wasm_enc = bundle._extract_script_payload_with_enc(doc, "p-engine-wasm")
                        self.assertEqual(meta_out["wasmPackedSize"],
                                         len(bundle._decode_payload_text(wasm_payload, wasm_enc)))

    def test_precomputed_mixin_cache_seed_embedding(self):
        import make_offline as bundle
        self.write_page(json.dumps(self.parts))
        engine = offline.collect(self.site)
        seed = gzip.compress(b"{\"key\":\"v16:client:test\",\"entry\":{}}", mtime=0)
        page = {"css": "", "logo": "", "icon": "", "scripts": [], "mod_engine": engine, "mixin_cache": seed}
        raw = self.files["wasm"][1]
        archive = {"version": "fixture", "meta": {"wasmSha256": hashlib.sha256(raw).hexdigest()},
                   "loader": base64.b64encode(raw).decode("ascii"), "wasm_packed": raw, "rest_packed": b"test"}
        compact_encs = ("uutf4", "xutf3", "win1252")
        with patch.object(bundle, "_minify_inline_js", lambda s: s), \
                patch.object(bundle, "_pack_p_boot", lambda slots: "AA=="):
            for has_loader in (True, False):
                for fmt, encoding in (("html", "uutf4"), ("xhtml", "xutf3"), ("html", "win1252"), ("html", "b64")):
                    doc = bundle.render(fmt, page, dict(archive, loader=archive["loader"] if has_loader else ""),
                                        "test", html_encoding=encoding, xml_encoding=encoding, zig=None)
                    if isinstance(doc, bytes):
                        doc = bundle.win1252_bytes_to_str(doc)
                    payload, enc = bundle._extract_script_payload_with_enc(doc, "p-mxcache")
                    compact = has_loader and encoding in compact_encs
                    self.assertEqual(enc, encoding if compact else "b64")
                    self.assertEqual(bundle._decode_payload_text(payload, enc), seed)
        self.assertIn("seedPrecomputedMixinCache(getLoaderModPromise)", bundle.BOOT_MAIN)
        self.assertIn('el.getAttribute("data-enc")', bundle.BOOT_MAIN)

    def test_mixin_cache_seed_validation(self):
        import make_offline as bundle
        doc = {"key": "v16:client:fixture", "entry": {
            "v": 5, "side": "client",
            "runtimeStamp": "embedded:minecraft-web-jvm-translator.js|embedded:minecraft-web-jvm-bridge.js|",
            "byKey": [["k", [], 1, "sig", None]],
        }}
        path = self.site / "seed.json.gz"
        path.write_bytes(gzip.compress(json.dumps(doc).encode("utf-8"), mtime=0))
        raw, key, rows = bundle._load_mixin_cache_seed(str(path))
        self.assertEqual((raw, key, rows), (path.read_bytes(), "v16:client:fixture", 1))
        for bad in ({"key": "v15:fixture", "entry": doc["entry"]},
                    {"key": doc["key"], "entry": dict(doc["entry"], side="server")},
                    {"key": doc["key"], "entry": dict(doc["entry"], runtimeStamp="staged:minecraft-web-jvm-translator.js|")},
                    {"key": doc["key"], "entry": dict(doc["entry"], byKey=[])}):
            path.write_bytes(gzip.compress(json.dumps(bad).encode("utf-8"), mtime=0))
            with self.assertRaises(ValueError):
                bundle._load_mixin_cache_seed(str(path))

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

    def test_opt_in_wsc05_engine_transport_metadata(self):
        import make_offline as bundle

        raw = b"\0asm\x01\0\0\0fixture-wasm"
        meta = json.dumps({"sizes": {}, "fabric": False, "cacheTag": "base"})
        payloads = {"wasm": gzip.compress(raw, mtime=0), "table": b"table"}
        with patch.object(bundle.wsc05, "pack_wsc05", return_value=b"WSC05-FIXTURE"), \
                patch.object(bundle.wsc05, "unpack_wsc05", return_value=raw), \
                patch.object(bundle, "xz_container", return_value=(b"MCXC-FIXTURE", 42, 13)), \
                patch.object(bundle, "unpack_container", return_value={"wsc05": b"WSC05-FIXTURE"}):
            updated, packed = bundle._pack_mod_engine_wsc05(meta, payloads)
        info = json.loads(updated)
        self.assertEqual(info["wasmFormat"], "wsc05-xz")
        self.assertEqual(info["wasmSha256"], hashlib.sha256(raw).hexdigest())
        self.assertEqual(info["wasmRawSize"], len(raw))
        self.assertEqual(info["wasmWsc05Size"], len(b"WSC05-FIXTURE"))
        self.assertEqual(info["wasmPackedSize"], len(b"MCXC-FIXTURE"))
        self.assertNotEqual(info["cacheTag"], "base")
        self.assertEqual(packed["wasm"], b"MCXC-FIXTURE")

    def test_compact_engine_transport_uses_lossless_xz(self):
        import make_offline as bundle
        wasm_raw = b"\0asm\x01\0\0\0fixture-wasm"
        classes_raw = b"WCP\x02" + b"classes-fixture"
        mixins_raw = b"WCP\x02" + b"mixins-fixture"
        table_raw = b'{"chunk":256}'
        meta = json.dumps({"sizes": {}, "fabric": False, "cacheTag": "base", "intermediary": {}})
        payloads = {
            "wasm": gzip.compress(wasm_raw, mtime=0),
            "classes": gzip.compress(classes_raw, mtime=0),
            "mixins": gzip.compress(mixins_raw, mtime=0),
            "table": gzip.compress(table_raw, mtime=0),
            "fabric": gzip.compress(b"fabric-fixture", mtime=0),
            "intermediary": gzip.compress(b"intermediary-fixture", mtime=0),
        }
        updated, packed = bundle._pack_mod_engine_compact(meta, payloads)
        info = json.loads(updated)
        self.assertEqual(info["wasmFormat"], "xz")
        self.assertEqual(info["xzParts"], ["classes", "mixins", "table"])
        self.assertEqual(info["wasmSha256"], hashlib.sha256(wasm_raw).hexdigest())
        self.assertEqual(info["wasmRawSize"], len(wasm_raw))
        self.assertEqual(info["wasmPackedSize"], len(packed["wasm"]))
        self.assertNotEqual(info["cacheTag"], "base")
        self.assertEqual(bundle.unpack_container(packed["wasm"])["wasm"], wasm_raw)
        for key, raw in (("classes", classes_raw), ("mixins", mixins_raw), ("table", table_raw)):
            self.assertEqual(bundle.unpack_container(packed[key])[key], raw)
        self.assertEqual(packed["fabric"], payloads["fabric"])
        self.assertEqual(packed["intermediary"], payloads["intermediary"])

    def test_compact_engine_transport_wsc05_wasm(self):
        import make_offline as bundle
        raw = b"\0asm\x01\0\0\0fixture-wasm"
        meta = json.dumps({"sizes": {}, "fabric": False, "cacheTag": "base"})
        payloads = {"wasm": gzip.compress(raw, mtime=0)}
        with patch.object(bundle.wsc05, "pack_wsc05", return_value=b"WSC05-FIXTURE"), \
                patch.object(bundle.wsc05, "unpack_wsc05", return_value=raw), \
                patch.object(bundle, "xz_container", return_value=(b"MCXC-FIXTURE", 42, 13)), \
                patch.object(bundle, "unpack_container", return_value={"wsc05": b"WSC05-FIXTURE"}):
            updated, packed = bundle._pack_mod_engine_compact(meta, payloads, use_wsc05=True)
        info = json.loads(updated)
        self.assertEqual(info["wasmFormat"], "wsc05-xz")
        self.assertEqual(info["wasmWsc05Size"], len(b"WSC05-FIXTURE"))
        self.assertEqual(info["wasmPackedSize"], len(b"MCXC-FIXTURE"))
        self.assertEqual(packed["wasm"], b"MCXC-FIXTURE")
        self.assertNotIn("xzParts", info)

    def test_wsc05_engine_runtime_branch_is_loader_backed(self):
        import make_offline as bundle
        self.assertIn('engineMetaObj.wasmFormat === "wsc05-xz"', bundle.BOOT_MAIN)
        self.assertIn('engineMetaObj.wasmFormat === "xz"', bundle.BOOT_MAIN)
        self.assertIn('window.__minecraftXZDecode(packedWasm, loader)', bundle.BOOT_MAIN)
        self.assertIn('WSC05 engine decoder is unavailable', bundle.BOOT_MAIN)
        self.assertIn('engineMetaObj.xzParts', bundle.BOOT_MAIN)
        self.assertIn('window.__minecraftXZDecode(bytes, loader)', bundle.BOOT_MAIN)

    def test_default_engine_transport_stays_gzip(self):
        import make_offline as bundle
        self.write_page(json.dumps(self.parts))
        meta, payloads = bundle._collect_mod_engine(self.site)
        info = json.loads(meta)
        self.assertNotIn("wasmFormat", info)
        self.assertEqual(gzip.decompress(payloads["wasm"]), self.files["wasm"][1])


if __name__ == "__main__":
    unittest.main()
