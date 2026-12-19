"""Unit tests for compact offline multi-language packing (LNGD01) and make_offline integration."""

from __future__ import annotations

import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))

import make_offline
import offline_lang


def _sha1(data: bytes) -> str:
    return hashlib.sha1(data).hexdigest()


SAMPLE_EN = {
    "menu.play": "Play",
    "menu.options": "Options",
    "menu.only_en": "English Only",
    "menu.empty": "",
    "menu.escaped": "Line1\nLine2 \"quoted\" \\slash\\",
    "menu.shared": "Minecraft",
}

SAMPLE_LANGS = {
    "ja_jp": {
        "menu.play": "プレイ",
        "menu.options": "設定",
        "menu.empty": "",
        "menu.escaped": "行1\n行2 \"引用\" \\記号\\",
        "menu.shared": "Minecraft",
        "extra.jp": "日本語フォント",
    },
    "zh_cn": {
        "menu.play": "开始游戏",
        "menu.options": "选项",
        "menu.empty": "",
        "menu.escaped": "第一行\n第二行",
        "menu.shared": "Minecraft",
        "extra.zh": "简体中文",
    },
    "zh_tw": {
        "menu.play": "開始遊戲",
        "menu.options": "選項",
        "menu.empty": "",
        "menu.escaped": "第一行\n第二行",
        "menu.shared": "Minecraft",
        "extra.tw": "繁體中文",
    },
    "ko_kr": {
        "menu.play": "플레이",
        "menu.options": "설정",
        "menu.empty": "",
        "menu.escaped": "줄1\n줄2",
        "menu.shared": "Minecraft",
    },
    "es_es": {
        "menu.play": "Jugar",
        "menu.options": "Opciones",
        "menu.empty": "",
        "menu.escaped": "¡Línea 1!\n¿Línea 2?",
        "menu.shared": "Minecraft",
    },
    "ar_sa": {
        "menu.play": "لعب",
        "menu.options": "الخيارات",
        "menu.empty": "",
        "menu.escaped": "\ufeffسطر 1\nسطر 2",
        "menu.shared": "Minecraft",
    },
    "emoji_test": {
        "menu.play": "🎮🔥\U00020000",
        "menu.options": "⚙️",
        "menu.empty": "",
        "menu.escaped": "a\tb\nc",
        "menu.shared": "Minecraft",
        "extra.shared": "both",
    },
}


def _lang_blobs(langs: dict[str, dict[str, str]]) -> dict[str, bytes]:
    return {
        code: json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        for code, obj in langs.items()
    }


