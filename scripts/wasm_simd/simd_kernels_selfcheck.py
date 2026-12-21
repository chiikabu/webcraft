#!/usr/bin/env python3
"""Self-check, WASM-SIMD128 audit, numerical parity verification, and benchmark
for scripts/wasm_simd/worldgen_cull_kernels.c.

Uses native Linux clang-21, llvm-objdump-21, llvm-readobj-21, and python3 only.
"""
from __future__ import annotations

import argparse
import ctypes
import gzip
import json
import math
import os
import random
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
C_SRC = Path(__file__).resolve().parent / "worldgen_cull_kernels.c"
LINK_SCRIPT = ROOT / "scripts" / "wasm_link_single.py"

EXPECTED_EXPORTS = [
    "simd_improved_noise_batch",
    "simd_aquifer_voronoi_batch",
    "simd_beardifier_volume",
    "simd_biome_fiddle_batch",
    "simd_cull_aabb_frustum_fog",
    "simd_sort_translucent_quads",
    "simd_sort_centroids",
    "simd_mat4_mul_batch",
    "simd_perlin_add_to_volume",
    "simd_smeared_perlin_add_to_volume",
    "simd_perlin_shifted_xz_volume",
    "wasm_xxhash32",
    "wasm_lz4_compress_block",
    "wasm_lz4_decompress_block",
    "wasm_inflate",
]

# Expected SIMD128 instruction families per kernel in wasm32 disassembly / bytecode audit
PER_KERNEL_SIMD_EXPECT = {
    "simd_improved_noise_batch": ("f64x2.",),
    "simd_aquifer_voronoi_batch": ("i32x4.",),
    "simd_beardifier_volume": ("f32x4.sqrt", "f32x4.", "f64x2.", "i32x4."),
    "simd_biome_fiddle_batch": ("f64x2.",),
    "simd_cull_aabb_frustum_fog": ("f32x4.", "i32x4.bitmask"),
    "simd_sort_translucent_quads": ("f32x4.", "v128.store"),
    "simd_sort_centroids": ("f32x4.", "v128.store"),
    "simd_mat4_mul_batch": ("f32x4.mul", "f32x4.add"),
    "simd_perlin_add_to_volume": ("f32x4.", "f64x2.", "v128.store"),
    "simd_smeared_perlin_add_to_volume": ("f32x4.", "f64x2.", "v128.store"),
    "simd_perlin_shifted_xz_volume": ("f32x4.", "f64x2.", "v128.store"),
    "wasm_xxhash32": ("i32x4.", "v128.load"),
    "wasm_lz4_compress_block": ("v128.store",),
    "wasm_lz4_decompress_block": ("v128.store",),
    "wasm_inflate": ("v128.store",),
}


def resolve_cc(clang_arg: str | None = None) -> tuple[list[str], str, bool]:
    """Return (cc_argv, wasm_target_flag, is_zig)."""
    candidates: list[str] = []
    if clang_arg:
        candidates.append(clang_arg)
    else:
        env_zig = os.environ.get("ZIG")
        if env_zig and Path(env_zig).is_file():
            candidates.append(env_zig)
        for name in ("clang-21", "zig", "clang"):
            found = shutil.which(name)
            if found:
                candidates.append(found)
    for cand in candidates:
        p = Path(cand)
        if p.name.lower() in ("zig", "zig.exe"):
            return [cand, "cc"], "--target=wasm32-freestanding", True
        if not p.is_file() and " " in cand:
            parts = shlex.split(cand)
            if parts and Path(parts[0]).name.lower() in ("zig", "zig.exe"):
                if len(parts) == 1 or parts[1] != "cc":
                    parts = [parts[0], "cc", *parts[1:]]
                return parts, "--target=wasm32-freestanding", True
            return parts, "--target=wasm32", False
        if p.is_file() or shutil.which(cand):
            return [cand], "--target=wasm32", False
    return ["clang-21"], "--target=wasm32", False


def audit_wasm_code_section(wasm_bytes: bytes) -> dict[str, dict[str, int]]:
    """Lightweight binary audit of linked .wasm CODE section for SIMD128 opcodes,
    zero call instructions, and zero stack-pointer global accesses."""
    sections = parse_wasm_sections(wasm_bytes)
    exports: dict[int, str] = {}
    code_body = b""
    for sid, _, body in sections:
        if sid == 7:
            for name, kind, idx in parse_exports(body):
                if kind == 0:
                    exports[idx] = name
        elif sid == 10:
            code_body = body

    # Subset of WASM SIMD128 sub-opcodes after 0xFD prefix
    def classify_simd(sub: int) -> str:
        if sub in (0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 92, 93):
            return "v128.load"
        if sub == 11:
            return "v128.store"
        if sub == 12:
            return "v128.const"
        if sub == 13:
            return "i8x16.shuffle"
        if sub == 15:
            return "i8x16.splat"
        if sub == 17:
            return "i32x4.splat"
        if sub in (19, 20):
            return "f32x4." if sub == 19 else "f64x2."
        if 77 <= sub <= 83:
            return "v128."
        if sub == 164:
            return "i32x4.bitmask"
        if sub in (160, 161, 163, 167, 168, 169, 170, 171, 174, 177, 181, 182, 184, 185, 186, 187):
            return "i32x4."
        if 192 <= sub <= 223:
            return "i64x2."
        if sub == 227:
            return "f32x4.sqrt"
        if sub == 228:
            return "f32x4.add"
        if sub == 230:
            return "f32x4.mul"
        if 224 <= sub <= 239 or sub in (65, 66, 67, 68, 69, 70, 94, 248, 250):
            return "f32x4."
        if 240 <= sub <= 255 or sub in (71, 72, 73, 74, 75, 76, 116, 117, 254, 255):
            return "f64x2."
        if sub in (27, 28, 29, 30, 31, 32, 33, 34):
            return "i32x4." if sub in (27, 28) else ("i64x2." if sub in (29, 30) else ("f32x4." if sub in (31, 32) else "f64x2."))
        return "v128."

    cnt, pos = read_uleb(code_body, 0)
    results: dict[str, dict[str, int]] = {}
    for fi in range(cnt):
        blen, pos = read_uleb(code_body, pos)
        end = pos + blen
        body = code_body[pos:end]
        pos = end
        name = exports.get(fi, f"func_{fi}")
        counts: dict[str, int] = {
            "f32x4": 0, "f64x2": 0, "i32x4": 0, "i64x2": 0, "v128": 0,
            "v128.load": 0, "v128.store": 0, "f32x4.sqrt": 0, "f32x4.add": 0,
            "f32x4.mul": 0, "i32x4.bitmask": 0, "stack_use": 0, "calls": 0,
        }
        # Skip local declarations
        p = 0
        n_loc_groups, p = read_uleb(body, p)
        for _ in range(n_loc_groups):
            _, p = read_uleb(body, p)
            p += 1
        # Scan instructions properly (tracking immediates so data bytes don't alias opcodes)
        while p < len(body):
            op = body[p]
            p += 1
            if op in (0x02, 0x03, 0x04):  # block, loop, if
                bt = body[p]
                if bt == 0x40 or bt in (0x7F, 0x7E, 0x7D, 0x7C, 0x7B):
                    p += 1
                else:
                    _, p = read_uleb(body, p)
            elif op in (0x0C, 0x0D, 0x20, 0x21, 0x22, 0x24):
                _, p = read_uleb(body, p)
            elif op == 0x23:  # global.get
                gidx, p = read_uleb(body, p)
                if gidx == 0:
                    counts["stack_use"] += 1
            elif op == 0x0E:  # br_table
                n_t, p = read_uleb(body, p)
                for _ in range(n_t + 1):
                    _, p = read_uleb(body, p)
            elif op == 0x10:  # call
                counts["calls"] += 1
                _, p = read_uleb(body, p)
            elif op == 0x11:  # call_indirect
                counts["calls"] += 1
                _, p = read_uleb(body, p)
                _, p = read_uleb(body, p)
            elif op == 0x1C:  # select t*
                n_t, p = read_uleb(body, p)
                p += n_t
            elif 0x28 <= op <= 0x3E:  # memory load/store
                _, p = read_uleb(body, p)
                _, p = read_uleb(body, p)
            elif op in (0x3F, 0x40):  # memory.size / memory.grow
                _, p = read_uleb(body, p)
            elif op in (0x41, 0x42):  # i32.const / i64.const (SLEB)
                while body[p] & 0x80:
                    p += 1
                p += 1
            elif op == 0x43:  # f32.const
                p += 4
            elif op == 0x44:  # f64.const
                p += 8
            elif op == 0xFC:  # misc prefix
                sub, p = read_uleb(body, p)
                if sub in (8, 10):
                    _, p = read_uleb(body, p)
                    _, p = read_uleb(body, p)
                elif sub in (9, 11):
                    _, p = read_uleb(body, p)
            elif op == 0xFD:  # SIMD128 prefix
                sub, p = read_uleb(body, p)
                cat = classify_simd(sub)
                if cat in counts:
                    counts[cat] += 1
                if cat.startswith("f32x4"):
                    counts["f32x4"] += 1
                elif cat.startswith("f64x2"):
                    counts["f64x2"] += 1
                elif cat.startswith("i32x4"):
                    counts["i32x4"] += 1
                elif cat.startswith("i64x2"):
                    counts["i64x2"] += 1
                else:
                    counts["v128"] += 1
                # Skip SIMD immediates
                if (0 <= sub <= 11) or sub in (92, 93):  # memarg
                    _, p = read_uleb(body, p)
                    _, p = read_uleb(body, p)
                elif sub in (84, 85, 86, 87, 88, 89, 90, 91):  # load/store lane: memarg + lane
                    _, p = read_uleb(body, p)
                    _, p = read_uleb(body, p)
                    p += 1
                elif sub in (12, 13):  # v128.const / i8x16.shuffle (16 bytes)
                    p += 16
                elif 21 <= sub <= 34:  # extract_lane / replace_lane (1 byte)
                    p += 1
        results[name] = counts
    return results


# ---------------------------------------------------------------------------
# Minimal WASM binary parser & zero-relocation standalone linker check
# ---------------------------------------------------------------------------

def read_uleb(buf: bytes, pos: int) -> tuple[int, int]:
    val = 0
    shift = 0
    while True:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return val, pos
        shift += 7


def write_uleb(val: int) -> bytes:
    out = bytearray()
    while True:
        b = val & 0x7F
        val >>= 7
        if val:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def parse_wasm_sections(data: bytes) -> list[tuple[int, str, bytes]]:
    assert data[:8] == b"\x00asm\x01\x00\x00\x00", "Invalid WASM magic/version"
    pos = 8
    sections = []
    while pos < len(data):
        sec_id = data[pos]
        pos += 1
        sec_len, pos = read_uleb(data, pos)
        body = data[pos : pos + sec_len]
        pos += sec_len
        name = ""
        if sec_id == 0:
            nlen, npos = read_uleb(body, 0)
            name = body[npos : npos + nlen].decode("utf-8", errors="replace")
        sections.append((sec_id, name, body))
    return sections


def parse_imports(body: bytes) -> list[tuple[str, str, int]]:
    cnt, pos = read_uleb(body, 0)
    out = []
    for _ in range(cnt):
        mlen, pos = read_uleb(body, pos)
        mod = body[pos : pos + mlen].decode("utf-8")
        pos += mlen
        nlen, pos = read_uleb(body, pos)
        field = body[pos : pos + nlen].decode("utf-8")
        pos += nlen
        kind = body[pos]
        pos += 1
        if kind == 0:  # func
            _, pos = read_uleb(body, pos)
        elif kind == 1:  # table
            pos += 1  # elemtype
            flags = body[pos]
            pos += 1
            _, pos = read_uleb(body, pos)
            if flags & 1:
                _, pos = read_uleb(body, pos)
        elif kind == 2:  # memory
            flags = body[pos]
            pos += 1
            _, pos = read_uleb(body, pos)
            if flags & 1:
                _, pos = read_uleb(body, pos)
        elif kind == 3:  # global
            pos += 2  # valtype + mutability
        elif kind == 4:  # tag
            pos += 1
            _, pos = read_uleb(body, pos)
        else:
            raise ValueError(f"Unknown import kind {kind}")
        out.append((mod, field, kind))
    return out


def parse_exports(body: bytes) -> list[tuple[str, int, int]]:
    cnt, pos = read_uleb(body, 0)
    out = []
    for _ in range(cnt):
        nlen, pos = read_uleb(body, pos)
        name = body[pos : pos + nlen].decode("utf-8")
        pos += nlen
        kind = body[pos]
        pos += 1
        idx, pos = read_uleb(body, pos)
        out.append((name, kind, idx))
    return out


def link_zero_reloc_obj_to_wasm(obj_bytes: bytes) -> bytes:
    """Link a zero-relocation, zero-data wasm32 .o into an instantiable .wasm
    importing `env.memory` (matches `wasm_link_single.py --memory-mode import`)."""
    sections = parse_wasm_sections(obj_bytes)
    out = bytearray(b"\x00asm\x01\x00\x00\x00")
    for sec_id, name, body in sections:
        if sec_id == 0:
            # Strip relocatable-object custom sections (linking, producers, target_features)
            assert not name.startswith("reloc."), f"Unexpected relocation section: {name}"
            continue
        if sec_id == 2:
            # Emit minimal single import: (import "env" "memory" (memory 1))
            imp_body = bytearray()
            imp_body += write_uleb(1)  # 1 import
            imp_body += write_uleb(3) + b"env"
            imp_body += write_uleb(6) + b"memory"
            imp_body.append(0x02)  # memory import
            imp_body.append(0x00)  # limits: min only (no max -> compatible with any TeaVM memory)
            imp_body += write_uleb(1)  # min 1 page
            out.append(2)
            out += write_uleb(len(imp_body))
            out += imp_body
            continue
        out.append(sec_id)
        out += write_uleb(len(body))
        out += body
    return bytes(out)


