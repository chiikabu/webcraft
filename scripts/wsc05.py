#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""WSC05: 100% lossless structural WASM-GC transform, shared-PPMd7 hybrid packer,
and multi-block CRC32 XZ packer (breaks < 4.00 MB on 38.83 MB classes263.wasm).

Public Python API (drop-in mirror of wsc04.py; zero circular imports; stdlib only):
    WSC05_MAGIC                                              -> b"WSC05\\x00\\x00\\x00"
    PPMD7_DEFAULT_SPEC                                       -> 13-chunk optimal (order, mem_mb) PPMd7 map (cap=64M)
    canonicalize_wasm(wasm_bytes, ...)                       -> lossless V8-valid WASM bytes (Canon v2)
    remap_funcmap(funcmap_text, fmap)                        -> remapped wasm-opt --symbolmap text
    pack_wsc05(wasm_bytes, ...)                              -> verified bit-exact WSC05 bytes (or None)
    pack_wsc05_parts(wasm_bytes, ...)                        -> (flat_bytes, parts_list, ppmd_names)
    unpack_wsc05(packed, ppmd_decode=None)                   -> exact original WASM bytes
    wsc05_multiblock_specs(parts, ppmd_names=(), prefix=b"") -> [(name, blob, lc, lp, pb, copy_only), ...]
    build_multiblock_xz(specs, ...)                          -> standard CRC32 multi-block .xz (decoder.wasm safe)
    pack_wsc05_xz(wasm_bytes, ...)                           -> (xz_bytes, wsc05_raw_len)
    WSC05_JS_UNPACKER                                        -> strict-mode self-contained JS source
    get_wsc05_js_unpacker(minified=True)                     -> JS defining globalThis.__minecraftUnpackWsc05

PPMd7 Shared-Decoder Contract (matches scripts/minecraft_xz.py & scripts/minecraft_xz_loader.js):
    - Python encoder callback: ppmd_encode(raw_bytes: bytes, order: int, mem_mb: int) -> bytes
    - Python verify callback : ppmd_decode(comp_bytes: bytes, out_len: int, order: int, mem_mb: int) -> bytes
    - Browser JS callback    : ppmdDecode(src: Uint8Array, outLen: number, order: number, memMb: number) -> Uint8Array
    - When ppmd_encode is None, WSC05 emits pure XZ-compressible chunks (ppmdMask == 0; JS needs no callback).
    - When ppmd_encode is given, selected chunks (PPMD7_DEFAULT_SPEC) are pre-compressed with PPMd7,
      prefixed with <IBB(outLen, order, memMb), flagged in ppmdMask, and stored inside the standard
      multi-block .xz as coalesced LZMA2 uncompressed-copy blocks.

CLI selfcheck:
    python scripts/wsc05.py --selfcheck
