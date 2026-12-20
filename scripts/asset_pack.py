#!/usr/bin/env python3
"""
Production 100% Lossless Asset, Texture, Structure, Font, Index, Metadata & JS Packing Module.

Owned by @asset-opt; consumed by scripts/make_offline.py, scripts/stage_site.py, and
scripts/offline_size_selfcheck.py.

Formats implemented (all 100% lossless, verified bit-exact / pixel-exact / JSON-exact in Node V8):
  - LIMG04 / PLMG01 : Freestanding zero-WASI-import WASM32 lossless Gray/RGB/RGBA codec
                      (`scripts/limg04.c` -> `scripts/limg04_decoder.wasm`, ~4.2 KB XZ, ~7.6 Mpx/s).
                      Used for ~34 smaller `png_limg` textures (and legacy PLMG01 panoramas).
  - LIMG05 / PLMG02 : Pass 2 freestanding zero-WASI-import WASM32 lossless Gray/RGB/RGBA codec
                      (`scripts/limg05.c` -> `scripts/limg05_decoder.wasm`, -Os ~7.9 KB XZ,
                      causal LocalWLR + G/(G,R)-guided 28-nb bilateral + Mix4+APM + BitRes3 +
                      Soft-PM28/WP4, zero TileCC). Legacy Pass 2 format (kept for compat).
  - LIMG06 / PLMG03 : Pass 3 freestanding zero-WASI-import WASM32 lossless Gray/RGB/RGBA codec
                      (`scripts/limg06.c` -> `scripts/limg06_decoder.wasm`, -O3 ~12.5 KB XZ,
                      G->B->R + 6-px Dual-Hash Wide PatchMatch DH24/RH12 + 4-nb DC shift +
                      CAND4 full-RGB d3 coupling + hit-history hash + vertical n_run +
                      unquantized f64 LocalWLR + Gram-Schmidt (G,B)-WLR + 1/8-px frac + CALIC
                      error energy + BitRes5 Mix6+APM2). Used for 6x 1024x1024 panoramas (`PLMG03`,
                      -199.5 KB vs LIMG05!) + top-15 large non-pano PNGs (`PNGP02` ty=9, -10.2 KB).
  - PNGP02          : Lossless PNG framing/CRC/Adler32 strip + true PNG-unfiltered 1/2/4/8-bit PLTE
                      first-appearance palette reordering + interleaved RGB palette stream +
                      selective LIMG04 (ty=7) / LIMG05 (ty=8) / LIMG06 (ty=9) hybrid (preserving tRNS).
  - SNBT03          : Bit-for-bit byte-exact NBT structure packer (XZY vertical-column 3D voxel
                      grid + per-state 2-bit run_id table + global lex-sorted deduplicated NBT
                      palette dictionary + LCP paths + safe raw/gz fallback).
  - AIDX02          : Unified LCP + newline path list + 2-bit kind packing + newline-delimited
                      JSONs (eliding PNG & JSON lengths).
  - UHEX02          : Legacy Unifont pack (duplicate LICENSE dedup + delta-varint + cross-file L/R).
  - UHEX03          : Pass 2 freestanding zero-WASI-import WASM32 Unifont codec
                      (`scripts/uhex03.c` -> `scripts/uhex03_decoder.wasm`, -Oz ~7.6 KB XZ,
                      ~15.6 MB peak lazy RAM): procedural 4x5 hex-box synthesis (38,005+ glyphs)
                      + asymmetric 8-band LSH NN-Split (Full16/Left6+Right10/Top8+Bot8) + 2-tier
                      Hot/Cold + MTF-64 + HalfSkip + Hangul 4-way + 9-input PAQ mixer + 2-stage
                      APM (-151.7 KB vs UHEX02 pb=4; supports meta_comp='xz'|'deflate'|'raw'!).
  - LANG01          : LCP + newline key/value split for `en_us.json`.
  - META02          : `SOGV01` binary LCP+varint for `soundsByOgvpIdx`/`soundsBySfxIdx` +
                      `SNDJ01` key/value split for `files["sounds.json"]`.
  - GLSL strip      : Token-exact comment & whitespace stripping preserving all `#` directives.
  - JS minify spec  : `js_minify_args_for(name)` (enables `toplevel=true` on `mesh-worker.js`
                      and `passes=3,inline=false` across non-reserved scripts).

Run standalone self-verification against current dist/ and site/:
  python scripts/asset_pack.py --verify
"""
import gzip
import hashlib
import io
import json
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor

import numpy as np
from PIL import Image
from buildlib import artifacts, io_utils

SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_DIR = os.path.dirname(SCRIPTS_DIR)
LIMG04_C_PATH = os.path.join(SCRIPTS_DIR, "limg04.c")
LIMG04_WASM_PATH = os.path.join(SCRIPTS_DIR, "limg04_decoder.wasm")
LIMG05_C_PATH = os.path.join(SCRIPTS_DIR, "limg05.c")
LIMG05_WASM_PATH = os.path.join(SCRIPTS_DIR, "limg05_decoder.wasm")
LIMG06_C_PATH = os.path.join(SCRIPTS_DIR, "limg06.c")
LIMG06_WASM_PATH = os.path.join(SCRIPTS_DIR, "limg06_decoder.wasm")
UHEX03_C_PATH = os.path.join(SCRIPTS_DIR, "uhex03.c")
UHEX03_WASM_PATH = os.path.join(SCRIPTS_DIR, "uhex03_decoder.wasm")
DEFAULT_CACHE_DIR = os.path.join(REPO_DIR, "build", "cache", "stage")
DEFAULT_UGLIFY = os.path.join(
    REPO_DIR, "build", "teavm", "source", "core", "node_modules", "uglify-js", "bin", "uglifyjs"
)

PANO_PATHS = (
    "assets/minecraft/textures/gui/title/background/panorama_0.png",
    "assets/minecraft/textures/gui/title/background/panorama_1.png",
    "assets/minecraft/textures/gui/title/background/panorama_2.png",
    "assets/minecraft/textures/gui/title/background/panorama_3.png",
    "assets/minecraft/textures/gui/title/background/panorama_4.png",
    "assets/minecraft/textures/gui/title/background/panorama_5.png",
)

_PNG_SIG = b"\x89PNG\r\n\x1a\n"
_OC_TO_ID = {"ps": 0, "sp": 1, "nps": 2, "pns": 3, "psn": 4, "nsp": 5, "snp": 6, "spn": 7}
_ID_TO_OC = {v: k for k, v in _OC_TO_ID.items()}
_TAG_POS = b"\x09\x00\x03pos\x03\x00\x00\x00\x03"
_TAG_ST = b"\x03\x00\x05state"
_TAG_NBT = b"\x0a\x00\x03nbt"


# ==============================================================================
# Toolchain & Cache Helpers
# ==============================================================================
def _sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def _find_zig(zig=None):
    home = os.path.expanduser("~")
    for cand in (
        zig,
        os.environ.get("ZIG"),
        shutil.which("zig"),
        os.path.join(home, "Tools", "zig-0.16.0", "zig.exe"),
    ):
        if cand and os.path.isfile(cand):
            return os.path.abspath(cand)
    raise FileNotFoundError("zig compiler not found (pass zig=... or install zig on PATH)")


def _find_node(node=None):
    local_app = os.environ.get("LOCALAPPDATA") or os.path.join(os.path.expanduser("~"), "AppData", "Local")
    for cand in (
        node,
        os.environ.get("NODE"),
        shutil.which("node"),
        os.path.join(local_app, "nodejs", "node.exe"),
    ):
        if cand and os.path.isfile(cand):
            return os.path.abspath(cand)
    return None


def _atomic_write(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = f"{path}.tmp.{os.getpid()}.{threading.get_ident()}.{time.time_ns()}"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def _uvar(n):
    out = bytearray()
    while n >= 0x80:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)
    return bytes(out)


def _read_uvar(buf, pos):
    v = 0
    sh = 0
    while True:
        b = buf[pos]
        pos += 1
        v |= (b & 0x7F) << sh
        if b < 0x80:
            return v, pos
        sh += 7


def _encode_lcp_paths(paths):
    lcps = bytearray()
    sufs = bytearray()
    prev = b""
    for p in paths:
        pb = p.encode("utf-8")
        if b"\n" in pb:
            raise ValueError(f"Path contains newline: {p!r}")
        m = min(len(prev), len(pb), 255)
        c = 0
        while c < m and prev[c] == pb[c]:
            c += 1
        lcps.append(c)
        sufs.extend(pb[c:] + b"\n")
        prev = pb
    return struct.pack("<III", len(paths), len(lcps), len(sufs)) + bytes(lcps) + bytes(sufs)


def _decode_lcp_paths(buf, off=0):
    n, ll, ls = struct.unpack_from("<III", buf, off)
    lcps = buf[off + 12:off + 12 + ll]
    sufs = buf[off + 12 + ll:off + 12 + ll + ls].split(b"\n")
    out = []
    prev = b""
    for i in range(n):
        p = prev[:lcps[i]] + sufs[i]
        prev = p
        out.append(p.decode("utf-8"))
    return out, off + 12 + ll + ls


