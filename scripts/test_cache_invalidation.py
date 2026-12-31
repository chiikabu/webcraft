"""Regression tests for hosted/offline update cache invalidation and anti-poisoning."""

import gzip
import hashlib
import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import make_offline as offline
import serve_minecraft_web as server
import stage_site
from buildlib import io_utils

MODULE = (
    b"\0asm\1\0\0\0\1\4\1\x60\0\0\2\1\0\3\2\1\0"
    b"\x0a\4\1\2\0\x0b"
)


class FakeHeaders(dict):
    def get(self, key, default=""):
        for k, v in self.items():
            if k.lower() == key.lower():
                return v
        return default


class DummyHandler(server.Handler):
    """Minimal Handler harness that captures emitted headers without opening sockets."""

    def __init__(self, path, status=200):
        self.path = path
        self._status_code = status
        self._headers_buffer = []
        self.headers = FakeHeaders()
        self.sent = {}
        self.audio_spec = None
        self.coop_coep = None

    def send_header(self, keyword, value):
        self._headers_buffer.append(f"{keyword}: {value}\r\n".encode("latin-1"))
        self.sent[keyword.lower()] = value

    def end_headers(self):
        orig_super = server.http.server.SimpleHTTPRequestHandler.end_headers
        with patch.object(server.http.server.SimpleHTTPRequestHandler, "end_headers", lambda _self: None):
            super().end_headers()