"""
import argparse
import collections
import hashlib
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib

_SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import wsc04
import wsc_native
from wsc04 import (
    ESC_BE_LEB,
    ESC_LEN_PLANE,
    ESC_U16_BE_32,
    ESC_ULEB,
    build_multiblock_xz,
    canonicalize_wasm,
    remap_funcmap,
    wsc04_multiblock_specs as wsc05_multiblock_specs,
)

WSC05_MAGIC = b"WSC05\x00\x00\x00"

# Optimal 13-chunk (order, mem_mb) spec for shared p-loader PPMd7 (64M peak Worker arena,
# matching p-ppmd; clamps cleanly via ppmd_mem_cap_mb=32 if lower RAM is ever desired).
PPMD7_DEFAULT_SPEC = {
    "ops": (10, 64),
    "data_sec": (12, 32),
    "sset_tags": (10, 16),   # unified GC type_vals tags (snew+sset+sget+cast+br_on_cast+blk_ref)
    "g_tags": (10, 16),
    "rfn_tags": (10, 8),
    "i32_tags": (6, 8),
    "type_main": (2, 8),
    "loc_col_main": (2, 8),
    "i32_esc_p0": (4, 8),
    "i32_esc_p23": (4, 8),
    "i32_esc_bl": (3, 4),
    "type_c_super": (2, 4),
    "f64_tags": (2, 4),
}


def _encode_be_leb(v):
    out = bytearray()
    wsc04._put_be_leb(out, v)
    return bytes(out)


def _encode_uleb_fixed(v, width):
    out = bytearray(width)
    for i in range(width):
        out[i] = ((v >> (7 * i)) & 0x7F) | (0x80 if i + 1 < width else 0)
    return bytes(out)


# =============================================================================
# PART 1: UNIFIED INTEGER STREAM V5 (adds fl & 16 max_seen+1 frontier tracking)
# =============================================================================

def _encode_int_stream_v5(vals, signed=False, n_top=64, n_mtf=64, d_half=56,
                          frontiers=(), esc_mode=ESC_BE_LEB, use_mx=False):
    n_front = 1 if use_mx else len(frontiers)
    assert n_top + n_mtf + 2 * d_half + n_front <= 255
    if not vals:
        hdr = struct.pack("<BBBBBI", 0, 0, 0, 0, 0, 0)
        return hdr, b"", (b"", b"", b"", b"") if esc_mode == ESC_LEN_PLANE else b""

    top_list = [v for v, _ in collections.Counter(vals).most_common(n_top)]
    n_top = len(top_list)
    use_ident = (not signed and top_list == list(range(n_top)))
    if use_ident:
        top_map = None; dict_b = b""
    else:
        top_map = {v: i for i, v in enumerate(top_list)}
        db = bytearray()
        for v in top_list:
            wsc04._put_uleb(db, wsc04._zz_enc(v) if signed else v)
        dict_b = bytes(db)

    fr = list(frontiers) if not use_mx else []
    base_mtf = n_top; base_del = n_top + n_mtf; base_fr = 255 - n_front
    mx = (n_top - 1) if (use_mx and use_ident) else -1
    cache = []; tags = bytearray(); esc_vals = []; prev = 0
    for v in vals:
        if use_ident:
            if 0 <= v < n_top:
                tags.append(v); prev = v
                if use_mx and v > mx: mx = v
                continue
        else:
            ti = top_map.get(v)
            if ti is not None:
                tags.append(ti); prev = v
                if use_mx and not signed and v > mx: mx = v
                continue
        if use_mx and not signed and v == mx + 1:
            tags.append(base_fr); mx = v
            if n_mtf:
                cache.insert(0, v)
                if len(cache) > n_mtf: cache.pop()
            prev = v; continue
        if n_mtf:
            try:
                mi = cache.index(v); tags.append(base_mtf + mi)
                if mi > 0: del cache[mi]; cache.insert(0, v)
                prev = v; continue
            except ValueError:
                pass
        d = v - prev
        if -d_half <= d < d_half:
            tags.append(base_del + d + d_half)
        else:
            hit_fr = -1
            if not use_mx:
                for fi in range(n_front):
                    if v == fr[fi]: hit_fr = fi; fr[fi] = v + 1; break
            if hit_fr >= 0: tags.append(base_fr + hit_fr)
            else: tags.append(255); esc_vals.append(v)
        if use_mx and not signed and v > mx: mx = v
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf: cache.pop()
        prev = v

    actual_mode = esc_mode
    if actual_mode == ESC_U16_BE_32 and esc_vals:
        if min(esc_vals) < -32 or max(esc_vals) > 65503:
            actual_mode = ESC_BE_LEB

    flags = (1 if signed else 0) | (2 if use_ident else 0) | ((actual_mode & 3) << 2) | (16 if use_mx else 0)
    hdr = bytearray(struct.pack("<BBBBBI", flags, n_top, n_mtf, d_half, 0 if use_mx else n_front, len(vals)))
    if not use_mx:
        for f0 in frontiers: hdr += struct.pack("<I", f0)
    hdr += struct.pack("<I", len(dict_b)) + dict_b

    if actual_mode == ESC_ULEB:
        eb = bytearray()
        for v in esc_vals: wsc04._put_uleb(eb, wsc04._zz_enc(v) if signed else v)
        esc_out = bytes(eb)
    elif actual_mode == ESC_BE_LEB:
        eb = bytearray()
        for v in esc_vals: wsc04._put_be_leb(eb, wsc04._zz_enc(v) if signed else v)
        esc_out = bytes(eb)
    elif actual_mode == ESC_U16_BE_32:
        eb = bytearray(2 * len(esc_vals))
        for i, v in enumerate(esc_vals):
            u = v + 32; eb[2 * i] = (u >> 8) & 0xFF; eb[2 * i + 1] = u & 0xFF
        esc_out = bytes(eb)
    else:
        bl = bytearray(); p0 = bytearray(); p1 = bytearray(); p2 = bytearray(); p3 = bytearray()
        for v in esc_vals:
            u = wsc04._zz_enc(v) if signed else v
            if u < 0x100: bl.append(1); p0.append(u)
            elif u < 0x10000: bl.append(2); p0.append(u & 0xFF); p1.append(u >> 8)
            elif u < 0x1000000: bl.append(3); p0.append(u & 0xFF); p1.append((u >> 8) & 0xFF); p2.append(u >> 16)
            else: bl.append(4); p0.append(u & 0xFF); p1.append((u >> 8) & 0xFF); p2.append((u >> 16) & 0xFF); p3.append((u >> 24) & 0xFF)
        esc_out = (bytes(bl), bytes(p0), bytes(p1), bytes(p2) + bytes(p3))
    return bytes(hdr), bytes(tags), esc_out


def _decode_int_stream_v5(hdr, tags, esc):
    flags, n_top, n_mtf, d_half, n_front, count = struct.unpack_from("<BBBBBI", hdr, 0)
    if count == 0:
        return []
    if len(tags) != count:
        raise ValueError("WSC05 int tag len mismatch")
    signed = bool(flags & 1); use_ident = bool(flags & 2)
    esc_mode = (flags >> 2) & 3; use_mx = bool(flags & 16)
    ho = 9; fr = []
    for _ in range(n_front):
        fr.append(struct.unpack_from("<I", hdr, ho)[0]); ho += 4
    dlen, = struct.unpack_from("<I", hdr, ho); ho += 4
    if use_ident:
        top = list(range(n_top))
    else:
        top = []; dp = ho
        for _ in range(n_top):
            u, dp = wsc04._uleb(hdr, dp)
            top.append(wsc04._zz_dec(u) if signed else u)
    eff_nf = 1 if use_mx else n_front
    base_del = n_top + n_mtf; end_del = base_del + 2 * d_half; base_fr = 255 - eff_nf
    mx = (n_top - 1) if (use_mx and use_ident) else -1
    cache = []; out = []; prev = 0; ep = 0
    if esc_mode == ESC_LEN_PLANE:
        bl, p0, p1, p23 = esc
        n3 = sum(1 for x in bl if x >= 3)
        p2, p3 = p23[:n3], p23[n3:]
        ib = i0 = i1 = i2 = i3 = 0
    for t in tags:
        if t < n_top:
            v = top[t]; out.append(v); prev = v
            if use_mx and not signed and v > mx: mx = v
            continue
        if use_mx and t == base_fr:
            mx += 1; v = mx
            if n_mtf:
                cache.insert(0, v)
                if len(cache) > n_mtf: cache.pop()
            out.append(v); prev = v; continue
        if t < base_del:
            mi = t - n_top; v = cache[mi]
            if mi > 0: del cache[mi]; cache.insert(0, v)
            out.append(v); prev = v; continue
        if t < end_del:
            v = prev + (t - base_del - d_half)
        elif (not use_mx) and base_fr <= t < 255:
            fi = t - base_fr; v = fr[fi]; fr[fi] = v + 1
        elif t == 255:
            if esc_mode == ESC_ULEB:
                u, ep = wsc04._uleb(esc, ep); v = wsc04._zz_dec(u) if signed else u
            elif esc_mode == ESC_BE_LEB:
                u, ep = wsc04._be_leb(esc, ep); v = wsc04._zz_dec(u) if signed else u
            elif esc_mode == ESC_U16_BE_32:
                v = ((esc[ep] << 8) | esc[ep + 1]) - 32; ep += 2
            else:
                nb = bl[ib]; ib += 1
                u = p0[i0]; i0 += 1
                if nb >= 2: u |= p1[i1] << 8; i1 += 1
                if nb >= 3: u |= p2[i2] << 16; i2 += 1
                if nb >= 4: u |= p3[i3] << 24; i3 += 1
                v = wsc04._zz_dec(u) if signed else u
        else:
            raise ValueError(f"WSC05 bad int tag {t}")
        if use_mx and not signed and v > mx: mx = v
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf: cache.pop()
        out.append(v); prev = v
    return out


# =============================================================================
# PART 2: WSC05 PACKER & UNPACKER (100% BIT-EXACT VERIFIED)
# =============================================================================

def pack_wsc05_parts(wasm_bytes, bpe_k=80, ppmd_encode=None, ppmd_decode=None,
                     ppmd_spec=None, ppmd_mem_cap_mb=64, data_word_bpe=None):
    """Pack wasm_bytes into WSC05 parts + optional shared-PPMd7 pre-compressed chunks.
    Returns (flat_bytes, parts_list, ppmd_names) or (None, None, ()) on unsupported WASM."""
    if len(wasm_bytes) < 8 or wasm_bytes[:8] != b"\x00asm\x01\x00\x00\x00":
        return None, None, ()
    secs = list(wsc04._sections_of(wasm_bytes))
    code_sec = None
    for sid, start, slen in secs:
        if sid == 10: code_sec = wasm_bytes[start:start + slen]
    if code_sec is None:
        return None, None, ()

    active_ppmd_spec = dict(PPMD7_DEFAULT_SPEC if ppmd_spec is None else ppmd_spec) if ppmd_encode is not None else {}
    if data_word_bpe is None:
        data_word_bpe = ("data_sec" not in active_ppmd_spec)

    elem_pos = None; elem_enc = None
    for sid, start, slen in secs:
        if sid == 9:
            elem_enc, elist = wsc04._encode_elem_sec_v4(wasm_bytes[start:start + slen])
            if elist is not None: elem_pos = {v: i for i, v in enumerate(elist)}

    meta_secs = bytearray([len(secs)])
    noncode_misc = bytearray()
    type_main = type_c_super = type_c_htypes = b""
    global_main = global_t_u16 = b""
    data_sec = b""
    for sid, start, slen in secs:
        if sid == 10:
            meta_secs += struct.pack("<BI", 10, 0)
        elif sid == 1:
            type_main, type_c_super, type_c_htypes = wsc04._encode_type_sec_v4(wasm_bytes[start:start + slen])
            meta_secs += struct.pack("<BI", 1, 0)
        elif sid == 6:
            global_main, global_t_u16, _ = wsc04._encode_global_sec_v4(wasm_bytes[start:start + slen], elem_pos)
            meta_secs += struct.pack("<BI", 6, 0)
        elif sid == 11:
            data_sec = wsc04._encode_data_sec_v4(wasm_bytes[start:start + slen], enable_word_bpe=data_word_bpe)
            meta_secs += struct.pack("<BI", 11, 0)
        else:
            sb = wasm_bytes[start:start + slen]
            if sid == 3: eb = wsc04._encode_func_sec_v4(sb)
            elif sid == 9: eb = elem_enc
            else: eb = sb
            meta_secs += struct.pack("<BI", sid, len(eb))
            noncode_misc += eb

    p = 0; nfuncs, p = wsc04._uleb(code_sec, p)
    if wsc04._encode_uleb(nfuncs) != code_sec[:p]:
        return None, None, ()
    loc_buf = bytearray(); body_spans = []; orig_ops_len = 0
    body_leb_width = 0; body_mode_set = False
    for _ in range(nfuncs):
        s0 = p; bsz, p = wsc04._uleb(code_sec, p); bend = p + bsz
        raw_sz = code_sec[s0:p]
        if not body_mode_set:
            body_mode_set = True
            if raw_sz != wsc04._encode_uleb(bsz):
                w = p - s0
                ok = (2 <= w <= 5 and bsz < (1 << (7 * w)) and (w < 5 or bsz < (1 << 32))
                      and raw_sz == _encode_uleb_fixed(bsz, w))
                body_leb_width = w if ok else -1
        elif body_leb_width >= 0:
            if body_leb_width == 0:
                expected = wsc04._encode_uleb(bsz)
            else:
                expected = (_encode_uleb_fixed(bsz, body_leb_width)
                            if bsz < (1 << (7 * body_leb_width)) else b"")
            if raw_sz != expected:
                body_leb_width = -1
        if body_leb_width < 0:
            return None, None, ()
        l0 = p; nd, p = wsc04._uleb(code_sec, p)
        for _ in range(nd): _, p = wsc04._uleb(code_sec, p); p = wsc04._skip_reftype(code_sec, p)
        loc_buf += code_sec[l0:p]
        body_spans.append((p, bend)); orig_ops_len += bend - p; p = bend
    if p != len(code_sec):
        return None, None, ()

    is_big = orig_ops_len >= 2_000_000
    enable_unified_types = is_big
    enable_inline_be = is_big

    counts = wsc_native.scan(code_sec) if is_big else None
    if counts is not None:
        t_counts, call_counts = counts
    else:
        t_counts = collections.Counter(); call_counts = collections.Counter()
    if is_big and counts is None:
        for bs, be in body_spans:
            q = bs
            while q < be:
                op = code_sec[q]; q += 1
                if op in (0x00,0x01,0x05,0x0A,0x0B,0x0F,0x1A,0x1B,0x19,0xD1,0xD3,0xD4) or (0x45 <= op <= 0xC4):
                    pass
                elif op in (0x02,0x03,0x04,0x06,0x1F):
                    q = wsc04._skip_blocktype(code_sec, q)
                    if op == 0x1F:
                        nc, q = wsc04._uleb(code_sec, q)
                        for _ in range(nc):
                            ck = code_sec[q]; q += 1
                            if ck in (0, 1): q = wsc04._skip_leb(code_sec, q)
                            q = wsc04._skip_leb(code_sec, q)
                elif op in (0x10, 0x12): fv, q = wsc04._uleb(code_sec, q); call_counts[fv] += 1
                elif op in (0x14, 0x15): tv, q = wsc04._uleb(code_sec, q); t_counts[tv] += 1
                elif op in (0x07,0x08,0x09,0x0C,0x0D,0x18,0x20,0x21,0x22,0x23,0x24,0x25,0x26,0x3F,0x40,0x41,0x42,0xD0,0xD2,0xD5,0xD6):
                    q = wsc04._skip_leb(code_sec, q)
                elif op == 0x0E:
                    nt, q = wsc04._uleb(code_sec, q)
                    for _ in range(nt + 1): q = wsc04._skip_leb(code_sec, q)
                elif op in (0x11, 0x13): q = wsc04._skip_leb(code_sec, wsc04._skip_leb(code_sec, q))
                elif op == 0x1C:
                    nt, q = wsc04._uleb(code_sec, q)
                    for _ in range(nt): q = wsc04._skip_reftype(code_sec, q)
                elif 0x28 <= op <= 0x3E:
                    al, q = wsc04._uleb(code_sec, q)
                    if al & 0x40: q = wsc04._skip_leb(code_sec, q)
                    q = wsc04._skip_leb(code_sec, q)
                elif op == 0x43: q += 4
                elif op == 0x44: q += 8
                elif op == 0xFB:
                    sub, q = wsc04._uleb(code_sec, q)
                    if sub in (6,7,11,12,13,14,16): tv, q = wsc04._uleb(code_sec, q); t_counts[tv] += 1
                    elif sub in (8,9,10,17,18,19): tv, q = wsc04._uleb(code_sec, q); q = wsc04._skip_leb(code_sec, q); t_counts[tv] += 1
                    else:
                        q = wsc04._skip_fb_imms(code_sec, q, sub)
                        if q < 0: return None, None, ()
                elif op == 0xFC:
                    sub, q = wsc04._uleb(code_sec, q)
                    if sub <= 7: pass
                    elif sub in (8,10,12,14): q = wsc04._skip_leb(code_sec, wsc04._skip_leb(code_sec, q))
                    elif sub in (9,11,13,15,16,17): q = wsc04._skip_leb(code_sec, q)
                    else: return None, None, ()
                elif op == 0xFD: sub, q = wsc04._uleb(code_sec, q); q = wsc04._skip_simd_imms(code_sec, q, sub)
                else: return None, None, ()

    swap_map = {}; swap_pairs = []
    if len(t_counts) > 128:
        top128 = [t for t, _ in t_counts.most_common(128)]; top_set = set(top128)
        for lo, hi in zip([t for t in range(128) if t not in top_set], [t for t in top128 if t >= 128]):
            swap_map[lo] = hi; swap_map[hi] = lo; swap_pairs.append((lo, hi))

    fswap_map = {}; fswap_pairs = []
    if len(call_counts) > 128:
        top128_c = [f for f, _ in call_counts.most_common(128)]; top_cset = set(top128_c)
        for lo, hi in zip([f for f in range(128) if f not in top_cset], [f for f in top128_c if f >= 128]):
            fswap_map[lo] = hi; fswap_map[hi] = lo; fswap_pairs.append((lo, hi))

    def m_t_u(buf, pos):
        v, np2 = wsc04._uleb(buf, pos)
        if wsc04._encode_uleb(v) != buf[pos:np2]: raise ValueError("non-canon uleb")
        mv = swap_map.get(v, v)
        return (_encode_be_leb(mv) if enable_inline_be else wsc04._encode_uleb(mv)), np2

    def m_call_u(buf, pos):
        v, np2 = wsc04._uleb(buf, pos)
        if wsc04._encode_uleb(v) != buf[pos:np2]: raise ValueError("non-canon call")
        mv = fswap_map.get(v, v)
        return (_encode_be_leb(mv) if enable_inline_be else wsc04._encode_uleb(mv)), np2

    func_toks = []; used_ops = set()
    loc_all = bytearray(); g_vals = []; rfn_vals = []; i32_vals = []
    i64_raw = bytearray(); f32_raw = bytearray(); f64_raw = bytearray(); type_vals = []

    try:
        for bs, be in body_spans:
            q = bs; fl = []
            while q < be:
                op = code_sec[q]; q += 1
                if op == 0x20:
                    i0 = q; v, q = wsc04._uleb(code_sec, q)
                    if v == 0 and q - i0 == 1: fl.append(bytes([wsc04._OP_LGET0])); used_ops.add(wsc04._OP_LGET0)
                    else: fl.append(b"\x20"); used_ops.add(0x20); loc_all += code_sec[i0:q]
                elif op in (0x21, 0x22):
                    i0 = q; q = wsc04._skip_leb(code_sec, q); fl.append(bytes([op])); used_ops.add(op); loc_all += code_sec[i0:q]
                elif op in (0x23, 0x24):
                    i0 = q; v, q = wsc04._uleb(code_sec, q)
                    if wsc04._encode_uleb(v) != code_sec[i0:q]: raise ValueError("non-canon g")
                    fl.append(bytes([op])); used_ops.add(op); g_vals.append(v)
                elif op == 0xD2:
                    i0 = q; v, q = wsc04._uleb(code_sec, q)
                    if wsc04._encode_uleb(v) != code_sec[i0:q]: raise ValueError("non-canon rfn")
                    fl.append(b"\xD2"); used_ops.add(0xD2); rfn_vals.append(v)
                elif op == 0x41:
                    i0 = q; v, q = wsc04._sleb(code_sec, q)
                    if wsc04._encode_sleb(v) != code_sec[i0:q]: raise ValueError("non-canon i32")
                    fl.append(b"\x41"); used_ops.add(0x41); i32_vals.append(v)
                elif op == 0x42:
                    i0 = q; q = wsc04._skip_leb(code_sec, q); fl.append(b"\x42"); used_ops.add(0x42); i64_raw += code_sec[i0:q]
                elif op == 0x43: fl.append(b"\x43"); used_ops.add(0x43); f32_raw += code_sec[q:q + 4]; q += 4
                elif op == 0x44: fl.append(b"\x44"); used_ops.add(0x44); f64_raw += code_sec[q:q + 8]; q += 8
                elif op in (0x00,0x01,0x05,0x0A,0x0B,0x0F,0x1A,0x1B,0x19,0xD1,0xD3,0xD4) or (0x45 <= op <= 0xC4):
                    fl.append(bytes([op])); used_ops.add(op)
                elif op == 0x02 and code_sec[q] == 0x40: fl.append(bytes([wsc04._OP_BLK_V])); used_ops.add(wsc04._OP_BLK_V); q += 1
                elif op == 0x03 and code_sec[q] == 0x40: fl.append(bytes([wsc04._OP_LOOP_V])); used_ops.add(wsc04._OP_LOOP_V); q += 1
                elif op == 0x04 and code_sec[q] == 0x40: fl.append(bytes([wsc04._OP_IF_V])); used_ops.add(wsc04._OP_IF_V); q += 1
                elif op == 0x02 and code_sec[q] == 0x7F: fl.append(bytes([wsc04._OP_BLK_I32])); used_ops.add(wsc04._OP_BLK_I32); q += 1
                elif op == 0x04 and code_sec[q] == 0x7F: fl.append(bytes([wsc04._OP_IF_I32])); used_ops.add(wsc04._OP_IF_I32); q += 1
                elif op == 0x02 and code_sec[q] in (0x63, 0x64):
                    bt = code_sec[q]; i0 = q + 1; tv, q2 = wsc04._sleb(code_sec, i0)
                    if wsc04._encode_sleb(tv) == code_sec[i0:q2] and (enable_unified_types or tv >= 0):
                        nop = wsc04._OP_BLK_REF if bt == 0x64 else wsc04._OP_BLK_RN
                        if enable_unified_types:
                            type_vals.append(tv); fl.append(bytes([nop])); used_ops.add(nop); q = q2
                        else:
                            fl.append(bytes([nop]) + wsc04._encode_uleb(swap_map.get(tv, tv))); used_ops.add(nop); q = q2
                    else:
                        q2 = wsc04._skip_blocktype(code_sec, q); fl.append(b"\x02" + code_sec[q:q2]); used_ops.add(0x02); q = q2
                elif op == 0xD0 and code_sec[q] == 0x71: fl.append(bytes([wsc04._OP_RN15])); used_ops.add(wsc04._OP_RN15); q += 1
                elif op == 0xD0 and code_sec[q] == 0x73: fl.append(bytes([wsc04._OP_RN13])); used_ops.add(wsc04._OP_RN13); q += 1
                elif op == 0xD0 and code_sec[q] == 0x72: fl.append(bytes([wsc04._OP_RN14])); used_ops.add(wsc04._OP_RN14); q += 1
                elif op == 0x08 and code_sec[q] == 0x00: fl.append(bytes([wsc04._OP_THROW0])); used_ops.add(wsc04._OP_THROW0); q += 1
                elif op == 0xD6 and code_sec[q] == 0x00: fl.append(bytes([wsc04._OP_BRNN0])); used_ops.add(wsc04._OP_BRNN0); q += 1
                elif op == 0x0C and code_sec[q] == 0x00: fl.append(bytes([wsc04._OP_BR0])); used_ops.add(wsc04._OP_BR0); q += 1
                elif op == 0x0D and code_sec[q] == 0x00: fl.append(bytes([wsc04._OP_BRIF0])); used_ops.add(wsc04._OP_BRIF0); q += 1
                elif op == 0x0D and code_sec[q] == 0x01: fl.append(bytes([wsc04._OP_BRIF1])); used_ops.add(wsc04._OP_BRIF1); q += 1
                elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                    tok = bytearray([op])
                    if code_sec[q] in (0x63, 0x64):
                        bt = code_sec[q]; i0 = q + 1; tv, q2 = wsc04._sleb(code_sec, i0)
                        if enable_unified_types:
                            if wsc04._encode_sleb(tv) != code_sec[i0:q2]: raise ValueError("non-canon bt")
                            tok.append(bt); type_vals.append(tv); q = q2
                        else:
                            tok.append(bt); tok += code_sec[i0:q2]; q = q2
                    else: i0 = q; q = wsc04._skip_blocktype(code_sec, q); tok += code_sec[i0:q]
                    if op == 0x1F:
                        i0 = q; nc, q = wsc04._uleb(code_sec, q)
                        for _ in range(nc):
                            ck = code_sec[q]; q += 1
                            if ck in (0, 1): q = wsc04._skip_leb(code_sec, q)
                            q = wsc04._skip_leb(code_sec, q)
                        tok += code_sec[i0:q]
                    fl.append(bytes(tok)); used_ops.add(op)
                elif op in (0x10, 0x12):
                    if enable_inline_be or fswap_map:
                        enc, q = m_call_u(code_sec, q); fl.append(bytes([op]) + enc)
                    else:
                        i0 = q; q = wsc04._skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q])
                    used_ops.add(op)
                elif op in (0x14, 0x15):
                    if enable_inline_be or swap_map:
                        enc, q = m_t_u(code_sec, q); fl.append(bytes([op]) + enc)
                    else:
                        i0 = q; q = wsc04._skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q])
                    used_ops.add(op)
                elif op in (0x07,0x08,0x09,0x0C,0x0D,0x18,0x25,0x26,0x3F,0x40,0xD0,0xD5,0xD6):
                    i0 = q; q = wsc04._skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0x0E:
                    i0 = q; nt, q = wsc04._uleb(code_sec, q)
                    for _ in range(nt + 1): q = wsc04._skip_leb(code_sec, q)
                    fl.append(b"\x0E" + code_sec[i0:q]); used_ops.add(0x0E)
                elif op in (0x11, 0x13):
                    i0 = q; q = wsc04._skip_leb(code_sec, wsc04._skip_leb(code_sec, q))
                    fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0x1C:
                    i0 = q; nt, q = wsc04._uleb(code_sec, q)
                    for _ in range(nt): q = wsc04._skip_reftype(code_sec, q)
                    fl.append(b"\x1C" + code_sec[i0:q]); used_ops.add(0x1C)
                elif 0x28 <= op <= 0x3E:
                    i0 = q; al, q = wsc04._uleb(code_sec, q)
                    if al & 0x40: q = wsc04._skip_leb(code_sec, q)
                    q = wsc04._skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0xFB:
                    i0 = q; sub, q = wsc04._uleb(code_sec, q)
                    if sub < len(wsc04._FB_TO_OP) and q - i0 == 1:
                        mop = wsc04._FB_TO_OP[sub]; used_ops.add(mop)
                        if sub in (0, 1):
                            t0 = q; tv, q = wsc04._uleb(code_sec, q)
                            if wsc04._encode_uleb(tv) != code_sec[t0:q]: raise ValueError("non-canon snew")
                            type_vals.append(tv); fl.append(bytes([mop]))
                        elif sub == 5 or (enable_unified_types and sub in (2, 3, 4)):
                            t0 = q; tv, q = wsc04._uleb(code_sec, q)
                            if wsc04._encode_uleb(tv) != code_sec[t0:q]: raise ValueError("non-canon struct")
                            type_vals.append(tv); f0 = q; q = wsc04._skip_leb(code_sec, q)
                            fl.append(bytes([mop]) + code_sec[f0:q])
                        elif enable_unified_types and sub in (20, 21, 22, 23):
                            t0 = q; tv, q = wsc04._sleb(code_sec, q)
                            if wsc04._encode_sleb(tv) != code_sec[t0:q]: raise ValueError("non-canon cast")
                            type_vals.append(tv); fl.append(bytes([mop]))
                        elif enable_unified_types and sub in (24, 25):
                            p0 = q; dp = wsc04._skip_leb(code_sec, q + 1)
                            t1, q1 = wsc04._sleb(code_sec, dp)
                            if wsc04._encode_sleb(t1) != code_sec[dp:q1]: raise ValueError("non-canon brcast1")
                            t2, q = wsc04._sleb(code_sec, q1)
                            if wsc04._encode_sleb(t2) != code_sec[q1:q]: raise ValueError("non-canon brcast2")
                            type_vals.append(t1); type_vals.append(t2)
                            fl.append(bytes([mop]) + code_sec[p0:dp])
                        elif (enable_inline_be or swap_map) and sub in (6, 7, 11, 12, 13, 14, 16):
                            enc, q = m_t_u(code_sec, q); fl.append(bytes([mop]) + enc)
                        elif (enable_inline_be or swap_map) and sub in (8, 9, 10, 17, 18, 19):
                            enc, q = m_t_u(code_sec, q); f0 = q; q = wsc04._skip_leb(code_sec, q)
                            fl.append(bytes([mop]) + enc + code_sec[f0:q])
                        else:
                            pe = wsc04._skip_fb_imms(code_sec, q, sub)
                            fl.append(bytes([mop]) + code_sec[q:pe]); q = pe
                    else:
                        pe = wsc04._skip_fb_imms(code_sec, q, sub)
                        if pe < 0: raise ValueError("unknown fb")
                        fl.append(b"\xFB" + code_sec[i0:pe]); used_ops.add(0xFB); q = pe
                elif op == 0xFC:
                    i0 = q; sub, q = wsc04._uleb(code_sec, q)
                    if sub <= 7: pass
                    elif sub in (8,10,12,14): q = wsc04._skip_leb(code_sec, wsc04._skip_leb(code_sec, q))
                    elif sub in (9,11,13,15,16,17): q = wsc04._skip_leb(code_sec, q)
                    else: raise ValueError("unknown fc")
                    fl.append(b"\xFC" + code_sec[i0:q]); used_ops.add(0xFC)
                elif op == 0xFD:
                    i0 = q; sub, q = wsc04._uleb(code_sec, q); q = wsc04._skip_simd_imms(code_sec, q, sub)
                    fl.append(b"\xFD" + code_sec[i0:q]); used_ops.add(0xFD)
                else: raise ValueError(f"bad op {op:#x}")
            func_toks.append(fl)
    except Exception:
        return None, None, ()

    free_ops = sorted(set(range(256)) - used_ops)
    if bpe_k > 0 and is_big and free_ops:
        ops_b, bpe_rules = wsc04._apply_ops_bpe(func_toks, free_ops, max_active=min(bpe_k, len(free_ops)))
    else:
        ops_b = b"".join(b"".join(fl) for fl in func_toks); bpe_rules = []

    loc_main, loc_ht_esc = wsc04._encode_loc_col_v4(bytes(loc_buf), nfuncs)
    g_hdr, g_tags, g_esc = _encode_int_stream_v5(
        g_vals, signed=False, n_top=192, n_mtf=48, d_half=6, esc_mode=ESC_BE_LEB, use_mx=True
    )

    rfn_use_elem = bool(elem_pos and rfn_vals and all(v in elem_pos for v in rfn_vals))
    if rfn_use_elem:
        rfn_in = [elem_pos[v] for v in rfn_vals]
        rfn_hdr, rfn_tags, rfn_esc = _encode_int_stream_v5(
            rfn_in, signed=False, n_top=192, n_mtf=32, d_half=14, frontiers=[0], esc_mode=ESC_BE_LEB
        )
    else:
        rfn_hdr, rfn_tags, rfn_esc = _encode_int_stream_v5(
            rfn_vals, signed=False, n_top=128, n_mtf=64, d_half=30, frontiers=[0] if rfn_vals else (), esc_mode=ESC_BE_LEB
        )

    if len(i32_vals) >= 16384:
        i32_hdr, i32_tags, (i32_bl, i32_p0, i32_p1, i32_p23) = _encode_int_stream_v5(
            i32_vals, signed=True, n_top=160, n_mtf=32, d_half=31, esc_mode=ESC_LEN_PLANE
        )
    else:
        i32_hdr, i32_tags, i32_bl = _encode_int_stream_v5(
            i32_vals, signed=True, n_top=160, n_mtf=32, d_half=31, esc_mode=ESC_BE_LEB
        )
        i32_p0 = i32_p1 = i32_p23 = b""

    if enable_unified_types:
        sset_hdr, sset_tags, sset_esc = _encode_int_stream_v5(
            type_vals, signed=True, n_top=208, n_mtf=32, d_half=6, esc_mode=ESC_U16_BE_32
        )
    else:
        sset_hdr, sset_tags, sset_esc = _encode_int_stream_v5(
            type_vals, signed=False, n_top=64, n_mtf=64, d_half=56, esc_mode=ESC_U16_BE_32
        )

    f32_hdr, f32_tags, f32_esc = wsc04._encode_float_stream(bytes(f32_raw), 4, 160, 64)
    f64_hdr, f64_tags, f64_esc = wsc04._encode_float_stream(bytes(f64_raw), 8, 160, 64)

    swap_b = bytearray(struct.pack("<H", len(swap_pairs)))
    for lo, hi in swap_pairs: swap_b.append(lo); wsc04._put_uleb(swap_b, hi)
    fswap_b = bytearray(struct.pack("<H", len(fswap_pairs)))
    for lo, hi in fswap_pairs: fswap_b.append(lo); wsc04._put_uleb(fswap_b, hi)
    bpe_b = bytearray([len(bpe_rules)])
    for cb, exp_b in bpe_rules: bpe_b.append(cb); bpe_b.append(len(exp_b)); bpe_b += exp_b
    hdrs_b = (
        struct.pack("<9I", len(swap_b), len(fswap_b), len(bpe_b), len(g_hdr), len(rfn_hdr), len(i32_hdr), len(sset_hdr), len(f32_hdr), len(f64_hdr))
        + bytes(swap_b) + bytes(fswap_b) + bytes(bpe_b) + g_hdr + rfn_hdr + i32_hdr + sset_hdr + f32_hdr + f64_hdr
    )

    chunk_items = [
        ("noncode_misc", bytes(noncode_misc)),
        ("type_main", type_main),
        ("type_c_super", type_c_super),
        ("type_c_htypes", type_c_htypes),
        ("global_main", global_main),
        ("global_t_u16", global_t_u16),
        ("data_sec", data_sec),
        ("swap_bpe_hdrs", hdrs_b),
        ("loc_col_main", loc_main),
        ("loc_col_ht_esc", loc_ht_esc),
        ("ops", ops_b),
        ("loc_all", bytes(loc_all)),
        ("g_tags", g_tags),
        ("g_esc", g_esc),
        ("rfn_tags", rfn_tags),
        ("rfn_esc", rfn_esc),
        ("i32_tags", i32_tags),
        ("i32_esc_bl", i32_bl),
        ("i32_esc_p0", i32_p0),
        ("i32_esc_p1", i32_p1),
        ("i32_esc_p23", i32_p23),
        ("i64_raw", bytes(i64_raw)),
        ("f32_tags", f32_tags),
        ("f32_esc", f32_esc),
        ("f64_tags", f64_tags),
        ("f64_esc", f64_esc),
        ("sset_tags", sset_tags),
        ("sset_esc", sset_esc),
    ]

    ppmd_mask = 0; ppmd_names = set()
    if active_ppmd_spec and ppmd_encode is not None:
        wrapped = []
        for ci, (cname, cdata) in enumerate(chunk_items):
            spec = active_ppmd_spec.get(cname)
            if spec is not None and len(cdata) >= 4096:
                order, mem_mb = spec
                mem_mb = min(mem_mb, ppmd_mem_cap_mb)
                comp = ppmd_encode(cdata, order, mem_mb)
                if comp is not None and len(comp) + 6 < len(cdata):
                    if ppmd_decode is not None:
                        if ppmd_decode(comp, len(cdata), order, mem_mb) != cdata:
                            raise ValueError(f"WSC05 PPMd7 roundtrip mismatch on {cname}")
                    cdata = struct.pack("<IBB", len(cdata), order, mem_mb) + comp
                    ppmd_mask |= (1 << ci); ppmd_names.add(cname)
            wrapped.append((cname, cdata))
        chunk_items = wrapped

    wsc_flags = (
        1
        | (2 if rfn_use_elem else 0)
        | 4
        | (8 if bpe_rules else 0)
        | (16 if ppmd_mask else 0)
        | (32 if enable_unified_types else 0)
        | (64 if enable_inline_be else 0)
        | ((body_leb_width if body_leb_width > 0 else 0) << 8)
    )
    hdr_blob = bytearray(WSC05_MAGIC)
    hdr_blob += struct.pack("<6I", wsc_flags, nfuncs, orig_ops_len, len(meta_secs), len(chunk_items), ppmd_mask)
    for _, cb in chunk_items: hdr_blob += struct.pack("<I", len(cb))
    hdr_blob += meta_secs
    parts = [("hdr", bytes(hdr_blob))] + chunk_items
    flat = b"".join(b for _, b in parts)

    if not ppmd_mask or ppmd_decode is not None:
        if unpack_wsc05(flat, ppmd_decode=ppmd_decode) != wasm_bytes:
            raise ValueError("WSC05 Python roundtrip mismatch")
    return flat, parts, tuple(sorted(ppmd_names))


def pack_wsc05(wasm_bytes, **kwargs):
    flat, _, _ = pack_wsc05_parts(wasm_bytes, **kwargs)
    return flat


def unpack_wsc05(packed, ppmd_decode=None):
    if len(packed) < 32 or packed[:8] != WSC05_MAGIC:
        raise ValueError("invalid WSC05 magic")
    wsc_flags, nfuncs, orig_ops_len, meta_len, nchunks, ppmd_mask = struct.unpack_from("<6I", packed, 8)
    if nchunks != 28:
        raise ValueError(f"bad WSC05 nchunks {nchunks}")
    rfn_use_elem = bool(wsc_flags & 2)
    enable_unified_types = bool(wsc_flags & 32)
    enable_inline_be = bool(wsc_flags & 64)
    body_leb_width = (wsc_flags >> 8) & 7
    if body_leb_width not in (0, 2, 3, 4, 5):
        raise ValueError(f"bad WSC05 body size width {body_leb_width}")

    off = 32 + 4 * nchunks
    if off + meta_len > len(packed):
        raise ValueError("truncated WSC05 header")
    meta_secs = packed[off:off + meta_len]; off += meta_len
    chunks = []
    for ci in range(nchunks):
        cl, = struct.unpack_from("<I", packed, 32 + 4 * ci)
        if off + cl > len(packed):
            raise ValueError("truncated WSC05 chunk")
        chunks.append(packed[off:off + cl]); off += cl
    if off != len(packed):
        raise ValueError("WSC05 trailing bytes")

    if ppmd_mask:
        if ppmd_decode is None:
            raise ValueError("WSC05 payload contains PPMd7 chunks; pass ppmd_decode callback")
        for ci in range(nchunks):
            if ppmd_mask & (1 << ci):
                cb = chunks[ci]
                if len(cb) < 6:
                    raise ValueError("truncated WSC05 PPMd7 chunk")
                out_len, order, mem_mb = struct.unpack_from("<IBB", cb, 0)
                if not (2 <= order <= 64 and 1 <= mem_mb <= 128):
                    raise ValueError("WSC05 bad PPMd7 params")
                dec = ppmd_decode(cb[6:], out_len, order, mem_mb)
                if len(dec) != out_len:
                    raise ValueError(f"WSC05 PPMd7 decoded len mismatch on chunk {ci}")
                chunks[ci] = dec

    (noncode_misc, type_main, type_c_super, type_c_htypes, global_main, global_t_u16, data_sec,
     hdrs_b, loc_main, loc_ht_esc, ops_b, loc_all,
     g_tags, g_esc, rfn_tags, rfn_esc, i32_tags, i32_bl, i32_p0, i32_p1, i32_p23,
     i64_raw, f32_tags, f32_esc, f64_tags, f64_esc, sset_tags, sset_esc) = chunks

    nsecs = meta_secs[0]; mp = 1; ncp = 0; sec_specs = []; elem_list = None
    for _ in range(nsecs):
        sid, elen = struct.unpack_from("<BI", meta_secs, mp); mp += 5
        if sid in (1, 6, 10, 11): sec_specs.append((sid, None))
        else:
            eb = noncode_misc[ncp:ncp + elen]; ncp += elen
            if sid == 9: eb_dec, elem_list = wsc04._decode_elem_sec_v4(eb); sec_specs.append((9, eb_dec))
            elif sid == 3: sec_specs.append((3, wsc04._decode_func_sec_v4(eb)))
            else: sec_specs.append((sid, eb))
    if mp != len(meta_secs) or ncp != len(noncode_misc):
        raise ValueError("WSC05 noncode cursor mismatch")

    l_sw, l_fsw, l_bp, l_gh, l_rh, l_ih, l_sh, l_f3h, l_f6h = struct.unpack_from("<9I", hdrs_b, 0)
    ho = 36
    swap_b = hdrs_b[ho:ho + l_sw]; ho += l_sw
    fswap_b = hdrs_b[ho:ho + l_fsw]; ho += l_fsw
    bpe_b = hdrs_b[ho:ho + l_bp]; ho += l_bp
    g_hdr = hdrs_b[ho:ho + l_gh]; ho += l_gh
    rfn_hdr = hdrs_b[ho:ho + l_rh]; ho += l_rh
    i32_hdr = hdrs_b[ho:ho + l_ih]; ho += l_ih
    sset_hdr = hdrs_b[ho:ho + l_sh]; ho += l_sh
    f32_hdr = hdrs_b[ho:ho + l_f3h]; ho += l_f3h
    f64_hdr = hdrs_b[ho:ho + l_f6h]; ho += l_f6h

    def _load_swap(sb):
        ns, = struct.unpack_from("<H", sb, 0); sm = {}; sp = 2
        for _ in range(ns): a = sb[sp]; sp += 1; b, sp = wsc04._uleb(sb, sp); sm[a] = b; sm[b] = a
        return sm

    swap_map = _load_swap(swap_b); fswap_map = _load_swap(fswap_b)
    nbpe = bpe_b[0]; bpe_tbl = [None] * 256; bp = 1
    for _ in range(nbpe): cb = bpe_b[bp]; ln = bpe_b[bp + 1]; bpe_tbl[cb] = bpe_b[bp + 2:bp + 2 + ln]; bp += 2 + ln

    loc_buf = wsc04._decode_loc_col_v4(loc_main, loc_ht_esc)
    g_vals = _decode_int_stream_v5(g_hdr, g_tags, g_esc)
    rfn_vals = _decode_int_stream_v5(rfn_hdr, rfn_tags, rfn_esc)
    if rfn_use_elem: rfn_vals = [elem_list[x] for x in rfn_vals]
    i32_em = (i32_hdr[0] >> 2) & 3
    i32_vals = _decode_int_stream_v5(i32_hdr, i32_tags, (i32_bl, i32_p0, i32_p1, i32_p23) if i32_em == ESC_LEN_PLANE else i32_bl)
    type_vals = _decode_int_stream_v5(sset_hdr, sset_tags, sset_esc)
    f32_buf = wsc04._decode_float_stream(f32_hdr, f32_tags, f32_esc)
    f64_buf = wsc04._decode_float_stream(f64_hdr, f64_tags, f64_esc)

    l_spans = []; lp = 0
    for _ in range(nfuncs):
        ls = lp; nd, lp = wsc04._uleb(loc_buf, lp)
        for _ in range(nd): lp = wsc04._skip_leb(loc_buf, lp); lp = wsc04._skip_reftype(loc_buf, lp)
        l_spans.append((ls, lp))

    raw_ops = bytearray(); o_spans = []
    src = ops_b; p = 0; send = len(ops_b); saved_p = -1
    ploc = pg = prfn = pi32 = pi64 = pf32 = pf64 = pt = 0

    def unmap_u(buf, pos, sm):
        v, np2 = wsc04._be_leb(buf, pos) if enable_inline_be else wsc04._uleb(buf, pos)
        wsc04._put_uleb(raw_ops, sm.get(v, v)); return np2

    for _ in range(nfuncs):
        os_ = len(raw_ops); depth = 1
        while True:
            if p == send and saved_p >= 0:
                src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
            op = src[p]; p += 1
            if saved_p < 0 and bpe_tbl[op] is not None:
                saved_p = p; src = bpe_tbl[op]; p = 0; send = len(src); continue
            if op == wsc04._OP_LGET0: raw_ops += b"\x20\x00"
            elif op == wsc04._OP_BLK_V: depth += 1; raw_ops += b"\x02\x40"
            elif op == wsc04._OP_LOOP_V: depth += 1; raw_ops += b"\x03\x40"
            elif op == wsc04._OP_IF_V: depth += 1; raw_ops += b"\x04\x40"
            elif op == wsc04._OP_BLK_I32: depth += 1; raw_ops += b"\x02\x7F"
            elif op == wsc04._OP_IF_I32: depth += 1; raw_ops += b"\x04\x7F"
            elif op == wsc04._OP_BLK_REF or op == wsc04._OP_BLK_RN:
                depth += 1; raw_ops.append(0x02); raw_ops.append(0x64 if op == wsc04._OP_BLK_REF else 0x63)
                if enable_unified_types:
                    raw_ops += wsc04._encode_sleb(type_vals[pt]); pt += 1
                else:
                    v, p = wsc04._uleb(src, p); raw_ops += wsc04._encode_sleb(swap_map.get(v, v))
            elif op == wsc04._OP_RN15: raw_ops += b"\xD0\x71"
            elif op == wsc04._OP_RN13: raw_ops += b"\xD0\x73"
            elif op == wsc04._OP_RN14: raw_ops += b"\xD0\x72"
            elif op == wsc04._OP_THROW0: raw_ops += b"\x08\x00"
            elif op == wsc04._OP_BRNN0: raw_ops += b"\xD6\x00"
            elif op == wsc04._OP_BR0: raw_ops += b"\x0C\x00"
            elif op == wsc04._OP_BRIF0: raw_ops += b"\x0D\x00"
            elif op == wsc04._OP_BRIF1: raw_ops += b"\x0D\x01"
            elif op in (0x20, 0x21, 0x22):
                pe = wsc04._skip_leb(loc_all, ploc); raw_ops.append(op); raw_ops += loc_all[ploc:pe]; ploc = pe
            elif op in (0x23, 0x24): raw_ops.append(op); wsc04._put_uleb(raw_ops, g_vals[pg]); pg += 1
            elif op == 0xD2: raw_ops.append(0xD2); wsc04._put_uleb(raw_ops, rfn_vals[prfn]); prfn += 1
            elif op == 0x41: raw_ops.append(0x41); raw_ops += wsc04._encode_sleb(i32_vals[pi32]); pi32 += 1
            elif op == 0x42: pe = wsc04._skip_leb(i64_raw, pi64); raw_ops.append(0x42); raw_ops += i64_raw[pi64:pe]; pi64 = pe
            elif op == 0x43: raw_ops.append(0x43); raw_ops += f32_buf[pf32:pf32 + 4]; pf32 += 4
            elif op == 0x44: raw_ops.append(0x44); raw_ops += f64_buf[pf64:pf64 + 8]; pf64 += 8
            elif op == 0x0B:
                raw_ops.append(0x0B); depth -= 1
                if depth == 0:
                    if saved_p >= 0:
                        if p != send: raise ValueError("WSC05 BPE crossed func boundary")
                        src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
                    break
            elif op in (0x00,0x01,0x05,0x0A,0x0F,0x1A,0x1B,0x19,0xD1,0xD3,0xD4) or (0x45 <= op <= 0xC4):
                raw_ops.append(op)
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                depth += 1; raw_ops.append(op)
                if enable_unified_types and src[p] in (0x63, 0x64):
                    raw_ops.append(src[p]); p += 1; raw_ops += wsc04._encode_sleb(type_vals[pt]); pt += 1
                else:
                    pe = wsc04._skip_blocktype(src, p); raw_ops += src[p:pe]; p = pe
                if op == 0x1F:
                    e0 = p; nc, p = wsc04._uleb(src, p)
                    for _ in range(nc):
                        ck = src[p]; p += 1
                        if ck in (0, 1): p = wsc04._skip_leb(src, p)
                        p = wsc04._skip_leb(src, p)
                    raw_ops += src[e0:p]
            elif op == 0x09:
                pe = wsc04._skip_leb(src, p); raw_ops.append(0x09); raw_ops += src[p:pe]; p = pe; depth -= 1
                if depth == 0:
                    if saved_p >= 0:
                        if p != send: raise ValueError("WSC05 BPE crossed func boundary")
                        src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
                    break
            elif op in (0x10, 0x12):
                raw_ops.append(op)
                if enable_inline_be or fswap_map: p = unmap_u(src, p, fswap_map)
                else: pe = wsc04._skip_leb(src, p); raw_ops += src[p:pe]; p = pe
            elif op in (0x14, 0x15):
                raw_ops.append(op)
                if enable_inline_be or swap_map: p = unmap_u(src, p, swap_map)
                else: pe = wsc04._skip_leb(src, p); raw_ops += src[p:pe]; p = pe
            elif op in (0x07,0x08,0x0C,0x0D,0x18,0x25,0x26,0x3F,0x40,0xD0,0xD5,0xD6):
                pe = wsc04._skip_leb(src, p); raw_ops.append(op); raw_ops += src[p:pe]; p = pe
            elif op == 0x0E:
                i0 = p; nt, p = wsc04._uleb(src, p)
                for _ in range(nt + 1): p = wsc04._skip_leb(src, p)
                raw_ops.append(0x0E); raw_ops += src[i0:p]
            elif op in (0x11, 0x13): pe = wsc04._skip_leb(src, wsc04._skip_leb(src, p)); raw_ops.append(op); raw_ops += src[p:pe]; p = pe
            elif op == 0x1C:
                i0 = p; nt, p = wsc04._uleb(src, p)
                for _ in range(nt): p = wsc04._skip_reftype(src, p)
                raw_ops.append(0x1C); raw_ops += src[i0:p]
            elif 0x28 <= op <= 0x3E:
                i0 = p; al, p = wsc04._uleb(src, p)
                if al & 0x40: p = wsc04._skip_leb(src, p)
                p = wsc04._skip_leb(src, p); raw_ops.append(op); raw_ops += src[i0:p]
            elif op in wsc04._OP_TO_FB:
                sub = wsc04._OP_TO_FB[op]; raw_ops.append(0xFB); raw_ops.append(sub)
                if sub in (0, 1): wsc04._put_uleb(raw_ops, type_vals[pt]); pt += 1
                elif sub == 5 or (enable_unified_types and sub in (2, 3, 4)):
                    wsc04._put_uleb(raw_ops, type_vals[pt]); pt += 1
                    pe = wsc04._skip_leb(src, p); raw_ops += src[p:pe]; p = pe
                elif enable_unified_types and sub in (20, 21, 22, 23):
                    raw_ops += wsc04._encode_sleb(type_vals[pt]); pt += 1
                elif enable_unified_types and sub in (24, 25):
                    dp = wsc04._skip_leb(src, p + 1); raw_ops += src[p:dp]; p = dp
                    raw_ops += wsc04._encode_sleb(type_vals[pt]); pt += 1
                    raw_ops += wsc04._encode_sleb(type_vals[pt]); pt += 1
                elif (enable_inline_be or swap_map) and sub in (6, 7, 11, 12, 13, 14, 16):
                    p = unmap_u(src, p, swap_map)
                elif (enable_inline_be or swap_map) and sub in (8, 9, 10, 17, 18, 19):
                    p = unmap_u(src, p, swap_map); pe = wsc04._skip_leb(src, p); raw_ops += src[p:pe]; p = pe
                else:
                    pe = wsc04._skip_fb_imms(src, p, sub); raw_ops += src[p:pe]; p = pe
            elif op == 0xFB: i0 = p; sub, p = wsc04._uleb(src, p); pe = wsc04._skip_fb_imms(src, p, sub); raw_ops.append(0xFB); raw_ops += src[i0:pe]; p = pe
            elif op == 0xFC:
                i0 = p; sub, p = wsc04._uleb(src, p)
                if sub <= 7: pass
                elif sub in (8,10,12,14): p = wsc04._skip_leb(src, wsc04._skip_leb(src, p))
                else: p = wsc04._skip_leb(src, p)
                raw_ops.append(0xFC); raw_ops += src[i0:p]
            elif op == 0xFD: i0 = p; sub, p = wsc04._uleb(src, p); p = wsc04._skip_simd_imms(src, p, sub); raw_ops.append(0xFD); raw_ops += src[i0:p]
            else: raise ValueError(f"WSC05 bad op {op:#x}")
        o_spans.append((os_, len(raw_ops)))

    if saved_p >= 0:
        if p != send: raise ValueError("WSC05 BPE tail")
        p = saved_p
    if (len(raw_ops) != orig_ops_len or p != len(ops_b) or ploc != len(loc_all)
            or pg != len(g_vals) or prfn != len(rfn_vals) or pi32 != len(i32_vals)
            or pi64 != len(i64_raw) or pf32 != len(f32_buf) or pf64 != len(f64_buf) or pt != len(type_vals)):
        raise ValueError("WSC05 cursor mismatch")

    code_out = bytearray(); wsc04._put_uleb(code_out, nfuncs)
    for i in range(nfuncs):
        ls, le = l_spans[i]; os_, oe_ = o_spans[i]
        body_len = (le - ls) + (oe_ - os_)
        if body_leb_width:
            code_out += _encode_uleb_fixed(body_len, body_leb_width)
        else:
            wsc04._put_uleb(code_out, body_len)
        code_out += loc_buf[ls:le]; code_out += raw_ops[os_:oe_]

    out = bytearray(b"\x00asm\x01\x00\x00\x00")
    for sid, pre_dec in sec_specs:
        if sid == 10: payload = code_out
        elif sid == 1: payload = wsc04._decode_type_sec_v4(type_main, type_c_super, type_c_htypes)
        elif sid == 6: payload = wsc04._decode_global_sec_v4(global_main, global_t_u16, elem_list)
        elif sid == 11: payload = wsc04._decode_data_sec_v4(data_sec)
        else: payload = pre_dec
        out.append(sid); wsc04._put_uleb(out, len(payload)); out += payload
    return bytes(out)


def pack_wsc05_xz(wasm_bytes, preset=9, extreme=True, multiblock=True, dict_mib=64,
                  ppmd_encode=None, ppmd_decode=None, ppmd_spec=None, ppmd_mem_cap_mb=64, **kwargs):
    """Pack wasm_bytes into WSC05 + standard CRC32 XZ (pure XZ or hybrid PPMd7+LZMA2-copy).
    Returns (xz_bytes, wsc05_raw_len)."""
    flat, parts, ppmd_names = pack_wsc05_parts(
        wasm_bytes, ppmd_encode=ppmd_encode, ppmd_decode=ppmd_decode,
        ppmd_spec=ppmd_spec, ppmd_mem_cap_mb=ppmd_mem_cap_mb, **kwargs
    )
    if flat is None: return None, 0
    if multiblock or ppmd_names:
        specs = wsc05_multiblock_specs(parts, ppmd_names=ppmd_names)
        xz_b = build_multiblock_xz(specs, preset=preset, extreme=extreme, dict_mib=dict_mib)
    else:
        xz_b = build_multiblock_xz([("flat", flat, 4, 0, 0, False)], preset=preset, extreme=extreme, dict_mib=dict_mib, max_workers=1)
    if lzma.decompress(xz_b) != flat:
        raise ValueError("WSC05 XZ roundtrip verification failed")
    return xz_b, len(flat)


# =============================================================================
# PART 3: SELF-CONTAINED STRICT-MODE JS UNPACKER (__minecraftUnpackWsc05)
# =============================================================================

WSC05_JS_UNPACKER = r"""globalThis.__minecraftUnpackWsc05 = function (packed, ppmdDecode) {
  'use strict';
  packed = packed instanceof Uint8Array ? packed : new Uint8Array(packed);
  if (packed.length < 32 || packed[0] !== 87 || packed[1] !== 83 || packed[2] !== 67 || packed[3] !== 48 || packed[4] !== 53 || packed[5] !== 0 || packed[6] !== 0 || packed[7] !== 0) {
    throw new Error('Invalid WSC05 header');
  }
  var dv = new DataView(packed.buffer, packed.byteOffset, packed.byteLength);
  var wscFlags = dv.getUint32(8, true), nfuncs = dv.getUint32(12, true), origOpsLen = dv.getUint32(16, true);
  var metaLen = dv.getUint32(20, true), nchunks = dv.getUint32(24, true), ppmdMask = dv.getUint32(28, true);
  if (nchunks !== 28 || 32 + 4 * nchunks + metaLen > packed.length) { throw new Error('Truncated WSC05 header'); }
  var rfnUseElem = (wscFlags & 2) !== 0, enableBlkFold = (wscFlags & 4) !== 0;
  var enableUniT = (wscFlags & 32) !== 0, enableInlBe = (wscFlags & 64) !== 0;
  var bodyLebWidth = (wscFlags >>> 8) & 7;
  if (bodyLebWidth !== 0 && (bodyLebWidth < 2 || bodyLebWidth > 5)) { throw new Error('Bad WSC05 body size width'); }
  var off = 32 + 4 * nchunks;
  var metaSecs = packed.subarray(off, off + metaLen); off += metaLen;
  var chunks = new Array(nchunks);
  for (var ci = 0; ci < nchunks; ci++) {
    var cl = dv.getUint32(32 + 4 * ci, true);
    if (off + cl > packed.length) { throw new Error('Truncated WSC05 chunk'); }
    chunks[ci] = packed.subarray(off, off + cl); off += cl;
  }
  if (off !== packed.length) { throw new Error('WSC05 trailing bytes'); }
  if (ppmdMask) {
    if (typeof ppmdDecode !== 'function') { throw new Error('WSC05 requires ppmdDecode'); }
    for (var pi0 = 0; pi0 < nchunks; pi0++) {
      if (ppmdMask & (1 << pi0)) {
        var pcb = chunks[pi0];
        if (pcb.length < 6) { throw new Error('Truncated WSC05 PPMd7 chunk'); }
        var pdv = new DataView(pcb.buffer, pcb.byteOffset, pcb.byteLength);
        var pOutLen = pdv.getUint32(0, true), pOrd = pcb[4], pMem = pcb[5];
        if (pOrd < 2 || pOrd > 64 || pMem < 1 || pMem > 128) { throw new Error('WSC05 bad PPMd7 params'); }
        var pDec = ppmdDecode(pcb.subarray(6), pOutLen, pOrd, pMem);
        if (!pDec || pDec.length !== pOutLen) { throw new Error('WSC05 PPMd7 len mismatch'); }
        chunks[pi0] = pDec instanceof Uint8Array ? pDec : new Uint8Array(pDec);
      }
    }
  }

  var uVal = 0;
  function readUleb(b, i) { var v = 0, s = 0, c; do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128); uVal = v >>> 0; return i; }
  function readBeLeb(b, i) { var v = 0, c; do { c = b[i++]; v = ((v << 7) | (c & 127)) >>> 0; } while (c & 128); uVal = v; return i; }
  function skipLeb(b, i) { while (b[i++] & 128) {} return i; }
  function skipRef(b, i) { var c = b[i]; return (c === 0x63 || c === 0x64) ? skipLeb(b, i + 1) : (i + 1); }
  function skipBT(b, i) {
    var c = b[i];
    if (c === 0x40 || (c >= 0x68 && c <= 0x73) || (c >= 0x7B && c <= 0x7F)) { return i + 1; }
    if (c === 0x63 || c === 0x64) { return skipLeb(b, i + 1); }
    return skipLeb(b, i);
  }
  function skipFbImms(b, i, sub) {
    if (sub <= 1 || sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16 || (sub >= 20 && sub <= 23)) { return skipLeb(b, i); }
    if ((sub >= 2 && sub <= 5) || (sub >= 8 && sub <= 10) || (sub >= 17 && sub <= 19)) { return skipLeb(b, skipLeb(b, i)); }
    if (sub === 24 || sub === 25) { return skipLeb(b, skipLeb(b, skipLeb(b, i + 1))); }
    if (sub === 15 || (sub >= 26 && sub <= 31)) { return i; }
    throw new Error('WSC05 unknown FB ' + sub);
  }
  function putUleb(out, pos, v) { v >>>= 0; while (v >= 128) { out[pos++] = (v & 127) | 128; v >>>= 7; } out[pos++] = v; return pos; }
  function putUlebFixed(out, pos, v, width) { v >>>= 0; for (var i = 0; i < width; i++) { var b = (v >>> (7 * i)) & 127; if (i + 1 < width) { b |= 128; } out[pos++] = b; } return pos; }
  function putSleb(out, pos, v) {
    v |= 0;
    while (true) {
      var b = v & 127; v >>= 7;
      if ((v === 0 && !(b & 64)) || (v === -1 && (b & 64))) { out[pos++] = b; return pos; }
      out[pos++] = b | 128;
    }
  }
  function ulebLen(v) { var n = 1; v >>>= 0; while (v >= 128) { v >>>= 7; n++; } return n; }
  function ensureCap(buf, need) {
    if (need <= buf.length) { return buf; }
    var cap = buf.length; while (cap < need) { cap *= 2; }
    var nb = new Uint8Array(cap); nb.set(buf); return nb;
  }

  function decodeIntStream(hdr, tags, esc, escP0, escP1, escP23) {
    var hdv = new DataView(hdr.buffer, hdr.byteOffset, hdr.byteLength);
    var fl = hdr[0], nTop = hdr[1], nMtf = hdr[2], dh = hdr[3], nFr = hdr[4], count = hdv.getUint32(5, true);
    var out = new Int32Array(count);
    if (!count) { return out; }
    if (tags.length !== count) { throw new Error('WSC05 int tag len'); }
    var signed = (fl & 1) !== 0, useIdent = (fl & 2) !== 0, escMode = (fl >> 2) & 3, useMx = (fl & 16) !== 0;
    var ho = 9, fr = new Uint32Array(nFr);
    for (var fi = 0; fi < nFr; fi++) { fr[fi] = hdv.getUint32(ho, true); ho += 4; }
    ho += 4;
    var top = new Int32Array(nTop);
    if (useIdent) { for (var ti = 0; ti < nTop; ti++) { top[ti] = ti; } }
    else {
      var dp = ho;
      for (var ti2 = 0; ti2 < nTop; ti2++) { dp = readUleb(hdr, dp); top[ti2] = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0); }
    }
    var effNf = useMx ? 1 : nFr, baseDel = nTop + nMtf, endDel = baseDel + 2 * dh, baseFr = 255 - effNf;
    var mx = (useMx && useIdent) ? (nTop - 1) : -1;
    var cache = new Int32Array(nMtf || 1), cLen = 0, prev = 0, ep = 0;
    var ib = 0, i0 = 0, i1 = 0, i2 = 0, i3 = 0, p2 = null, p3 = null;
    if (escMode === 3) {
      var n3 = 0; for (var k0 = 0; k0 < esc.length; k0++) { if (esc[k0] >= 3) { n3++; } }
      p2 = escP23.subarray(0, n3); p3 = escP23.subarray(n3);
    }
    for (var i = 0; i < count; i++) {
      var t = tags[i], v;
      if (t < nTop) { v = top[t]; if (useMx && !signed && v > mx) { mx = v; } out[i] = v; prev = v; continue; }
      if (useMx && t === baseFr) {
        v = ++mx;
        if (nMtf) { var lm0 = cLen < nMtf ? cLen++ : nMtf - 1; for (var k0m = lm0; k0m > 0; k0m--) { cache[k0m] = cache[k0m - 1]; } cache[0] = v; }
        out[i] = v; prev = v; continue;
      }
      if (t < baseDel) {
        var mi = t - nTop; v = cache[mi];
        if (mi > 0) { for (var j = mi; j > 0; j--) { cache[j] = cache[j - 1]; } cache[0] = v; }
        out[i] = v; prev = v; continue;
      }
      if (t < endDel) { v = (prev + (t - baseDel - dh)) | 0; }
      else if (!useMx && t >= baseFr && t < 255) { var fidx = t - baseFr; v = fr[fidx] | 0; fr[fidx] = (fr[fidx] + 1) >>> 0; }
      else if (t === 255) {
        if (escMode === 0) { ep = readUleb(esc, ep); v = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0); }
        else if (escMode === 1) { ep = readBeLeb(esc, ep); v = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0); }
        else if (escMode === 2) { v = (((esc[ep] << 8) | esc[ep + 1]) - 32) | 0; ep += 2; }
        else {
          var nb = esc[ib++], uv = escP0[i0++];
          if (nb >= 2) { uv |= escP1[i1++] << 8; }
          if (nb >= 3) { uv |= p2[i2++] << 16; }
          if (nb >= 4) { uv = (uv | (p3[i3++] << 24)) >>> 0; }
          v = signed ? ((uv >>> 1) ^ -(uv & 1)) : (uv | 0);
        }
      } else { throw new Error('WSC05 bad int tag ' + t); }
      if (useMx && !signed && v > mx) { mx = v; }
      if (nMtf) {
        var lim = cLen < nMtf ? cLen++ : nMtf - 1;
        for (var k = lim; k > 0; k--) { cache[k] = cache[k - 1]; }
        cache[0] = v;
      }
      out[i] = v; prev = v;
    }
    return out;
  }

  function decodeFloatStream(hdr, tags, de) {
    var hdv = new DataView(hdr.buffer, hdr.byteOffset, hdr.byteLength);
    var w = hdr[0], nTop = hdr[1], nMtf = hdr[2], count = hdv.getUint32(3, true);
    var out = new Uint8Array(count * w);
    if (!count) { return out; }
    var ep = nTop * w, cacheOff = new Int32Array(nMtf || 1), cLen = 0, wp = 0;
    for (var i = 0; i < count; i++) {
      var t = tags[i], srcOff;
      if (t < nTop) { srcOff = t * w; }
      else if (t < nTop + nMtf) {
        var mi = t - nTop; srcOff = cacheOff[mi];
        if (mi > 0) { for (var j = mi; j > 0; j--) { cacheOff[j] = cacheOff[j - 1]; } cacheOff[0] = srcOff; }
      } else if (t === 255) {
        srcOff = ep; ep += w;
        if (nMtf) {
          var lim = cLen < nMtf ? cLen++ : nMtf - 1;
          for (var k = lim; k > 0; k--) { cacheOff[k] = cacheOff[k - 1]; }
          cacheOff[0] = srcOff;
        }
      } else { throw new Error('WSC05 bad float tag ' + t); }
      for (var b = 0; b < w; b++) { out[wp++] = de[srcOff + b]; }
    }
    return out;
  }

  function decodeElemSec(b) {
    if (b[0] === 0) { return { bytes: b.subarray(1), list: null }; }
    var edv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var cnt = edv.getUint32(1, true), bs = b.subarray(5);
    var list = new Int32Array(cnt), out = new Uint8Array(cnt * 4 + 16), p = 0;
    out[p++] = 1; out[p++] = 3; out[p++] = 0; p = putUleb(out, p, cnt);
    var got = 0;
    for (var bi = 0; bi < bs.length; bi++) {
      var by = bs[bi]; if (!by) { continue; }
      var base = bi << 3;
      for (var bit = 0; bit < 8; bit++) {
        if (by & (1 << bit)) { var fv = base + bit; list[got++] = fv; p = putUleb(out, p, fv); }
      }
    }
    if (got !== cnt) { throw new Error('WSC05 elem count'); }
    return { bytes: out.subarray(0, p), list: list };
  }

  function decodeFuncSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var fdv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var nf = fdv.getUint32(1, true), lrh = fdv.getUint32(5, true), lrt = fdv.getUint32(9, true), lre = fdv.getUint32(13, true), lrc = fdv.getUint32(17, true);
    var o = 21;
    var rh = b.subarray(o, o + lrh); o += lrh;
    var rt = b.subarray(o, o + lrt); o += lrt;
    var re = b.subarray(o, o + lre); o += lre;
    var rc = b.subarray(o, o + lrc);
    var rv = decodeIntStream(rh, rt, re);
    var out = new Uint8Array(nf * 3 + 8), p = putUleb(out, 0, nf), pc = 0, tmp = new Uint8Array(5);
    for (var i = 0; i < rv.length; i++) {
      pc = readUleb(rc, pc); var c = uVal, vl = putUleb(tmp, 0, rv[i]);
      out = ensureCap(out, p + c * vl + 8);
      for (var k = 0; k < c; k++) { for (var q = 0; q < vl; q++) { out[p++] = tmp[q]; } }
    }
    return out.subarray(0, p);
  }

  function decodeTypeSec(tm, cSup, cHt) {
    var tf = tm[0]; if (tf === 0) { return tm.subarray(1); }
    var supU16 = (tf & 2) !== 0, htU16 = (tf & 4) !== 0;
    var tdv = new DataView(tm.buffer, tm.byteOffset, tm.byteLength);
    var ngrp = tdv.getUint32(1, true), nOv = tdv.getUint32(5, true), lOv = tdv.getUint32(9, true);
    var lm = tdv.getUint32(13, true), lc = tdv.getUint32(17, true), lv = tdv.getUint32(21, true), lu = tdv.getUint32(25, true);
    var o = 29;
    var ovB = tm.subarray(o, o + lOv); o += lOv;
    var cm = tm.subarray(o, o + lm); o += lm;
    var cc = tm.subarray(o, o + lc); o += lc;
    var cv = tm.subarray(o, o + lv); o += lv;
    var cu = tm.subarray(o, o + lu);
    var ovArr = new Int32Array(nOv), po = 0, curO = -1;
    for (var oi = 0; oi < nOv; oi++) { po = readUleb(ovB, po); curO += uVal + 1; ovArr[oi] = curO; }
    var ovIdx = 0, sOrd = 0, pm = 0, ps = 0, pc = 0, pv = 0, ph = 0, pu = 0, tidx = 0;
    var cap = (lm + lc + lv + lu + cSup.length + cHt.length) * 4 + 65536;
    var out = new Uint8Array(cap), wp = putUleb(out, 0, ngrp);
    var sfN = new Int32Array(lm + 16), sf0 = new Int32Array(lm + 16), sf1 = new Int32Array(lm + 16);
    function nextSuper() {
      var sv;
      if (supU16) { sv = (cSup[ps] << 8) | cSup[ps + 1]; ps += 2; }
      else { ps = readBeLeb(cSup, ps); sv = uVal; }
      var isOv = (ovIdx < nOv && ovArr[ovIdx] === sOrd); if (isOv) { ovIdx++; }
      sOrd++; return isOv ? (sv | 0x40000000) : sv;
    }
    function putSuper(svTag) {
      var isOv = (svTag & 0x40000000) !== 0, sv = svTag & 0x3FFFFFFF;
      wp = putUleb(out, wp, sv);
      if (isOv) { out[wp - 1] |= 128; out[wp++] = 0; }
    }
    function readVt() {
      var vb = cv[pv++]; out[wp++] = vb;
      if (vb === 0x63 || vb === 0x64) {
        var hv;
        if (htU16) { hv = (((cHt[ph] << 8) | cHt[ph + 1]) - 32) | 0; ph += 2; }
        else { ph = readBeLeb(cHt, ph); hv = (uVal >>> 1) ^ -(uVal & 1); }
        wp = putSleb(out, wp, hv);
      }
    }
    for (var gi = 0; gi < ngrp; gi++) {
      var gm = cm[pm++], cnt = 1;
      out = ensureCap(out, wp + 32);
      if (gm === 0x4E) { pc = readUleb(cc, pc); cnt = uVal; out[wp++] = 0x4E; wp = putUleb(out, wp, cnt); }
      for (var ti = 0; ti < cnt; ti++) {
        var tk = cm[pm++];
        if (tk === 0x11) {
          var svt = nextSuper(), sv = svt & 0x3FFFFFFF;
          pc = readUleb(cc, pc); var nex = uVal;
          var snf = sfN[sv], sb0 = sf0[sv], sb1 = sf1[sv], sln = sb1 - sb0;
          out = ensureCap(out, wp + sln + nex * 8 + 32);
          out[wp++] = 0x50; out[wp++] = 1; putSuper(svt);
          out[wp++] = 0x5F; wp = putUleb(out, wp, snf + nex);
          var f0 = wp; out.set(out.subarray(sb0, sb1), wp); wp += sln;
          for (var ei = 0; ei < nex; ei++) { readVt(); out[wp++] = cu[pu++]; }
          sfN[tidx] = snf + nex; sf0[tidx] = f0; sf1[tidx] = wp;
        } else if ((tk & 0xF0) === 0x60) {
          var sb = tk & 3;
          if (sb) {
            pc = readUleb(cc, pc); var ns = uVal; out = ensureCap(out, wp + ns * 6 + 32);
            out[wp++] = sb === 1 ? 0x50 : 0x4F; wp = putUleb(out, wp, ns);
            for (var si = 0; si < ns; si++) { putSuper(nextSuper()); }
          }
          pc = readUleb(cc, pc); var np = uVal; out = ensureCap(out, wp + np * 7 + 32);
          out[wp++] = 0x60; wp = putUleb(out, wp, np);
          for (var pi = 0; pi < np; pi++) { readVt(); }
          pc = readUleb(cc, pc); var nr = uVal; out = ensureCap(out, wp + nr * 7 + 16);
          wp = putUleb(out, wp, nr);
          for (var ri = 0; ri < nr; ri++) { readVt(); }
        } else if ((tk & 0xF0) === 0x10) {
          var sb2 = (tk >> 1) & 3;
          if (sb2) {
            pc = readUleb(cc, pc); var ns2 = uVal; out = ensureCap(out, wp + ns2 * 6 + 32);
            out[wp++] = sb2 === 1 ? 0x50 : 0x4F; wp = putUleb(out, wp, ns2);
            for (var si2 = 0; si2 < ns2; si2++) { putSuper(nextSuper()); }
          }
          pc = readUleb(cc, pc); var nf = uVal; out = ensureCap(out, wp + nf * 8 + 32);
          out[wp++] = 0x5F; wp = putUleb(out, wp, nf);
          var f0b = wp;
          for (var fi2 = 0; fi2 < nf; fi2++) { readVt(); out[wp++] = cu[pu++]; }
          sfN[tidx] = nf; sf0[tidx] = f0b; sf1[tidx] = wp;
        } else {
          var sb3 = tk & 3; out = ensureCap(out, wp + 48);
          if (sb3) {
            pc = readUleb(cc, pc); var ns3 = uVal;
            out[wp++] = sb3 === 1 ? 0x50 : 0x4F; wp = putUleb(out, wp, ns3);
            for (var si3 = 0; si3 < ns3; si3++) { putSuper(nextSuper()); }
          }
          out[wp++] = 0x5E; readVt(); out[wp++] = cu[pu++];
        }
        tidx++;
      }
    }
    return out.subarray(0, wp);
  }

  function decodeGlobalSec(gm, tb, elemList) {
    var gf = gm[0]; if (gf === 0) { return gm.subarray(1); }
    var tU16 = (gf & 2) !== 0, fElem = (gf & 4) !== 0;
    var gdv = new DataView(gm.buffer, gm.byteOffset, gm.byteLength);
    var ng = gdv.getUint32(1, true), lt = gdv.getUint32(5, true), lfh = gdv.getUint32(9, true);
    var lft = gdv.getUint32(13, true), lfe = gdv.getUint32(17, true), lo = gdv.getUint32(21, true);
    var o = 25;
    var tags = gm.subarray(o, o + lt); o += lt;
    var fh = gm.subarray(o, o + lfh); o += lfh;
    var ft = gm.subarray(o, o + lft); o += lft;
    var fe = gm.subarray(o, o + lfe); o += lfe;
    var oth = gm.subarray(o, o + lo);
    var fVals = decodeIntStream(fh, ft, fe);
    var out = new Uint8Array(ng * 12 + lo + 64), wp = putUleb(out, 0, ng);
    var pt = 0, pf = 0, po = 0;
    for (var i = 0; i < ng; i++) {
      var tg = tags[i]; out = ensureCap(out, wp + 32);
      if (tg <= 2) {
        var ht;
        if (tU16) { ht = (((tb[pt] << 8) | tb[pt + 1]) - 32) | 0; pt += 2; }
        else { pt = readBeLeb(tb, pt); ht = (uVal >>> 1) ^ -(uVal & 1); }
        if (tg === 0) {
          out[wp++] = 0x64; wp = putSleb(out, wp, ht);
          out[wp++] = 0; out[wp++] = 0xFB; out[wp++] = 1; wp = putUleb(out, wp, ht); out[wp++] = 0x0B;
        } else if (tg === 1) {
          out[wp++] = 0x63; wp = putSleb(out, wp, ht);
          out[wp++] = 1; out[wp++] = 0xD0; out[wp++] = 0x71; out[wp++] = 0x0B;
        } else {
          out[wp++] = 0x63; wp = putSleb(out, wp, ht);
          out[wp++] = 1; out[wp++] = 0xD0; wp = putSleb(out, wp, ht); out[wp++] = 0x0B;
        }
      } else if (tg === 3 || tg === 4) {
        var fv = fVals[pf++]; if (fElem) { fv = elemList[fv]; }
        out[wp++] = 0x64; out[wp++] = 0; out[wp++] = tg === 3 ? 1 : 0; out[wp++] = 0xD2; wp = putUleb(out, wp, fv); out[wp++] = 0x0B;
      } else if (tg === 5) { out[wp++] = 0x6F; out[wp++] = 1; out[wp++] = 0xD0; out[wp++] = 0x72; out[wp++] = 0x0B; }
      else if (tg === 6) { out[wp++] = 0x7F; out[wp++] = 1; out[wp++] = 0x41; out[wp++] = 0; out[wp++] = 0x0B; }
      else if (tg === 7) { out[wp++] = 0x7E; out[wp++] = 1; out[wp++] = 0x42; out[wp++] = 0; out[wp++] = 0x0B; }
      else {
        var g0 = po; po = skipRef(oth, po) + 1;
        while (true) {
          var gop = oth[po++];
          if (gop === 0x0B) { break; }
          if (gop === 0x41 || gop === 0x42 || gop === 0x23 || gop === 0xD0 || gop === 0xD2) { po = skipLeb(oth, po); }
          else if (gop === 0x43) { po += 4; } else if (gop === 0x44) { po += 8; }
          else if (gop === 0xFB) { po = readUleb(oth, po); po = skipFbImms(oth, po, uVal); }
          else { throw new Error('WSC05 bad global op ' + gop); }
        }
        var gln = po - g0; out = ensureCap(out, wp + gln + 8);
        out.set(oth.subarray(g0, po), wp); wp += gln;
      }
    }
    return out.subarray(0, wp);
  }

  function decodeDataSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var ddv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var delim = b[1], nBpe = b[2], ilen = ddv.getUint16(3, true), nstr = ddv.getUint32(5, true), dlen = ddv.getUint16(9, true);
    var o = 11, initExpr = b.subarray(o, o + ilen); o += ilen;
    var dictB = b.subarray(o, o + dlen); o += dlen;
    var pool = b.subarray(o);
    if (nBpe) {
      var dOff = new Uint16Array(256), dLen = new Uint8Array(256), dp = 0;
      for (var di = 0; di < nBpe; di++) { var cd = dictB[dp], ln = dictB[dp + 1]; dOff[cd] = dp + 2; dLen[cd] = ln; dp += 2 + ln; }
      var exp = new Uint8Array(pool.length * 2 + 65536), ep = 0, pl0 = pool.length;
      for (var pi = 0; pi < pl0; pi++) {
        var bv = pool[pi], rl = dLen[bv];
        if (!rl) {
          if (ep >= exp.length) { exp = ensureCap(exp, ep + 65536); }
          exp[ep++] = bv;
        } else {
          if (ep + rl > exp.length) { exp = ensureCap(exp, ep + rl + 65536); }
          var ro = dOff[bv];
          for (var rj = 0; rj < rl; rj++) { exp[ep++] = dictB[ro + rj]; }
        }
      }
      pool = exp.subarray(0, ep);
    }
    var seg = new Uint8Array(pool.length + nstr * 2 + 64), sp = 0, p = 0, plen = pool.length;
    for (var si = 0; si < nstr; si++) {
      var s0 = p, cu = 0;
      while (p < plen) {
        var ch = pool[p];
        if (ch === delim) { break; }
        if (ch < 128) { p++; cu++; }
        else if ((ch & 0xE0) === 0xC0) { p += 2; cu++; }
        else if ((ch & 0xF0) === 0xE0) { p += 3; cu++; }
        else { p += 4; cu += 2; }
      }
      var slen = p - s0;
      if (sp + slen + 8 > seg.length) { seg = ensureCap(seg, sp + slen + 65536); }
      sp = putUleb(seg, sp, cu);
      seg.set(pool.subarray(s0, p), sp); sp += slen;
      p++;
    }
    var out = new Uint8Array(2 + ilen + 5 + sp), wp = 0;
    out[wp++] = 1; out[wp++] = 0; out.set(initExpr, wp); wp += ilen;
    wp = putUleb(out, wp, sp); out.set(seg.subarray(0, sp), wp); wp += sp;
    return out.subarray(0, wp);
  }

  function decodeLocCol(lm, htE) {
    if (lm[0] === 0) { return lm.subarray(1); }
    var ldv = new DataView(lm.buffer, lm.byteOffset, lm.byteLength);
    var ntop = lm[1], nf = ldv.getUint32(2, true), lsd = ldv.getUint32(6, true), lst = ldv.getUint32(10, true);
    var lnd = ldv.getUint32(14, true), lcn = ldv.getUint32(18, true), lvt = ldv.getUint32(22, true), lhh = ldv.getUint32(26, true), lht = ldv.getUint32(30, true);
    var o = 34;
    var sd = lm.subarray(o, o + lsd); o += lsd;
    var st = lm.subarray(o, o + lst); o += lst;
    var eNd = lm.subarray(o, o + lnd); o += lnd;
    var eCn = lm.subarray(o, o + lcn); o += lcn;
    var eVt = lm.subarray(o, o + lvt); o += lvt;
    var hh = lm.subarray(o, o + lhh); o += lhh;
    var htT = lm.subarray(o, o + lht);
    var top = new Array(ntop), p = 0;
    for (var ti = 0; ti < ntop; ti++) { p = readUleb(sd, p); top[ti] = sd.subarray(p, p + uVal); p += uVal; }
    var htVals = decodeIntStream(hh, htT, htE);
    var out = new Uint8Array((lnd + lcn + lvt + htVals.length * 3 + nf * 2) + 4096), wp = 0;
    var pnd = 0, pcn = 0, pvt = 0, pht = 0;
    for (var fi = 0; fi < nf; fi++) {
      var tg = st[fi];
      if (tg < 255) {
        var ts = top[tg]; out = ensureCap(out, wp + ts.length);
        out.set(ts, wp); wp += ts.length; continue;
      }
      pnd = readUleb(eNd, pnd); var nd = uVal;
      out = ensureCap(out, wp + nd * 12 + 8);
      wp = putUleb(out, wp, nd);
      for (var di = 0; di < nd; di++) {
        pcn = readUleb(eCn, pcn); wp = putUleb(out, wp, uVal);
        var vb = eVt[pvt++]; out[wp++] = vb;
        if (vb === 0x63 || vb === 0x64) { wp = putSleb(out, wp, htVals[pht++]); }
      }
    }
    return out.subarray(0, wp);
  }

  function loadSwap(sb) {
    var ns = sb.length >= 2 ? (sb[0] | (sb[1] << 8)) : 0;
    if (!ns) { return null; }
    var pairs = new Int32Array(ns * 2), mx = 0, sp = 2;
    for (var i = 0; i < ns; i++) {
      var a = sb[sp++]; sp = readUleb(sb, sp); var bv = uVal;
      pairs[i * 2] = a; pairs[i * 2 + 1] = bv;
      if (a > mx) { mx = a; } if (bv > mx) { mx = bv; }
    }
    var arr = new Int32Array(mx + 1).fill(-1);
    for (var j = 0; j < ns; j++) { var pa = pairs[j * 2], pb = pairs[j * 2 + 1]; arr[pa] = pb; arr[pb] = pa; }
    return arr;
  }

  var noncodeMisc = chunks[0], typeMain = chunks[1], typeCSup = chunks[2], typeCHt = chunks[3];
  var globalMain = chunks[4], globalTU16 = chunks[5], dataSec = chunks[6], hdrsB = chunks[7];
  var locMain = chunks[8], locHtEsc = chunks[9], opsB = chunks[10], locAll = chunks[11];
  var gTags = chunks[12], gEsc = chunks[13], rfnTags = chunks[14], rfnEsc = chunks[15];
  var i32Tags = chunks[16], i32Bl = chunks[17], i32P0 = chunks[18], i32P1 = chunks[19], i32P23 = chunks[20];
  var i64Raw = chunks[21], f32Tags = chunks[22], f32Esc = chunks[23], f64Tags = chunks[24], f64Esc = chunks[25];
  var typeTags = chunks[26], typeEsc = chunks[27];

  var mdv = new DataView(metaSecs.buffer, metaSecs.byteOffset, metaSecs.byteLength);
  var nsecs = metaSecs[0], mp = 1, ncp = 0, secIds = new Uint8Array(nsecs), secPayloads = new Array(nsecs), elemList = null;
  for (var si0 = 0; si0 < nsecs; si0++) {
    var sid0 = metaSecs[mp], elen0 = mdv.getUint32(mp + 1, true); mp += 5;
    secIds[si0] = sid0;
    if (sid0 === 1 || sid0 === 6 || sid0 === 10 || sid0 === 11) { secPayloads[si0] = null; }
    else {
      var eb0 = noncodeMisc.subarray(ncp, ncp + elen0); ncp += elen0;
      if (sid0 === 9) { var er = decodeElemSec(eb0); secPayloads[si0] = er.bytes; elemList = er.list; }
      else if (sid0 === 3) { secPayloads[si0] = decodeFuncSec(eb0); }
      else { secPayloads[si0] = eb0; }
    }
  }
  if (mp !== metaSecs.length || ncp !== noncodeMisc.length) { throw new Error('WSC05 noncode cursor mismatch'); }

  var hdv2 = new DataView(hdrsB.buffer, hdrsB.byteOffset, hdrsB.byteLength);
  var lSw = hdv2.getUint32(0, true), lFsw = hdv2.getUint32(4, true), lBp = hdv2.getUint32(8, true);
  var lGh = hdv2.getUint32(12, true), lRh = hdv2.getUint32(16, true), lIh = hdv2.getUint32(20, true);
  var lSh = hdv2.getUint32(24, true), lF3h = hdv2.getUint32(28, true), lF6h = hdv2.getUint32(32, true);
  var ho = 36;
  var swapB = hdrsB.subarray(ho, ho + lSw); ho += lSw;
  var fswapB = hdrsB.subarray(ho, ho + lFsw); ho += lFsw;
  var bpeB = hdrsB.subarray(ho, ho + lBp); ho += lBp;
  var gHdr = hdrsB.subarray(ho, ho + lGh); ho += lGh;
  var rfnHdr = hdrsB.subarray(ho, ho + lRh); ho += lRh;
  var i32Hdr = hdrsB.subarray(ho, ho + lIh); ho += lIh;
  var typeHdr = hdrsB.subarray(ho, ho + lSh); ho += lSh;
  var f32Hdr = hdrsB.subarray(ho, ho + lF3h); ho += lF3h;
  var f64Hdr = hdrsB.subarray(ho, ho + lF6h);

  var swapArr = loadSwap(swapB), hasSwap = swapArr !== null, maxSwap = hasSwap ? (swapArr.length - 1) : -1;
  var fswapArr = loadSwap(fswapB), hasFsw = fswapArr !== null, maxFsw = hasFsw ? (fswapArr.length - 1) : -1;
  function unmapT(v) { if (hasSwap && v >= 0 && v <= maxSwap) { var m = swapArr[v]; if (m >= 0) { return m; } } return v; }
  function unmapF(v) { if (hasFsw && v >= 0 && v <= maxFsw) { var m = fswapArr[v]; if (m >= 0) { return m; } } return v; }

  var nBpe = bpeB.length ? bpeB[0] : 0;
  var bpeOff = nBpe ? new Uint16Array(256) : null, bpeEnd = nBpe ? new Uint16Array(256) : null;
  var bpeCodes = nBpe ? new Uint8Array(nBpe) : null;
  if (nBpe) {
    var bpp = 1;
    for (var bi = 0; bi < nBpe; bi++) {
      var cb = bpeB[bpp], bln = bpeB[bpp + 1];
      bpeCodes[bi] = cb; bpeOff[cb] = bpp + 2; bpeEnd[cb] = bpp + 2 + bln; bpp += 2 + bln;
    }
  }

  var locBuf = decodeLocCol(locMain, locHtEsc);
  var gVals = decodeIntStream(gHdr, gTags, gEsc);
  var rfnVals = decodeIntStream(rfnHdr, rfnTags, rfnEsc);
  var i32Vals = decodeIntStream(i32Hdr, i32Tags, i32Bl, i32P0, i32P1, i32P23);
  var typeVals = decodeIntStream(typeHdr, typeTags, typeEsc);
  var f32Buf = decodeFloatStream(f32Hdr, f32Tags, f32Esc);
  var f64Buf = decodeFloatStream(f64Hdr, f64Tags, f64Esc);

  var lStarts = new Uint32Array(nfuncs), lEnds = new Uint32Array(nfuncs), lp = 0;
  for (var fi = 0; fi < nfuncs; fi++) {
    lStarts[fi] = lp; lp = readUleb(locBuf, lp); var nd2 = uVal;
    for (var di2 = 0; di2 < nd2; di2++) { lp = skipRef(locBuf, skipLeb(locBuf, lp)); }
    lEnds[fi] = lp;
  }

  var opKind = new Uint8Array(256), opToFb = new Int16Array(256).fill(-1);
  var fbMap = [0xC5,0xC6,0xC7,0xC8,0xC9,0xCA,0xCB,0xCC,0xCD,0xCE,0xCF,
               0xD7,0xD8,0xD9,0xDA,0xDB,0xDC,0xDD,0xDE,0xDF,0xE0,0xE1,0xE2,0xE3,0xE4,0xE5,0xE6,0xE7,0xE8,0xE9,0xEA];
  for (var fi3 = 0; fi3 < fbMap.length; fi3++) { opToFb[fbMap[fi3]] = fi3; opKind[fbMap[fi3]] = 10; }
  for (var c0 = 0x45; c0 <= 0xC4; c0++) { opKind[c0] = 1; }
  var k1 = [0x00,0x01,0x05,0x0A,0x0F,0x1A,0x1B,0x19,0xD1,0xD3,0xD4];
  for (var ki = 0; ki < k1.length; ki++) { opKind[k1[ki]] = 1; }
  var k2 = [0x07,0x08,0x0C,0x0D,0x18,0x25,0x26,0x3F,0x40,0xD0,0xD5,0xD6];
  for (var ki2 = 0; ki2 < k2.length; ki2++) { opKind[k2[ki2]] = 2; }
  opKind[0x10] = (enableInlBe || hasFsw) ? 40 : 2; opKind[0x12] = (enableInlBe || hasFsw) ? 40 : 2;
  opKind[0x14] = (enableInlBe || hasSwap) ? 21 : 2; opKind[0x15] = (enableInlBe || hasSwap) ? 21 : 2;
  opKind[0x20] = 3; opKind[0x21] = 3; opKind[0x22] = 3;
  opKind[0x23] = 4; opKind[0x24] = 4; opKind[0xD2] = 5; opKind[0x41] = 6; opKind[0x42] = 7;
  opKind[0x43] = 8; opKind[0x44] = 9; opKind[0x0B] = 22;
  opKind[0x02] = 11; opKind[0x03] = 11; opKind[0x04] = 11; opKind[0x06] = 11; opKind[0x1F] = 20;
  opKind[0x09] = 12; opKind[0x0E] = 13; opKind[0x11] = 14; opKind[0x13] = 14; opKind[0x1C] = 15;
  for (var c2 = 0x28; c2 <= 0x3E; c2++) { opKind[c2] = 16; }
  opKind[0xFB] = 17; opKind[0xFC] = 18; opKind[0xFD] = 19;
  opKind[0xEB] = 23; opKind[0xEC] = 24; opKind[0xED] = 25; opKind[0xEE] = 26; opKind[0xEF] = 27;
  opKind[0xF0] = 28; opKind[0xF1] = 29; opKind[0xF2] = 30; opKind[0xF3] = 31; opKind[0xF4] = 32;
  opKind[0xF5] = 33; opKind[0xF6] = 34; opKind[0xF7] = 35; opKind[0xF8] = 36;
  if (enableBlkFold) { opKind[0xF9] = 37; opKind[0xFA] = 38; }
  if (nBpe) { for (var bi2 = 0; bi2 < nBpe; bi2++) { opKind[bpeCodes[bi2]] = 39; } }
  var idiomB0 = new Uint8Array(39), idiomB1 = new Uint8Array(39);
  idiomB0[23]=0x02; idiomB1[23]=0x40; idiomB0[24]=0x03; idiomB1[24]=0x40; idiomB0[25]=0x04; idiomB1[25]=0x40;
  idiomB0[26]=0x02; idiomB1[26]=0x7F; idiomB0[27]=0x04; idiomB1[27]=0x7F;
  idiomB0[28]=0xD0; idiomB1[28]=0x71; idiomB0[29]=0xD0; idiomB1[29]=0x73; idiomB0[30]=0xD0; idiomB1[30]=0x72;
  idiomB0[31]=0x08; idiomB1[31]=0x00; idiomB0[32]=0xD6; idiomB1[32]=0x00; idiomB0[33]=0x0C; idiomB1[33]=0x00;
  idiomB0[34]=0x0D; idiomB1[34]=0x00; idiomB0[35]=0x0D; idiomB1[35]=0x01; idiomB0[36]=0x20; idiomB1[36]=0x00;

  var rawOps = new Uint8Array(origOpsLen), rp = 0;
  var oStarts = new Uint32Array(nfuncs), oEnds = new Uint32Array(nfuncs);
  var src = opsB, p = 0, send = opsB.length, savedP = -1;
  var ploc = 0, pg = 0, prfn = 0, pi32 = 0, pi64 = 0, pf32 = 0, pf64 = 0, pt = 0;

  for (var fj = 0; fj < nfuncs; fj++) {
    oStarts[fj] = rp; var depth = 1, runStart = p;
    while (true) {
      if (p === send && savedP >= 0) {
        while (runStart < p) { rawOps[rp++] = src[runStart++]; }
        src = opsB; p = savedP; send = opsB.length; savedP = -1; runStart = p;
      }
      var op = src[p++], kd = opKind[op];
      if (kd === 1) { continue; }
      if (kd === 2) { while (src[p++] & 128) {} continue; }
      if (kd === 39) {
        var rEnd0 = p - 1; while (runStart < rEnd0) { rawOps[rp++] = src[runStart++]; }
        savedP = p; src = bpeB; p = bpeOff[op]; send = bpeEnd[op]; runStart = p; continue;
      }
      if (kd === 22) {
        if (--depth === 0) {
          while (runStart < p) { rawOps[rp++] = src[runStart++]; }
          if (savedP >= 0) {
            if (p !== send) { throw new Error('WSC05 BPE crossed func boundary'); }
            src = opsB; p = savedP; send = opsB.length; savedP = -1;
          }
          break;
        }
        continue;
      }
      if (kd >= 23 && kd <= 36) {
        var rEnd = p - 1; while (runStart < rEnd) { rawOps[rp++] = src[runStart++]; }
        if (kd <= 27) { depth++; }
        rawOps[rp++] = idiomB0[kd]; rawOps[rp++] = idiomB1[kd];
        runStart = p; continue;
      }
      if (kd === 37 || kd === 38) {
        var rEndB = p - 1; while (runStart < rEndB) { rawOps[rp++] = src[runStart++]; }
        depth++; rawOps[rp++] = 0x02; rawOps[rp++] = kd === 37 ? 0x64 : 0x63;
        if (enableUniT) { rp = putSleb(rawOps, rp, typeVals[pt++]); }
        else { p = readUleb(src, p); rp = putSleb(rawOps, rp, unmapT(uVal)); }
        runStart = p; continue;
      }
      if (kd === 3) {
        var rEnd3 = p - 1; while (runStart < rEnd3) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = op; var lb; do { lb = locAll[ploc++]; rawOps[rp++] = lb; } while (lb & 128);
        runStart = p; continue;
      }
      if (kd === 4) {
        var rEnd4 = p - 1; while (runStart < rEnd4) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = op; rp = putUleb(rawOps, rp, gVals[pg++]); runStart = p; continue;
      }
      if (kd === 5) {
        var rEnd5 = p - 1; while (runStart < rEnd5) { rawOps[rp++] = src[runStart++]; }
        var rfv = rfnVals[prfn++]; if (rfnUseElem) { rfv = elemList[rfv]; }
        rawOps[rp++] = 0xD2; rp = putUleb(rawOps, rp, rfv); runStart = p; continue;
      }
      if (kd === 6) {
        var rEnd6 = p - 1; while (runStart < rEnd6) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = 0x41; rp = putSleb(rawOps, rp, i32Vals[pi32++]); runStart = p; continue;
      }
      if (kd === 10) {
        var rEnd10 = p - 1; while (runStart < rEnd10) { rawOps[rp++] = src[runStart++]; }
        var sub = opToFb[op]; rawOps[rp++] = 0xFB; rawOps[rp++] = sub;
        if (sub === 0 || sub === 1) {
          rp = putUleb(rawOps, rp, typeVals[pt++]);
        } else if (sub === 5 || (enableUniT && sub >= 2 && sub <= 4)) {
          rp = putUleb(rawOps, rp, typeVals[pt++]);
          var fEnd = skipLeb(src, p); while (p < fEnd) { rawOps[rp++] = src[p++]; }
        } else if (enableUniT && sub >= 20 && sub <= 23) {
          rp = putSleb(rawOps, rp, typeVals[pt++]);
        } else if (enableUniT && (sub === 24 || sub === 25)) {
          var dpU = skipLeb(src, p + 1); while (p < dpU) { rawOps[rp++] = src[p++]; }
          rp = putSleb(rawOps, rp, typeVals[pt++]); rp = putSleb(rawOps, rp, typeVals[pt++]);
        } else if (enableInlBe || hasSwap) {
          if (sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16) {
            p = enableInlBe ? readBeLeb(src, p) : readUleb(src, p); rp = putUleb(rawOps, rp, unmapT(uVal));
          } else if (sub === 8 || sub === 9 || sub === 10 || (sub >= 17 && sub <= 19)) {
            p = enableInlBe ? readBeLeb(src, p) : readUleb(src, p); rp = putUleb(rawOps, rp, unmapT(uVal));
            var feU = skipLeb(src, p); while (p < feU) { rawOps[rp++] = src[p++]; }
          } else {
            var peU = skipFbImms(src, p, sub); while (p < peU) { rawOps[rp++] = src[p++]; }
          }
        } else {
          var pe3 = skipFbImms(src, p, sub); while (p < pe3) { rawOps[rp++] = src[p++]; }
        }
        runStart = p; continue;
      }
      if (kd === 40) {
        var rEnd40 = p - 1; while (runStart < rEnd40) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = op; p = enableInlBe ? readBeLeb(src, p) : readUleb(src, p);
        rp = putUleb(rawOps, rp, unmapF(uVal)); runStart = p; continue;
      }
      if (kd === 21) {
        var rEnd21 = p - 1; while (runStart < rEnd21) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = op; p = enableInlBe ? readBeLeb(src, p) : readUleb(src, p);
        rp = putUleb(rawOps, rp, unmapT(uVal)); runStart = p; continue;
      }
      if (kd === 7) {
        var rEnd7 = p - 1; while (runStart < rEnd7) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = 0x42; var b64; do { b64 = i64Raw[pi64++]; rawOps[rp++] = b64; } while (b64 & 128);
        runStart = p; continue;
      }
      if (kd === 8) {
        var rEnd8 = p - 1; while (runStart < rEnd8) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = 0x43; rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++];
        runStart = p; continue;
      }
      if (kd === 9) {
        var rEnd9 = p - 1; while (runStart < rEnd9) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = 0x44; for (var k8 = 0; k8 < 8; k8++) { rawOps[rp++] = f64Buf[pf64++]; }
        runStart = p; continue;
      }
      if (kd === 11 || kd === 20) {
        depth++;
        if (enableUniT && (src[p] === 0x63 || src[p] === 0x64)) {
          while (runStart < p) { rawOps[rp++] = src[runStart++]; }
          rawOps[rp++] = src[p++]; rp = putSleb(rawOps, rp, typeVals[pt++]);
          runStart = p;
        } else { p = skipBT(src, p); }
        if (kd === 20) {
          p = readUleb(src, p); var nc2 = uVal;
          for (var ci2 = 0; ci2 < nc2; ci2++) { var ck2 = src[p++]; if (ck2 === 0 || ck2 === 1) { p = skipLeb(src, p); } p = skipLeb(src, p); }
        }
      } else if (kd === 12) {
        p = skipLeb(src, p);
        if (--depth === 0) {
          while (runStart < p) { rawOps[rp++] = src[runStart++]; }
          if (savedP >= 0) {
            if (p !== send) { throw new Error('WSC05 BPE crossed func boundary'); }
            src = opsB; p = savedP; send = opsB.length; savedP = -1;
          }
          break;
        }
      } else if (kd === 13) { p = readUleb(src, p); var nt2 = uVal + 1; for (var ti3 = 0; ti3 < nt2; ti3++) { p = skipLeb(src, p); } }
      else if (kd === 14) { p = skipLeb(src, skipLeb(src, p)); }
      else if (kd === 15) { p = readUleb(src, p); var nst2 = uVal; for (var si3 = 0; si3 < nst2; si3++) { p = skipRef(src, p); } }
      else if (kd === 16) { p = readUleb(src, p); if (uVal & 0x40) { p = skipLeb(src, p); } p = skipLeb(src, p); }
      else if (kd === 17) { p = readUleb(src, p); p = skipFbImms(src, p, uVal); }
      else if (kd === 18) {
        p = readUleb(src, p); var fs2 = uVal;
        if (fs2 === 8 || fs2 === 10 || fs2 === 12 || fs2 === 14) { p = skipLeb(src, skipLeb(src, p)); }
        else if (fs2 === 9 || fs2 === 11 || fs2 === 13 || (fs2 >= 15 && fs2 <= 17)) { p = skipLeb(src, p); }
      } else if (kd === 19) {
        p = readUleb(src, p); var ss2 = uVal;
        if (ss2 <= 11 || ss2 === 92 || ss2 === 93) { p = readUleb(src, p); if (uVal & 0x40) { p = skipLeb(src, p); } p = skipLeb(src, p); }
        else if (ss2 === 12 || ss2 === 13) { p += 16; }
        else if (ss2 >= 21 && ss2 <= 34) { p += 1; }
        else if (ss2 >= 84 && ss2 <= 91) { p = readUleb(src, p); if (uVal & 0x40) { p = skipLeb(src, p); } p = skipLeb(src, p) + 1; }
      } else { throw new Error('WSC05 bad op ' + op); }
    }
    oEnds[fj] = rp;
  }
  if (savedP >= 0) {
    if (p !== send) { throw new Error('WSC05 BPE tail'); }
    p = savedP;
  }
  if (p !== opsB.length || rp !== origOpsLen || ploc !== locAll.length || pg !== gVals.length || prfn !== rfnVals.length || pi32 !== i32Vals.length || pi64 !== i64Raw.length || pf32 !== f32Buf.length || pf64 !== f64Buf.length || pt !== typeVals.length) {
    throw new Error('WSC05 stream cursor mismatch');
  }

  var codeLen = ulebLen(nfuncs);
  for (var fk = 0; fk < nfuncs; fk++) { var bsz = (lEnds[fk] - lStarts[fk]) + (oEnds[fk] - oStarts[fk]); codeLen += (bodyLebWidth || ulebLen(bsz)) + bsz; }
  var total = 8;
  for (var si4 = 0; si4 < nsecs; si4++) {
    var sid4 = secIds[si4];
    if (sid4 === 10) { total += 1 + ulebLen(codeLen) + codeLen; }
    else {
      if (sid4 === 1) { secPayloads[si4] = decodeTypeSec(typeMain, typeCSup, typeCHt); }
      else if (sid4 === 6) { secPayloads[si4] = decodeGlobalSec(globalMain, globalTU16, elemList); }
      else if (sid4 === 11) { secPayloads[si4] = decodeDataSec(dataSec); }
      total += 1 + ulebLen(secPayloads[si4].length) + secPayloads[si4].length;
    }
  }
  var out = new Uint8Array(total), wp = 0;
  out[0] = 0; out[1] = 97; out[2] = 115; out[3] = 109; out[4] = 1; wp = 8;
  for (var si5 = 0; si5 < nsecs; si5++) {
    var sid5 = secIds[si5]; out[wp++] = sid5;
    if (sid5 === 10) {
      wp = putUleb(out, wp, codeLen); wp = putUleb(out, wp, nfuncs);
      for (var fm = 0; fm < nfuncs; fm++) {
        var ls2 = lStarts[fm], le2 = lEnds[fm], os2 = oStarts[fm], oe2 = oEnds[fm];
        var bszOut = (le2 - ls2) + (oe2 - os2);
        wp = bodyLebWidth ? putUlebFixed(out, wp, bszOut, bodyLebWidth) : putUleb(out, wp, bszOut);
        out.set(locBuf.subarray(ls2, le2), wp); wp += (le2 - ls2);
        out.set(rawOps.subarray(os2, oe2), wp); wp += (oe2 - os2);
      }
    } else {
      var pl = secPayloads[si5]; wp = putUleb(out, wp, pl.length); out.set(pl, wp); wp += pl.length;
    }
  }
  return out;
};
"""


_JS_MIN_CACHE = None


def get_wsc05_js_unpacker(minified=True):
    """Return strict-mode self-contained JS defining globalThis.__minecraftUnpackWsc05."""
    if not minified:
        return WSC05_JS_UNPACKER
    global _JS_MIN_CACHE
    if _JS_MIN_CACHE is not None:
        return _JS_MIN_CACHE
    repo = os.path.dirname(_SCRIPTS_DIR)
    uglify_bin = os.path.join(repo, "build", "teavm", "source", "core", "node_modules", "uglify-js", "bin", "uglifyjs")
    node_bin = shutil.which("node")
    if node_bin and os.path.isfile(uglify_bin):
        try:
            with tempfile.TemporaryDirectory(prefix="wsc05-min-") as td:
                in_p = os.path.join(td, "in.js"); out_p = os.path.join(td, "out.js")
                with open(in_p, "w", encoding="utf-8", newline="\n") as f:
                    f.write(WSC05_JS_UNPACKER)
                r = subprocess.run(
                    [node_bin, uglify_bin, in_p, "-c", "directives=false", "-m",
                     "-b", "beautify=false,inline_script=true", "-o", out_p],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30,
                )
                if r.returncode == 0 and os.path.isfile(out_p):
                    mn = open(out_p, "r", encoding="utf-8").read()
                    if mn and ("'use strict'" in mn or '"use strict"' in mn) and not re.search(r"</script|<!--|\]\]>", mn, re.I):
                        _JS_MIN_CACHE = mn
                        return _JS_MIN_CACHE
        except (OSError, subprocess.SubprocessError):
            pass
    _JS_MIN_CACHE = wsc04._minify_js_safe(WSC05_JS_UNPACKER)
    return _JS_MIN_CACHE


# =============================================================================
# PART 4: SELFCHECK (PURE XZ + MOCK & REAL 13-CHUNK PPMD7 + WORKER + V8)
# =============================================================================

def selfcheck(wasm_paths=None):
    repo = os.path.dirname(_SCRIPTS_DIR)
    if wasm_paths is None:
        wasm_paths = []
        for rel in ("build/engine/classes263.wasm", "site/wasm-gc/minecraft_web_wgsl.wasm"):
            p = os.path.join(repo, rel)
            if os.path.isfile(p): wasm_paths.append(p)
    node = shutil.which("node")
    if not node:
        raise RuntimeError("node not found for WSC05 selfcheck")

    js_min = get_wsc05_js_unpacker(minified=True)
    print(f"WSC05 JS unpacker: {len(WSC05_JS_UNPACKER):,} B raw -> {len(js_min):,} B min -> {len(lzma.compress(js_min.encode(), preset=9)):,} B xz", flush=True)

    node_unit = r"""