class OfflineLangUnitTest(unittest.TestCase):
    def test_python_roundtrip_all_containers(self):
        en_bytes = json.dumps(SAMPLE_EN, ensure_ascii=False).encode("utf-8")
        blobs = _lang_blobs(SAMPLE_LANGS)
        for comp in ("stored", "deflate-raw", "xz"):
            packed = offline_lang.pack_langs_container(blobs, en_bytes, compression=comp, preset=1)
            raw = offline_lang.unpack_langs_container(packed)
            decoded = offline_lang.unpack_langs_d01(raw)
            self.assertEqual(decoded, SAMPLE_LANGS, f"mismatch for compression={comp}")
            for code, expected in SAMPLE_LANGS.items():
                self.assertEqual(offline_lang.decode_lang_d01(raw, code), expected)
            self.assertIsNone(offline_lang.decode_lang_d01(raw, "does_not_exist"))

    def test_without_en_us_bytes(self):
        blobs = _lang_blobs(SAMPLE_LANGS)
        raw = offline_lang.pack_langs_d01(blobs, None)
        self.assertEqual(offline_lang.unpack_langs_d01(raw), SAMPLE_LANGS)

    def test_dedup_shrinks_repeated_keys(self):
        base_en = {f"item.minecraft.very_long_translation_key_number_{i:04d}": f"Value {i}" for i in range(400)}
        en_bytes = json.dumps(base_en).encode("utf-8")
        langs = {}
        for idx in range(25):
            langs[f"lg_{idx:02d}"] = {
                k: (v if idx % 2 == 0 and i % 3 == 0 else f"T{idx}_{i}")
                for i, (k, v) in enumerate(base_en.items())
            }
        blobs = _lang_blobs(langs)
        raw_total = sum(len(b) for b in blobs.values())
        d01 = offline_lang.pack_langs_d01(blobs, en_bytes)
        packed = offline_lang.pack_langs_container(blobs, en_bytes, compression="deflate-raw", deflate_level=9)
        self.assertLess(len(d01), raw_total * 0.45)
        self.assertLess(len(packed), raw_total * 0.15)
        self.assertEqual(offline_lang.unpack_langs_d01(offline_lang.unpack_langs_container(packed)), langs)

    def test_js_es5_and_html_safety(self):
        src = offline_lang.LANG_D01_JS_DECODER
        self.assertIsNone(re.search(r"</script|<!--|\]\]>", src, re.I))
        self.assertNotIn(".innerHTML", src)
        self.assertIsNone(re.search(r"\b(const|let)\s+", src))
        self.assertNotIn("=>", src)
        self.assertNotIn("`", src)
        boot = make_offline._build_boot_main_js()
        self.assertNotIn("/* __OFFLINE_LANG_D01__ */", boot)
        self.assertIsNone(re.search(r"</script|<!--|\]\]>", boot, re.I))

    def test_node_decoder_roundtrip_and_boot_syntax(self):
        node = shutil.which("node")
        if not node:
            self.skipTest("node not installed")
        en_bytes = json.dumps(SAMPLE_EN, ensure_ascii=False).encode("utf-8")
        # Include enough keys so zlib emits dynamic Huffman blocks (type 2), plus stored (type 0).
        big_langs = dict(SAMPLE_LANGS)
        big_en = dict(SAMPLE_EN)
        for i in range(180):
            k = f"block.minecraft.synthetic_block_{i:03d}"
            big_en[k] = f"Synthetic Block Name {i}"
            big_langs["ja_jp"] = dict(big_langs["ja_jp"], **{k: f"合成ブロック名 {i}" if i % 2 else big_en[k]})
        en_bytes = json.dumps(big_en, ensure_ascii=False).encode("utf-8")
        blobs = _lang_blobs(big_langs)
        with tempfile.TemporaryDirectory() as td:
            boot_js = Path(td) / "boot_main.js"
            boot_js.write_text(make_offline._build_boot_main_js(), encoding="utf-8")
            chk = subprocess.run([node, "--check", str(boot_js)], capture_output=True, text=True)
            self.assertEqual(chk.returncode, 0, chk.stderr)

            for comp in ("stored", "deflate-raw"):
                packed = offline_lang.pack_langs_container(blobs, en_bytes, compression=comp, deflate_level=9)
                packed_path = Path(td) / f"langs_{comp}.bin"
                packed_path.write_bytes(packed)
                expected_path = Path(td) / "expected.json"
                expected_path.write_text(json.dumps(big_langs, ensure_ascii=False), encoding="utf-8")
                runner = Path(td) / "test_dec.js"
                runner.write_text(
                    offline_lang.LANG_D01_JS_DECODER
                    + """
const fs = require("fs");
const assert = require("assert");
const packed = new Uint8Array(fs.readFileSync(process.argv[2]));
const expected = JSON.parse(fs.readFileSync(process.argv[3], "utf8"));
const raw = decodeLangContainerSync(packed, null);
const reader = createLangD01Reader(raw);
const td = new TextDecoder("utf-8", { fatal: true });
for (const code of Object.keys(expected)) {
  assert.strictEqual(reader.has(code), true, "missing " + code);
  const got = JSON.parse(td.decode(reader.decodeJsonBytes(code)));
  assert.deepStrictEqual(got, expected[code], "mismatch for " + code);
}
assert.strictEqual(reader.has("missing_xx"), false);
assert.strictEqual(reader.decodeJsonBytes("missing_xx"), null);
""",
                    encoding="utf-8",
                )
                res = subprocess.run([node, str(runner), str(packed_path), str(expected_path)],
                                     capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, f"{comp}: {res.stdout}\n{res.stderr}")

    def test_object_pack_preserves_popular_langs_and_excludes_others(self):
        with tempfile.TemporaryDirectory() as td:
            site = Path(td) / "site"
            mc_obj = Path(td) / "mc_objects"
            site.mkdir()
            mc_obj.mkdir()
            (site / "objects.bin.gz").write_bytes(gzip.compress(b"\x00"))
            (site / "objects_sha.json").write_text("{}", encoding="utf-8")
            (site / "sounds_index.json").write_text("{}", encoding="utf-8")

            popular_codes = sorted(offline_lang.OFFLINE_POPULAR_LANGUAGES)
            excluded_codes = [
                # Joke / conlang / archaic
                "en_pt", "lol_us", "en_ud", "tlh_aa", "tok",
                # English localized variants
                "en_gb", "en_au", "en_ca", "en_nz",
                # Majority-English-speaking countries
                "nl_nl", "sv_se", "de_de", "no_no", "da_dk", "fi_fi", "fil_ph",
            ]
            all_test_langs = {
                code: {"menu.play": f"Play {code}", "menu.shared": "Minecraft"}
                for code in popular_codes + excluded_codes
            }
            blobs = _lang_blobs(all_test_langs)
            files_map = {}
            langs_meta = {"en_us": {"name": "English", "region": "US", "bidirectional": False}}
            for code, data in blobs.items():
                sha = _sha1(data)
                files_map[code] = sha
                langs_meta[code] = {"name": code, "region": code, "bidirectional": False}
                target = (site / "objects" if code != "ko_kr" else mc_obj) / sha[:2] / sha
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)

            (site / "lang_index.json").write_text(
                json.dumps({"files": files_map, "languages": langs_meta, "lazy": {"a": "b"}}),
                encoding="utf-8",
            )

            with patch.object(make_offline, "SRC", str(site)), patch.object(make_offline, "MC_OBJECTS", str(mc_obj)):
                op = make_offline.object_pack("none", use_ogvp=False)
                expected_popular = set(popular_codes)
                self.assertEqual(len(expected_popular), 18)
                self.assertEqual(set(op["languages"]["files"].keys()), expected_popular)
                self.assertEqual(set(op["languages"]["languages"].keys()), expected_popular | {"en_us"})
                self.assertNotIn("lazy", op["languages"])
                self.assertEqual(set(op["lang_blobs"].keys()), expected_popular)
                for exc in excluded_codes:
                    self.assertNotIn(exc, op["languages"]["files"])
                    self.assertNotIn(exc, op["languages"]["languages"])
                    self.assertNotIn(exc, op["lang_blobs"])

                op_en = make_offline.object_pack("none", use_ogvp=False, experiments=("english-only",))
                self.assertNotIn("ja_jp", op_en["languages"]["files"])
                self.assertNotIn("zh_cn", op_en["languages"]["files"])
                self.assertEqual(op_en["lang_blobs"], {})

                # Corrupt one popular language object and verify SHA-1 guard triggers.
                bad_code = "ja_jp"
                bad_sha = files_map[bad_code]
                (site / "objects" / bad_sha[:2] / bad_sha).write_bytes(b'{"bad":true}')
                with self.assertRaises(ValueError):
                    make_offline.object_pack("none", use_ogvp=False)

    def test_loader_mod_capture_and_memory_growth_guard(self):
        boot = make_offline._build_boot_main_js()
        # Verify pre-populated __minecraftLoaderModulePromise still populates compiledLoaderMod.
        self.assertIn("sfxLoaderB64 instanceof Uint8Array", boot)
        self.assertIn(
            "Promise.resolve(window.__minecraftLoaderModulePromise).then(function (m)",
            boot,
        )
        self.assertIn("var langMod = await langModP;", boot)
        self.assertIn("compiledLoaderMod = langMod;", boot)
        self.assertIn("await WebAssembly.compile(langMod)", boot)
        # Verify decodeUutf4Sync refreshes inSlice if WASM linear memory grows.
        self.assertIn("if (inSlice.buffer !== ex.memory.buffer)", offline_lang.LANG_D01_JS_DECODER)

        node = shutil.which("node")
        if not node:
            self.skipTest("node not installed")
        # Extract getLoaderModPromise and execute both pre-populated and Uint8Array paths in Node.
        m = re.search(
            r"var compiledLoaderMod = null;\s*function getLoaderModPromise\(\)\s*\{.*?\n\t\t\t\}",
            make_offline.BOOT_MAIN,
            re.S,
        )
        self.assertIsNotNone(m)
        snippet = m.group(0)
        with tempfile.TemporaryDirectory() as td:
            runner = Path(td) / "test_loader_mod.js"
            runner.write_text(
                """
const assert = require("assert");
(async function () {
  // Minimal valid WASM module: magic + version
  const tinyWasm = new Uint8Array([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]);
  const preMod = await WebAssembly.compile(tinyWasm);

  // Case 1: window.__minecraftLoaderModulePromise already populated
  {
    const window = { __minecraftLoaderModulePromise: Promise.resolve(preMod) };
    const sfxLoaderB64 = null;
    """
                + snippet
                + """
    const got = await getLoaderModPromise();
    assert.strictEqual(got, preMod);
    assert.strictEqual(compiledLoaderMod, preMod);
  }

  // Case 2: sfxLoaderB64 is a Uint8Array from getLoaderInput()
  {
    const window = {};
    const sfxLoaderB64 = tinyWasm;
    """
                + snippet
                + """
    const got = await getLoaderModPromise();
    assert.ok(got instanceof WebAssembly.Module);
    assert.strictEqual(compiledLoaderMod, got);
  }
})().catch((e) => { console.error(e); process.exit(1); });
""",
                encoding="utf-8",
            )
            res = subprocess.run([node, str(runner)], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, f"{res.stdout}\n{res.stderr}")


if __name__ == "__main__":
    unittest.main()