class CacheInvalidationTests(unittest.TestCase):
    def test_index_html_has_single_asset_urls_and_engine_parts_markers(self):
        html = (ROOT / "target_teavm_263" / "wasm-gc" / "index.html").read_text(encoding="utf-8")
        self.assertEqual(html.count(stage_site.ASSET_URLS_MARK), 1)
        self.assertEqual(html.count(stage_site.ENGINE_PARTS_MARK), 1)
        self.assertEqual(html.count(stage_site.TARGET_VERSION_MARK), 1)

    def test_stage_page_versions_static_tags_and_asset_manifest_and_updates_on_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            templates = root / "templates"
            templates.mkdir()
            engine = root / "engine"
            engine.mkdir()
            mod_dir = root / "mod"
            mod_dir.mkdir()
            work = root / "work"
            work.mkdir()

            index_src = (ROOT / "target_teavm_263" / "wasm-gc" / "index.html").read_text(encoding="utf-8")
            (templates / "index.html").write_text(index_src, encoding="utf-8")
            for name in stage_site.PAGE_FILES:
                if name != "index.html":
                    (templates / name).write_bytes(f"// {name} v1\n".encode("utf-8"))
            (root / "minecraft_blobstore.js").write_bytes(b"// blobstore v1\n")
            (engine / "classes263.wasm").write_bytes(MODULE)
            (engine / "classes263.wasm-runtime.js").write_bytes(b"function callInFiber(){}\n")
            (engine / "minecraft_web_wgsl.wasm").write_bytes(MODULE)
            (mod_dir / stage_site.MOD_ENGINE_WASM).write_bytes(MODULE)
            (mod_dir / "engine-table.json").write_bytes(b"{}")
            for zname in ("engine-classes.zip", "mixin-classes.zip"):
                with zipfile.ZipFile(mod_dir / zname, "w") as zf:
                    zf.writestr("a.txt", b"a")

            def run_stage(out_dir):
                out_dir.mkdir()
                (out_dir / "lang_index.json").write_bytes(b'{"files":{}}')
                (out_dir / "sounds_index.json").write_bytes(b"{}")
                (out_dir / "mc-classes.zip.gz").write_bytes(gzip.compress(b"mc-classes-v1"))
                args = SimpleNamespace(
                    no_minify=True, no_cache=True, no_relays=True,
                    engine=engine, mod_engine=mod_dir, experiments=(),
                )
                with patch.object(stage_site, "TEMPLATES", templates), \
                        patch.object(stage_site, "HERE", root), \
                        patch.object(stage_site, "inject_class_guard", side_effect=lambda src, **kw: src), \
                        patch.object(stage_site, "page_images",
                                     side_effect=lambda _jar, o: (
                                         (o / "boot-logo.png").write_bytes(b"\x89PNG"),
                                         (o / "favicon.png").write_bytes(b"\x89PNG"),
                                     )):
                    stage_site.stage_page(args, None, out_dir, work)
                return (out_dir / "index.html").read_text(encoding="utf-8")

            out1 = root / "out1"
            html1 = run_stage(out1)
            target = html1.split("window.__minecraftWebTargetVersion = ", 1)[1].split(";", 1)[0]
            self.assertEqual(json.loads(target), {"version": "26.4.1", "assetIndex": "36"})
            self.assertNotIn(stage_site.TARGET_VERSION_MARK, html1)
            # Every static core asset tag carries its ?v=<sha12> query string.
            shell_v1 = io_utils.file_sha256(out1 / "minecraft-web-shell.js")[:12]
            wasm_v1 = io_utils.file_sha256(out1 / "wasm-gc/classes263.wasm")[:12]
            simd_v1 = io_utils.file_sha256(out1 / "minecraft-web-simd-kernels.js")[:12]
            mesh_worker_v1 = io_utils.file_sha256(out1 / "minecraft-web-mesh-worker.js")[:12]
            self.assertIn(f'src="minecraft-web-shell.js?v={shell_v1}"', html1)
            self.assertIn(f'"wasm-gc/classes263.wasm":"wasm-gc/classes263.wasm?v={wasm_v1}"', html1)
            self.assertIn(f'"minecraft-web-mesh-worker.js":"minecraft-web-mesh-worker.js?v={mesh_worker_v1}"', html1)
            self.assertIn(f'"simd":"minecraft-web-simd-kernels.js?v={simd_v1}"', html1)
            self.assertIn('"mc-classes.zip.gz":"mc-classes.zip.gz?v=', html1)
            self.assertIn('"lang_index.json":"lang_index.json?v=', html1)
            self.assertIn('"sounds_index.json":"sounds_index.json?v=', html1)

            # Offline packager checks still accept staged versioned index.html + versioned mod engine simd/runtime.
            with patch.object(offline, "SRC", str(out1)):
                offline._check_index_html()
            meta_json, collected = offline._collect_mod_engine(out1)
            self.assertIn("cacheTag", json.loads(meta_json))
            self.assertEqual(gzip.decompress(collected["wasm"]), MODULE)

            # Tampering with staged SIMD script fails verification.
            (out1 / "minecraft-web-simd-kernels.js").write_bytes(b"// tampered\n")
            with self.assertRaisesRegex(ValueError, "simd"):
                offline._collect_mod_engine(out1)

            # Updating minecraft-web-shell.js updates only its ?v= hash, keeping classes263.wasm stable.
            (templates / "minecraft-web-shell.js").write_bytes(b"// minecraft-web-shell.js v2\n")
            out2 = root / "out2"
            html2 = run_stage(out2)
            shell_v2 = io_utils.file_sha256(out2 / "minecraft-web-shell.js")[:12]
            self.assertNotEqual(shell_v1, shell_v2)
            self.assertIn(f'src="minecraft-web-shell.js?v={shell_v2}"', html2)
            self.assertIn(f'"wasm-gc/classes263.wasm":"wasm-gc/classes263.wasm?v={wasm_v1}"', html2)

    def test_serve_cache_control_headers_never_serve_stale_unversioned_files(self):
        for path in (
            "/", "/index.html", "/shard_meta.json", "/webcraft-version.json", "/wasm-profiles.json",
            "/minecraft-web-shell.js", "/wasm-gc/classes263.wasm", "/assets.bin.gz", "/lang_index.json",
        ):
            h = DummyHandler(path, status=200)
            h.end_headers()
            self.assertEqual(h.sent.get("cache-control"), "no-cache", path)

        for path in (
            "/minecraft-web-shell.js?v=0123456789ab",
            "/wasm-gc/classes263.wasm?v=abcdef012345",
            "/assets.bin.gz?v=fedcba987654",
            "/objects/ab/" + ("a" * 40),
        ):
            h = DummyHandler(path, status=200)
            h.end_headers()
            self.assertEqual(h.sent.get("cache-control"), "public, max-age=31536000, immutable", path)

        h_api = DummyHandler("/api/mods/status", status=200)
        h_api.end_headers()
        self.assertEqual(h_api.sent.get("cache-control"), "no-store")

    def test_shader_packs_cache_key_includes_app_version(self):
        src = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/shaderpack/ShaderPacks.java").read_text(encoding="utf-8")
        self.assertIn("String appVer = WebUpdater.currentVersion();", src)
        self.assertIn(".append(appVer != null ? appVer : \"\")", src)

    def test_worker_bootstraps_propagate_versioned_asset_urls(self):
        transport = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerTransport.java").read_text(encoding="utf-8")
        server_java = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerServer.java").read_text(encoding="utf-8")
        gen_lane = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebGenLane.java").read_text(encoding="utf-8")
        self.assertIn("assetUrls: globalThis.__minecraftAssetUrls || null", transport)
        self.assertIn("resolveAsset('wasm-gc/classes263.wasm-runtime.js')", transport)
        self.assertIn("resolveAsset('minecraft-web-simd-kernels.js')", transport)
        self.assertIn("globalThis.__minecraftAssetUrl('wasm-gc/classes263.wasm')", transport)
        self.assertIn("genAsset('wasm-gc/classes263.wasm-runtime.js')", transport)
        self.assertIn("assetUrls: self.__minecraftAssetUrls || null", gen_lane)
        self.assertIn("self.__minecraftAssetUrls", server_java)


if __name__ == "__main__":
    unittest.main()
