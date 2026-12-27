#!/usr/bin/env python3
"""NEON Automated Performance Benchmark Suite for Webcraft (Minecraft 26.3 Browser Port).

Two modes:
  1. --mode kernels  (default):
     Runs reproducible, multi-run benchmarks of Webcraft's actual production browser/WASM
     subsystems in BOTH real Headless Chromium (with real Web Workers, IndexedDB, V8
     WASM-SIMD128, and performance.memory) and Node.js V8:
       - All 13+ WASM-SIMD128 worldgen/culling/sorting/hashing/compression kernels
       - Chunk meshing Web Worker (cold wasm_init + 5 realistic section workloads + world-reset memory)
       - IndexedDB blobstore (cold writes, warm reads, deferred flush, prune)
       - Inflate/decompression (WebInflate JS tinf + WASM inflate if available)

  2. --mode app:
     Drives a full staged site/ (or --url / --offline .html) in Headless Chromium with fixed
     seed, identical graphics settings, and repeatable movement paths to measure:
       - Cold startup & warm startup to interactive TitleScreen
       - World creation & entry time
       - Average FPS, 1% low FPS, frame-time percentiles (p50/p95/p99), long frames (>50ms/>100ms)
       - Chunk generation & meshing throughput (__twitMesh.report)
       - Integrated server tick times (server probe logs)
       - Peak & sustained memory + repeated world leave/rejoin retention
       - Separates software-rendered (SwiftShader) results from hardware-accelerated results.

Usage:
  python3 scripts/bench/neon_bench.py --mode kernels --out /tmp/bench_baseline.json
  python3 scripts/bench/neon_bench.py --mode app --site site --backend webgl --runs 2 --out /tmp/app_baseline.json
"""
from __future__ import annotations

import argparse
import base64
import functools
import http.server
import json
import math
import os
import platform
import re
import shutil
import socket
import statistics
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
WASM_SIMD_DIR = ROOT / "scripts" / "wasm_simd"
WASM_GC_DIR = ROOT / "target_teavm_263" / "wasm-gc"

sys.path.insert(0, str(WASM_SIMD_DIR))
import mesh_kernel_selfcheck as mks  # noqa: E402


# ---------------------------------------------------------------------------
# Environment & Statistics Helpers
# ---------------------------------------------------------------------------


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    xs = sorted(values)
    if len(xs) == 1:
        return float(xs[0])
    k = (len(xs) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return float(xs[int(k)])
    return float(xs[f] + (xs[c] - xs[f]) * (k - f))


def summarize_samples(samples: list[float]) -> dict:
    if not samples:
        return {"n": 0, "min": 0.0, "median": 0.0, "mean": 0.0, "p95": 0.0, "max": 0.0}
    return {
        "n": len(samples),
        "min": round(min(samples), 3),
        "median": round(statistics.median(samples), 3),
        "mean": round(statistics.mean(samples), 3),
        "p95": round(percentile(samples, 95), 3),
        "max": round(max(samples), 3),
    }


def collect_host_info() -> dict:
    cpu_model = platform.processor() or "unknown"
    try:
        with open("/proc/cpuinfo", encoding="utf-8") as f:
            for line in f:
                if line.startswith("model name"):
                    cpu_model = line.split(":", 1)[1].strip()
                    break
    except OSError:
        pass
    mem_gb = 0.0
    try:
        with open("/proc/meminfo", encoding="utf-8") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    mem_gb = round(int(line.split()[1]) / (1024.0 * 1024.0), 2)
                    break
    except OSError:
        pass
    git_sha = "unknown"
    git_branch = "unknown"
    try:
        git_sha = subprocess.check_output(["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, text=True).strip()
        git_branch = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=ROOT, text=True).strip()
    except Exception:
        pass
    node_ver = "unknown"
    try:
        node_ver = subprocess.check_output(["node", "--version"], text=True).strip()
    except Exception:
        pass
    return {
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "os": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "cpu_model": cpu_model,
        "cpu_cores": os.cpu_count() or 1,
        "ram_gib": mem_gb,
        "node_version": node_ver,
        "git_branch": git_branch,
        "git_sha": git_sha,
    }


def find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def is_software_renderer(gl_renderer: str, gpu_adapter_info: dict | None = None) -> bool:
    s = (gl_renderer or "").lower()
    if any(tok in s for tok in ("swiftshader", "llvmpipe", "softpipe", "microsoft basic render", "angle (google, vulkan 1.3.0 (swiftshader")):
        return True
    if gpu_adapter_info and gpu_adapter_info.get("isFallbackAdapter"):
        return True
    return False


def renderer_class(gl_renderer: str | None, gpu_adapter_info: dict | None = None) -> str:
    """Classify the renderer without treating an unavailable probe as hardware."""
    identity = (gl_renderer or "").strip()
    if not identity or identity.lower() in {"unknown", "unavailable", "null"}:
        return "UNKNOWN"
    return "SOFTWARE_RENDERED" if is_software_renderer(identity, gpu_adapter_info) else "HARDWARE_ACCELERATED"


# ---------------------------------------------------------------------------
# Realistic Chunk Meshing Fixtures (MC 26.3 wire format)
# ---------------------------------------------------------------------------


def build_mesh_bench_fixtures() -> dict:
    """Build deterministic DEFS, TAGS, and 5 realistic chunk-section JOBs."""
    epoch = 1
    db = mks.DefsBuilder(epoch)

    # Shape 2: bottom slab (lower half)
    slab_rows = [0xFFFF if r < 8 else 0 for r in range(16)]
    db.add_shape(2, slab_rows)

    def add_cube_part(pid: int, ao: int, layer: int, tint: int, sprite: int = 0, u0: float = 0.0):
        buckets = []
        for d in range(6):
            q = mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, layer=layer, tint_index=tint, sprite_id=sprite, u0=u0, u1=u0 + 0.0625)
            buckets.append([q])
        buckets.append([])
        db.add_part(pid, ao, buckets)

    def add_slab_part(pid: int, ao: int):
        buckets = []
        for d in range(6):
            if d == 1:
                buckets.append([])
            else:
                q = mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 0.5, 1.0, layer=0, tint_index=-1)
                buckets.append([q])
        q_up = mks.make_box_quad(1, 0.0, 0.0, 0.0, 1.0, 0.5, 1.0, layer=0, tint_index=-1)
        buckets.append([q_up])
        db.add_part(pid, ao, buckets)

    def add_grass_part(pid: int):
        buckets = []
        for d in range(6):
            if d == 1:
                buckets.append([mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, layer=0, tint_index=0)])
            elif d >= 2:
                buckets.append([
                    mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, layer=0, tint_index=-1),
                    mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, layer=1, tint_index=0),
                ])
            else:
                buckets.append([mks.make_box_quad(d, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, layer=0, tint_index=-1)])
        buckets.append([])
        db.add_part(pid, 1, buckets)

    # Parts: 0..3 stone variants, 4 dirt, 5 grass_block, 6 leaves, 7 slab, 8 ore, 9 log
    for p in range(4):
        add_cube_part(p, 1, 0, -1, sprite=0, u0=0.0625 * p)
    add_cube_part(4, 1, 0, -1, sprite=0, u0=0.25)
    add_grass_part(5)
    add_cube_part(6, 1, 1, 0, sprite=0, u0=0.3125)
    add_slab_part(7, 1)
    add_cube_part(8, 1, 0, -1, sprite=0, u0=0.375)
    add_cube_part(9, 1, 0, -1, sprite=12, u0=0.4375)

    # Models: 0..3 single stone, 4 weighted stone (4 variants), 5 dirt, 6 grass, 7 leaves, 8 slab, 9 ore, 10 log
    for m in range(4):
        db.add_model_single(m, m)
    db.add_model_weighted(4, [(1, 0), (1, 1), (1, 2), (1, 3)])
    db.add_model_single(5, 4)
    db.add_model_single(6, 5)
    db.add_model_single(7, 6)
    db.add_model_single(8, 7)
    db.add_model_single(9, 8)
    db.add_model_single(10, 9)

    # Fluid model 1: water
    db.add_fluid_model(1, layer=2, overlay=1, tint=1, sprites=[
        (0.0, 0.0625, 0.0, 0.0625, 20),
        (0.0, 0.0625, 0.0, 0.0625, 21),
        (0.0, 0.0625, 0.0, 0.0625, 22),
    ])

    full_occ = (1, 1, 1, 1, 1, 1)
    no_occ = (0, 0, 0, 0, 0, 0)
    slab_occ = (1, 0, 2, 2, 2, 2)
    solid_flags = mks.F_SOLID_RENDER | mks.F_MODEL | mks.F_COLLISION_FULL | mks.F_SOLID | mks.F_BLOCKS_FLUID_FLOW

    db.add_state(0, mks.F_AIR | mks.F_LIGHT_PERMEABLE, shade=1.0, block_id=0, occ=no_occ, name="minecraft:air")
    db.add_state(1, solid_flags, shade=0.2, block_id=1, occ=full_occ, model=4, sturdy=0x3F, name="minecraft:stone")
    db.add_state(2, solid_flags, shade=0.2, block_id=2, occ=full_occ, model=5, sturdy=0x3F, name="minecraft:dirt")
    db.add_state(3, solid_flags, shade=0.2, block_id=3, occ=full_occ, tints=1, model=6, sturdy=0x3F, extra=1, name="minecraft:grass_block")
    db.add_state(4, mks.F_MODEL | mks.F_LEAVES | mks.F_LIGHT_PERMEABLE | mks.F_BLOCKS_FLUID_FLOW, shade=0.8, skip_rule=2, block_id=4, occ=no_occ, tints=1, model=7, extra=1, name="minecraft:oak_leaves")
    db.add_state(5, mks.F_MODEL | mks.F_LIGHT_PERMEABLE | mks.F_SOLID | mks.F_BLOCKS_FLUID_FLOW, shade=1.0, block_id=5, occ=slab_occ, model=8, sturdy=1, name="minecraft:stone_slab")
    db.add_state(6, solid_flags, shade=0.2, block_id=6, occ=full_occ, model=9, sturdy=0x3F, name="minecraft:iron_ore")
    db.add_state(7, mks.F_LIGHT_PERMEABLE | mks.F_FLUID_SOURCE | mks.F_FLUID_TINT, shade=1.0, skip_rule=3, block_id=7, occ=no_occ, fluid_group=1, fluid_model=1, amount=8, own_height=8.0 / 9.0, extra=1, name="minecraft:water[level=0]")
    db.add_state(8, mks.F_LIGHT_PERMEABLE | mks.F_FLUID_TINT, shade=1.0, skip_rule=3, block_id=7, occ=no_occ, fluid_group=1, fluid_model=1, amount=4, own_height=4.0 / 9.0, extra=1, name="minecraft:water[level=4]")
    db.add_state(9, solid_flags, emission=3, shade=0.2, block_id=9, occ=full_occ, model=10, sturdy=0x3F, name="minecraft:magma_block")
    defs = db.build()

    halo = 20
    pad = 2
    cells = halo * halo * halo

    def idx(x: int, y: int, z: int) -> int:
        return ((y + pad) * halo + (z + pad)) * halo + (x + pad)

    def make_job(job_id: int, states_arr: list[int], light_arr: list[int], extras: list[tuple[int, int]], ox: int = 0, oy: int = 64, oz: int = 0, ao: int = 1) -> bytes:
        ex_words: list[int] = []
        for cell_idx, color in extras:
            ex_words.append((1 << 24) | (cell_idx & 0xFFFF))
            ex_words.append(color)
        ex_bytes = struct.pack(f"<{len(ex_words)}I", *ex_words) if ex_words else b""
        hdr = struct.pack(
            "<iiii6fiiiiii",
            2, job_id, epoch, 1 if ao else 0,
            0.5, 1.0, 0.8, 0.8, 0.6, 0.6,
            ox, oy, oz, len(ex_bytes), halo, 0
        )
        return hdr + struct.pack(f"<{cells}H", *states_arr) + bytes(light_arr) + ex_bytes

    # 1. Empty air section
    st_empty = [0] * cells
    lt_sky = [0xF0] * cells
    job_empty = make_job(1, st_empty, lt_sky, [])

    # 2. Solid underground section (100% buried stone + ores, like y=-32..48)
    st_solid = [1] * cells
    for y in range(-pad, 16 + pad):
        for z in range(-pad, 16 + pad):
            for x in range(-pad, 16 + pad):
                h = ((x * 73856093) ^ (y * 19349663) ^ (z * 83492791)) & 31
                if h == 0:
                    st_solid[idx(x, y, z)] = 6
                elif h == 1:
                    st_solid[idx(x, y, z)] = 2
    job_solid = make_job(2, st_solid, [0x00] * cells, [], oy=-16)

    # 3. Underground cave + ore + magma (half solid, carved tunnel exposing faces + AO)
    st_cave = list(st_solid)
    lt_cave = [0x00] * cells
    for y in range(-pad, 16 + pad):
        for z in range(-pad, 16 + pad):
            for x in range(-pad, 16 + pad):
                dx = x - 8.0
                dy = y - 7.5
                dz = z - 8.0
                d2 = dx * dx * 0.4 + dy * dy + dz * dz * 0.5
                if d2 < 22.0:
                    st_cave[idx(x, y, z)] = 0
                    lt_cave[idx(x, y, z)] = 0x0C
                elif d2 < 26.0 and ((x + y + z) & 7) == 0:
                    st_cave[idx(x, y, z)] = 9
    job_cave = make_job(3, st_cave, lt_cave, [], oy=-32)

    # 4. Surface terrain with smooth AO, hills, grass tint, oak leaves, slabs
    st_surf = [0] * cells
    lt_surf = [0xF0] * cells
    ex_surf: list[tuple[int, int]] = []
    for z in range(-pad, 16 + pad):
        for x in range(-pad, 16 + pad):
            h = int(6 + 3.0 * math.sin(x * 0.35) + 2.5 * math.cos(z * 0.4))
            for y in range(-pad, 16 + pad):
                c = idx(x, y, z)
                if y < h - 2:
                    st_surf[c] = 1
                    lt_surf[c] = 0x00
                elif y < h:
                    st_surf[c] = 2
                    lt_surf[c] = 0x00
                elif y == h:
                    st_surf[c] = 3
                    lt_surf[c] = 0xD0
                    if 0 <= x < 16 and 0 <= y < 16 and 0 <= z < 16:
                        ex_surf.append((x | (z << 4) | (y << 8), 0xFF79C05A))
                elif y == h + 1 and ((x + z) % 7 == 0):
                    st_surf[c] = 5
                    lt_surf[c] = 0xE0
                elif h + 3 <= y <= h + 5 and 3 <= x <= 11 and 3 <= z <= 11 and ((x - 7) ** 2 + (z - 7) ** 2) <= 10:
                    st_surf[c] = 4
                    lt_surf[c] = 0xC0
                    if 0 <= x < 16 and 0 <= y < 16 and 0 <= z < 16:
                        ex_surf.append((x | (z << 4) | (y << 8), 0xFF59AE30))
    job_surface = make_job(4, st_surf, lt_surf, ex_surf, oy=64)

    # 5. Fluid shoreline (water source + flowing stream + stone basin + smooth AO)
    st_fluid = [0] * cells
    lt_fluid = [0xF0] * cells
    ex_fluid: list[tuple[int, int]] = []
    for z in range(-pad, 16 + pad):
        for x in range(-pad, 16 + pad):
            bed = 4 + (3 if x < 4 else 0) + (2 if z < 3 else 0)
            for y in range(-pad, 16 + pad):
                c = idx(x, y, z)
                if y < bed:
                    st_fluid[c] = 1
                    lt_fluid[c] = 0x00
                elif y <= 7:
                    is_src = (x >= 5 and z >= 4)
                    st_fluid[c] = 7 if is_src else 8
                    lt_fluid[c] = 0xC0
                    if 0 <= x < 16 and 0 <= y < 16 and 0 <= z < 16:
                        ex_fluid.append((x | (z << 4) | (y << 8), 0xFF3F76E4))
    job_fluid = make_job(5, st_fluid, lt_fluid, ex_fluid, oy=56)

    tags_on = mks.make_tags_blob(1, [i * 17 for i in range(16)], [100 + i for i in range(16)])

    return {
        "reset_b64": base64.b64encode(mks.make_reset_blob(epoch, 0, 16)).decode("ascii"),
        "dispose_b64": base64.b64encode(mks.make_reset_blob(-1, 0, 0)).decode("ascii"),
        "defs_b64": base64.b64encode(bytes(defs)).decode("ascii"),
        "tags_b64": base64.b64encode(tags_on).decode("ascii"),
        "jobs": {
            "empty_air": base64.b64encode(job_empty).decode("ascii"),
            "solid_underground": base64.b64encode(job_solid).decode("ascii"),
            "cave_mixed_ao": base64.b64encode(job_cave).decode("ascii"),
            "surface_terrain_ao": base64.b64encode(job_surface).decode("ascii"),
            "fluid_shoreline_ao": base64.b64encode(job_fluid).decode("ascii"),
        },
    }


