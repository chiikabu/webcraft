#!/usr/bin/env python3
"""Regression tests for LIMG04/LIMG05/LIMG06 native-encoder vs WASM32-decoder bit-exactness."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"


def _find_zig() -> str | None:
    exe = "zig.exe" if os.name == "nt" else "zig"
    for cand in (
        os.environ.get("ZIG"),
        shutil.which("zig"),
        str(Path.home() / "Tools" / "zig-0.16.0" / exe),
    ):
        if cand and os.path.isfile(cand):
            return os.path.abspath(cand)
    return None


def _synthetic_gradient_noise(w: int, h: int, chs: int) -> bytes:
    """Deterministic multi-channel texture with smooth gradients and sharp edges."""
    out = bytearray(w * h * chs)
    state = 0x12345678
    idx = 0
    for y in range(h):
        for x in range(w):
            state = (state * 1664525 + 1013904223) & 0xFFFFFFFF
            jitter = ((state >> 24) & 15) - 7
            r = (x * 3 + y * 5 + jitter) & 255
            g = ((x ^ y) * 2 + (y * 3) + (jitter >> 1)) & 255
            b = ((x * 7 - y * 2) + ((state >> 16) & 7)) & 255
            if chs == 1:
                out[idx] = g
                idx += 1
            elif chs == 3:
                out[idx] = r
                out[idx + 1] = g
                out[idx + 2] = b
                idx += 3
            else:
                a = 255 if ((x + y) & 3) else ((state >> 8) & 255)
                out[idx] = r
                out[idx + 1] = g
                out[idx + 2] = b
                out[idx + 3] = a
                idx += 4
    return bytes(out)


class LimgCodecContractTests(unittest.TestCase):
    def test_codecs_disable_fp_contraction(self) -> None:
        for name in ("limg04.c", "limg05.c", "limg06.c"):
            src = (SCRIPTS / name).read_text(encoding="utf-8")
            self.assertIn("#pragma STDC FP_CONTRACT OFF", src, f"{name} must disable FMA contraction")

    def test_asset_pack_builds_with_strict_fp_and_wasm_stack(self) -> None:
        ap_src = (SCRIPTS / "asset_pack.py").read_text(encoding="utf-8")
        self.assertGreaterEqual(ap_src.count('"-ffp-contract=off"'), 4)
        self.assertIn('"-Wl,-z,stack-size=262144"', ap_src)
        self.assertIn('"limg06_v2"', ap_src)
        stage_src = (SCRIPTS / "stage_site.py").read_text(encoding="utf-8")
        self.assertIn('b"av2-limg06-v2:"', stage_src)
        index_src = (ROOT / "target_teavm_263" / "wasm-gc" / "index.html").read_text(encoding="utf-8")
        self.assertIn("function av2CacheKeys(meta)", index_src)
        self.assertIn("v2.packSha256", index_src)
        self.assertIn("v2.limgSha256", index_src)

    def test_wasm_mirror_cache_and_native_flags_without_external_deps(self) -> None:
        import sys
        import types
        from unittest.mock import patch

        stub_mods = {}
        if "numpy" not in sys.modules:
            stub_mods["numpy"] = types.ModuleType("numpy")
        if "PIL" not in sys.modules:
            pil = types.ModuleType("PIL")
            pil.Image = object  # type: ignore[attr-defined]
            stub_mods["PIL"] = pil
        with patch.dict(sys.modules, stub_mods):
            sys.path.insert(0, str(SCRIPTS))
            try:
                import asset_pack as ap  # type: ignore[import-not-found]
            finally:
                if sys.path and sys.path[0] == str(SCRIPTS):
                    sys.path.pop(0)
            compiled: list[list[str]] = []
            with tempfile.TemporaryDirectory() as td:
                def fake_run(cmd, **kwargs):
                    compiled.append(list(cmd))
                    out = Path(cmd[-1])
                    out.write_bytes(b"\x00asmA" if str(out).endswith(".wasm") else b"exe")
                    return types.SimpleNamespace(returncode=0, stdout="", stderr="")

                wasm_mirror = os.path.join(td, "limg06_decoder.wasm")
                with patch.object(ap, "DEFAULT_CACHE_DIR", td), \
                        patch.object(ap, "LIMG06_WASM_PATH", wasm_mirror), \
                        patch.object(ap, "_find_zig", return_value="zig"), \
                        patch("subprocess.run", side_effect=fake_run), \
                        patch("shutil.which", return_value=None):
                    first = ap.get_limg06_decoder_wasm()
                    self.assertEqual(first, b"\x00asmA")
                    # Stale same-size mirrored wasm must be refreshed on cache hit.
                    Path(wasm_mirror).write_bytes(b"\x00asmB")
                    second = ap.get_limg06_decoder_wasm()
                    self.assertEqual(second, b"\x00asmA")
                    self.assertEqual(Path(wasm_mirror).read_bytes(), b"\x00asmA")
                    self.assertEqual(len(compiled), 1)
                    self.assertIn("-ffp-contract=off", compiled[0])
                    self.assertIn("-Wl,-z,stack-size=262144", compiled[0])

                    ap.ensure_limg04_native_encoder(cache_dir=td)
                    ap.ensure_limg05_native_encoder(cache_dir=td)
                    ap.ensure_limg06_native_encoder(cache_dir=td)
                    for cmd in compiled[1:]:
                        self.assertIn("-ffp-contract=off", cmd)

    @unittest.skipUnless(_find_zig() and shutil.which("node"), "requires zig and node")
    def test_limg06_native_o3_matches_wasm32_decoder_bit_exact(self) -> None:
        zig = _find_zig()
        assert zig is not None
        node = shutil.which("node")
        assert node is not None
        c_path = str(SCRIPTS / "limg06.c")
        with tempfile.TemporaryDirectory() as td:
            ext = ".exe" if os.name == "nt" else ""
            native_exe = os.path.join(td, f"limg06_native{ext}")
            wasm_path = os.path.join(td, "limg06_decoder.wasm")
            # Intentionally compile native with bare -O3 (no CLI -ffp-contract=off) to prove
            # #pragma STDC FP_CONTRACT OFF inside limg06.c prevents FMA divergence on its own.
            subprocess.run([zig, "cc", "-O3", c_path, "-o", native_exe], check=True)
            subprocess.run([
                zig, "cc", "-target", "wasm32-freestanding", "-nostdlib", "-O3", "-flto",
                "-ffp-contract=off", "-DLIMG6_WASM", c_path,
                "-Wl,--no-entry", "-Wl,--strip-all", "-Wl,-z,stack-size=262144",
                "-Wl,--max-memory=268435456", "-o", wasm_path,
            ], check=True)

            cases = [
                ("rgb_wh24", 192, 192, 3, "13,15"),
                ("rgba_wh16", 128, 128, 4, "69,71"),
                ("gray", 96, 96, 1, "33,35"),
            ]
            node_verify = r"""
