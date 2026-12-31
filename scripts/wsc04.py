#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""WSC04: 100% lossless structural transform, Canon v2 index canonicalizer,
optional shared-PPMd7 hybrid packer, and multi-block CRC32 XZ packer for WASM-GC & WASM-MVP.

Public Python API (zero circular imports; stdlib only):
    WSC04_MAGIC                                    -> b"WSC04\\x00\\x00\\x00"
    PPMD7_DEFAULT_SPEC                             -> 12-chunk optimal (order, mem_mb) PPMd7 map
    canonicalize_wasm(wasm_bytes, ...)             -> lossless V8-valid WASM bytes (Canon v2)
    remap_funcmap(funcmap_text, fmap)              -> remapped wasm-opt --symbolmap text
    pack_wsc04(wasm_bytes, ...)                    -> verified bit-exact WSC04 bytes (or None)
    pack_wsc04_parts(wasm_bytes, ...)              -> (flat_bytes, parts_list, ppmd_names)
    unpack_wsc04(packed, ppmd_decode=None)         -> exact original WASM bytes
    wsc04_multiblock_specs(parts, ppmd_names=(), prefix=b"") -> [(name, blob, lc, lp, pb, copy_only), ...]
    build_multiblock_xz(specs, ...)                -> standard CRC32 multi-block .xz (decoder.wasm safe)
    pack_wsc04_xz(wasm_bytes, ...)                 -> (xz_bytes, wsc04_raw_len)
    WSC04_JS_UNPACKER                              -> strict-mode self-contained JS source
    get_wsc04_js_unpacker(minified=True)           -> JS defining globalThis.__minecraftUnpackWsc04

PPMd7 Shared-Decoder Contract:
    - Python encoder callback: ppmd_encode(raw_bytes: bytes, order: int, mem_mb: int) -> bytes
    - Python verify callback : ppmd_decode(comp_bytes: bytes, out_len: int, order: int, mem_mb: int) -> bytes
    - Browser JS callback    : ppmdDecode(src: Uint8Array, outLen: number, order: number, memMb: number) -> Uint8Array
    - When ppmd_encode is None, WSC04 produces pure XZ-compressible chunks (ppmdMask == 0; JS needs no callback).
    - When ppmd_encode is given, selected chunks (data_sec + 4 tag streams) are pre-compressed with
      PPMd7, prefixed with <IBB(outLen, order, memMb), flagged in ppmdMask, and stored inside the
      standard multi-block .xz as LZMA2 uncompressed-copy blocks (~32 B overhead per 200 KB, <0.5 ms).

CLI selfcheck:
    python scripts/wsc04.py --selfcheck