def build_inflate_fixtures() -> dict:
    """Build deterministic realistic zlib/raw-deflate payloads for inflate benchmarking."""
    rng_state = 0x12345678

    def next_u32() -> int:
        nonlocal rng_state
        rng_state = (rng_state * 1664525 + 1013904223) & 0xFFFFFFFF
        return rng_state

    # 1. Texture-like RGBA rows (128x128 = 65536 B, structured repeats + noise)
    tex = bytearray(65536)
    for y in range(128):
        for x in range(128):
            off = (y * 128 + x) * 4
            tex[off] = (x * 2 + (y & 7)) & 255
            tex[off + 1] = (y * 2 + (x & 3)) & 255
            tex[off + 2] = ((x ^ y) & 63) + 64
            tex[off + 3] = 255
    tex_zlib = zlib.compress(bytes(tex), level=6)

    # 2. Anvil-like chunk NBT (32 KiB structured palette/longs + ASCII tag names)
    anvil = bytearray()
    header_tag = b"\x0a\x00\x00\x09\x00\x08sections\x0a\x00\x00\x00\x18"
    anvil.extend(header_tag)
    while len(anvil) < 32768:
        anvil.extend(b"\x07\x00\x0aBlockLight\x00\x00\x08\x00")
        b = (next_u32() >> 24) & 0xFF
        anvil.extend(bytes([b, b, b, 0xFF, 0xF0, 0xE0, 0xD0, 0xC0]) * 16)
        anvil.extend(b"minecraft:stone\x00minecraft:deepslate\x00minecraft:air\x00")
    anvil = anvil[:32768]
    anvil_zlib = zlib.compress(bytes(anvil), level=6)

    # 3. Structure-like NBT (64 KiB repetitive block palette + pos triples)
    struct_raw = bytearray()
    for i in range(4096):
        struct_raw.extend(struct.pack("<HHHH", i & 15, (i >> 4) & 15, (i >> 8) & 15, i % 11))
        struct_raw.extend(b"\x00\x00\x01\x02\x03\x04\x05\x06")
    struct_raw = struct_raw[:65536]
    struct_raw_deflate = zlib.compressobj(level=6, wbits=-15)
    struct_deflated = struct_raw_deflate.compress(bytes(struct_raw)) + struct_raw_deflate.flush()

    return {
        "texture_64k_zlib": {
            "raw_len": len(tex),
            "z_b64": base64.b64encode(tex_zlib).decode("ascii"),
            "raw_adler32": zlib.adler32(bytes(tex)) & 0xFFFFFFFF,
            "mode": "zlib",
        },
        "anvil_32k_zlib": {
            "raw_len": len(anvil),
            "z_b64": base64.b64encode(anvil_zlib).decode("ascii"),
            "raw_adler32": zlib.adler32(bytes(anvil)) & 0xFFFFFFFF,
            "mode": "zlib",
        },
        "structure_64k_raw": {
            "raw_len": len(struct_raw),
            "z_b64": base64.b64encode(struct_deflated).decode("ascii"),
            "raw_adler32": zlib.adler32(bytes(struct_raw)) & 0xFFFFFFFF,
            "mode": "raw",
        },
    }