def verify_wasm_build(tmp: Path, clang_arg: str | None = None) -> tuple[Path, int, dict[str, int]]:
    cc_cmd, target_flag, _ = resolve_cc(clang_arg)
    obj_path = tmp / "worldgen_cull_kernels.o"
    cmd = [
        *cc_cmd,
        target_flag,
        "-msimd128",
        "-O3",
        "-ffreestanding",
        "-fno-builtin",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-c",
        str(C_SRC),
        "-o",
        str(obj_path),
    ]
    subprocess.run(cmd, check=True)
    obj_bytes = obj_path.read_bytes()
    sections = parse_wasm_sections(obj_bytes)

    sec_ids = [sid for sid, _, _ in sections]
    custom_names = [name for sid, name, _ in sections if sid == 0]
    assert 11 not in sec_ids, "WASM object must have ZERO DATA (0x0B) sections!"
    assert 12 not in sec_ids, "WASM object must have ZERO DATACOUNT (0x0C) sections!"
    assert 6 not in sec_ids, "WASM object must have ZERO GLOBAL (0x06) sections!"

    # Check imports & exports
    imports = []
    exports = []
    for sid, _, body in sections:
        if sid == 2:
            imports = parse_imports(body)
        elif sid == 7:
            exports = parse_exports(body)

    func_imports = [imp for imp in imports if imp[2] == 0]
    global_imports = [imp for imp in imports if imp[2] == 3]
    assert not func_imports, f"Unexpected external function imports (libc/libm leak): {func_imports}"
    for mod, field, _ in global_imports:
        assert field == "__stack_pointer", f"Unexpected mutable global import: {mod}.{field}"

    export_names = [name for name, kind, _ in exports if kind == 0]
    assert export_names == EXPECTED_EXPORTS, f"Export mismatch: {export_names} != {EXPECTED_EXPORTS}"

    # Link via scripts/wasm_link_single.py if present, else verify standalone zero-reloc link
    linked_wasm_path = tmp / "worldgen_cull_kernels.wasm"
    if LINK_SCRIPT.is_file():
        link_res = subprocess.run(
            [
                sys.executable,
                str(LINK_SCRIPT),
                str(obj_path),
                "-o",
                str(linked_wasm_path),
                "--memory-mode",
                "import",
                "--no-data",
                "--inspect",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        wasm_bytes = linked_wasm_path.read_bytes()
        link_mode = "wasm_link_single.py --memory-mode import --no-data"
        if link_res.stdout.strip():
            for ln in link_res.stdout.strip().splitlines():
                print(f"  [linker] {ln}")
    else:
        wasm_bytes = link_zero_reloc_obj_to_wasm(obj_bytes)
        linked_wasm_path.write_bytes(wasm_bytes)
        link_mode = "standalone zero-reloc .o -> .wasm (wasm_link_single.py not yet present)"

    # Audit final linked .wasm
    wasm_sections = parse_wasm_sections(wasm_bytes)
    wasm_sec_ids = [sid for sid, _, _ in wasm_sections]
    assert 11 not in wasm_sec_ids, "Linked .wasm must have ZERO DATA sections!"
    assert 12 not in wasm_sec_ids, "Linked .wasm must have ZERO DATACOUNT sections!"
    wasm_imports = []
    wasm_exports = []
    for sid, _, body in wasm_sections:
        if sid == 2:
            wasm_imports = parse_imports(body)
        elif sid == 7:
            wasm_exports = parse_exports(body)
    assert any(m == "env" and f == "memory" and k == 2 for m, f, k in wasm_imports), (
        f"Linked .wasm must import env.memory, got {wasm_imports}"
    )
    wasm_func_exports = [n for n, k, _ in wasm_exports if k == 0]
    allowed_extra = {"simd_set_scratch"}
    assert set(EXPECTED_EXPORTS).issubset(set(wasm_func_exports)), (
        f"Missing expected exports in linked .wasm: {set(EXPECTED_EXPORTS) - set(wasm_func_exports)}"
    )
    assert set(wasm_func_exports) - set(EXPECTED_EXPORTS) <= allowed_extra, (
        f"Unexpected extra exports in linked .wasm: {set(wasm_func_exports) - set(EXPECTED_EXPORTS)}"
    )

    # Always run built-in WASM bytecode SIMD128 + zero-call + zero-stack audit
    bc_audit = audit_wasm_code_section(wasm_bytes)
    for fn, reqs in PER_KERNEL_SIMD_EXPECT.items():
        assert fn in bc_audit, f"Missing function {fn} in linked .wasm CODE section!"
        info = bc_audit[fn]
        assert info["calls"] == 0, f"Kernel {fn} contains {info['calls']} call instruction(s)!"
        assert info["stack_use"] == 0, f"Kernel {fn} touches __stack_pointer ({info['stack_use']}x)!"
        for token in reqs:
            key = token.rstrip(".")
            assert info.get(key, 0) > 0, f"Kernel {fn} missing expected SIMD128 instruction '{token}' (counts={info})!"

    # Also run llvm-objdump-21 if available on host (Linux CI)
    objdump = shutil.which("llvm-objdump-21")
    if objdump:
        dis_obj = subprocess.run(
            [objdump, "-d", str(obj_path)],
            check=True,
            capture_output=True,
            text=True,
        ).stdout
        dis_wasm = subprocess.run(
            [objdump, "-d", str(linked_wasm_path)],
            check=True,
            capture_output=True,
            text=True,
        ).stdout
        assert "f32x4." in dis_wasm and "f64x2." in dis_wasm and "i32x4." in dis_wasm, (
            "Linked .wasm disassembly missing expected SIMD128 instruction families!"
        )
        fn_blocks: dict[str, str] = {}
        cur_fn = None
        buf_lines: list[str] = []
        for line in dis_obj.splitlines():
            m = re.match(r"^[0-9a-f]+\s+<([^>]+)>:", line)
            if m:
                if cur_fn is not None:
                    fn_blocks[cur_fn] = "\n".join(buf_lines)
                cur_fn = m.group(1)
                buf_lines = []
            elif cur_fn is not None:
                buf_lines.append(line)
        if cur_fn is not None:
            fn_blocks[cur_fn] = "\n".join(buf_lines)
        for fn, reqs in PER_KERNEL_SIMD_EXPECT.items():
            assert fn in fn_blocks, f"Missing function {fn} in llvm-objdump-21 disassembly!"
            body_txt = fn_blocks[fn]
            for token in reqs:
                assert token in body_txt, f"Kernel {fn} missing expected SIMD128 instruction '{token}'!"
            assert "\tcall\t" not in body_txt and "\tcall " not in body_txt, (
                f"Kernel {fn} contains unexpected external/internal call instruction!"
            )

    simd_counts = {
        fam: sum(fn_c[fam] for fn_c in bc_audit.values())
        for fam in ("f32x4", "f64x2", "i32x4", "i64x2", "v128")
    }
    print(f"[WASM-SIMD128 AUDIT] PASS ({link_mode})")
    print(f"  .o size: {len(obj_bytes):,} B | linked .wasm size: {len(wasm_bytes):,} B")
    print(f"  data segments: 0 | mutable globals: {len(global_imports)} | external func imports: 0 | stack spills: 0")
    print(f"  SIMD128 instruction counts: {simd_counts}")
    return linked_wasm_path, len(wasm_bytes), simd_counts


# ---------------------------------------------------------------------------
# Pure-Python Minecraft 26.3 Reference Implementations (exact math)
# ---------------------------------------------------------------------------

def f32(x: float) -> float:
    return struct.unpack("<f", struct.pack("<f", x))[0]


def i32_wrap(x: int) -> int:
    x &= 0xFFFFFFFF
    return x - 0x100000000 if x >= 0x80000000 else x


# Exact SimplexNoise.GRADIENT from reference/minecraft-26.2/.../SimplexNoise.java
SIMPLEX_GRADIENT = (
    (1, 1, 0), (-1, 1, 0), (1, -1, 0), (-1, -1, 0),
    (1, 0, 1), (-1, 0, 1), (1, 0, -1), (-1, 0, -1),
    (0, 1, 1), (0, -1, 1), (0, 1, -1), (0, -1, -1),
    (1, 1, 0), (0, -1, 1), (-1, 1, 0), (0, -1, -1),
)


def ref_improved_noise_point(perm: bytes, xo: float, yo: float, zo: float, x: float, y: float, z: float) -> float:
    px = x + xo
    py = y + yo
    pz = z + zo
    xf = math.floor(px)
    yf = math.floor(py)
    zf = math.floor(pz)
    xr = px - xf
    yr = py - yf
    zr = pz - zf

    p = lambda i: perm[i & 0xFF]
    x0 = p(xf)
    x1 = p(xf + 1)
    xy00 = p(x0 + yf)
    xy01 = p(x0 + yf + 1)
    xy10 = p(x1 + yf)
    xy11 = p(x1 + yf + 1)

    def gdot(h: int, dx: float, dy: float, dz: float) -> float:
        g = SIMPLEX_GRADIENT[h & 15]
        return g[0] * dx + g[1] * dy + g[2] * dz

    d000 = gdot(p(xy00 + zf), xr, yr, zr)
    d100 = gdot(p(xy10 + zf), xr - 1.0, yr, zr)
    d010 = gdot(p(xy01 + zf), xr, yr - 1.0, zr)
    d110 = gdot(p(xy11 + zf), xr - 1.0, yr - 1.0, zr)
    d001 = gdot(p(xy00 + zf + 1), xr, yr, zr - 1.0)
    d101 = gdot(p(xy10 + zf + 1), xr - 1.0, yr, zr - 1.0)
    d011 = gdot(p(xy01 + zf + 1), xr, yr - 1.0, zr - 1.0)
    d111 = gdot(p(xy11 + zf + 1), xr - 1.0, yr - 1.0, zr - 1.0)

    smooth = lambda t: t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
    lerp = lambda a, p0, p1: p0 + a * (p1 - p0)
    xa, ya, za = smooth(xr), smooth(yr), smooth(zr)
    ly0 = lerp(ya, lerp(xa, d000, d100), lerp(xa, d010, d110))
    ly1 = lerp(ya, lerp(xa, d001, d101), lerp(xa, d011, d111))
    return lerp(za, ly0, ly1)


def ref_aquifer_voronoi(cells: list[tuple[int, int, int]], queries: list[tuple[int, int, int]]):
    out_idx = []
    out_dist = []
    INT_MAX = 0x7FFFFFFF
    for qx, qy, qz in queries:
        d1 = d2 = d3 = d4 = INT_MAX
        i1 = i2 = i3 = i4 = 0
        for idx, (cx, cy, cz) in enumerate(cells):
            dx = i32_wrap(cx - qx)
            dy = i32_wrap(cy - qy)
            dz = i32_wrap(cz - qz)
            nd = i32_wrap(i32_wrap(dx * dx) + i32_wrap(dy * dy) + i32_wrap(dz * dz))
            if d1 >= nd:
                i4, i3, i2, i1 = i3, i2, i1, idx
                d4, d3, d2, d1 = d3, d2, d1, nd
            elif d2 >= nd:
                i4, i3, i2 = i3, i2, idx
                d4, d3, d2 = d3, d2, nd
            elif d3 >= nd:
                i4, i3 = i3, idx
                d4, d3 = d3, nd
            elif d4 >= nd:
                i4 = idx
                d4 = nd
        out_idx.extend((i1, i2, i3, i4))
        out_dist.extend((d1, d2, d3, d4))
    return out_idx, out_dist


def build_beard_kernel() -> list[float]:
    """Exact Beardifier.BEARD_KERNEL (24x24x24 = 13824 floats)."""
    kernel = [0.0] * 13824
    for zi in range(24):
        dz = zi - 12
        for xi in range(24):
            dx = xi - 12
            for yi in range(24):
                dy = (yi - 12) + 0.5
                dist_sq = dx * dx + dy * dy + dz * dz
                kernel[zi * 24 * 24 + xi * 24 + yi] = f32(math.exp(-dist_sq / 16.0))
    return kernel


def ref_mth_fast_inv_sqrt(x: float) -> float:
    xhalf = 0.5 * x
    i = struct.unpack("<q", struct.pack("<d", x))[0]
    i = 6910469410427058090 - (i >> 1)
    y = struct.unpack("<d", struct.pack("<q", i))[0]
    return y * (1.5 - xhalf * y * y)


def ref_beardifier_volume(rigids, junctions, beard_kernel, min_x, min_y, min_z, nx, ny, nz) -> list[float]:
    out = [0.0] * (nx * ny * nz)

    def bury(dx: float, dy: float, dz: float) -> float:
        dsq = f32(f32(dx * dx) + f32(dy * dy) + f32(dz * dz))
        if dsq >= 36.0:
            return 0.0
        return f32(1.0 - f32(f32(math.sqrt(dsq)) / 6.0))

    def beard(dx: int, dy: int, dz: int, y_to_ground: int) -> float:
        xi, yi, zi = dx + 12, dy + 12, dz + 12
        if 0 <= xi < 24 and 0 <= yi < 24 and 0 <= zi < 24:
            dy_off = f32(y_to_ground + 0.5)
            dsq = f32(f32(f32(dx) * f32(dx)) + f32(dy_off * dy_off) + f32(f32(dz) * f32(dz)))
            inv = f32(ref_mth_fast_inv_sqrt(f32(dsq / 2.0)))
            val = f32(f32(f32(-dy_off) * inv) / 2.0)
            return f32(val * beard_kernel[zi * 576 + xi * 24 + yi])
        return 0.0

    for iz in range(nz):
        bz = min_z + iz
        for ix in range(nx):
            bx = min_x + ix
            for iy in range(ny):
                by = min_y + iy
                nv = 0.0
                for bmin_x, bmin_y, bmin_z, bmax_x, bmax_y, bmax_z, gdelta, adj in rigids:
                    dx = max(0, max(bmin_x - bx, bx - bmax_x))
                    dz = max(0, max(bmin_z - bz, bz - bmax_z))
                    gy = bmin_y + gdelta
                    dy_to_ground = by - gy
                    if adj == 0:
                        continue
                    elif adj == 1:  # BURY
                        nv = f32(nv + bury(f32(dx), f32(dy_to_ground / 2.0), f32(dz)))
                    elif adj == 2:  # BEARD_THIN
                        nv = f32(nv + f32(beard(dx, dy_to_ground, dz, dy_to_ground) * f32(0.8)))
                    elif adj == 3:  # BEARD_BOX
                        dy_box = max(0, max(gy - by, by - bmax_y))
                        nv = f32(nv + f32(beard(dx, dy_box, dz, dy_to_ground) * f32(0.8)))
                    elif adj == 4:  # ENCAPSULATE
                        dy_enc = max(0, max(bmin_y - by, by - bmax_y))
                        nv = f32(nv + f32(bury(f32(dx / 2.0), f32(dy_enc / 2.0), f32(dz / 2.0)) * f32(0.8)))
                for jx, jy, jz in junctions:
                    dx = bx - jx
                    dy = by - jy
                    dz = bz - jz
                    nv = f32(nv + f32(beard(dx, dy, dz, dy) * f32(0.4)))
                out[(iz * nx + ix) * ny + iy] = nv
    return out


def ref_biome_fiddle_batch(seed: int, coords: list[tuple[int, int, int]]) -> list[int]:
    MASK64 = 0xFFFFFFFFFFFFFFFF
    MULT = 6364136223846793005
    INC = 1442695040888963407

    def lcg_next(rval: int, c: int) -> int:
        rval = (rval * ((rval * MULT + INC) & MASK64)) & MASK64
        return (rval + (c & MASK64)) & MASK64

    def get_fiddle(rval: int) -> float:
        # Signed right shift by 24 then floorMod 1024 == unsigned (rval >> 24) & 1023
        uniform = ((rval >> 24) & 1023) / 1024.0
        return (uniform - 0.5) * 0.9

    seed_u = seed & MASK64
    out = []
    for bx, by, bz in coords:
        ax, ay, az = bx - 2, by - 2, bz - 2
        px, py, pz = ax >> 2, ay >> 2, az >> 2
        fx, fy, fz = (ax & 3) / 4.0, (ay & 3) / 4.0, (az & 3) / 4.0
        min_i = 0
        min_d = float("inf")
        for i in range(8):
            xe = (i & 4) == 0
            ye = (i & 2) == 0
            ze = (i & 1) == 0
            cx = px if xe else px + 1
            cy = py if ye else py + 1
            cz = pz if ze else pz + 1
            dx = fx if xe else fx - 1.0
            dy = fy if ye else fy - 1.0
            dz = fz if ze else fz - 1.0
            r = lcg_next(seed_u, cx)
            r = lcg_next(r, cy)
            r = lcg_next(r, cz)
            r = lcg_next(r, cx)
            r = lcg_next(r, cy)
            r = lcg_next(r, cz)
            fid_x = get_fiddle(r)
            r = lcg_next(r, seed_u)
            fid_y = get_fiddle(r)
            r = lcg_next(r, seed_u)
            fid_z = get_fiddle(r)
            d = (dz + fid_z) ** 2 + (dy + fid_y) ** 2 + (dx + fid_x) ** 2
            if min_d > d:
                min_d = d
                min_i = i
        out.extend((
            px if (min_i & 4) == 0 else px + 1,
            py if (min_i & 2) == 0 else py + 1,
            pz if (min_i & 1) == 0 else pz + 1,
        ))
    return out


def ref_cull_aabb_frustum_fog(planes, cam_x, cam_y, cam_z, sph_sq, cyl_sq, mins, maxs) -> list[int]:
    count = len(mins[0])
    words = [0] * ((count + 31) // 32)
    for i in range(count):
        x1 = f32(mins[0][i] - cam_x)
        y1 = f32(mins[1][i] - cam_y)
        z1 = f32(mins[2][i] - cam_z)
        x2 = f32(maxs[0][i] - cam_x)
        y2 = f32(maxs[1][i] - cam_y)
        z2 = f32(maxs[2][i] - cam_z)
        vis = True
        for p in range(6):
            nx, ny, nz, d = planes[p * 4 : p * 4 + 4]
            px = x1 if nx < 0.0 else x2
            py = y1 if ny < 0.0 else y2
            pz = z1 if nz < 0.0 else z2
            dot = f32(f32(f32(nx * px) + f32(ny * py)) + f32(f32(nz * pz) + d))
            if not (dot >= 0.0):
                vis = False
                break
        if vis and (sph_sq > 0.0 or cyl_sq > 0.0):
            dx = max(0.0, max(x1, f32(-x2)))
            dy = max(0.0, max(y1, f32(-y2)))
            dz = max(0.0, max(z1, f32(-z2)))
            hsq = f32(f32(dx * dx) + f32(dz * dz))
            dysq = f32(dy * dy)
            if sph_sq > 0.0 and not (f32(hsq + dysq) <= sph_sq):
                vis = False
            if cyl_sq > 0.0 and not (max(hsq, dysq) <= cyl_sq):
                vis = False
        if vis:
            words[i >> 5] |= 1 << (i & 31)
    return words


def ref_sort_translucent_quads(verts, quad_count, cam_x, cam_y, cam_z):
    dists = []
    for q in range(quad_count):
        b = q * 28
        cx = f32(f32(verts[b + 0] + verts[b + 14]) * 0.5)
        cy = f32(f32(verts[b + 1] + verts[b + 15]) * 0.5)
        cz = f32(f32(verts[b + 2] + verts[b + 16]) * 0.5)
        dx = f32(cx - cam_x)
        dy = f32(cy - cam_y)
        dz = f32(cz - cam_z)
        dists.append(f32(f32(f32(dx * dx) + f32(dy * dy)) + f32(dz * dz)))
    # Python timsort is stable; sorting by (-dist, q) matches Floats.compare(keys[o2], keys[o1])
    order = sorted(range(quad_count), key=lambda q: (-dists[q], q))
    indices = []
    for q in order:
        base = q * 4
        indices.extend((base + 0, base + 1, base + 2, base + 2, base + 3, base + 0))
    return dists, order, indices


def ref_mat4_mul_batch(a, b, count) -> list[float]:
    out = [0.0] * (count * 16)
    for m in range(count):
        off = m * 16
        for col in range(4):
            b0 = b[off + col * 4 + 0]
            b1 = b[off + col * 4 + 1]
            b2 = b[off + col * 4 + 2]
            b3 = b[off + col * 4 + 3]
            for row in range(4):
                s = f32(f32(a[off + 0 + row] * b0) + f32(a[off + 4 + row] * b1))
                s = f32(s + f32(a[off + 8 + row] * b2))
                s = f32(s + f32(a[off + 12 + row] * b3))
                out[off + col * 4 + row] = s
    return out


HALF_ROUND_OFF = math.nextafter(16777216.0, 0.0)


def ref_gradient_wrap(v: float) -> float:
    if -HALF_ROUND_OFF <= v < HALF_ROUND_OFF:
        return v
    return v - math.floor(v / 33554432.0 + 0.5) * 33554432.0


def ref_smoothstep_f32(t: float) -> float:
    t = f32(t)
    t2 = f32(t * t)
    t3 = f32(t2 * t)
    inner = f32(f32(t * f32(f32(t * f32(6.0)) - f32(15.0))) + f32(10.0))
    return f32(t3 * inner)


def ref_lerp_f32(a: float, p0: float, p1: float) -> float:
    return f32(p0 + f32(a * f32(p1 - p0)))


def ref_lerp3_f32(ax, ay, az, c000, c100, c010, c110, c001, c101, c011, c111) -> float:
    ly0 = ref_lerp_f32(ay, ref_lerp_f32(ax, c000, c100), ref_lerp_f32(ax, c010, c110))
    ly1 = ref_lerp_f32(ay, ref_lerp_f32(ax, c001, c101), ref_lerp_f32(ax, c011, c111))
    return ref_lerp_f32(az, ly0, ly1)


def ref_perlin_add_to_volume(
    perm: bytes,
    ox: float, oy: float, oz: float,
    min_x: int, min_y: int, min_z: int,
    step_x: int, step_y: int, step_z: int,
    nx: int, ny: int, nz: int,
    xz_scale: float, y_scale: float,
    amplitude: float,
    buf: list[float],
    accumulate: bool,
    smeared: bool = False,
    fudge_y_scale: float = 1.0,
) -> list[float]:
    amp = f32(amplitude)
    eps = f32(1.0e-7)
    p = lambda i: perm[i & 0xFF]

    def gxz(h: int, rx: float, rz: float):
        g = SIMPLEX_GRADIENT[h & 15]
        return f32(f32(float(g[0]) * rx) + f32(float(g[2]) * rz)), f32(float(g[1]))

    idx = 0
    for iz in range(nz):
        z = ref_gradient_wrap((min_z + iz * step_z) * xz_scale) + oz
        fz = math.floor(z)
        rz = f32(z - fz)
        az = ref_smoothstep_f32(rz)
        for ix in range(nx):
            x = ref_gradient_wrap((min_x + ix * step_x) * xz_scale) + ox
            fx = math.floor(x)
            rx = f32(x - fx)
            x0 = p(fx)
            x1 = p(fx + 1)
            ax = ref_smoothstep_f32(rx)
            last_fy = None
            d000 = d100 = d010 = d110 = d001 = d101 = d011 = d111 = 0.0
            g000 = g100 = g010 = g110 = g001 = g101 = g011 = g111 = 0.0
            for iy in range(ny):
                orig_y = (min_y + iy * step_y) * y_scale
                y = ref_gradient_wrap(orig_y) + oy
                fy = math.floor(y)
                ry_d = y - fy
                ay = ref_smoothstep_f32(f32(ry_d))
                if last_fy != fy:
                    xy00 = p(x0 + fy)
                    xy01 = p(x0 + fy + 1)
                    xy10 = p(x1 + fy)
                    xy11 = p(x1 + fy + 1)
                    d000, g000 = gxz(p(xy00 + fz), rx, rz)
                    d100, g100 = gxz(p(xy10 + fz), f32(rx - 1.0), rz)
                    d010, g010 = gxz(p(xy01 + fz), rx, rz)
                    d110, g110 = gxz(p(xy11 + fz), f32(rx - 1.0), rz)
                    d001, g001 = gxz(p(xy00 + fz + 1), rx, f32(rz - 1.0))
                    d101, g101 = gxz(p(xy10 + fz + 1), f32(rx - 1.0), f32(rz - 1.0))
                    d011, g011 = gxz(p(xy01 + fz + 1), rx, f32(rz - 1.0))
                    d111, g111 = gxz(p(xy11 + fz + 1), f32(rx - 1.0), f32(rz - 1.0))
                    last_fy = fy
                if smeared:
                    flim = orig_y if (orig_y >= 0.0 and orig_y < ry_d) else ry_d
                    fudge = math.floor(flim / fudge_y_scale + eps) * fudge_y_scale
                    fry = f32(ry_d - fudge)
                else:
                    fry = f32(ry_d)
                fry1 = f32(fry - 1.0)
                val = f32(
                    amp
                    * ref_lerp3_f32(
                        ax, ay, az,
                        f32(d000 + f32(g000 * fry)),
                        f32(d100 + f32(g100 * fry)),
                        f32(d010 + f32(g010 * fry1)),
                        f32(d110 + f32(g110 * fry1)),
                        f32(d001 + f32(g001 * fry)),
                        f32(d101 + f32(g101 * fry)),
                        f32(d011 + f32(g011 * fry1)),
                        f32(d111 + f32(g111 * fry1)),
                    )
                )
                buf[idx] = f32(buf[idx] + val) if accumulate else val
                idx += 1
    return buf


def ref_perlin_shifted_xz_volume(
    perm, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz,
    xz_scale, y_scale, freq, amp, shift_x, shift_z, buf, accumulate
):
    amp = f32(amp)
    p = lambda k: perm[k & 255]
    def gxz(h, rx, rz):
        g = SIMPLEX_GRADIENT[h & 15]
        return f32(f32(float(g[0]) * rx) + f32(float(g[2]) * rz)), f32(float(g[1]))
    idx = 0
    for iz in range(nz):
        base_z = (min_z + iz * sz) * xz_scale
        for ix in range(nx):
            base_x = (min_x + ix * sx) * xz_scale
            for iy in range(ny):
                x = ref_gradient_wrap((base_x + float(shift_x[idx])) * freq) + ox
                y = ref_gradient_wrap(((min_y + iy * sy) * y_scale) * freq) + oy
                z = ref_gradient_wrap((base_z + float(shift_z[idx])) * freq) + oz
                fx = math.floor(x)
                fy = math.floor(y)
                fz = math.floor(z)
                rx = f32(x - fx)
                ry = f32(y - fy)
                rz = f32(z - fz)
                ax = ref_smoothstep_f32(rx)
                ay = ref_smoothstep_f32(ry)
                az = ref_smoothstep_f32(rz)
                x0 = p(fx)
                x1 = p(fx + 1)
                xy00 = p(x0 + fy)
                xy01 = p(x0 + fy + 1)
                xy10 = p(x1 + fy)
                xy11 = p(x1 + fy + 1)
                d000, g000 = gxz(p(xy00 + fz), rx, rz)
                d100, g100 = gxz(p(xy10 + fz), f32(rx - 1.0), rz)
                d010, g010 = gxz(p(xy01 + fz), rx, rz)
                d110, g110 = gxz(p(xy11 + fz), f32(rx - 1.0), rz)
                d001, g001 = gxz(p(xy00 + fz + 1), rx, f32(rz - 1.0))
                d101, g101 = gxz(p(xy10 + fz + 1), f32(rx - 1.0), f32(rz - 1.0))
                d011, g011 = gxz(p(xy01 + fz + 1), rx, f32(rz - 1.0))
                d111, g111 = gxz(p(xy11 + fz + 1), f32(rx - 1.0), f32(rz - 1.0))
                ry1 = f32(ry - 1.0)
                val = f32(
                    amp
                    * ref_lerp3_f32(
                        ax, ay, az,
                        f32(d000 + f32(g000 * ry)),
                        f32(d100 + f32(g100 * ry)),
                        f32(d010 + f32(g010 * ry1)),
                        f32(d110 + f32(g110 * ry1)),
                        f32(d001 + f32(g001 * ry)),
                        f32(d101 + f32(g101 * ry)),
                        f32(d011 + f32(g011 * ry1)),
                        f32(d111 + f32(g111 * ry1)),
                    )
                )
                buf[idx] = f32(buf[idx] + val) if accumulate else val
                idx += 1
    return buf


def ref_xxhash32(data: bytes, seed: int) -> int:
    P1 = 2654435761
    P2 = 2246822519
    P3 = 3266489917
    P4 = 668265263
    P5 = 374761393
    M = 0xFFFFFFFF

    def rotl(x: int, r: int) -> int:
        return ((x << r) | (x >> (32 - r))) & M

    n = len(data)
    p = 0
    if n >= 16:
        v1 = (seed + P1 + P2) & M
        v2 = (seed + P2) & M
        v3 = seed & M
        v4 = (seed - P1) & M
        while p <= n - 16:
            w0, w1, w2, w3 = struct.unpack_from("<IIII", data, p)
            v1 = (rotl((v1 + (w0 * P2)) & M, 13) * P1) & M
            v2 = (rotl((v2 + (w1 * P2)) & M, 13) * P1) & M
            v3 = (rotl((v3 + (w2 * P2)) & M, 13) * P1) & M
            v4 = (rotl((v4 + (w3 * P2)) & M, 13) * P1) & M
            p += 16
        h32 = (rotl(v1, 1) + rotl(v2, 7) + rotl(v3, 12) + rotl(v4, 18)) & M
    else:
        h32 = (seed + P5) & M

    h32 = (h32 + n) & M
    while p <= n - 4:
        w = struct.unpack_from("<I", data, p)[0]
        h32 = (rotl((h32 + (w * P3)) & M, 17) * P4) & M
        p += 4
    while p < n:
        h32 = (rotl((h32 + (data[p] * P5)) & M, 11) * P1) & M
        p += 1

    h32 ^= h32 >> 15
    h32 = (h32 * P2) & M
    h32 ^= h32 >> 13
    h32 = (h32 * P3) & M
    h32 ^= h32 >> 16
    return h32


def ref_lz4_decompress_block(src: bytes) -> bytes:
    """Independent pure-Python LZ4 block decoder per official LZ4 block spec."""
    out = bytearray()
    ip = 0
    n = len(src)
    while ip < n:
        token = src[ip]
        ip += 1
        lit_len = token >> 4
        if lit_len == 15:
            while True:
                s = src[ip]
                ip += 1
                lit_len += s
                if s != 255:
                    break
        out.extend(src[ip : ip + lit_len])
        ip += lit_len
        if ip >= n:
            break
        offset = src[ip] | (src[ip + 1] << 8)
        ip += 2
        assert 1 <= offset <= len(out), f"Invalid LZ4 offset {offset} at out len {len(out)}"
        match_len = (token & 15) + 4
        if (token & 15) == 15:
            while True:
                s = src[ip]
                ip += 1
                match_len += s
                if s != 255:
                    break
        match_start = len(out) - offset
        for i in range(match_len):
            out.append(out[match_start + i])
    return bytes(out)


def encode_lz4_block_stream(lib: ctypes.CDLL, payload: bytes, block_size: int = 65536) -> bytes:
    """Encode a full net.jpountz.lz4.LZ4Block framed stream using C kernels."""
    SEED = 0x9747B28C
    level = max(0, (block_size - 1).bit_length() - 10)
    ht = (ctypes.c_int32 * 4096)()
    out = bytearray()
    pos = 0
    while pos < len(payload):
        chunk = payload[pos : pos + block_size]
        pos += len(chunk)
        n = len(chunk)
        src_arr = (ctypes.c_uint8 * max(1, n)).from_buffer_copy(chunk if n else b"\x00")
        chk = lib.wasm_xxhash32(src_arr, n, SEED) & 0x0FFFFFFF
        dst_arr = (ctypes.c_uint8 * max(1, n))()
        comp_len = lib.wasm_lz4_compress_block(src_arr, n, dst_arr, n - 1, ht) if n > 1 else 0
        if 0 < comp_len < n:
            token = 0x20 | level
            body = bytes(dst_arr[:comp_len])
        else:
            token = 0x10 | level
            comp_len = n
            body = chunk
        out += b"LZ4Block"
        out += struct.pack("<BIII", token, comp_len, n, chk)
        out += body
    out += b"LZ4Block"
    out += struct.pack("<BIII", 0x10 | level, 0, 0, 0)
    return bytes(out)


def decode_lz4_block_stream(lib: ctypes.CDLL, framed: bytes) -> bytes:
    """Decode a full net.jpountz.lz4.LZ4Block framed stream using C kernels."""
    SEED = 0x9747B28C
    out = bytearray()
    pos = 0
    while True:
        assert pos + 21 <= len(framed), "Truncated LZ4Block header"
        assert framed[pos : pos + 8] == b"LZ4Block", "Bad LZ4Block magic"
        token, comp_len, orig_len, chk = struct.unpack_from("<BIII", framed, pos + 8)
        pos += 21
        method = token & 0xF0
        max_blk = 1 << ((token & 0x0F) + 10)
        assert method in (0x10, 0x20), f"Bad method {method:#x}"
        assert 0 <= orig_len <= max_blk and comp_len >= 0
        if orig_len == 0 and comp_len == 0:
            assert chk == 0
            break
        block_bytes = framed[pos : pos + comp_len]
        assert len(block_bytes) == comp_len
        pos += comp_len
        if method == 0x10:
            assert comp_len == orig_len
            raw = block_bytes
            raw_arr = (ctypes.c_uint8 * orig_len).from_buffer_copy(raw)
        else:
            src_arr = (ctypes.c_uint8 * comp_len).from_buffer_copy(block_bytes)
            raw_arr = (ctypes.c_uint8 * orig_len)()
            dec = lib.wasm_lz4_decompress_block(src_arr, comp_len, raw_arr, orig_len)
            assert dec == orig_len, f"LZ4 decompress mismatch {dec} != {orig_len}"
            raw = bytes(raw_arr)
        actual_chk = lib.wasm_xxhash32(raw_arr, orig_len, SEED) & 0x0FFFFFFF
        assert actual_chk == chk, f"Checksum mismatch {actual_chk:#x} != {chk:#x}"
        out.extend(raw)
    return bytes(out)


# ---------------------------------------------------------------------------
# Native x86_64 .so compilation, ctypes bindings, parity tests & benchmarks
# ---------------------------------------------------------------------------

def build_and_load_native(tmp: Path, clang_arg: str | None = None) -> ctypes.CDLL:
    cc_cmd, _, _ = resolve_cc(clang_arg)
    is_win = sys.platform == "win32"
    so_path = tmp / ("worldgen_cull_kernels.dll" if is_win else "libworldgen_cull_kernels.so")
    cmd = [*cc_cmd, "-O3", "-shared"]
    if not is_win:
        cmd.append("-fPIC")
    cmd += ["-Wall", "-Wextra", "-Werror", str(C_SRC), "-o", str(so_path)]
    subprocess.run(cmd, check=True)
    lib = ctypes.CDLL(str(so_path))

    c_f32_p = ctypes.POINTER(ctypes.c_float)
    c_i32_p = ctypes.POINTER(ctypes.c_int32)
    c_u32_p = ctypes.POINTER(ctypes.c_uint32)
    c_u8_p = ctypes.POINTER(ctypes.c_uint8)

    lib.simd_improved_noise_batch.argtypes = [
        c_u8_p,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_int, ctypes.c_int, ctypes.c_int,
        ctypes.c_double, ctypes.c_double,
        c_f32_p, ctypes.c_int,
    ]
    lib.simd_aquifer_voronoi_batch.argtypes = [
        c_i32_p, ctypes.c_int, c_i32_p, ctypes.c_int, c_i32_p, c_i32_p,
    ]
    lib.simd_beardifier_volume.argtypes = [
        c_f32_p, ctypes.c_int, c_f32_p, ctypes.c_int, c_f32_p,
        ctypes.c_int, ctypes.c_int, ctypes.c_int,
        ctypes.c_int, ctypes.c_int, ctypes.c_int,
        c_f32_p,
    ]
    lib.simd_biome_fiddle_batch.argtypes = [
        ctypes.c_int64, c_i32_p, ctypes.c_int, c_i32_p,
    ]
    lib.simd_cull_aabb_frustum_fog.argtypes = [
        c_f32_p,
        ctypes.c_float, ctypes.c_float, ctypes.c_float,
        ctypes.c_float, ctypes.c_float,
        c_f32_p, c_f32_p, c_f32_p, c_f32_p, c_f32_p, c_f32_p,
        ctypes.c_int, c_u32_p,
    ]
    lib.simd_sort_translucent_quads.argtypes = [
        c_f32_p, ctypes.c_int,
        ctypes.c_float, ctypes.c_float, ctypes.c_float,
        c_f32_p, c_u32_p, c_u32_p,
    ]
    lib.simd_sort_centroids.argtypes = [
        c_f32_p, ctypes.c_int,
        ctypes.c_float, ctypes.c_float, ctypes.c_float,
        c_f32_p, c_u32_p, ctypes.c_void_p, ctypes.c_int,
    ]
    lib.simd_mat4_mul_batch.argtypes = [
        c_f32_p, c_f32_p, c_f32_p, ctypes.c_int,
    ]
    lib.simd_perlin_add_to_volume.argtypes = [
        c_u8_p,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_double, ctypes.c_double,
        ctypes.c_float,
        c_f32_p, ctypes.c_int32,
    ]
    lib.simd_smeared_perlin_add_to_volume.argtypes = [
        c_u8_p,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_double,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_double, ctypes.c_double,
        ctypes.c_float,
        c_f32_p, ctypes.c_int32,
    ]
    lib.simd_perlin_shifted_xz_volume.argtypes = [
        c_u8_p,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ctypes.c_double, ctypes.c_double, ctypes.c_double,
        ctypes.c_float,
        c_f32_p, c_f32_p,
        c_f32_p, ctypes.c_int32,
    ]
    lib.wasm_xxhash32.argtypes = [c_u8_p, ctypes.c_int32, ctypes.c_uint32]
    lib.wasm_xxhash32.restype = ctypes.c_uint32
    lib.wasm_lz4_compress_block.argtypes = [c_u8_p, ctypes.c_int32, c_u8_p, ctypes.c_int32, c_i32_p]
    lib.wasm_lz4_compress_block.restype = ctypes.c_int32
    lib.wasm_lz4_decompress_block.argtypes = [c_u8_p, ctypes.c_int32, c_u8_p, ctypes.c_int32]
    lib.wasm_lz4_decompress_block.restype = ctypes.c_int32
    lib.wasm_inflate.argtypes = [c_u8_p, ctypes.c_int32, c_u8_p, ctypes.c_int32, ctypes.c_int32, c_u8_p]
    lib.wasm_inflate.restype = ctypes.c_int32
    return lib


def float_ulp_diff(a: float, b: float) -> int:
    if a == b:
        return 0
    ia = struct.unpack("<i", struct.pack("<f", a))[0]
    ib = struct.unpack("<i", struct.pack("<f", b))[0]
    if ia < 0:
        ia = 0x80000000 - ia
    if ib < 0:
        ib = 0x80000000 - ib
    return abs(ia - ib)


def run_parity_tests(lib: ctypes.CDLL) -> None:
    rng = random.Random(2632026)

    # 1. simd_improved_noise_batch (3D odd/even + accumulate + 2D ny==1 slice)
    perm_list = list(range(256))
    rng.shuffle(perm_list)
    perm_bytes = bytes(perm_list)
    perm_arr = (ctypes.c_uint8 * 256)(*perm_list)

    max_ulp_noise = 0
    max_abs_noise = 0.0
    for nx, ny, nz in ((7, 19, 5), (8, 16, 4), (13, 1, 7), (16, 1, 8)):
        n_total = nx * ny * nz
        out_arr = (ctypes.c_float * n_total)()
        ref = [0.0] * n_total
        for oct_idx, (freq, amp, accum) in enumerate([(0.0625, 1.0, 0), (0.125, 0.5, 1), (0.25, 0.25, 1)]):
            xo, yo, zo = rng.uniform(0, 256), rng.uniform(0, 256), rng.uniform(0, 256)
            x0, y0, z0 = -47.25 + oct_idx, -64.5, 19.75
            dx, dy, dz = 1.0, 1.0, 1.0
            lib.simd_improved_noise_batch(
                perm_arr, xo, yo, zo, x0, y0, z0, dx, dy, dz, nx, ny, nz, freq, amp, out_arr, accum
            )
            for iz in range(nz):
                for ix in range(nx):
                    for iy in range(ny):
                        val = f32(
                            ref_improved_noise_point(
                                perm_bytes, xo, yo, zo,
                                (x0 + ix * dx) * freq,
                                (y0 + iy * dy) * freq,
                                (z0 + iz * dz) * freq,
                            ) * amp
                        )
                        k = (iz * nx + ix) * ny + iy
                        ref[k] = f32(ref[k] + val) if accum else val
        for k in range(n_total):
            ulp = float_ulp_diff(out_arr[k], ref[k])
            max_ulp_noise = max(max_ulp_noise, ulp)
            max_abs_noise = max(max_abs_noise, abs(out_arr[k] - ref[k]))
            assert ulp <= 1, f"ImprovedNoise mismatch at {k}: got={out_arr[k]} ref={ref[k]} ulp={ulp}"
    print(f"[PARITY 1/12] simd_improved_noise_batch        PASS (max_ulp={max_ulp_noise}, max_abs={max_abs_noise:.2e})")

    # 2. simd_aquifer_voronoi_batch (12-cell fast path + ties + general cellCount)
    for cell_count in (12, 1, 3, 7, 15, 29):
        cells = [(rng.randint(-40, 40), rng.randint(-40, 40), rng.randint(-40, 40)) for _ in range(cell_count)]
        # Inject deliberate distance ties around origin
        if cell_count >= 6:
            cells[1] = (3, 4, 0)
            cells[4] = (-3, 4, 0)
            cells[5] = (0, 3, -4)
        queries = [(0, 0, 0)] + [(rng.randint(-30, 30), rng.randint(-30, 30), rng.randint(-30, 30)) for _ in range(63)]
        c_flat = [v for t in cells for v in t]
        q_flat = [v for t in queries for v in t]
        c_arr = (ctypes.c_int32 * len(c_flat))(*c_flat)
        q_arr = (ctypes.c_int32 * len(q_flat))(*q_flat)
        out_i = (ctypes.c_int32 * (len(queries) * 4))()
        out_d = (ctypes.c_int32 * (len(queries) * 4))()
        lib.simd_aquifer_voronoi_batch(c_arr, cell_count, q_arr, len(queries), out_i, out_d)
        ref_i, ref_d = ref_aquifer_voronoi(cells, queries)
        assert list(out_i) == ref_i, f"Aquifer idx mismatch (cellCount={cell_count})"
        assert list(out_d) == ref_d, f"Aquifer dist mismatch (cellCount={cell_count})"
    # Also test 12-cell large-coordinate overflow fallback (dist >= 2^27 and signed wrap)
    big_cells = [(i * 5000, (i % 3) * 7000, -i * 6000) for i in range(12)]
    big_queries = [(0, 0, 0), (15000, -10000, 12000), (40000, 40000, 40000), (-30000, 20000, -25000), (1234, 5678, -9012)]
    bc_arr = (ctypes.c_int32 * 36)(*[v for t in big_cells for v in t])
    bq_arr = (ctypes.c_int32 * (len(big_queries) * 3))(*[v for t in big_queries for v in t])
    bo_i = (ctypes.c_int32 * (len(big_queries) * 4))()
    bo_d = (ctypes.c_int32 * (len(big_queries) * 4))()
    lib.simd_aquifer_voronoi_batch(bc_arr, 12, bq_arr, len(big_queries), bo_i, bo_d)
    bref_i, bref_d = ref_aquifer_voronoi(big_cells, big_queries)
    assert list(bo_i) == bref_i and list(bo_d) == bref_d, "Aquifer 12-cell overflow fallback mismatch!"
    print("[PARITY 2/15] simd_aquifer_voronoi_batch       PASS (bit-exact across 12-cell fast path, overflow fallback, ties & tails)")

    # 3. simd_beardifier_volume (all 5 TerrainAdjustment modes + JigsawJunctions)
    beard_kernel = build_beard_kernel()
    bk_arr = (ctypes.c_float * 13824)(*beard_kernel)
    rigids = [
        # (minX, minY, minZ, maxX, maxY, maxZ, groundDelta, adjOrdinal)
        (-2, 58, -3, 3, 66, 2, 1, 0),    # NONE
        (4, 60, 1, 9, 68, 6, 2, 1),      # BURY
        (-5, 55, 2, 1, 63, 7, 1, 2),     # BEARD_THIN
        (1, 56, -4, 6, 65, 1, 2, 3),     # BEARD_BOX
        (-3, 62, -2, 4, 70, 5, 0, 4),    # ENCAPSULATE
    ]
    junctions = [
        (0, 61, 0),
        (5, 64, 4),
        (-4, 59, -1),
    ]
    r_flat = [float(v) for r in rigids for v in r]
    j_flat = [float(v) for j in junctions for v in j]
    r_arr = (ctypes.c_float * len(r_flat))(*r_flat)
    j_arr = (ctypes.c_float * len(j_flat))(*j_flat)
    min_x, min_y, min_z = -8, 48, -7
    nx, ny, nz = 17, 35, 15
    out_b = (ctypes.c_float * (nx * ny * nz))()
    lib.simd_beardifier_volume(
        r_arr, len(rigids), j_arr, len(junctions), bk_arr, min_x, min_y, min_z, nx, ny, nz, out_b
    )
    ref_b = ref_beardifier_volume(rigids, junctions, beard_kernel, min_x, min_y, min_z, nx, ny, nz)
    max_ulp_b = 0
    max_abs_b = 0.0
    nonzero_b = 0
    for k in range(nx * ny * nz):
        if ref_b[k] != 0.0:
            nonzero_b += 1
        ulp = float_ulp_diff(out_b[k], ref_b[k])
        max_ulp_b = max(max_ulp_b, ulp)
        max_abs_b = max(max_abs_b, abs(out_b[k] - ref_b[k]))
        assert ulp <= 1, f"Beardifier mismatch at {k}: got={out_b[k]} ref={ref_b[k]} ulp={ulp}"
    assert nonzero_b > 1000
    print(f"[PARITY 3/15] simd_beardifier_volume           PASS (max_ulp={max_ulp_b}, max_abs={max_abs_b:.2e}, nonzero={nonzero_b})")

    # 4. simd_biome_fiddle_batch (multiple signed 64-bit seeds + coherent X/Y/Z sweeps + random coords)
    grid_coords = [
        (x, y, z)
        for z in range(-4, 6)
        for y in range(60, 70)
        for x in range(-6, 10)
    ] + [
        (x, y, z)
        for x in range(-4, 4)
        for z in range(-2, 4)
        for y in range(-6, 10)
    ]
    coords = [
        (0, 0, 0), (1, 1, 1), (2, 2, 2), (3, 3, 3), (-1, -1, -1), (-2, -2, -2), (-3, -3, -3), (-4, -4, -4),
    ] + grid_coords + [(rng.randint(-5000, 5000), rng.randint(-64, 320), rng.randint(-5000, 5000)) for _ in range(512)]
    c_flat = [v for t in coords for v in t]
    c_arr = (ctypes.c_int32 * len(c_flat))(*c_flat)
    out_q = (ctypes.c_int32 * len(c_flat))()
    for seed in (-7842319481234567891, 0, -1, 0x123456789ABCDEF0, 0x7FFFFFFFFFFFFFFF):
        lib.simd_biome_fiddle_batch(seed, c_arr, len(coords), out_q)
        ref_q = ref_biome_fiddle_batch(seed, coords)
        assert list(out_q) == ref_q, f"BiomeManager fiddle mismatch for seed={seed}"
    print(f"[PARITY 4/15] simd_biome_fiddle_batch          PASS (bit-exact across 5 seeds x {len(coords)} coherent+random coords)")

    # 5. simd_cull_aabb_frustum_fog (real perspective frustum + sph/cyl fog + odd counts)
    # Construct a realistic 6-plane frustum (looking down -Z, ~90 deg FOV, near=0.05, far=256)
    s2 = f32(math.sqrt(0.5))
    planes = [
        f32(s2),  f32(0.0), f32(-s2), f32(0.0),    # left:   x - z >= 0
        f32(-s2), f32(0.0), f32(-s2), f32(0.0),    # right: -x - z >= 0
        f32(0.0), f32(s2),  f32(-s2), f32(0.0),    # bottom: y - z >= 0
        f32(0.0), f32(-s2), f32(-s2), f32(0.0),    # top:   -y - z >= 0
        f32(0.0), f32(0.0), f32(-1.0), f32(-0.05), # near:  -z >= 0.05
        f32(0.0), f32(0.0), f32(1.0), f32(256.0),  # far:    z >= -256
    ]
    planes_arr = (ctypes.c_float * 24)(*planes)
    cam_x, cam_y, cam_z = f32(12.5), f32(64.25), f32(-33.75)
    for count in (1, 3, 4, 31, 32, 33, 37, 259):
        min_xs, min_ys, min_zs = [], [], []
        max_xs, max_ys, max_zs = [], [], []
        for _ in range(count):
            x0 = f32(cam_x + rng.uniform(-220.0, 220.0))
            y0 = f32(cam_y + rng.uniform(-160.0, 160.0))
            z0 = f32(cam_z + rng.uniform(-300.0, 60.0))
            min_xs.append(x0); min_ys.append(y0); min_zs.append(z0)
            max_xs.append(f32(x0 + 16.0)); max_ys.append(f32(y0 + 16.0)); max_zs.append(f32(z0 + 16.0))
        a_minx = (ctypes.c_float * count)(*min_xs)
        a_miny = (ctypes.c_float * count)(*min_ys)
        a_minz = (ctypes.c_float * count)(*min_zs)
        a_maxx = (ctypes.c_float * count)(*max_xs)
        a_maxy = (ctypes.c_float * count)(*max_ys)
        a_maxz = (ctypes.c_float * count)(*max_zs)
        n_words = (count + 31) // 32
        for sph_sq, cyl_sq in ((0.0, 0.0), (140.0**2, 0.0), (0.0, 120.0**2), (160.0**2, 130.0**2)):
            out_m = (ctypes.c_uint32 * n_words)(*([0xDEADBEEF] * n_words))
            lib.simd_cull_aabb_frustum_fog(
                planes_arr, cam_x, cam_y, cam_z, f32(sph_sq), f32(cyl_sq),
                a_minx, a_miny, a_minz, a_maxx, a_maxy, a_maxz, count, out_m
            )
            ref_m = ref_cull_aabb_frustum_fog(
                planes, cam_x, cam_y, cam_z, f32(sph_sq), f32(cyl_sq),
                (min_xs, min_ys, min_zs), (max_xs, max_ys, max_zs)
            )
            assert list(out_m) == ref_m, f"Cull mask mismatch count={count} sph={sph_sq} cyl={cyl_sq}"
    print("[PARITY 5/12] simd_cull_aabb_frustum_fog       PASS (bit-exact across 6 planes, sph/cyl fog & odd tails)")

    # 6. simd_sort_translucent_quads (radix2 + introsort fallback + heavy ties + NaN)
    for qcount in (1, 5, 17, 32, 33, 192, 257, 1025):
        verts = [0.0] * (qcount * 28)
        for q in range(qcount):
            # Include quantized coords to create many exact centroid distance ties
            if q % 5 == 0:
                x0, y0, z0 = float((q % 7) - 3), 62.0, float(((q // 5) % 7) - 3)
            else:
                x0, y0, z0 = rng.uniform(-16, 16), rng.uniform(-16, 16), rng.uniform(-16, 16)
            x2, y2, z2 = x0 + 1.0, y0 + (0.0 if q % 3 == 0 else 1.0), z0 + 1.0
            b = q * 28
            verts[b + 0], verts[b + 1], verts[b + 2] = f32(x0), f32(y0), f32(z0)
            verts[b + 14], verts[b + 15], verts[b + 16] = f32(x2), f32(y2), f32(z2)
        v_arr = (ctypes.c_float * len(verts))(*verts)
        s_dist = (ctypes.c_float * qcount)()
        s_ord = (ctypes.c_uint32 * qcount)()
        out_idx = (ctypes.c_uint32 * (qcount * 6))()
        cx, cy, cz = f32(2.25), f32(63.5), f32(-1.75)
        lib.simd_sort_translucent_quads(v_arr, qcount, cx, cy, cz, s_dist, s_ord, out_idx)
        ref_d, ref_o, ref_idx = ref_sort_translucent_quads(verts, qcount, cx, cy, cz)
        for q in range(qcount):
            assert float_ulp_diff(s_dist[q], ref_d[q]) == 0
        assert list(s_ord) == ref_o, f"Quad sort order mismatch (qcount={qcount})"
        assert list(out_idx) == ref_idx, f"Quad sort index mismatch (qcount={qcount})"
    # Adversarial same-top-16-bit reversed mantissa test (exercises guarded insertion -> introsort fallback)
    adv_n = 400
    adv_verts = [0.0] * (adv_n * 28)
    for q in range(adv_n):
        v = f32(100.0 + q * 1e-4)
        b = q * 28
        adv_verts[b + 0] = v
        adv_verts[b + 14] = v
    av_arr = (ctypes.c_float * len(adv_verts))(*adv_verts)
    as_dist = (ctypes.c_float * adv_n)()
    as_ord = (ctypes.c_uint32 * adv_n)()
    ao_idx = (ctypes.c_uint32 * (adv_n * 6))()
    lib.simd_sort_translucent_quads(av_arr, adv_n, f32(0.0), f32(0.0), f32(0.0), as_dist, as_ord, ao_idx)
    aref_d, aref_o, aref_idx = ref_sort_translucent_quads(adv_verts, adv_n, f32(0.0), f32(0.0), f32(0.0))
    assert list(as_ord) == aref_o and list(ao_idx) == aref_idx, "Adversarial quad sort mismatch!"
    print("[PARITY 6/15] simd_sort_translucent_quads      PASS (bit-exact stable order, radix+fallback & 6-index expansion, N=1..1025)")

    # 6b. simd_sort_centroids (12B packed centroids, u32 mode, u16 mode, NULL outIndices, heavy ties, adversarial)
    for qcount in (1, 3, 4, 5, 17, 32, 33, 192, 257, 520, 601, 1025):
        cents = []
        for q in range(qcount):
            if q % 5 == 0:
                x, y, z = float((q % 7) - 3), 62.0, float(((q // 5) % 7) - 3)
            elif qcount == 601 and q < 450:
                # Same top-16-bit distances to test u16 2N radix -> introsort fallback
                x, y, z = f32(100.0 + q * 1e-4), f32(0.0), f32(0.0)
            else:
                x, y, z = rng.uniform(-16, 16), rng.uniform(-16, 16), rng.uniform(-16, 16)
            cents.extend((f32(x), f32(y), f32(z)))
        c_arr_s = (ctypes.c_float * len(cents))(*cents)
        cx, cy, cz = f32(2.25), f32(63.5), f32(-1.75)
        ref_cd = []
        for q in range(qcount):
            dx = f32(cents[q * 3 + 0] - cx)
            dy = f32(cents[q * 3 + 1] - cy)
            dz = f32(cents[q * 3 + 2] - cz)
            ref_cd.append(f32(f32(f32(dx * dx) + f32(dy * dy)) + f32(dz * dz)))
        ref_co = sorted(range(qcount), key=lambda i: (-ref_cd[i], i))
        ref_cidx32 = []
        ref_cidx16 = []
        for qi in ref_co:
            b = qi * 4
            ref_cidx32.extend((b, b + 1, b + 2, b + 2, b + 3, b))
            ref_cidx16.extend((b & 0xFFFF, (b + 1) & 0xFFFF, (b + 2) & 0xFFFF, (b + 2) & 0xFFFF, (b + 3) & 0xFFFF, b & 0xFFFF))

        # u32 mode
        sd = (ctypes.c_float * qcount)()
        so = (ctypes.c_uint32 * qcount)()
        oi32 = (ctypes.c_uint32 * (qcount * 6))()
        lib.simd_sort_centroids(c_arr_s, qcount, cx, cy, cz, sd, so, oi32, 0)
        for q in range(qcount):
            assert float_ulp_diff(sd[q], ref_cd[q]) == 0
        assert list(so) == ref_co, f"simd_sort_centroids u32 order mismatch N={qcount}"
        assert list(oi32) == ref_cidx32, f"simd_sort_centroids u32 idx mismatch N={qcount}"

        # u16 mode
        sd2 = (ctypes.c_float * qcount)()
        so2 = (ctypes.c_uint32 * qcount)()
        oi16 = (ctypes.c_uint16 * (qcount * 6))()
        lib.simd_sort_centroids(c_arr_s, qcount, cx, cy, cz, sd2, so2, oi16, 1)
        assert list(so2) == ref_co, f"simd_sort_centroids u16 order mismatch N={qcount}"
        assert list(oi16) == ref_cidx16, f"simd_sort_centroids u16 idx mismatch N={qcount}"

        # NULL outIndices (order only)
        so3 = (ctypes.c_uint32 * qcount)()
        lib.simd_sort_centroids(c_arr_s, qcount, cx, cy, cz, sd2, so3, None, 0)
        assert list(so3) == ref_co, f"simd_sort_centroids NULL order mismatch N={qcount}"
    print("[PARITY 14/15] simd_sort_centroids             PASS (bit-exact 12B centroids, u32+u16+NULL, N=1..1025)")

    # 7. simd_mat4_mul_batch (out-of-place + in-place aliasing out==a & out==b)
    mcount = 64
    a_list = [f32(rng.uniform(-10.0, 10.0)) for _ in range(mcount * 16)]
    b_list = [f32(rng.uniform(-10.0, 10.0)) for _ in range(mcount * 16)]
    a_arr = (ctypes.c_float * (mcount * 16))(*a_list)
    b_arr = (ctypes.c_float * (mcount * 16))(*b_list)
    o_arr = (ctypes.c_float * (mcount * 16))()
    lib.simd_mat4_mul_batch(a_arr, b_arr, o_arr, mcount)
    ref_m4 = ref_mat4_mul_batch(a_list, b_list, mcount)
    max_ulp_m4 = 0
    for k in range(mcount * 16):
        ulp = float_ulp_diff(o_arr[k], ref_m4[k])
        max_ulp_m4 = max(max_ulp_m4, ulp)
        assert ulp == 0, f"Mat4 mismatch at {k}: got={o_arr[k]} ref={ref_m4[k]} ulp={ulp}"
    # Aliasing check: out == a and out == b
    a_alias = (ctypes.c_float * (mcount * 16))(*a_list)
    lib.simd_mat4_mul_batch(a_alias, b_arr, a_alias, mcount)
    assert list(a_alias) == ref_m4, "Mat4 in-place aliasing (out==a) failed!"
    b_alias = (ctypes.c_float * (mcount * 16))(*b_list)
    lib.simd_mat4_mul_batch(a_arr, b_alias, b_alias, mcount)
    assert list(b_alias) == ref_m4, "Mat4 in-place aliasing (out==b) failed!"
    print(f"[PARITY 7/12] simd_mat4_mul_batch              PASS (max_ulp={max_ulp_m4}, in-place aliasing verified)")

    # 8. simd_perlin_add_to_volume (3D uniform+mixed cells, non-unit steps, 2D ny==1, negative & wrapped >16.7M coords)
    max_ulp_p = 0
    max_abs_p = 0.0
    perlin_cases = [
        # (minX, minY, minZ, stepX, stepY, stepZ, nx, ny, nz, octaves)
        (-64, -64, -128, 4, 8, 4, 5, 49, 5, [(0.0078125, 0.0078125, 1.0, 0), (0.0625, 0.0625, 0.5, 1), (0.37, 0.63, 0.25, 1)]),
        (-19, -31, 47, 1, 1, 1, 7, 19, 5, [(0.05, 0.08, 0.75, 0), (0.85, 1.35, -0.4, 1)]),
        (-512, 64, 256, 1, 1, 1, 13, 1, 7, [(0.0625, 0.0625, 1.0, 0), (0.45, 0.25, 0.5, 1)]),
        (0, 0, 0, 4, 1, 4, 16, 1, 8, [(0.015625, 0.015625, 1.25, 0), (0.5, 0.5, 0.3, 1)]),
        # Huge coordinates triggering GradientNoise.wrap (> HALF_ROUND_OFF = 16,777,216)
        (20_000_000, -18_000_000, -25_000_000, 3, 5, 7, 5, 11, 3, [(1.25, 1.5, 0.9, 0), (2.1, 0.75, 0.35, 1)]),
        (20_000_000, 0, 20_000_000, 5, 1, 5, 9, 1, 4, [(1.25, 1.0, 0.8, 0)]),
    ]
    for min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, octaves in perlin_cases:
        n_tot = nx * ny * nz
        out_p = (ctypes.c_float * n_tot)()
        ref_p = [0.0] * n_tot
        for xz_sc, y_sc, amp, accum in octaves:
            ox, oy, oz = rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0)
            lib.simd_perlin_add_to_volume(
                perm_arr, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, xz_sc, y_sc, f32(amp), out_p, accum
            )
            ref_perlin_add_to_volume(
                perm_bytes, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, xz_sc, y_sc, f32(amp), ref_p, bool(accum)
            )
        for k in range(n_tot):
            ulp = float_ulp_diff(out_p[k], ref_p[k])
            max_ulp_p = max(max_ulp_p, ulp)
            max_abs_p = max(max_abs_p, abs(out_p[k] - ref_p[k]))
            assert ulp <= 1 and abs(out_p[k] - ref_p[k]) < 1e-6, (
                f"Perlin mismatch at {k}: got={out_p[k]} ref={ref_p[k]} ulp={ulp}"
            )
    print(f"[PARITY 8/12] simd_perlin_add_to_volume        PASS (max_ulp={max_ulp_p}, max_abs={max_abs_p:.2e})")

    # 9. simd_smeared_perlin_add_to_volume (crossing Y=0, multiple fudgeYScale, 3D + 2D ny==1 + wrapped)
    max_ulp_sp = 0
    max_abs_sp = 0.0
    smeared_cases = [
        (-32, -64, -48, 4, 8, 4, 5, 49, 5, 0.5, [(0.015625, 0.03125, 1.0, 0), (0.33, 0.55, 0.45, 1)]),
        (-7, -11, 13, 1, 1, 1, 6, 23, 4, 0.125, [(0.07, 0.19, 0.8, 0), (0.77, 1.15, -0.35, 1)]),
        (-12, 5, 19, 1, 1, 1, 11, 1, 5, 0.25, [(0.11, 0.13, 1.0, 0)]),
        (-12, -5, 19, 2, 1, 2, 9, 1, 4, 2.75, [(0.11, 0.13, 0.65, 0)]),
        (19_000_000, -19_000_000, 21_000_000, 3, 5, 3, 5, 9, 3, 0.375, [(1.3, 1.1, 0.9, 0)]),
    ]
    for min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, fudge_s, octaves in smeared_cases:
        n_tot = nx * ny * nz
        out_sp = (ctypes.c_float * n_tot)()
        ref_sp = [0.0] * n_tot
        for xz_sc, y_sc, amp, accum in octaves:
            ox, oy, oz = rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0)
            lib.simd_smeared_perlin_add_to_volume(
                perm_arr, ox, oy, oz, fudge_s, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, xz_sc, y_sc, f32(amp), out_sp, accum
            )
            ref_perlin_add_to_volume(
                perm_bytes, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, xz_sc, y_sc, f32(amp), ref_sp, bool(accum),
                smeared=True, fudge_y_scale=fudge_s,
            )
        for k in range(n_tot):
            ulp = float_ulp_diff(out_sp[k], ref_sp[k])
            max_ulp_sp = max(max_ulp_sp, ulp)
            max_abs_sp = max(max_abs_sp, abs(out_sp[k] - ref_sp[k]))
            assert ulp <= 1 and abs(out_sp[k] - ref_sp[k]) < 1e-6, (
                f"SmearedPerlin mismatch at {k}: got={out_sp[k]} ref={ref_sp[k]} ulp={ulp}"
            )
    print(f"[PARITY 9/13] simd_smeared_perlin_add_to_vol   PASS (max_ulp={max_ulp_sp}, max_abs={max_abs_sp:.2e})")

    # 9b. simd_perlin_shifted_xz_volume (2D ny==1, 3D col-const ShiftA/ShiftB, 3D Y-varying, wrapped >16.7M)
    max_ulp_sh = 0
    max_abs_sh = 0.0
    shifted_cases = [
        # (minX, minY, minZ, sx, sy, sz, nx, ny, nz, y_varying, octaves: (xzSc, ySc, freq, amp, accum))
        (-64, -64, -128, 4, 8, 4, 5, 49, 5, False, [(0.25, 0.0, 0.015625, 1.0, 0), (0.25, 0.0, 0.0625, 0.5, 1), (0.25, 0.25, 0.37, 0.25, 1)]),
        (-19, -31, 47, 1, 1, 1, 5, 19, 4, True, [(0.25, 0.125, 0.05, 0.8, 0), (0.25, 0.125, 0.85, -0.4, 1)]),
        (-512, 64, 256, 4, 1, 4, 13, 1, 7, False, [(0.25, 0.0, 0.0625, 1.0, 0), (0.25, 0.0, 0.45, 0.5, 1)]),
        (20_000_000, -18_000_000, -25_000_000, 3, 5, 7, 5, 11, 3, False, [(1.25, 1.5, 0.9, 0.75, 0), (1.25, 1.5, 1.7, 0.35, 1)]),
        (20_000_000, -18_000_000, -25_000_000, 3, 5, 7, 5, 9, 3, True, [(1.25, 1.5, 0.9, 0.75, 0)]),
    ]
    for min_x, min_y, min_z, sx, sy, sz, nx, ny, nz, y_vary, octaves in shifted_cases:
        n_tot = nx * ny * nz
        shx_list = [0.0] * n_tot
        shz_list = [0.0] * n_tot
        idx = 0
        for iz in range(nz):
            for ix in range(nx):
                cx = f32(rng.uniform(-4.5, 4.5))
                cz = f32(rng.uniform(-4.5, 4.5))
                for iy in range(ny):
                    if y_vary:
                        shx_list[idx] = f32(rng.uniform(-4.5, 4.5))
                        shz_list[idx] = f32(rng.uniform(-4.5, 4.5))
                    else:
                        shx_list[idx] = cx
                        shz_list[idx] = cz
                    idx += 1
        shx_arr = (ctypes.c_float * n_tot)(*shx_list)
        shz_arr = (ctypes.c_float * n_tot)(*shz_list)
        out_sh = (ctypes.c_float * n_tot)()
        ref_sh = [0.0] * n_tot
        for xz_sc, y_sc, freq, amp, accum in octaves:
            ox, oy, oz = rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0), rng.uniform(0.0, 256.0)
            lib.simd_perlin_shifted_xz_volume(
                perm_arr, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz,
                xz_sc, y_sc, freq, f32(amp), shx_arr, shz_arr, out_sh, accum
            )
            ref_perlin_shifted_xz_volume(
                perm_bytes, ox, oy, oz, min_x, min_y, min_z, sx, sy, sz, nx, ny, nz,
                xz_sc, y_sc, freq, f32(amp), shx_list, shz_list, ref_sh, bool(accum)
            )
        for k in range(n_tot):
            ulp = float_ulp_diff(out_sh[k], ref_sh[k])
            max_ulp_sh = max(max_ulp_sh, ulp)
            max_abs_sh = max(max_abs_sh, abs(out_sh[k] - ref_sh[k]))
            assert ulp == 0, f"ShiftedXZ mismatch at {k} (ny={ny} y_vary={y_vary}): got={out_sh[k]} ref={ref_sh[k]} ulp={ulp}"
    print(f"[PARITY 13/13] simd_perlin_shifted_xz_volume   PASS (max_ulp={max_ulp_sh}, max_abs={max_abs_sh:.2e})")

    # 10. wasm_xxhash32 (official vectors + all edge lengths + lz4-java seed 0x9747b28c)
    empty_buf = (ctypes.c_uint8 * 1)(0)
    assert lib.wasm_xxhash32(empty_buf, 0, 0) == 0x02CC5D05
    abc_buf = (ctypes.c_uint8 * 3)(*b"abc")
    assert lib.wasm_xxhash32(abc_buf, 3, 0) == 0x32D153FF
    for length in (0, 1, 2, 3, 4, 7, 14, 15, 16, 17, 31, 32, 33, 63, 64, 100, 1024, 65536):
        data = bytes(rng.getrandbits(8) for _ in range(length))
        buf = (ctypes.c_uint8 * max(1, length)).from_buffer_copy(data if length else b"\x00")
        for seed in (0, 0x9747B28C, 0xDEADBEEF):
            got = lib.wasm_xxhash32(buf, length, seed)
            exp = ref_xxhash32(data, seed)
            assert got == exp, f"XXHash32 mismatch len={length} seed={seed:#x}: got={got:#x} exp={exp:#x}"
    print("[PARITY 10/12] wasm_xxhash32                   PASS (bit-exact across lengths 0..65536 & seed 0x9747b28c)")

    # 11 & 12. wasm_lz4_compress_block + wasm_lz4_decompress_block + LZ4Block wire framing
    ht = (ctypes.c_int32 * 4096)()
    chunk_like = bytearray()
    for s in range(24):
        chunk_like += b"\x0a\x00\x0bBlockStates\x07\x00\x00\x00\x20"
        chunk_like += bytes([s & 15]) * 256 if s % 3 == 0 else (b"minecraft:stone\x00minecraft:deepslate\x00" * 16)
        chunk_like += bytes((i * 17 + s) & 255 for i in range(64))
    lz4_payloads = [
        ("empty", b""),
        ("1B", b"A"),
        ("5B", b"Hello"),
        ("12B", b"0123456789AB"),
        ("13B", b"0123456789ABC"),
        ("all_zeros_64K", b"\x00" * 65536),
        ("rle_off1_5K", b"Z" * 5000),
        ("rle_off2_4K", b"AB" * 2048),
        ("rle_off3_4K", b"XYZ" * 1500),
        ("rle_off7_4K", b"1234567" * 600),
        ("rle_off15_4K", b"0123456789ABCDE" * 300),
        ("rle_off16_4K", b"0123456789ABCDEF" * 300),
        ("long_literals_1K", bytes((i * 131 + 7) & 255 for i in range(1024))),
        ("long_match_20K", b"minecraft:overworld_chunk_section_palette_" + (b"Q" * 10000) + b"tail_bytes"),
        ("dist_65535_edge", b"ABCD1234EFGH5678" + bytes(rng.getrandbits(8) for _ in range(65519)) + b"ABCD1234EFGH5678tail9"),
        ("chunk_nbt_like", bytes(chunk_like)),
        ("random_incompressible_8K", bytes(rng.getrandbits(8) for _ in range(8192))),
    ]
    for label, data in lz4_payloads:
        n = len(data)
        src_arr = (ctypes.c_uint8 * max(1, n)).from_buffer_copy(data if n else b"\x00")
        max_out = n + (n // 255) + 32
        dst_arr = (ctypes.c_uint8 * max_out)()
        clen = lib.wasm_lz4_compress_block(src_arr, n, dst_arr, max_out, ht)
        if n == 0:
            assert clen == 0
        else:
            assert 0 < clen <= max_out, f"LZ4 compress failed for {label}: clen={clen}"
            comp_bytes = bytes(dst_arr[:clen])
            # Cross-check with independent pure-Python LZ4 block decoder!
            assert ref_lz4_decompress_block(comp_bytes) == data, f"Spec decoder mismatch on {label}"
            # Cross-check with C/WASM decoder!
            dec_arr = (ctypes.c_uint8 * n)()
            dlen = lib.wasm_lz4_decompress_block(dst_arr, clen, dec_arr, n)
            assert dlen == n and bytes(dec_arr) == data, f"C LZ4 decode mismatch on {label}"

    # Verify strict dstCap canary (zero write past dstCap on incompressible data)
    incomp = bytes(rng.getrandbits(8) for _ in range(4096))
    src_incomp = (ctypes.c_uint8 * 4096).from_buffer_copy(incomp)
    canary_dst = (ctypes.c_uint8 * 4128)(*([0xA5] * 4128))
    clen_cap = lib.wasm_lz4_compress_block(src_incomp, 4096, canary_dst, 4095, ht)
    assert clen_cap == 0, f"Expected 0 on incompressible dstCap=n-1, got {clen_cap}"
    assert all(canary_dst[i] == 0xA5 for i in range(4095, 4128)), "LZ4 compress wrote past dstCap!"

    # Verify corrupt/truncated streams cleanly return -1 in wasm_lz4_decompress_block
    bad_streams = [
        b"\xF0",                          # truncated literal length ext
        b"\x50abc",                       # truncated literals
        b"\x10A\x00\x00",                 # zero match offset
        b"\x10A\x05\x00",                 # offset past start of dst
        b"\x10A\x01\x00",                 # valid match of len 4, but dstCap=2
        b"\x1FA\x01\x00",                 # truncated match length ext
    ]
    for bad in bad_streams:
        b_arr = (ctypes.c_uint8 * len(bad)).from_buffer_copy(bad)
        o_arr = (ctypes.c_uint8 * 2)()
        rc = lib.wasm_lz4_decompress_block(b_arr, len(bad), o_arr, 2)
        assert rc == -1, f"Corrupt stream {bad!r} should return -1, got {rc}"

    # Verify multi-block LZ4Block 21-byte wire framing (empty, 1B, multi-64KB mixed LZ4+RAW)
    framed_tests = [
        b"",
        b"X",
        bytes(chunk_like),
        bytes(chunk_like) * 8 + bytes(rng.getrandbits(8) for _ in range(70000)) + (b"\x00" * 50000),
    ]
    for ft in framed_tests:
        encoded = encode_lz4_block_stream(lib, ft, block_size=65536)
        decoded = decode_lz4_block_stream(lib, encoded)
        assert decoded == ft, f"LZ4Block framing round-trip failed (len={len(ft)})"
    print(f"[PARITY 11-12/15] wasm_lz4_compress/decompress PASS (17 payloads + canary + corrupt + multi-block LZ4Block framing)")

    # 15. wasm_inflate (stored, fixed Huffman, dynamic Huffman + deep 15-bit subtables,
    #     zlib/gzip/raw, overlap dist=1..15 & >=16, canary, -2 overflow, -1 corrupt/truncated)
    inf_scratch = (ctypes.c_uint8 * 16384)()

    def call_inflate(comp: bytes, mode: int, cap: int) -> tuple[int, bytes]:
        src_c = (ctypes.c_uint8 * max(1, len(comp)))()
        if comp:
            ctypes.memmove(src_c, comp, len(comp))
        canary_pad = 64
        dst_c = (ctypes.c_uint8 * (cap + canary_pad))(*([0xA5] * (cap + canary_pad)))
        rc = lib.wasm_inflate(src_c, len(comp), dst_c, cap, mode, inf_scratch)
        assert all(dst_c[i] == 0xA5 for i in range(cap, cap + canary_pad)), (
            f"wasm_inflate wrote past dstCap={cap} (mode={mode}, rc={rc})!"
        )
        return rc, bytes(dst_c[: max(0, rc)])

    # Build a rich set of payloads exercising every deflate block type & overlap distance
    skew_hist = bytearray()
    for sym in range(256):
        # Geometric distribution forces deep 12..15-bit Huffman codes (2nd-level subtables!)
        rep = 1 if sym < 200 else (1 << min(12, (sym - 199) // 5))
        skew_hist.extend(bytes([sym]) * rep)
    skew_hist = bytes(skew_hist)

    overlap_payloads = []
    for dist in (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 15, 16, 17, 31, 32, 64, 1000, 32768):
        pat = bytes(((i * 73 + dist * 13) & 255) for i in range(dist))
        # Repeat pattern so deflate emits back-references at exact distance `dist`
        rep_cnt = max(4, (4096 // dist) + 2) if dist < 4096 else 2
        overlap_payloads.append((f"dist_{dist}", (pat * rep_cnt)[: max(dist + 512, 2048)]))

    inflate_payloads = [
        ("empty", b""),
        ("1B", b"Z"),
        ("tiny", b"hello webcraft!"),
        ("zeros_64k", b"\x00" * 65536),
        ("chunk_like", bytes(chunk_like)),
        ("random_16k", bytes(rng.getrandbits(8) for _ in range(16384))),
        ("skew_15bit", skew_hist),
        ("multi_block_130k", bytes(chunk_like) * 4 + bytes(rng.getrandbits(8) for _ in range(70000)) + (b"\x42" * 20000)),
        *overlap_payloads,
    ]

    def compress_raw(data: bytes, level: int = 6, strategy: int = zlib.Z_DEFAULT_STRATEGY) -> bytes:
        co = zlib.compressobj(level=level, method=zlib.DEFLATED, wbits=-15, strategy=strategy)
        return co.compress(data) + co.flush()

    def compress_zlib(data: bytes, level: int = 6, strategy: int = zlib.Z_DEFAULT_STRATEGY) -> bytes:
        co = zlib.compressobj(level=level, method=zlib.DEFLATED, wbits=15, strategy=strategy)
        return co.compress(data) + co.flush()

    def compress_gzip_fancy(data: bytes, level: int = 6) -> bytes:
        # Build RFC 1952 gzip with FEXTRA + FNAME + FCOMMENT + FHCRC flags set!
        raw_d = compress_raw(data, level=level)
        flg = 4 | 8 | 16 | 2  # FEXTRA | FNAME | FCOMMENT | FHCRC
        hdr = bytearray(b"\x1f\x8b\x08" + bytes([flg]) + b"\x00\x00\x00\x00\x00\xff")
        extra = b"WC\x02\x00OK"
        hdr.extend(struct.pack("<H", len(extra)) + extra)
        hdr.extend(b"test.nbt\x00")
        hdr.extend(b"webcraft selfcheck\x00")
        hdr_crc = zlib.crc32(hdr) & 0xFFFF
        hdr.extend(struct.pack("<H", hdr_crc))
        trailer = struct.pack("<II", zlib.crc32(data) & 0xFFFFFFFF, len(data) & 0xFFFFFFFF)
        return bytes(hdr) + raw_d + trailer

    tested_cases = 0
    for name, raw_data in inflate_payloads:
        # 1) zlib default (dynamic/fixed)
        z_def = compress_zlib(raw_data, level=6)
        rc, out = call_inflate(z_def, 0, len(raw_data))
        assert rc == len(raw_data) and out == raw_data, f"wasm_inflate zlib mismatch on {name}: rc={rc}"
        tested_cases += 1

        # 2) raw default
        r_def = compress_raw(raw_data, level=6)
        rc, out = call_inflate(r_def, 2, len(raw_data))
        assert rc == len(raw_data) and out == raw_data, f"wasm_inflate raw mismatch on {name}: rc={rc}"
        tested_cases += 1

        # 3) gzip standard
        g_def = gzip.compress(raw_data, compresslevel=6)
        rc, out = call_inflate(g_def, 1, len(raw_data))
        assert rc == len(raw_data) and out == raw_data, f"wasm_inflate gzip mismatch on {name}: rc={rc}"
        tested_cases += 1

    # Explicitly test stored (level=0), Z_FIXED, Z_HUFFMAN_ONLY, max level=9, and fancy gzip flags
    for name, raw_data in (
        ("empty", b""),
        ("chunk_like", bytes(chunk_like)),
        ("skew_15bit", skew_hist),
        ("random_16k", bytes(rng.getrandbits(8) for _ in range(16384))),
    ):
        for label, comp, mode in (
            ("stored_zlib", compress_zlib(raw_data, level=0), 0),
            ("stored_raw", compress_raw(raw_data, level=0), 2),
            ("fixed_zlib", compress_zlib(raw_data, level=6, strategy=zlib.Z_FIXED), 0),
            ("fixed_raw", compress_raw(raw_data, level=6, strategy=zlib.Z_FIXED), 2),
            ("huff_only", compress_raw(raw_data, level=6, strategy=zlib.Z_HUFFMAN_ONLY), 2),
            ("level9_zlib", compress_zlib(raw_data, level=9), 0),
            ("gzip_fancy", compress_gzip_fancy(raw_data, level=6), 1),
        ):
            rc, out = call_inflate(comp, mode, len(raw_data))
            assert rc == len(raw_data) and out == raw_data, f"wasm_inflate {label} failed on {name}: rc={rc}"
            tested_cases += 1

    # Test -2 (dstCap too small) across stored, fixed, dynamic, and near-boundary caps
    for label, comp, mode, raw_len in (
        ("stored", compress_zlib(bytes(chunk_like), level=0), 0, len(chunk_like)),
        ("fixed", compress_zlib(bytes(chunk_like), level=6, strategy=zlib.Z_FIXED), 0, len(chunk_like)),
        ("dynamic", compress_zlib(bytes(chunk_like), level=6), 0, len(chunk_like)),
        ("small", compress_raw(b"ABCDEFGH" * 20, level=6), 2, 160),
    ):
        for cap in (0, 1, 7, raw_len - 1):
            rc, _ = call_inflate(comp, mode, cap)
            assert rc == -2, f"wasm_inflate expected -2 for {label} cap={cap}/{raw_len}, got {rc}"

    # Test -1 on corrupt headers, bad stored nlen, reserved btype=3, bad dist, and EVERY prefix truncation
    bad_inflate_cases = [
        (b"", 0), (b"", 1), (b"", 2),
        (b"\x78\x9d\x03\x00\x00\x00\x00\x01", 0),        # bad zlib FCHECK
        (b"\x79\x9c\x03\x00\x00\x00\x00\x01", 0),        # bad zlib CM != 8
        (b"\x88\x8b\x03\x00\x00\x00\x00\x01", 0),        # bad zlib CINFO > 7
        (b"\x1f\x8a\x08" + b"\x00" * 16, 1),             # bad gzip magic
        (b"\x1f\x8b\x08\x08" + b"\x00" * 6 + b"nonul" + b"\x00" * 8, 1),  # gzip FNAME missing NUL before trailer
        (b"\x01\x05\x00\x00\x00hello", 2),               # stored block bad nlen
        (b"\x07\x00\x00", 2),                            # reserved btype == 3
        (b"\x03\x00", 99),                               # invalid mode
    ]
    for bad_b, bad_m in bad_inflate_cases:
        rc, _ = call_inflate(bad_b, bad_m, 1024)
        assert rc == -1, f"wasm_inflate corrupt case ({bad_b!r}, mode={bad_m}) expected -1, got {rc}"

    # Truncation sweep: every prefix of dynamic raw deflate stream must return -1
    trunc_src = compress_raw(b"Minecraft 26.3 Webcraft SIMD inflate truncation test! " * 8, level=6)
    for cut in range(len(trunc_src)):
        rc, _ = call_inflate(trunc_src[:cut], 2, 2048)
        assert rc == -1, f"wasm_inflate truncated raw stream at cut={cut}/{len(trunc_src)} returned {rc}"
    # Truncated zlib/gzip streams
    trunc_z = compress_zlib(b"Minecraft zlib test " * 10, level=6)
    for cut in range(len(trunc_z) - 4):
        rc, _ = call_inflate(trunc_z[:cut], 0, 2048)
        assert rc == -1, f"wasm_inflate truncated zlib at cut={cut} returned {rc}"
    trunc_g = compress_gzip_fancy(b"Minecraft gzip test " * 10, level=6)
    for cut in range(len(trunc_g) - 8):
        rc, _ = call_inflate(trunc_g[:cut], 1, 2048)
        assert rc == -1, f"wasm_inflate truncated gzip at cut={cut} returned {rc}"

    print(f"[PARITY 15/15] wasm_inflate                    PASS ({tested_cases} valid + overlap dist=1..32768 + fancy gzip + canary + -2 + {len(trunc_src)+len(trunc_z)+len(trunc_g)} corrupt/trunc)")


def run_benchmarks(lib: ctypes.CDLL) -> None:
    rng = random.Random(42)
    print("\n[THROUGHPUT BENCHMARKS - Native x86_64 C/SIMD]")

    # 1. ImprovedNoise: full 16x384x16 chunk volume = 98,304 samples
    perm_arr = (ctypes.c_uint8 * 256)(*range(256))
    n_noise = 16 * 384 * 16
    out_n = (ctypes.c_float * n_noise)()
    iters = 20
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_improved_noise_batch(
            perm_arr, 13.7, 42.3, 91.1, 0.0, -64.0, 0.0, 1.0, 1.0, 1.0, 16, 384, 16, 0.0625, 1.0, out_n, 0
        )
    dt = time.perf_counter() - t0
    print(f"  1. simd_improved_noise_batch   (16x384x16): {dt / iters * 1e3:6.3f} ms/chunk  ({n_noise * iters / dt / 1e6:6.1f} M samples/s)")

    # 2. Aquifer Voronoi: 12-cell stencil x 32,768 blocks
    cells12 = (ctypes.c_int32 * 36)(*[rng.randint(-20, 20) for _ in range(36)])
    n_aq = 32768
    q_aq = (ctypes.c_int32 * (n_aq * 3))(*[rng.randint(-16, 16) for _ in range(n_aq * 3)])
    oi = (ctypes.c_int32 * (n_aq * 4))()
    od = (ctypes.c_int32 * (n_aq * 4))()
    iters = 50
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_aquifer_voronoi_batch(cells12, 12, q_aq, n_aq, oi, od)
    dt = time.perf_counter() - t0
    print(f"  2. simd_aquifer_voronoi_batch  (32K x 12c): {dt / iters * 1e3:6.3f} ms/batch  ({n_aq * iters / dt / 1e6:6.1f} M blocks/s)")

    # 3. Beardifier: 16x64x16 volume, 8 rigids + 4 junctions
    bk_arr = (ctypes.c_float * 13824)(*build_beard_kernel())
    r_flat = []
    for i in range(8):
        r_flat.extend([float(i), 56.0, float(i), float(i + 6), 66.0, float(i + 6), 1.0, float((i % 4) + 1)])
    j_flat = [4.0, 60.0, 4.0, 10.0, 62.0, 8.0, 6.0, 58.0, 12.0, 12.0, 64.0, 4.0]
    r_arr = (ctypes.c_float * len(r_flat))(*r_flat)
    j_arr = (ctypes.c_float * len(j_flat))(*j_flat)
    n_beard = 16 * 64 * 16
    out_b = (ctypes.c_float * n_beard)()
    iters = 50
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_beardifier_volume(r_arr, 8, j_arr, 4, bk_arr, 0, 40, 0, 16, 64, 16, out_b)
    dt = time.perf_counter() - t0
    print(f"  3. simd_beardifier_volume      (16x64x16) : {dt / iters * 1e3:6.3f} ms/vol    ({n_beard * iters / dt / 1e6:6.1f} M voxels/s)")

    # 4. BiomeManager fiddle: 16,384 block queries
    n_bio = 16384
    c_bio = (ctypes.c_int32 * (n_bio * 3))(*[rng.randint(-1000, 1000) for _ in range(n_bio * 3)])
    o_bio = (ctypes.c_int32 * (n_bio * 3))()
    iters = 30
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_biome_fiddle_batch(-1234567890123456789, c_bio, n_bio, o_bio)
    dt = time.perf_counter() - t0
    print(f"  4. simd_biome_fiddle_batch     (16K blks) : {dt / iters * 1e3:6.3f} ms/batch  ({n_bio * iters / dt / 1e6:6.1f} M blocks/s)")

    # 5. Frustum + Fog cull: 4,096 chunk sections
    n_cull = 4096
    s2 = f32(math.sqrt(0.5))
    planes_arr = (ctypes.c_float * 24)(
        s2, 0, -s2, 0, -s2, 0, -s2, 0, 0, s2, -s2, 0, 0, -s2, -s2, 0, 0, 0, -1, -0.05, 0, 0, 1, 256
    )
    minx = (ctypes.c_float * n_cull)(*[rng.uniform(-200, 200) for _ in range(n_cull)])
    miny = (ctypes.c_float * n_cull)(*[rng.uniform(-64, 256) for _ in range(n_cull)])
    minz = (ctypes.c_float * n_cull)(*[rng.uniform(-256, 64) for _ in range(n_cull)])
    maxx = (ctypes.c_float * n_cull)(*[minx[i] + 16.0 for i in range(n_cull)])
    maxy = (ctypes.c_float * n_cull)(*[miny[i] + 16.0 for i in range(n_cull)])
    maxz = (ctypes.c_float * n_cull)(*[minz[i] + 16.0 for i in range(n_cull)])
    mask = (ctypes.c_uint32 * (n_cull // 32))()
    iters = 2000
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_cull_aabb_frustum_fog(planes_arr, 0.0, 64.0, 0.0, 192.0**2, 160.0**2, minx, miny, minz, maxx, maxy, maxz, n_cull, mask)
    dt = time.perf_counter() - t0
    print(f"  5. simd_cull_aabb_frustum_fog  (4K boxes) : {dt / iters * 1e6:6.1f} us/frame  ({n_cull * iters / dt / 1e6:6.1f} M boxes/s)")

    # 6. Translucent quad sort & centroid sort: 4,096 quads
    n_q = 4096
    verts = (ctypes.c_float * (n_q * 28))(*[rng.uniform(-16, 16) for _ in range(n_q * 28)])
    cents = (ctypes.c_float * (n_q * 3))(*[rng.uniform(-16, 16) for _ in range(n_q * 3)])
    sd = (ctypes.c_float * n_q)()
    so = (ctypes.c_uint32 * n_q)()
    oi_q = (ctypes.c_uint32 * (n_q * 6))()
    oi_q16 = (ctypes.c_uint16 * (n_q * 6))()
    iters = 50
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_sort_translucent_quads(verts, n_q, 8.0, 8.0, 8.0, sd, so, oi_q)
    dt = time.perf_counter() - t0
    print(f"  6. simd_sort_translucent_quads (4K quads) : {dt / iters * 1e3:6.3f} ms/sort   ({n_q * iters / dt / 1e6:6.2f} M quads/s)")

    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_sort_centroids(cents, n_q, 8.0, 8.0, 8.0, sd, so, oi_q16, 1)
    dt = time.perf_counter() - t0
    print(f" 6b. simd_sort_centroids u16     (4K quads) : {dt / iters * 1e3:6.3f} ms/sort   ({n_q * iters / dt / 1e6:6.2f} M quads/s)")

    # 7. Mat4 batch multiply: 4,096 transforms
    n_m = 4096
    ma = (ctypes.c_float * (n_m * 16))(*[rng.uniform(-2, 2) for _ in range(n_m * 16)])
    mb = (ctypes.c_float * (n_m * 16))(*[rng.uniform(-2, 2) for _ in range(n_m * 16)])
    mo = (ctypes.c_float * (n_m * 16))()
    iters = 1000
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_mat4_mul_batch(ma, mb, mo, n_m)
    dt = time.perf_counter() - t0
    print(f"  7. simd_mat4_mul_batch         (4K mat4s) : {dt / iters * 1e6:6.1f} us/batch  ({n_m * iters / dt / 1e6:6.1f} M mat4/s)")

    # 8. PerlinNoise.addToVolume: 5x49x5 noise cell grid (1,225) & 16x384x16 chunk (98,304)
    n_p_cell = 5 * 49 * 5
    out_pc = (ctypes.c_float * n_p_cell)()
    iters = 500
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_perlin_add_to_volume(
            perm_arr, 13.7, 42.3, 91.1, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.015625, 0.015625, f32(0.5), out_pc, 0
        )
    dt = time.perf_counter() - t0
    print(f"  8a. simd_perlin_add_to_volume  (5x49x5)   : {dt / iters * 1e6:6.1f} us/oct    ({n_p_cell * iters / dt / 1e6:6.1f} M samples/s)")

    out_pfull = (ctypes.c_float * n_noise)()
    iters = 40
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_perlin_add_to_volume(
            perm_arr, 13.7, 42.3, 91.1, 0, -64, 0, 1, 1, 1, 16, 384, 16, 0.0625, 0.0625, f32(0.5), out_pfull, 0
        )
    dt = time.perf_counter() - t0
    print(f"  8b. simd_perlin_add_to_volume  (16x384x16): {dt / iters * 1e3:6.3f} ms/chunk  ({n_noise * iters / dt / 1e6:6.1f} M samples/s)")

    # 9. SmearedPerlinNoise.addToVolume: 5x49x5
    iters = 500
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_smeared_perlin_add_to_volume(
            perm_arr, 13.7, 42.3, 91.1, 0.5, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.015625, 0.015625, f32(0.5), out_pc, 0
        )
    dt = time.perf_counter() - t0
    print(f"  9. simd_smeared_perlin_vol     (5x49x5)   : {dt / iters * 1e6:6.1f} us/oct    ({n_p_cell * iters / dt / 1e6:6.1f} M samples/s)")

    # 10-12. XXHash32 + LZ4 compress/decompress + Inflate on 64 KB chunk-like NBT payload
    chunk_64k = bytearray()
    while len(chunk_64k) < 65536:
        chunk_64k += b"\x0a\x00\x0cblock_states\x09\x00\x07palette\x00\x00\x00\x04minecraft:air\x00minecraft:stone\x00"
        chunk_64k += b"\x00" * 192
        chunk_64k += b"minecraft:deepslate\x00" * 6
        chunk_64k += bytes((i * 29 + len(chunk_64k)) & 255 for i in range(48))
    chunk_64k = bytes(chunk_64k[:65536])
    src_64k = (ctypes.c_uint8 * 65536).from_buffer_copy(chunk_64k)
    dst_64k = (ctypes.c_uint8 * 70000)()
    dec_64k = (ctypes.c_uint8 * 65536)()
    ht = (ctypes.c_int32 * 4096)()

    iters = 2000
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.wasm_xxhash32(src_64k, 65536, 0x9747B28C)
    dt = time.perf_counter() - t0
    print(f" 10. wasm_xxhash32               (64 KB)    : {dt / iters * 1e6:6.1f} us/blk    ({65536 * iters / dt / 1e6:6.1f} MB/s)")

    iters = 500
    t0 = time.perf_counter()
    clen = 0
    for _ in range(iters):
        clen = lib.wasm_lz4_compress_block(src_64k, 65536, dst_64k, 65535, ht)
    dt = time.perf_counter() - t0
    print(f" 11. wasm_lz4_compress_block     (64 KB->{clen:,}B): {dt / iters * 1e6:6.1f} us/blk    ({65536 * iters / dt / 1e6:6.1f} MB/s)")

    iters = 1000
    t0 = time.perf_counter()
    for _ in range(iters):
        dlen = lib.wasm_lz4_decompress_block(dst_64k, clen, dec_64k, 65536)
    dt = time.perf_counter() - t0
    assert dlen == 65536 and bytes(dec_64k) == chunk_64k
    print(f" 12. wasm_lz4_decompress_block   (64 KB)    : {dt / iters * 1e6:6.1f} us/blk    ({65536 * iters / dt / 1e6:6.1f} MB/s)")

    # 13. simd_perlin_shifted_xz_volume: 5x49x5 col-const ShiftA/ShiftB
    shx_c = (ctypes.c_float * n_p_cell)()
    shz_c = (ctypes.c_float * n_p_cell)()
    for iz in range(5):
        for ix in range(5):
            vx = f32(rng.uniform(-4.0, 4.0))
            vz = f32(rng.uniform(-4.0, 4.0))
            base = (iz * 5 + ix) * 49
            for iy in range(49):
                shx_c[base + iy] = vx
                shz_c[base + iy] = vz
    iters = 500
    t0 = time.perf_counter()
    for _ in range(iters):
        lib.simd_perlin_shifted_xz_volume(
            perm_arr, 13.7, 42.3, 91.1, 0, -64, 0, 4, 8, 4, 5, 49, 5,
            0.25, 0.0, 0.015625, f32(0.5), shx_c, shz_c, out_pc, 0
        )
    dt = time.perf_counter() - t0
    print(f" 13. simd_perlin_shifted_xz_vol  (5x49x5)   : {dt / iters * 1e6:6.1f} us/oct    ({n_p_cell * iters / dt / 1e6:6.1f} M samples/s)")

    # 15. wasm_inflate: 64 KB zlib chunk NBT
    z_64k = zlib.compress(chunk_64k, level=6)
    z_arr = (ctypes.c_uint8 * len(z_64k)).from_buffer_copy(z_64k)
    inf_sc = (ctypes.c_uint8 * 16384)()
    iters = 1000
    t0 = time.perf_counter()
    for _ in range(iters):
        ilen = lib.wasm_inflate(z_arr, len(z_64k), dec_64k, 65536, 0, inf_sc)
    dt = time.perf_counter() - t0
    assert ilen == 65536 and bytes(dec_64k) == chunk_64k
    print(f" 15. wasm_inflate zlib           (64 KB)    : {dt / iters * 1e6:6.1f} us/blk    ({65536 * iters / dt / 1e6:6.1f} MB/s)")


def run_node_wasm_check(wasm_path: Path, lib: ctypes.CDLL) -> None:
    node = shutil.which("node")
    if not node:
        print("\n[NODE V8 WASM-SIMD128 CHECK] skipped (node not on PATH)")
        return
    # Prepare deterministic test vectors from native C to cross-check live V8 WASM execution
    rng = random.Random(998877)
    perm_list = list(range(256))
    rng.shuffle(perm_list)
    perm_arr = (ctypes.c_uint8 * 256)(*perm_list)

    nx, ny, nz = 5, 49, 5
    ntot = nx * ny * nz
    nat_perlin = (ctypes.c_float * ntot)()
    lib.simd_perlin_add_to_volume(
        perm_arr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, nx, ny, nz, 0.03125, 0.0625, f32(0.75), nat_perlin, 0
    )
    nat_smeared = (ctypes.c_float * ntot)()
    lib.simd_smeared_perlin_add_to_volume(
        perm_arr, 17.25, 88.5, 193.75, 0.5, -32, -64, 48, 4, 8, 4, nx, ny, nz, 0.03125, 0.0625, f32(0.75), nat_smeared, 0
    )
    shx_list = [0.0] * ntot
    shz_list = [0.0] * ntot
    for iz in range(nz):
        for ix in range(nx):
            vx = f32(rng.uniform(-4.0, 4.0))
            vz = f32(rng.uniform(-4.0, 4.0))
            base = (iz * nx + ix) * ny
            for iy in range(ny):
                shx_list[base + iy] = vx
                shz_list[base + iy] = vz
    shx_arr = (ctypes.c_float * ntot)(*shx_list)
    shz_arr = (ctypes.c_float * ntot)(*shz_list)
    nat_shifted = (ctypes.c_float * ntot)()
    lib.simd_perlin_shifted_xz_volume(
        perm_arr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, nx, ny, nz,
        0.25, 0.125, 0.03125, f32(0.75), shx_arr, shz_arr, nat_shifted, 0
    )
    shx_var_list = [f32(rng.uniform(-4.0, 4.0)) for _ in range(ntot)]
    shz_var_list = [f32(rng.uniform(-4.0, 4.0)) for _ in range(ntot)]
    shx_var_arr = (ctypes.c_float * ntot)(*shx_var_list)
    shz_var_arr = (ctypes.c_float * ntot)(*shz_var_list)
    nat_shifted_var = (ctypes.c_float * ntot)()
    lib.simd_perlin_shifted_xz_volume(
        perm_arr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, nx, ny, nz,
        0.25, 0.125, 0.03125, f32(0.75), shx_var_arr, shz_var_arr, nat_shifted_var, 0
    )
    n2d = 5 * 1 * 5
    nat_shifted_2d = (ctypes.c_float * n2d)()
    lib.simd_perlin_shifted_xz_volume(
        perm_arr, 17.25, 88.5, 193.75, -32, 0, 48, 4, 1, 4, 5, 1, 5,
        0.25, 0.0, 0.03125, f32(0.75), shx_var_arr, shz_var_arr, nat_shifted_2d, 0
    )
    chunk_64k = bytearray()
    while len(chunk_64k) < 65536:
        chunk_64k += b"\x0a\x00\x0cblock_states\x09\x00\x07palette\x00\x00\x00\x04minecraft:air\x00minecraft:stone\x00"
        chunk_64k += b"\x00" * 192
        chunk_64k += b"minecraft:deepslate\x00" * 6
        chunk_64k += bytes((i * 29 + len(chunk_64k)) & 255 for i in range(48))
    chunk_64k = bytes(chunk_64k[:65536])
    src_64k = (ctypes.c_uint8 * 65536).from_buffer_copy(chunk_64k)
    nat_hash = lib.wasm_xxhash32(src_64k, 65536, 0x9747B28C)
    z_64k = zlib.compress(chunk_64k, level=6)
    g_64k = gzip.compress(chunk_64k, compresslevel=6)
    co_r = zlib.compressobj(level=6, method=zlib.DEFLATED, wbits=-15)
    r_64k = co_r.compress(chunk_64k) + co_r.flush()

    # Centroid sort parity vector (600 quads, u16 mode)
    c_n = 600
    c_list = [f32(rng.uniform(-32.0, 32.0)) for _ in range(c_n * 3)]
    c_arr_v8 = (ctypes.c_float * (c_n * 3))(*c_list)
    c_sd = (ctypes.c_float * c_n)()
    c_so = (ctypes.c_uint32 * c_n)()
    c_oi16 = (ctypes.c_uint16 * (c_n * 6))()
    lib.simd_sort_centroids(c_arr_v8, c_n, f32(1.5), f32(2.5), f32(-3.5), c_sd, c_so, c_oi16, 1)

    js_script = r"""
const fs = require('fs');
const { performance } = require('perf_hooks');
const wasmBytes = fs.readFileSync(process.argv[2]);
const expected = JSON.parse(fs.readFileSync(process.argv[3], 'utf8'));
const mem = new WebAssembly.Memory({ initial: 64 });
const inst = new WebAssembly.Instance(new WebAssembly.Module(wasmBytes), { env: { memory: mem } });
const ex = inst.exports;
ex.simd_set_scratch(4096);

const u8 = new Uint8Array(mem.buffer);
const u16v = new Uint16Array(mem.buffer);
const u32v = new Uint32Array(mem.buffer);
const f32v = new Float32Array(mem.buffer);

const permPtr = 8192;
const outPtr = 16384;
const shxPtr = 32768;
const shzPtr = 49152;
for (let i = 0; i < 256; i++) u8[permPtr + i] = expected.perm[i];

// 1. Perlin parity + bench
ex.simd_perlin_add_to_volume(permPtr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, 5, 49, 5, 0.03125, 0.0625, 0.75, outPtr, 0);
let maxDiffP = 0;
for (let i = 0; i < expected.perlin.length; i++) {
  const d = Math.abs(f32v[(outPtr >> 2) + i] - expected.perlin[i]);
  if (d > maxDiffP) maxDiffP = d;
}
if (maxDiffP !== 0) throw new Error('WASM Perlin != native: maxDiff=' + maxDiffP);

// 2. SmearedPerlin parity
ex.simd_smeared_perlin_add_to_volume(permPtr, 17.25, 88.5, 193.75, 0.5, -32, -64, 48, 4, 8, 4, 5, 49, 5, 0.03125, 0.0625, 0.75, outPtr, 0);
let maxDiffSP = 0;
for (let i = 0; i < expected.smeared.length; i++) {
  const d = Math.abs(f32v[(outPtr >> 2) + i] - expected.smeared[i]);
  if (d > maxDiffSP) maxDiffSP = d;
}
if (maxDiffSP !== 0) throw new Error('WASM SmearedPerlin != native: maxDiff=' + maxDiffSP);

// 2b. ShiftedXzPerlin parity (col-const 3D, Y-varying 3D, 2D ny==1)
for (let i = 0; i < expected.shx.length; i++) {
  f32v[(shxPtr >> 2) + i] = expected.shx[i];
  f32v[(shzPtr >> 2) + i] = expected.shz[i];
}
ex.simd_perlin_shifted_xz_volume(permPtr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, 5, 49, 5, 0.25, 0.125, 0.03125, 0.75, shxPtr, shzPtr, outPtr, 0);
for (let i = 0; i < expected.shifted.length; i++) {
  if (f32v[(outPtr >> 2) + i] !== expected.shifted[i]) {
    throw new Error('WASM ShiftedXz col-const != native at ' + i + ': ' + f32v[(outPtr >> 2) + i] + ' != ' + expected.shifted[i]);
  }
}
for (let i = 0; i < expected.shxVar.length; i++) {
  f32v[(shxPtr >> 2) + i] = expected.shxVar[i];
  f32v[(shzPtr >> 2) + i] = expected.shzVar[i];
}
ex.simd_perlin_shifted_xz_volume(permPtr, 17.25, 88.5, 193.75, -32, -64, 48, 4, 8, 4, 5, 49, 5, 0.25, 0.125, 0.03125, 0.75, shxPtr, shzPtr, outPtr, 0);
for (let i = 0; i < expected.shiftedVar.length; i++) {
  if (f32v[(outPtr >> 2) + i] !== expected.shiftedVar[i]) {
    throw new Error('WASM ShiftedXz Y-varying != native at ' + i);
  }
}
ex.simd_perlin_shifted_xz_volume(permPtr, 17.25, 88.5, 193.75, -32, 0, 48, 4, 1, 4, 5, 1, 5, 0.25, 0.0, 0.03125, 0.75, shxPtr, shzPtr, outPtr, 0);
for (let i = 0; i < expected.shifted2d.length; i++) {
  if (f32v[(outPtr >> 2) + i] !== expected.shifted2d[i]) {
    throw new Error('WASM ShiftedXz 2D != native at ' + i);
  }
}

// 3. XXHash32 + LZ4 + Inflate parity
const srcPtr = 65536 * 8;
const dstPtr = 65536 * 10;
const decPtr = 65536 * 12;
const htPtr  = 65536 * 14;
const infScratchPtr = 65536 * 16;
const chunkBytes = Buffer.from(expected.chunkB64, 'base64');
u8.set(chunkBytes, srcPtr);
const h = ex.wasm_xxhash32(srcPtr, chunkBytes.length, 0x9747b28c) >>> 0;
if (h !== expected.hash) throw new Error('WASM XXHash32 != native: ' + h + ' != ' + expected.hash);
const clen = ex.wasm_lz4_compress_block(srcPtr, chunkBytes.length, dstPtr, chunkBytes.length - 1, htPtr);
if (clen <= 0 || clen >= chunkBytes.length) throw new Error('WASM LZ4 compress bad len: ' + clen);
const dlen = ex.wasm_lz4_decompress_block(dstPtr, clen, decPtr, chunkBytes.length);
if (dlen !== chunkBytes.length) throw new Error('WASM LZ4 decompress bad len: ' + dlen);
for (let i = 0; i < chunkBytes.length; i++) {
  if (u8[decPtr + i] !== chunkBytes[i]) throw new Error('WASM LZ4 mismatch at ' + i);
}

// 4. wasm_inflate parity (zlib, gzip, raw)
for (const [label, b64, mode] of [
  ['zlib', expected.z64kB64, 0],
  ['gzip', expected.g64kB64, 1],
  ['raw',  expected.r64kB64, 2],
]) {
  const zb = Buffer.from(b64, 'base64');
  u8.set(zb, srcPtr);
  const ilen = ex.wasm_inflate(srcPtr, zb.length, decPtr, chunkBytes.length, mode, infScratchPtr);
  if (ilen !== chunkBytes.length) throw new Error('WASM inflate ' + label + ' bad len: ' + ilen);
  for (let i = 0; i < chunkBytes.length; i++) {
    if (u8[decPtr + i] !== chunkBytes[i]) throw new Error('WASM inflate ' + label + ' mismatch at ' + i);
  }
}

// 5. simd_sort_centroids parity (u16 mode)
const cPtr = 65536 * 18;
const cDistPtr = 65536 * 19;
const cOrdPtr = 65536 * 20;
const cOutPtr = 65536 * 21;
for (let i = 0; i < expected.centroids.length; i++) f32v[(cPtr >> 2) + i] = expected.centroids[i];
ex.simd_sort_centroids(cPtr, expected.centroidCount, 1.5, 2.5, -3.5, cDistPtr, cOrdPtr, cOutPtr, 1);
for (let i = 0; i < expected.centroidCount; i++) {
  if (u32v[(cOrdPtr >> 2) + i] !== expected.centroidOrder[i]) {
    throw new Error('WASM simd_sort_centroids order mismatch at ' + i);
  }
}
for (let i = 0; i < expected.centroidIdx16.length; i++) {
  if (u16v[(cOutPtr >> 1) + i] !== expected.centroidIdx16[i]) {
    throw new Error('WASM simd_sort_centroids u16 idx mismatch at ' + i);
  }
}

// Benchmarks inside real V8 WASM-SIMD128
let t0 = performance.now();
for (let i = 0; i < 40; i++) {
  ex.simd_perlin_add_to_volume(permPtr, 13.7, 42.3, 91.1, 0, -64, 0, 1, 1, 1, 16, 384, 16, 0.0625, 0.0625, 0.5, outPtr, 0);
}
const dtPerlinChunk = (performance.now() - t0) / 40;

t0 = performance.now();
for (let i = 0; i < 500; i++) {
  ex.simd_perlin_add_to_volume(permPtr, 13.7, 42.3, 91.1, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.015625, 0.015625, 0.5, outPtr, 0);
}
const dtPerlinCell = (performance.now() - t0) * 1000 / 500;

for (let i = 0; i < expected.shx.length; i++) {
  f32v[(shxPtr >> 2) + i] = expected.shx[i];
  f32v[(shzPtr >> 2) + i] = expected.shz[i];
}
t0 = performance.now();
for (let i = 0; i < 500; i++) {
  ex.simd_perlin_shifted_xz_volume(permPtr, 13.7, 42.3, 91.1, 0, -64, 0, 4, 8, 4, 5, 49, 5, 0.25, 0.0, 0.015625, 0.5, shxPtr, shzPtr, outPtr, 0);
}
const dtShiftedCell = (performance.now() - t0) * 1000 / 500;

u8.set(chunkBytes, srcPtr);
t0 = performance.now();
for (let i = 0; i < 1000; i++) ex.wasm_xxhash32(srcPtr, 65536, 0x9747b28c);
const dtXxh = (performance.now() - t0) * 1000 / 1000;

t0 = performance.now();
for (let i = 0; i < 300; i++) ex.wasm_lz4_compress_block(srcPtr, 65536, dstPtr, 65535, htPtr);
const dtComp = (performance.now() - t0) * 1000 / 300;

t0 = performance.now();
for (let i = 0; i < 600; i++) ex.wasm_lz4_decompress_block(dstPtr, clen, decPtr, 65536);
const dtDec = (performance.now() - t0) * 1000 / 600;

const zb64 = Buffer.from(expected.z64kB64, 'base64');
u8.set(zb64, srcPtr);
for (let w = 0; w < 50; w++) ex.wasm_inflate(srcPtr, zb64.length, decPtr, 65536, 0, infScratchPtr);
t0 = performance.now();
for (let i = 0; i < 500; i++) ex.wasm_inflate(srcPtr, zb64.length, decPtr, 65536, 0, infScratchPtr);
const dtInf = (performance.now() - t0) * 1000 / 500;

console.log('[NODE V8 WASM-SIMD128 CHECK] PASS (bit-exact parity with native C across Perlin, SmearedPerlin, ShiftedXzPerlin, XXHash32, LZ4, Inflate, SortCentroids)');
console.log(`  V8 simd_perlin_add_to_volume (5x49x5)    : ${dtPerlinCell.toFixed(1)} us/oct  (${(1225 / (dtPerlinCell * 1e-6) / 1e6).toFixed(1)} M samples/s)`);
console.log(`  V8 simd_perlin_add_to_volume (16x384x16) : ${dtPerlinChunk.toFixed(3)} ms/chunk (${(98304 / (dtPerlinChunk * 1e-3) / 1e6).toFixed(1)} M samples/s)`);
console.log(`  V8 simd_perlin_shifted_xz    (5x49x5)    : ${dtShiftedCell.toFixed(1)} us/oct  (${(1225 / (dtShiftedCell * 1e-6) / 1e6).toFixed(1)} M samples/s)`);
console.log(`  V8 wasm_xxhash32             (64 KB)     : ${dtXxh.toFixed(1)} us/blk  (${(65536 / (dtXxh * 1e-6) / 1e6).toFixed(1)} MB/s)`);
console.log(`  V8 wasm_lz4_compress_block   (64KB->${clen}B): ${dtComp.toFixed(1)} us/blk  (${(65536 / (dtComp * 1e-6) / 1e6).toFixed(1)} MB/s)`);
console.log(`  V8 wasm_lz4_decompress_block (64 KB)     : ${dtDec.toFixed(1)} us/blk  (${(65536 / (dtDec * 1e-6) / 1e6).toFixed(1)} MB/s)`);
console.log(`  V8 wasm_inflate zlib         (64 KB)     : ${dtInf.toFixed(1)} us/blk  (${(65536 / (dtInf * 1e-6) / 1e6).toFixed(1)} MB/s)`);
"""
    import base64
    payload_path = wasm_path.parent / "node_expected.json"
    script_path = wasm_path.parent / "node_check.js"
    payload_path.write_text(json.dumps({
        "perm": perm_list,
        "perlin": [nat_perlin[i] for i in range(ntot)],
        "smeared": [nat_smeared[i] for i in range(ntot)],
        "shx": shx_list,
        "shz": shz_list,
        "shifted": [nat_shifted[i] for i in range(ntot)],
        "shxVar": shx_var_list,
        "shzVar": shz_var_list,
        "shiftedVar": [nat_shifted_var[i] for i in range(ntot)],
        "shifted2d": [nat_shifted_2d[i] for i in range(n2d)],
        "chunkB64": base64.b64encode(chunk_64k).decode("ascii"),
        "hash": nat_hash,
        "z64kB64": base64.b64encode(z_64k).decode("ascii"),
        "g64kB64": base64.b64encode(g_64k).decode("ascii"),
        "r64kB64": base64.b64encode(r_64k).decode("ascii"),
        "centroidCount": c_n,
        "centroids": c_list,
        "centroidOrder": [c_so[i] for i in range(c_n)],
        "centroidIdx16": [c_oi16[i] for i in range(c_n * 6)],
    }), encoding="utf-8")
    script_path.write_text(js_script, encoding="utf-8")
    print()
    subprocess.run([node, str(script_path), str(wasm_path), str(payload_path)], check=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--clang", default=None, help="Compiler binary (clang-21, clang, or zig)")
    args = parser.parse_args(argv)
    assert C_SRC.is_file(), f"Missing {C_SRC}"
    with tempfile.TemporaryDirectory(prefix="simd-kernels-check-", ignore_cleanup_errors=True) as tmpdir:
        tmp = Path(tmpdir)
        wasm_path, wasm_size, _ = verify_wasm_build(tmp, clang_arg=args.clang)
        lib = build_and_load_native(tmp, clang_arg=args.clang)
        try:
            run_parity_tests(lib)
            run_benchmarks(lib)
            run_node_wasm_check(wasm_path, lib)
        finally:
            if sys.platform == "win32":
                try:
                    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
                    kernel32.FreeLibrary.argtypes = [ctypes.c_void_p]
                    kernel32.FreeLibrary(ctypes.c_void_p(lib._handle))
                except Exception:
                    pass
    print(f"\nALL_15_WASM_SIMD_KERNELS_PASS wasm_bytes={wasm_size}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