"""
import argparse
import array
import collections
import threading
from concurrent.futures import ThreadPoolExecutor
import hashlib
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys

if __package__:
    from .buildlib import paths
else:
    from buildlib import paths
import tempfile
import zlib

WSC04_MAGIC = b"WSC04\x00\x00\x00"

# Optimal (order, mem_mb) per chunk for shared PPMd7 (all 11 non-data chunks fit in 4-8 MB RAM;
# data_sec uses 32 MB and clamps cleanly via ppmd_mem_cap_mb). Saves -64.8 KB over pure WSC04 XZ9e.
PPMD7_DEFAULT_SPEC = {
    "data_sec": (12, 32),
    "type_main": (2, 8),
    "type_c_super": (2, 4),
    "loc_col_main": (2, 8),
    "g_tags": (8, 8),
    "rfn_tags": (10, 8),
    "i32_tags": (6, 8),
    "i32_esc_bl": (3, 4),
    "i32_esc_p0": (4, 8),
    "i32_esc_p23": (4, 8),
    "f64_tags": (2, 4),
    "sset_tags": (5, 8),
}

# 31 unused 1-byte opcodes for 0xFB sub 0..30
_FB_TO_OP = tuple(range(0xC5, 0xD0)) + tuple(range(0xD7, 0xEB))
_OP_TO_FB = {op: sub for sub, op in enumerate(_FB_TO_OP)}

# 14 permanently illegal WASM opcodes (0xEB..0xF8) + 2 block-ref opcodes (0xF9..0xFA)
_OP_BLK_V   = 0xEB  # 0x02 0x40
_OP_LOOP_V  = 0xEC  # 0x03 0x40
_OP_IF_V    = 0xED  # 0x04 0x40
_OP_BLK_I32 = 0xEE  # 0x02 0x7F
_OP_IF_I32  = 0xEF  # 0x04 0x7F
_OP_RN15    = 0xF0  # 0xD0 0x71
_OP_RN13    = 0xF1  # 0xD0 0x73
_OP_RN14    = 0xF2  # 0xD0 0x72
_OP_THROW0  = 0xF3  # 0x08 0x00
_OP_BRNN0   = 0xF4  # 0xD6 0x00
_OP_BR0     = 0xF5  # 0x0C 0x00
_OP_BRIF0   = 0xF6  # 0x0D 0x00
_OP_BRIF1   = 0xF7  # 0x0D 0x01
_OP_LGET0   = 0xF8  # 0x20 0x00
_OP_BLK_REF = 0xF9  # 0x02 0x64 <uleb T>
_OP_BLK_RN  = 0xFA  # 0x02 0x63 <uleb T>

ESC_ULEB      = 0
ESC_BE_LEB    = 1
ESC_U16_BE_32 = 2
ESC_LEN_PLANE = 3


# =============================================================================
# LOW-LEVEL LEB / BE_LEB / WASM SECTION HELPERS (SELF-CONTAINED)
# =============================================================================

def _uleb(buf, i):
    v = s = 0
    while True:
        c = buf[i]; i += 1
        v |= (c & 0x7F) << s
        if not (c & 0x80):
            return v, i
        s += 7


def _sleb(buf, i):
    v = s = 0
    while True:
        c = buf[i]; i += 1
        v |= (c & 0x7F) << s
        s += 7
        if not (c & 0x80):
            if c & 0x40:
                v |= -(1 << s)
            return v, i


def _put_uleb(out, v):
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)


def _encode_uleb(v):
    out = bytearray()
    _put_uleb(out, v)
    return bytes(out)


def _encode_sleb(v):
    out = bytearray()
    while True:
        b = v & 0x7F
        v >>= 7
        if (v == 0 and not (b & 0x40)) or (v == -1 and (b & 0x40)):
            out.append(b)
            return bytes(out)
        out.append(b | 0x80)


def _put_be_leb(out, v):
    """MSB-first 7-bit varint (MIDI VLQ): bit 7 = 1 on all bytes except last."""
    if v < 0x80:
        out.append(v)
    elif v < 0x4000:
        out.append(0x80 | (v >> 7)); out.append(v & 0x7F)
    elif v < 0x200000:
        out.append(0x80 | (v >> 14)); out.append(0x80 | ((v >> 7) & 0x7F)); out.append(v & 0x7F)
    elif v < 0x10000000:
        out.append(0x80 | (v >> 21)); out.append(0x80 | ((v >> 14) & 0x7F))
        out.append(0x80 | ((v >> 7) & 0x7F)); out.append(v & 0x7F)
    else:
        out.append(0x80 | (v >> 28)); out.append(0x80 | ((v >> 21) & 0x7F))
        out.append(0x80 | ((v >> 14) & 0x7F)); out.append(0x80 | ((v >> 7) & 0x7F)); out.append(v & 0x7F)


def _be_leb(buf, i):
    v = 0
    while True:
        c = buf[i]; i += 1
        v = (v << 7) | (c & 0x7F)
        if not (c & 0x80):
            return v, i


def _zz_enc(v):
    return (v << 1) if v >= 0 else ((-v << 1) - 1)


def _zz_dec(z):
    return (z >> 1) ^ -(z & 1)


def _skip_leb(buf, i):
    while buf[i] & 0x80:
        i += 1
    return i + 1


def _skip_reftype(buf, i):
    if buf[i] in (0x63, 0x64):
        return _skip_leb(buf, i + 1)
    return i + 1


def _skip_limits(buf, i):
    flags = buf[i]; i += 1
    i = _skip_leb(buf, i)
    if flags & 1:
        i = _skip_leb(buf, i)
    return i


def _name_at(buf, i):
    n, i = _uleb(buf, i)
    return buf[i:i + n], i + n


def _skip_blocktype(buf, i):
    c = buf[i]
    if c == 0x40:
        return i + 1
    if c in (0x63, 0x64):
        return _skip_leb(buf, i + 1)
    if (0x68 <= c <= 0x73) or (0x7B <= c <= 0x7F):
        return i + 1
    return _skip_leb(buf, i)


def _skip_fb_imms(buf, p, sub):
    if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16, 20, 21, 22, 23):
        return _skip_leb(buf, p)
    if sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
        return _skip_leb(buf, _skip_leb(buf, p))
    if sub in (15, 26, 27, 28, 29, 30, 31):
        return p
    if sub in (24, 25):
        return _skip_leb(buf, _skip_leb(buf, _skip_leb(buf, p + 1)))
    return -1


def _skip_simd_imms(buf, p, sub):
    if sub <= 11 or sub in (92, 93):
        al, p = _uleb(buf, p)
        if al & 0x40:
            p = _skip_leb(buf, p)
        return _skip_leb(buf, p)
    if sub in (12, 13):
        return p + 16
    if 21 <= sub <= 34:
        return p + 1
    if 84 <= sub <= 91:
        al, p = _uleb(buf, p)
        if al & 0x40:
            p = _skip_leb(buf, p)
        return _skip_leb(buf, p) + 1
    return p


def _sections_of(data):
    i = 8; n = len(data)
    while i < n:
        sid = data[i]; i += 1
        slen, i = _uleb(data, i)
        if i + slen > n:
            raise ValueError("truncated WASM section")
        yield sid, i, slen
        i += slen


# =============================================================================
# PART 1: CANON V2 (top16ft + asc-ft + pure first-use globals, SELF-CONTAINED)
# =============================================================================

def remap_funcmap(funcmap_text, fmap):
    """Remap wasm-opt --symbolmap lines ('<idx>:<name>') through old_idx -> new_idx."""
    if not fmap:
        return funcmap_text
    remapped = []
    for line in funcmap_text.splitlines():
        if ":" not in line:
            continue
        idx_s, name = line.split(":", 1)
        try:
            old_i = int(idx_s)
        except ValueError:
            continue
        new_i = fmap[old_i] if 0 <= old_i < len(fmap) else old_i
        remapped.append((new_i, name))
    remapped.sort(key=lambda x: x[0])
    return "".join(f"{i}:{nm}\n" for i, nm in remapped)


def canonicalize_wasm(wasm_bytes, cluster_funcs=True, hot_ftype_sort=True, hot_ft_top=16,
                      canon_globals=True, return_funcmap=False):
    """Lossless Canon v2: top-K hot-call ftypes first, remaining ftypes in Binaryen ascending
    --reorder-types order (clustered by skeleton + loc_sig), plus top-64/first-use globals."""
    data = wasm_bytes
    fmap = None
    if cluster_funcs:
        data, fmap = _canonicalize_funcs(data, hot_ftype_sort=hot_ftype_sort, hot_ft_top=hot_ft_top)
    if canon_globals:
        data = _canonicalize_globals(data, top_k=64)
    if return_funcmap:
        return data, fmap
    return data


def _canonicalize_funcs(wasm, hot_ftype_sort=True, hot_ft_top=16):
    secs = {sid: (start, slen) for sid, start, slen in _sections_of(wasm) if sid != 0}
    if 3 not in secs or 10 not in secs:
        return wasm, None
    imp_funcs = 0
    if 2 in secs:
        p = secs[2][0]; nimp, p = _uleb(wasm, p)
        for _ in range(nimp):
            _, p = _name_at(wasm, p); _, p = _name_at(wasm, p)
            k = wasm[p]; p += 1
            if k == 0: _, p = _uleb(wasm, p); imp_funcs += 1
            elif k == 1: p = _skip_limits(wasm, _skip_reftype(wasm, p))
            elif k == 2: p = _skip_limits(wasm, p)
            elif k == 3: p = _skip_reftype(wasm, p) + 1
            elif k == 4: _, p = _uleb(wasm, p)
            else: return wasm, None

    p = secs[3][0]; nf, p = _uleb(wasm, p)
    if nf < 2:
        return wasm, None
    ftypes = []
    for _ in range(nf):
        t, p = _uleb(wasm, p); ftypes.append(t)

    p = secs[10][0]; nf2, p = _uleb(wasm, p)
    if nf != nf2:
        return wasm, None
    bodies = []; skel_keys = []; call_cnt = collections.Counter()
    for fi in range(nf):
        bsz, p = _uleb(wasm, p); b0 = p; bend = p + bsz
        bodies.append((b0, bend))
        l0 = p; nd, p = _uleb(wasm, p)
        for _ in range(nd):
            _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
        loc_sig = wasm[l0:p]
        skel = bytearray()
        while p < bend:
            op = wasm[p]; p += 1; skel.append(op)
            if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                pass
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                p = _skip_blocktype(wasm, p)
                if op == 0x1F:
                    nc, p = _uleb(wasm, p)
                    for _ in range(nc):
                        ck = wasm[p]; p += 1
                        if ck in (0, 1): p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
            elif op in (0x10, 0x12):
                v, p = _uleb(wasm, p); call_cnt[v] += 1
            elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x14, 0x15, 0x18, 0x20, 0x21, 0x22,
                        0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                p = _skip_leb(wasm, p)
            elif op == 0x0E:
                nt, p = _uleb(wasm, p)
                for _ in range(nt + 1): p = _skip_leb(wasm, p)
            elif op in (0x11, 0x13): p = _skip_leb(wasm, _skip_leb(wasm, p))
            elif op == 0x1C:
                nt, p = _uleb(wasm, p)
                for _ in range(nt): p = _skip_reftype(wasm, p)
            elif 0x28 <= op <= 0x3E:
                al, p = _uleb(wasm, p)
                if al & 0x40: p = _skip_leb(wasm, p)
                p = _skip_leb(wasm, p)
            elif op == 0x43: p += 4
            elif op == 0x44: p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p); skel.append(sub & 0xFF); p = _skip_fb_imms(wasm, p, sub)
                if p < 0: return wasm, None
            elif op == 0xFC:
                sub, p = _uleb(wasm, p)
                if sub <= 7: pass
                elif sub in (8, 10, 12, 14): p = _skip_leb(wasm, _skip_leb(wasm, p))
                elif sub in (9, 11, 13, 15, 16, 17): p = _skip_leb(wasm, p)
                else: return wasm, None
            elif op == 0xFD:
                sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
            else:
                return wasm, None
        skel_keys.append((ftypes[fi], bytes(skel[:24]), hashlib.blake2b(skel, digest_size=8).digest(), loc_sig, bend - b0))

    if hot_ftype_sort:
        ft_calls = collections.Counter()
        for fi in range(nf):
            ft_calls[ftypes[fi]] += call_cnt[imp_funcs + fi]
        ft_by_calls = sorted(set(ftypes), key=lambda t: (-ft_calls[t], t))
        if hot_ft_top and hot_ft_top > 0:
            top_ft_rank = {ft: r for r, ft in enumerate(ft_by_calls[:hot_ft_top])}
            order_def = sorted(
                range(nf),
                key=lambda i: (
                    0 if skel_keys[i][0] in top_ft_rank else 1,
                    top_ft_rank[skel_keys[i][0]] if skel_keys[i][0] in top_ft_rank else skel_keys[i][0],
                    skel_keys[i][1], skel_keys[i][2], skel_keys[i][3], skel_keys[i][4], i,
                ),
            )
        else:
            ft_rank = {ft: r for r, ft in enumerate(ft_by_calls)}
            order_def = sorted(
                range(nf),
                key=lambda i: (ft_rank[skel_keys[i][0]], skel_keys[i][1], skel_keys[i][2], skel_keys[i][3], skel_keys[i][4], i),
            )
    else:
        order_def = sorted(
            range(nf),
            key=lambda i: (skel_keys[i][0], skel_keys[i][1], skel_keys[i][2], skel_keys[i][4], i),
        )

    fmap = list(range(imp_funcs + nf))
    for new_d, old_d in enumerate(order_def):
        fmap[imp_funcs + old_d] = imp_funcs + new_d

    out = bytearray(wasm[:8])
    for sid, start, slen in _sections_of(wasm):
        if sid == 3:
            buf = bytearray(_encode_uleb(nf))
            for old_d in order_def: _put_uleb(buf, ftypes[old_d])
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 6:
            p = start; ng, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(ng))
            for _ in range(ng):
                g0 = p; p = _skip_reftype(wasm, p) + 1; buf += wasm[g0:p]
                while True:
                    op = wasm[p]; p += 1; buf.append(op)
                    if op == 0x0B: break
                    elif op == 0xD2: v, p = _uleb(wasm, p); _put_uleb(buf, fmap[v])
                    elif op in (0x23, 0x41, 0x42, 0xD0): ep = _skip_leb(wasm, p); buf += wasm[p:ep]; p = ep
                    elif op == 0x43: buf += wasm[p:p + 4]; p += 4
                    elif op == 0x44: buf += wasm[p:p + 8]; p += 8
                    elif op == 0xFB:
                        s0 = p; sub, p = _uleb(wasm, p); ep = _skip_fb_imms(wasm, p, sub)
                        if ep < 0: return wasm, None
                        buf += wasm[s0:ep]; p = ep
                    else: return wasm, None
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 7:
            p = start; ne, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(ne))
            for _ in range(ne):
                b0 = p; _, p = _name_at(wasm, p); kind = wasm[p]; kpos = p + 1; idx, p = _uleb(wasm, kpos)
                if kind == 0: buf += wasm[b0:kpos] + _encode_uleb(fmap[idx])
                else: buf += wasm[b0:p]
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 8:
            st, _ = _uleb(wasm, start); buf = _encode_uleb(fmap[st])
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 9:
            p = start; end = start + slen; ne, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(ne))
            ok = True
            for _ in range(ne):
                fl, p = _uleb(wasm, p)
                if fl == 3:
                    ek = wasm[p]; p += 1
                    if ek != 0: ok = False; break
                    cnt, p = _uleb(wasm, p); idxs = []
                    for _ in range(cnt): v, p = _uleb(wasm, p); idxs.append(fmap[v])
                    idxs = sorted(set(idxs))
                    _put_uleb(buf, 3); buf.append(0); _put_uleb(buf, len(idxs))
                    for v in idxs: _put_uleb(buf, v)
                elif fl == 0:
                    _put_uleb(buf, 0); e0 = p
                    while wasm[p] != 0x0B: p += 1
                    p += 1; buf += wasm[e0:p]
                    cnt, p = _uleb(wasm, p); _put_uleb(buf, cnt)
                    for _ in range(cnt): v, p = _uleb(wasm, p); _put_uleb(buf, fmap[v])
                else: ok = False; break
            if not ok or p != end: return wasm, None
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 10:
            c_out = bytearray(_encode_uleb(nf))
            for old_d in order_def:
                b0, bend = bodies[old_d]; p = b0; nd, p = _uleb(wasm, p)
                for _ in range(nd): _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
                fbuf = bytearray(wasm[b0:p]); run = p
                while p < bend:
                    op = wasm[p]; p += 1
                    if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                        pass
                    elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                        p = _skip_blocktype(wasm, p)
                        if op == 0x1F:
                            nc, p = _uleb(wasm, p)
                            for _ in range(nc):
                                ck = wasm[p]; p += 1
                                if ck in (0, 1): p = _skip_leb(wasm, p)
                                p = _skip_leb(wasm, p)
                    elif op in (0x10, 0x12, 0xD2):
                        fbuf += wasm[run:p]; v, p = _uleb(wasm, p); _put_uleb(fbuf, fmap[v]); run = p
                    elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x14, 0x15, 0x18, 0x20, 0x21, 0x22,
                                0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD5, 0xD6):
                        p = _skip_leb(wasm, p)
                    elif op == 0x0E:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt + 1): p = _skip_leb(wasm, p)
                    elif op in (0x11, 0x13): p = _skip_leb(wasm, _skip_leb(wasm, p))
                    elif op == 0x1C:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt): p = _skip_reftype(wasm, p)
                    elif 0x28 <= op <= 0x3E:
                        al, p = _uleb(wasm, p)
                        if al & 0x40: p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
                    elif op == 0x43: p += 4
                    elif op == 0x44: p += 8
                    elif op == 0xFB: sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                    elif op == 0xFC:
                        sub, p = _uleb(wasm, p)
                        if sub <= 7: pass
                        elif sub in (8, 10, 12, 14): p = _skip_leb(wasm, _skip_leb(wasm, p))
                        else: p = _skip_leb(wasm, p)
                    elif op == 0xFD: sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
                fbuf += wasm[run:bend]; _put_uleb(c_out, len(fbuf)); c_out += fbuf
            out.append(sid); _put_uleb(out, len(c_out)); out += c_out
        else:
            out.append(sid); _put_uleb(out, slen); out += wasm[start:start + slen]
    return bytes(out), fmap


def _canonicalize_globals(wasm, top_k=64):
    secs = {sid: (start, slen) for sid, start, slen in _sections_of(wasm) if sid != 0}
    if 6 not in secs or 10 not in secs:
        return wasm
    imp_g = 0
    if 2 in secs:
        p = secs[2][0]; nimp, p = _uleb(wasm, p)
        for _ in range(nimp):
            _, p = _name_at(wasm, p); _, p = _name_at(wasm, p)
            k = wasm[p]; p += 1
            if k == 0: _, p = _uleb(wasm, p)
            elif k == 1: p = _skip_limits(wasm, _skip_reftype(wasm, p))
            elif k == 2: p = _skip_limits(wasm, p)
            elif k == 3: p = _skip_reftype(wasm, p) + 1; imp_g += 1
            elif k == 4: _, p = _uleb(wasm, p)
            else: return wasm

    g_start, g_len = secs[6]
    p = g_start; ng, p = _uleb(wasm, p)
    if ng < 2:
        return wasm
    g_defs = []; g_refs = []
    for _ in range(ng):
        g0 = p; p = _skip_reftype(wasm, p) + 1
        refs = []
        while True:
            op = wasm[p]; p += 1
            if op == 0x0B: break
            elif op == 0x23: v, p = _uleb(wasm, p); refs.append(v)
            elif op in (0x41, 0x42, 0xD0, 0xD2): p = _skip_leb(wasm, p)
            elif op == 0x43: p += 4
            elif op == 0x44: p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                if p < 0: return wasm
            else: return wasm
        g_defs.append(wasm[g0:p]); g_refs.append(refs)
    if p != g_start + g_len:
        return wasm

    c_start, _ = secs[10]
    p = c_start; nf, p = _uleb(wasm, p)
    g_cnt = collections.Counter(); first_use = {}; u_ord = 0
    for _ in range(nf):
        bsz, p = _uleb(wasm, p); bend = p + bsz
        nd, p = _uleb(wasm, p)
        for _ in range(nd): _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
        while p < bend:
            op = wasm[p]; p += 1
            if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                pass
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                p = _skip_blocktype(wasm, p)
                if op == 0x1F:
                    nc, p = _uleb(wasm, p)
                    for _ in range(nc):
                        ck = wasm[p]; p += 1
                        if ck in (0, 1): p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
            elif op in (0x23, 0x24):
                v, p = _uleb(wasm, p); g_cnt[v] += 1
                if v not in first_use: first_use[v] = u_ord; u_ord += 1
            elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                        0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                p = _skip_leb(wasm, p)
            elif op == 0x0E:
                nt, p = _uleb(wasm, p)
                for _ in range(nt + 1): p = _skip_leb(wasm, p)
            elif op in (0x11, 0x13): p = _skip_leb(wasm, _skip_leb(wasm, p))
            elif op == 0x1C:
                nt, p = _uleb(wasm, p)
                for _ in range(nt): p = _skip_reftype(wasm, p)
            elif 0x28 <= op <= 0x3E:
                al, p = _uleb(wasm, p)
                if al & 0x40: p = _skip_leb(wasm, p)
                p = _skip_leb(wasm, p)
            elif op == 0x43: p += 4
            elif op == 0x44: p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                if p < 0: return wasm
            elif op == 0xFC:
                sub, p = _uleb(wasm, p)
                if sub <= 7: pass
                elif sub in (8, 10, 12, 14): p = _skip_leb(wasm, _skip_leb(wasm, p))
                elif sub in (9, 11, 13, 15, 16, 17): p = _skip_leb(wasm, p)
                else: return wasm
            elif op == 0xFD: sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
            else: return wasm

    has_dep = [i for i in range(ng) if any(r >= imp_g for r in g_refs[i])]
    dep_set = set(has_dep)
    indep = [i for i in range(ng) if i not in dep_set]
    hot = [i for i in sorted(indep, key=lambda i: (-g_cnt[imp_g + i], first_use.get(imp_g + i, 1 << 30), i))[:top_k]]
    hot_set = set(hot)
    rest = sorted([i for i in indep if i not in hot_set], key=lambda i: (first_use.get(imp_g + i, 1 << 30), i))
    order_def = hot + rest + has_dep

    gmap = list(range(imp_g + ng))
    for new_d, old_d in enumerate(order_def):
        gmap[imp_g + old_d] = imp_g + new_d
    for new_d, old_d in enumerate(order_def):
        for r in g_refs[old_d]:
            if gmap[r] >= imp_g + new_d:
                return wasm

    out = bytearray(wasm[:8])
    for sid, start, slen in _sections_of(wasm):
        if sid == 6:
            buf = bytearray(_encode_uleb(ng))
            for old_d in order_def:
                gb = g_defs[old_d]
                if not g_refs[old_d]:
                    buf += gb
                else:
                    q = _skip_reftype(gb, 0) + 1; buf += gb[:q]
                    while q < len(gb):
                        op = gb[q]; q += 1; buf.append(op)
                        if op == 0x0B: break
                        elif op == 0x23: v, q = _uleb(gb, q); _put_uleb(buf, gmap[v])
                        elif op in (0x41, 0x42, 0xD0, 0xD2): ep = _skip_leb(gb, q); buf += gb[q:ep]; q = ep
                        elif op == 0x43: buf += gb[q:q + 4]; q += 4
                        elif op == 0x44: buf += gb[q:q + 8]; q += 8
                        elif op == 0xFB:
                            s0 = q; sub, q = _uleb(gb, q); ep = _skip_fb_imms(gb, q, sub)
                            buf += gb[s0:ep]; q = ep
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 7:
            p = start; ne, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(ne))
            for _ in range(ne):
                b0 = p; _, p = _name_at(wasm, p); kind = wasm[p]; kpos = p + 1; idx, p = _uleb(wasm, kpos)
                if kind == 3: buf += wasm[b0:kpos] + _encode_uleb(gmap[idx])
                else: buf += wasm[b0:p]
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 9:
            p = start; end = start + slen; ne, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(ne))
            ok = True
            for _ in range(ne):
                fl, p = _uleb(wasm, p)
                if fl == 3:
                    s0 = p; p += 1; cnt, p = _uleb(wasm, p)
                    for _ in range(cnt): p = _skip_leb(wasm, p)
                    _put_uleb(buf, 3); buf += wasm[s0:p]
                elif fl == 0:
                    _put_uleb(buf, 0)
                    while True:
                        op = wasm[p]; p += 1; buf.append(op)
                        if op == 0x0B: break
                        elif op == 0x23: v, p = _uleb(wasm, p); _put_uleb(buf, gmap[v])
                        elif op in (0x41, 0x42): ep = _skip_leb(wasm, p); buf += wasm[p:ep]; p = ep
                        else: ok = False; break
                    if not ok: break
                    s0 = p; cnt, p = _uleb(wasm, p)
                    for _ in range(cnt): p = _skip_leb(wasm, p)
                    buf += wasm[s0:p]
                else: ok = False; break
            if not ok or p != end: return wasm
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 11:
            p = start; end = start + slen; nd, p = _uleb(wasm, p); buf = bytearray(_encode_uleb(nd))
            ok = True
            for _ in range(nd):
                mode, p = _uleb(wasm, p); _put_uleb(buf, mode)
                if mode == 2: m, p = _uleb(wasm, p); _put_uleb(buf, m)
                if mode in (0, 2):
                    while True:
                        op = wasm[p]; p += 1; buf.append(op)
                        if op == 0x0B: break
                        elif op == 0x23: v, p = _uleb(wasm, p); _put_uleb(buf, gmap[v])
                        elif op in (0x41, 0x42): ep = _skip_leb(wasm, p); buf += wasm[p:ep]; p = ep
                        else: ok = False; break
                    if not ok: break
                elif mode != 1: ok = False; break
                sz, p = _uleb(wasm, p); _put_uleb(buf, sz); buf += wasm[p:p + sz]; p += sz
            if not ok or p != end: return wasm
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 10:
            p = start; nf2, p = _uleb(wasm, p); c_out = bytearray(_encode_uleb(nf2))
            for _ in range(nf2):
                bsz, p = _uleb(wasm, p); b0 = p; bend = p + bsz
                nd, p = _uleb(wasm, p)
                for _ in range(nd): _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
                fbuf = bytearray(wasm[b0:p]); run = p
                while p < bend:
                    op = wasm[p]; p += 1
                    if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                        pass
                    elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                        p = _skip_blocktype(wasm, p)
                        if op == 0x1F:
                            nc, p = _uleb(wasm, p)
                            for _ in range(nc):
                                ck = wasm[p]; p += 1
                                if ck in (0, 1): p = _skip_leb(wasm, p)
                                p = _skip_leb(wasm, p)
                    elif op in (0x23, 0x24):
                        fbuf += wasm[run:p]; v, p = _uleb(wasm, p); _put_uleb(fbuf, gmap[v]); run = p
                    elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                                0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                        p = _skip_leb(wasm, p)
                    elif op == 0x0E:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt + 1): p = _skip_leb(wasm, p)
                    elif op in (0x11, 0x13): p = _skip_leb(wasm, _skip_leb(wasm, p))
                    elif op == 0x1C:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt): p = _skip_reftype(wasm, p)
                    elif 0x28 <= op <= 0x3E:
                        al, p = _uleb(wasm, p)
                        if al & 0x40: p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
                    elif op == 0x43: p += 4
                    elif op == 0x44: p += 8
                    elif op == 0xFB: sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                    elif op == 0xFC:
                        sub, p = _uleb(wasm, p)
                        if sub <= 7: pass
                        elif sub in (8, 10, 12, 14): p = _skip_leb(wasm, _skip_leb(wasm, p))
                        else: p = _skip_leb(wasm, p)
                    elif op == 0xFD: sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
                fbuf += wasm[run:bend]; _put_uleb(c_out, len(fbuf)); c_out += fbuf
            out.append(sid); _put_uleb(out, len(c_out)); out += c_out
        else:
            out.append(sid); _put_uleb(out, slen); out += wasm[start:start + slen]
    return bytes(out)


# =============================================================================
# PART 2: UNIFIED INTEGER STREAM V2 (BE_LEB / U16_BE_32 / LEN_PLANES / ULEB)
# =============================================================================

def _encode_int_stream_v4(vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=(), esc_mode=ESC_BE_LEB):
    n_front = len(frontiers)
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
            _put_uleb(db, _zz_enc(v) if signed else v)
        dict_b = bytes(db)

    fr = list(frontiers)
    base_mtf = n_top; base_del = n_top + n_mtf; base_fr = 255 - n_front
    cache = []; tags = bytearray(); esc_vals = []; prev = 0
    for v in vals:
        if use_ident:
            if 0 <= v < n_top: tags.append(v); prev = v; continue
        else:
            ti = top_map.get(v)
            if ti is not None: tags.append(ti); prev = v; continue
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
            for fi in range(n_front):
                if v == fr[fi]: hit_fr = fi; fr[fi] = v + 1; break
            if hit_fr >= 0: tags.append(base_fr + hit_fr)
            else: tags.append(255); esc_vals.append(v)
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf: cache.pop()
        prev = v

    actual_mode = esc_mode
    if actual_mode == ESC_U16_BE_32 and esc_vals:
        if min(esc_vals) < -32 or max(esc_vals) > 65503:
            actual_mode = ESC_BE_LEB

    flags = (1 if signed else 0) | (2 if use_ident else 0) | ((actual_mode & 3) << 2)
    hdr = bytearray(struct.pack("<BBBBBI", flags, n_top, n_mtf, d_half, n_front, len(vals)))
    for f0 in frontiers: hdr += struct.pack("<I", f0)
    hdr += struct.pack("<I", len(dict_b)) + dict_b

    if actual_mode == ESC_ULEB:
        eb = bytearray()
        for v in esc_vals: _put_uleb(eb, _zz_enc(v) if signed else v)
        esc_out = bytes(eb)
    elif actual_mode == ESC_BE_LEB:
        eb = bytearray()
        for v in esc_vals: _put_be_leb(eb, _zz_enc(v) if signed else v)
        esc_out = bytes(eb)
    elif actual_mode == ESC_U16_BE_32:
        eb = bytearray(2 * len(esc_vals))
        for i, v in enumerate(esc_vals):
            u = v + 32; eb[2 * i] = (u >> 8) & 0xFF; eb[2 * i + 1] = u & 0xFF
        esc_out = bytes(eb)
    elif actual_mode == ESC_LEN_PLANE:
        bl = bytearray(); p0 = bytearray(); p1 = bytearray(); p2 = bytearray(); p3 = bytearray()
        for v in esc_vals:
            u = _zz_enc(v) if signed else v
            if u < 256: bl.append(1); p0.append(u)
            elif u < 65536: bl.append(2); p0.append(u & 0xFF); p1.append(u >> 8)
            elif u < 16777216: bl.append(3); p0.append(u & 0xFF); p1.append((u >> 8) & 0xFF); p2.append(u >> 16)
            else: bl.append(4); p0.append(u & 0xFF); p1.append((u >> 8) & 0xFF); p2.append((u >> 16) & 0xFF); p3.append((u >> 24) & 0xFF)
        esc_out = (bytes(bl), bytes(p0), bytes(p1), bytes(p2) + bytes(p3))
    else:
        raise ValueError(f"bad esc_mode {actual_mode}")
    return bytes(hdr), bytes(tags), esc_out


def _decode_int_stream_v4(hdr, tags, esc):
    flags, n_top, n_mtf, d_half, n_front, count = struct.unpack_from("<BBBBBI", hdr, 0)
    if count == 0: return []
    if len(tags) != count: raise ValueError("WSC04 int stream tag len mismatch")
    signed = bool(flags & 1); use_ident = bool(flags & 2); esc_mode = (flags >> 2) & 3

    o = 9
    fr = list(struct.unpack_from(f"<{n_front}I", hdr, o)) if n_front else []
    o += 4 * n_front
    dict_len, = struct.unpack_from("<I", hdr, o); o += 4
    dict_b = hdr[o:o + dict_len]
    if use_ident:
        top = list(range(n_top))
    else:
        top = []; dp = 0
        for _ in range(n_top):
            raw_v, dp = _uleb(dict_b, dp)
            top.append(_zz_dec(raw_v) if signed else raw_v)

    base_mtf = n_top; base_del = n_top + n_mtf; end_del = base_del + 2 * d_half; base_fr = 255 - n_front
    cache = []; out = [0] * count; prev = 0
    if esc_mode == ESC_LEN_PLANE:
        bl, p0, p1, p23 = esc
        n_len3 = sum(1 for x in bl if x >= 3)
        p2 = p23[:n_len3]; p3 = p23[n_len3:]
        ib = i0 = i1 = i2 = i3 = 0
    else:
        ep = 0

    for i in range(count):
        t = tags[i]
        if t < n_top: v = top[t]; out[i] = v; prev = v; continue
        if t < base_del:
            mi = t - base_mtf; v = cache[mi]
            if mi > 0: del cache[mi]; cache.insert(0, v)
            out[i] = v; prev = v; continue
        if t < end_del: v = prev + (t - base_del - d_half)
        elif base_fr <= t < 255: fi = t - base_fr; v = fr[fi]; fr[fi] = v + 1
        elif t == 255:
            if esc_mode == ESC_ULEB: rv, ep = _uleb(esc, ep); v = _zz_dec(rv) if signed else rv
            elif esc_mode == ESC_BE_LEB: rv, ep = _be_leb(esc, ep); v = _zz_dec(rv) if signed else rv
            elif esc_mode == ESC_U16_BE_32: u = (esc[ep] << 8) | esc[ep + 1]; ep += 2; v = u - 32
            elif esc_mode == ESC_LEN_PLANE:
                nb = bl[ib]; ib += 1; u = p0[i0]; i0 += 1
                if nb >= 2: u |= p1[i1] << 8; i1 += 1
                if nb >= 3: u |= p2[i2] << 16; i2 += 1
                if nb >= 4: u |= p3[i3] << 24; i3 += 1
                v = _zz_dec(u) if signed else u
            else: raise ValueError(f"bad esc_mode {esc_mode}")
        else: raise ValueError(f"WSC04 bad int tag {t}")
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf: cache.pop()
        out[i] = v; prev = v

    if esc_mode == ESC_LEN_PLANE:
        if ib != len(bl) or i0 != len(p0) or i1 != len(p1) or i2 != len(p2) or i3 != len(p3):
            raise ValueError("WSC04 len_plane cursor mismatch")
    elif ep != len(esc):
        raise ValueError("WSC04 esc cursor mismatch")
    return out


def _encode_float_stream(raw_bytes, width, n_top, n_mtf):
    count = len(raw_bytes) // width
    if count == 0:
        return struct.pack("<BBBI", width, 0, 0, 0), b"", b""
    vals = [raw_bytes[i * width:(i + 1) * width] for i in range(count)]
    top = [v for v, _ in collections.Counter(vals).most_common(n_top)]
    n_top = len(top); tmap = {v: i for i, v in enumerate(top)}
    cache = []; tags = bytearray(); esc = bytearray()
    for v in vals:
        ti = tmap.get(v)
        if ti is not None: tags.append(ti); continue
        if n_mtf:
            try:
                mi = cache.index(v); tags.append(n_top + mi)
                if mi > 0: del cache[mi]; cache.insert(0, v)
                continue
            except ValueError: pass
        tags.append(255); esc += v
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf: cache.pop()
    return struct.pack("<BBBI", width, n_top, n_mtf, count), bytes(tags), b"".join(top) + bytes(esc)


def _decode_float_stream(hdr, tags, de):
    width, n_top, n_mtf, count = struct.unpack_from("<BBBI", hdr, 0)
    if count == 0: return b""
    top = [de[i * width:(i + 1) * width] for i in range(n_top)]
    ep = n_top * width; cache = []; out = bytearray(count * width); wp = 0
    for i in range(count):
        t = tags[i]
        if t < n_top: v = top[t]
        elif t < n_top + n_mtf:
            mi = t - n_top; v = cache[mi]
            if mi > 0: del cache[mi]; cache.insert(0, v)
        elif t == 255:
            v = de[ep:ep + width]; ep += width
            if n_mtf:
                cache.insert(0, v)
                if len(cache) > n_mtf: cache.pop()
        else: raise ValueError(f"bad float tag {t}")
        out[wp:wp + width] = v; wp += width
    if ep != len(de): raise ValueError("WSC04 float esc mismatch")
    return bytes(out)


# =============================================================================
# PART 3: SECTION-LEVEL V4 TRANSFORMS (T3, F2, G2, E2, D3, L2)
# =============================================================================

def _encode_type_sec_v4(raw):
    try:
        p = 0; n = len(raw); ngrp, p = _uleb(raw, p)
        c_meta = bytearray(); c_cnts = bytearray(); c_vtags = bytearray(); c_muts = bytearray()
        super_vals = []; htype_vals = []; ov_ords = []
        struct_fields = {}; tidx = 0; s_ord = 0

        def emit_vt(buf, pos):
            b = buf[pos]; c_vtags.append(b)
            if b in (0x63, 0x64):
                hv, np2 = _sleb(buf, pos + 1)
                if _encode_sleb(hv) != buf[pos + 1:np2]: raise ValueError("non-canon sleb")
                htype_vals.append(hv); return np2
            return pos + 1

        def record_super(sv, raw_slice):
            nonlocal s_ord
            canon = _encode_uleb(sv)
            if raw_slice == canon: pass
            elif len(raw_slice) == len(canon) + 1 and raw_slice[:-1] == canon[:-1] + bytes([canon[-1] | 0x80]) and raw_slice[-1] == 0:
                ov_ords.append(s_ord)
            else: raise ValueError("exotic overlong super")
            super_vals.append(sv); s_ord += 1

        for _ in range(ngrp):
            if raw[p] == 0x4E: cnt, p = _uleb(raw, p + 1); c_meta.append(0x4E); _put_uleb(c_cnts, cnt)
            else: cnt = 1; c_meta.append(0x00)
            for _ in range(cnt):
                sub_b = 0; supers = []
                if raw[p] in (0x50, 0x4F):
                    sub_b = raw[p]; ns, p = _uleb(raw, p + 1)
                    for _ in range(ns): s0 = p; sv, p = _uleb(raw, p); supers.append((sv, raw[s0:p]))
                k = raw[p]; p += 1
                if k == 0x60:
                    c_meta.append(0x60 | (1 if sub_b == 0x50 else (2 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv, rs in supers: record_super(sv, rs)
                    np_, p = _uleb(raw, p); _put_uleb(c_cnts, np_)
                    for _ in range(np_): p = emit_vt(raw, p)
                    nr_, p = _uleb(raw, p); _put_uleb(c_cnts, nr_)
                    for _ in range(nr_): p = emit_vt(raw, p)
                elif k == 0x5F:
                    nf, p = _uleb(raw, p); flds = []
                    for _ in range(nf):
                        f0 = p; p = (p + 1) if raw[p] in (0x78, 0x77) else _skip_reftype(raw, p); p += 1
                        flds.append(raw[f0:p])
                    struct_fields[tidx] = flds
                    if sub_b == 0x50 and len(supers) == 1 and supers[0][0] in struct_fields:
                        sf = struct_fields[supers[0][0]]
                        if len(flds) >= len(sf) and flds[:len(sf)] == sf:
                            c_meta.append(0x11); record_super(supers[0][0], supers[0][1])
                            rem = flds[len(sf):]; _put_uleb(c_cnts, len(rem))
                            for fl in rem: fp = emit_vt(fl, 0); c_muts.append(fl[fp])
                            tidx += 1; continue
                    c_meta.append(0x10 | (2 if sub_b == 0x50 else (4 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv, rs in supers: record_super(sv, rs)
                    _put_uleb(c_cnts, len(flds))
                    for fl in flds: fp = emit_vt(fl, 0); c_muts.append(fl[fp])
                elif k == 0x5E:
                    c_meta.append(0x20 | (1 if sub_b == 0x50 else (2 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv, rs in supers: record_super(sv, rs)
                    p = emit_vt(raw, p); c_muts.append(raw[p]); p += 1
                else: raise ValueError(f"unknown type kind {k}")
                tidx += 1
        if p != n or tidx < 32: raise ValueError("fallback")

        ov_b = bytearray(); prev_o = -1
        for o in ov_ords: _put_uleb(ov_b, o - prev_o - 1); prev_o = o
        sup_u16 = (not super_vals or max(super_vals) < 65536)
        if sup_u16:
            c_super = bytearray(2 * len(super_vals))
            for i, v in enumerate(super_vals): c_super[2 * i] = v >> 8; c_super[2 * i + 1] = v & 0xFF
        else:
            c_super = bytearray()
            for v in super_vals: _put_be_leb(c_super, v)
        ht_u16 = (not htype_vals or (min(htype_vals) >= -32 and max(htype_vals) <= 65503))
        if ht_u16:
            c_htypes = bytearray(2 * len(htype_vals))
            for i, v in enumerate(htype_vals): u = v + 32; c_htypes[2 * i] = u >> 8; c_htypes[2 * i + 1] = u & 0xFF
        else:
            c_htypes = bytearray()
            for v in htype_vals: _put_be_leb(c_htypes, _zz_enc(v))

        tflags = 1 | (2 if sup_u16 else 0) | (4 if ht_u16 else 0)
        hdr = struct.pack("<B7I", tflags, ngrp, len(ov_ords), len(ov_b),
                          len(c_meta), len(c_cnts), len(c_vtags), len(c_muts))
        t_main = hdr + bytes(ov_b) + bytes(c_meta) + bytes(c_cnts) + bytes(c_vtags) + bytes(c_muts)
        c_sup_b = bytes(c_super); c_ht_b = bytes(c_htypes)
        if _decode_type_sec_v4(t_main, c_sup_b, c_ht_b) == raw:
            return t_main, c_sup_b, c_ht_b
    except Exception:
        pass
    return b"\x00" + raw, b"", b""


def _decode_type_sec_v4(t_main, c_super, c_htypes):
    tflags = t_main[0]
    if tflags == 0: return t_main[1:]
    sup_u16 = bool(tflags & 2); ht_u16 = bool(tflags & 4)
    _, ngrp, n_ov, l_ov, l_m, l_c, l_v, l_u = struct.unpack_from("<B7I", t_main, 0)
    o = 29
    ov_b = t_main[o:o + l_ov]; o += l_ov
    c_meta = t_main[o:o + l_m]; o += l_m
    c_cnts = t_main[o:o + l_c]; o += l_c
    c_vtags = t_main[o:o + l_v]; o += l_v
    c_muts = t_main[o:o + l_u]; o += l_u
    if o != len(t_main): raise ValueError("WSC04 type main mismatch")
    ov_set = set(); po = 0; cur_o = -1
    for _ in range(n_ov): d, po = _uleb(ov_b, po); cur_o += d + 1; ov_set.add(cur_o)

    pm = ps = pc = pv = ph = pu = 0; s_ord = 0; tidx = 0
    out = bytearray(); _put_uleb(out, ngrp); sf_span = {}

    def next_super():
        nonlocal ps, s_ord
        if sup_u16: sv = (c_super[ps] << 8) | c_super[ps + 1]; ps += 2
        else: sv, ps = _be_leb(c_super, ps)
        is_ov = s_ord in ov_set; s_ord += 1
        return sv, is_ov

    def put_super(sv, is_ov):
        _put_uleb(out, sv)
        if is_ov: out[-1] |= 0x80; out.append(0)

    def read_vt():
        nonlocal pv, ph
        b = c_vtags[pv]; pv += 1; out.append(b)
        if b in (0x63, 0x64):
            if ht_u16: hv = ((c_htypes[ph] << 8) | c_htypes[ph + 1]) - 32; ph += 2
            else: z, ph = _be_leb(c_htypes, ph); hv = _zz_dec(z)
            out.extend(_encode_sleb(hv))

    for _ in range(ngrp):
        gm = c_meta[pm]; pm += 1
        if gm == 0x4E: cnt, pc = _uleb(c_cnts, pc); out.append(0x4E); _put_uleb(out, cnt)
        else: cnt = 1
        for _ in range(cnt):
            tm = c_meta[pm]; pm += 1
            if tm == 0x11:
                sv, is_ov = next_super(); n_extra, pc = _uleb(c_cnts, pc)
                s_nf, s_b0, s_b1 = sf_span[sv]
                out.append(0x50); out.append(1); put_super(sv, is_ov)
                out.append(0x5F); _put_uleb(out, s_nf + n_extra)
                f0 = len(out); out += out[s_b0:s_b1]
                for _ in range(n_extra): read_vt(); out.append(c_muts[pu]); pu += 1
                sf_span[tidx] = (s_nf + n_extra, f0, len(out))
            elif (tm & 0xF0) == 0x60:
                sb = tm & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns): sv, is_ov = next_super(); put_super(sv, is_ov)
                out.append(0x60)
                np_, pc = _uleb(c_cnts, pc); _put_uleb(out, np_)
                for _ in range(np_): read_vt()
                nr_, pc = _uleb(c_cnts, pc); _put_uleb(out, nr_)
                for _ in range(nr_): read_vt()
            elif (tm & 0xF0) == 0x10:
                sb = (tm >> 1) & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns): sv, is_ov = next_super(); put_super(sv, is_ov)
                nf, pc = _uleb(c_cnts, pc); out.append(0x5F); _put_uleb(out, nf)
                f0 = len(out)
                for _ in range(nf): read_vt(); out.append(c_muts[pu]); pu += 1
                sf_span[tidx] = (nf, f0, len(out))
            elif (tm & 0xF0) == 0x20:
                sb = tm & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns): sv, is_ov = next_super(); put_super(sv, is_ov)
                out.append(0x5E); read_vt(); out.append(c_muts[pu]); pu += 1
            else: raise ValueError(f"WSC04 bad type meta {tm}")
            tidx += 1
    if pm != l_m or ps != len(c_super) or pc != l_c or pv != l_v or ph != len(c_htypes) or pu != l_u:
        raise ValueError("WSC04 type cursor mismatch")
    return bytes(out)


def _encode_func_sec_v4(raw):
    try:
        p = 0; nf, p = _uleb(raw, p); ftypes = []
        for _ in range(nf): v, p = _uleb(raw, p); ftypes.append(v)
        if p != len(raw) or nf < 64: return b"\x00" + raw
        rv = []; rc = bytearray(); i = 0
        while i < nf:
            j = i + 1
            while j < nf and ftypes[j] == ftypes[i]: j += 1
            rv.append(ftypes[i]); _put_uleb(rc, j - i); i = j
        if len(rv) < nf * 0.45:
            rh, rt, re_ = _encode_int_stream_v4(rv, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=(), esc_mode=ESC_BE_LEB)
            res = struct.pack("<B5I", 1, nf, len(rh), len(rt), len(re_), len(rc)) + rh + rt + re_ + bytes(rc)
            if _decode_func_sec_v4(res) == raw:
                return res
    except Exception:
        pass
    return b"\x00" + raw


def _decode_func_sec_v4(buf):
    if buf[0] == 0: return buf[1:]
    _, nf, lrh, lrt, lre, lrc = struct.unpack_from("<B5I", buf, 0)
    o = 21
    rh = buf[o:o + lrh]; o += lrh
    rt = buf[o:o + lrt]; o += lrt
    re_ = buf[o:o + lre]; o += lre
    rc = buf[o:o + lrc]; o += lrc
    if o != len(buf): raise ValueError("WSC04 func sec len mismatch")
    rv = _decode_int_stream_v4(rh, rt, re_)
    out = bytearray(); _put_uleb(out, nf); pc = 0; tot = 0
    for v in rv:
        c, pc = _uleb(rc, pc); vb = _encode_uleb(v)
        for _ in range(c): out += vb
        tot += c
    if tot != nf or pc != lrc: raise ValueError("WSC04 func sec count mismatch")
    return bytes(out)


def _encode_global_sec_v4(raw, elem_pos=None):
    try:
        p = 0; ng, p = _uleb(raw, p)
        if ng < 64: return b"\x00" + raw, b"", []
        tags = bytearray(); t_vals = []; f_vals = []; oth = bytearray(); tkeys = []
        for _ in range(ng):
            g0 = p; vt = raw[p]; vt0 = p
            ht = _sleb(raw, p + 1)[0] if vt in (0x63, 0x64) else None
            p = _skip_reftype(raw, p); mut = raw[p]; p += 1; i0 = p
            while True:
                op = raw[p]; p += 1
                if op == 0x0B: break
                elif op in (0x41, 0x42, 0x23, 0xD0, 0xD2): p = _skip_leb(raw, p)
                elif op == 0x43: p += 4
                elif op == 0x44: p += 8
                elif op == 0xFB:
                    sub, p = _uleb(raw, p); p = _skip_fb_imms(raw, p, sub)
                    if p < 0: raise ValueError("unknown fb")
                else: raise ValueError("unsupported global init")
            init = raw[i0:p]; tkeys.append((vt, ht, mut))
            if vt == 0x64 and mut == 0 and len(init) >= 4 and init[0] == 0xFB and init[1] == 0x01 and init[-1] == 0x0B:
                t2, ip = _uleb(init, 2)
                if ip == len(init) - 1 and t2 == ht and _encode_uleb(t2) == init[2:ip] and _encode_sleb(ht) == raw[vt0 + 1:i0 - 1]:
                    tags.append(0); t_vals.append(ht); continue
            if vt == 0x63 and mut == 1 and init == b"\xD0\x71\x0B" and _encode_sleb(ht) == raw[vt0 + 1:i0 - 1]:
                tags.append(1); t_vals.append(ht); continue
            if vt == 0x63 and mut == 1 and len(init) >= 3 and init[0] == 0xD0 and init[-1] == 0x0B:
                t2, ip = _sleb(init, 1)
                if ip == len(init) - 1 and t2 == ht and _encode_sleb(ht) == init[1:ip] and _encode_sleb(ht) == raw[vt0 + 1:i0 - 1]:
                    tags.append(2); t_vals.append(ht); continue
            if vt == 0x64 and ht == 0 and len(init) >= 3 and init[0] == 0xD2 and init[-1] == 0x0B and _encode_sleb(0) == raw[vt0 + 1:i0 - 1]:
                fi, ip = _uleb(init, 1)
                if ip == len(init) - 1 and _encode_uleb(fi) == init[1:ip]:
                    tags.append(3 if mut == 1 else 4); f_vals.append(fi); continue
            gb = raw[g0:p]
            if gb == b"\x6F\x01\xD0\x72\x0B": tags.append(5); continue
            if gb == b"\x7F\x01\x41\x00\x0B": tags.append(6); continue
            if gb == b"\x7E\x01\x42\x00\x0B": tags.append(7); continue
            tags.append(8); oth += gb
        if p != len(raw): raise ValueError("len mismatch")

        frontiers = []; i = 0; last_big_end = 0
        while i < ng:
            j = i + 1
            while j < ng and tkeys[j] == tkeys[i]: j += 1
            if j - i >= 1500: frontiers.append(i); last_big_end = j
            i = j
        if last_big_end > 0 and last_big_end < ng and len(frontiers) < 6:
            frontiers.append(last_big_end)
        if not frontiers: frontiers = [64] if ng > 64 else [0]
        frontiers = frontiers[:6]

        t_u16 = (not t_vals or (min(t_vals) >= -32 and max(t_vals) <= 65503))
        if t_u16:
            t_b = bytearray(2 * len(t_vals))
            for i, v in enumerate(t_vals): u = v + 32; t_b[2 * i] = u >> 8; t_b[2 * i + 1] = u & 0xFF
        else:
            t_b = bytearray()
            for v in t_vals: _put_be_leb(t_b, _zz_enc(v))

        f_use_elem = bool(elem_pos and f_vals and all(v in elem_pos for v in f_vals))
        f_enc_vals = [elem_pos[v] for v in f_vals] if f_use_elem else f_vals
        fh, ft, fe = _encode_int_stream_v4(f_enc_vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=(), esc_mode=ESC_BE_LEB)
        gflags = 1 | (2 if t_u16 else 0) | (4 if f_use_elem else 0)
        g_main = struct.pack("<B6I", gflags, ng, len(tags), len(fh), len(ft), len(fe), len(oth)) + bytes(tags) + fh + ft + fe + bytes(oth)
        t_out = bytes(t_b)
        elem_list = None
        if f_use_elem:
            elem_list = [0] * len(elem_pos)
            for k_, idx_ in elem_pos.items(): elem_list[idx_] = k_
        if _decode_global_sec_v4(g_main, t_out, elem_list) == raw:
            return g_main, t_out, frontiers
    except Exception:
        pass
    return b"\x00" + raw, b"", []


def _decode_global_sec_v4(g_main, t_b, elem_list=None):
    gflags = g_main[0]
    if gflags == 0: return g_main[1:]
    t_u16 = bool(gflags & 2); f_use_elem = bool(gflags & 4)
    _, ng, lt, lfh, lft, lfe, lo = struct.unpack_from("<B6I", g_main, 0)
    o = 25
    tags = g_main[o:o + lt]; o += lt
    fh = g_main[o:o + lfh]; o += lfh
    ft = g_main[o:o + lft]; o += lft
    fe = g_main[o:o + lfe]; o += lfe
    oth = g_main[o:o + lo]; o += lo
    if o != len(g_main) or lt != ng: raise ValueError("WSC04 global main mismatch")
    f_vals = _decode_int_stream_v4(fh, ft, fe)
    if f_use_elem: f_vals = [elem_list[x] for x in f_vals]
    pt = pf = po = 0; out = bytearray(); _put_uleb(out, ng)
    for i in range(ng):
        tg = tags[i]
        if tg <= 2:
            if t_u16: ht = ((t_b[pt] << 8) | t_b[pt + 1]) - 32; pt += 2
            else: z, pt = _be_leb(t_b, pt); ht = _zz_dec(z)
            sb = _encode_sleb(ht)
            if tg == 0: out.append(0x64); out += sb; out += b"\x00\xFB\x01"; _put_uleb(out, ht); out.append(0x0B)
            elif tg == 1: out.append(0x63); out += sb; out += b"\x01\xD0\x71\x0B"
            else: out.append(0x63); out += sb; out += b"\x01\xD0"; out += sb; out.append(0x0B)
        elif tg == 3 or tg == 4:
            fi = f_vals[pf]; pf += 1
            out += b"\x64\x00"; out.append(1 if tg == 3 else 0); out.append(0xD2); _put_uleb(out, fi); out.append(0x0B)
        elif tg == 5: out += b"\x6F\x01\xD0\x72\x0B"
        elif tg == 6: out += b"\x7F\x01\x41\x00\x0B"
        elif tg == 7: out += b"\x7E\x01\x42\x00\x0B"
        elif tg == 8:
            g0 = po; po = _skip_reftype(oth, po) + 1
            while True:
                op = oth[po]; po += 1
                if op == 0x0B: break
                elif op in (0x41, 0x42, 0x23, 0xD0, 0xD2): po = _skip_leb(oth, po)
                elif op == 0x43: po += 4
                elif op == 0x44: po += 8
                elif op == 0xFB: sub, po = _uleb(oth, po); po = _skip_fb_imms(oth, po, sub)
                else: raise ValueError(f"bad global init op {op}")
            out += oth[g0:po]
        else: raise ValueError(f"bad global tag {tg}")
    if pt != len(t_b) or pf != len(f_vals) or po != lo:
        raise ValueError("WSC04 global cursor mismatch")
    return bytes(out)


def _encode_elem_sec_v4(raw):
    try:
        p = 0; ne, p = _uleb(raw, p)
        if ne != 1: return b"\x00" + raw, None
        fl, p = _uleb(raw, p)
        if fl != 3 or raw[p] != 0: return b"\x00" + raw, None
        p += 1; cnt, p = _uleb(raw, p)
        if cnt == 0: return b"\x00" + raw, None
        idxs = []; prev = -1
        for _ in range(cnt):
            v, p = _uleb(raw, p)
            if v <= prev: return b"\x00" + raw, None
            idxs.append(v); prev = v
        if p != len(raw): return b"\x00" + raw, None
        max_v = idxs[-1]
        if max_v // 8 + 1 < len(raw):
            bs = bytearray(max_v // 8 + 1)
            for v in idxs: bs[v >> 3] |= (1 << (v & 7))
            res = struct.pack("<BI", 1, cnt) + bytes(bs)
            dec, dlist = _decode_elem_sec_v4(res)
            if dec == raw: return res, dlist
    except Exception:
        pass
    return b"\x00" + raw, None


def _decode_elem_sec_v4(buf):
    if buf[0] == 0: return buf[1:], None
    _, cnt = struct.unpack_from("<BI", buf, 0); bs = buf[5:]
    out = bytearray(b"\x01\x03\x00"); _put_uleb(out, cnt); idxs = []
    for bi, byte in enumerate(bs):
        if byte == 0: continue
        base = bi << 3
        for bit in range(8):
            if byte & (1 << bit): v = base + bit; _put_uleb(out, v); idxs.append(v)
    if len(idxs) != cnt: raise ValueError("WSC04 elem bitset mismatch")
    return bytes(out), idxs


def _encode_data_sec_v4(raw, enable_word_bpe=True):
    try:
        p = 0; nseg, p = _uleb(raw, p)
        if nseg != 1: return b"\x00" + raw
        mode, p = _uleb(raw, p)
        if mode != 0: return b"\x00" + raw
        e0 = p
        while raw[p] != 0x0B: p += 1
        p += 1; init_expr = raw[e0:p]
        sz, p = _uleb(raw, p)
        if p + sz != len(raw) or sz < 1024: return b"\x00" + raw
        seg = raw[p:p + sz]

        pos = 0; strs = []
        while pos < sz:
            l0 = pos; clen, q = _uleb(seg, pos)
            if _encode_uleb(clen) != seg[l0:q]: return b"\x00" + raw
            cu = 0; start = q
            while cu < clen:
                if q >= sz: return b"\x00" + raw
                b = seg[q]
                if b < 0x80: q += 1; cu += 1
                elif (b & 0xE0) == 0xC0:
                    if q + 1 >= sz: return b"\x00" + raw
                    q += 2; cu += 1
                elif (b & 0xF0) == 0xE0:
                    if q + 2 >= sz: return b"\x00" + raw
                    q += 3; cu += 1
                elif (b & 0xF8) == 0xF0:
                    if q + 3 >= sz: return b"\x00" + raw
                    q += 4; cu += 2
                else: return b"\x00" + raw
            if cu != clen: return b"\x00" + raw
            strs.append(seg[start:q]); pos = q
        if pos != sz or len(strs) < 64: return b"\x00" + raw

        used = set()
        for s in strs: used.update(s)
        unused = sorted(set(range(256)) - used)
        if not unused: return b"\x00" + raw
        delim = unused[0]; free_d = unused[1:]
        pool = bytes([delim]).join(strs)

        dict_b = bytearray(); n_bpe = 0
        if enable_word_bpe and free_d:
            tok_cnt = collections.Counter()
            for m in re.finditer(rb'[A-Za-z0-9_]{4,24}|[./$_:][A-Za-z0-9_]{3,20}', pool):
                tok_cnt[m.group(0)] += 1
            top_w = [w for w, c in sorted(tok_cnt.items(), key=lambda kv: kv[1] * (len(kv[0]) - 1), reverse=True)[:len(free_d)] if c * (len(w) - 1) > 100]
            p_sub = pool
            for code, w in zip(free_d, top_w):
                if len(w) <= 255:
                    p_sub = p_sub.replace(w, bytes([code]))
                    dict_b.append(code); dict_b.append(len(w)); dict_b += w; n_bpe += 1
            pool = p_sub

        res = struct.pack("<BBBHIH", 1, delim, n_bpe, len(init_expr), len(strs), len(dict_b)) + init_expr + bytes(dict_b) + pool
        if _decode_data_sec_v4(res) == raw:
            return res
    except Exception:
        pass
    return b"\x00" + raw


def _decode_data_sec_v4(buf):
    if buf[0] == 0: return buf[1:]
    _, delim, n_bpe, ilen, nstr, dlen = struct.unpack_from("<BBBHIH", buf, 0)
    o = 11
    init_expr = buf[o:o + ilen]; o += ilen
    dict_b = buf[o:o + dlen]; o += dlen
    pool = buf[o:]
    if n_bpe:
        tbl = [None] * 256; dp = 0
        for _ in range(n_bpe):
            code = dict_b[dp]; ln = dict_b[dp + 1]; tbl[code] = dict_b[dp + 2:dp + 2 + ln]; dp += 2 + ln
        exp = bytearray()
        for b in pool:
            rep = tbl[b]
            if rep is not None: exp += rep
            else: exp.append(b)
        pool = bytes(exp)
    parts = pool.split(bytes([delim]))
    if len(parts) != nstr: raise ValueError(f"WSC04 data nstr mismatch {len(parts)} != {nstr}")
    seg = bytearray()
    for s in parts:
        cu = 0; q = 0; n = len(s)
        while q < n:
            b = s[q]
            if b < 0x80: q += 1; cu += 1
            elif (b & 0xE0) == 0xC0: q += 2; cu += 1
            elif (b & 0xF0) == 0xE0: q += 3; cu += 1
            else: q += 4; cu += 2
        _put_uleb(seg, cu); seg += s
    return bytes(bytearray(b"\x01\x00") + init_expr + _encode_uleb(len(seg)) + seg)


def _encode_loc_col_v4(loc_buf, nfuncs):
    try:
        p = 0; sigs = []
        for _ in range(nfuncs):
            s0 = p; nd, p = _uleb(loc_buf, p)
            for _ in range(nd): _, p = _uleb(loc_buf, p); p = _skip_reftype(loc_buf, p)
            sigs.append(loc_buf[s0:p])
        if p != len(loc_buf) or nfuncs < 256: return b"\x00" + loc_buf, b""
        top = [s for s, _ in collections.Counter(sigs).most_common(255)]
        smap = {s: i for i, s in enumerate(top)}
        sd = bytearray()
        for s in top: _put_uleb(sd, len(s)); sd += s
        st = bytearray(); e_nd = bytearray(); e_cn = bytearray(); e_vt = bytearray(); e_ht_vals = []
        for s in sigs:
            c = smap.get(s)
            if c is not None: st.append(c); continue
            st.append(255)
            q = 0; nd, q = _uleb(s, q); _put_uleb(e_nd, nd)
            for _ in range(nd):
                cn, q = _uleb(s, q); _put_uleb(e_cn, cn)
                b = s[q]; e_vt.append(b)
                if b in (0x63, 0x64):
                    hv, q2 = _sleb(s, q + 1)
                    if _encode_sleb(hv) != s[q + 1:q2]: raise ValueError("non-canon sleb")
                    e_ht_vals.append(hv); q = q2
                else: q += 1
        hh, ht_t, ht_e = _encode_int_stream_v4(e_ht_vals, signed=True, n_top=192, n_mtf=32, d_half=15, frontiers=(), esc_mode=ESC_U16_BE_32)
        hdr = struct.pack("<BB8I", 1, len(top), nfuncs, len(sd), len(st), len(e_nd), len(e_cn), len(e_vt), len(hh), len(ht_t))
        loc_main = hdr + bytes(sd) + bytes(st) + bytes(e_nd) + bytes(e_cn) + bytes(e_vt) + hh + ht_t
        if _decode_loc_col_v4(loc_main, ht_e) == loc_buf:
            return loc_main, ht_e
    except Exception:
        pass
    return b"\x00" + loc_buf, b""


def _decode_loc_col_v4(loc_main, ht_e):
    if loc_main[0] == 0: return loc_main[1:]
    _, ntop, nfuncs, l_sd, l_st, l_nd, l_cn, l_vt, l_hh, l_ht = struct.unpack_from("<BB8I", loc_main, 0)
    o = 34
    sd = loc_main[o:o + l_sd]; o += l_sd
    st = loc_main[o:o + l_st]; o += l_st
    e_nd = loc_main[o:o + l_nd]; o += l_nd
    e_cn = loc_main[o:o + l_cn]; o += l_cn
    e_vt = loc_main[o:o + l_vt]; o += l_vt
    hh = loc_main[o:o + l_hh]; o += l_hh
    ht_t = loc_main[o:o + l_ht]; o += l_ht
    if o != len(loc_main) or l_st != nfuncs: raise ValueError("WSC04 loc_col main mismatch")
    top = []; p = 0
    for _ in range(ntop): ln, p = _uleb(sd, p); top.append(sd[p:p + ln]); p += ln
    ht_vals = _decode_int_stream_v4(hh, ht_t, ht_e)
    pnd = pcn = pvt = pht = 0; out = bytearray()
    for i in range(nfuncs):
        t = st[i]
        if t < 255: out += top[t]; continue
        nd, pnd = _uleb(e_nd, pnd); _put_uleb(out, nd)
        for _ in range(nd):
            cn, pcn = _uleb(e_cn, pcn); _put_uleb(out, cn)
            b = e_vt[pvt]; pvt += 1; out.append(b)
            if b in (0x63, 0x64): out += _encode_sleb(ht_vals[pht]); pht += 1
    if pnd != l_nd or pcn != l_cn or pvt != l_vt or pht != len(ht_vals):
        raise ValueError("WSC04 loc_col cursor mismatch")
    return bytes(out)


# =============================================================================
# PART 4: FAST COLLAPSED-RULE SUPER-OPCODE BPE (INSTRUCTION-BOUNDARY SAFE)
# =============================================================================

def _apply_ops_bpe(func_tok_lists, free_ops, max_active=36):
    if not free_ops or max_active <= 0:
        return b"".join(b"".join(fl) for fl in func_tok_lists), []
    if __package__:
        from . import wsc_native
    else:
        import wsc_native
    binary = wsc_native.executable("bpe")
    if binary is not None:
        try:
            with subprocess.Popen([binary], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as worker:
                # A pipe read can block before wait() is reached. Cover the
                # entire exchange and close the pipes before retrying in Python.
                watchdog = threading.Timer(180, worker.kill)
                watchdog.start()
                try:
                    result = _apply_ops_bpe_impl(func_tok_lists, free_ops, max_active, worker)
                    worker.stdin.close()
                    if worker.wait() != 0:
                        raise OSError("WSC pair worker failed")
                    return result
                finally:
                    watchdog.cancel()
                    if worker.poll() is None:
                        worker.kill()
        except (OSError, struct.error) as exc:
            if wsc_native.required():
                raise RuntimeError(f"WSC pair worker failed: {exc}") from exc
    return _apply_ops_bpe_impl(func_tok_lists, free_ops, max_active, None)


def _bpe_exchange(worker, request, response_bytes):
    worker.stdin.write(request)
    worker.stdin.flush()
    response = worker.stdout.read(response_bytes)
    if len(response) != response_bytes:
        raise OSError("short WSC pair worker response")
    return response


def _bpe_top_pairs(worker, sflat, hot):
    if worker is None:
        it_a = iter(sflat); it_b = iter(sflat); next(it_b, None)
        counts = collections.Counter((a << 24) | b for a, b in zip(it_a, it_b) if a in hot and b in hot)
        return [(key >> 24, key & 0xFFFFFF, n) for key, n in counts.most_common(64)]
    request = struct.pack(f"=cI{len(hot)}I", b"P", len(hot), *hot)
    size, = struct.unpack("=I", _bpe_exchange(worker, request, 4))
    if size > 64:
        raise OSError("invalid WSC pair count")
    pairs = list(struct.iter_unpack("=III", worker.stdout.read(size * 12)))
    if len(pairs) != size or any(a not in hot or b not in hot or not n for a, b, n in pairs):
        raise OSError("invalid WSC pair table")
    return pairs


def _bpe_merge(worker, a, b, new_tid):
    request = struct.pack("=cIiI", b"M", a, b, new_tid)
    count, = struct.unpack("=I", _bpe_exchange(worker, request, 4))
    return count


def _apply_ops_bpe_impl(func_tok_lists, free_ops, max_active, worker):
    nf = len(func_tok_lists)
    stride = max(1, nf // 16000)
    sample_fls = func_tok_lists[::stride]
    tok_to_id = {}; id_to_bytes = []; tok_cnt = collections.Counter()
    sflat = [] if worker is None else array.array("i")
    for fl in sample_fls:
        for t in fl:
            tid = tok_to_id.get(t)
            if tid is None: tid = len(id_to_bytes); tok_to_id[t] = tid; id_to_bytes.append(t)
            sflat.append(tid); tok_cnt[tid] += 1
        sflat.append(-1)

    if worker is not None:
        # One transfer per module. The worker owns the sample until EOF.
        # Both processes use host-endian 32-bit words, with -1 separating functions.
        if sflat.itemsize != 4:
            raise OSError("WSC pair worker requires 32-bit ints")
        worker.stdin.write(struct.pack("=I", len(sflat)))
        worker.stdin.write(sflat)
        sflat = None

    avail = list(free_ops); active_rules = {}; id_is_rule = set()
    min_cnt = max(200, 4000 // stride); min_sav = max(1000, 20000 // stride)
    hot_ids = {tid for tid, c in tok_cnt.items() if c >= min_cnt}
    merges = []

    for _ in range(max_active + 16):
        if len(active_rules) >= max_active or not avail: break
        best1_s = 0; best1_id = -1
        for tid in hot_ids:
            if tid in id_is_rule: continue
            blen = len(id_to_bytes[tid])
            if blen > 1:
                sav = tok_cnt[tid] * (blen - 1)
                if sav > best1_s: best1_s = sav; best1_id = tid
        best2_s = 0; best2_pair = None
        for a, b, cnt in _bpe_top_pairs(worker, sflat, hot_ids):
            if cnt < min_cnt // 2: break
            la = 1 if a in id_is_rule else len(id_to_bytes[a])
            lb = 1 if b in id_is_rule else len(id_to_bytes[b])
            sav = cnt * (la + lb - 1)
            if sav > best2_s: best2_s = sav; best2_pair = (a, b)
        if max(best1_s, best2_s) < min_sav: break

        code_byte = avail.pop(0); new_tid = len(id_to_bytes)
        if best1_s >= best2_s:
            exp_b = id_to_bytes[best1_id]; id_to_bytes.append(exp_b)
            active_rules[new_tid] = (code_byte, exp_b); id_is_rule.add(new_tid)
            merges.append((1, best1_id, new_tid))
            cnt_new = tok_cnt[best1_id]
            if worker is None:
                sflat = [new_tid if x == best1_id else x for x in sflat]
            elif _bpe_merge(worker, best1_id, -1, new_tid) != cnt_new:
                raise OSError("invalid WSC single replacement count")
            tok_cnt[best1_id] = 0; hot_ids.discard(best1_id); tok_cnt[new_tid] = cnt_new
            if cnt_new >= min_cnt: hot_ids.add(new_tid)
        else:
            a, b = best2_pair
            exp_b = id_to_bytes[a] + id_to_bytes[b]
            if len(exp_b) > 32: avail.insert(0, code_byte); break
            id_to_bytes.append(exp_b)
            active_rules[new_tid] = (code_byte, exp_b); id_is_rule.add(new_tid)
            merges.append((2, a, b, new_tid))
            if worker is None:
                nxt = []; i = 0; L = len(sflat); cnt_new = 0
                while i < L:
                    if sflat[i] == a and i + 1 < L and sflat[i + 1] == b: nxt.append(new_tid); i += 2; cnt_new += 1
                    else: nxt.append(sflat[i]); i += 1
                sflat = nxt
            else:
                cnt_new = _bpe_merge(worker, a, b, new_tid)
                if not 0 < cnt_new <= min(tok_cnt[a], tok_cnt[b]) // (2 if a == b else 1):
                    raise OSError("invalid WSC pair replacement count")
            tok_cnt[a] -= cnt_new; tok_cnt[b] -= cnt_new; tok_cnt[new_tid] = cnt_new
            if cnt_new >= min_cnt: hot_ids.add(new_tid)
            for cand in (a, b):
                if tok_cnt[cand] < min_cnt: hot_ids.discard(cand)
                if cand in active_rules and tok_cnt[cand] == 0:
                    old_cb, _ = active_rules.pop(cand); id_is_rule.discard(cand); avail.append(old_cb)

    if not active_rules:
        return b"".join(b"".join(fl) for fl in func_tok_lists), []

    id_to_tokseq = {tid: (b,) for tid, b in enumerate(id_to_bytes[:len(tok_to_id)])}
    for m in merges:
        if m[0] == 1: id_to_tokseq[m[2]] = id_to_tokseq[m[1]]
        else: id_to_tokseq[m[3]] = id_to_tokseq[m[1]] + id_to_tokseq[m[2]]

    trie = {}
    for tid, (cb, _exp) in active_rules.items():
        node = trie
        for tb in id_to_tokseq[tid]:
            nxt_n = node.get(tb)
            if nxt_n is None: nxt_n = {}; node[tb] = nxt_n
            node = nxt_n
        node[None] = cb

    out = bytearray(); used_codes = set()
    for fl in func_tok_lists:
        i = 0; L = len(fl)
        while i < L:
            node = trie.get(fl[i])
            if node is None: out += fl[i]; i += 1; continue
            best_cb = node.get(None); best_j = i + 1 if best_cb is not None else -1
            j = i + 1
            while j < L:
                node = node.get(fl[j])
                if node is None: break
                j += 1
                cb = node.get(None)
                if cb is not None: best_cb = cb; best_j = j
            if best_cb is not None: out.append(best_cb); used_codes.add(best_cb); i = best_j
            else: out += fl[i]; i += 1

    rules_list = sorted([(cb, exp_b) for cb, exp_b in active_rules.values() if cb in used_codes], key=lambda kv: kv[0])
    return bytes(out), rules_list


# =============================================================================
# PART 5: WSC04 PACK / UNPACK (PURE XZ OR SHARED-PPMD7 HYBRID)
# =============================================================================

def pack_wsc04_parts(wasm_bytes, enable_sset_snew=True, enable_t128=True,
                     enable_blk_fold=True, bpe_k=36, data_word_bpe=None,
                     ppmd_encode=None, ppmd_decode=None, ppmd_spec=None, ppmd_mem_cap_mb=32):
    """Pack wasm_bytes into WSC04.
    Returns (flat_bytes, parts_list, ppmd_chunk_names) or (None, None, ()).
    When ppmd_encode(raw, order, mem_mb) -> bytes is passed, chunks in ppmd_spec
    (default PPMD7_DEFAULT_SPEC) are pre-compressed with PPMd7 and marked in ppmd_mask."""
    if len(wasm_bytes) < 8 or wasm_bytes[:8] != b"\x00asm\x01\x00\x00\x00":
        return None, None, ()
    secs = list(_sections_of(wasm_bytes))
    code_sec = None
    for sid, start, slen in secs:
        if sid == 10: code_sec = wasm_bytes[start:start + slen]
    if code_sec is None:
        return None, None, ()

    active_ppmd_spec = dict(PPMD7_DEFAULT_SPEC if ppmd_spec is None else ppmd_spec) if ppmd_encode is not None else {}
    # Disable data word-BPE when data_sec is going to PPMd7 (raw D3 compresses 33 KB better in PPMd7)
    if data_word_bpe is None:
        data_word_bpe = ("data_sec" not in active_ppmd_spec)

    elem_pos = None; elem_enc = None
    for sid, start, slen in secs:
        if sid == 9:
            elem_enc, elist = _encode_elem_sec_v4(wasm_bytes[start:start + slen])
            if elist is not None: elem_pos = {v: i for i, v in enumerate(elist)}

    meta_secs = bytearray([len(secs)])
    noncode_misc = bytearray()
    type_main = type_c_super = type_c_htypes = b""
    global_main = global_t_u16 = b""
    data_sec = b""
    g_frontiers = []
    for sid, start, slen in secs:
        if sid == 10:
            meta_secs += struct.pack("<BI", 10, 0)
        elif sid == 1:
            type_main, type_c_super, type_c_htypes = _encode_type_sec_v4(wasm_bytes[start:start + slen])
            meta_secs += struct.pack("<BI", 1, 0)
        elif sid == 6:
            global_main, global_t_u16, g_frontiers = _encode_global_sec_v4(wasm_bytes[start:start + slen], elem_pos)
            meta_secs += struct.pack("<BI", 6, 0)
        elif sid == 11:
            data_sec = _encode_data_sec_v4(wasm_bytes[start:start + slen], enable_word_bpe=data_word_bpe)
            meta_secs += struct.pack("<BI", 11, 0)
        else:
            sb = wasm_bytes[start:start + slen]
            if sid == 3: eb = _encode_func_sec_v4(sb)
            elif sid == 9: eb = elem_enc
            else: eb = sb
            meta_secs += struct.pack("<BI", sid, len(eb))
            noncode_misc += eb

    p = 0; nfuncs, p = _uleb(code_sec, p)
    loc_buf = bytearray(); body_spans = []; orig_ops_len = 0
    for _ in range(nfuncs):
        bsz, p = _uleb(code_sec, p); bend = p + bsz
        l0 = p; nd, p = _uleb(code_sec, p)
        for _ in range(nd): _, p = _uleb(code_sec, p); p = _skip_reftype(code_sec, p)
        loc_buf += code_sec[l0:p]
        body_spans.append((p, bend)); orig_ops_len += bend - p; p = bend
    if p != len(code_sec):
        return None, None, ()

    t_counts = collections.Counter()
    if enable_t128:
        for bs, be in body_spans:
            q = bs
            while q < be:
                op = code_sec[q]; q += 1
                if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                    pass
                elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                    if code_sec[q] in (0x63, 0x64):
                        tv, q = _sleb(code_sec, q + 1)
                        if tv >= 0: t_counts[tv] += 1
                    else: q = _skip_blocktype(code_sec, q)
                    if op == 0x1F:
                        nc, q = _uleb(code_sec, q)
                        for _ in range(nc):
                            ck = code_sec[q]; q += 1
                            if ck in (0, 1): q = _skip_leb(code_sec, q)
                            q = _skip_leb(code_sec, q)
                elif op in (0x14, 0x15): tv, q = _uleb(code_sec, q); t_counts[tv] += 1
                elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x18, 0x20, 0x21, 0x22,
                            0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                    q = _skip_leb(code_sec, q)
                elif op == 0x0E:
                    nt, q = _uleb(code_sec, q)
                    for _ in range(nt + 1): q = _skip_leb(code_sec, q)
                elif op in (0x11, 0x13): q = _skip_leb(code_sec, _skip_leb(code_sec, q))
                elif op == 0x1C:
                    nt, q = _uleb(code_sec, q)
                    for _ in range(nt): q = _skip_reftype(code_sec, q)
                elif 0x28 <= op <= 0x3E:
                    al, q = _uleb(code_sec, q)
                    if al & 0x40: q = _skip_leb(code_sec, q)
                    q = _skip_leb(code_sec, q)
                elif op == 0x43: q += 4
                elif op == 0x44: q += 8
                elif op == 0xFB:
                    sub, q = _uleb(code_sec, q)
                    if sub in (0, 1, 5) and enable_sset_snew: q = _skip_fb_imms(code_sec, q, sub)
                    elif sub in (0, 1, 6, 7, 11, 12, 13, 14, 16): tv, q = _uleb(code_sec, q); t_counts[tv] += 1
                    elif sub in (20, 21, 22, 23):
                        tv, q = _sleb(code_sec, q)
                        if tv >= 0: t_counts[tv] += 1
                    elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19): tv, q = _uleb(code_sec, q); t_counts[tv] += 1; q = _skip_leb(code_sec, q)
                    elif sub in (24, 25):
                        q = _skip_leb(code_sec, q + 1); t1, q = _sleb(code_sec, q); t2, q = _sleb(code_sec, q)
                        if t1 >= 0: t_counts[t1] += 1
                        if t2 >= 0: t_counts[t2] += 1
                    else: q = _skip_fb_imms(code_sec, q, sub)
                elif op == 0xFC:
                    sub, q = _uleb(code_sec, q)
                    if sub <= 7: pass
                    elif sub in (8, 10, 12, 14): q = _skip_leb(code_sec, _skip_leb(code_sec, q))
                    elif sub in (9, 11, 13, 15, 16, 17): q = _skip_leb(code_sec, q)
                    else: return None, None, ()
                elif op == 0xFD: sub, q = _uleb(code_sec, q); q = _skip_simd_imms(code_sec, q, sub)
                else: return None, None, ()

    swap_map = {}; swap_pairs = []
    if enable_t128 and len(t_counts) > 128:
        top128 = [t for t, _ in t_counts.most_common(128)]
        top_set = set(top128)
        for lo, hi in zip([t for t in range(128) if t not in top_set], [t for t in top128 if t >= 128]):
            swap_map[lo] = hi; swap_map[hi] = lo; swap_pairs.append((lo, hi))

    func_toks = []; used_ops = set()
    loc_all = bytearray(); g_vals = []; rfn_vals = []; i32_vals = []
    i64_raw = bytearray(); f32_raw = bytearray(); f64_raw = bytearray(); sset_vals = []

    def m_t_u(buf, pos):
        v, np2 = _uleb(buf, pos)
        if _encode_uleb(v) != buf[pos:np2]: raise ValueError("non-canon uleb")
        return _encode_uleb(swap_map.get(v, v)), np2

    def m_t_s(buf, pos):
        v, np2 = _sleb(buf, pos)
        if _encode_sleb(v) != buf[pos:np2]: raise ValueError("non-canon sleb")
        return _encode_sleb(swap_map.get(v, v) if v >= 0 else v), np2

    try:
        for bs, be in body_spans:
            q = bs; fl = []
            while q < be:
                op = code_sec[q]; q += 1
                if op == 0x20:
                    i0 = q; v, q = _uleb(code_sec, q)
                    if v == 0 and q - i0 == 1: fl.append(bytes([_OP_LGET0])); used_ops.add(_OP_LGET0)
                    else: fl.append(b"\x20"); used_ops.add(0x20); loc_all += code_sec[i0:q]
                elif op in (0x21, 0x22):
                    i0 = q; q = _skip_leb(code_sec, q); fl.append(bytes([op])); used_ops.add(op); loc_all += code_sec[i0:q]
                elif op in (0x23, 0x24):
                    i0 = q; v, q = _uleb(code_sec, q)
                    if _encode_uleb(v) != code_sec[i0:q]: raise ValueError("non-canon g")
                    fl.append(bytes([op])); used_ops.add(op); g_vals.append(v)
                elif op == 0xD2:
                    i0 = q; v, q = _uleb(code_sec, q)
                    if _encode_uleb(v) != code_sec[i0:q]: raise ValueError("non-canon rfn")
                    fl.append(b"\xD2"); used_ops.add(0xD2); rfn_vals.append(v)
                elif op == 0x41:
                    i0 = q; v, q = _sleb(code_sec, q)
                    if _encode_sleb(v) != code_sec[i0:q]: raise ValueError("non-canon i32")
                    fl.append(b"\x41"); used_ops.add(0x41); i32_vals.append(v)
                elif op == 0x42:
                    i0 = q; q = _skip_leb(code_sec, q); fl.append(b"\x42"); used_ops.add(0x42); i64_raw += code_sec[i0:q]
                elif op == 0x43: fl.append(b"\x43"); used_ops.add(0x43); f32_raw += code_sec[q:q + 4]; q += 4
                elif op == 0x44: fl.append(b"\x44"); used_ops.add(0x44); f64_raw += code_sec[q:q + 8]; q += 8
                elif op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                    fl.append(bytes([op])); used_ops.add(op)
                elif op == 0x02 and code_sec[q] == 0x40: fl.append(bytes([_OP_BLK_V])); used_ops.add(_OP_BLK_V); q += 1
                elif op == 0x03 and code_sec[q] == 0x40: fl.append(bytes([_OP_LOOP_V])); used_ops.add(_OP_LOOP_V); q += 1
                elif op == 0x04 and code_sec[q] == 0x40: fl.append(bytes([_OP_IF_V])); used_ops.add(_OP_IF_V); q += 1
                elif op == 0x02 and code_sec[q] == 0x7F: fl.append(bytes([_OP_BLK_I32])); used_ops.add(_OP_BLK_I32); q += 1
                elif op == 0x04 and code_sec[q] == 0x7F: fl.append(bytes([_OP_IF_I32])); used_ops.add(_OP_IF_I32); q += 1
                elif op == 0x02 and enable_blk_fold and code_sec[q] in (0x63, 0x64):
                    bt = code_sec[q]; i0 = q + 1; tv, q2 = _sleb(code_sec, i0)
                    if tv >= 0 and _encode_sleb(tv) == code_sec[i0:q2]:
                        nop = _OP_BLK_REF if bt == 0x64 else _OP_BLK_RN
                        fl.append(bytes([nop]) + _encode_uleb(swap_map.get(tv, tv))); used_ops.add(nop); q = q2
                    else:
                        q2 = _skip_blocktype(code_sec, q); fl.append(b"\x02" + code_sec[q:q2]); used_ops.add(0x02); q = q2
                elif op == 0xD0 and code_sec[q] == 0x71: fl.append(bytes([_OP_RN15])); used_ops.add(_OP_RN15); q += 1
                elif op == 0xD0 and code_sec[q] == 0x73: fl.append(bytes([_OP_RN13])); used_ops.add(_OP_RN13); q += 1
                elif op == 0xD0 and code_sec[q] == 0x72: fl.append(bytes([_OP_RN14])); used_ops.add(_OP_RN14); q += 1
                elif op == 0x08 and code_sec[q] == 0x00: fl.append(bytes([_OP_THROW0])); used_ops.add(_OP_THROW0); q += 1
                elif op == 0xD6 and code_sec[q] == 0x00: fl.append(bytes([_OP_BRNN0])); used_ops.add(_OP_BRNN0); q += 1
                elif op == 0x0C and code_sec[q] == 0x00: fl.append(bytes([_OP_BR0])); used_ops.add(_OP_BR0); q += 1
                elif op == 0x0D and code_sec[q] == 0x00: fl.append(bytes([_OP_BRIF0])); used_ops.add(_OP_BRIF0); q += 1
                elif op == 0x0D and code_sec[q] == 0x01: fl.append(bytes([_OP_BRIF1])); used_ops.add(_OP_BRIF1); q += 1
                elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                    tok = bytearray([op])
                    if swap_map and code_sec[q] in (0x63, 0x64):
                        tok.append(code_sec[q]); enc, q = m_t_s(code_sec, q + 1); tok += enc
                    else: i0 = q; q = _skip_blocktype(code_sec, q); tok += code_sec[i0:q]
                    if op == 0x1F:
                        i0 = q; nc, q = _uleb(code_sec, q)
                        for _ in range(nc):
                            ck = code_sec[q]; q += 1
                            if ck in (0, 1): q = _skip_leb(code_sec, q)
                            q = _skip_leb(code_sec, q)
                        tok += code_sec[i0:q]
                    fl.append(bytes(tok)); used_ops.add(op)
                elif op in (0x14, 0x15):
                    if swap_map: enc, q = m_t_u(code_sec, q); fl.append(bytes([op]) + enc)
                    else: i0 = q; q = _skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q])
                    used_ops.add(op)
                elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x18, 0x25, 0x26, 0x3F, 0x40, 0xD0, 0xD5, 0xD6):
                    i0 = q; q = _skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0x0E:
                    i0 = q; nt, q = _uleb(code_sec, q)
                    for _ in range(nt + 1): q = _skip_leb(code_sec, q)
                    fl.append(b"\x0E" + code_sec[i0:q]); used_ops.add(0x0E)
                elif op in (0x11, 0x13):
                    i0 = q; q = _skip_leb(code_sec, _skip_leb(code_sec, q))
                    fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0x1C:
                    i0 = q; nt, q = _uleb(code_sec, q)
                    for _ in range(nt): q = _skip_reftype(code_sec, q)
                    fl.append(b"\x1C" + code_sec[i0:q]); used_ops.add(0x1C)
                elif 0x28 <= op <= 0x3E:
                    i0 = q; al, q = _uleb(code_sec, q)
                    if al & 0x40: q = _skip_leb(code_sec, q)
                    q = _skip_leb(code_sec, q); fl.append(bytes([op]) + code_sec[i0:q]); used_ops.add(op)
                elif op == 0xFB:
                    i0 = q; sub, q = _uleb(code_sec, q)
                    if sub < len(_FB_TO_OP) and q - i0 == 1:
                        mop = _FB_TO_OP[sub]; used_ops.add(mop)
                        if enable_sset_snew and sub == 5:
                            t0 = q; tv, q = _uleb(code_sec, q)
                            if _encode_uleb(tv) != code_sec[t0:q]: raise ValueError("non-canon sset")
                            sset_vals.append(tv); f0 = q; q = _skip_leb(code_sec, q)
                            fl.append(bytes([mop]) + code_sec[f0:q])
                        elif enable_sset_snew and sub in (0, 1):
                            t0 = q; tv, q = _uleb(code_sec, q)
                            if _encode_uleb(tv) != code_sec[t0:q]: raise ValueError("non-canon snew")
                            sset_vals.append(tv); fl.append(bytes([mop]))
                        elif swap_map:
                            tok = bytearray([mop])
                            if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16): enc, q = m_t_u(code_sec, q); tok += enc
                            elif sub in (20, 21, 22, 23): enc, q = m_t_s(code_sec, q); tok += enc
                            elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                                enc, q = m_t_u(code_sec, q); tok += enc; f0 = q; q = _skip_leb(code_sec, q); tok += code_sec[f0:q]
                            elif sub in (24, 25):
                                p0 = q; dp = _skip_leb(code_sec, q + 1); tok += code_sec[p0:dp]
                                e1, q = m_t_s(code_sec, dp); e2, q = m_t_s(code_sec, q); tok += e1 + e2
                            else: pe = _skip_fb_imms(code_sec, q, sub); tok += code_sec[q:pe]; q = pe
                            fl.append(bytes(tok))
                        else:
                            pe = _skip_fb_imms(code_sec, q, sub); fl.append(bytes([mop]) + code_sec[q:pe]); q = pe
                    else:
                        pe = _skip_fb_imms(code_sec, q, sub)
                        if pe < 0: raise ValueError("unknown fb")
                        fl.append(b"\xFB" + code_sec[i0:pe]); used_ops.add(0xFB); q = pe
                elif op == 0xFC:
                    i0 = q; sub, q = _uleb(code_sec, q)
                    if sub <= 7: pass
                    elif sub in (8, 10, 12, 14): q = _skip_leb(code_sec, _skip_leb(code_sec, q))
                    elif sub in (9, 11, 13, 15, 16, 17): q = _skip_leb(code_sec, q)
                    else: raise ValueError("unknown fc")
                    fl.append(b"\xFC" + code_sec[i0:q]); used_ops.add(0xFC)
                elif op == 0xFD:
                    i0 = q; sub, q = _uleb(code_sec, q); q = _skip_simd_imms(code_sec, q, sub)
                    fl.append(b"\xFD" + code_sec[i0:q]); used_ops.add(0xFD)
                else: raise ValueError(f"bad op {op:#x}")
            func_toks.append(fl)
    except Exception:
        return None, None, ()

    # Skip BPE on small MVP modules (<2 MB ops) where BPE overhead outweighs gain
    free_ops = sorted(set(range(256)) - used_ops)
    if bpe_k > 0 and orig_ops_len >= 2_000_000 and free_ops:
        ops_b, bpe_rules = _apply_ops_bpe(func_toks, free_ops, max_active=bpe_k)
    else:
        ops_b = b"".join(b"".join(fl) for fl in func_toks)
        bpe_rules = []

    loc_main, loc_ht_esc = _encode_loc_col_v4(bytes(loc_buf), nfuncs)
    g_hdr, g_tags, g_esc = _encode_int_stream_v4(g_vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=g_frontiers, esc_mode=ESC_BE_LEB)

    rfn_use_elem = bool(elem_pos and rfn_vals and all(v in elem_pos for v in rfn_vals))
    if rfn_use_elem:
        rfn_in = [elem_pos[v] for v in rfn_vals]
        rfn_hdr, rfn_tags, rfn_esc = _encode_int_stream_v4(rfn_in, signed=False, n_top=192, n_mtf=32, d_half=14, frontiers=[0], esc_mode=ESC_BE_LEB)
    else:
        rfn_hdr, rfn_tags, rfn_esc = _encode_int_stream_v4(rfn_vals, signed=False, n_top=128, n_mtf=64, d_half=30, frontiers=[0] if rfn_vals else (), esc_mode=ESC_BE_LEB)

    if len(i32_vals) >= 16384:
        i32_hdr, i32_tags, (i32_bl, i32_p0, i32_p1, i32_p23) = _encode_int_stream_v4(
            i32_vals, signed=True, n_top=160, n_mtf=32, d_half=31, frontiers=(), esc_mode=ESC_LEN_PLANE
        )
    else:
        i32_hdr, i32_tags, i32_bl = _encode_int_stream_v4(
            i32_vals, signed=True, n_top=160, n_mtf=32, d_half=31, frontiers=(), esc_mode=ESC_BE_LEB
        )
        i32_p0 = i32_p1 = i32_p23 = b""

    sset_hdr, sset_tags, sset_esc = _encode_int_stream_v4(
        sset_vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=(), esc_mode=ESC_U16_BE_32
    )
    f32_hdr, f32_tags, f32_esc = _encode_float_stream(bytes(f32_raw), 4, 160, 64)
    f64_hdr, f64_tags, f64_esc = _encode_float_stream(bytes(f64_raw), 8, 160, 64)

    swap_b = bytearray(struct.pack("<H", len(swap_pairs)))
    for lo, hi in swap_pairs: swap_b.append(lo); _put_uleb(swap_b, hi)
    bpe_b = bytearray([len(bpe_rules)])
    for cb, exp_b in bpe_rules: bpe_b.append(cb); bpe_b.append(len(exp_b)); bpe_b += exp_b
    hdrs_b = (
        struct.pack("<8I", len(swap_b), len(bpe_b), len(g_hdr), len(rfn_hdr), len(i32_hdr), len(sset_hdr), len(f32_hdr), len(f64_hdr))
        + bytes(swap_b) + bytes(bpe_b) + g_hdr + rfn_hdr + i32_hdr + sset_hdr + f32_hdr + f64_hdr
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

    # Optional PPMd7 pre-compression of selected homogeneous chunks
    ppmd_mask = 0
    ppmd_names = set()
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
                            raise ValueError(f"WSC04 PPMd7 roundtrip mismatch on {cname}")
                    cdata = struct.pack("<IBB", len(cdata), order, mem_mb) + comp
                    ppmd_mask |= (1 << ci)
                    ppmd_names.add(cname)
            wrapped.append((cname, cdata))
        chunk_items = wrapped

    wsc_flags = (
        (1 if enable_sset_snew else 0)
        | (2 if rfn_use_elem else 0)
        | (4 if enable_blk_fold else 0)
        | (8 if bpe_rules else 0)
        | (16 if ppmd_mask else 0)
    )
    hdr_blob = bytearray(WSC04_MAGIC)
    hdr_blob += struct.pack("<6I", wsc_flags, nfuncs, orig_ops_len, len(meta_secs), len(chunk_items), ppmd_mask)
    for _, cb in chunk_items:
        hdr_blob += struct.pack("<I", len(cb))
    hdr_blob += meta_secs
    parts = [("hdr", bytes(hdr_blob))] + chunk_items
    flat = b"".join(b for _, b in parts)

    if not ppmd_mask or ppmd_decode is not None:
        if unpack_wsc04(flat, ppmd_decode=ppmd_decode) != wasm_bytes:
            raise ValueError("WSC04 Python roundtrip mismatch")
    return flat, parts, tuple(sorted(ppmd_names))


def pack_wsc04(wasm_bytes, **kwargs):
    flat, _, _ = pack_wsc04_parts(wasm_bytes, **kwargs)
    return flat


def unpack_wsc04(packed, ppmd_decode=None):
    if len(packed) < 32 or packed[:8] != WSC04_MAGIC:
        raise ValueError("invalid WSC04 magic")
    wsc_flags, nfuncs, orig_ops_len, meta_len, nchunks, ppmd_mask = struct.unpack_from("<6I", packed, 8)
    if nchunks != 28:
        raise ValueError(f"bad WSC04 nchunks {nchunks}")
    enable_sset_snew = bool(wsc_flags & 1)
    rfn_use_elem = bool(wsc_flags & 2)
    enable_blk_fold = bool(wsc_flags & 4)

    off = 32 + 4 * nchunks
    if off + meta_len > len(packed):
        raise ValueError("truncated WSC04 header")
    meta_secs = packed[off:off + meta_len]; off += meta_len
    chunks = []
    for ci in range(nchunks):
        cl, = struct.unpack_from("<I", packed, 32 + 4 * ci)
        if off + cl > len(packed):
            raise ValueError("truncated WSC04 chunk")
        chunks.append(packed[off:off + cl]); off += cl
    if off != len(packed):
        raise ValueError("WSC04 trailing bytes")

    if ppmd_mask:
        if ppmd_decode is None:
            raise ValueError("WSC04 payload contains PPMd7 chunks; pass ppmd_decode callback")
        for ci in range(nchunks):
            if ppmd_mask & (1 << ci):
                cb = chunks[ci]
                out_len, order, mem_mb = struct.unpack_from("<IBB", cb, 0)
                dec = ppmd_decode(cb[6:], out_len, order, mem_mb)
                if len(dec) != out_len:
                    raise ValueError(f"WSC04 PPMd7 decoded len mismatch on chunk {ci}")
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
            if sid == 9: eb_dec, elem_list = _decode_elem_sec_v4(eb); sec_specs.append((9, eb_dec))
            elif sid == 3: sec_specs.append((3, _decode_func_sec_v4(eb)))
            else: sec_specs.append((sid, eb))
    if mp != len(meta_secs) or ncp != len(noncode_misc):
        raise ValueError("WSC04 noncode cursor mismatch")

    l_sw, l_bp, l_gh, l_rh, l_ih, l_sh, l_f3h, l_f6h = struct.unpack_from("<8I", hdrs_b, 0)
    ho = 32
    swap_b = hdrs_b[ho:ho + l_sw]; ho += l_sw
    bpe_b = hdrs_b[ho:ho + l_bp]; ho += l_bp
    g_hdr = hdrs_b[ho:ho + l_gh]; ho += l_gh
    rfn_hdr = hdrs_b[ho:ho + l_rh]; ho += l_rh
    i32_hdr = hdrs_b[ho:ho + l_ih]; ho += l_ih
    sset_hdr = hdrs_b[ho:ho + l_sh]; ho += l_sh
    f32_hdr = hdrs_b[ho:ho + l_f3h]; ho += l_f3h
    f64_hdr = hdrs_b[ho:ho + l_f6h]; ho += l_f6h

    nswap, = struct.unpack_from("<H", swap_b, 0); swap_map = {}; sp = 2
    for _ in range(nswap): a = swap_b[sp]; sp += 1; b, sp = _uleb(swap_b, sp); swap_map[a] = b; swap_map[b] = a
    nbpe = bpe_b[0]; bpe_tbl = [None] * 256; bp = 1
    for _ in range(nbpe): cb = bpe_b[bp]; ln = bpe_b[bp + 1]; bpe_tbl[cb] = bpe_b[bp + 2:bp + 2 + ln]; bp += 2 + ln

    loc_buf = _decode_loc_col_v4(loc_main, loc_ht_esc)
    g_vals = _decode_int_stream_v4(g_hdr, g_tags, g_esc)
    rfn_vals = _decode_int_stream_v4(rfn_hdr, rfn_tags, rfn_esc)
    if rfn_use_elem: rfn_vals = [elem_list[x] for x in rfn_vals]
    i32_esc_mode = (i32_hdr[0] >> 2) & 3
    i32_vals = _decode_int_stream_v4(i32_hdr, i32_tags, (i32_bl, i32_p0, i32_p1, i32_p23) if i32_esc_mode == ESC_LEN_PLANE else i32_bl)
    sset_vals = _decode_int_stream_v4(sset_hdr, sset_tags, sset_esc)
    f32_buf = _decode_float_stream(f32_hdr, f32_tags, f32_esc)
    f64_buf = _decode_float_stream(f64_hdr, f64_tags, f64_esc)

    l_spans = []; lp = 0
    for _ in range(nfuncs):
        ls = lp; nd, lp = _uleb(loc_buf, lp)
        for _ in range(nd): lp = _skip_leb(loc_buf, lp); lp = _skip_reftype(loc_buf, lp)
        l_spans.append((ls, lp))

    raw_ops = bytearray(); o_spans = []
    src = ops_b; p = 0; send = len(ops_b); saved_p = -1
    ploc = pg = prfn = pi32 = pi64 = pf32 = pf64 = psset = 0

    def unmap_t_u(buf, pos): v, np2 = _uleb(buf, pos); _put_uleb(raw_ops, swap_map.get(v, v)); return np2
    def unmap_t_s(buf, pos): v, np2 = _sleb(buf, pos); raw_ops.extend(_encode_sleb(swap_map.get(v, v) if v >= 0 else v)); return np2

    for _ in range(nfuncs):
        os_ = len(raw_ops); depth = 1
        while True:
            if p == send and saved_p >= 0:
                src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
            op = src[p]; p += 1
            if saved_p < 0 and bpe_tbl[op] is not None:
                saved_p = p; src = bpe_tbl[op]; p = 0; send = len(src); continue
            if op == _OP_LGET0: raw_ops += b"\x20\x00"
            elif op == _OP_BLK_V: depth += 1; raw_ops += b"\x02\x40"
            elif op == _OP_LOOP_V: depth += 1; raw_ops += b"\x03\x40"
            elif op == _OP_IF_V: depth += 1; raw_ops += b"\x04\x40"
            elif op == _OP_BLK_I32: depth += 1; raw_ops += b"\x02\x7F"
            elif op == _OP_IF_I32: depth += 1; raw_ops += b"\x04\x7F"
            elif enable_blk_fold and (op == _OP_BLK_REF or op == _OP_BLK_RN):
                depth += 1; v, p = _uleb(src, p)
                raw_ops.append(0x02); raw_ops.append(0x64 if op == _OP_BLK_REF else 0x63)
                raw_ops += _encode_sleb(swap_map.get(v, v))
            elif op == _OP_RN15: raw_ops += b"\xD0\x71"
            elif op == _OP_RN13: raw_ops += b"\xD0\x73"
            elif op == _OP_RN14: raw_ops += b"\xD0\x72"
            elif op == _OP_THROW0: raw_ops += b"\x08\x00"
            elif op == _OP_BRNN0: raw_ops += b"\xD6\x00"
            elif op == _OP_BR0: raw_ops += b"\x0C\x00"
            elif op == _OP_BRIF0: raw_ops += b"\x0D\x00"
            elif op == _OP_BRIF1: raw_ops += b"\x0D\x01"
            elif op in (0x20, 0x21, 0x22):
                pe = _skip_leb(loc_all, ploc); raw_ops.append(op); raw_ops += loc_all[ploc:pe]; ploc = pe
            elif op in (0x23, 0x24): raw_ops.append(op); _put_uleb(raw_ops, g_vals[pg]); pg += 1
            elif op == 0xD2: raw_ops.append(0xD2); _put_uleb(raw_ops, rfn_vals[prfn]); prfn += 1
            elif op == 0x41: raw_ops.append(0x41); raw_ops += _encode_sleb(i32_vals[pi32]); pi32 += 1
            elif op == 0x42: pe = _skip_leb(i64_raw, pi64); raw_ops.append(0x42); raw_ops += i64_raw[pi64:pe]; pi64 = pe
            elif op == 0x43: raw_ops.append(0x43); raw_ops += f32_buf[pf32:pf32 + 4]; pf32 += 4
            elif op == 0x44: raw_ops.append(0x44); raw_ops += f64_buf[pf64:pf64 + 8]; pf64 += 8
            elif op == 0x0B:
                raw_ops.append(0x0B); depth -= 1
                if depth == 0:
                    if saved_p >= 0:
                        if p != send: raise ValueError("WSC04 BPE crossed func boundary")
                        src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
                    break
            elif op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                raw_ops.append(op)
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                depth += 1; raw_ops.append(op)
                if swap_map and src[p] in (0x63, 0x64): raw_ops.append(src[p]); p = unmap_t_s(src, p + 1)
                else: pe = _skip_blocktype(src, p); raw_ops += src[p:pe]; p = pe
                if op == 0x1F:
                    e0 = p; nc, p = _uleb(src, p)
                    for _ in range(nc):
                        ck = src[p]; p += 1
                        if ck in (0, 1): p = _skip_leb(src, p)
                        p = _skip_leb(src, p)
                    raw_ops += src[e0:p]
            elif op == 0x09:
                pe = _skip_leb(src, p); raw_ops.append(0x09); raw_ops += src[p:pe]; p = pe; depth -= 1
                if depth == 0:
                    if saved_p >= 0:
                        if p != send: raise ValueError("WSC04 BPE crossed func boundary")
                        src = ops_b; p = saved_p; send = len(ops_b); saved_p = -1
                    break
            elif op in (0x14, 0x15):
                raw_ops.append(op)
                if swap_map: p = unmap_t_u(src, p)
                else: pe = _skip_leb(src, p); raw_ops += src[p:pe]; p = pe
            elif op in (0x07, 0x08, 0x0C, 0x0D, 0x10, 0x12, 0x18, 0x25, 0x26, 0x3F, 0x40, 0xD0, 0xD5, 0xD6):
                pe = _skip_leb(src, p); raw_ops.append(op); raw_ops += src[p:pe]; p = pe
            elif op == 0x0E:
                i0 = p; nt, p = _uleb(src, p)
                for _ in range(nt + 1): p = _skip_leb(src, p)
                raw_ops.append(0x0E); raw_ops += src[i0:p]
            elif op in (0x11, 0x13): pe = _skip_leb(src, _skip_leb(src, p)); raw_ops.append(op); raw_ops += src[p:pe]; p = pe
            elif op == 0x1C:
                i0 = p; nt, p = _uleb(src, p)
                for _ in range(nt): p = _skip_reftype(src, p)
                raw_ops.append(0x1C); raw_ops += src[i0:p]
            elif 0x28 <= op <= 0x3E:
                i0 = p; al, p = _uleb(src, p)
                if al & 0x40: p = _skip_leb(src, p)
                p = _skip_leb(src, p); raw_ops.append(op); raw_ops += src[i0:p]
            elif op in _OP_TO_FB:
                sub = _OP_TO_FB[op]; raw_ops.append(0xFB); raw_ops.append(sub)
                if enable_sset_snew and sub == 5:
                    _put_uleb(raw_ops, sset_vals[psset]); psset += 1
                    pe = _skip_leb(src, p); raw_ops += src[p:pe]; p = pe
                elif enable_sset_snew and sub in (0, 1):
                    _put_uleb(raw_ops, sset_vals[psset]); psset += 1
                elif swap_map:
                    if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16): p = unmap_t_u(src, p)
                    elif sub in (20, 21, 22, 23): p = unmap_t_s(src, p)
                    elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                        p = unmap_t_u(src, p); pe = _skip_leb(src, p); raw_ops += src[p:pe]; p = pe
                    elif sub in (24, 25):
                        dp = _skip_leb(src, p + 1); raw_ops += src[p:dp]; p = unmap_t_s(src, unmap_t_s(src, dp))
                    else: pe = _skip_fb_imms(src, p, sub); raw_ops += src[p:pe]; p = pe
                else: pe = _skip_fb_imms(src, p, sub); raw_ops += src[p:pe]; p = pe
            elif op == 0xFB: i0 = p; sub, p = _uleb(src, p); pe = _skip_fb_imms(src, p, sub); raw_ops.append(0xFB); raw_ops += src[i0:pe]; p = pe
            elif op == 0xFC:
                i0 = p; sub, p = _uleb(src, p)
                if sub <= 7: pass
                elif sub in (8, 10, 12, 14): p = _skip_leb(src, _skip_leb(src, p))
                else: p = _skip_leb(src, p)
                raw_ops.append(0xFC); raw_ops += src[i0:p]
            elif op == 0xFD: i0 = p; sub, p = _uleb(src, p); p = _skip_simd_imms(src, p, sub); raw_ops.append(0xFD); raw_ops += src[i0:p]
            else: raise ValueError(f"WSC04 bad op {op:#x}")
        o_spans.append((os_, len(raw_ops)))

    if saved_p >= 0:
        if p != send: raise ValueError("WSC04 BPE tail")
        p = saved_p
    if (len(raw_ops) != orig_ops_len or p != len(ops_b) or ploc != len(loc_all)
            or pg != len(g_vals) or prfn != len(rfn_vals) or pi32 != len(i32_vals)
            or pi64 != len(i64_raw) or pf32 != len(f32_buf) or pf64 != len(f64_buf) or psset != len(sset_vals)):
        raise ValueError("WSC04 cursor mismatch")

    code_out = bytearray(); _put_uleb(code_out, nfuncs)
    for i in range(nfuncs):
        ls, le = l_spans[i]; os_, oe_ = o_spans[i]
        _put_uleb(code_out, (le - ls) + (oe_ - os_))
        code_out += loc_buf[ls:le]; code_out += raw_ops[os_:oe_]

    out = bytearray(b"\x00asm\x01\x00\x00\x00")
    for sid, pre_dec in sec_specs:
        if sid == 10: payload = code_out
        elif sid == 1: payload = _decode_type_sec_v4(type_main, type_c_super, type_c_htypes)
        elif sid == 6: payload = _decode_global_sec_v4(global_main, global_t_u16, elem_list)
        elif sid == 11: payload = _decode_data_sec_v4(data_sec)
        else: payload = pre_dec
        out.append(sid); _put_uleb(out, len(payload)); out += payload
    return bytes(out)


# =============================================================================
# PART 6: MULTI-BLOCK CRC32 XZ PACKER (WITH LZMA2 UNCOMPRESSED-COPY FOR PPMD7)
# =============================================================================

def _extract_xz_block(xz_bytes):
    if xz_bytes[:6] != b"\xFD7zXZ\x00" or xz_bytes[6:8] != b"\x00\x01" or xz_bytes[-2:] != b"YZ":
        raise ValueError("expected CRC32 XZ stream")
    bwd = (struct.unpack_from("<I", xz_bytes, len(xz_bytes) - 8)[0] + 1) * 4
    idx_pos = len(xz_bytes) - 12 - bwd
    nrec, ip = _uleb(xz_bytes, idx_pos + 1)
    if nrec != 1: raise ValueError("expected single-block XZ")
    unpadded, ip = _uleb(xz_bytes, ip)
    uncomp, ip = _uleb(xz_bytes, ip)
    return xz_bytes[12:idx_pos], unpadded, uncomp


def _make_lzma2_copy_block(data):
    """Standard CRC32 XZ block storing raw bytes via LZMA2 uncompressed chunks (~32 B per 200 KB)."""
    lz2 = bytearray(); pos = 0; n = len(data)
    while pos < n:
        chk = data[pos:pos + 65536]
        lz2.append(0x01 if pos == 0 else 0x02)
        L = len(chk) - 1
        lz2.append((L >> 8) & 0xFF); lz2.append(L & 0xFF)
        lz2 += chk; pos += len(chk)
    lz2.append(0x00)
    bh = bytearray([2, 0x00, 0x21, 0x01, 0x00, 0x00, 0x00, 0x00])
    bh += struct.pack("<I", zlib.crc32(bh) & 0xFFFFFFFF)
    blk_unpadded = len(bh) + len(lz2) + 4
    pad = (-len(lz2)) % 4
    chk_crc = struct.pack("<I", zlib.crc32(data) & 0xFFFFFFFF)
    return bytes(bh) + bytes(lz2) + bytes(pad) + chk_crc, blk_unpadded, n


def wsc04_multiblock_specs(parts, ppmd_names=(), prefix=b""):
    """Group WSC04 parts in exact stream order into homogeneous XZ blocks.
    Already-compressed PPMd7 chunks become copy_only=True LZMA2 uncompressed blocks
    (adjacent copy blocks are coalesced to minimize XZ block overhead).
    Optional `prefix` (e.g. MCXZ001 archive header) is prepended to the first block."""
    ppmd_set = set(ppmd_names)
    by = dict(parts)
    # Emit in strict parts order; coalesce adjacent identical non-data blocks AND adjacent copy blocks
    tuned_params = {
        "type_c_super": (0, 1, 1),
        "type_c_htypes": (2, 1, 1),
        "global_t_u16": (0, 1, 1),
        "data_sec": (3, 0, 0),
        "loc_col_ht_esc": (0, 1, 1),
        "f32_esc": (0, 2, 2),
        "f64_esc": (1, 3, 3),
        "sset_esc": (0, 1, 1),
    }
    specs = []
    cur_name = None; cur_buf = bytearray(); cur_cfg = None

    def flush():
        nonlocal cur_name, cur_buf, cur_cfg
        if cur_buf:
            specs.append((cur_name, bytes(cur_buf), cur_cfg[0], cur_cfg[1], cur_cfg[2], cur_cfg[3]))
        cur_name = None; cur_buf = bytearray(); cur_cfg = None

    for name, blob in parts:
        if not blob: continue
        if name in ppmd_set:
            cfg = (0, 0, 0, True)
        else:
            lc, lp, pb = tuned_params.get(name, (4, 0, 0))
            cfg = (lc, lp, pb, False)
        # Coalesce adjacent non-copy blocks with identical (lc,lp,pb) — except keep big type_c_super+type_c_htypes merged at (2,1,1)
        if name == "type_c_super" and "type_c_htypes" in by and by["type_c_htypes"] and "type_c_super" not in ppmd_set:
            cfg = (2, 1, 1, False)
        if cur_cfg == cfg and cfg != (3, 0, 0, False):
            cur_buf += blob
        else:
            flush(); cur_name = name; cur_buf = bytearray(blob); cur_cfg = cfg
    flush()
    if prefix and specs:
        n0, b0, lc0, lp0, pb0, cp0 = specs[0]
        specs[0] = (n0, bytes(prefix) + b0, lc0, lp0, pb0, cp0)
    return specs


def build_multiblock_xz(specs, preset=9, extreme=True, dict_mib=64, max_workers=6):
    """Compress [(name, bytes, lc, lp, pb, copy_only), ...] into ONE standard CRC32 multi-block .xz."""
    fl = preset | (lzma.PRESET_EXTREME if extreme else 0)
    dsz = dict_mib * 1024 * 1024

    def comp_one(spec):
        if len(spec) == 6:
            _, data, lc, lp, pb, copy_only = spec
        else:
            data, lc, lp, pb = spec; copy_only = False
        if not data: return None
        if copy_only:
            return _make_lzma2_copy_block(data)
        opts = {"id": lzma.FILTER_LZMA2, "preset": fl, "lc": lc, "lp": lp, "pb": pb, "dict_size": dsz}
        return _extract_xz_block(lzma.compress(data, format=lzma.FORMAT_XZ, check=lzma.CHECK_CRC32, filters=[opts]))

    if len(specs) <= 1 or max_workers <= 1:
        results = [r for r in (comp_one(s) for s in specs) if r is not None]
    else:
        with ThreadPoolExecutor(max_workers=min(max_workers, len(specs))) as pool:
            results = [r for r in pool.map(comp_one, specs) if r is not None]

    flags = b"\x00\x01"
    hdr = b"\xFD7zXZ\x00" + flags + struct.pack("<I", zlib.crc32(flags) & 0xFFFFFFFF)
    out = bytearray(hdr); idx = bytearray(b"\x00"); _put_uleb(idx, len(results))
    for blk, unpadded, uncomp in results:
        out += blk; _put_uleb(idx, unpadded); _put_uleb(idx, uncomp)
    while len(idx) % 4 != 0: idx.append(0)
    idx += struct.pack("<I", zlib.crc32(idx) & 0xFFFFFFFF)
    out += idx
    ftr_body = struct.pack("<I", (len(idx) // 4) - 1) + flags
    out += struct.pack("<I", zlib.crc32(ftr_body) & 0xFFFFFFFF) + ftr_body + b"YZ"
    return bytes(out)


def pack_wsc04_xz(wasm_bytes, preset=9, extreme=True, multiblock=True, dict_mib=64,
                  ppmd_encode=None, ppmd_decode=None, ppmd_spec=None, ppmd_mem_cap_mb=32, **kwargs):
    """Pack wasm_bytes into WSC04 + standard CRC32 XZ (pure XZ or hybrid PPMd7+LZMA2-copy).
    Returns (xz_bytes, wsc04_raw_len)."""
    flat, parts, ppmd_names = pack_wsc04_parts(
        wasm_bytes, ppmd_encode=ppmd_encode, ppmd_decode=ppmd_decode,
        ppmd_spec=ppmd_spec, ppmd_mem_cap_mb=ppmd_mem_cap_mb, **kwargs
    )
    if flat is None: return None, 0
    if multiblock or ppmd_names:
        specs = wsc04_multiblock_specs(parts, ppmd_names=ppmd_names)
        xz_b = build_multiblock_xz(specs, preset=preset, extreme=extreme, dict_mib=dict_mib)
    else:
        xz_b = build_multiblock_xz([("flat", flat, 4, 0, 0, False)], preset=preset, extreme=extreme, dict_mib=dict_mib, max_workers=1)
    if lzma.decompress(xz_b) != flat:
        raise ValueError("WSC04 XZ roundtrip verification failed")
    return xz_b, len(flat)


# =============================================================================
# PART 7: SELF-CONTAINED STRICT-MODE JS UNPACKER (__minecraftUnpackWsc04)
# =============================================================================

WSC04_JS_UNPACKER = r"""globalThis.__minecraftUnpackWsc04 = function (packed, ppmdDecode) {
  'use strict';
  packed = packed instanceof Uint8Array ? packed : new Uint8Array(packed);
  if (packed.length < 32 || packed[0] !== 87 || packed[1] !== 83 || packed[2] !== 67 || packed[3] !== 48 || packed[4] !== 52 || packed[5] !== 0 || packed[6] !== 0 || packed[7] !== 0) {
    throw new Error('Invalid WSC04 header');
  }
  var dv = new DataView(packed.buffer, packed.byteOffset, packed.byteLength);
  var wscFlags = dv.getUint32(8, true), nfuncs = dv.getUint32(12, true), origOpsLen = dv.getUint32(16, true);
  var metaLen = dv.getUint32(20, true), nchunks = dv.getUint32(24, true), ppmdMask = dv.getUint32(28, true);
  if (nchunks !== 28 || 32 + 4 * nchunks + metaLen > packed.length) { throw new Error('Truncated WSC04 header'); }
  var enableSsetSnew = (wscFlags & 1) !== 0, rfnUseElem = (wscFlags & 2) !== 0, enableBlkFold = (wscFlags & 4) !== 0;
  var off = 32 + 4 * nchunks;
  var metaSecs = packed.subarray(off, off + metaLen); off += metaLen;
  var chunks = new Array(nchunks);
  for (var ci = 0; ci < nchunks; ci++) {
    var cl = dv.getUint32(32 + 4 * ci, true);
    if (off + cl > packed.length) { throw new Error('Truncated WSC04 chunk'); }
    chunks[ci] = packed.subarray(off, off + cl); off += cl;
  }
  if (off !== packed.length) { throw new Error('WSC04 trailing bytes'); }
  if (ppmdMask) {
    if (typeof ppmdDecode !== 'function') { throw new Error('WSC04 requires ppmdDecode'); }
    for (var pi0 = 0; pi0 < nchunks; pi0++) {
      if (ppmdMask & (1 << pi0)) {
        var pcb = chunks[pi0];
        if (pcb.length < 6) { throw new Error('Truncated WSC04 PPMd7 chunk'); }
        var pdv = new DataView(pcb.buffer, pcb.byteOffset, pcb.byteLength);
        var pOutLen = pdv.getUint32(0, true), pOrd = pcb[4], pMem = pcb[5];
        if (pOrd < 2 || pOrd > 64 || pMem < 1 || pMem > 128) { throw new Error('WSC04 bad PPMd7 params'); }
        var pDec = ppmdDecode(pcb.subarray(6), pOutLen, pOrd, pMem);
        if (!pDec || pDec.length !== pOutLen) { throw new Error('WSC04 PPMd7 len mismatch'); }
        chunks[pi0] = pDec instanceof Uint8Array ? pDec : new Uint8Array(pDec);
      }
    }
  }

  var uVal = 0, sVal = 0;
  function readUleb(b, i) { var v = 0, s = 0, c; do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128); uVal = v >>> 0; return i; }
  function readSleb(b, i) { var v = 0, s = 0, c; do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128); if (s < 32 && (c & 64)) { v |= -(1 << s); } sVal = v | 0; return i; }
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
    throw new Error('WSC04 unknown FB ' + sub);
  }
  function putUleb(out, pos, v) { v >>>= 0; while (v >= 128) { out[pos++] = (v & 127) | 128; v >>>= 7; } out[pos++] = v; return pos; }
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
    if (tags.length !== count) { throw new Error('WSC04 int tag len'); }
    var signed = (fl & 1) !== 0, useIdent = (fl & 2) !== 0, escMode = (fl >> 2) & 3;
    var ho = 9, fr = new Uint32Array(nFr);
    for (var fi = 0; fi < nFr; fi++) { fr[fi] = hdv.getUint32(ho, true); ho += 4; }
    ho += 4;
    var top = new Int32Array(nTop);
    if (useIdent) { for (var ti = 0; ti < nTop; ti++) { top[ti] = ti; } }
    else {
      var dp = ho;
      for (var ti2 = 0; ti2 < nTop; ti2++) { dp = readUleb(hdr, dp); top[ti2] = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0); }
    }
    var baseDel = nTop + nMtf, endDel = baseDel + 2 * dh, baseFr = 255 - nFr;
    var cache = new Int32Array(nMtf || 1), cLen = 0, prev = 0, ep = 0;
    var ib = 0, i0 = 0, i1 = 0, i2 = 0, i3 = 0, p2 = null, p3 = null;
    if (escMode === 3) {
      var n3 = 0; for (var k0 = 0; k0 < esc.length; k0++) { if (esc[k0] >= 3) { n3++; } }
      p2 = escP23.subarray(0, n3); p3 = escP23.subarray(n3);
    }
    for (var i = 0; i < count; i++) {
      var t = tags[i], v;
      if (t < nTop) { v = top[t]; out[i] = v; prev = v; continue; }
      if (t < baseDel) {
        var mi = t - nTop; v = cache[mi];
        if (mi > 0) { for (var j = mi; j > 0; j--) { cache[j] = cache[j - 1]; } cache[0] = v; }
        out[i] = v; prev = v; continue;
      }
      if (t < endDel) { v = (prev + (t - baseDel - dh)) | 0; }
      else if (t >= baseFr && t < 255) { var fidx = t - baseFr; v = fr[fidx] | 0; fr[fidx] = (fr[fidx] + 1) >>> 0; }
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
      } else { throw new Error('WSC04 bad int tag ' + t); }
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
      } else { throw new Error('WSC04 bad float tag ' + t); }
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
    if (got !== cnt) { throw new Error('WSC04 elem count'); }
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
          else { throw new Error('WSC04 bad global op ' + gop); }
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

  var noncodeMisc = chunks[0], typeMain = chunks[1], typeCSup = chunks[2], typeCHt = chunks[3];
  var globalMain = chunks[4], globalTU16 = chunks[5], dataSec = chunks[6], hdrsB = chunks[7];
  var locMain = chunks[8], locHtEsc = chunks[9], opsB = chunks[10], locAll = chunks[11];
  var gTags = chunks[12], gEsc = chunks[13], rfnTags = chunks[14], rfnEsc = chunks[15];
  var i32Tags = chunks[16], i32Bl = chunks[17], i32P0 = chunks[18], i32P1 = chunks[19], i32P23 = chunks[20];
  var i64Raw = chunks[21], f32Tags = chunks[22], f32Esc = chunks[23], f64Tags = chunks[24], f64Esc = chunks[25];
  var ssetTags = chunks[26], ssetEsc = chunks[27];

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
  if (mp !== metaSecs.length || ncp !== noncodeMisc.length) { throw new Error('WSC04 noncode cursor mismatch'); }

  var hdv2 = new DataView(hdrsB.buffer, hdrsB.byteOffset, hdrsB.byteLength);
  var lSw = hdv2.getUint32(0, true), lBp = hdv2.getUint32(4, true), lGh = hdv2.getUint32(8, true), lRh = hdv2.getUint32(12, true);
  var lIh = hdv2.getUint32(16, true), lSh = hdv2.getUint32(20, true), lF3h = hdv2.getUint32(24, true), lF6h = hdv2.getUint32(28, true);
  var ho = 32;
  var swapB = hdrsB.subarray(ho, ho + lSw); ho += lSw;
  var bpeB = hdrsB.subarray(ho, ho + lBp); ho += lBp;
  var gHdr = hdrsB.subarray(ho, ho + lGh); ho += lGh;
  var rfnHdr = hdrsB.subarray(ho, ho + lRh); ho += lRh;
  var i32Hdr = hdrsB.subarray(ho, ho + lIh); ho += lIh;
  var ssetHdr = hdrsB.subarray(ho, ho + lSh); ho += lSh;
  var f32Hdr = hdrsB.subarray(ho, ho + lF3h); ho += lF3h;
  var f64Hdr = hdrsB.subarray(ho, ho + lF6h);

  var nswap = swapB.length >= 2 ? (swapB[0] | (swapB[1] << 8)) : 0;
  var hasSwap = nswap > 0, maxSwap = 0, swPairs = hasSwap ? new Int32Array(nswap * 2) : null;
  if (hasSwap) {
    var ssp = 2;
    for (var si = 0; si < nswap; si++) {
      var a = swapB[ssp++]; ssp = readUleb(swapB, ssp); var bv = uVal;
      swPairs[si * 2] = a; swPairs[si * 2 + 1] = bv;
      if (a > maxSwap) { maxSwap = a; } if (bv > maxSwap) { maxSwap = bv; }
    }
  }
  var swapArr = hasSwap ? new Int32Array(maxSwap + 1).fill(-1) : null;
  if (hasSwap) {
    for (var si2 = 0; si2 < nswap; si2++) { var pa = swPairs[si2 * 2], pb = swPairs[si2 * 2 + 1]; swapArr[pa] = pb; swapArr[pb] = pa; }
  }
  function unmapT(v) { if (v >= 0 && v <= maxSwap) { var m = swapArr[v]; if (m >= 0) { return m; } } return v; }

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
  var ssetVals = decodeIntStream(ssetHdr, ssetTags, ssetEsc);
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
  var k2 = [0x07,0x08,0x0C,0x0D,0x10,0x12,0x18,0x25,0x26,0x3F,0x40,0xD0,0xD5,0xD6];
  for (var ki2 = 0; ki2 < k2.length; ki2++) { opKind[k2[ki2]] = 2; }
  opKind[0x14] = hasSwap ? 21 : 2; opKind[0x15] = hasSwap ? 21 : 2;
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
  var ploc = 0, pg = 0, prfn = 0, pi32 = 0, pi64 = 0, pf32 = 0, pf64 = 0, psset = 0;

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
          if (savedP >= 0) { src = opsB; p = savedP; send = opsB.length; savedP = -1; }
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
        depth++; p = readUleb(src, p);
        rawOps[rp++] = 0x02; rawOps[rp++] = kd === 37 ? 0x64 : 0x63;
        rp = putSleb(rawOps, rp, hasSwap ? unmapT(uVal) : uVal);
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
        if (enableSsetSnew && sub === 5) {
          rp = putUleb(rawOps, rp, ssetVals[psset++]);
          var fEnd = skipLeb(src, p); while (p < fEnd) { rawOps[rp++] = src[p++]; }
        } else if (enableSsetSnew && (sub === 0 || sub === 1)) {
          rp = putUleb(rawOps, rp, ssetVals[psset++]);
        } else if (hasSwap) {
          if (sub <= 1 || sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16) {
            p = readUleb(src, p); rp = putUleb(rawOps, rp, unmapT(uVal));
          } else if (sub >= 20 && sub <= 23) {
            p = readSleb(src, p); rp = putSleb(rawOps, rp, sVal >= 0 ? unmapT(sVal) : sVal);
          } else if ((sub >= 2 && sub <= 5) || (sub >= 8 && sub <= 10) || (sub >= 17 && sub <= 19)) {
            p = readUleb(src, p); rp = putUleb(rawOps, rp, unmapT(uVal));
            var fe2 = skipLeb(src, p); while (p < fe2) { rawOps[rp++] = src[p++]; }
          } else if (sub === 24 || sub === 25) {
            var dp2 = skipLeb(src, p + 1); while (p < dp2) { rawOps[rp++] = src[p++]; }
            p = readSleb(src, p); rp = putSleb(rawOps, rp, sVal >= 0 ? unmapT(sVal) : sVal);
            p = readSleb(src, p); rp = putSleb(rawOps, rp, sVal >= 0 ? unmapT(sVal) : sVal);
          } else {
            var pe2 = skipFbImms(src, p, sub); while (p < pe2) { rawOps[rp++] = src[p++]; }
          }
        } else {
          var pe3 = skipFbImms(src, p, sub); while (p < pe3) { rawOps[rp++] = src[p++]; }
        }
        runStart = p; continue;
      }
      if (kd === 21) {
        var rEnd21 = p - 1; while (runStart < rEnd21) { rawOps[rp++] = src[runStart++]; }
        rawOps[rp++] = op; p = readUleb(src, p); rp = putUleb(rawOps, rp, unmapT(uVal)); runStart = p; continue;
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
        if (hasSwap && (src[p] === 0x63 || src[p] === 0x64)) {
          while (runStart < p) { rawOps[rp++] = src[runStart++]; }
          rawOps[rp++] = src[p++]; p = readSleb(src, p); rp = putSleb(rawOps, rp, sVal >= 0 ? unmapT(sVal) : sVal);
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
          if (savedP >= 0) { src = opsB; p = savedP; send = opsB.length; savedP = -1; }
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
      } else { throw new Error('WSC04 bad op ' + op); }
    }
    oEnds[fj] = rp;
  }
  if (savedP >= 0) { p = savedP; }
  if (p !== opsB.length || rp !== origOpsLen) { throw new Error('WSC04 ops cursor mismatch'); }

  var codeLen = ulebLen(nfuncs);
  for (var fk = 0; fk < nfuncs; fk++) { var bsz = (lEnds[fk] - lStarts[fk]) + (oEnds[fk] - oStarts[fk]); codeLen += ulebLen(bsz) + bsz; }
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
        wp = putUleb(out, wp, (le2 - ls2) + (oe2 - os2));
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