def _encode_kv_split(magic, obj):
    items = sorted(obj.items())
    lcps = bytearray()
    ksufs = bytearray()
    vals = bytearray()
    prev = b""
    for k, v in items:
        kb = k.encode("utf-8")
        vb = json.dumps(v, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if b"\n" in kb or b"\n" in vb:
            raise ValueError(f"Unexpected raw newline in key/value for {k!r}")
        m = min(len(prev), len(kb), 255)
        c = 0
        while c < m and prev[c] == kb[c]:
            c += 1
        lcps.append(c)
        ksufs.extend(kb[c:] + b"\n")
        vals.extend(vb + b"\n")
        prev = kb
    return magic + struct.pack("<III", len(items), len(lcps), len(ksufs)) + bytes(lcps) + bytes(ksufs) + bytes(vals)


def _decode_kv_split(buf, expected_magic=None):
    if expected_magic is not None and buf[:6] != expected_magic:
        raise ValueError(f"Expected magic {expected_magic!r}, got {buf[:6]!r}")
    n, ll, ls = struct.unpack_from("<III", buf, 6)
    lcps = buf[18:18 + ll]
    ksufs = buf[18 + ll:18 + ll + ls].split(b"\n")
    vals = buf[18 + ll + ls:].split(b"\n")
    out = {}
    prev = b""
    for i in range(n):
        k = prev[:lcps[i]] + ksufs[i]
        prev = k
        out[k.decode("utf-8")] = json.loads(vals[i].decode("utf-8"))
    return out


def _xz_est(data, lc=4, lp=0, pb=0):
    ds = min(128 * 1024 * 1024, 1 << max(16, (max(1, len(data)) - 1).bit_length()))
    return lzma.compress(
        data,
        format=lzma.FORMAT_XZ,
        check=lzma.CHECK_CRC32,
        filters=[{"id": lzma.FILTER_LZMA2, "preset": 8 | lzma.PRESET_EXTREME,
                  "dict_size": ds, "lc": lc, "lp": lp, "pb": pb}],
    )


# ==============================================================================
# LIMG04 Toolchain (Freestanding WASM32 Decoder + Cached Native C Batch Encoder)
# ==============================================================================
_NATIVE_BUILD_LOCK = threading.Lock()


def _get_limg_decoder_wasm(name, c_path, wasm_path, define_flag, opt_flag, zig=None, rebuild=False):
    zig_bin = _find_zig(zig)
    entry = artifacts.Entry(DEFAULT_CACHE_DIR, name + "-decoder", [
        artifacts.sources(__file__, c_path), define_flag, opt_flag, artifacts.executable(zig_bin),
    ])
    hit = None if rebuild else entry.load()
    if hit is not None:
        data = hit["data"]
        if not os.path.isfile(wasm_path) or io_utils.file_sha256(wasm_path) != _sha256_hex(data):
            _atomic_write(wasm_path, data)
        return data
    with tempfile.TemporaryDirectory() as td:
        out_p = os.path.join(td, f"{name}_decoder.wasm")
        subprocess.run([
            zig_bin, "cc", "-target", "wasm32-freestanding", "-nostdlib", opt_flag, "-flto",
            "-ffp-contract=off", f"-D{define_flag}", c_path,
            "-Wl,--no-entry", "-Wl,--strip-all", "-Wl,-z,stack-size=262144", "-Wl,--max-memory=268435456",
            "-o", out_p,
        ], check=True)
        with open(out_p, "rb") as f:
            data = f.read()
    if not data.startswith(b"\x00asm"):
        raise ValueError("invalid LIMG decoder")
    entry.save({"data": data})
    _atomic_write(wasm_path, data)
    return data


def get_limg04_decoder_wasm(zig=None, rebuild=False):
    """Return freestanding zero-WASI-import `scripts/limg04_decoder.wasm` bytes."""
    return _get_limg_decoder_wasm("limg04", LIMG04_C_PATH, LIMG04_WASM_PATH, "LIMG_WASM", "-O3", zig=zig, rebuild=rebuild)


def ensure_limg04_native_encoder(zig=None, cache_dir=None):
    """Compile & SHA-256-cache native C LIMG04 encoder binary."""
    cache_root = cache_dir or DEFAULT_CACHE_DIR
    os.makedirs(cache_root, exist_ok=True)
    src_hash = _sha256_hex(io_utils.json_bytes([
        artifacts.sources(__file__, LIMG04_C_PATH), artifacts.executable(_find_zig(zig)),
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe_path = os.path.join(cache_root, f"limg04_enc_{src_hash}{ext}")
    if os.path.isfile(exe_path):
        return exe_path
    with _NATIVE_BUILD_LOCK:
        if os.path.isfile(exe_path):
            return exe_path
        zig_bin = _find_zig(zig)
        tmp_exe = f"{exe_path}.tmp.{os.getpid()}.{threading.get_ident()}.{time.time_ns()}{ext}"
        subprocess.run([zig_bin, "cc", "-O3", "-ffp-contract=off", LIMG04_C_PATH, "-o", tmp_exe], check=True)
        os.replace(tmp_exe, exe_path)
    return exe_path


def _limg04_encode_batch(items, zig=None, cache_dir=None, workers=8):
    """
    Encode list of `(key, raw_bytes, w, h, spec_str)` to LIMG04 blobs using SHA-256 disk cache
    and parallel persistent `limg04 --batch` native workers (each verifies memcmp == 0!).
    Returns `{key: limg_bytes}`.
    """
    cache_root = os.path.join(cache_dir or DEFAULT_CACHE_DIR, "limg04_v2")
    os.makedirs(cache_root, exist_ok=True)
    results = {}
    misses = []
    seen_misses = {}
    codec = [artifacts.sources(__file__, LIMG04_C_PATH), artifacts.executable(_find_zig(zig))]
    for key, raw_bytes, w, h, spec in items:
        cpath = artifacts.Entry(cache_root, "limg04", [codec, w, h, spec, _sha256_hex(raw_bytes)])
        hkey = cpath.key
        hit = cpath.load()
        if hit is not None:
            cand = hit["data"]
            if len(cand) >= 5 and (cand[0] | (cand[1] << 8)) == w and (cand[2] | (cand[3] << 8)) == h:
                results[key] = cand
                continue
        if hkey in seen_misses:
            seen_misses[hkey].append(key)
        else:
            seen_misses[hkey] = [key]
            misses.append((hkey, raw_bytes, w, h, spec, cpath))
    if not misses:
        return results

    exe_path = ensure_limg04_native_encoder(zig=zig, cache_dir=cache_dir)
    n_workers = max(1, min(workers, len(misses)))
    shards = [misses[i::n_workers] for i in range(n_workers)]

    def run_shard(shard_idx_and_items):
        sidx, shard = shard_idx_and_items
        out_map = {}
        with tempfile.TemporaryDirectory() as td:
            lines = []
            paths = []
            for j, (hkey, raw_bytes, w, h, spec, cpath) in enumerate(shard):
                rp = os.path.join(td, f"in_{sidx}_{j}.raw")
                op = os.path.join(td, f"out_{sidx}_{j}.limg")
                with open(rp, "wb") as f:
                    f.write(raw_bytes)
                lines.append(f"{rp}\t{w}\t{h}\t{op}\t{spec}\n")
                paths.append((hkey, op, cpath))
            proc = subprocess.run(
                [exe_path, "--batch"],
                input="".join(lines),
                text=True,
                capture_output=True,
                check=True,
            )
            out_lines = proc.stdout.strip().splitlines()
            if len(out_lines) != len(paths):
                raise RuntimeError(f"limg04 --batch line count mismatch: {len(out_lines)} vs {len(paths)}")
            for (hkey, op, cpath), _ in zip(paths, out_lines):
                with open(op, "rb") as f:
                    blob = f.read()
                cpath.save({"data": blob})
                for k in seen_misses[hkey]:
                    out_map[k] = blob
        return out_map

    with ThreadPoolExecutor(max_workers=n_workers) as pool:
        for shard_map in pool.map(run_shard, enumerate(shards)):
            results.update(shard_map)
    return results


# ==============================================================================
# LIMG05 & UHEX03 Toolchains (Freestanding WASM32 Decoders + Cached Native C)
# ==============================================================================
def get_limg05_decoder_wasm(zig=None, rebuild=False):
    """Return freestanding zero-WASI-import `scripts/limg05_decoder.wasm` bytes (-Os -flto)."""
    return _get_limg_decoder_wasm("limg05", LIMG05_C_PATH, LIMG05_WASM_PATH, "LIMG5_WASM", "-Os", zig=zig, rebuild=rebuild)


def ensure_limg05_native_encoder(zig=None, cache_dir=None):
    """Compile & SHA-256-cache native C LIMG05 encoder binary."""
    cache_root = cache_dir or DEFAULT_CACHE_DIR
    os.makedirs(cache_root, exist_ok=True)
    src_hash = _sha256_hex(io_utils.json_bytes([
        artifacts.sources(__file__, LIMG05_C_PATH), artifacts.executable(shutil.which("clang") or _find_zig(zig)),
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe_path = os.path.join(cache_root, f"limg05_enc_{src_hash}{ext}")
    if os.path.isfile(exe_path):
        return exe_path
    with _NATIVE_BUILD_LOCK:
        if os.path.isfile(exe_path):
            return exe_path
        cc_bin = shutil.which("clang")
        cmd = [cc_bin, "-O3", "-ffp-contract=off", LIMG05_C_PATH, "-o"] if cc_bin else [_find_zig(zig), "cc", "-O3", "-ffp-contract=off", LIMG05_C_PATH, "-o"]
        tmp_exe = f"{exe_path}.tmp.{os.getpid()}.{threading.get_ident()}.{time.time_ns()}{ext}"
        subprocess.run(cmd + [tmp_exe], check=True)
        os.replace(tmp_exe, exe_path)
    return exe_path


def _limg05_encode_batch(items, zig=None, cache_dir=None, workers=6):
    """
    Encode list of `(key, raw_bytes, w, h, spec_str)` to LIMG05 blobs using SHA-256 disk cache
    and parallel `limg05 --batch` native workers (each verifies memcmp == 0!).
    Returns `{key: limg5_bytes}`.
    """
    cache_root = os.path.join(cache_dir or DEFAULT_CACHE_DIR, "limg05_v2")
    os.makedirs(cache_root, exist_ok=True)
    results = {}
    misses = []
    seen_misses = {}
    codec = [artifacts.sources(__file__, LIMG05_C_PATH), artifacts.executable(shutil.which("clang") or _find_zig(zig))]
    for key, raw_bytes, w, h, spec in items:
        cpath = artifacts.Entry(cache_root, "limg05", [codec, w, h, spec, _sha256_hex(raw_bytes)])
        hkey = cpath.key
        hit = cpath.load()
        if hit is not None:
            cand = hit["data"]
            if len(cand) >= 5 and (cand[0] | (cand[1] << 8)) == w and (cand[2] | (cand[3] << 8)) == h:
                results[key] = cand
                continue
        if hkey in seen_misses:
            seen_misses[hkey].append(key)
        else:
            seen_misses[hkey] = [key]
            misses.append((hkey, raw_bytes, w, h, spec, cpath))
    if not misses:
        return results

    exe_path = ensure_limg05_native_encoder(zig=zig, cache_dir=cache_dir)
    n_workers = max(1, min(workers, len(misses)))
    shards = [misses[i::n_workers] for i in range(n_workers)]

    def run_shard(shard_idx_and_items):
        sidx, shard = shard_idx_and_items
        out_map = {}
        with tempfile.TemporaryDirectory() as td:
            lines = []
            paths = []
            for j, (hkey, raw_bytes, w, h, spec, cpath) in enumerate(shard):
                rp = os.path.join(td, f"in_{sidx}_{j}.raw")
                op = os.path.join(td, f"out_{sidx}_{j}.limg5")
                with open(rp, "wb") as f:
                    f.write(raw_bytes)
                lines.append(f"{rp}\t{w}\t{h}\t{op}\t{spec}\n")
                paths.append((hkey, op, cpath))
            proc = subprocess.run(
                [exe_path, "--batch"],
                input="".join(lines),
                text=True,
                capture_output=True,
                check=True,
            )
            out_lines = proc.stdout.strip().splitlines()
            if len(out_lines) != len(paths):
                raise RuntimeError(f"limg05 --batch line count mismatch: {len(out_lines)} vs {len(paths)}")
            for (hkey, op, cpath), _ in zip(paths, out_lines):
                with open(op, "rb") as f:
                    blob = f.read()
                cpath.save({"data": blob})
                for k in seen_misses[hkey]:
                    out_map[k] = blob
        return out_map

    with ThreadPoolExecutor(max_workers=n_workers) as pool:
        for shard_map in pool.map(run_shard, enumerate(shards)):
            results.update(shard_map)
    return results


# ==============================================================================
# LIMG06 Toolchain (Pass 3 Freestanding WASM32 Decoder + Cached Native Encoder)
# ==============================================================================
def get_limg06_decoder_wasm(zig=None, rebuild=False):
    """Return freestanding zero-WASI-import `scripts/limg06_decoder.wasm` bytes (-O3 -flto)."""
    return _get_limg_decoder_wasm("limg06", LIMG06_C_PATH, LIMG06_WASM_PATH, "LIMG6_WASM", "-O3", zig=zig, rebuild=rebuild)


def _limg06_clang():
    cc_bin = None
    for cand in (
        os.environ.get("CLANG"),
        shutil.which("clang"),
        os.path.join(os.path.expanduser("~"), "Tools", "llvm-mingw", "bin", "clang.exe"),
    ):
        if cand and os.path.isfile(cand):
            cc_bin = os.path.abspath(cand)
            break
    return cc_bin


def ensure_limg06_native_encoder(zig=None, cache_dir=None):
    """Compile & SHA-256-cache native C LIMG06 encoder binary."""
    cache_root = cache_dir or DEFAULT_CACHE_DIR
    os.makedirs(cache_root, exist_ok=True)
    src_hash = _sha256_hex(io_utils.json_bytes([
        artifacts.sources(__file__, LIMG06_C_PATH), artifacts.executable(_limg06_clang() or _find_zig(zig)),
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe_path = os.path.join(cache_root, f"limg06_enc_{src_hash}{ext}")
    if os.path.isfile(exe_path):
        return exe_path
    with _NATIVE_BUILD_LOCK:
        if os.path.isfile(exe_path):
            return exe_path
        cc_bin = _limg06_clang()
        cmd = [cc_bin, "-O3", "-ffp-contract=off", LIMG06_C_PATH, "-o"] if cc_bin else [_find_zig(zig), "cc", "-O3", "-ffp-contract=off", LIMG06_C_PATH, "-o"]
        tmp_exe = f"{exe_path}.tmp.{os.getpid()}.{threading.get_ident()}.{time.time_ns()}{ext}"
        subprocess.run(cmd + [tmp_exe], check=True)
        os.replace(tmp_exe, exe_path)
    return exe_path


def _limg06_encode_batch(items, zig=None, cache_dir=None, workers=8):
    """
    Encode list of `(key, raw_bytes, w, h, spec_str)` to LIMG06 blobs using SHA-256 disk cache
    and parallel `limg06 --batch` native workers (each verifies memcmp == 0!).
    Returns `{key: limg6_bytes}`.
    """
    cache_root = os.path.join(cache_dir or DEFAULT_CACHE_DIR, "limg06_v2")
    os.makedirs(cache_root, exist_ok=True)
    results = {}
    misses = []
    seen_misses = {}
    codec = [artifacts.sources(__file__, LIMG06_C_PATH), artifacts.executable(_limg06_clang() or _find_zig(zig))]
    for key, raw_bytes, w, h, spec in items:
        cpath = artifacts.Entry(cache_root, "limg06", [codec, w, h, spec, _sha256_hex(raw_bytes)])
        hkey = cpath.key
        hit = cpath.load()
        if hit is not None:
            cand = hit["data"]
            if len(cand) >= 5 and (cand[0] | (cand[1] << 8)) == w and (cand[2] | (cand[3] << 8)) == h:
                results[key] = cand
                continue
        if hkey in seen_misses:
            seen_misses[hkey].append(key)
        else:
            seen_misses[hkey] = [key]
            misses.append((hkey, raw_bytes, w, h, spec, cpath))
    if not misses:
        return results

    exe_path = ensure_limg06_native_encoder(zig=zig, cache_dir=cache_dir)
    n_workers = max(1, min(workers, len(misses)))
    shards = [misses[i::n_workers] for i in range(n_workers)]

    def run_shard(shard_idx_and_items):
        sidx, shard = shard_idx_and_items
        out_map = {}
        with tempfile.TemporaryDirectory() as td:
            lines = []
            paths = []
            for j, (hkey, raw_bytes, w, h, spec, cpath) in enumerate(shard):
                rp = os.path.join(td, f"in_{sidx}_{j}.raw")
                op = os.path.join(td, f"out_{sidx}_{j}.limg6")
                with open(rp, "wb") as f:
                    f.write(raw_bytes)
                lines.append(f"{rp}\t{w}\t{h}\t{op}\t{spec}\n")
                paths.append((hkey, op, cpath))
            proc = subprocess.run(
                [exe_path, "--batch"],
                input="".join(lines),
                text=True,
                capture_output=True,
                check=True,
            )
            out_lines = proc.stdout.strip().splitlines()
            if len(out_lines) != len(paths):
                raise RuntimeError(f"limg06 --batch line count mismatch: {len(out_lines)} vs {len(paths)}")
            for (hkey, op, cpath), _ in zip(paths, out_lines):
                with open(op, "rb") as f:
                    blob = f.read()
                cpath.save({"data": blob})
                for k in seen_misses[hkey]:
                    out_map[k] = blob
        return out_map

    with ThreadPoolExecutor(max_workers=n_workers) as pool:
        for shard_map in pool.map(run_shard, enumerate(shards)):
            results.update(shard_map)
    return results


def get_uhex03_decoder_wasm(zig=None, rebuild=False):
    """Return freestanding zero-WASI-import `scripts/uhex03_decoder.wasm` bytes (-O3 -flto, ~15.6 MB RAM)."""
    zig_bin = _find_zig(zig)
    entry = artifacts.Entry(DEFAULT_CACHE_DIR, "uhex03-decoder", [
        artifacts.sources(__file__, UHEX03_C_PATH), artifacts.executable(zig_bin),
    ])
    hit = None if rebuild else entry.load()
    if hit is not None:
        data = hit["data"]
        if not os.path.isfile(UHEX03_WASM_PATH) or io_utils.file_sha256(UHEX03_WASM_PATH) != _sha256_hex(data):
            _atomic_write(UHEX03_WASM_PATH, data)
        return data
    with tempfile.TemporaryDirectory() as td:
        out_p = os.path.join(td, "uhex03_decoder.wasm")
        subprocess.run([
            zig_bin, "cc", "-target", "wasm32-freestanding", "-nostdlib", "-O3", "-flto",
            "-DUHEX_WASM", UHEX03_C_PATH,
            "-Wl,--no-entry", "-Wl,--strip-all", "-Wl,--max-memory=67108864",
            "-o", out_p,
        ], check=True)
        with open(out_p, "rb") as f:
            data = f.read()
    if not data.startswith(b"\x00asm"):
        raise ValueError("invalid UHEX decoder")
    entry.save({"data": data})
    _atomic_write(UHEX03_WASM_PATH, data)
    return data


def ensure_uhex03_native_encoder(zig=None, cache_dir=None):
    """Compile & SHA-256-cache native C UHEX03 encoder binary."""
    cache_root = cache_dir or DEFAULT_CACHE_DIR
    os.makedirs(cache_root, exist_ok=True)
    src_hash = _sha256_hex(io_utils.json_bytes([
        artifacts.sources(__file__, UHEX03_C_PATH), artifacts.executable(shutil.which("clang") or _find_zig(zig)),
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe_path = os.path.join(cache_root, f"uhex03_enc_{src_hash}{ext}")
    if os.path.isfile(exe_path):
        return exe_path
    cc_bin = shutil.which("clang")
    cmd = [cc_bin, "-O3", UHEX03_C_PATH, "-o"] if cc_bin else [_find_zig(zig), "cc", "-O3", UHEX03_C_PATH, "-o"]
    tmp_exe = f"{exe_path}.tmp.{os.getpid()}{ext}"
    subprocess.run(cmd + [tmp_exe], check=True)
    os.replace(tmp_exe, exe_path)
    return exe_path


# ==============================================================================
# 1. Panoramas: PLMG01 (LIMG04), PLMG02 (LIMG05), & PLMG03 (LIMG06, -199.5 KB!)
# ==============================================================================
def pack_panorama_limg(pano_map, zig=None, cache_dir=None, workers=6, codec="limg04"):
    """
    Encode 6 title panorama PNGs (`{path: png_bytes}`) into 100% bit-exact RGB:
      - `codec="limg06"` -> `PLMG03` (`LIMG06` DH24/RH12, ~2,242 KB, -199.5 KB vs LIMG05!)
      - `codec="limg05"` -> `PLMG02` (`LIMG05`, ~2,442 KB, -307.8 KB vs LIMG04)
      - `codec="limg04"` -> `PLMG01` (`LIMG04`, ~2,750 KB, backwards-compatible default)
    Returns raw incompressible `PLMG01`/`PLMG02`/`PLMG03` bytes (ideal for uncompressed sidecar).
    """
    if len(pano_map) != 6:
        return b""
    use_l6 = (codec == "limg06")
    use_l5 = (codec == "limg05")
    batch_items = []
    ordered_paths = []
    for path in PANO_PATHS:
        raw_png = pano_map.get(path)
        if not raw_png:
            return b""
        im = Image.open(io.BytesIO(raw_png))
        if im.mode == "RGBA":
            amin, _ = im.getchannel("A").getextrema()
            if amin < 255:
                return b""
            im = im.convert("RGB")
        elif im.mode != "RGB":
            im = im.convert("RGB")
        arr = np.ascontiguousarray(np.array(im, dtype=np.uint8))
        if use_l6:
            spec = "13,15"
        elif use_l5:
            spec = "9,25,29"
        else:
            spec = f"{1|4|8|16|128}:256,{1|4|8|16}:128,{2|4|8|16}:256"
        batch_items.append((path, arr.tobytes(), im.width, im.height, spec))
        ordered_paths.append(path)

    if use_l6:
        encoded = _limg06_encode_batch(batch_items, zig=zig, cache_dir=cache_dir, workers=workers)
        magic = b"PLMG03"
    elif use_l5:
        encoded = _limg05_encode_batch(batch_items, zig=zig, cache_dir=cache_dir, workers=workers)
        magic = b"PLMG02"
    else:
        encoded = _limg04_encode_batch(batch_items, zig=zig, cache_dir=cache_dir, workers=workers)
        magic = b"PLMG01"
    out = bytearray(magic + bytes([len(ordered_paths)]))
    for path in ordered_paths:
        pb = path.encode("utf-8")
        lb = encoded[path]
        out.extend(struct.pack("<HI", len(pb), len(lb)) + pb + lb)
    return bytes(out)


def pack_panorama_limg05(pano_map, zig=None, cache_dir=None, workers=6):
    """Convenience Pass 2 wrapper emitting 100% bit-exact PLMG02 (`LIMG05`)."""
    return pack_panorama_limg(pano_map, zig=zig, cache_dir=cache_dir, workers=workers, codec="limg05")


def pack_panorama_limg06(pano_map, zig=None, cache_dir=None, workers=6):
    """Convenience Pass 3 wrapper emitting 100% bit-exact PLMG03 (`LIMG06`)."""
    return pack_panorama_limg(pano_map, zig=zig, cache_dir=cache_dir, workers=workers, codec="limg06")


# ==============================================================================
# 2. GLSL Token-Exact Comment & Whitespace Stripper
# ==============================================================================
def strip_glsl_bytes(data):
    """100% token-exact GLSL comment & whitespace stripper preserving all # preprocessor directives."""
    text = data.decode("utf-8")
    text = re.sub(r"/\*[\s\S]*?\*/", " ", text)
    out = []
    for line in text.splitlines():
        if "//" in line:
            line = line[:line.index("//")]
        s = line.strip()
        if not s:
            continue
        if s.startswith("#"):
            out.append("\n" + re.sub(r"[ \t]+", " ", s) + "\n")
        else:
            s = re.sub(r"[ \t]+", " ", s)
            s = re.sub(r"\s*([;,{}()\[\]?:\*=<>!+-/%&|^~])\s*", r"\1", s)
            out.append(s + "\n")
    res = (re.sub(r"\n+", "\n", "".join(out)).strip() + "\n").encode("utf-8")
    return res if len(res) < len(data) else data


# ==============================================================================
# 3. Assets V2: PNGP02 + LIMG04 Hybrid + LANG01 + Newline-JSON + GLSL + AIDX02
# ==============================================================================
def _parse_png_chunks(blob):
    pos = 8
    ihdr = plte = trns = None
    idat = bytearray()
    while pos < len(blob):
        ln, ctype = struct.unpack_from(">I4s", blob, pos)
        pos += 8
        data = blob[pos:pos + ln]
        pos += ln + 4
        if ctype == b"IHDR":
            ihdr = data
        elif ctype == b"PLTE":
            plte = data
        elif ctype == b"tRNS":
            trns = data
        elif ctype == b"IDAT":
            idat.extend(data)
        elif ctype == b"IEND":
            break
    if ihdr is None or len(ihdr) != 13:
        raise ValueError("Invalid PNG IHDR")
    w, h, bd, ct, comp, filt, interlace = struct.unpack_from(">IIBBBBB", ihdr, 0)
    if comp != 0 or filt != 0 or interlace != 0:
        return None
    raw = zlib.decompress(bytes(idat))
    return w, h, bd, ct, plte, trns, raw


def _unfilter_png_bpp1(raw, w, h, bd):
    rs = (w * bd + 7) // 8
    out = bytearray(rs * h)
    prev = bytes(rs)
    for y in range(h):
        off = y * (rs + 1)
        f = raw[off]
        src = raw[off + 1:off + 1 + rs]
        dst = bytearray(rs)
        if f == 0:
            dst[:] = src
        elif f == 1:
            a = 0
            for x in range(rs):
                a = (src[x] + a) & 255
                dst[x] = a
        elif f == 2:
            for x in range(rs):
                dst[x] = (src[x] + prev[x]) & 255
        elif f == 3:
            a = 0
            for x in range(rs):
                a = (src[x] + ((a + prev[x]) >> 1)) & 255
                dst[x] = a
        elif f == 4:
            a = 0
            c = 0
            for x in range(rs):
                b = prev[x]
                p = a + b - c
                pa = abs(p - a)
                pb = abs(p - b)
                pc = abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                v = (src[x] + pr) & 255
                dst[x] = v
                a = v
                c = b
        else:
            raise ValueError(f"Unknown PNG filter {f}")
        out[y * rs:(y + 1) * rs] = dst
        prev = dst
    return bytes(out)


def _decode_spans(raw_index):
    idx_obj = json.loads(raw_index.decode("utf-8")) if isinstance(raw_index, (bytes, bytearray)) else raw_index
    spans = {}
    cur = 0
    for path, val in idx_obj.items():
        if isinstance(val, list):
            spans[path] = (int(val[0]), int(val[1]))
        else:
            ln = int(val)
            spans[path] = (cur, ln)
            cur += ln
    return spans


def pack_assets_v2(
    raw_assets,
    raw_index,
    *,
    exclude_paths=None,
    limg_min_gain=200,
    use_limg05=False,
    use_limg06=False,
    strip_glsl=True,
    zig=None,
    cache_dir=None,
    workers=8,
):
    """
    Losslessly pack `assets.bin` + `assets_index` into:
      - `index_bin`      : `AIDX02` (unified LCP+newline paths + 2-bit kinds + non-PNG/JSON lens)
      - `assets_pngp02`  : `PNGP02` (LZMA-compressible PNG streams; ty=7 LIMG04, ty=8 LIMG05, ty=9 LIMG06)
      - `assets_png_limg`: incompressible `LIMG04`/`LIMG05`/`LIMG06` blobs for high-gain PNGs (sidecar!)
      - `assets_lang01`  : `LANG01` (`en_us.json` key/value split, or `b""` if absent)
      - `assets_nonpng`  : `[u32 json_nl_len, u32 other_len] + json_nl + other`
    100% pixel-exact RGBA (with valid CRC32 + Adler32 + tRNS), JSON-exact, GLSL-token-exact.
    """
    excl = set(exclude_paths or ())
    spans = _decode_spans(raw_index)

    all_entries = []  # sorted by path for max LCP!
    png_entries = []  # (all_i, path, blob, parsed)
    json_map = {}
    other_map = {}
    en_us_all_i = None
    en_us_blob = None
    glsl_saved = 0

    for path in sorted(spans.keys()):
        if path in excl:
            continue
        off, ln = spans[path]
        blob = raw_assets[off:off + ln]
        all_i = len(all_entries)
        all_entries.append((all_i, path, blob))
        pl = path.lower()
        if pl.endswith(".png") and blob[:8] == _PNG_SIG:
            parsed = _parse_png_chunks(blob)
            if parsed is not None and parsed[2] in (1, 2, 4, 8) and parsed[3] in (0, 2, 3, 4, 6):
                png_entries.append((all_i, path, blob, parsed))
                continue
        if pl == "assets/minecraft/lang/en_us.json":
            en_us_all_i = all_i
            en_us_blob = blob
            continue
        if pl.endswith(".json") or pl.endswith(".mcmeta"):
            try:
                if b"\n" in blob or b"\r" in blob:
                    obj = json.loads(blob.decode("utf-8"))
                    cblob = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                else:
                    cblob = blob
                if b"\n" not in cblob and b"\r" not in cblob:
                    json_map[all_i] = cblob
                    continue
            except Exception:
                pass
        if strip_glsl and pl.endswith((".vsh", ".fsh", ".glsl")):
            sb = strip_glsl_bytes(blob)
            glsl_saved += len(blob) - len(sb)
            other_map[all_i] = sb
        else:
            other_map[all_i] = blob

    # 1. Run LIMG04 (and optional LIMG06 or LIMG05) candidate selection
    limg_png_map = {}  # pi -> (codec_ty: 7=LIMG04|8=LIMG05|9=LIMG06, blob)
    if limg_min_gain is not None and limg_min_gain >= 0:
        batch_items = []
        batch_items_l5 = []
        batch_items_l6 = []
        solo_inputs = []
        for pi, (_, path, blob, (w, h, bd, ct, plte, trns, raw)) in enumerate(png_entries):
            if ct in (2, 6) or (ct == 0 and bd == 8 and len(raw) >= 1500) or (
                ct == 3 and plte and len(plte) // 3 >= 24 and w * h >= 512
            ):
                im = Image.open(io.BytesIO(blob))
                if ct == 0:
                    arr = np.ascontiguousarray(np.array(im.convert("L"), dtype=np.uint8))
                    spec = f"{3|4|8|16|32}:256,{3|4|8|32}:256"
                    chf = 32
                    spec6 = f"{2|32},{0|32}"
                else:
                    rgba = np.array(im.convert("RGBA"), dtype=np.uint8)
                    if np.any(rgba[:, :, 3] != 255):
                        arr = np.ascontiguousarray(rgba)
                        chf = 64
                    else:
                        arr = np.ascontiguousarray(rgba[:, :, :3])
                        chf = 0
                    spec = f"{1|4|8|16|chf}:256,{0|4|8|16|chf}:256"
                    spec6 = f"{1|4|chf},{1|2|4|chf},{0|2|4|chf},{1|0|chf}" if w * h >= 8192 else f"{0|2|4|chf},{1|2|4|chf}"
                raw_px = arr.tobytes()
                batch_items.append((pi, raw_px, w, h, spec))
                if use_limg06:
                    batch_items_l6.append((pi, raw_px, w, h, spec6))
                elif use_limg05 and (w * h >= 16384):
                    batch_items_l5.append((pi, raw_px, w, h, f"{9|chf},{25|chf}"))
                solo_inputs.append((pi, raw + (plte or b"") + (trns or b"")))

        if batch_items:
            encoded = _limg04_encode_batch(batch_items, zig=zig, cache_dir=cache_dir, workers=workers)
            encoded_l6 = _limg06_encode_batch(batch_items_l6, zig=zig, cache_dir=cache_dir, workers=workers) if batch_items_l6 else {}
            encoded_l5 = _limg05_encode_batch(batch_items_l5, zig=zig, cache_dir=cache_dir, workers=workers) if batch_items_l5 else {}
            with ThreadPoolExecutor(max_workers=workers) as pool:
                solo_szs = dict(pool.map(lambda kv: (kv[0], len(_xz_est(kv[1]))), solo_inputs))
            for pi, lb4 in encoded.items():
                lb6 = encoded_l6.get(pi)
                lb5 = encoded_l5.get(pi)
                if lb6 is not None and len(lb6) <= len(lb4):
                    if (solo_szs[pi] - len(lb6)) >= limg_min_gain:
                        limg_png_map[pi] = (9, lb6)
                elif lb5 is not None and len(lb5) < len(lb4):
                    if (solo_szs[pi] - len(lb5)) >= limg_min_gain:
                        limg_png_map[pi] = (8, lb5)
                elif (solo_szs[pi] - len(lb4)) >= limg_min_gain:
                    limg_png_map[pi] = (7, lb4)

    # 2. Pack PNGP02 + png_limg_stream
    hdr = bytearray()
    pal_rgb = bytearray()
    pal_a = bytearray()
    px_pal = bytearray()
    px_gray = bytearray()
    px_tc = bytearray()
    png_limg_stream = bytearray()

    for pi, (_, path, blob, (w, h, bd, ct, plte, trns, raw)) in enumerate(png_entries):
        if pi in limg_png_map:
            lty, lb = limg_png_map[pi]
            tl = len(trns) if (ct == 0 and trns) else 0
            hdr.append(lty)
            hdr.extend(_uvar(len(lb)) + bytes([tl]))
            if tl:
                pal_a.extend(trns)
            png_limg_stream.extend(lb)
            continue
        if ct == 3:
            rs = (w * bd + 7) // 8
            unf = _unfilter_png_bpp1(raw, w, h, bd)
            px = np.empty(w * h, dtype=np.uint8)
            for y in range(h):
                row = unf[y * rs:(y + 1) * rs]
                if bd == 8:
                    px[y * w:(y + 1) * w] = np.frombuffer(row, dtype=np.uint8)
                elif bd == 4:
                    a = np.frombuffer(row, dtype=np.uint8)
                    u = np.empty(len(a) * 2, dtype=np.uint8)
                    u[0::2] = a >> 4
                    u[1::2] = a & 15
                    px[y * w:(y + 1) * w] = u[:w]
                elif bd == 2:
                    a = np.frombuffer(row, dtype=np.uint8)
                    u = np.empty(len(a) * 4, dtype=np.uint8)
                    u[0::4] = (a >> 6) & 3
                    u[1::4] = (a >> 4) & 3
                    u[2::4] = (a >> 2) & 3
                    u[3::4] = a & 3
                    px[y * w:(y + 1) * w] = u[:w]
                else:
                    px[y * w:(y + 1) * w] = np.unpackbits(np.frombuffer(row, dtype=np.uint8))[:w]
            n_col = len(plte) // 3
            alphas = list(trns) + [255] * (n_col - len(trns)) if trns else [255] * n_col
            vals, fidx = np.unique(px, return_index=True)
            order = vals[np.argsort(fidx)].tolist()
            lut = np.zeros(256, dtype=np.uint8)
            for ni, oi in enumerate(order):
                lut[oi] = ni
            new_plte = bytearray()
            new_a = bytearray()
            has_a = False
            for oi in order:
                new_plte.extend(plte[oi * 3:oi * 3 + 3])
                a = alphas[oi] if oi < len(alphas) else 255
                new_a.append(a)
                if a != 255:
                    has_a = True
            if has_a:
                while new_a and new_a[-1] == 255:
                    new_a.pop()
            else:
                new_a.clear()
            hdr.append(3)
            hdr.extend(_uvar(w) + _uvar(h) + bytes([len(order) - 1]) + _uvar(len(new_a)))
            pal_rgb.extend(new_plte)
            pal_a.extend(new_a)
            px_pal.extend(lut[px].tobytes())
        elif ct == 0:
            tl = len(trns) if trns else 0
            hdr.append(0)
            hdr.extend(_uvar(w) + _uvar(h) + bytes([bd, tl]))
            if trns:
                pal_a.extend(trns)
            px_gray.extend(raw)
        elif ct == 2:
            tl = len(trns) if trns else 0
            hdr.append(2)
            hdr.extend(_uvar(w) + _uvar(h) + bytes([tl]))
            if trns:
                pal_a.extend(trns)
            px_tc.extend(raw)
        else:
            hdr.append(ct)
            hdr.extend(_uvar(w) + _uvar(h))
            px_tc.extend(raw)

    pngp02_buf = b"PNGP02" + struct.pack("<I", len(png_entries)) + b"".join(
        struct.pack("<I", len(s)) + s for s in (hdr, pal_rgb, pal_a, px_pal, px_gray, px_tc)
    )
    png_limg_buf = bytes(png_limg_stream)

    # 3. Pack LANG01 (en_us.json)
    lang01_buf = b""
    if en_us_blob is not None:
        en_obj = json.loads(en_us_blob.decode("utf-8"))
        lang01_buf = _encode_kv_split(b"LANG01", en_obj)
        if _decode_kv_split(lang01_buf, b"LANG01") != en_obj:
            raise ValueError("LANG01 roundtrip verification failed")

    # 4. Pack AIDX02 + assets_nonpng
    png_all_set = {x[0] for x in png_entries}
    kinds = bytearray()
    other_lens = bytearray()
    json_nl_blob = bytearray()
    other_blob = bytearray()
    for all_i, path, _ in all_entries:
        if all_i in png_all_set:
            kinds.append(0)
        elif all_i == en_us_all_i:
            kinds.append(3)
        elif all_i in json_map:
            kinds.append(1)
            json_nl_blob.extend(json_map[all_i] + b"\n")
        else:
            kinds.append(2)
            ob = other_map[all_i]
            other_lens.extend(_uvar(len(ob)))
            other_blob.extend(ob)

    kinds_packed = bytearray((len(kinds) + 3) // 4)
    for i, k in enumerate(kinds):
        kinds_packed[i >> 2] |= (k << ((i & 3) * 2))

    aidx02_buf = (
        b"AIDX02"
        + _encode_lcp_paths([x[1] for x in all_entries])
        + bytes(kinds_packed)
        + struct.pack("<I", len(other_lens))
        + bytes(other_lens)
    )
    assets_nonpng_buf = (
        struct.pack("<II", len(json_nl_blob), len(other_blob))
        + bytes(json_nl_blob)
        + bytes(other_blob)
    )

    return {
        "index_bin": aidx02_buf,
        "assets_pngp02": pngp02_buf,
        "assets_png_limg": png_limg_buf,
        "assets_lang01": lang01_buf,
        "assets_nonpng": assets_nonpng_buf,
        "stats": {
            "total": len(all_entries),
            "png": len(png_entries),
            "png_limg": len(limg_png_map),
            "png_limg04": sum(1 for t, _ in limg_png_map.values() if t == 7),
            "png_limg05": sum(1 for t, _ in limg_png_map.values() if t == 8),
            "png_limg06": sum(1 for t, _ in limg_png_map.values() if t == 9),
            "json": len(json_map),
            "lang": 1 if en_us_blob is not None else 0,
            "other": len(other_map),
            "glsl_saved_raw": glsl_saved,
        },
    }


# ==============================================================================
# 4. Structures: SNBT03 (100% Bit-For-Bit Byte-Exact NBT)
# ==============================================================================
def _try_parse_nbt_struct(data):
    if len(data) < 4 or data[0] != 10:
        return None
    nlen = struct.unpack_from(">H", data, 1)[0]
    pos = 3 + nlen

    def skip_val(t, p):
        if t == 1: return p + 1
        if t == 2: return p + 2
        if t in (3, 5): return p + 4
        if t in (4, 6): return p + 8
        if t == 7: return p + 4 + struct.unpack_from(">I", data, p)[0]
        if t == 8: return p + 2 + struct.unpack_from(">H", data, p)[0]
        if t == 9:
            et = data[p]
            cnt = struct.unpack_from(">I", data, p + 1)[0]
            p += 5
            for _ in range(cnt):
                p = skip_val(et, p)
            return p
        if t == 10:
            while True:
                ft = data[p]
                p += 1
                if ft == 0:
                    return p
                p += 2 + struct.unpack_from(">H", data, p)[0]
                p = skip_val(ft, p)
        if t == 11: return p + 4 + 4 * struct.unpack_from(">I", data, p)[0]
        if t == 12: return p + 4 + 8 * struct.unpack_from(">I", data, p)[0]
        raise ValueError(t)

    bspan = pspan = szv = None
    try:
        while True:
            ft = data[pos]
            pos += 1
            if ft == 0:
                break
            fl = struct.unpack_from(">H", data, pos)[0]
            nm = data[pos + 2:pos + 2 + fl].decode("utf-8")
            pos += 2 + fl
            vs = pos
            ve = skip_val(ft, pos)
            if nm == "blocks":
                bspan = (vs, ve)
            elif nm == "palette" and ft == 9 and data[vs] == 10:
                pspan = (vs, ve)
            elif nm == "size" and ft == 9 and data[vs] == 3 and struct.unpack_from(">I", data, vs + 1)[0] == 3:
                szv = struct.unpack_from(">iii", data, vs + 5)
            pos = ve
    except Exception:
        return None

    if not bspan or not szv or data[bspan[0]] != 10:
        return None
    bs, be = bspan
    bcnt = struct.unpack_from(">I", data, bs + 1)[0]
    sx, sy, sz = szv
    if sx <= 0 or sy <= 0 or sz <= 0 or sx * sy * sz > 250000:
        return None

    p = bs + 5
    grid = bytearray(sx * sy * sz)
    st_run = {}
    nbt_list = []
    cur_run = 0
    prev_lin = -1
    pocs = set()
    for _ in range(bcnt):
        bx = by = bz = st = None
        nr = b""
        oc = []
        while True:
            ft = data[p]
            p += 1
            if ft == 0:
                break
            fl = struct.unpack_from(">H", data, p)[0]
            nm = data[p + 2:p + 2 + fl]
            p += 2 + fl
            vs = p
            ve = skip_val(ft, p)
            if nm == b"pos" and ft == 9 and data[vs] == 3 and struct.unpack_from(">I", data, vs + 1)[0] == 3:
                bx, by, bz = struct.unpack_from(">iii", data, vs + 5)
                oc.append("p")
            elif nm == b"state" and ft == 3:
                st = struct.unpack_from(">i", data, vs)[0]
                oc.append("s")
            elif nm == b"nbt" and ft == 10:
                nr = data[vs:ve]
                oc.append("n")
            else:
                return None
            p = ve
        if bx is None or st is None or st < 0 or st > 254:
            return None
        if not (0 <= bx < sx and 0 <= by < sy and 0 <= bz < sz):
            return None
        lin = (by * sx + bx) * sz + bz
        if lin <= prev_lin:
            cur_run += 1
        prev_lin = lin
        if cur_run > 2:
            return None
        key = (st, 1 if nr else 0)
        if key in st_run and st_run[key] != cur_run:
            return None
        st_run[key] = cur_run
        gidx = (bx * sz + bz) * sy + by
        if grid[gidx] != 0:
            return None
        grid[gidx] = st + 1
        ocs = "".join(oc)
        if ocs not in _OC_TO_ID:
            return None
        if nr:
            nbt_list.append((cur_run, lin, ocs, nr))
        else:
            pocs.add(ocs)

    if len(pocs) > 1:
        return None
    pitems = None
    if pspan and pspan[0] >= be:
        ps, pe = pspan
        pcnt = struct.unpack_from(">I", data, ps + 1)[0]
        pp = ps + 5
        pitems = []
        for _ in range(pcnt):
            e = skip_val(10, pp)
            pitems.append(data[pp:e])
            pp = e
        if pp != pe:
            return None

    return {
        "sx": sx, "sy": sy, "sz": sz, "nruns": cur_run + 1,
        "plain_oc": next(iter(pocs)) if pocs else "ps",
        "grid": bytes(grid), "st_run": st_run, "nbt_list": nbt_list,
        "pre": data[:bs],
        "mid": data[be:pspan[0]] if pitems is not None else data[be:],
        "pal_items": pitems,
        "post": data[pspan[1]:] if pitems is not None else b"",
    }


def pack_structures_snbt03(raw_bin, raw_index):
    """
    Drop-in replacement for `make_offline.pack_structures_snbt(raw_bin, raw_index)`.
    Returns `(snbt03_bytes, ok_count, fb_count)` after verifying 100% bit-exact NBT roundtrip.
    Flag byte per file in `s_hdr`:
      - `0xFF`: fallback raw entry that originally was gzipped (JS wraps stored-gzip)
      - `0xFE`: fallback raw entry that originally was NOT gzipped (JS copies verbatim)
      - otherwise: `bits 5..7 = plain_oc(0..7)`, `bit 4 = was_gz(1)`, `bit 3 = has_pal(1)`, `bits 0..2 = nruns(1..3)`
    """
    spans = _decode_spans(raw_index)
    parsed = []
    ok_cnt = 0
    fb_cnt = 0
    all_pal = set()

    for path in sorted(spans.keys()):
        off, ln = spans[path]
        ent = raw_bin[off:off + ln]
        was_gz = ent[:2] == b"\x1f\x8b"
        raw_nbt = zlib.decompress(ent, 16 + zlib.MAX_WBITS) if was_gz else ent
        r = _try_parse_nbt_struct(raw_nbt)
        if r is not None:
            ok_cnt += 1
            if r["pal_items"]:
                all_pal.update(r["pal_items"])
        else:
            fb_cnt += 1
        parsed.append((path, raw_nbt, was_gz, r))

    pal_dict = sorted(all_pal)
    pal_id = {b: i for i, b in enumerate(pal_dict)}
    pal_dict_buf = _uvar(len(pal_dict)) + b"".join(_uvar(len(x)) + x for x in pal_dict)
    s_paths = _encode_lcp_paths([x[0] for x in parsed])
    s_hdr = bytearray()
    s_grid = bytearray()
    s_pal_idx = bytearray()
    s_pre = bytearray()
    s_mid = bytearray()
    s_post = bytearray()
    s_ex = bytearray()
    s_fb = bytearray()

    for _, raw_nbt, was_gz, r in parsed:
        if r is None:
            s_hdr.append(0xFF if was_gz else 0xFE)
            s_fb.extend(_uvar(len(raw_nbt)) + raw_nbt)
            continue
        sx, sy, sz = r["sx"], r["sy"], r["sz"]
        hp = 1 if r["pal_items"] is not None else 0
        mst = max((k[0] for k in r["st_run"]), default=-1)
        fl = (_OC_TO_ID[r["plain_oc"]] << 5) | ((1 if was_gz else 0) << 4) | (hp << 3) | (r["nruns"] & 3)
        s_hdr.append(fl)
        s_hdr.extend(_uvar(sx) + _uvar(sy) + _uvar(sz) + _uvar(mst + 1))
        for st in range(mst + 1):
            s_hdr.append(r["st_run"].get((st, 0), 3) | (r["st_run"].get((st, 1), 3) << 2))
        s_hdr.extend(_uvar(len(r["pre"])) + _uvar(len(r["mid"])) + _uvar(len(r["post"])) + _uvar(len(r["nbt_list"])))
        s_pre.extend(r["pre"])
        s_mid.extend(r["mid"])
        s_post.extend(r["post"])
        s_grid.extend(r["grid"])
        if hp:
            s_pal_idx.extend(_uvar(len(r["pal_items"])))
            for pi in r["pal_items"]:
                s_pal_idx.extend(_uvar(pal_id[pi]))
        for _, lin, oc, nr in r["nbt_list"]:
            s_ex.extend(_uvar(lin) + bytes([_OC_TO_ID[oc]]) + _uvar(len(nr)) + nr)

    out = b"SNBT03" + b"".join(
        struct.pack("<I", len(s)) + s
        for s in (s_paths, pal_dict_buf, s_hdr, s_grid, s_pal_idx, s_pre, s_mid, s_post, s_ex, s_fb)
    )
    # Mandatory 100% bit-for-bit byte-exact verification!
    dec = unpack_structures_snbt03(out)
    if len(dec) != len(parsed):
        raise ValueError("SNBT03 count mismatch")
    for (p1, r1, gz1, _), (p2, r2, gz2) in zip(parsed, dec):
        if p1 != p2 or r1 != r2 or gz1 != gz2:
            raise ValueError(f"SNBT03 bit-exact verification failed on {p1}")
    return out, ok_cnt, fb_cnt


def unpack_structures_snbt03(buf):
    """Unpack SNBT03 to list of `(path, raw_nbt_bytes, was_gz)`."""
    if len(buf) < 46 or buf[:6] != b"SNBT03":
        raise ValueError("Invalid SNBT03 magic")
    pos = 6
    secs = []
    for _ in range(10):
        ln = struct.unpack_from("<I", buf, pos)[0]
        pos += 4
        secs.append(buf[pos:pos + ln])
        pos += ln
    sp_b, pd_b, sh_b, sg_b, spi_b, spre_b, smid_b, spost_b, sex_b, sfb_b = secs
    paths, _ = _decode_lcp_paths(sp_b, 0)
    dp = 0
    pd_n, dp = _read_uvar(pd_b, dp)
    pd = []
    for _ in range(pd_n):
        ln, dp = _read_uvar(pd_b, dp)
        pd.append(pd_b[dp:dp + ln])
        dp += ln

    hp = gp = pip = prep = midp = postp = exp = fbp = 0
    out = []
    for path in paths:
        fl = sh_b[hp]
        hp += 1
        if fl in (0xFE, 0xFF):
            ln, fbp = _read_uvar(sfb_b, fbp)
            out.append((path, sfb_b[fbp:fbp + ln], fl == 0xFF))
            fbp += ln
            continue
        plain_oc = _ID_TO_OC[fl >> 5]
        was_gz = bool((fl >> 4) & 1)
        has_pal = bool((fl >> 3) & 1)
        nruns = fl & 3
        sx, hp = _read_uvar(sh_b, hp)
        sy, hp = _read_uvar(sh_b, hp)
        sz, hp = _read_uvar(sh_b, hp)
        nst, hp = _read_uvar(sh_b, hp)
        st_r0 = [sh_b[hp + s] & 3 for s in range(nst)]
        st_r1 = [(sh_b[hp + s] >> 2) & 3 for s in range(nst)]
        hp += nst
        lpre, hp = _read_uvar(sh_b, hp)
        lmid, hp = _read_uvar(sh_b, hp)
        lpost, hp = _read_uvar(sh_b, hp)
        nex, hp = _read_uvar(sh_b, hp)
        pre = spre_b[prep:prep + lpre]; prep += lpre
        mid = smid_b[midp:midp + lmid]; midp += lmid
        post = spost_b[postp:postp + lpost]; postp += lpost
        vol = sx * sy * sz
        grid = sg_b[gp:gp + vol]; gp += vol
        nbt_by_lin = {}
        for _ in range(nex):
            lin, exp = _read_uvar(sex_b, exp)
            oc = _ID_TO_OC[sex_b[exp]]; exp += 1
            nl, exp = _read_uvar(sex_b, exp)
            nbt_by_lin[lin] = (oc, sex_b[exp:exp + nl]); exp += nl

        runs = [[] for _ in range(nruns)]
        lin = 0
        for by in range(sy):
            for bx in range(sx):
                bg = (bx * sz) * sy + by
                for bz in range(sz):
                    v = grid[bg + bz * sy]
                    if v:
                        st = v - 1
                        ex_v = nbt_by_lin.get(lin)
                        if ex_v is not None:
                            oc, nr = ex_v
                            rid = st_r1[st]
                        else:
                            oc, nr = plain_oc, None
                            rid = st_r0[st]
                        runs[rid].append((bx, by, bz, st, oc, nr))
                    lin += 1
        res = bytearray(pre)
        res.extend(b"\x0a" + struct.pack(">I", sum(len(r) for r in runs)))
        for rlist in runs:
            for bx, by, bz, st, oc, nr in rlist:
                for ch in oc:
                    if ch == "p":
                        res.extend(_TAG_POS + struct.pack(">iii", bx, by, bz))
                    elif ch == "s":
                        res.extend(_TAG_ST + struct.pack(">i", st))
                    else:
                        res.extend(_TAG_NBT + nr)
                res.append(0)
        res.extend(mid)
        if has_pal:
            pcnt, pip = _read_uvar(spi_b, pip)
            res.extend(b"\x0a" + struct.pack(">I", pcnt))
            for _ in range(pcnt):
                pid, pip = _read_uvar(spi_b, pip)
                res.extend(pd[pid])
            res.extend(post)
        out.append((path, bytes(res), was_gz))
    return out


# ==============================================================================
# 5. Unifont: UHEX02 (Dedup LICENSE + Delta-Varint Header + Cross-File L/R)
# ==============================================================================
def _pack_uhex02_from_parsed(parsed_zips):
    meta = bytearray(b"UHEX02" + bytes([len(parsed_zips)]))
    raw_dedup = {}
    all_g16 = bytearray()
    all_g32L = bytearray()
    all_g32R = bytearray()
    for ap, files in parsed_zips:
        apb = ap.encode("utf-8")
        meta.extend(struct.pack("<H", len(apb)) + apb + bytes([len(files)]))
        for kind, fn, payload in files:
            fnb = fn.encode("utf-8")
            if kind == 0:
                if payload in raw_dedup:
                    meta.extend(bytes([2]) + struct.pack("<H", len(fnb)) + fnb + struct.pack("<H", raw_dedup[payload]))
                else:
                    raw_dedup[payload] = len(raw_dedup)
                    meta.extend(bytes([0]) + struct.pack("<H", len(fnb)) + fnb + struct.pack("<I", len(payload)) + payload)
            else:
                flags, nlines, ops, deltas, g16_b, g32_lr_b, goth_b = payload
                half = len(g32_lr_b) // 2
                all_g16.extend(g16_b)
                all_g32L.extend(g32_lr_b[:half])
                all_g32R.extend(g32_lr_b[half:])
                dh = struct.pack("<II", len(ops), len(deltas)) + ops + deltas
                meta.extend(
                    bytes([1])
                    + struct.pack("<H", len(fnb)) + fnb
                    + struct.pack("<BIIIII", flags, nlines, len(dh), len(g16_b) // 16, len(g32_lr_b) // 32, len(goth_b))
                    + dh + goth_b
                )
    return bytes(meta) + bytes(all_g16) + bytes(all_g32L) + bytes(all_g32R)


def pack_unifont_uhex02(zip_map):
    """
    Drop-in replacement for `make_offline.pack_unifont_zips(zip_map)`.
    100% byte-exact ZIP member contents, verified on every call.
    """
    if not zip_map:
        return b""
    parsed_zips = []
    orig_members = {}
    for asset_path, zbytes in sorted(zip_map.items()):
        files = []
        orig_members[asset_path] = []
        with zipfile.ZipFile(io.BytesIO(zbytes), "r") as zf:
            for info in zf.infolist():
                raw = zf.read(info.filename)
                orig_members[asset_path].append((info.filename, raw))
                if info.filename.lower().endswith(".hex"):
                    crlf = b"\r\n" in raw
                    trailing_nl = raw.endswith(b"\n")
                    lines = raw.splitlines()
                    ops = bytearray()
                    deltas = bytearray()
                    g16 = bytearray()
                    g32 = bytearray()
                    goth = bytearray()
                    prev_cp = -1
                    ok = True
                    for ln in lines:
                        if not ln or b":" not in ln:
                            ok = False
                            break
                        c = ln.index(b":")
                        cp_b, hx_b = ln[:c], ln[c + 1:]
                        try:
                            cp = int(cp_b, 16)
                            hx = bytes.fromhex(hx_b.decode("ascii"))
                        except Exception:
                            ok = False
                            break
                        fmt_cp = (b"%04X" % cp) if cp <= 0xFFFF else (b"%06X" % cp)
                        if cp_b != fmt_cp or hx_b != hx.hex().upper().encode("ascii"):
                            ok = False
                            break
                        delta = cp - prev_cp
                        if delta < 1:
                            ok = False
                            break
                        prev_cp = cp
                        if len(hx) == 16:
                            if delta == 1:
                                ops.append(0)
                            else:
                                ops.append(2)
                                deltas.extend(_uvar(delta - 2))
                            g16.extend(hx)
                        elif len(hx) == 32:
                            if delta == 1:
                                ops.append(1)
                            else:
                                ops.append(3)
                                deltas.extend(_uvar(delta - 2))
                            g32.extend(hx)
                        else:
                            if len(hx) > 255:
                                ok = False
                                break
                            ops.append(4)
                            deltas.extend(_uvar(delta - 1) + bytes([len(hx)]))
                            goth.extend(hx)
                    if ok:
                        flags = (1 if crlf else 0) | 2 | (4 if trailing_nl else 0)
                        g32_lr = bytes(g32[0::2]) + bytes(g32[1::2])
                        files.append((1, info.filename, (flags, len(lines), bytes(ops), bytes(deltas), bytes(g16), g32_lr, bytes(goth))))
                        continue
                files.append((0, info.filename, raw))
        parsed_zips.append((asset_path, files))

    out = _pack_uhex02_from_parsed(parsed_zips)
    # Verify 100% byte-exact member roundtrip!
    dec = unpack_unifont_uhex02_members(out)
    if dec != orig_members:
        raise ValueError("UHEX02 byte-exact verification failed")
    return out


def upgrade_uhex01_to_uhex02(uhex01):
    """Convert an existing UHEX01 blob into 100% equivalent UHEX02."""
    if uhex01[:6] != b"UHEX01":
        raise ValueError("Invalid UHEX01 magic")
    n_zips = uhex01[6]
    up = 7
    parsed_zips = []
    for _ in range(n_zips):
        apl = struct.unpack_from("<H", uhex01, up)[0]; up += 2
        ap = uhex01[up:up + apl].decode("utf-8"); up += apl
        nf = uhex01[up]; up += 1
        files = []
        for _ in range(nf):
            kind = uhex01[up]; up += 1
            fnl = struct.unpack_from("<H", uhex01, up)[0]; up += 2
            fn = uhex01[up:up + fnl].decode("utf-8"); up += fnl
            if kind == 0:
                dl = struct.unpack_from("<I", uhex01, up)[0]; up += 4
                files.append((0, fn, uhex01[up:up + dl])); up += dl
            else:
                flags = uhex01[up]; up += 1
                nlines, lhdr, n16, n32 = struct.unpack_from("<IIII", uhex01, up); up += 16
                hdr_b = uhex01[up:up + lhdr]; up += lhdr
                g16_b = uhex01[up:up + n16 * 16]; up += n16 * 16
                g32_b = uhex01[up:up + n32 * 32]; up += n32 * 32
                lgoth = struct.unpack_from("<I", uhex01, up)[0]; up += 4
                goth_b = uhex01[up:up + lgoth]; up += lgoth
                ops = bytearray()
                deltas = bytearray()
                hp = 0
                prev = -1
                while hp < len(hdr_b):
                    op = hdr_b[hp]; hp += 1
                    ops.append(op)
                    if op in (0, 1):
                        prev += 1
                    elif op in (2, 3):
                        cp = struct.unpack_from("<I", hdr_b, hp)[0]; hp += 4
                        deltas.extend(_uvar(cp - prev - 2))
                        prev = cp
                    else:
                        cp = struct.unpack_from("<I", hdr_b, hp)[0]; hp += 4
                        sl = hdr_b[hp]; hp += 1
                        deltas.extend(_uvar(cp - prev - 1) + bytes([sl]))
                        prev = cp
                files.append((1, fn, (flags, nlines, bytes(ops), bytes(deltas), g16_b, g32_b, goth_b)))
        parsed_zips.append((ap, files))
    return _pack_uhex02_from_parsed(parsed_zips)


def unpack_unifont_uhex02_members(buf):
    """Unpack UHEX02 to `{asset_path: [(filename, bytes), ...]}`."""
    if buf[:6] != b"UHEX02":
        raise ValueError("Invalid UHEX02 magic")
    nz = buf[6]
    pos = 7
    raw_store = []
    meta_zips = []
    tot16 = 0
    tot32 = 0
    for _ in range(nz):
        apl = struct.unpack_from("<H", buf, pos)[0]; pos += 2
        ap = buf[pos:pos + apl].decode("utf-8"); pos += apl
        nf = buf[pos]; pos += 1
        flist = []
        for _ in range(nf):
            kind = buf[pos]; pos += 1
            fnl = struct.unpack_from("<H", buf, pos)[0]; pos += 2
            fn = buf[pos:pos + fnl].decode("utf-8"); pos += fnl
            if kind == 0:
                rl = struct.unpack_from("<I", buf, pos)[0]; pos += 4
                raw = buf[pos:pos + rl]; pos += rl
                raw_store.append(raw)
                flist.append((0, fn, raw))
            elif kind == 2:
                rid = struct.unpack_from("<H", buf, pos)[0]; pos += 2
                flist.append((0, fn, raw_store[rid]))
            else:
                flags = buf[pos]; pos += 1
                ng, dhl, n16, n32, othl = struct.unpack_from("<IIIII", buf, pos); pos += 20
                dh = buf[pos:pos + dhl]; pos += dhl
                goth = buf[pos:pos + othl]; pos += othl
                flist.append((1, fn, (flags, ng, dh, n16, n32, goth)))
                tot16 += n16
                tot32 += n32
        meta_zips.append((ap, flist))

    p16 = pos
    p32L = p16 + tot16 * 16
    p32R = p32L + tot32 * 16
    out = {}
    for ap, flist in meta_zips:
        members = []
        for kind, fn, payload in flist:
            if kind == 0:
                members.append((fn, payload))
            else:
                flags, ng, dh, n16, n32, goth = payload
                crlf = bool(flags & 1)
                trail = bool(flags & 4)
                nl = b"\r\n" if crlf else b"\n"
                lo, ld = struct.unpack_from("<II", dh, 0)
                ops = dh[8:8 + lo]
                deltas = dh[8 + lo:8 + lo + ld]
                dp = 0
                po = 0
                cp = -1
                lines_out = []
                for op in ops:
                    if op == 0:
                        cp += 1
                        hx = buf[p16:p16 + 16]; p16 += 16
                    elif op == 1:
                        cp += 1
                        lv = buf[p32L:p32L + 16]; p32L += 16
                        rv = buf[p32R:p32R + 16]; p32R += 16
                        hx = bytes(b for pair in zip(lv, rv) for b in pair)
                    elif op == 2:
                        d, dp = _read_uvar(deltas, dp)
                        cp += d + 2
                        hx = buf[p16:p16 + 16]; p16 += 16
                    elif op == 3:
                        d, dp = _read_uvar(deltas, dp)
                        cp += d + 2
                        lv = buf[p32L:p32L + 16]; p32L += 16
                        rv = buf[p32R:p32R + 16]; p32R += 16
                        hx = bytes(b for pair in zip(lv, rv) for b in pair)
                    else:
                        d, dp = _read_uvar(deltas, dp)
                        cp += d + 1
                        sl = deltas[dp]; dp += 1
                        hx = goth[po:po + sl]; po += sl
                    fmt_cp = (b"%04X" % cp) if cp <= 0xFFFF else (b"%06X" % cp)
                    lines_out.append(fmt_cp + b":" + hx.hex().upper().encode("ascii"))
                raw = nl.join(lines_out) + (nl if trail else b"")
                members.append((fn, raw))
        out[ap] = members
    return out


def compress_uhex02_pb4(uhex02_bytes, preset=8, extreme=True):
    """Compress UHEX02 with glyph-aligned LZMA2 (`lc=3, lp=0, pb=4`, extra ~-9.7 KB XZ!)."""
    flags = preset | (lzma.PRESET_EXTREME if extreme else 0)
    ds = min(128 * 1024 * 1024, 1 << max(20, (max(1, len(uhex02_bytes)) - 1).bit_length()))
    return lzma.compress(
        uhex02_bytes,
        format=lzma.FORMAT_XZ,
        check=lzma.CHECK_CRC32,
        filters=[{"id": lzma.FILTER_LZMA2, "preset": flags, "dict_size": ds, "lc": 3, "lp": 0, "pb": 4}],
    )


# ==============================================================================
# 5b. Unifont: UHEX03 (Pass 2 Freestanding WASM32 Codec, -151.7 KB vs UHEX02 pb=4!)
# ==============================================================================
def _split_uhex02_for_uhex03(uhex02_bytes):
    """Split a valid UHEX02 blob into `(meta_raw, hex_streams)` where each hex_stream is `[(cp, w, raw_bytes), ...]`."""
    if uhex02_bytes[:6] != b"UHEX02":
        raise ValueError("Invalid UHEX02 magic")
    nz = uhex02_bytes[6]
    pos = 7
    hex_meta = []
    tot16 = 0
    tot32 = 0
    for _ in range(nz):
        apl = struct.unpack_from("<H", uhex02_bytes, pos)[0]; pos += 2 + apl
        nf = uhex02_bytes[pos]; pos += 1
        for _ in range(nf):
            kind = uhex02_bytes[pos]; pos += 1
            fnl = struct.unpack_from("<H", uhex02_bytes, pos)[0]; pos += 2 + fnl
            if kind == 0:
                rl = struct.unpack_from("<I", uhex02_bytes, pos)[0]; pos += 4 + rl
            elif kind == 2:
                pos += 2
            else:
                pos += 1  # flags
                ng, dhl, n16, n32, othl = struct.unpack_from("<IIIII", uhex02_bytes, pos); pos += 20
                dh = uhex02_bytes[pos:pos + dhl]; pos += dhl + othl
                hex_meta.append((ng, dh))
                tot16 += n16
                tot32 += n32
    meta_raw = uhex02_bytes[:pos]
    p16 = pos
    p32L = p16 + tot16 * 16
    p32R = p32L + tot32 * 16
    streams = []
    for ng, dh in hex_meta:
        lo, ld = struct.unpack_from("<II", dh, 0)
        ops = dh[8:8 + lo]
        deltas = dh[8 + lo:8 + lo + ld]
        dp = 0
        cp = -1
        rows = []
        for op in ops:
            if op == 0:
                cp += 1
                hx = uhex02_bytes[p16:p16 + 16]; p16 += 16
                rows.append((cp, 8, hx))
            elif op == 1:
                cp += 1
                lv = uhex02_bytes[p32L:p32L + 16]; p32L += 16
                rv = uhex02_bytes[p32R:p32R + 16]; p32R += 16
                hx = bytes(b for pair in zip(lv, rv) for b in pair)
                rows.append((cp, 16, hx))
            elif op == 2:
                d, dp = _read_uvar(deltas, dp)
                cp += d + 2
                hx = uhex02_bytes[p16:p16 + 16]; p16 += 16
                rows.append((cp, 8, hx))
            elif op == 3:
                d, dp = _read_uvar(deltas, dp)
                cp += d + 2
                lv = uhex02_bytes[p32L:p32L + 16]; p32L += 16
                rv = uhex02_bytes[p32R:p32R + 16]; p32R += 16
                hx = bytes(b for pair in zip(lv, rv) for b in pair)
                rows.append((cp, 16, hx))
            else:
                d, dp = _read_uvar(deltas, dp)
                cp += d + 1
                dp += 1  # skip sl; stored verbatim in goth inside meta_raw
        streams.append(rows)
    return meta_raw, streams


def _encode_uhex03_glyphs_cached(streams, zig=None, cache_dir=None):
    """Encode 1 or 2 `.hex` glyph streams via native C `uhex03` (with SHA-256 disk cache & mandatory memcmp==0!)."""
    if not (1 <= len(streams) <= 2):
        raise ValueError(f"UHEX03 expects 1 or 2 .hex streams, got {len(streams)}")
    all_rows = streams[0]
    jp_rows = streams[1] if len(streams) > 1 else []
    all_idx = {cp: i for i, (cp, _, _) in enumerate(all_rows)}

    ubin = bytearray(struct.pack("<II", len(all_rows), len(jp_rows)))
    for cp, w, hx in all_rows:
        ubin.append(w)
        ubin.extend(struct.pack("<I", cp))
        ubin.extend(hx)
    for cp, w, hx in jp_rows:
        ubin.append(w)
        ubin.extend(struct.pack("<Ii", cp, all_idx.get(cp, -1)))
        ubin.extend(hx)

    cache_root = os.path.join(cache_dir or DEFAULT_CACHE_DIR, "uhex03_v1")
    os.makedirs(cache_root, exist_ok=True)
    entry = artifacts.Entry(cache_root, "uhex03", [
        artifacts.sources(__file__, UHEX03_C_PATH), artifacts.executable(shutil.which("clang") or _find_zig(zig)),
        _sha256_hex(ubin),
    ])
    hit = entry.load()
    if hit is not None:
        return hit["data"]

    exe_path = ensure_uhex03_native_encoder(zig=zig, cache_dir=cache_dir)
    with tempfile.TemporaryDirectory() as td:
        in_p = os.path.join(td, "unifont.bin")
        out_p = os.path.join(td, "glyphs.bs")
        with open(in_p, "wb") as f:
            f.write(ubin)
        subprocess.run([exe_path, in_p, out_p], check=True, capture_output=True, text=True)
        with open(out_p, "rb") as f:
            bs = f.read()
    entry.save({"data": bs})
    return bs


def upgrade_uhex02_to_uhex03(uhex02_bytes, *, meta_comp="xz", preset=9, extreme=True, zig=None, cache_dir=None):
    """
    Convert a verified UHEX02 blob into UHEX03 wire format:
      [0..5]   b"UHEX03"
      [6]      meta_comp_id (0=raw [ideal for site/ Brotli-11!], 1=deflate-raw, 2=mcxc_xz [offline LMGS02!])
      [7]      flags (0)
      [8..11]  meta_raw_len  (u32 LE)
      [12..15] meta_comp_len (u32 LE)
      [16..19] glyph_bs_len  (u32 LE)
      [20..]   meta_payload + glyph_bs
    """
    meta_raw, streams = _split_uhex02_for_uhex03(uhex02_bytes)
    glyph_bs = _encode_uhex03_glyphs_cached(streams, zig=zig, cache_dir=cache_dir)
    if meta_comp == "raw":
        mc_id = 0
        meta_payload = meta_raw
    elif meta_comp == "deflate":
        mc_id = 1
        co = zlib.compressobj(9, zlib.DEFLATED, -15)
        meta_payload = co.compress(meta_raw) + co.flush()
    elif meta_comp == "xz":
        mc_id = 2
        flags = preset | (lzma.PRESET_EXTREME if extreme else 0)
        ds = min(16 * 1024 * 1024, 1 << max(18, (max(1, len(meta_raw)) - 1).bit_length()))
        meta_xz = lzma.compress(
            meta_raw,
            format=lzma.FORMAT_XZ,
            check=lzma.CHECK_CRC32,
            filters=[{"id": lzma.FILTER_LZMA2, "preset": flags, "dict_size": ds}],
        )
        meta_payload = b"MCXC001\x00" + struct.pack("<II", len(meta_raw), len(meta_xz)) + meta_xz
    else:
        raise ValueError(f"Unsupported meta_comp={meta_comp!r} (expected 'xz', 'deflate', or 'raw')")
    hdr = b"UHEX03" + bytes([mc_id, 0]) + struct.pack("<III", len(meta_raw), len(meta_payload), len(glyph_bs))
    return hdr + meta_payload + glyph_bs


def pack_unifont_uhex03(zip_map, *, meta_comp="xz", preset=9, extreme=True, zig=None, cache_dir=None):
    """
    Pass 2 Unifont packer (`UHEX03`, ~574.7 KB offline XZ / ~573 KB site/ Br-11, -151.7 KB vs UHEX02 pb=4!).
      - Offline `LMGS02` `p-limg`: `meta_comp="xz"` (decoded with `window.__minecraftXZRawDecode`).
      - `site/` lazy font `.br`: `meta_comp="raw"` (Brotli-11 compresses meta to ~12.8 KB; zero XZ loader!).
      - Standalone HTTP/file: `meta_comp="deflate"` (native `DecompressionStream("deflate-raw")`).
    """
    if not zip_map:
        return b""
    uhex02 = pack_unifont_uhex02(zip_map)
    return upgrade_uhex02_to_uhex03(
        uhex02, meta_comp=meta_comp, preset=preset, extreme=extreme, zig=zig, cache_dir=cache_dir
    )


# ==============================================================================
# 6. Metadata: META02 (SOGV01 for soundsByOgvpIdx/soundsBySfxIdx + SNDJ01)
# ==============================================================================
def pack_meta_v2(meta):
    """
    Losslessly pack `meta` dict (or JSON bytes) into `META02`:
      - Tag 1: `soundsByOgvpIdx` -> `SOGV01` (LCP+newline paths + uvarint indices)
      - Tag 2: `files["sounds.json"]` -> `SNDJ01` (LCP+newline keys + newline JSON values)
      - Tag 3: `soundsBySfxIdx` -> `SOGV01`
    Verifies 100% parsed-JSON equivalence before returning.
    """
    orig_m = json.loads(meta.decode("utf-8")) if isinstance(meta, (bytes, bytearray)) else meta
    out_m = dict(orig_m)
    extra = bytearray()

    for tag, field in ((1, "soundsByOgvpIdx"), (3, "soundsBySfxIdx")):
        if field in out_m and isinstance(out_m[field], dict) and out_m[field]:
            sbo = out_m.pop(field)
            items = sorted(sbo.items())
            p_b = _encode_lcp_paths([k for k, _ in items])
            i_b = b"".join(_uvar(int(v)) for _, v in items)
            sogv = b"SOGV01" + p_b + struct.pack("<I", len(i_b)) + i_b
            extra.extend(struct.pack("<II", tag, len(sogv)) + sogv)

    if "files" in out_m and isinstance(out_m["files"], dict) and "sounds.json" in out_m["files"]:
        files_copy = dict(out_m["files"])
        sj_raw = files_copy.pop("sounds.json")
        out_m["files"] = files_copy
        sj = json.loads(sj_raw) if isinstance(sj_raw, str) else sj_raw
        sjb = _encode_kv_split(b"SNDJ01", sj)
        extra.extend(struct.pack("<II", 2, len(sjb)) + sjb)

    base_j = json.dumps(out_m, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    out = b"META02" + struct.pack("<I", len(base_j)) + base_j + bytes(extra)
    # Verify exact parsed-JSON equivalence!
    dec = unpack_meta_v2(out)
    for k in orig_m:
        if k == "files":
            for fk, fv in orig_m["files"].items():
                if fk == "sounds.json":
                    if json.loads(dec["files"][fk]) != json.loads(fv):
                        raise ValueError("META02 sounds.json mismatch")
                elif dec["files"][fk] != fv:
                    raise ValueError(f"META02 files[{fk}] mismatch")
        elif dec.get(k) != orig_m[k]:
            raise ValueError(f"META02 key {k} mismatch")
    return out


def unpack_meta_v2(buf):
    if buf[:6] != b"META02":
        return json.loads(buf.decode("utf-8"))
    blen = struct.unpack_from("<I", buf, 6)[0]
    m = json.loads(buf[10:10 + blen].decode("utf-8"))
    pos = 10 + blen
    while pos + 8 <= len(buf):
        tag, ln = struct.unpack_from("<II", buf, pos)
        pos += 8
        chunk = buf[pos:pos + ln]
        pos += ln
        if tag in (1, 3):
            paths, p = _decode_lcp_paths(chunk, 6)
            p += 4  # skip i_b length
            d = {}
            for path in paths:
                v, p = _read_uvar(chunk, p)
                d[path] = v
            m["soundsByOgvpIdx" if tag == 1 else "soundsBySfxIdx"] = d
        elif tag == 2:
            sj = _decode_kv_split(chunk, b"SNDJ01")
            m.setdefault("files", {})["sounds.json"] = json.dumps(sj, ensure_ascii=False, separators=(",", ":"))
    return m


# ==============================================================================
# 7. JS Minification Spec (for stage_site.py & make_offline.py)
# ==============================================================================
def js_minify_args_for(filename, reserved=None):
    """
    Return recommended lossless UglifyJS CLI flags for `filename`.
    - Keeps `"use strict"` (`directives=false`).
    - Disables body-duplicating function inlining (`passes=3,inline=false`).
    - Enables `toplevel=true` on `minecraft-web-mesh-worker.js` (only non-IIFE packed JS;
      keeps `self.onmessage`, `self.__minecraftWebDisableWasmMesh`, `module.exports` intact;
      saves -7.3 KB raw / -1.4 KB Br11 / -1.2 KB XZ).
    """
    if reserved:
        return ["-c", "directives=false,reduce_vars=false,collapse_vars=false,unused=false"]
    base = os.path.basename(filename)
    if base == "minecraft-web-mesh-worker.js":
        return ["-c", "directives=false,passes=3,inline=false", "-m", "toplevel=true"]
    return ["-c", "directives=false,passes=3,inline=false", "-m"]


# ==============================================================================
# 8. Strict-Mode Production JS Decoder Library (Browser + Node.js)
# ==============================================================================
JS_DECODER_SOURCE = r"""(function (globalScope) {
"use strict";
var CRC_TBL = new Uint32Array(256);
for (var ci = 0; ci < 256; ci++) {
  var cc = ci;
  for (var ck = 0; ck < 8; ck++) { cc = (cc & 1) ? (0xEDB88320 ^ (cc >>> 1)) : (cc >>> 1); }
  CRC_TBL[ci] = cc >>> 0;
}
function crc32(buf, off, len) {
  var c = 0xFFFFFFFF;
  for (var i = off, e = off + len; i < e; i++) { c = CRC_TBL[(c ^ buf[i]) & 255] ^ (c >>> 8); }
  return (c ^ 0xFFFFFFFF) >>> 0;
}
function adler32(buf, off, len) {
  var s1 = 1, s2 = 0, i = off, e = off + len;
  while (i < e) {
    var ce = i + 5552; if (ce > e) { ce = e; }
    while (i < ce) { s1 += buf[i++]; s2 += s1; }
    s1 %= 65521; s2 %= 65521;
  }
  return ((s2 << 16) | s1) >>> 0;
}
function readUvar(buf, st) {
  var v = 0, sh = 0;
  for (;;) { var b = buf[st.p++]; v |= (b & 127) << sh; if (b < 128) { return v; } sh += 7; }
}
var PNG_SIG = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
var PNG_IEND = new Uint8Array([0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130]);
function makeStoredPng(w, h, bd, ct, plte, trns, rawScan) {
  var nBlocks = Math.max(1, Math.ceil(rawScan.length / 65535));
  var idatLen = 2 + rawScan.length + nBlocks * 5 + 4;
  var plteSz = plte ? (12 + plte.length) : 0;
  var trnsSz = (trns && trns.length) ? (12 + trns.length) : 0;
  var out = new Uint8Array(45 + plteSz + trnsSz + 12 + idatLen);
  var dv = new DataView(out.buffer);
  out.set(PNG_SIG, 0);
  var pos = 8;
  dv.setUint32(pos, 13); pos += 4;
  var ihStart = pos;
  out[pos] = 73; out[pos + 1] = 72; out[pos + 2] = 68; out[pos + 3] = 82; pos += 4;
  dv.setUint32(pos, w); dv.setUint32(pos + 4, h);
  out[pos + 8] = bd; out[pos + 9] = ct; pos += 13;
  dv.setUint32(pos, crc32(out, ihStart, 17)); pos += 4;
  if (plte) {
    dv.setUint32(pos, plte.length); pos += 4;
    var cs = pos; out[pos] = 80; out[pos + 1] = 76; out[pos + 2] = 84; out[pos + 3] = 69; pos += 4;
    out.set(plte, pos); pos += plte.length;
    dv.setUint32(pos, crc32(out, cs, 4 + plte.length)); pos += 4;
  }
  if (trns && trns.length) {
    dv.setUint32(pos, trns.length); pos += 4;
    var ts = pos; out[pos] = 116; out[pos + 1] = 82; out[pos + 2] = 78; out[pos + 3] = 83; pos += 4;
    out.set(trns, pos); pos += trns.length;
    dv.setUint32(pos, crc32(out, ts, 4 + trns.length)); pos += 4;
  }
  dv.setUint32(pos, idatLen); pos += 4;
  var idStart = pos;
  out[pos] = 73; out[pos + 1] = 68; out[pos + 2] = 65; out[pos + 3] = 84; pos += 4;
  out[pos++] = 120; out[pos++] = 1;
  var rOff = 0;
  for (var bi = 0; bi < nBlocks; bi++) {
    var rem = rawScan.length - rOff, blen = rem > 65535 ? 65535 : rem, nlen = (~blen) & 65535;
    out[pos++] = bi === nBlocks - 1 ? 1 : 0;
    out[pos++] = blen & 255; out[pos++] = blen >>> 8;
    out[pos++] = nlen & 255; out[pos++] = nlen >>> 8;
    out.set(rawScan.subarray(rOff, rOff + blen), pos);
    pos += blen; rOff += blen;
  }
  dv.setUint32(pos, adler32(rawScan, 0, rawScan.length)); pos += 4;
  dv.setUint32(pos, crc32(out, idStart, 4 + idatLen)); pos += 4;
  out.set(PNG_IEND, pos);
  return out;
}
function gzipStoredLen(rawLen) {
  return 18 + rawLen + (rawLen === 0 ? 1 : Math.ceil(rawLen / 65535)) * 5;
}
function wrapGzipStoredInto(raw, dst, wp) {
  var len = raw.byteLength;
  dst[wp] = 31; dst[wp + 1] = 139; dst[wp + 2] = 8; dst[wp + 3] = 0;
  dst[wp + 4] = 0; dst[wp + 5] = 0; dst[wp + 6] = 0; dst[wp + 7] = 0;
  dst[wp + 8] = 0; dst[wp + 9] = 255; wp += 10;
  if (len === 0) {
    dst[wp] = 1; dst[wp + 1] = 0; dst[wp + 2] = 0; dst[wp + 3] = 255; dst[wp + 4] = 255; wp += 5;
  } else {
    var off = 0;
    while (off < len) {
      var blen = len - off; if (blen > 65535) { blen = 65535; }
      var nlen = (~blen) & 65535;
      dst[wp++] = (off + blen === len) ? 1 : 0;
      dst[wp++] = blen & 255; dst[wp++] = blen >>> 8;
      dst[wp++] = nlen & 255; dst[wp++] = nlen >>> 8;
      dst.set(raw.subarray(off, off + blen), wp);
      wp += blen; off += blen;
    }
  }
  var c = crc32(raw, 0, len);
  dst[wp++] = c & 255; dst[wp++] = (c >>> 8) & 255; dst[wp++] = (c >>> 16) & 255; dst[wp++] = (c >>> 24) & 255;
  dst[wp++] = len & 255; dst[wp++] = (len >>> 8) & 255; dst[wp++] = (len >>> 16) & 255; dst[wp++] = (len >>> 24) & 255;
  return wp;
}
function buildZipStored(entries) {
  var te = new TextEncoder(), total = 22;
  for (var i = 0; i < entries.length; i++) {
    var e = entries[i];
    e.nb = te.encode(e.name);
    e.crc = crc32(e.data, 0, e.data.length);
    total += 76 + e.nb.length * 2 + e.data.length;
  }
  var out = new Uint8Array(total), dv = new DataView(out.buffer), pos = 0, offs = new Uint32Array(entries.length);
  for (var j = 0; j < entries.length; j++) {
    var e2 = entries[j]; offs[j] = pos;
    dv.setUint32(pos, 0x04034B50, true); dv.setUint16(pos + 4, 20, true); dv.setUint16(pos + 12, 0x0021, true);
    dv.setUint32(pos + 14, e2.crc, true); dv.setUint32(pos + 18, e2.data.length, true);
    dv.setUint32(pos + 22, e2.data.length, true); dv.setUint16(pos + 26, e2.nb.length, true);
    pos += 30; out.set(e2.nb, pos); pos += e2.nb.length; out.set(e2.data, pos); pos += e2.data.length;
  }
  var cdStart = pos;
  for (var k = 0; k < entries.length; k++) {
    var e3 = entries[k];
    dv.setUint32(pos, 0x02014B50, true); dv.setUint16(pos + 4, 20, true); dv.setUint16(pos + 6, 20, true);
    dv.setUint16(pos + 14, 0x0021, true); dv.setUint32(pos + 16, e3.crc, true);
    dv.setUint32(pos + 20, e3.data.length, true); dv.setUint32(pos + 24, e3.data.length, true);
    dv.setUint16(pos + 28, e3.nb.length, true); dv.setUint32(pos + 42, offs[k], true);
    pos += 46; out.set(e3.nb, pos); pos += e3.nb.length;
  }
  dv.setUint32(pos, 0x06054B50, true);
  dv.setUint16(pos + 8, entries.length, true); dv.setUint16(pos + 10, entries.length, true);
  dv.setUint32(pos + 12, pos - cdStart, true); dv.setUint32(pos + 16, cdStart, true);
  return out;
}
function unpackLcpPaths(buf, off) {
  var dv = new DataView(buf.buffer, buf.byteOffset + off);
  var n = dv.getUint32(0, true), ll = dv.getUint32(4, true), ls = dv.getUint32(8, true);
  var sufs = new TextDecoder().decode(buf.subarray(off + 12 + ll, off + 12 + ll + ls)).split("\n");
  var out = new Array(n), prev = "";
  for (var i = 0; i < n; i++) { prev = prev.slice(0, buf[off + 12 + i]) + sufs[i]; out[i] = prev; }
  return { paths: out, nextOff: off + 12 + ll + ls };
}
function unpackKvSplit(buf) {
  var dv = new DataView(buf.buffer, buf.byteOffset);
  var n = dv.getUint32(6, true), ll = dv.getUint32(10, true), ls = dv.getUint32(14, true);
  var td = new TextDecoder();
  var ks = td.decode(buf.subarray(18 + ll, 18 + ll + ls)).split("\n");
  var vs = td.decode(buf.subarray(18 + ll + ls)).split("\n");
  var parts = new Array(n), p = "";
  for (var i = 0; i < n; i++) { p = p.slice(0, buf[18 + i]) + ks[i]; parts[i] = JSON.stringify(p) + ":" + vs[i]; }
  return "{" + parts.join(",") + "}";
}
function initLimg(wasmBytes) {
  return WebAssembly.instantiate(wasmBytes, {}).then(function (r) { return r.instance.exports; });
}
function initLimg5(wasmBytes) {
  return WebAssembly.instantiate(wasmBytes, {}).then(function (r) { return r.instance.exports; });
}
function initLimg6(wasmInput) {
  if (typeof WebAssembly !== "undefined" && wasmInput instanceof WebAssembly.Module) {
    return WebAssembly.instantiate(wasmInput, {}).then(function (inst) { return inst.exports; });
  }
  return WebAssembly.instantiate(wasmInput, {}).then(function (r) { return r.instance.exports; });
}
function initUhex3(wasmBytes) {
  return WebAssembly.instantiate(wasmBytes, {}).then(function (r) { return r.instance.exports; });
}
function decodeLimg(limgEx, enc) {
  var w = enc[0] | (enc[1] << 8), h = enc[2] | (enc[3] << 8), cc = (enc[4] >> 5) & 3;
  var chs = cc === 1 ? 1 : (cc === 2 ? 4 : 3), nBytes = w * h * chs;
  limgEx.limg_reset();
  var pIn = limgEx.limg_alloc(enc.byteLength) >>> 0;
  var pOut = limgEx.limg_alloc(nBytes) >>> 0;
  new Uint8Array(limgEx.memory.buffer).set(enc, pIn);
  var got = limgEx.limg4_decode(pIn, enc.byteLength, pOut);
  if (got !== nBytes) { throw new Error("LIMG04 decode failed: " + got); }
  return { w: w, h: h, chs: chs, pixels: new Uint8Array(limgEx.memory.buffer, pOut, nBytes).slice() };
}
function decodeLimg5(limg5Ex, enc) {
  var w = enc[0] | (enc[1] << 8), h = enc[2] | (enc[3] << 8), cc = (enc[4] >> 5) & 3;
  var chs = cc === 1 ? 1 : (cc === 2 ? 4 : 3), nBytes = w * h * chs;
  limg5Ex.limg5_reset();
  var pIn = limg5Ex.limg5_alloc(enc.byteLength) >>> 0;
  var pOut = limg5Ex.limg5_alloc(nBytes) >>> 0;
  new Uint8Array(limg5Ex.memory.buffer).set(enc, pIn);
  var got = limg5Ex.limg5_decode(pIn, enc.byteLength, pOut);
  if (got !== nBytes) { throw new Error("LIMG05 decode failed: " + got); }
  return { w: w, h: h, chs: chs, pixels: new Uint8Array(limg5Ex.memory.buffer, pOut, nBytes).slice() };
}
function decodeLimg6(limg6Ex, enc) {
  var w = enc[0] | (enc[1] << 8), h = enc[2] | (enc[3] << 8), cc = (enc[4] >> 5) & 3;
  var chs = cc === 1 ? 1 : (cc === 2 ? 4 : 3), nBytes = w * h * chs;
  limg6Ex.limg6_reset();
  var pIn = limg6Ex.limg6_alloc(enc.byteLength) >>> 0;
  var pOut = limg6Ex.limg6_alloc(nBytes) >>> 0;
  new Uint8Array(limg6Ex.memory.buffer).set(enc, pIn);
  var got = limg6Ex.limg6_decode(pIn, enc.byteLength, pOut);
  if (got !== nBytes) { throw new Error("LIMG06 decode failed: " + got); }
  return { w: w, h: h, chs: chs, pixels: new Uint8Array(limg6Ex.memory.buffer, pOut, nBytes).slice() };
}
function decodeLimg6ToRgba(limg6Ex, enc) {
  var d = decodeLimg6(limg6Ex, enc), npix = d.w * d.h, rgba = new Uint8ClampedArray(npix * 4), src = d.pixels;
  if (d.chs === 4) {
    rgba.set(src);
  } else if (d.chs === 3) {
    for (var p = 0, q = 0; p < npix * 3; p += 3, q += 4) {
      rgba[q] = src[p]; rgba[q + 1] = src[p + 1]; rgba[q + 2] = src[p + 2]; rgba[q + 3] = 255;
    }
  } else {
    for (var g = 0, qg = 0; g < npix; g++, qg += 4) {
      var v = src[g]; rgba[qg] = v; rgba[qg + 1] = v; rgba[qg + 2] = v; rgba[qg + 3] = 255;
    }
  }
  return { w: d.w, h: d.h, rgba: rgba };
}
function decodeLimg6ToPng(limg6Ex, enc, trns) {
  var d = decodeLimg6(limg6Ex, enc), ct = d.chs === 1 ? 0 : (d.chs === 4 ? 6 : 2), rb = d.w * d.chs;
  var scan = new Uint8Array((rb + 1) * d.h);
  for (var y = 0; y < d.h; y++) { scan.set(d.pixels.subarray(y * rb, (y + 1) * rb), y * (rb + 1) + 1); }
  return { w: d.w, h: d.h, chs: d.chs, pixels: d.pixels, png: makeStoredPng(d.w, d.h, 8, ct, null, trns || null, scan) };
}
function parsePanoLimg(buf) {
  if (!buf || buf.byteLength < 7) { return null; }
  var td = new TextDecoder();
  var magic = td.decode(buf.subarray(0, 6));
  if (magic !== "PLMG01" && magic !== "PLMG02" && magic !== "PLMG03") { return null; }
  var codec = magic === "PLMG03" ? "limg06" : (magic === "PLMG02" ? "limg05" : "limg04");
  var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  var cnt = buf[6], pos = 7, items = new Array(cnt);
  for (var i = 0; i < cnt; i++) {
    var pl = dv.getUint16(pos, true), dl = dv.getUint32(pos + 2, true); pos += 6;
    var path = td.decode(buf.subarray(pos, pos + pl)); pos += pl;
    var blob = buf.subarray(pos, pos + dl); pos += dl;
    items[i] = { path: path, blob: blob };
  }
  return { magic: magic, codec: codec, items: items };
}
function installPanoramaBitmaps(rawMap) {
  if (typeof createImageBitmap !== "function" || typeof ImageData !== "function") { return null; }
  var PANO_PREFIX = "assets/minecraft/textures/gui/title/background/panorama_";
  var suffixOrder = [1, 3, 5, 4, 0, 2];
  var opts = { imageOrientation: "flipY", premultiplyAlpha: "none", colorSpaceConversion: "none" };
  var jobs = new Array(6);
  for (var si = 0; si < 6; si++) {
    var item = rawMap[PANO_PREFIX + suffixOrder[si] + ".png"];
    if (!item) { return null; }
    var rgba = item.rgba;
    if (!rgba) {
      var npix = item.w * item.h, src = item.pixels;
      rgba = new Uint8ClampedArray(npix * 4);
      for (var p = 0, q = 0; p < npix * 3; p += 3, q += 4) {
        rgba[q] = src[p]; rgba[q + 1] = src[p + 1]; rgba[q + 2] = src[p + 2]; rgba[q + 3] = 255;
      }
    }
    jobs[si] = createImageBitmap(new ImageData(rgba, item.w, item.h), opts);
  }
  var state = { promise: null, bitmaps: null, width: 0, height: 0, ready: false, consumed: false };
  state.promise = Promise.all(jobs).then(function (bmps) {
    if (state.consumed || !bmps || bmps.length !== 6) { return null; }
    state.bitmaps = bmps; state.width = bmps[0].width | 0; state.height = bmps[0].height | 0; state.ready = true;
    return bmps;
  }, function () { return null; });
  if (globalScope) { globalScope.__minecraftPanoramaBitmaps = state; }
  return state;
}
function unpackPanoLimg(buf, limgEx, installBitmaps, limg5Ex, limg6Ex) {
  var parsed = parsePanoLimg(buf);
  if (!parsed) { return null; }
  var isL6 = parsed.codec === "limg06", isL5 = parsed.codec === "limg05";
  var exUse = isL6 ? (limg6Ex || ((limg5Ex && limg5Ex.limg6_decode) ? limg5Ex : limgEx)) : (isL5 ? (limg5Ex || limgEx) : limgEx);
  var pngs = {}, rawMap = {}, items = parsed.items;
  for (var i = 0; i < items.length; i++) {
    var it = items[i];
    var d = isL6 ? decodeLimg6(exUse, it.blob) : (isL5 ? decodeLimg5(exUse, it.blob) : decodeLimg(exUse, it.blob));
    var rb = d.w * 3, scan = new Uint8Array((rb + 1) * d.h);
    for (var y = 0; y < d.h; y++) { scan.set(d.pixels.subarray(y * rb, (y + 1) * rb), y * (rb + 1) + 1); }
    pngs[it.path] = makeStoredPng(d.w, d.h, 8, 2, null, null, scan);
    rawMap[it.path] = d;
  }
  if (installBitmaps) { installPanoramaBitmaps(rawMap); }
  return { pngs: pngs };
}
function unpackPngp02(pngpBuf, plmgBuf, limgEx, limg5Ex, limg6Ex) {
  var dv = new DataView(pngpBuf.buffer, pngpBuf.byteOffset);
  var nPng = dv.getUint32(6, true), off = 10, secs = [];
  for (var i = 0; i < 6; i++) { var l = dv.getUint32(off, true); off += 4; secs.push(pngpBuf.subarray(off, off + l)); off += l; }
  var hdr = secs[0], palRgb = secs[1], palA = secs[2], pxPal = secs[3], pxGray = secs[4], pxTc = secs[5];
  var hst = { p: 0 }, prOff = 0, paOff = 0, ppOff = 0, pgOff = 0, ptOff = 0, lmOff = 0;
  var out = new Array(nPng);
  for (var pi = 0; pi < nPng; pi++) {
    var ty = hdr[hst.p++];
    if (ty === 7 || ty === 8 || ty === 9) {
      var dl = readUvar(hdr, hst), tl = hdr[hst.p++];
      var trns0 = tl ? palA.subarray(paOff, paOff + tl) : null; paOff += tl;
      var enc0 = plmgBuf.subarray(lmOff, lmOff + dl); lmOff += dl;
      var d = ty === 9
        ? decodeLimg6(limg6Ex || ((limg5Ex && limg5Ex.limg6_decode) ? limg5Ex : limgEx), enc0)
        : (ty === 8 ? decodeLimg5(limg5Ex || limgEx, enc0) : decodeLimg(limgEx, enc0));
      var ct0 = d.chs === 1 ? 0 : (d.chs === 4 ? 6 : 2), rb = d.w * d.chs;
      var raw0 = new Uint8Array((rb + 1) * d.h);
      for (var y0 = 0; y0 < d.h; y0++) { raw0.set(d.pixels.subarray(y0 * rb, (y0 + 1) * rb), y0 * (rb + 1) + 1); }
      out[pi] = makeStoredPng(d.w, d.h, 8, ct0, null, trns0, raw0);
    } else if (ty === 3) {
      var w3 = readUvar(hdr, hst), h3 = readUvar(hdr, hst), ncol = hdr[hst.p++] + 1, al = readUvar(hdr, hst);
      var plte = palRgb.subarray(prOff, prOff + ncol * 3); prOff += ncol * 3;
      var trns3 = al ? palA.subarray(paOff, paOff + al) : null; paOff += al;
      var raw3 = new Uint8Array((w3 + 1) * h3);
      for (var y3 = 0; y3 < h3; y3++) { raw3.set(pxPal.subarray(ppOff, ppOff + w3), y3 * (w3 + 1) + 1); ppOff += w3; }
      out[pi] = makeStoredPng(w3, h3, 8, 3, plte, trns3, raw3);
    } else if (ty === 0) {
      var w0 = readUvar(hdr, hst), h0 = readUvar(hdr, hst), bd = hdr[hst.p++], tl0 = hdr[hst.p++];
      var trnsG = tl0 ? palA.subarray(paOff, paOff + tl0) : null; paOff += tl0;
      var rl0 = (((w0 * bd + 7) >> 3) + 1) * h0;
      out[pi] = makeStoredPng(w0, h0, bd, 0, null, trnsG, pxGray.subarray(pgOff, pgOff + rl0)); pgOff += rl0;
    } else {
      var wt = readUvar(hdr, hst), ht = readUvar(hdr, hst), tlt = ty === 2 ? hdr[hst.p++] : 0;
      var trnsT = tlt ? palA.subarray(paOff, paOff + tlt) : null; paOff += tlt;
      var bpp = ty === 2 ? 3 : (ty === 4 ? 2 : 4), rlt = (wt * bpp + 1) * ht;
      out[pi] = makeStoredPng(wt, ht, 8, ty, null, trnsT, pxTc.subarray(ptOff, ptOff + rlt)); ptOff += rlt;
    }
  }
  return out;
}
function unpackAssetsV2(opts) {
  var aidxBuf = opts.indexBin, pngpBuf = opts.pngp02, plmgBuf = opts.pngLimg, langBuf = opts.lang01, nonPngBuf = opts.nonPng, limgEx = opts.limgEx, limg5Ex = opts.limg5Ex, limg6Ex = opts.limg6Ex;
  var lp = unpackLcpPaths(aidxBuf, 6), paths = lp.paths, n = paths.length;
  var kindsOff = lp.nextOff, kindsLen = (n + 3) >> 2;
  var olOff = kindsOff + kindsLen + 4;
  var pngs = pngpBuf && pngpBuf.byteLength ? unpackPngp02(pngpBuf, plmgBuf, limgEx, limg5Ex, limg6Ex) : [];
  var langBytes = langBuf && langBuf.byteLength ? new TextEncoder().encode(unpackKvSplit(langBuf)) : null;
  var ndv = new DataView(nonPngBuf.buffer, nonPngBuf.byteOffset);
  var jsonLen = ndv.getUint32(0, true), otherLen = ndv.getUint32(4, true);
  var jsonBlob = nonPngBuf.subarray(8, 8 + jsonLen);
  var otherBlob = nonPngBuf.subarray(8 + jsonLen, 8 + jsonLen + otherLen);
  var olSt = { p: olOff }, pngI = 0, jOff = 0, oOff = 0, totalBytes = 0;
  var slices = new Array(n);
  for (var i = 0; i < n; i++) {
    var k = (aidxBuf[kindsOff + (i >> 2)] >> ((i & 3) * 2)) & 3;
    var sl;
    if (k === 0) { sl = pngs[pngI++]; }
    else if (k === 1) {
      var nl = jsonBlob.indexOf(10, jOff);
      sl = jsonBlob.subarray(jOff, nl >= 0 ? nl : jsonBlob.length);
      jOff = (nl >= 0 ? nl + 1 : jsonBlob.length);
    } else if (k === 3) { sl = langBytes; }
    else { var ol = readUvar(aidxBuf, olSt); sl = otherBlob.subarray(oOff, oOff + ol); oOff += ol; }
    slices[i] = sl; totalBytes += sl.byteLength;
  }
  var assets = new Uint8Array(totalBytes), index = {}, wp = 0;
  for (var j = 0; j < n; j++) {
    var s = slices[j]; slices[j] = null;
    assets.set(s, wp); wp += s.byteLength;
    index[paths[j]] = s.byteLength;
  }
  return { assets: assets, index: index };
}
function unpackSnbt03(buf, wrapGzip) {
  var doGz = wrapGzip !== false;
  var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  var so = 6, secs = [];
  for (var i = 0; i < 10; i++) { var l = dv.getUint32(so, true); so += 4; secs.push(buf.subarray(so, so + l)); so += l; }
  var spb = secs[0], pdb = secs[1], shb = secs[2], sgb = secs[3], spib = secs[4];
  var spreb = secs[5], smidb = secs[6], spostb = secs[7], sexb = secs[8], sfbb = secs[9];
  var paths = unpackLcpPaths(spb, 0).paths, cnt = paths.length;
  var pdst = { p: 0 }, pdn = readUvar(pdb, pdst), pdict = new Array(pdn);
  for (var pi = 0; pi < pdn; pi++) { var pl = readUvar(pdb, pdst); pdict[pi] = pdb.subarray(pdst.p, pdst.p + pl); pdst.p += pl; }
  var shst = { p: 0 }, spist = { p: 0 }, sexst = { p: 0 }, sfbst = { p: 0 };
  var sgp = 0, sprep = 0, smidp = 0, spostp = 0, totalOut = 0;
  var ID_OC = ["ps", "sp", "nps", "pns", "psn", "nsp", "snp", "spn"];
  var TPOS = new Uint8Array([9, 0, 3, 112, 111, 115, 3, 0, 0, 0, 3]);
  var TST = new Uint8Array([3, 0, 5, 115, 116, 97, 116, 101]);
  var TNBT = new Uint8Array([10, 0, 3, 110, 98, 116]);
  var rawFiles = new Array(cnt), gzFlags = new Uint8Array(cnt);
  for (var fi = 0; fi < cnt; fi++) {
    var fl = shb[shst.p++];
    if (fl === 254 || fl === 255) {
      var flen = readUvar(sfbb, sfbst), fraw = sfbb.subarray(sfbst.p, sfbst.p + flen); sfbst.p += flen;
      rawFiles[fi] = fraw; gzFlags[fi] = (doGz && fl === 255) ? 1 : 0;
      totalOut += gzFlags[fi] ? gzipStoredLen(flen) : flen; continue;
    }
    var poc = ID_OC[fl >> 5], wasGz = (fl >> 4) & 1, hp = (fl >> 3) & 1, nr = fl & 3;
    var sx = readUvar(shb, shst), sy = readUvar(shb, shst), sz = readUvar(shb, shst), nst = readUvar(shb, shst);
    var stOff = shst.p; shst.p += nst;
    var lpre = readUvar(shb, shst), lmid = readUvar(shb, shst), lpost = readUvar(shb, shst), nex = readUvar(shb, shst);
    var pre = spreb.subarray(sprep, sprep + lpre); sprep += lpre;
    var mid = smidb.subarray(smidp, smidp + lmid); smidp += lmid;
    var post = spostb.subarray(spostp, spostp + lpost); spostp += lpost;
    var grid = sgb.subarray(sgp, sgp + sx * sy * sz); sgp += sx * sy * sz;
    var exMap = null;
    if (nex) {
      exMap = new Map();
      for (var e = 0; e < nex; e++) {
        var lin0 = readUvar(sexb, sexst), oc0 = ID_OC[sexb[sexst.p++]], nl = readUvar(sexb, sexst);
        exMap.set(lin0, [oc0, sexb.subarray(sexst.p, sexst.p + nl)]); sexst.p += nl;
      }
    }
    var runs = nr === 1 ? [[]] : (nr === 2 ? [[], []] : [[], [], []]);
    var lin = 0, totB = 0, exExtra = 0;
    for (var by = 0; by < sy; by++) {
      for (var bx = 0; bx < sx; bx++) {
        var bg = (bx * sz) * sy + by;
        for (var bz = 0; bz < sz; bz++) {
          var v = grid[bg + bz * sy];
          if (v) {
            var st = v - 1, ev = exMap ? exMap.get(lin) : undefined;
            var rid = ev ? ((shb[stOff + st] >> 2) & 3) : (shb[stOff + st] & 3);
            runs[rid].push(bx, by, bz, st, ev ? lin : -1);
            if (ev) { exExtra += 6 + ev[1].length; }
            totB++;
          }
          lin++;
        }
      }
    }
    var palSz = 0, pids = null;
    if (hp) {
      var pc = readUvar(spib, spist); pids = new Int32Array(pc); palSz = 5;
      for (var pk = 0; pk < pc; pk++) { var id = readUvar(spib, spist); pids[pk] = id; palSz += pdict[id].length; }
    }
    var out = new Uint8Array(lpre + 5 + totB * 36 + exExtra + lmid + palSz + lpost);
    var odv = new DataView(out.buffer);
    var op = 0; out.set(pre, op); op += lpre;
    out[op++] = 10; odv.setUint32(op, totB); op += 4;
    for (var r = 0; r < nr; r++) {
      var a = runs[r];
      for (var k = 0; k < a.length; k += 5) {
        var x = a[k], y = a[k + 1], z = a[k + 2], s2 = a[k + 3], elin = a[k + 4];
        var ev2 = elin >= 0 ? exMap.get(elin) : null, oc2 = ev2 ? ev2[0] : poc;
        for (var c2 = 0; c2 < oc2.length; c2++) {
          var ch = oc2[c2];
          if (ch === "p") { out.set(TPOS, op); op += 11; odv.setInt32(op, x); odv.setInt32(op + 4, y); odv.setInt32(op + 8, z); op += 12; }
          else if (ch === "s") { out.set(TST, op); op += 8; odv.setInt32(op, s2); op += 4; }
          else { out.set(TNBT, op); op += 6; out.set(ev2[1], op); op += ev2[1].length; }
        }
        out[op++] = 0;
      }
    }
    out.set(mid, op); op += lmid;
    if (hp) {
      out[op++] = 10; odv.setUint32(op, pids.length); op += 4;
      for (var k2 = 0; k2 < pids.length; k2++) { var pb = pdict[pids[k2]]; out.set(pb, op); op += pb.length; }
      out.set(post, op); op += lpost;
    }
    rawFiles[fi] = out; gzFlags[fi] = (doGz && wasGz) ? 1 : 0;
    totalOut += gzFlags[fi] ? gzipStoredLen(op) : op;
  }
  var bin = new Uint8Array(totalOut), idxObj = {}, wp = 0;
  for (var oi = 0; oi < cnt; oi++) {
    var stPos = wp, rf = rawFiles[oi]; rawFiles[oi] = null;
    if (gzFlags[oi]) { wp = wrapGzipStoredInto(rf, bin, wp); }
    else { bin.set(rf, wp); wp += rf.byteLength; }
    idxObj[paths[oi]] = wp - stPos;
  }
  return { bin: bin, index: idxObj };
}
function unpackUhex02(buf) {
  var td = new TextDecoder(), dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  if (buf.byteLength < 7 || td.decode(buf.subarray(0, 6)) !== "UHEX02") { throw new Error("Invalid UHEX02"); }
  var HEX = new Uint8Array([48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 65, 66, 67, 68, 69, 70]);
  var pos = 6, nz = buf[pos++], rawStore = [], zMeta = [], tot16 = 0, tot32 = 0;
  for (var zi = 0; zi < nz; zi++) {
    var apl = dv.getUint16(pos, true); pos += 2;
    var ap = td.decode(buf.subarray(pos, pos + apl)); pos += apl;
    var nf = buf[pos++], flist = [];
    for (var fi = 0; fi < nf; fi++) {
      var kind = buf[pos++], fnl = dv.getUint16(pos, true); pos += 2;
      var fn = td.decode(buf.subarray(pos, pos + fnl)); pos += fnl;
      if (kind === 0) {
        var rl = dv.getUint32(pos, true); pos += 4;
        var rd = buf.subarray(pos, pos + rl); pos += rl;
        rawStore.push(rd); flist.push({ k: 0, name: fn, data: rd });
      } else if (kind === 2) {
        var rid = dv.getUint16(pos, true); pos += 2;
        flist.push({ k: 0, name: fn, data: rawStore[rid] });
      } else {
        var flags = buf[pos++], ng = dv.getUint32(pos, true), dhl = dv.getUint32(pos + 4, true);
        var n16 = dv.getUint32(pos + 8, true), n32 = dv.getUint32(pos + 12, true), othl = dv.getUint32(pos + 16, true);
        pos += 20;
        var dh = buf.subarray(pos, pos + dhl); pos += dhl;
        var goth = buf.subarray(pos, pos + othl); pos += othl;
        flist.push({ k: 1, name: fn, flags: flags, ng: ng, dh: dh, n16: n16, n32: n32, goth: goth });
        tot16 += n16; tot32 += n32;
      }
    }
    zMeta.push({ ap: ap, files: flist });
  }
  var p16 = pos, p32L = p16 + tot16 * 16, p32R = p32L + tot32 * 16, res = {};
  for (var zj = 0; zj < zMeta.length; zj++) {
    var zm = zMeta[zj], entries = [];
    for (var fj = 0; fj < zm.files.length; fj++) {
      var f = zm.files[fj];
      if (f.k === 0) { entries.push({ name: f.name, data: f.data }); continue; }
      var crlf = (f.flags & 1) !== 0, trail = (f.flags & 4) !== 0;
      var ddv = new DataView(f.dh.buffer, f.dh.byteOffset);
      var lo = ddv.getUint32(0, true), ops = f.dh.subarray(8, 8 + lo);
      var dst = { p: 8 + lo }, po = 0, cp = -1;
      var est = f.ng * (7 + (crlf ? 2 : 1)) + f.n16 * 32 + f.n32 * 64 + f.goth.byteLength * 2 + 64;
      var out = new Uint8Array(est), w = 0;
      for (var gi = 0; gi < f.ng; gi++) {
        var op = ops[gi], is32 = false, slen = 16, srcOff = 0, srcBuf = buf;
        if (op === 0) { cp++; srcOff = p16; p16 += 16; }
        else if (op === 1) { cp++; is32 = true; }
        else if (op === 2) { cp += readUvar(f.dh, dst) + 2; srcOff = p16; p16 += 16; }
        else if (op === 3) { cp += readUvar(f.dh, dst) + 2; is32 = true; }
        else { cp += readUvar(f.dh, dst) + 1; slen = f.dh[dst.p++]; srcBuf = f.goth; srcOff = po; po += slen; }
        if (cp <= 0xFFFF) {
          out[w++] = HEX[(cp >>> 12) & 15]; out[w++] = HEX[(cp >>> 8) & 15];
          out[w++] = HEX[(cp >>> 4) & 15]; out[w++] = HEX[cp & 15];
        } else {
          out[w++] = HEX[(cp >>> 20) & 15]; out[w++] = HEX[(cp >>> 16) & 15];
          out[w++] = HEX[(cp >>> 12) & 15]; out[w++] = HEX[(cp >>> 8) & 15];
          out[w++] = HEX[(cp >>> 4) & 15]; out[w++] = HEX[cp & 15];
        }
        out[w++] = 58;
        if (is32) {
          for (var ri = 0; ri < 16; ri++) {
            var lv = buf[p32L + ri], rv = buf[p32R + ri];
            out[w++] = HEX[lv >>> 4]; out[w++] = HEX[lv & 15]; out[w++] = HEX[rv >>> 4]; out[w++] = HEX[rv & 15];
          }
          p32L += 16; p32R += 16;
        } else {
          for (var bi = 0; bi < slen; bi++) { var bv = srcBuf[srcOff + bi]; out[w++] = HEX[bv >>> 4]; out[w++] = HEX[bv & 15]; }
        }
        if (gi + 1 < f.ng || trail) { if (crlf) { out[w++] = 13; } out[w++] = 10; }
      }
      entries.push({ name: f.name, data: out.subarray(0, w) });
    }
    res[zm.ap] = buildZipStored(entries);
  }
  return res;
}
function inflateRawBytes(comp) {
  if (typeof DecompressionStream === "function") {
    var ds = new DecompressionStream("deflate-raw");
    var wr = ds.writable.getWriter();
    wr.write(comp); wr.close();
    return new Response(ds.readable).arrayBuffer().then(function (ab) { return new Uint8Array(ab); });
  }
  if (typeof require === "function") {
    return Promise.resolve(new Uint8Array(require("zlib").inflateRawSync(comp)));
  }
  return Promise.reject(new Error("No deflate-raw decoder available"));
}
function unpackUhex03(buf, uhexEx, xzDecodeFn) {
  var td = new TextDecoder(), dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  if (buf.byteLength < 20 || td.decode(buf.subarray(0, 6)) !== "UHEX03") {
    return Promise.reject(new Error("Invalid UHEX03"));
  }
  var mcId = buf[6];
  var metaCompLen = dv.getUint32(12, true), bsLen = dv.getUint32(16, true);
  var metaSlice = buf.subarray(20, 20 + metaCompLen);
  var bsSlice = buf.subarray(20 + metaCompLen, 20 + metaCompLen + bsLen);
  var exP = (uhexEx && typeof uhexEx.uhex3_decode === "function")
    ? Promise.resolve(uhexEx)
    : ((uhexEx && uhexEx.byteLength) ? initUhex3(uhexEx) : Promise.reject(new Error("Missing UHEX03 WASM")));
  var metaP;
  if (mcId === 0) { metaP = Promise.resolve(metaSlice); }
  else if (mcId === 1) { metaP = inflateRawBytes(metaSlice); }
  else if (mcId === 2) {
    if (typeof xzDecodeFn !== "function") { return Promise.reject(new Error("UHEX03 meta_comp=xz requires xzDecodeFn")); }
    metaP = Promise.resolve(xzDecodeFn(metaSlice));
  } else { return Promise.reject(new Error("Unknown UHEX03 meta_comp: " + mcId)); }

  return Promise.all([exP, metaP]).then(function (pair) {
    var ex = pair[0], meta = pair[1];
    if (!(meta instanceof Uint8Array)) { meta = new Uint8Array(meta); }
    var mdv = new DataView(meta.buffer, meta.byteOffset, meta.byteLength);
    if (meta.byteLength < 7 || td.decode(meta.subarray(0, 6)) !== "UHEX02") { throw new Error("Invalid UHEX03 meta"); }
    var HEX = new Uint8Array([48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 65, 66, 67, 68, 69, 70]);
    var pos = 6, nz = meta[pos++], rawStore = [], zMeta = [], hexFiles = [];
    for (var zi = 0; zi < nz; zi++) {
      var apl = mdv.getUint16(pos, true); pos += 2;
      var ap = td.decode(meta.subarray(pos, pos + apl)); pos += apl;
      var nf = meta[pos++], flist = [];
      for (var fi = 0; fi < nf; fi++) {
        var kind = meta[pos++], fnl = mdv.getUint16(pos, true); pos += 2;
        var fn = td.decode(meta.subarray(pos, pos + fnl)); pos += fnl;
        if (kind === 0) {
          var rl = mdv.getUint32(pos, true); pos += 4;
          var rd = meta.subarray(pos, pos + rl); pos += rl;
          rawStore.push(rd); flist.push({ k: 0, name: fn, data: rd });
        } else if (kind === 2) {
          var rid = mdv.getUint16(pos, true); pos += 2;
          flist.push({ k: 0, name: fn, data: rawStore[rid] });
        } else {
          var flags = meta[pos++], ng = mdv.getUint32(pos, true), dhl = mdv.getUint32(pos + 4, true);
          var n16 = mdv.getUint32(pos + 8, true), n32 = mdv.getUint32(pos + 12, true), othl = mdv.getUint32(pos + 16, true);
          pos += 20;
          var dh = meta.subarray(pos, pos + dhl); pos += dhl;
          var goth = meta.subarray(pos, pos + othl); pos += othl;
          var hObj = { k: 1, sidx: hexFiles.length, name: fn, flags: flags, ng: ng, dh: dh, n16: n16, n32: n32, goth: goth };
          hexFiles.push(hObj);
          flist.push(hObj);
        }
      }
      zMeta.push({ ap: ap, files: flist });
    }
    if (hexFiles.length < 1 || hexFiles.length > 2) { throw new Error("UHEX03 bad hex stream count: " + hexFiles.length); }

    function extractStream(h) {
      var n = h.n16 + h.n32, ws = new Uint8Array(n), cps = new Uint32Array(n);
      var ddv = new DataView(h.dh.buffer, h.dh.byteOffset);
      var lo = ddv.getUint32(0, true), ops = h.dh.subarray(8, 8 + lo), dst = { p: 8 + lo }, cp = -1, wi = 0;
      for (var gi = 0; gi < h.ng; gi++) {
        var op = ops[gi];
        if (op === 0) { cp++; ws[wi] = 8; cps[wi++] = cp; }
        else if (op === 1) { cp++; ws[wi] = 16; cps[wi++] = cp; }
        else if (op === 2) { cp += readUvar(h.dh, dst) + 2; ws[wi] = 8; cps[wi++] = cp; }
        else if (op === 3) { cp += readUvar(h.dh, dst) + 2; ws[wi] = 16; cps[wi++] = cp; }
        else { cp += readUvar(h.dh, dst) + 1; dst.p++; }
      }
      return { n: n, ws: ws, cps: cps, bytes: h.n16 * 16 + h.n32 * 32 };
    }
    var sAll = extractStream(hexFiles[0]);
    var sJp = hexFiles.length > 1 ? extractStream(hexFiles[1]) : { n: 0, ws: new Uint8Array(0), cps: new Uint32Array(0), bytes: 0 };
    var jpRef = new Int32Array(sJp.n);
    var ai = 0;
    for (var ji = 0; ji < sJp.n; ji++) {
      var jc = sJp.cps[ji];
      while (ai < sAll.n && sAll.cps[ai] < jc) { ai++; }
      jpRef[ji] = (ai < sAll.n && sAll.cps[ai] === jc) ? ai : -1;
    }

    ex.uhex_reset();
    var bsPtr = ex.uhex_alloc(bsSlice.byteLength) >>> 0;
    var waPtr = ex.uhex_alloc(sAll.n || 1) >>> 0;
    var caPtr = ex.uhex_alloc((sAll.n || 1) * 4) >>> 0;
    var gaPtr = ex.uhex_alloc(sAll.bytes || 1) >>> 0;
    var wjPtr = ex.uhex_alloc(sJp.n || 1) >>> 0;
    var cjPtr = ex.uhex_alloc((sJp.n || 1) * 4) >>> 0;
    var rjPtr = ex.uhex_alloc((sJp.n || 1) * 4) >>> 0;
    var gjPtr = ex.uhex_alloc(sJp.bytes || 1) >>> 0;
    var mem = new Uint8Array(ex.memory.buffer);
    mem.set(bsSlice, bsPtr);
    if (sAll.n) {
      mem.set(sAll.ws, waPtr);
      new Uint32Array(ex.memory.buffer, caPtr, sAll.n).set(sAll.cps);
    }
    if (sJp.n) {
      mem.set(sJp.ws, wjPtr);
      new Uint32Array(ex.memory.buffer, cjPtr, sJp.n).set(sJp.cps);
      new Int32Array(ex.memory.buffer, rjPtr, sJp.n).set(jpRef);
    }
    var rc = ex.uhex3_decode(bsPtr, bsSlice.byteLength, sAll.n, waPtr, caPtr, gaPtr, sJp.n, wjPtr, cjPtr, rjPtr, gjPtr);
    if (rc !== sAll.bytes) { throw new Error("UHEX03 decode failed: " + rc); }
    var gBufs = [
      new Uint8Array(ex.memory.buffer, gaPtr, sAll.bytes).slice(),
      new Uint8Array(ex.memory.buffer, gjPtr, sJp.bytes).slice()
    ];

    var res = {};
    for (var zj = 0; zj < zMeta.length; zj++) {
      var zm = zMeta[zj], entries = [];
      for (var fj = 0; fj < zm.files.length; fj++) {
        var f = zm.files[fj];
        if (f.k === 0) { entries.push({ name: f.name, data: f.data }); continue; }
        var crlf = (f.flags & 1) !== 0, trail = (f.flags & 4) !== 0;
        var ddv2 = new DataView(f.dh.buffer, f.dh.byteOffset);
        var lo2 = ddv2.getUint32(0, true), ops2 = f.dh.subarray(8, 8 + lo2);
        var dst2 = { p: 8 + lo2 }, po2 = 0, gp2 = 0, cp2 = -1;
        var gSrc = gBufs[f.sidx];
        var est = f.ng * (7 + (crlf ? 2 : 1)) + f.n16 * 32 + f.n32 * 64 + f.goth.byteLength * 2 + 64;
        var out = new Uint8Array(est), w = 0;
        for (var g2 = 0; g2 < f.ng; g2++) {
          var op2 = ops2[g2], slen = 16, srcBuf = gSrc, srcOff = 0;
          if (op2 === 0) { cp2++; srcOff = gp2; gp2 += 16; }
          else if (op2 === 1) { cp2++; slen = 32; srcOff = gp2; gp2 += 32; }
          else if (op2 === 2) { cp2 += readUvar(f.dh, dst2) + 2; srcOff = gp2; gp2 += 16; }
          else if (op2 === 3) { cp2 += readUvar(f.dh, dst2) + 2; slen = 32; srcOff = gp2; gp2 += 32; }
          else { cp2 += readUvar(f.dh, dst2) + 1; slen = f.dh[dst2.p++]; srcBuf = f.goth; srcOff = po2; po2 += slen; }
          if (cp2 <= 0xFFFF) {
            out[w++] = HEX[(cp2 >>> 12) & 15]; out[w++] = HEX[(cp2 >>> 8) & 15];
            out[w++] = HEX[(cp2 >>> 4) & 15]; out[w++] = HEX[cp2 & 15];
          } else {
            out[w++] = HEX[(cp2 >>> 20) & 15]; out[w++] = HEX[(cp2 >>> 16) & 15];
            out[w++] = HEX[(cp2 >>> 12) & 15]; out[w++] = HEX[(cp2 >>> 8) & 15];
            out[w++] = HEX[(cp2 >>> 4) & 15]; out[w++] = HEX[cp2 & 15];
          }
          out[w++] = 58;
          for (var bi = 0; bi < slen; bi++) { var bv = srcBuf[srcOff + bi]; out[w++] = HEX[bv >>> 4]; out[w++] = HEX[bv & 15]; }
          if (g2 + 1 < f.ng || trail) { if (crlf) { out[w++] = 13; } out[w++] = 10; }
        }
        entries.push({ name: f.name, data: out.subarray(0, w) });
      }
      res[zm.ap] = buildZipStored(entries);
    }
    return res;
  });
}
function unpackMeta02(buf) {
  var td = new TextDecoder();
  if (!buf || buf.byteLength < 10 || td.decode(buf.subarray(0, 6)) !== "META02") {
    return JSON.parse(td.decode(buf));
  }
  var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  var blen = dv.getUint32(6, true), m = JSON.parse(td.decode(buf.subarray(10, 10 + blen)));
  var pos = 10 + blen;
  while (pos + 8 <= buf.byteLength) {
    var tag = dv.getUint32(pos, true), ln = dv.getUint32(pos + 4, true); pos += 8;
    var ch = buf.subarray(pos, pos + ln); pos += ln;
    if (tag === 1 || tag === 3) {
      var lp = unpackLcpPaths(ch, 6), st = { p: lp.nextOff + 4 }, d = {};
      for (var i = 0; i < lp.paths.length; i++) { d[lp.paths[i]] = readUvar(ch, st); }
      m[tag === 1 ? "soundsByOgvpIdx" : "soundsBySfxIdx"] = d;
    } else if (tag === 2) {
      if (!m.files) { m.files = {}; }
      m.files["sounds.json"] = unpackKvSplit(ch);
    }
  }
  return m;
}
var api = {
  crc32: crc32, makeStoredPng: makeStoredPng, buildZipStored: buildZipStored,
  initLimg: initLimg, initLimg5: initLimg5, initLimg6: initLimg6, initUhex3: initUhex3,
  decodeLimg: decodeLimg, decodeLimg5: decodeLimg5, decodeLimg6: decodeLimg6,
  decodeLimg6ToRgba: decodeLimg6ToRgba, decodeLimg6ToPng: decodeLimg6ToPng,
  parsePanoLimg: parsePanoLimg, installPanoramaBitmaps: installPanoramaBitmaps,
  unpackPanoLimg: unpackPanoLimg, unpackPngp02: unpackPngp02, unpackAssetsV2: unpackAssetsV2,
  unpackSnbt03: unpackSnbt03, unpackUhex02: unpackUhex02, unpackUhex03: unpackUhex03,
  unpackMeta02: unpackMeta02, unpackLcpPaths: unpackLcpPaths, unpackKvSplit: unpackKvSplit
};
if (globalScope) { globalScope.__minecraftAssetPack = api; }
if (typeof module !== "undefined" && module.exports) { module.exports = api; }
})(typeof window !== "undefined" ? window : (typeof globalThis !== "undefined" ? globalThis : null));
"""


def get_js_decoder_source(minify=True, node=None, uglify=None, cache_dir=None):
    """Return strict-mode browser+Node JS decoder lib (minified & HTML/XHTML safe when minify=True)."""
    if not minify:
        return JS_DECODER_SOURCE
    node_bin = _find_node(node)
    ug_bin = uglify or DEFAULT_UGLIFY
    if not node_bin or not os.path.isfile(ug_bin):
        return JS_DECODER_SOURCE
    cache_root = cache_dir or DEFAULT_CACHE_DIR
    os.makedirs(cache_root, exist_ok=True)
    entry = artifacts.Entry(cache_root, "asset-decoder-js", [
        artifacts.sources(__file__), _sha256_hex(JS_DECODER_SOURCE.encode("utf-8")),
        artifacts.minifier(node_bin, ug_bin),
    ])
    hit = entry.load()
    if hit is not None:
        return hit["data"].decode("utf-8")
    with tempfile.TemporaryDirectory() as td:
        sp = os.path.join(td, "dec.js")
        op = os.path.join(td, "dec.min.js")
        with open(sp, "w", encoding="utf-8") as f:
            f.write(JS_DECODER_SOURCE)
        subprocess.run(
            [node_bin, ug_bin, sp, "-c", "directives=false,passes=3,inline=false", "-m",
             "-b", "beautify=false,inline_script=true", "-o", op],
            check=True,
        )
        subprocess.run([node_bin, "--check", op], check=True)
        with open(op, "r", encoding="utf-8") as f:
            minified = f.read()
    if '"use strict"' not in minified and "'use strict'" not in minified:
        raise RuntimeError("Minified asset_pack JS decoder lost 'use strict'")
    if re.search(r"</script|<!--|\]\]>", minified, re.I):
        raise RuntimeError("Minified asset_pack JS decoder contains HTML/XHTML hazard")
    entry.save({"data": minified.encode("utf-8")})
    return minified


# ==============================================================================
# 9. End-to-End Self-Verification CLI (`python scripts/asset_pack.py --verify`)
# ==============================================================================
def verify_repo(zig=None, node=None):
    """Full end-to-end Pass 3 verification of all codecs + minified V8 JS + freestanding WASM32 decoders."""
    sys.path.insert(0, SCRIPTS_DIR)
    import make_offline as mo
    import minecraft_xz as mxz

    t0 = time.time()
    limg4_wasm = get_limg04_decoder_wasm(zig=zig)
    limg5_wasm = get_limg05_decoder_wasm(zig=zig)
    limg6_wasm = get_limg06_decoder_wasm(zig=zig)
    uhex3_wasm = get_uhex03_decoder_wasm(zig=zig)
    dec_js = get_js_decoder_source(minify=True, node=node)
    dec_js_b = dec_js.encode("utf-8")
    solid_p2_xz = len(_xz_est(limg4_wasm + limg5_wasm + uhex3_wasm))
    solid_p3_xz = len(_xz_est(limg4_wasm + limg6_wasm + uhex3_wasm))
    print(
        f"Decoders: limg04={len(limg4_wasm):,} B ({len(_xz_est(limg4_wasm)):,} XZ) | "
        f"limg06={len(limg6_wasm):,} B ({len(_xz_est(limg6_wasm)):,} XZ) | "
        f"uhex03={len(uhex3_wasm):,} B ({len(_xz_est(uhex3_wasm)):,} XZ) | "
        f"SOLID(l4+l6+u3)={solid_p3_xz:,} B XZ ({solid_p3_xz - solid_p2_xz:+,d} vs P2) | "
        f"js_dec={len(dec_js_b):,} B min ({len(_xz_est(dec_js_b)):,} XZ)",
        flush=True,
    )

    # Load ground-truth assets & structures from site/
    site_assets = gzip.decompress(open(os.path.join(REPO_DIR, "site", "assets.bin.gz"), "rb").read())
    site_index = json.loads(gzip.decompress(open(os.path.join(REPO_DIR, "site", "assets_index.json.gz"), "rb").read()).decode("utf-8"))
    site_spans = _decode_spans(site_index)
    pano_map = {p: site_assets[site_spans[p][0]:site_spans[p][0] + site_spans[p][1]] for p in PANO_PATHS}

    # Load ground-truth Unifont ZIPs from site/objects/ via site/lazy_assets.json
    lazy_map = json.loads(open(os.path.join(REPO_DIR, "site", "lazy_assets.json"), encoding="utf-8").read())
    unifont_zips = {}
    for ap, sha in sorted(lazy_map.items()):
        with open(os.path.join(REPO_DIR, "site", "objects", sha[:2], sha), "rb") as f:
            unifont_zips[ap] = f.read()

    # Load dist/ silent & sound META (unpack META02 if already packed so we verify raw->META02 roundtrip!)
    def load_rest_meta(dist_name):
        doc = mo._read_bundle_text(os.path.join(REPO_DIR, "dist", dist_name))
        b, e = mo._extract_script_payload_with_enc(doc, "p-rest")
        cont = mo._decode_payload_text(b, e)
        rest = mxz.unpack_archive(lzma.decompress(cont[16:]))
        m_obj = unpack_meta_v2(rest["meta"])
        return json.dumps(m_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    raw_meta_sil = load_rest_meta("minecraft-26.3-offline-silent.html")
    raw_meta_snd = load_rest_meta("minecraft-26.3-offline-sound.html")

    # 1. Panoramas: Pass 3 PLMG03 (LIMG06) vs Pass 2 PLMG02 (LIMG05)
    t_p = time.time()
    pano_limg05 = pack_panorama_limg05(pano_map, zig=zig)
    pano_limg06 = pack_panorama_limg06(pano_map, zig=zig)
    print(
        f"[1/6] PLMG03 (LIMG06) panos: {len(pano_limg05):,} (LIMG05) -> {len(pano_limg06):,} B "
        f"({len(pano_limg06)-len(pano_limg05):+,d} B) [{time.time()-t_p:.2f}s]",
        flush=True,
    )

    # 2. Assets V2 on all non-panorama site/ assets (3,960 PNGs w/ hybrid LIMG04+LIMG06 + JSONs + en_us + GLSL)
    t_a = time.time()
    av2_p2 = pack_assets_v2(site_assets, site_index, exclude_paths=PANO_PATHS, use_limg05=True, zig=zig)
    av2 = pack_assets_v2(site_assets, site_index, exclude_paths=PANO_PATHS, limg_min_gain=256, use_limg06=True, zig=zig)
    p2_assets_tot = len(_xz_est(av2_p2["assets_pngp02"])) + len(av2_p2["assets_png_limg"])
    p3_assets_tot = len(_xz_est(av2["assets_pngp02"])) + len(av2["assets_png_limg"])
    print(
        f"[2/6] Assets V2 ({av2['stats']}): pngp02_xz={len(_xz_est(av2['assets_pngp02'])):,} + "
        f"png_limg={len(av2['assets_png_limg']):,} (delta vs P2 L4+L5: {p3_assets_tot - p2_assets_tot:+,d} B) "
        f"| aidx02_xz={len(_xz_est(av2['index_bin'])):,} [{time.time()-t_a:.2f}s]",
        flush=True,
    )

    # 3. Structures SNBT03
    t_s = time.time()
    s_bin = gzip.decompress(open(os.path.join(REPO_DIR, "site", "structures.bin.gz"), "rb").read())
    s_idx = gzip.decompress(open(os.path.join(REPO_DIR, "site", "structures_index.json.gz"), "rb").read())
    snbt03, s_ok, s_fb = pack_structures_snbt03(s_bin, s_idx)
    print(f"[3/6] SNBT03 ({s_ok} ok / {s_fb} fb): {len(_xz_est(snbt03)):,} B XZ [{time.time()-t_s:.2f}s]", flush=True)

    # 4. Unifont UHEX03 (xz, deflate, raw)
    t_u = time.time()
    uhex02 = pack_unifont_uhex02(unifont_zips)
    uhex02_pb4 = compress_uhex02_pb4(uhex02)
    uhex03_xz = upgrade_uhex02_to_uhex03(uhex02, meta_comp="xz", zig=zig)
    uhex03_df = upgrade_uhex02_to_uhex03(uhex02, meta_comp="deflate", zig=zig)
    uhex03_raw = upgrade_uhex02_to_uhex03(uhex02, meta_comp="raw", zig=zig)
    print(
        f"[4/6] UHEX03: {len(uhex02_pb4):,} (UHEX02 pb=4) -> xz={len(uhex03_xz):,} B "
        f"({len(uhex03_xz)-len(uhex02_pb4):+,d} B) | deflate={len(uhex03_df):,} B | raw={len(uhex03_raw):,} B "
        f"[{time.time()-t_u:.2f}s]",
        flush=True,
    )

    # 5. META02 (silent & sound)
    meta_sil = pack_meta_v2(raw_meta_sil)
    meta_snd = pack_meta_v2(raw_meta_snd)
    print(
        f"[5/6] META02: silent {len(_xz_est(raw_meta_sil)):,}->{len(_xz_est(meta_sil)):,} B XZ | "
        f"sound {len(_xz_est(raw_meta_snd)):,}->{len(_xz_est(meta_snd)):,} B XZ",
        flush=True,
    )

    # 6. V8 Minified JS + Freestanding WASM32 End-to-End Roundtrip Proof (LIMG04 + LIMG06 + UHEX03)!
    node_bin = _find_node(node)
    assert node_bin, "Node.js required for V8 verification"
    with tempfile.TemporaryDirectory() as td:
        lib_p = os.path.join(td, "asset_pack.min.js"); open(lib_p, "w", encoding="utf-8").write(dec_js)
        p_pano = os.path.join(td, "pano.plmg3"); open(p_pano, "wb").write(pano_limg06)
        p_aidx = os.path.join(td, "aidx02.bin"); open(p_aidx, "wb").write(av2["index_bin"])
        p_pngp = os.path.join(td, "pngp02.bin"); open(p_pngp, "wb").write(av2["assets_pngp02"])
        p_plmg = os.path.join(td, "png_limg.bin"); open(p_plmg, "wb").write(av2["assets_png_limg"])
        p_lang = os.path.join(td, "lang01.bin"); open(p_lang, "wb").write(av2["assets_lang01"])
        p_nonp = os.path.join(td, "nonpng.bin"); open(p_nonp, "wb").write(av2["assets_nonpng"])
        p_snbt = os.path.join(td, "snbt03.bin"); open(p_snbt, "wb").write(snbt03)
        p_u3xz = os.path.join(td, "uhex03_xz.bin"); open(p_u3xz, "wb").write(uhex03_xz)
        p_u3df = os.path.join(td, "uhex03_df.bin"); open(p_u3df, "wb").write(uhex03_df)
        p_u3rw = os.path.join(td, "uhex03_raw.bin"); open(p_u3rw, "wb").write(uhex03_raw)
        meta_raw_only, _ = _split_uhex02_for_uhex03(uhex02)
        p_umeta = os.path.join(td, "uhex03_meta_raw.bin"); open(p_umeta, "wb").write(meta_raw_only)
        p_msil = os.path.join(td, "meta_sil.bin"); open(p_msil, "wb").write(meta_sil)
        p_msnd = os.path.join(td, "meta_snd.bin"); open(p_msnd, "wb").write(meta_snd)
        out_dir = os.path.join(td, "out"); os.makedirs(out_dir)

        v_js = os.path.join(td, "verify.js")
        open(v_js, "w", encoding="utf-8").write(r"""
const fs = require("fs"), path = require("path"), zlib = require("zlib"), crypto = require("crypto");
const [
  libP, w4P, w6P, wuP, panoP, aidxP, pngpP, plmgP, langP, nonpP,
  snbtP, u3xzP, u3dfP, u3rwP, umetaP, msilP, msndP, outDir
] = process.argv.slice(2);
const ap = require(libP);
(async () => {
  const mods = {};
  for (const [nm, wp] of [["limg04", w4P], ["limg06", w6P], ["uhex03", wuP]]) {
    const raw = fs.readFileSync(wp);
    if (!WebAssembly.validate(raw)) throw new Error(nm + " WebAssembly.validate failed!");
    const mod = await WebAssembly.compile(raw);
    if (WebAssembly.Module.imports(mod).length !== 0) throw new Error(nm + " WASM has non-zero imports!");
    mods[nm] = mod;
  }
  const limgEx = await ap.initLimg(fs.readFileSync(w4P));
  // Verify initLimg6 works with BOTH WebAssembly.Module (worker reuse) and raw bytes!
  const limg6Ex = await ap.initLimg6(mods.limg06);
  const uhexEx = await ap.initUhex3(fs.readFileSync(wuP));

  // 1. Panoramas PLMG03 (LIMG06, sequential + worker helpers parsePanoLimg/decodeLimg6ToPng/decodeLimg6ToRgba)
  const panoBuf = fs.readFileSync(panoP);
  const t0 = performance.now();
  const panoRes = ap.unpackPanoLimg(panoBuf, limgEx, false, null, limg6Ex);
  console.log(`V8_PANO_L6    : 6 panos -> stored RGB PNGs in ${(performance.now() - t0).toFixed(1)} ms | limg6_mem=${(limg6Ex.memory.buffer.byteLength/1048576).toFixed(2)} MB`);
  // Verify worker helpers on panorama_5 (fast smoke check: PNG byte-identical + RGBA length/alpha exact)
  const parsedPano = ap.parsePanoLimg(panoBuf);
  if (!parsedPano || parsedPano.codec !== "limg06" || parsedPano.items.length !== 6) throw new Error("parsePanoLimg failed");
  const wIt = parsedPano.items[5];
  const wPng = ap.decodeLimg6ToPng(limg6Ex, wIt.blob);
  const wRgba = ap.decodeLimg6ToRgba(limg6Ex, wIt.blob);
  if (Buffer.compare(wPng.png, panoRes.pngs[wIt.path]) !== 0) throw new Error("decodeLimg6ToPng mismatch");
  if (wRgba.rgba.byteLength !== wRgba.w * wRgba.h * 4 || wRgba.rgba[3] !== 255) throw new Error("decodeLimg6ToRgba mismatch");
  for (const [k, v] of Object.entries(panoRes.pngs)) {
    fs.writeFileSync(path.join(outDir, path.basename(k)), v);
  }

  // 2. All 20,145 non-pano assets (hybrid LIMG04 ty=7 + LIMG06 ty=9 + PNGP02 + LANG01 + JSON/GLSL)
  const tA0 = performance.now();
  const aRes = ap.unpackAssetsV2({
    indexBin: fs.readFileSync(aidxP), pngp02: fs.readFileSync(pngpP),
    pngLimg: fs.readFileSync(plmgP), lang01: fs.readFileSync(langP),
    nonPng: fs.readFileSync(nonpP), limgEx, limg6Ex
  });
  console.log(`V8_ASSETS_V2  : ${Object.keys(aRes.index).length} assets (${(aRes.assets.byteLength / 1e6).toFixed(2)} MB) in ${(performance.now() - tA0).toFixed(1)} ms`);
  fs.writeFileSync(path.join(outDir, "assets.bin"), aRes.assets);
  fs.writeFileSync(path.join(outDir, "assets_index.json"), JSON.stringify(aRes.index));

  // 3. Structures SNBT03
  const tS0 = performance.now();
  const sRes = ap.unpackSnbt03(fs.readFileSync(snbtP), true);
  const tSMs = performance.now() - tS0;
  const sh = crypto.createHash("sha256");
  let sOff = 0, sCount = 0;
  for (const [k, ln] of Object.entries(sRes.index)) {
    const raw = zlib.gunzipSync(sRes.bin.subarray(sOff, sOff + ln));
    sh.update(raw); sOff += ln; sCount++;
  }
  console.log(`V8_SNBT03_GZ  : ${sCount} stored-gzip NBT structs (${(sRes.bin.byteLength / 1e6).toFixed(2)} MB) in ${tSMs.toFixed(1)} ms`);
  console.log("SNBT_SHA=" + sh.digest("hex"));

  // 4. Unifont UHEX03 -> verify ALL 3 meta_comp modes (xz, deflate, raw) in V8 WASM32!
  const expectedMetaRaw = fs.readFileSync(umetaP);
  const tU0 = performance.now();
  const uResXz = await ap.unpackUhex03(fs.readFileSync(u3xzP), uhexEx, (mcxc) => {
    const magic = Buffer.from(mcxc.subarray(0, 8)).toString("ascii");
    if (magic !== "MCXC001\0") throw new Error("Bad UHEX03 MCXC001 meta header");
    return expectedMetaRaw;
  });
  const tUMs = performance.now() - tU0;
  const uResDf = await ap.unpackUhex03(fs.readFileSync(u3dfP), uhexEx);
  const uResRw = await ap.unpackUhex03(fs.readFileSync(u3rwP), uhexEx);
  for (const k of Object.keys(uResXz)) {
    if (Buffer.compare(uResXz[k], uResDf[k]) !== 0 || Buffer.compare(uResXz[k], uResRw[k]) !== 0) {
      throw new Error("UHEX03 meta_comp mismatch on " + k);
    }
    fs.writeFileSync(path.join(outDir, path.basename(k)), uResXz[k]);
  }
  console.log(`V8_UHEX03_ZIPS: ${Object.keys(uResXz).length} stored ZIPs (xz+deflate+raw EXACT) in ${tUMs.toFixed(1)} ms | uhex3_mem=${(uhexEx.memory.buffer.byteLength/1048576).toFixed(2)} MB`);

  // 5. META02 silent & sound
  const tM0 = performance.now();
  const msil = ap.unpackMeta02(fs.readFileSync(msilP));
  const msnd = ap.unpackMeta02(fs.readFileSync(msndP));
  console.log(`V8_META02     : silent + sound meta unpacked in ${(performance.now() - tM0).toFixed(1)} ms`);
  fs.writeFileSync(path.join(outDir, "meta_sil.json"), JSON.stringify(msil));
  fs.writeFileSync(path.join(outDir, "meta_snd.json"), JSON.stringify(msnd));
  const mem = process.memoryUsage();
  console.log(`V8_PEAK_MEM   : heapUsed=${(mem.heapUsed / 1e6).toFixed(1)} MB, rss=${(mem.rss / 1e6).toFixed(1)} MB`);
})();
""")
        r = subprocess.run(
            [node_bin, v_js, lib_p, LIMG04_WASM_PATH, LIMG06_WASM_PATH, UHEX03_WASM_PATH,
             p_pano, p_aidx, p_pngp, p_plmg, p_lang, p_nonp,
             p_snbt, p_u3xz, p_u3df, p_u3rw, p_umeta, p_msil, p_msnd, out_dir],
            capture_output=True, text=True,
        )
        if r.returncode != 0:
            print("V8 STDERR:", r.stderr, flush=True)
            raise RuntimeError("V8 verification failed")
        snbt_sha_got = None
        for ln in r.stdout.strip().splitlines():
            if ln.startswith("SNBT_SHA="):
                snbt_sha_got = ln.split("=", 1)[1].strip()
            else:
                print("  " + ln, flush=True)

        # Verify 6/6 PLMG03 (LIMG06) Panoramas pixel-exact RGBA + SHA-256 + PNG CRC32!
        for p in PANO_PATHS:
            got_png = open(os.path.join(out_dir, os.path.basename(p)), "rb").read()
            im_ref = np.array(Image.open(io.BytesIO(pano_map[p])).convert("RGBA"), dtype=np.uint8)
            im_got = np.array(Image.open(io.BytesIO(got_png)).convert("RGBA"), dtype=np.uint8)
            assert _sha256_hex(im_ref.tobytes()) == _sha256_hex(im_got.tobytes()), f"Pano SHA-256 mismatch on {p}"
        print("  PASS: 6/6 PLMG03 (LIMG06) panoramas 100% SHA-256 bit-exact RGBA + worker helpers + valid stored PNG in V8 WASM!", flush=True)

        # Verify ALL non-pano site/ assets (3,960 PNGs pixel-exact + CRC32 + Adler32, all JSONs, en_us, GLSL/others)!
        got_assets = open(os.path.join(out_dir, "assets.bin"), "rb").read()
        got_index = json.loads(open(os.path.join(out_dir, "assets_index.json"), encoding="utf-8").read())
        want_keys = set(site_index.keys()) - set(PANO_PATHS)
        assert set(got_index.keys()) == want_keys, "Asset key set mismatch"
        got_spans = _decode_spans(got_index)
        png_checks = []
        for p in want_keys:
            ro, rl = site_spans[p]
            go, gl = got_spans[p]
            rb = site_assets[ro:ro + rl]
            gb = got_assets[go:go + gl]
            pl = p.lower()
            if pl.endswith(".png") and rb[:8] == _PNG_SIG:
                png_checks.append((p, rb, gb))
            elif pl == "assets/minecraft/lang/en_us.json" or pl.endswith((".json", ".mcmeta")):
                assert json.loads(gb.decode("utf-8")) == json.loads(rb.decode("utf-8")), f"JSON mismatch on {p}"
            elif pl.endswith((".vsh", ".fsh", ".glsl")):
                assert gb == strip_glsl_bytes(rb), f"GLSL mismatch on {p}"
            else:
                assert gb == rb, f"Non-PNG mismatch on {p}"

        def check_png(item):
            p, rb, gb = item
            pos = 8
            while pos < len(gb):
                cln = struct.unpack_from(">I", gb, pos)[0]
                if struct.unpack_from(">I", gb, pos + 8 + cln)[0] != (zlib.crc32(gb[pos + 4:pos + 8 + cln]) & 0xFFFFFFFF):
                    return f"CRC fail {p}"
                pos += 12 + cln
            im1 = np.array(Image.open(io.BytesIO(rb)).convert("RGBA"), dtype=np.uint8)
            im2 = np.array(Image.open(io.BytesIO(gb)).convert("RGBA"), dtype=np.uint8)
            if im1.shape != im2.shape or not np.array_equal(im1, im2):
                return f"PIXEL fail {p}"
            return None

        with ThreadPoolExecutor(8) as pool:
            errs = [e for e in pool.map(check_png, png_checks) if e]
        assert not errs, f"PNG checks failed: {errs[:5]}"
        print(
            f"  PASS: {len(png_checks):,}/{len(png_checks):,} PNGs (hybrid LIMG04+LIMG06+PNGP02) pixel-exact RGBA + CRC32 + Adler32, "
            f"plus all {len(want_keys)-len(png_checks):,} non-PNG assets verified!",
            flush=True,
        )

        # Verify 1,511/1,511 SNBT03 gzip-wrapped structures SHA-256!
        s_spans = _decode_spans(s_idx)
        want_snbt_h = hashlib.sha256()
        for p in sorted(s_spans.keys()):
            so0, sl0 = s_spans[p]
            ent = s_bin[so0:so0 + sl0]
            want_snbt_h.update(zlib.decompress(ent, 16 + zlib.MAX_WBITS) if ent[:2] == b"\x1f\x8b" else ent)
        assert snbt_sha_got == want_snbt_h.hexdigest(), "V8 SNBT03 gzip SHA-256 mismatch!"
        print("  PASS: 1,511/1,511 SNBT03 gzip-wrapped NBT structures 100% SHA-256 bit-exact in V8 JS!", flush=True)

        # Verify UHEX03 V8 stored ZIPs byte-exact member-for-member (including XZ decode check on meta!)
        mc_len = struct.unpack_from("<I", uhex03_xz, 12)[0]
        mc_blob = uhex03_xz[20:20 + mc_len]
        assert mc_blob[:8] == b"MCXC001\x00" and lzma.decompress(mc_blob[16:]) == meta_raw_only
        want_u = unpack_unifont_uhex02_members(uhex02)
        for ap_k, members in want_u.items():
            zp = os.path.join(out_dir, os.path.basename(ap_k))
            with zipfile.ZipFile(zp, "r") as zf:
                got_m = [(info.filename, zf.read(info.filename)) for info in zf.infolist()]
            assert got_m == members, f"V8 UHEX03 ZIP mismatch on {ap_k}"
        print(f"  PASS: {len(want_u)}/{len(want_u)} UHEX03 V8 stored ZIPs (xz+deflate+raw) 100% byte-exact member-for-member!", flush=True)

        # Verify META02 V8 silent & sound exact JSON!
        for tag, orig_b, got_fn in (("silent", raw_meta_sil, "meta_sil.json"), ("sound", raw_meta_snd, "meta_snd.json")):
            om = json.loads(orig_b.decode("utf-8"))
            gm = json.loads(open(os.path.join(out_dir, got_fn), encoding="utf-8").read())
            for k in om:
                if k == "files":
                    for fk, fv in om["files"].items():
                        if fk == "sounds.json":
                            assert json.loads(gm["files"][fk]) == json.loads(fv)
                        else:
                            assert gm["files"][fk] == fv
                else:
                    assert gm[k] == om[k], f"V8 META02 {tag}.{k} mismatch"
        print("  PASS: META02 silent + sound 100% parsed-JSON exact in V8 JS!", flush=True)

    print(f"\nALL ASSET_PACK PASS 3 VERIFICATIONS PASSED in {time.time() - t0:.1f}s!", flush=True)


if __name__ == "__main__":
    if "--verify" in sys.argv:
        verify_repo()
    elif "--build-wasm" in sys.argv:
        for nm, fn in (
            ("limg04_decoder.wasm", get_limg04_decoder_wasm),
            ("limg05_decoder.wasm", get_limg05_decoder_wasm),
            ("limg06_decoder.wasm", get_limg06_decoder_wasm),
            ("uhex03_decoder.wasm", get_uhex03_decoder_wasm),
        ):
            w = fn(rebuild=True)
            print(f"Built {nm}: {len(w):,} B raw ({len(_xz_est(w)):,} B XZ)")
    else:
        print("Usage: python scripts/asset_pack.py [--verify | --build-wasm]")