'use strict';
const fs = require('fs'), vm = require('vm');
const src = fs.readFileSync(process.argv[1], 'utf8');
const ctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, Int16Array, Uint16Array, DataView, Array, Error, Math });
ctx.globalThis = ctx; vm.runInContext(src, ctx);
const wctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, Int16Array, Uint16Array, DataView, Array, Error, Math });
wctx.globalThis = wctx;
vm.runInContext("'use strict'; globalThis.__minecraftUnpackWsc05 = " + ctx.__minecraftUnpackWsc05.toString() + ";", wctx);
for (const bad of [
  new Uint8Array(0),
  new Uint8Array(32),
  new Uint8Array([87,83,67,48,52,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,28,0,0,0,0,0,0,0]),
  new Uint8Array([87,83,67,48,53,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,99,0,0,0,0,0,0,0]),
]) {
  let ok = false; try { wctx.__minecraftUnpackWsc05(bad); } catch (e) { ok = true; }
  if (!ok) throw new Error('Accepted malformed WSC05');
}
console.log('UNIT_PASS');
"""
    with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
        tf.write(js_min); js_p = tf.name
    try:
        subprocess.run([node, "--check", js_p], check=True)
        subprocess.run([node, "-e", node_unit, js_p], check=True)
        for wp in wasm_paths:
            raw = open(wp, "rb").read()
            want_sha = hashlib.sha256(raw).hexdigest()

            xz_mb, rlen = pack_wsc05_xz(raw, preset=6, extreme=False, multiblock=True)
            flat = lzma.decompress(xz_mb)
            assert unpack_wsc05(flat) == raw, f"Python pure-XZ roundtrip failed on {wp}"

            def mock_enc(b, order, mem_mb): return zlib.compress(b, 6)
            def mock_dec(c, out_len, order, mem_mb): return zlib.decompress(c)
            xz_hyb, _ = pack_wsc05_xz(raw, preset=6, extreme=False, multiblock=True,
                                      ppmd_encode=mock_enc, ppmd_decode=mock_dec)
            flat_h = lzma.decompress(xz_hyb)
            assert unpack_wsc05(flat_h, ppmd_decode=mock_dec) == raw, f"Python hybrid roundtrip failed on {wp}"

            node_rt = r"""