def extract_web_inflate_tinf_js() -> str:
    """Extract the exact production JS tinf inflater from WebInflate.java so we benchmark the real code."""
    src = (ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebInflate.java").read_text(encoding="utf-8")
    m = re.search(r'@JSBody\([^)]*script\s*=\s*"""\n(.*?)"""\s*\)', src, re.S)
    if not m:
        raise RuntimeError("Could not extract nativeInflate @JSBody text block from WebInflate.java")
    return "function webInflateTinf(src, offset, length, mode, maxOutput) {\n" + m.group(1) + "\n}\n"


# ---------------------------------------------------------------------------
# Shared JS Benchmark Runner (works in both Headless Chromium and Node V8!)
# ---------------------------------------------------------------------------

SIMD_BENCH_JS = r"""
function runSimdKernelBench(runs) {
  var api = globalThis.__mcWebSimd;
  if (!api || !api.available) {
    return { available: false };
  }
  var mem = new WebAssembly.Memory({ initial: 512 }); // 32 MiB
  var ex = api.bind(mem);
  if (!ex) { return { available: false, error: "bind failed" }; }
  var buf = mem.buffer;
  var u8 = new Uint8Array(buf);
  var i32 = new Int32Array(buf);
  var f32 = new Float32Array(buf);
  var f64 = new Float64Array(buf);

  var off = 65536;
  function alloc(bytes, align) {
    align = align || 16;
    off = (off + align - 1) & ~(align - 1);
    var p = off;
    off += bytes;
    return p;
  }

  // Scratch region for SIMD module
  var scratchPtr = alloc(262144, 16);
  if (typeof ex.simd_set_scratch === "function") { ex.simd_set_scratch(scratchPtr); }

  // Deterministic PRNG
  var seed = 0x9E3779B9 | 0;
  function randU32() {
    seed = (Math.imul(seed, 1664525) + 1013904223) | 0;
    return seed >>> 0;
  }
  function randF() { return (randU32() / 4294967296.0); }

  // 1. Perm table (256 bytes)
  var permPtr = alloc(256, 16);
  for (var i = 0; i < 256; i++) { u8[permPtr + i] = i; }
  for (var i = 255; i > 0; i--) {
    var j = randU32() % (i + 1);
    var tmp = u8[permPtr + i]; u8[permPtr + i] = u8[permPtr + j]; u8[permPtr + j] = tmp;
  }

  // Noise output buffers
  var outNoiseF64 = alloc(16 * 384 * 16 * 8, 16);
  var outPerlinF32 = alloc(16 * 384 * 16 * 4, 16);

  // 2. Aquifer Voronoi (32768 queries x 12 cells)
  var cellXyzPtr = alloc(12 * 3 * 4, 16);
  for (var c = 0; c < 12; c++) {
    i32[(cellXyzPtr >> 2) + c * 3 + 0] = (c % 3) * 16 + (randU32() & 15);
    i32[(cellXyzPtr >> 2) + c * 3 + 1] = ((c / 3) | 0) * 12 + (randU32() & 7);
    i32[(cellXyzPtr >> 2) + c * 3 + 2] = ((c * 5) % 3) * 16 + (randU32() & 15);
  }
  var aqN = 32768;
  var queryXyzPtr = alloc(aqN * 3 * 4, 16);
  for (var q = 0; q < aqN; q++) {
    i32[(queryXyzPtr >> 2) + q * 3 + 0] = q & 15;
    i32[(queryXyzPtr >> 2) + q * 3 + 1] = (q >> 8) & 127;
    i32[(queryXyzPtr >> 2) + q * 3 + 2] = (q >> 4) & 15;
  }
  var outBestIdx4 = alloc(aqN * 4 * 4, 16);
  var outBestDist4 = alloc(aqN * 4 * 4, 16);

  // 3. Beardifier volume (16x64x16, 16 rigids + 16 junctions)
  var rigidsPtr = alloc(16 * 8 * 4, 16);
  for (var r = 0; r < 16; r++) {
    var rb = (rigidsPtr >> 2) + r * 8;
    i32[rb + 0] = (r & 3) * 4; i32[rb + 1] = 16; i32[rb + 2] = ((r >> 2) & 3) * 4;
    i32[rb + 3] = i32[rb + 0] + 6; i32[rb + 4] = 28; i32[rb + 5] = i32[rb + 2] + 6;
    i32[rb + 6] = 20; i32[rb + 7] = r % 3;
  }
  var juncPtr = alloc(16 * 4 * 4, 16);
  for (var j = 0; j < 16; j++) {
    var jb = (juncPtr >> 2) + j * 4;
    i32[jb + 0] = (j & 3) * 4; i32[jb + 1] = 22; i32[jb + 2] = ((j >> 2) & 3) * 4; i32[jb + 3] = 2;
  }
  var beardKernelPtr = alloc(24 * 24 * 24 * 4, 16);
  for (var k = 0; k < 24 * 24 * 24; k++) { f32[(beardKernelPtr >> 2) + k] = (k & 63) * 0.01; }
  var beardOutPtr = alloc(16 * 64 * 16 * 8, 16);

  // 4. Biome fiddle batch (16384)
  var bioN = 16384;
  var bioInPtr = alloc(bioN * 3 * 4, 16);
  var bioOutPtr = alloc(bioN * 3 * 4, 16);
  for (var b = 0; b < bioN; b++) {
    i32[(bioInPtr >> 2) + b * 3 + 0] = (b & 63) - 32;
    i32[(bioInPtr >> 2) + b * 3 + 1] = ((b >> 6) & 63) - 16;
    i32[(bioInPtr >> 2) + b * 3 + 2] = ((b >> 12) & 15) * 4;
  }

  // 5. Frustum + fog AABB cull (4096)
  var cullN = 4096;
  var planesPtr = alloc(24 * 4, 16);
  var planes = [
    1,0,0,128, -1,0,0,128, 0,1,0,128, 0,-1,0,128, 0,0,1,128, 0,0,-1,256
  ];
  for (var pi = 0; pi < 24; pi++) { f32[(planesPtr >> 2) + pi] = planes[pi]; }
  var minXPtr = alloc(cullN * 4, 16), minYPtr = alloc(cullN * 4, 16), minZPtr = alloc(cullN * 4, 16);
  var maxXPtr = alloc(cullN * 4, 16), maxYPtr = alloc(cullN * 4, 16), maxZPtr = alloc(cullN * 4, 16);
  var visOutPtr = alloc(cullN, 16);
  for (var ci = 0; ci < cullN; ci++) {
    var gx = ((ci & 15) - 8) * 16.0, gy = (((ci >> 4) & 15) - 8) * 16.0, gz = (((ci >> 8) & 15) - 8) * 16.0;
    f32[(minXPtr >> 2) + ci] = gx; f32[(minYPtr >> 2) + ci] = gy; f32[(minZPtr >> 2) + ci] = gz;
    f32[(maxXPtr >> 2) + ci] = gx + 16.0; f32[(maxYPtr >> 2) + ci] = gy + 16.0; f32[(maxZPtr >> 2) + ci] = gz + 16.0;
  }

  // 6. Translucent quad sort (4096 quads = 16384 verts * 28B)
  var quadN = 4096;
  var vertsPtr = alloc(quadN * 112, 16);
  for (var qi = 0; qi < quadN; qi++) {
    var vx = (randF() - 0.5) * 64.0, vy = (randF() - 0.5) * 64.0, vz = (randF() - 0.5) * 64.0;
    var vb = (vertsPtr >> 2) + qi * 28;
    for (var vi = 0; vi < 4; vi++) {
      f32[vb + vi * 7 + 0] = vx + (vi & 1);
      f32[vb + vi * 7 + 1] = vy + ((vi >> 1) & 1);
      f32[vb + vi * 7 + 2] = vz;
    }
  }
  var sDistPtr = alloc(quadN * 4, 16);
  var sOrdPtr = alloc(quadN * 4, 16);
  var sIdxPtr = alloc(quadN * 6 * 4, 16);

  // 7. Mat4 mul batch (4096)
  var matN = 4096;
  var matAPtr = alloc(matN * 64, 16), matBPtr = alloc(matN * 64, 16), matOutPtr = alloc(matN * 64, 16);
  for (var mi = 0; mi < matN * 16; mi++) {
    f32[(matAPtr >> 2) + mi] = randF();
    f32[(matBPtr >> 2) + mi] = randF();
  }

  // 8. XXHash32 + LZ4 (64 KiB structured chunk-like data)
  var lzLen = 65536;
  var lzSrcPtr = alloc(lzLen, 16);
  var lzDstPtr = alloc(lzLen + 4096, 16);
  var lzDecPtr = alloc(lzLen, 16);
  var lzHashPtr = alloc(16384, 16);
  for (var li = 0; li < lzLen; li++) {
    u8[lzSrcPtr + li] = ((li & 63) < 48) ? ((li >> 4) & 7) : ((li * 31) & 255);
  }
  var lzCompLen = ex.wasm_lz4_compress_block(lzSrcPtr, lzLen, lzDstPtr, lzLen + 4096, lzHashPtr) | 0;

  function bench(name, unit, warmup, iters, fn) {
    for (var w = 0; w < warmup; w++) { fn(); }
    var samples = [];
    for (var r = 0; r < runs; r++) {
      var t0 = performance.now();
      for (var k = 0; k < iters; k++) { fn(); }
      var dtMs = (performance.now() - t0) / iters;
      samples.push(unit === "us" ? dtMs * 1000.0 : dtMs);
    }
    return { name: name, unit: unit, samples: samples };
  }

  var results = {};
  var list = [
    bench("simd_improved_noise_batch_16x384x16", "ms", 2, 10, function () {
      ex.simd_improved_noise_batch(permPtr, 12.3, 45.6, 78.9, 0, -64, 0, 1, 1, 1, 16, 384, 16, 0.0125, 1.0, outNoiseF64, 0);
    }),
    bench("simd_aquifer_voronoi_batch_32k_12c", "ms", 2, 8, function () {
      ex.simd_aquifer_voronoi_batch(cellXyzPtr, 12, queryXyzPtr, aqN, outBestIdx4, outBestDist4);
    }),
    bench("simd_beardifier_volume_16x64x16", "ms", 2, 15, function () {
      ex.simd_beardifier_volume(rigidsPtr, 16, juncPtr, 16, beardKernelPtr, 0, 0, 0, 16, 64, 16, beardOutPtr);
    }),
    bench("simd_biome_fiddle_batch_16k", "ms", 2, 12, function () {
      ex.simd_biome_fiddle_batch(0x123456789ABCDEFn, bioInPtr, bioN, bioOutPtr);
    }),
    bench("simd_cull_aabb_frustum_fog_4k", "us", 4, 80, function () {
      ex.simd_cull_aabb_frustum_fog(planesPtr, 0, 0, 0, 200*200, 180*180, minXPtr, minYPtr, minZPtr, maxXPtr, maxYPtr, maxZPtr, cullN, visOutPtr);
    }),
    bench("simd_sort_translucent_quads_4k", "ms", 3, 25, function () {
      ex.simd_sort_translucent_quads(vertsPtr, quadN, 1.5, 2.5, 3.5, sDistPtr, sOrdPtr, sIdxPtr);
    }),
    bench("simd_mat4_mul_batch_4k", "us", 4, 80, function () {
      ex.simd_mat4_mul_batch(matAPtr, matBPtr, matOutPtr, matN);
    }),
    bench("simd_perlin_add_to_volume_5x49x5", "us", 5, 150, function () {
      ex.simd_perlin_add_to_volume(permPtr, 12.3, 45.6, 78.9, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.01, 0.02, 1.0, outPerlinF32, 0);
    }),
    bench("simd_perlin_add_to_volume_16x384x16", "ms", 2, 12, function () {
      ex.simd_perlin_add_to_volume(permPtr, 12.3, 45.6, 78.9, 0, -64, 0, 1, 1, 1, 16, 384, 16, 0.01, 0.02, 1.0, outPerlinF32, 0);
    }),
    bench("simd_smeared_perlin_5x49x5", "us", 5, 120, function () {
      ex.simd_smeared_perlin_add_to_volume(permPtr, 12.3, 45.6, 78.9, 0.25, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.01, 0.02, 1.0, outPerlinF32, 0);
    }),
    bench("simd_perlin_shifted_xz_5x49x5", "us", 5, 150, function () {
      ex.simd_perlin_shifted_xz_volume(permPtr, 12.3, 45.6, 78.9, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.01, 0.02, 1.0, outPerlinF32, 0);
    }),
    bench("wasm_xxhash32_64k", "us", 5, 150, function () {
      ex.wasm_xxhash32(lzSrcPtr, lzLen, 0x9747B28C);
    }),
    bench("wasm_lz4_compress_64k", "us", 5, 80, function () {
      ex.wasm_lz4_compress_block(lzSrcPtr, lzLen, lzDstPtr, lzLen + 4096, lzHashPtr);
    }),
    bench("wasm_lz4_decompress_64k", "us", 5, 150, function () {
      ex.wasm_lz4_decompress_block(lzDstPtr, lzCompLen, lzDecPtr, lzLen);
    })
  ];
  if (typeof ex.simd_sort_centroids === "function") {
    var centPtr = alloc(quadN * 12, 16);
    for (var qci = 0; qci < quadN; qci++) {
      var cb = (centPtr >> 2) + qci * 3;
      var vb0 = (vertsPtr >> 2) + qci * 28;
      f32[cb + 0] = 0.5 * (f32[vb0 + 0] + f32[vb0 + 14]);
      f32[cb + 1] = 0.5 * (f32[vb0 + 1] + f32[vb0 + 15]);
      f32[cb + 2] = 0.5 * (f32[vb0 + 2] + f32[vb0 + 16]);
    }
    list.push(bench("simd_sort_centroids_4k_u32", "ms", 3, 25, function () {
      ex.simd_sort_centroids(centPtr, quadN, 1.5, 2.5, 3.5, sDistPtr, sOrdPtr, sIdxPtr, 0);
    }));
    list.push(bench("simd_sort_centroids_4k_u16", "ms", 3, 25, function () {
      ex.simd_sort_centroids(centPtr, quadN, 1.5, 2.5, 3.5, sDistPtr, sOrdPtr, sIdxPtr, 1);
    }));
  }
  for (var x = 0; x < list.length; x++) {
    results[list[x].name] = list[x];
  }
  return { available: true, wasmBytes: api.wasmBytes, lzCompLen: lzCompLen, kernels: results };
}
"""


# ---------------------------------------------------------------------------
# Node.js V8 Benchmark Runner
# ---------------------------------------------------------------------------


def run_node_benchmarks(inflate_fixtures: dict, runs: int) -> dict:
    tinf_js = extract_web_inflate_tinf_js()
    simd_js = (WASM_GC_DIR / "minecraft-web-simd-kernels.js").read_text(encoding="utf-8")
    script = f"""
const {{ performance }} = require('perf_hooks');
globalThis.performance = performance;
{simd_js}
{SIMD_BENCH_JS}
{tinf_js}

function b64ToU8(b64) {{
  return new Uint8Array(Buffer.from(b64, 'base64'));
}}

const inflateFixtures = {json.dumps(inflate_fixtures)};
function runInflateBench(runs) {{
  const out = {{}};
  for (const [name, fx] of Object.entries(inflateFixtures)) {{
    const src = b64ToU8(fx.z_b64);
    const mode = fx.mode === 'raw' ? 2 : (fx.mode === 'gzip' ? 1 : 0);
    // Warmup
    for (let w = 0; w < 5; w++) {{
      webInflateTinf(src, 0, src.length, mode, fx.raw_len + 1024);
    }}
    const samples = [];
    let outLen = 0;
    for (let r = 0; r < runs; r++) {{
      const iters = 20;
      const t0 = performance.now();
      for (let k = 0; k < iters; k++) {{
        const dec = webInflateTinf(src, 0, src.length, mode, fx.raw_len + 1024);
        outLen = dec ? dec.length : -1;
      }}
      samples.push(((performance.now() - t0) / iters) * 1000.0);
    }}
    out[name] = {{ unit: 'us', raw_len: fx.raw_len, decoded_len: outLen, samples }};
  }}
  return out;
}}

const simd = runSimdKernelBench({runs});
const inflate = runInflateBench({runs});
console.log(JSON.stringify({{ simd, inflate }}));
"""
    with tempfile.NamedTemporaryFile("w", suffix=".cjs", delete=False, encoding="utf-8") as tf:
        tf.write(script)
        script_path = tf.name
    try:
        out = subprocess.check_output(["node", script_path], text=True, timeout=180)
        raw = json.loads(out.strip().splitlines()[-1])
        # Summarize samples
        if raw["simd"].get("available"):
            for k, v in raw["simd"]["kernels"].items():
                raw["simd"]["kernels"][k] = {
                    "unit": v["unit"],
                    **summarize_samples(v["samples"]),
                }
        for k, v in raw["inflate"].items():
            raw["inflate"][k] = {
                "unit": v["unit"],
                "raw_len": v["raw_len"],
                "decoded_len": v["decoded_len"],
                **summarize_samples(v["samples"]),
            }
        return raw
    finally:
        try:
            os.unlink(script_path)
        except OSError:
            pass


# ---------------------------------------------------------------------------
# Headless Chromium Subsystem Benchmarks (Real Workers, IDB, V8, Memory)
# ---------------------------------------------------------------------------


def make_kernel_harness_html(mesh_fixtures: dict, inflate_fixtures: dict, runs: int) -> str:
    tinf_js = extract_web_inflate_tinf_js()
    return f"""<!doctype html>
<html>
<head><meta charset="utf-8"><title>NEON Kernel & Browser Subsystem Benchmark</title></head>
<body>
<canvas id="c" width="64" height="64"></canvas>
<script src="/wasm-gc/minecraft-web-simd-kernels.js"></script>
<script src="/scripts/minecraft_blobstore.js"></script>
<script>
{SIMD_BENCH_JS}
{tinf_js}

function b64ToAb(b64) {{
  var bin = atob(b64);
  var u8 = new Uint8Array(bin.length);
  for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
  return u8.buffer;
}}

function probeGpu() {{
  var glInfo = {{ renderer: "unavailable", vendor: "unavailable" }};
  try {{
    var gl = document.getElementById("c").getContext("webgl2");
    if (gl) {{
      var ext = gl.getExtension("WEBGL_debug_renderer_info");
      glInfo.vendor = ext ? gl.getParameter(ext.UNMASKED_VENDOR_WEBGL) : gl.getParameter(gl.VENDOR);
      glInfo.renderer = ext ? gl.getParameter(ext.UNMASKED_RENDERER_WEBGL) : gl.getParameter(gl.RENDERER);
    }}
  }} catch (e) {{ glInfo.error = String(e); }}
  return glInfo;
}}

async function probeWebGpu() {{
  if (!navigator.gpu) return {{ available: false }};
  try {{
    var ad = await navigator.gpu.requestAdapter();
    if (!ad) return {{ available: false, reason: "no adapter" }};
    return {{
      available: true,
      isFallbackAdapter: !!ad.isFallbackAdapter,
      info: ad.info ? {{ vendor: ad.info.vendor, architecture: ad.info.architecture, device: ad.info.device, description: ad.info.description }} : {{}}
    }};
  }} catch (e) {{
    return {{ available: false, error: String(e) }};
  }}
}}

function heapMb() {{
  if (performance && performance.memory) {{
    return {{
      usedMb: Math.round(performance.memory.usedJSHeapSize / 104857.6) / 10,
      totalMb: Math.round(performance.memory.totalJSHeapSize / 104857.6) / 10
    }};
  }}
  return null;
}}

async function runMeshWorkerBench(fixtures, runs) {{
  var w = new Worker("/wasm-gc/minecraft-web-mesh-worker.js");
  var readyMsg = await new Promise(function (resolve, reject) {{
    w.onmessage = function (e) {{ if (e.data && e.data.ready) resolve(e.data); }};
    w.onerror = function (e) {{ reject(new Error(e.message || "worker error")); }};
  }});

  function sendJob(ab) {{
    return new Promise(function (resolve, reject) {{
      var t0 = performance.now();
      w.onmessage = function (e) {{
        var d = e.data;
        if (d && d.buf instanceof ArrayBuffer) {{
          var rttUs = (performance.now() - t0) * 1000.0;
          var hdr = new Int32Array(d.buf, 0, 16);
          resolve({{
            declined: hdr[3] | 0,
            solidBytes: hdr[6] | 0,
            cutoutBytes: hdr[7] | 0,
            translBytes: hdr[8] | 0,
            kernelUs: hdr[11] | 0,
            rttUs: rttUs
          }});
        }}
      }};
      w.onerror = function (e) {{ reject(new Error(e.message || "job error")); }};
      w.postMessage({{ buf: ab, len: ab.byteLength }}, [ab]);
    }});
  }}

  var resetAb = b64ToAb(fixtures.reset_b64);
  var disposeAb = b64ToAb(fixtures.dispose_b64);
  var defsAb = b64ToAb(fixtures.defs_b64);
  var tagsAb = b64ToAb(fixtures.tags_b64);
  var emptyAb = b64ToAb(fixtures.jobs.empty_air);

  // Measure cold wasm_init via dispose -> reset -> defs -> tiny job round-trip
  var initSamplesMs = [];
  for (var ir = 0; ir < runs; ir++) {{
    var disp = disposeAb.slice(0);
    w.postMessage(disp, [disp]);
    var tInit0 = performance.now();
    var rst = resetAb.slice(0);
    var dfs = defsAb.slice(0);
    var tgs = tagsAb.slice(0);
    w.postMessage(rst, [rst]);
    w.postMessage(dfs, [dfs]);
    w.postMessage(tgs, [tgs]);
    await sendJob(emptyAb.slice(0));
    initSamplesMs.push(performance.now() - tInit0);
  }}

  // Now run each section workload (reset + defs + tags already loaded)
  var workloads = {{}};
  var names = Object.keys(fixtures.jobs);
  for (var ni = 0; ni < names.length; ni++) {{
    var name = names[ni];
    var srcAb = b64ToAb(fixtures.jobs[name]);
    // Warmup
    for (var wu = 0; wu < 4; wu++) {{ await sendJob(srcAb.slice(0)); }}
    var kSamples = [], rttSamples = [];
    var lastMeta = null;
    for (var r = 0; r < runs; r++) {{
      var iters = 15;
      var kSum = 0, rttSum = 0;
      for (var k = 0; k < iters; k++) {{
        var res = await sendJob(srcAb.slice(0));
        kSum += res.kernelUs;
        rttSum += res.rttUs;
        lastMeta = res;
      }}
      kSamples.push(kSum / iters);
      rttSamples.push(rttSum / iters);
    }}
    if (lastMeta.declined !== 0) {{
      throw new Error("Mesh workload '" + name + "' declined with code " + lastMeta.declined);
    }}
    workloads[name] = {{
      declined: lastMeta.declined,
      quads: ((lastMeta.solidBytes + lastMeta.cutoutBytes + lastMeta.translBytes) / 112) | 0,
      kernel_us_samples: kSamples,
      rtt_us_samples: rttSamples
    }};
  }}

  // Dispose check
  var dispEnd = disposeAb.slice(0);
  w.postMessage(dispEnd, [dispEnd]);
  await new Promise(function (r) {{ setTimeout(r, 30); }});
  w.terminate();
  return {{
    wasmEnabled: !!readyMsg.wasm,
    caps: readyMsg.caps | 0,
    cold_init_ms_samples: initSamplesMs,
    workloads: workloads
  }};
}}

async function runBlobstoreBench(runs) {{
  var dbName = "neon-bench-idb-" + Date.now();
  var hintKey = "neon.bench.hints." + Date.now();
  // Create 6 realistic shards totaling ~23.6 MB
  var shards = [
    ["v1:wasm", new Uint8Array(12 * 1024 * 1024)],
    ["v1:assets", new Uint8Array(8 * 1024 * 1024)],
    ["v1:index", new Uint8Array(2 * 1024 * 1024)],
    ["v1:baked", new Uint8Array(1 * 1024 * 1024)],
    ["v1:sounds", new Uint8Array(512 * 1024)],
    ["v1:meta", new Uint8Array(128 * 1024)]
  ];
  for (var si = 0; si < shards.length; si++) {{
    var arr = shards[si][1];
    for (var k = 0; k < arr.length; k += 4096) arr[k] = (si * 37 + k) & 255;
  }}
  var keys = shards.map(function (x) {{ return x[0]; }});

  var coldWriteSamples = [], warmReadSamples = [], smallWriteSamples = [], pruneSamples = [];
  var probeStore = window.__minecraftIdbBackendMulti(indexedDB, dbName + "-probe", "blobs");
  var hasPutMany = typeof probeStore.putMany === "function";
  try {{ indexedDB.deleteDatabase(dbName + "-probe"); }} catch (e) {{}}

  for (var r = 0; r < runs; r++) {{
    var store = window.__minecraftIdbBackendMulti(indexedDB, dbName + "-" + r, "blobs");
    store._hintKey = hintKey + "-" + r;
    var tW0 = performance.now();
    if (typeof store.putMany === "function") {{
      await store.putMany(shards);
    }} else {{
      for (var i = 0; i < shards.length; i++) {{
        await store.put(shards[i][0], shards[i][1]);
      }}
    }}
    coldWriteSamples.push(performance.now() - tW0);

    var tR0 = performance.now();
    var got = await Promise.all(keys.map(function (k) {{ return store.get(k); }}));
    warmReadSamples.push(performance.now() - tR0);
    if (!got || !got[0] || got[0].byteLength !== shards[0][1].byteLength) {{
      throw new Error("Blobstore readback mismatch");
    }}

    // 12 small shard writes + hints (simulates post-boot cache writes / stale shards)
    var defStore = window.__minecraftIdbBackendMulti(indexedDB, dbName + "-small-" + r, "blobs");
    defStore._hintKey = hintKey + "-s-" + r;
    var smallEntries = [];
    for (var d = 0; d < 12; d++) {{
      smallEntries.push(["shard:" + d, new Uint8Array(64 * 1024)]);
    }}
    var tD0 = performance.now();
    if (typeof defStore.putMany === "function") {{
      await defStore.putMany(smallEntries);
      for (var dh = 0; dh < smallEntries.length; dh++) {{ window.__minecraftAddCacheHint(defStore, smallEntries[dh][0]); }}
    }} else {{
      for (var dj = 0; dj < smallEntries.length; dj++) {{
        await defStore.put(smallEntries[dj][0], smallEntries[dj][1]);
        window.__minecraftAddCacheHint(defStore, smallEntries[dj][0]);
      }}
    }}
    smallWriteSamples.push(performance.now() - tD0);

    // Prune 11 stale keys (keeping only shard:0)
    var tP0 = performance.now();
    await window.__minecraftPruneStore(defStore, ["shard:0"]);
    pruneSamples.push(performance.now() - tP0);

    try {{ localStorage.removeItem(hintKey + "-" + r); }} catch (e) {{}}
    try {{ localStorage.removeItem(hintKey + "-s-" + r); }} catch (e) {{}}
    try {{ indexedDB.deleteDatabase(dbName + "-" + r); }} catch (e) {{}}
    try {{ indexedDB.deleteDatabase(dbName + "-small-" + r); }} catch (e) {{}}
  }}
  return {{
    total_mb: 23.6,
    has_putMany: hasPutMany,
    cold_write_ms_samples: coldWriteSamples,
    warm_read_ms_samples: warmReadSamples,
    deferred_flush_ms_samples: smallWriteSamples,
    prune_ms_samples: pruneSamples
  }};
}}

function runInflateBench(fixtures, runs) {{
  var out = {{}};
  var names = Object.keys(fixtures);
  var simdApi = globalThis.__mcWebSimd;
  var hasWasmInflate = !!(simdApi && simdApi.exports && typeof simdApi.exports.wasm_inflate === "function");
  for (var ni = 0; ni < names.length; ni++) {{
    var name = names[ni];
    var fx = fixtures[name];
    var src = new Uint8Array(b64ToAb(fx.z_b64));
    var mode = fx.mode === "raw" ? 2 : (fx.mode === "gzip" ? 1 : 0);
    for (var w = 0; w < 4; w++) webInflateTinf(src, 0, src.length, mode, fx.raw_len + 1024);
    var samples = [];
    var decLen = 0;
    for (var r = 0; r < runs; r++) {{
      var iters = 15;
      var t0 = performance.now();
      for (var k = 0; k < iters; k++) {{
        var dec = webInflateTinf(src, 0, src.length, mode, fx.raw_len + 1024);
        decLen = dec ? dec.length : -1;
      }}
      samples.push(((performance.now() - t0) / iters) * 1000.0);
    }}
    out[name] = {{ raw_len: fx.raw_len, decoded_len: decLen, js_tinf_us_samples: samples, has_wasm_inflate: hasWasmInflate }};
  }}
  return out;
}}

window.__runNeonKernelBench = async function () {{
  var runs = {runs};
  var meshFixtures = {json.dumps(mesh_fixtures)};
  var inflateFixtures = {json.dumps(inflate_fixtures)};
  var gpu = probeGpu();
  var webgpu = await probeWebGpu();
  var memStart = heapMb();
  var simd = runSimdKernelBench(runs);
  var mesh = await runMeshWorkerBench(meshFixtures, runs);
  var blobstore = await runBlobstoreBench(runs);
  var inflate = runInflateBench(inflateFixtures, runs);
  var memEnd = heapMb();
  return {{
    userAgent: navigator.userAgent,
    hardwareConcurrency: navigator.hardwareConcurrency,
    deviceMemory: navigator.deviceMemory || null,
    webgl2: gpu,
    webgpu: webgpu,
    heapStart: memStart,
    heapEnd: memEnd,
    simd: simd,
    mesh: mesh,
    blobstore: blobstore,
    inflate: inflate
  }};
}};
</script>
</body>
</html>
"""


def run_chromium_kernel_benchmarks(mesh_fixtures: dict, inflate_fixtures: dict, runs: int) -> dict:
    from playwright.sync_api import sync_playwright

    html = make_kernel_harness_html(mesh_fixtures, inflate_fixtures, runs)
    port = find_free_port()

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            pass

        def do_GET(self):
            path = self.path.split("?", 1)[0]
            if path == "/bench.html":
                data = html.encode("utf-8")
                ctype = "text/html; charset=utf-8"
            elif path.startswith("/wasm-gc/"):
                fp = WASM_GC_DIR / path[len("/wasm-gc/"):]
                if not fp.is_file():
                    self.send_error(404)
                    return
                data = fp.read_bytes()
                ctype = "application/javascript; charset=utf-8"
            elif path.startswith("/scripts/"):
                fp = ROOT / "scripts" / path[len("/scripts/"):]
                if not fp.is_file():
                    self.send_error(404)
                    return
                data = fp.read_bytes()
                ctype = "application/javascript; charset=utf-8"
            else:
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), Handler)
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()

    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(
                headless=True,
                channel=os.environ.get("WEBCRAFT_BENCH_CHANNEL"),
                args=[
                    "--enable-precise-memory-info",
                    "--no-sandbox",
                    "--disable-dev-shm-usage",
                    "--mute-audio",
                ],
            )
            ctx = browser.new_context()
            page = ctx.new_page()
            page_errors: list[str] = []
            page.on("pageerror", lambda e: page_errors.append(str(e)))
            page.goto(f"http://127.0.0.1:{port}/bench.html", wait_until="load", timeout=60000)
            raw = page.evaluate("() => window.__runNeonKernelBench()")
            browser.close()
    finally:
        server.shutdown()
        server.server_close()

    # Post-process sample arrays into summaries
    raw["page_errors"] = page_errors
    raw["renderer_class"] = renderer_class(
        raw.get("webgl2", {}).get("renderer", ""), raw.get("webgpu")
    )
    if raw["simd"].get("available"):
        for k, v in raw["simd"]["kernels"].items():
            raw["simd"]["kernels"][k] = {"unit": v["unit"], **summarize_samples(v["samples"])}
    raw["mesh"]["cold_init_ms"] = summarize_samples(raw["mesh"].pop("cold_init_ms_samples"))
    for k, v in raw["mesh"]["workloads"].items():
        v["kernel_us"] = summarize_samples(v.pop("kernel_us_samples"))
        v["rtt_us"] = summarize_samples(v.pop("rtt_us_samples"))
    bs = raw["blobstore"]
    bs["cold_write_ms"] = summarize_samples(bs.pop("cold_write_ms_samples"))
    bs["warm_read_ms"] = summarize_samples(bs.pop("warm_read_ms_samples"))
    bs["deferred_flush_ms"] = summarize_samples(bs.pop("deferred_flush_ms_samples"))
    bs["prune_ms"] = summarize_samples(bs.pop("prune_ms_samples"))
    for k, v in raw["inflate"].items():
        v["js_tinf_us"] = summarize_samples(v.pop("js_tinf_us_samples"))
    return raw