def _minify_js_safe(src):
    out = []; i = 0; n = len(src)
    while i < n:
        c = src[i]
        if c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\": j += 2
                elif src[j] == "'": j += 1; break
                else: j += 1
            out.append(src[i:j]); i = j
        elif c == "/" and i + 1 < n and src[i + 1] == "/":
            j = src.find("\n", i + 2); i = n if j < 0 else j + 1
        elif c in " \t\r\n":
            prev = out[-1][-1] if out and out[-1] else ""
            while i < n and src[i] in " \t\r\n": i += 1
            nxt = src[i] if i < n else ""
            if (prev.isalnum() or prev in "_$") and (nxt.isalnum() or nxt in "_$"): out.append(" ")
        else: out.append(c); i += 1
    return "".join(out)


_JS_MIN_CACHE = None


def get_wsc04_js_unpacker(minified=True):
    """Return strict-mode self-contained JS defining globalThis.__minecraftUnpackWsc04."""
    if not minified:
        return WSC04_JS_UNPACKER
    global _JS_MIN_CACHE
    if _JS_MIN_CACHE is not None:
        return _JS_MIN_CACHE
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    uglify_bin = os.path.join(repo, paths.UGLIFY)
    node_bin = shutil.which("node")
    if node_bin and os.path.isfile(uglify_bin):
        try:
            with tempfile.TemporaryDirectory(prefix="wsc04-min-") as td:
                in_p = os.path.join(td, "in.js"); out_p = os.path.join(td, "out.js")
                with open(in_p, "w", encoding="utf-8", newline="\n") as f:
                    f.write(WSC04_JS_UNPACKER)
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
    _JS_MIN_CACHE = _minify_js_safe(WSC04_JS_UNPACKER)
    return _JS_MIN_CACHE