'use strict';
const fs = require('fs'), vm = require('vm'), crypto = require('crypto'), zlib = require('zlib');
vm.runInThisContext(fs.readFileSync(process.argv[1], 'utf8'));
const flatPure = fs.readFileSync(process.argv[2]);
const flatHyb = fs.readFileSync(process.argv[3]);
const wantSha = process.argv[4];
(async () => {
  const t0 = performance.now();
  const out = globalThis.__minecraftUnpackWsc05(flatPure);
  const tCold = performance.now() - t0;
  const sha = crypto.createHash('sha256').update(out).digest('hex');
  if (sha !== wantSha) throw new Error('Pure SHA mismatch');
  const outH = globalThis.__minecraftUnpackWsc05(flatHyb, (src, outLen, ord, mem) => new Uint8Array(zlib.inflateSync(src)));
  const shaH = crypto.createHash('sha256').update(outH).digest('hex');
  if (shaH !== wantSha) throw new Error('Hybrid SHA mismatch');
  const dvH = new DataView(flatHyb.buffer, flatHyb.byteOffset, flatHyb.byteLength);
  if (dvH.getUint32(28, true) !== 0) {
    let rejP = false; try { globalThis.__minecraftUnpackWsc05(flatHyb); } catch (e) { rejP = true; }
    if (!rejP) throw new Error('Accepted hybrid WSC05 without ppmdDecode');
  }
  const t1 = performance.now();
  globalThis.__minecraftUnpackWsc05(flatPure);
  const tWarm = performance.now() - t1;
  if (!WebAssembly.validate(out, { builtins: ['js-string'] })) throw new Error('WebAssembly.validate failed');
  await WebAssembly.compile(out, { builtins: ['js-string'] });
  const bad = new Uint8Array(flatPure.length + 1); bad.set(flatPure);
  let rej = false; try { globalThis.__minecraftUnpackWsc05(bad); } catch (e) { rej = true; }
  if (!rej) throw new Error('Trailing byte accepted');
  console.log(`PASS len=${out.length} cold=${tCold.toFixed(1)}ms warm=${tWarm.toFixed(1)}ms sha=${sha.slice(0,16)}`);
})().catch(e => { console.error(e); process.exit(1); });
"""
            with tempfile.TemporaryDirectory() as td:
                p1 = os.path.join(td, "p.wsc05"); p2 = os.path.join(td, "h.wsc05")
                open(p1, "wb").write(flat); open(p2, "wb").write(flat_h)
                r = subprocess.run([node, "-e", node_rt, js_p, p1, p2, want_sha], capture_output=True, text=True, check=True)
                print(f"  {os.path.basename(wp):26s}: WSC05_raw={rlen:10,d} | xz6_mb={len(xz_mb):9,d} | {r.stdout.strip()}", flush=True)

        # End-to-end REAL 13-chunk PPMd7 + REAL p-loader decoder.wasm + minecraft_xz_loader.js check
        loader_js_p = os.path.join(repo, "scripts", "minecraft_xz_loader.js")
        zig_bin = shutil.which("zig")
        if not zig_bin:
            cand = os.path.join(os.path.expanduser("~"), "Tools", "zig-0.16.0", "zig.exe")
            if os.path.isfile(cand): zig_bin = cand
        if wasm_paths and zig_bin and os.path.isfile(loader_js_p):
            try:
                import minecraft_xz as _mxz
                loader_wasm = _mxz.build_decoder(zig_bin)
                wp0 = wasm_paths[0]
                raw0 = open(wp0, "rb").read()
                want_sha0 = hashlib.sha256(raw0).hexdigest()
                enc_p = lambda d, o, m: _mxz.ppmd7_encode(d, order=o, mem_mb=m, zig=zig_bin)
                dec_p = lambda c, n, o, m: _mxz.ppmd7_decode(c, n, order=o, mem_mb=m, zig=zig_bin)
                flat_p, parts_p, pnames = pack_wsc05_parts(raw0, ppmd_encode=enc_p, ppmd_decode=dec_p)
                mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(flat_p)) + b"wsc05"
                sp_p = wsc05_multiblock_specs(parts_p, ppmd_names=pnames, prefix=mcxz_hdr)
                xz_p = build_multiblock_xz(sp_p, preset=6, extreme=False, dict_mib=64, max_workers=6)
                ct_p = b"MCXC001\x00" + struct.pack("<II", len(mcxz_hdr) + len(flat_p), len(xz_p)) + xz_p
                node_real = r"""