const fs = require("fs");
const [wasmPath, encPath, rawPath, wStr, hStr, chsStr] = process.argv.slice(1);
const wasmBytes = fs.readFileSync(wasmPath);
const enc = new Uint8Array(fs.readFileSync(encPath));
const raw = new Uint8Array(fs.readFileSync(rawPath));
const nBytes = Number(wStr) * Number(hStr) * Number(chsStr);
(async () => {
  const { instance } = await WebAssembly.instantiate(wasmBytes, {});
  const ex = instance.exports;
  ex.limg6_reset();
  const pIn = ex.limg6_alloc(enc.byteLength) >>> 0;
  const pOut = ex.limg6_alloc(nBytes) >>> 0;
  new Uint8Array(ex.memory.buffer).set(enc, pIn);
  const got = ex.limg6_decode(pIn, enc.byteLength, pOut);
  if (got !== nBytes) {
    console.error("size mismatch", got, nBytes);
    process.exit(2);
  }
  const out = new Uint8Array(ex.memory.buffer, pOut, nBytes);
  for (let i = 0; i < nBytes; i++) {
    if (out[i] !== raw[i]) {
      console.error("byte mismatch at", i, out[i], raw[i]);
      process.exit(3);
    }
  }
})();
"""
            for label, w, h, chs, spec in cases:
                raw = _synthetic_gradient_noise(w, h, chs)
                raw_path = os.path.join(td, f"{label}.raw")
                enc_path = os.path.join(td, f"{label}.l6")
                Path(raw_path).write_bytes(raw)
                subprocess.run(
                    [native_exe, "--one", raw_path, str(w), str(h), spec, enc_path],
                    check=True, capture_output=True, text=True,
                )
                res = subprocess.run(
                    [node, "-e", node_verify, wasm_path, enc_path, raw_path, str(w), str(h), str(chs)],
                    capture_output=True, text=True,
                )
                self.assertEqual(res.returncode, 0, f"{label} failed: {res.stdout} {res.stderr}")


if __name__ == "__main__":
    unittest.main()