# =============================================================================
# PART 8: SELFCHECK (PURE XZ + PPMD7 CALLBACK/LZMA2-COPY + WORKER + V8)
# =============================================================================

def selfcheck(wasm_paths=None):
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    if wasm_paths is None:
        wasm_paths = []
        for rel in (paths.BUILD / "engine/classes263.wasm", os.path.join(paths.SITE, "wasm-gc/minecraft_web_wgsl.wasm")):
            p = os.path.join(repo, rel)
            if os.path.isfile(p): wasm_paths.append(p)
    node = shutil.which("node")
    if not node:
        raise RuntimeError("node not found for WSC04 selfcheck")

    js_min = get_wsc04_js_unpacker(minified=True)
    print(f"WSC04 JS unpacker: {len(WSC04_JS_UNPACKER):,} B raw -> {len(js_min):,} B min -> {len(lzma.compress(js_min.encode(), preset=9)):,} B xz", flush=True)

    # 1. Verify minified JS syntax + Worker .toString() re-eval + malformed rejection + missing ppmdDecode rejection
    node_unit = r"""
'use strict';
const fs = require('fs'), vm = require('vm');
const src = fs.readFileSync(process.argv[1], 'utf8');
const ctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, Int16Array, Uint16Array, DataView, Array, Error, Math });
ctx.globalThis = ctx; vm.runInContext(src, ctx);
const wctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, Int16Array, Uint16Array, DataView, Array, Error, Math });
wctx.globalThis = wctx;
vm.runInContext("'use strict'; globalThis.__minecraftUnpackWsc04 = " + ctx.__minecraftUnpackWsc04.toString() + ";", wctx);
for (const bad of [new Uint8Array(0), new Uint8Array(32), new Uint8Array([87,83,67,48,52,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,99,0,0,0,0,0,0,0])]) {
  let ok = false; try { wctx.__minecraftUnpackWsc04(bad); } catch (e) { ok = true; }
  if (!ok) throw new Error('Accepted malformed WSC04');
}
console.log('UNIT_PASS');
"""
    with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
        tf.write(js_min); js_p = tf.name
    try:
        subprocess.run([node, "-e", node_unit, js_p], check=True)
        for wp in wasm_paths:
            raw = open(wp, "rb").read()
            want_sha = hashlib.sha256(raw).hexdigest()

            # A. Pure-XZ path (ppmd_encode=None)
            xz_mb, rlen = pack_wsc04_xz(raw, preset=6, extreme=False, multiblock=True)
            flat = lzma.decompress(xz_mb)
            assert unpack_wsc04(flat) == raw, f"Python pure-XZ roundtrip failed on {wp}"

            # B. Hybrid PPMd7-callback + LZMA2 uncompressed-copy block path (verified using zlib mock codec end-to-end!)
            def mock_enc(b, order, mem_mb): return zlib.compress(b, 6)
            def mock_dec(c, out_len, order, mem_mb): return zlib.decompress(c)
            xz_hyb, rlen_h = pack_wsc04_xz(raw, preset=6, extreme=False, multiblock=True,
                                           ppmd_encode=mock_enc, ppmd_decode=mock_dec)
            flat_h = lzma.decompress(xz_hyb)
            assert unpack_wsc04(flat_h, ppmd_decode=mock_dec) == raw, f"Python hybrid roundtrip failed on {wp}"

            node_rt = r"""
'use strict';
const fs = require('fs'), vm = require('vm'), crypto = require('crypto'), zlib = require('zlib');
vm.runInThisContext(fs.readFileSync(process.argv[1], 'utf8'));
const flatPure = fs.readFileSync(process.argv[2]);
const flatHyb = fs.readFileSync(process.argv[3]);
const wantSha = process.argv[4];
(async () => {
  const t0 = performance.now();
  const out = globalThis.__minecraftUnpackWsc04(flatPure);
  const tCold = performance.now() - t0;
  const sha = crypto.createHash('sha256').update(out).digest('hex');
  if (sha !== wantSha) throw new Error('Pure SHA mismatch');
  // Also test hybrid ppmdDecode callback path!
  const outH = globalThis.__minecraftUnpackWsc04(flatHyb, (src, outLen, ord, mem) => new Uint8Array(zlib.inflateSync(src)));
  const shaH = crypto.createHash('sha256').update(outH).digest('hex');
  if (shaH !== wantSha) throw new Error('Hybrid SHA mismatch');
  // Test missing ppmdDecode rejected when ppmdMask != 0
  const dvH = new DataView(flatHyb.buffer, flatHyb.byteOffset, flatHyb.byteLength);
  if (dvH.getUint32(28, true) !== 0) {
    let rejP = false; try { globalThis.__minecraftUnpackWsc04(flatHyb); } catch (e) { rejP = true; }
    if (!rejP) throw new Error('Accepted hybrid WSC04 without ppmdDecode');
  }
  const t1 = performance.now();
  globalThis.__minecraftUnpackWsc04(flatPure);
  const tWarm = performance.now() - t1;
  if (!WebAssembly.validate(out, { builtins: ['js-string'] })) throw new Error('WebAssembly.validate failed');
  await WebAssembly.compile(out, { builtins: ['js-string'] });
  const bad = new Uint8Array(flatPure.length + 1); bad.set(flatPure);
  let rej = false; try { globalThis.__minecraftUnpackWsc04(bad); } catch (e) { rej = true; }
  if (!rej) throw new Error('Trailing byte accepted');
  console.log(`PASS len=${out.length} cold=${tCold.toFixed(1)}ms warm=${tWarm.toFixed(1)}ms sha=${sha.slice(0,16)}`);
})().catch(e => { console.error(e); process.exit(1); });
"""
            with tempfile.TemporaryDirectory() as td:
                p1 = os.path.join(td, "p.wsc04"); p2 = os.path.join(td, "h.wsc04")
                open(p1, "wb").write(flat); open(p2, "wb").write(flat_h)
                r = subprocess.run([node, "-e", node_rt, js_p, p1, p2, want_sha], capture_output=True, text=True, check=True)
                print(f"  {os.path.basename(wp):26s}: WSC04_raw={rlen:10,d} | xz6_mb={len(xz_mb):9,d} | {r.stdout.strip()}", flush=True)

        # 2. Optional end-to-end REAL PPMd7 + REAL p-loader decoder.wasm + minecraft_xz_loader.js check
        loader_js_p = os.path.join(repo, "scripts", "minecraft_xz_loader.js")
        zig_bin = shutil.which("zig")
        if not zig_bin:
            cand = os.path.join(os.path.expanduser("~"), "Tools", "zig-0.16.0", "zig.exe")
            if os.path.isfile(cand): zig_bin = cand
        if wasm_paths and zig_bin and os.path.isfile(loader_js_p):
            try:
                sys.path.insert(0, os.path.join(repo, "scripts"))
                import minecraft_xz as _mxz
                loader_wasm = _mxz.build_decoder(zig_bin)
                wp0 = wasm_paths[0]
                raw0 = open(wp0, "rb").read()
                want_sha0 = hashlib.sha256(raw0).hexdigest()
                enc_p = lambda d, o, m: _mxz.ppmd7_encode(d, order=o, mem_mb=m, zig=zig_bin)
                dec_p = lambda c, n, o, m: _mxz.ppmd7_decode(c, n, order=o, mem_mb=m, zig=zig_bin)
                flat_p, parts_p, pnames = pack_wsc04_parts(raw0, ppmd_encode=enc_p, ppmd_decode=dec_p)
                mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(flat_p)) + b"wsc04"
                sp_p = wsc04_multiblock_specs(parts_p, ppmd_names=pnames, prefix=mcxz_hdr)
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
  const ents = await globalThis.__minecraftXZDecode(ct, mod);
  const ms = performance.now() - t0;
  const sha = crypto.createHash('sha256').update(ents.wasm).digest('hex');
  if (sha !== want) throw new Error('Real PPMd7 SHA mismatch');
  if (!WebAssembly.validate(ents.wasm, { builtins: ['js-string'] })) throw new Error('validate failed');
  await WebAssembly.compile(ents.wasm, { builtins: ['js-string'] });
  console.log(`REAL_PPMD7_PASS total=${ms.toFixed(1)}ms len=${ents.wasm.length} sha=${sha.slice(0,16)}`);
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
    print("WSC04_SELFCHECK_PASS", flush=True)
    return 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--selfcheck", action="store_true")
    ap.add_argument("wasm", nargs="*")
    args = ap.parse_args()
    if args.selfcheck:
        raise SystemExit(selfcheck(args.wasm or None))
    ap.error("use --selfcheck")