'use strict';
const fs = require('fs'), vm = require('vm'), crypto = require('crypto');
vm.runInThisContext(fs.readFileSync(process.argv[1], 'utf8'));
vm.runInThisContext(fs.readFileSync(process.argv[2], 'utf8'));
const lw = fs.readFileSync(process.argv[3]), ct = fs.readFileSync(process.argv[4]), want = process.argv[5];
(async () => {
  const mod = await WebAssembly.compile(lw);
  const t0 = performance.now();
  const rawArch = await globalThis.__minecraftXZRawDecode(ct, mod);
  const ents = globalThis.__minecraftArchiveUnpack(rawArch);
  const pInst = await WebAssembly.instantiate(mod, {});
  const out = globalThis.__minecraftUnpackWsc05(ents.wsc05, globalThis.__minecraftMakePpmd7Decoder(pInst));
  const ms = performance.now() - t0;
  const sha = crypto.createHash('sha256').update(out).digest('hex');
  if (sha !== want) throw new Error('Real PPMd7 SHA mismatch');
  if (!WebAssembly.validate(out, { builtins: ['js-string'] })) throw new Error('validate failed');
  await WebAssembly.compile(out, { builtins: ['js-string'] });
  console.log(`REAL_PPMD7_PASS total=${ms.toFixed(1)}ms len=${out.length} sha=${sha.slice(0,16)}`);
})().catch(e => { console.error(e); process.exit(1); });
"""
                with tempfile.TemporaryDirectory() as td:
                    lw_f = os.path.join(td, "loader.wasm"); ct_f = os.path.join(td, "p.mcxc")
                    open(lw_f, "wb").write(loader_wasm); open(ct_f, "wb").write(ct_p)
                    rr = subprocess.run([node, "-e", node_real, loader_js_p, js_p, lw_f, ct_f, want_sha0],
                                        capture_output=True, text=True, check=True)
                    print(f"  {os.path.basename(wp0):26s}: PPMd7({len(pnames):2d} chunks) xz6_mb={len(xz_p):9,d} | {rr.stdout.strip()}", flush=True)
            except ImportError:
                pass
    finally:
        os.unlink(js_p)
    print("WSC05_SELFCHECK_PASS", flush=True)
    return 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--selfcheck", action="store_true")
    ap.add_argument("wasm", nargs="*")
    args = ap.parse_args()
    if args.selfcheck:
        raise SystemExit(selfcheck(args.wasm or None))
    ap.error("use --selfcheck")