# ---------------------------------------------------------------------------
# Full-App Live End-to-End Browser Benchmark (--mode app)
# ---------------------------------------------------------------------------


def run_app_benchmark(args: argparse.Namespace) -> dict:
    from playwright.sync_api import sync_playwright

    server_proc = None
    base_url = args.url
    if not base_url:
        if args.offline:
            base_url = Path(args.offline).resolve().as_uri()
        else:
            site_dir = Path(args.site).resolve()
            if not (site_dir / "index.html").is_file():
                raise SystemExit(f"site directory {site_dir} does not contain index.html; build site first or pass --url/--offline")
            port = find_free_port()
            server_proc = subprocess.Popen(
                [sys.executable, str(ROOT / "scripts" / "serve_minecraft_web.py"), "--web", str(site_dir), "--port", str(port)],
                cwd=ROOT,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            base_url = f"http://127.0.0.1:{port}/"
            for _ in range(50):
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                        break
                except OSError:
                    time.sleep(0.1)
            else:
                server_proc.terminate()
                try:
                    server_proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    server_proc.kill()
                raise RuntimeError(f"benchmark server did not start on port {port}")

    q_parts = ["frameprobe"]
    if args.backend == "webgl":
        q_parts.append("webgl")
    elif args.backend == "webgpu":
        q_parts.append("webgpu")
    if args.nomods:
        q_parts.append("nomods=1")
    sep = "&" if "?" in base_url else "?"
    target_url = base_url + sep + "&".join(q_parts)

    ss_dir = Path(args.screenshots_dir) if args.screenshots_dir else None
    if ss_dir:
        ss_dir.mkdir(parents=True, exist_ok=True)

    results = {
        "mode": "app",
        "url": target_url,
        "backend_requested": args.backend,
        "seed": args.seed,
        "render_distance": args.render_distance,
        "simulation_distance": args.simulation_distance,
        "runs": [],
    }

    status_re = re.compile(
        r"\[26\.3-web\] frame (\d+) screen=(\S+) overlay=(\S+) level=(true|false) player=(true|false) conn=(true|false) srvReady=(true|false)"
    )

    def read_heap_mb(page):
        return page.evaluate("() => performance.memory ? Math.round(performance.memory.usedJSHeapSize / 104857.6) / 10 : null")

    def read_mem_probe(page):
        return page.evaluate("() => (typeof window.__minecraftMem === 'function') ? JSON.parse(window.__minecraftMem()) : null")

    def read_churn_probe(page):
        return page.evaluate("() => (typeof window.__minecraftChurn === 'function') ? window.__minecraftChurn() : null")

    def read_server_worker_telemetry(page, hash_radius: int = 2):
        out = {"stats": None, "chunk_hashes": None, "worker_count": len(page.workers)}
        for w in page.workers:
            try:
                has_stats = w.evaluate("() => typeof self.__minecraftServerStats === 'function'")
                if has_stats:
                    out["stats"] = w.evaluate("() => self.__minecraftServerStats()")
                    if hash_radius >= 0:
                        out["chunk_hashes"] = w.evaluate(f"() => typeof self.__minecraftServerHash === 'function' ? self.__minecraftServerHash({hash_radius}) : null")
                    break
            except Exception:
                continue
        return out

    try:
        with sync_playwright() as p:
            for run_idx in range(args.runs):
                profile_dir = tempfile.mkdtemp(prefix="neon-app-bench-")
                run_rec: dict = {"run": run_idx + 1}
                ctx = None
                try:
                    for phase in ("cold", "warm"):
                        ctx = p.chromium.launch_persistent_context(
                            profile_dir,
                            headless=True,
                            channel=os.environ.get("WEBCRAFT_BENCH_CHANNEL"),
                            viewport={"width": 854, "height": 480},
                            args=[
                                "--enable-precise-memory-info",
                                "--no-sandbox",
                                "--disable-dev-shm-usage",
                                "--mute-audio",
                            ],
                        )
                        page = ctx.pages[0] if ctx.pages else ctx.new_page()
                        logs: list[str] = []
                        worlds_ready = False
                        page_errors: list[str] = []
                        t_nav = time.perf_counter()
                        t_constructed = None
                        t_server_reg = None
                        t_title = None
                        gl_identity = None
                        web_state = {
                            "frame": 0,
                            "screen": "",
                            "overlay": "",
                            "level": False,
                            "player": False,
                            "conn": False,
                            "srvReady": False,
                        }

                        def on_console(msg):
                            nonlocal t_constructed, t_server_reg, t_title, gl_identity, worlds_ready
                            txt = msg.text
                            if re.search(r"worker reports \d+ worlds", txt):
                                worlds_ready = True
                            logs.append(txt)
                            now_ms = (time.perf_counter() - t_nav) * 1000.0
                            if ("[26.3-web] GL " in txt or "renderer=" in txt) and gl_identity is None:
                                gl_identity = txt
                            if "Minecraft constructed in" in txt and t_constructed is None:
                                t_constructed = now_ms
                            if "[26.3-server] registries bootstrapped in" in txt and t_server_reg is None:
                                t_server_reg = now_ms
                            m = status_re.search(txt)
                            if m:
                                web_state["frame"] = int(m.group(1))
                                web_state["screen"] = m.group(2)
                                web_state["overlay"] = m.group(3)
                                web_state["level"] = m.group(4) == "true"
                                web_state["player"] = m.group(5) == "true"
                                web_state["conn"] = m.group(6) == "true"
                                web_state["srvReady"] = m.group(7) == "true"
                                if web_state["screen"] == "TitleScreen" and web_state["overlay"] == "-" and t_title is None:
                                    t_title = now_ms

                        page.on("console", on_console)
                        page.on("pageerror", lambda e: page_errors.append(str(e)))
                        page.add_init_script("""
                        (() => {
                          if (typeof Element !== 'undefined' && Element.prototype) {
                            Element.prototype.requestPointerLock = function () { return Promise.resolve(); };
                          }
                          window.__neonFrames = [];
                          window.__neonFrameRecording = false;
                          let lastT = 0;
                          function tick(ts) {
                            if (window.__neonFrameRecording) {
                              if (lastT > 0) window.__neonFrames.push(ts - lastT);
                              lastT = ts;
                            } else {
                              lastT = 0;
                            }
                            requestAnimationFrame(tick);
                          }
                          requestAnimationFrame(tick);
                        })();
                        """)

                        def wait_for_state(pred, timeout_s: float) -> bool:
                            end = time.perf_counter() + timeout_s
                            while time.perf_counter() < end:
                                if pred(web_state):
                                    return True
                                page.wait_for_timeout(100)
                            return pred(web_state)

                        page.goto(target_url, wait_until="domcontentloaded", timeout=120000)

                        # Wait for interactive TitleScreen
                        title_ok = wait_for_state(lambda s: s["screen"] == "TitleScreen" and s["overlay"] == "-", args.startup_timeout)
                        if title_ok and t_title is None:
                            t_title = (time.perf_counter() - t_nav) * 1000.0

                        # Also probe WebGL2 renderer string directly if console line didn't capture it
                        if gl_identity is None:
                            try:
                                gl_identity = page.evaluate("""() => {
                                  var c = document.createElement('canvas');
                                  var gl = c.getContext('webgl2');
                                  if (!gl) return 'unavailable';
                                  var ext = gl.getExtension('WEBGL_debug_renderer_info');
                                  return ext ? String(gl.getParameter(ext.UNMASKED_RENDERER_WEBGL)) : String(gl.getParameter(gl.RENDERER));
                                }""")
                            except Exception:
                                gl_identity = "unknown"

                        # Let deferred post-title IDB cache writes settle briefly on cold run so warm run truly hits IDB
                        if phase == "cold" and title_ok:
                            page.wait_for_timeout(3500)

                        heap_at_title = read_heap_mb(page)
                        mem_at_title = read_mem_probe(page)
                        if ss_dir and title_ok:
                            page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_{phase}_title.png"))

                        phase_rec: dict = {
                            "time_to_constructed_ms": round(t_constructed, 1) if t_constructed else None,
                            "time_to_server_reg_ms": round(t_server_reg, 1) if t_server_reg else None,
                            "time_to_title_ms": round(t_title, 1) if t_title else None,
                            "heap_at_title_mb": heap_at_title,
                            "mem_at_title": mem_at_title,
                            "gl_identity": gl_identity,
                            "renderer_class": renderer_class(gl_identity),
                            "page_errors": list(page_errors),
                            "final_state_at_title": dict(web_state),
                        }

                        # On warm run with --enter-world: create fixed-seed world, lock settings, measure gameplay + rejoin
                        if phase == "warm" and title_ok and args.enter_world:
                            # Lock deterministic settings before world creation
                            page.evaluate(f"""() => {{
                              if (typeof window.__minecraftTune === 'function') {{
                                window.__minecraftTune('guiScale', 2);
                                window.__minecraftTune('renderDistance', {args.render_distance});
                                window.__minecraftTune('simulationDistance', {args.simulation_distance});
                                window.__minecraftTune('enableVsync', 0);
                                window.__minecraftTune('framerateLimit', 260);
                              }}
                              if (typeof window.__minecraftPerfActivity === 'function') window.__minecraftPerfActivity();
                            }}""")
                            page.wait_for_timeout(300)

                            # Enter the picker after the list arrives so the create button starts enabled.
                            if not wait_for_state(lambda s: worlds_ready, args.startup_timeout):
                                raise TimeoutError("No world list before Create New World")
                            page.mouse.click(427, 236)
                            got_create_or_select = wait_for_state(
                                lambda s: s["screen"] in ("CreateWorldScreen", "SelectWorldScreen") and s["overlay"] == "-",
                                30.0,
                            )
                            if got_create_or_select and web_state["screen"] == "SelectWorldScreen":
                                page.mouse.click(585, 396)
                                wait_for_state(lambda s: s["screen"] == "CreateWorldScreen" and s["overlay"] == "-", 30.0)

                            if web_state["screen"] == "CreateWorldScreen":
                                page.wait_for_timeout(300)
                                # Click World tab (middle of 3 tabs: x=427, y=24)
                                page.mouse.click(427, 24)
                                page.wait_for_timeout(300)
                                # Click Seed EditBox (x=427, y=184) and enter fixed seed
                                page.mouse.click(427, 184)
                                page.wait_for_timeout(150)
                                page.keyboard.type(str(args.seed))
                                page.wait_for_timeout(200)
                                if ss_dir:
                                    page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_create_world.png"))
                                # Click Create New World (footer left button: x=269, y=447)
                                t_world_click = time.perf_counter()
                                page.mouse.click(269, 447)
                            else:
                                t_world_click = time.perf_counter()

                            in_world = wait_for_state(
                                lambda s: s["screen"] == "-" and s["overlay"] == "-" and s["level"] and s["player"] and s["conn"],
                                args.world_timeout,
                            )
                            t_in_world = (time.perf_counter() - t_world_click) * 1000.0 if in_world else None
                            phase_rec["world_entry_ms"] = round(t_in_world, 1) if t_in_world else None
                            phase_rec["state_after_world_wait"] = dict(web_state)

                            if in_world:
                                # Re-apply locked settings & let initial chunks settle briefly
                                page.evaluate(f"""() => {{
                                  if (typeof window.__minecraftTune === 'function') {{
                                    window.__minecraftTune('renderDistance', {args.render_distance});
                                    window.__minecraftTune('simulationDistance', {args.simulation_distance});
                                    window.__minecraftTune('enableVsync', 0);
                                    window.__minecraftTune('framerateLimit', 260);
                                  }}
                                  if (typeof window.__minecraftPerfActivity === 'function') window.__minecraftPerfActivity();
                                }}""")
                                settle_deadline = time.perf_counter() + 12.0
                                while time.perf_counter() < settle_deadline:
                                    ch = read_churn_probe(page)
                                    if ch and ch.get("condition", {}).get("sectionsSettled"):
                                        break
                                    page.wait_for_timeout(400)

                                if ss_dir:
                                    page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_in_world_start.png"))

                                # Reset frame/mesh counters and run repeatable forward-walk movement path
                                page.evaluate("""() => {
                                  if (typeof window.__minecraftFrameReset === 'function') window.__minecraftFrameReset();
                                  if (typeof window.__minecraftPerfActivity === 'function') window.__minecraftPerfActivity();
                                  if (window.__twitMesh && typeof window.__twitMesh.report === 'function') window.__twitMesh.report(true);
                                  window.__neonFrames = [];
                                  window.__neonFrameRecording = true;
                                }""")
                                page.keyboard.down("KeyW")
                                seg_end = time.perf_counter() + args.play_seconds
                                heap_samples: list[float] = []
                                while time.perf_counter() < seg_end:
                                    h = page.evaluate("""() => {
                                      if (typeof window.__minecraftPerfActivity === 'function') window.__minecraftPerfActivity();
                                      return performance.memory ? performance.memory.usedJSHeapSize / 1048576.0 : null;
                                    }""")
                                    if h is not None:
                                        heap_samples.append(h)
                                    page.wait_for_timeout(500)
                                page.keyboard.up("KeyW")

                                frames = page.evaluate("() => { window.__neonFrameRecording = false; return window.__neonFrames.slice(); }")
                                churn = read_churn_probe(page)
                                mem_in_world = read_mem_probe(page)
                                mesh_rep = page.evaluate("() => window.__twitMesh && window.__twitMesh.report ? window.__twitMesh.report(true) : null")
                                sections_rep = page.evaluate("() => typeof window.__minecraftSections === 'function' ? window.__minecraftSections(3) : null")
                                srv_rep = read_server_worker_telemetry(page, hash_radius=2)

                                if ss_dir:
                                    page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_in_world_end.png"))

                                gp: dict = {
                                    "frame_count": len(frames),
                                    "heap_peak_mb": round(max(heap_samples), 1) if heap_samples else None,
                                    "heap_sustained_mb": round(statistics.median(heap_samples), 1) if heap_samples else None,
                                    "mem_probe": mem_in_world,
                                    "churn_probe": churn,
                                    "mesh_report": mesh_rep,
                                    "sections_r3": sections_rep,
                                    "server_worker": srv_rep,
                                }
                                if frames:
                                    avg_ft = statistics.mean(frames)
                                    top1 = sorted(frames, reverse=True)[:max(1, len(frames) // 100)]
                                    gp.update({
                                        "raf_avg_fps": round(1000.0 / avg_ft, 2) if avg_ft > 0 else 0.0,
                                        "raf_fps_1pct_low": round(1000.0 / statistics.mean(top1), 2),
                                        "raf_frame_ms_p50": round(percentile(frames, 50), 2),
                                        "raf_frame_ms_p95": round(percentile(frames, 95), 2),
                                        "raf_frame_ms_p99": round(percentile(frames, 99), 2),
                                        "raf_long_frames_gt50ms": sum(1 for f in frames if f > 50.0),
                                        "raf_long_frames_gt100ms": sum(1 for f in frames if f > 100.0),
                                    })
                                phase_rec["gameplay"] = gp

                                # Repeated world leave -> rejoin memory-retention cycles
                                rejoin_cycles = []
                                for cyc in range(args.rejoin_cycles):
                                    cyc_rec: dict = {"cycle": cyc + 1}
                                    # Open PauseScreen
                                    page.keyboard.press("Escape")
                                    paused = wait_for_state(lambda s: s["screen"] == "PauseScreen", 10.0)
                                    if not paused:
                                        cyc_rec["error"] = f"did not reach PauseScreen (state={web_state})"
                                        rejoin_cycles.append(cyc_rec)
                                        break
                                    page.wait_for_timeout(250)
                                    if ss_dir and cyc == 0:
                                        page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_pause.png"))
                                    # Click Save and Quit to Title (427, 348)
                                    t_leave0 = time.perf_counter()
                                    page.mouse.click(427, 348)
                                    back_title = wait_for_state(
                                        lambda s: s["screen"] == "TitleScreen" and s["overlay"] == "-" and not s["level"],
                                        45.0,
                                    )
                                    cyc_rec["leave_to_title_ms"] = round((time.perf_counter() - t_leave0) * 1000.0, 1) if back_title else None
                                    if not back_title:
                                        cyc_rec["error"] = f"did not return to TitleScreen (state={web_state})"
                                        rejoin_cycles.append(cyc_rec)
                                        break
                                    page.wait_for_timeout(1500)
                                    cyc_rec["heap_after_leave_mb"] = read_heap_mb(page)
                                    cyc_rec["mem_after_leave"] = read_mem_probe(page)

                                    # Click Singleplayer -> SelectWorldScreen -> rejoin world #1
                                    page.mouse.click(427, 236)
                                    at_select = wait_for_state(lambda s: s["screen"] == "SelectWorldScreen" and s["overlay"] == "-", 20.0)
                                    if not at_select:
                                        cyc_rec["error"] = f"did not reach SelectWorldScreen (state={web_state})"
                                        rejoin_cycles.append(cyc_rec)
                                        break
                                    page.wait_for_timeout(400)
                                    if ss_dir and cyc == 0:
                                        page.screenshot(path=str(ss_dir / f"run{run_idx + 1}_select_world.png"))
                                    # Click first world entry (427, 170), then Play Selected World (269, 396)
                                    page.mouse.click(427, 170)
                                    page.wait_for_timeout(200)
                                    t_rejoin0 = time.perf_counter()
                                    page.mouse.click(269, 396)
                                    rejoined = wait_for_state(
                                        lambda s: s["screen"] == "-" and s["overlay"] == "-" and s["level"] and s["player"] and s["conn"],
                                        args.world_timeout,
                                    )
                                    cyc_rec["rejoin_ms"] = round((time.perf_counter() - t_rejoin0) * 1000.0, 1) if rejoined else None
                                    if not rejoined:
                                        cyc_rec["error"] = f"did not rejoin world (state={web_state})"
                                        rejoin_cycles.append(cyc_rec)
                                        break
                                    page.wait_for_timeout(2000)
                                    cyc_rec["heap_after_rejoin_mb"] = read_heap_mb(page)
                                    cyc_rec["mem_after_rejoin"] = read_mem_probe(page)
                                    cyc_rec["server_after_rejoin"] = read_server_worker_telemetry(page, hash_radius=-1)
                                    rejoin_cycles.append(cyc_rec)

                                phase_rec["rejoin_cycles"] = rejoin_cycles

                        phase_rec["page_errors"] = list(page_errors)
                        phase_rec["tail_logs"] = logs[-25:]
                        run_rec[phase] = phase_rec
                        ctx.close()
                        ctx = None
                finally:
                    if ctx is not None:
                        try:
                            ctx.close()
                        except Exception:
                            pass
                    shutil.rmtree(profile_dir, ignore_errors=True)
                results["runs"].append(run_rec)
    finally:
        if server_proc is not None:
            server_proc.terminate()
            try:
                server_proc.wait(timeout=5)
            except Exception:
                server_proc.kill()
    return results


# ---------------------------------------------------------------------------
# Pretty Reporting
# ---------------------------------------------------------------------------


def print_kernel_summary(report: dict) -> None:
    host = report["host"]
    ch = report["chromium"]
    nd = report["node"]
    print("=" * 78)
    print(f"NEON BENCHMARK REPORT  |  branch={host['git_branch']} @ {host['git_sha']}")
    print(f"Host: {host['cpu_model']} ({host['cpu_cores']} vCPUs, {host['ram_gib']} GiB RAM)")
    print(f"Chromium: {ch['userAgent']}")
    print(f"WebGL2: {ch['webgl2'].get('renderer')} [{ch['renderer_class']}]")
    print(f"WebGPU: {ch['webgpu']}")
    print("=" * 78)

    print("\n--- 1. WASM-SIMD128 Worldgen/Cull/Sort/Compress Kernels (median) ---")
    print(f"{'Kernel':42s} {'Chromium':>12s} {'Node V8':>12s} {'Unit':>5s}")
    ck = ch["simd"].get("kernels", {})
    nk = nd["simd"].get("kernels", {})
    for name in ck:
        u = ck[name]["unit"]
        cv = ck[name]["median"]
        nv = nk.get(name, {}).get("median", 0.0)
        print(f"  {name:40s} {cv:12.2f} {nv:12.2f} {u:>5s}")

    print("\n--- 2. Chunk Meshing Web Worker (Chromium, WASM-SIMD=%s) ---" % ch["mesh"]["wasmEnabled"])
    print(f"  cold wasm_init + defs + first job: {ch['mesh']['cold_init_ms']['median']:.2f} ms (p95={ch['mesh']['cold_init_ms']['p95']:.2f} ms)")
    print(f"  {'Workload':26s} {'Quads':>7s} {'Kernel us':>11s} {'RTT us':>11s} {'p95 k_us':>10s}")
    for name, w in ch["mesh"]["workloads"].items():
        print(f"  {name:26s} {w['quads']:7d} {w['kernel_us']['median']:11.1f} {w['rtt_us']['median']:11.1f} {w['kernel_us']['p95']:10.1f}")

    print("\n--- 3. IndexedDB Blobstore (Chromium, 23.6 MB / 6 shards) ---")
    bs = ch["blobstore"]
    print(f"  putMany supported : {bs['has_putMany']}")
    print(f"  cold_write_ms     : median={bs['cold_write_ms']['median']:.2f} ms  (p95={bs['cold_write_ms']['p95']:.2f} ms)")
    print(f"  warm_read_ms      : median={bs['warm_read_ms']['median']:.2f} ms  (p95={bs['warm_read_ms']['p95']:.2f} ms)")
    print(f"  deferred_flush_ms : median={bs['deferred_flush_ms']['median']:.2f} ms  (p95={bs['deferred_flush_ms']['p95']:.2f} ms)")
    print(f"  prune_ms          : median={bs['prune_ms']['median']:.2f} ms  (p95={bs['prune_ms']['p95']:.2f} ms)")

    print("\n--- 4. Deflate/Zlib Inflate (WebInflate JS tinf, median us) ---")
    for name, v in ch["inflate"].items():
        nv = nd["inflate"].get(name, {}).get("median", 0.0)
        print(f"  {name:26s} Chromium={v['js_tinf_us']['median']:8.1f} us   Node={nv:8.1f} us   (raw={v['raw_len']} B)")

    print(f"\nJS Heap: start={ch['heapStart']} -> end={ch['heapEnd']}  page_errors={len(ch['page_errors'])}")


def main() -> int:
    ap = argparse.ArgumentParser(description="NEON automated Webcraft performance benchmark suite")
    ap.add_argument("--mode", choices=["kernels", "app"], default="kernels")
    ap.add_argument("--runs", type=int, default=5, help="Number of timed repetitions per benchmark")
    ap.add_argument("--out", help="Write JSON results to this path")
    # App-mode options
    ap.add_argument("--site", default=str(ROOT / "site"))
    ap.add_argument("--url", default=None)
    ap.add_argument("--offline", default=None)
    ap.add_argument("--backend", choices=["webgl", "webgpu", "auto"], default="webgl")
    ap.add_argument("--seed", default="123456789")
    ap.add_argument("--render-distance", type=int, default=8)
    ap.add_argument("--simulation-distance", type=int, default=6)
    ap.add_argument("--nomods", action="store_true")
    ap.add_argument("--enter-world", action="store_true")
    ap.add_argument("--rejoin-cycles", type=int, default=2)
    ap.add_argument("--startup-timeout", type=int, default=180)
    ap.add_argument("--world-timeout", type=int, default=180)
    ap.add_argument("--play-seconds", type=int, default=12)
    ap.add_argument("--screenshots-dir", default=None)
    args = ap.parse_args()

    host = collect_host_info()
    if args.mode == "kernels":
        mesh_fx = build_mesh_bench_fixtures()
        inf_fx = build_inflate_fixtures()
        node_res = run_node_benchmarks(inf_fx, args.runs)
        chrom_res = run_chromium_kernel_benchmarks(mesh_fx, inf_fx, args.runs)
        report = {"mode": "kernels", "host": host, "node": node_res, "chromium": chrom_res}
        print_kernel_summary(report)
    else:
        report = {"host": host, **run_app_benchmark(args)}
        print(json.dumps(report, indent=2))

    if args.out:
        Path(args.out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.out).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"\nWrote benchmark JSON -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
