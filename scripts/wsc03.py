#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""WSC03: 100% lossless structural transform, index canonicalizer, and multi-block XZ packer for WASM-GC & WASM-MVP.

Public Python API (zero circular imports; stdlib only):
    WSC03_MAGIC                                    -> b"WSC03\\x00\\x00\\x00"
    canonicalize_wasm(wasm_bytes, ...)             -> lossless V8-valid WASM bytes (Canon F+G)
    remap_funcmap(funcmap_text, fmap)              -> remapped wasm-opt --symbolmap text
    pack_wsc03(wasm_bytes, ...)                    -> verified bit-exact WSC03 bytes (or None)
    pack_wsc03_parts(wasm_bytes, ...)              -> (flat_bytes, parts_list) (or (None, None))
    unpack_wsc03(packed)                           -> exact original WASM bytes
    wsc03_multiblock_specs(parts)                  -> [(chunk_bytes, lc, lp, pb), ...]
    build_multiblock_xz(specs, ...)                -> standard CRC32 multi-block .xz bytes (decoder.wasm safe)
    pack_wsc03_xz(wasm_bytes, ...)                 -> (xz_bytes, wsc03_raw_len)
    WSC03_JS_UNPACKER                              -> strict-mode self-contained JS source
    get_wsc03_js_unpacker(minified=True)           -> JS source defining globalThis.__minecraftUnpackWsc03

CLI selfcheck:
    python scripts/wsc03.py --selfcheck
"""
import argparse
import collections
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

WSC03_MAGIC = b"WSC03\x00\x00\x00"

# 31 unused 1-byte opcodes for 0xFB sub 0..30 (identical to WSC02)
_FB_TO_OP = tuple(range(0xC5, 0xD0)) + tuple(range(0xD7, 0xEB))
_OP_TO_FB = {op: sub for sub, op in enumerate(_FB_TO_OP)}

# 14 permanently illegal WASM opcodes (0xEB..0xF8) for 1-byte idiom folding:
_OP_BLK_V   = 0xEB  # 0x02 0x40 (block void)
_OP_LOOP_V  = 0xEC  # 0x03 0x40 (loop void)
_OP_IF_V    = 0xED  # 0x04 0x40 (if void)
_OP_BLK_I32 = 0xEE  # 0x02 0x7F (block i32)
_OP_IF_I32  = 0xEF  # 0x04 0x7F (if i32)
_OP_RN15    = 0xF0  # 0xD0 0x71 (ref.null none)
_OP_RN13    = 0xF1  # 0xD0 0x73 (ref.null nofunc)
_OP_RN14    = 0xF2  # 0xD0 0x72 (ref.null noextern)
_OP_THROW0  = 0xF3  # 0x08 0x00 (throw 0)
_OP_BRNN0   = 0xF4  # 0xD6 0x00 (br_on_non_null 0)
_OP_BR0     = 0xF5  # 0x0C 0x00 (br 0)
_OP_BRIF0   = 0xF6  # 0x0D 0x00 (br_if 0)
_OP_BRIF1   = 0xF7  # 0x0D 0x01 (br_if 1)
_OP_LGET0   = 0xF8  # 0x20 0x00 (local.get 0)


# =============================================================================
# LOW-LEVEL WASM / LEB128 HELPERS (SELF-CONTAINED)
# =============================================================================

def _uleb(buf, i):
    v = s = 0
    while True:
        c = buf[i]
        i += 1
        v |= (c & 0x7F) << s
        if not (c & 0x80):
            return v, i
        s += 7


def _sleb(buf, i):
    v = s = 0
    while True:
        c = buf[i]
        i += 1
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
    flags = buf[i]
    i += 1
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
    i = 8
    n = len(data)
    while i < n:
        sid = data[i]
        i += 1
        slen, i = _uleb(data, i)
        if i + slen > n:
            raise ValueError("truncated WASM section")
        yield sid, i, slen
        i += slen


# =============================================================================
# PART 1: LOSSLESS WASM-TO-WASM CANONICALIZATION (ZERO RUNTIME COST, V8-SAFE)
# =============================================================================

def remap_funcmap(funcmap_text, fmap):
    """Remap wasm-opt --symbolmap lines ('<idx>:<name>') through function index map old_idx -> new_idx."""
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
    """Losslessly canonicalize function ordering (Canon v2: top-K hot-call ftypes first,
    remaining ftypes in Binaryen ascending --reorder-types order, clustered by skeleton + loc_sig)
    and global ordering (top-64 hot + pure first-use with init-dependent globals at the tail).
    Zero runtime cost, 100% V8-valid. If return_funcmap=True, returns (new_wasm, fmap)."""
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
        p = secs[2][0]
        nimp, p = _uleb(wasm, p)
        for _ in range(nimp):
            _, p = _name_at(wasm, p)
            _, p = _name_at(wasm, p)
            k = wasm[p]; p += 1
            if k == 0:
                _, p = _uleb(wasm, p)
                imp_funcs += 1
            elif k == 1:
                p = _skip_limits(wasm, _skip_reftype(wasm, p))
            elif k == 2:
                p = _skip_limits(wasm, p)
            elif k == 3:
                p = _skip_reftype(wasm, p) + 1
            elif k == 4:
                _, p = _uleb(wasm, p)
            else:
                return wasm, None

    p = secs[3][0]
    nf, p = _uleb(wasm, p)
    if nf < 2:
        return wasm, None
    ftypes = []
    for _ in range(nf):
        t, p = _uleb(wasm, p)
        ftypes.append(t)

    p = secs[10][0]
    nf2, p = _uleb(wasm, p)
    if nf != nf2:
        return wasm, None
    bodies = []
    skel_keys = []
    call_cnt = collections.Counter()

    for fi in range(nf):
        bsz, p = _uleb(wasm, p)
        b0 = p
        bend = p + bsz
        bodies.append((b0, bend))
        l0 = p
        nd, p = _uleb(wasm, p)
        for _ in range(nd):
            _, p = _uleb(wasm, p)
            p = _skip_reftype(wasm, p)
        loc_sig = wasm[l0:p]
        skel = bytearray()
        while p < bend:
            op = wasm[p]; p += 1
            skel.append(op)
            if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                pass
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                p = _skip_blocktype(wasm, p)
                if op == 0x1F:
                    nc, p = _uleb(wasm, p)
                    for _ in range(nc):
                        ck = wasm[p]; p += 1
                        if ck in (0, 1):
                            p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
            elif op in (0x10, 0x12):
                v, p = _uleb(wasm, p)
                call_cnt[v] += 1
            elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x14, 0x15, 0x18, 0x20, 0x21, 0x22,
                        0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                p = _skip_leb(wasm, p)
            elif op == 0x0E:
                nt, p = _uleb(wasm, p)
                for _ in range(nt + 1):
                    p = _skip_leb(wasm, p)
            elif op in (0x11, 0x13):
                p = _skip_leb(wasm, _skip_leb(wasm, p))
            elif op == 0x1C:
                nt, p = _uleb(wasm, p)
                for _ in range(nt):
                    p = _skip_reftype(wasm, p)
            elif 0x28 <= op <= 0x3E:
                al, p = _uleb(wasm, p)
                if al & 0x40:
                    p = _skip_leb(wasm, p)
                p = _skip_leb(wasm, p)
            elif op == 0x43:
                p += 4
            elif op == 0x44:
                p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p)
                skel.append(sub & 0xFF)
                p = _skip_fb_imms(wasm, p, sub)
                if p < 0:
                    return wasm, None
            elif op == 0xFC:
                sub, p = _uleb(wasm, p)
                if sub <= 7:
                    pass
                elif sub in (8, 10, 12, 14):
                    p = _skip_leb(wasm, _skip_leb(wasm, p))
                elif sub in (9, 11, 13, 15, 16, 17):
                    p = _skip_leb(wasm, p)
                else:
                    return wasm, None
            elif op == 0xFD:
                sub, p = _uleb(wasm, p)
                p = _skip_simd_imms(wasm, p, sub)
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
            for old_d in order_def:
                _put_uleb(buf, ftypes[old_d])
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 6:
            p = start; ng, p = _uleb(wasm, p)
            buf = bytearray(_encode_uleb(ng))
            for _ in range(ng):
                g0 = p; p = _skip_reftype(wasm, p) + 1
                buf += wasm[g0:p]
                while True:
                    op = wasm[p]; p += 1; buf.append(op)
                    if op == 0x0B:
                        break
                    elif op == 0xD2:
                        v, p = _uleb(wasm, p); _put_uleb(buf, fmap[v])
                    elif op in (0x23, 0x41, 0x42, 0xD0):
                        ep = _skip_leb(wasm, p); buf += wasm[p:ep]; p = ep
                    elif op == 0x43:
                        buf += wasm[p:p + 4]; p += 4
                    elif op == 0x44:
                        buf += wasm[p:p + 8]; p += 8
                    elif op == 0xFB:
                        s0 = p; sub, p = _uleb(wasm, p); ep = _skip_fb_imms(wasm, p, sub)
                        if ep < 0:
                            return wasm, None
                        buf += wasm[s0:ep]; p = ep
                    else:
                        return wasm, None
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 7:
            p = start; ne, p = _uleb(wasm, p)
            buf = bytearray(_encode_uleb(ne))
            for _ in range(ne):
                b0 = p; _, p = _name_at(wasm, p)
                kind = wasm[p]; kpos = p + 1; idx, p = _uleb(wasm, kpos)
                if kind == 0:
                    buf += wasm[b0:kpos] + _encode_uleb(fmap[idx])
                else:
                    buf += wasm[b0:p]
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 8:
            st, _ = _uleb(wasm, start)
            buf = _encode_uleb(fmap[st])
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 9:
            p = start; end = start + slen; ne, p = _uleb(wasm, p)
            buf = bytearray(_encode_uleb(ne))
            ok = True
            for _ in range(ne):
                fl, p = _uleb(wasm, p)
                if fl == 3:
                    ek = wasm[p]; p += 1
                    if ek != 0:
                        ok = False; break
                    cnt, p = _uleb(wasm, p)
                    idxs = []
                    for _ in range(cnt):
                        v, p = _uleb(wasm, p); idxs.append(fmap[v])
                    idxs = sorted(set(idxs))
                    _put_uleb(buf, 3); buf.append(0); _put_uleb(buf, len(idxs))
                    for v in idxs:
                        _put_uleb(buf, v)
                elif fl == 0:
                    _put_uleb(buf, 0)
                    e0 = p
                    while wasm[p] != 0x0B:
                        p += 1
                    p += 1
                    buf += wasm[e0:p]
                    cnt, p = _uleb(wasm, p); _put_uleb(buf, cnt)
                    for _ in range(cnt):
                        v, p = _uleb(wasm, p); _put_uleb(buf, fmap[v])
                else:
                    ok = False; break
            if not ok or p != end:
                return wasm, None
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 10:
            c_out = bytearray(_encode_uleb(nf))
            for old_d in order_def:
                b0, bend = bodies[old_d]
                p = b0; nd, p = _uleb(wasm, p)
                for _ in range(nd):
                    _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
                fbuf = bytearray(wasm[b0:p])
                run = p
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
                                if ck in (0, 1):
                                    p = _skip_leb(wasm, p)
                                p = _skip_leb(wasm, p)
                    elif op in (0x10, 0x12, 0xD2):
                        fbuf += wasm[run:p]
                        v, p = _uleb(wasm, p)
                        _put_uleb(fbuf, fmap[v])
                        run = p
                    elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x14, 0x15, 0x18, 0x20, 0x21, 0x22,
                                0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD5, 0xD6):
                        p = _skip_leb(wasm, p)
                    elif op == 0x0E:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt + 1):
                            p = _skip_leb(wasm, p)
                    elif op in (0x11, 0x13):
                        p = _skip_leb(wasm, _skip_leb(wasm, p))
                    elif op == 0x1C:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt):
                            p = _skip_reftype(wasm, p)
                    elif 0x28 <= op <= 0x3E:
                        al, p = _uleb(wasm, p)
                        if al & 0x40:
                            p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
                    elif op == 0x43:
                        p += 4
                    elif op == 0x44:
                        p += 8
                    elif op == 0xFB:
                        sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                    elif op == 0xFC:
                        sub, p = _uleb(wasm, p)
                        if sub <= 7:
                            pass
                        elif sub in (8, 10, 12, 14):
                            p = _skip_leb(wasm, _skip_leb(wasm, p))
                        else:
                            p = _skip_leb(wasm, p)
                    elif op == 0xFD:
                        sub, p = _uleb(wasm, p)
                        p = _skip_simd_imms(wasm, p, sub)
                fbuf += wasm[run:bend]
                _put_uleb(c_out, len(fbuf))
                c_out += fbuf
            out.append(sid); _put_uleb(out, len(c_out)); out += c_out
        else:
            out.append(sid); _put_uleb(out, slen); out += wasm[start:start + slen]
    return bytes(out), fmap


def _canonicalize_globals(wasm, top_k=64):
    """Top-K hot + pure first-use global renumbering with init-dependent globals placed at the tail."""
    secs = {sid: (start, slen) for sid, start, slen in _sections_of(wasm) if sid != 0}
    if 6 not in secs or 10 not in secs:
        return wasm
    imp_globals = 0
    if 2 in secs:
        p = secs[2][0]; nimp, p = _uleb(wasm, p)
        for _ in range(nimp):
            _, p = _name_at(wasm, p); _, p = _name_at(wasm, p)
            k = wasm[p]; p += 1
            if k == 0:
                _, p = _uleb(wasm, p)
            elif k == 1:
                p = _skip_limits(wasm, _skip_reftype(wasm, p))
            elif k == 2:
                p = _skip_limits(wasm, p)
            elif k == 3:
                p = _skip_reftype(wasm, p) + 1; imp_globals += 1
            elif k == 4:
                _, p = _uleb(wasm, p)
            else:
                return wasm

    p = secs[6][0]; ng, p = _uleb(wasm, p)
    if ng <= top_k:
        return wasm
    g_entries = []
    has_refs = set()
    for gi in range(ng):
        g0 = p
        p = _skip_reftype(wasm, p) + 1
        refs = []
        while True:
            op = wasm[p]; p += 1
            if op == 0x0B:
                break
            elif op == 0x23:
                v, p = _uleb(wasm, p); refs.append(v)
            elif op in (0x41, 0x42, 0xD0, 0xD2):
                p = _skip_leb(wasm, p)
            elif op == 0x43:
                p += 4
            elif op == 0x44:
                p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                if p < 0:
                    return wasm
            else:
                return wasm
        if refs:
            has_refs.add(imp_globals + gi)
        g_entries.append((wasm[g0:p], refs))

    p = secs[10][0]; nf, p = _uleb(wasm, p)
    use_cnt = collections.Counter()
    first_use = []
    seen = set()
    for _ in range(nf):
        bsz, p = _uleb(wasm, p); bend = p + bsz
        nd, p = _uleb(wasm, p)
        for _ in range(nd):
            _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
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
                        if ck in (0, 1):
                            p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
            elif op in (0x23, 0x24):
                v, p = _uleb(wasm, p)
                use_cnt[v] += 1
                if v >= imp_globals and v not in seen:
                    seen.add(v); first_use.append(v)
            elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                        0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                p = _skip_leb(wasm, p)
            elif op == 0x0E:
                nt, p = _uleb(wasm, p)
                for _ in range(nt + 1):
                    p = _skip_leb(wasm, p)
            elif op in (0x11, 0x13):
                p = _skip_leb(wasm, _skip_leb(wasm, p))
            elif op == 0x1C:
                nt, p = _uleb(wasm, p)
                for _ in range(nt):
                    p = _skip_reftype(wasm, p)
            elif 0x28 <= op <= 0x3E:
                al, p = _uleb(wasm, p)
                if al & 0x40:
                    p = _skip_leb(wasm, p)
                p = _skip_leb(wasm, p)
            elif op == 0x43:
                p += 4
            elif op == 0x44:
                p += 8
            elif op == 0xFB:
                sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                if p < 0:
                    return wasm
            elif op == 0xFC:
                sub, p = _uleb(wasm, p)
                if sub <= 7:
                    pass
                elif sub in (8, 10, 12, 14):
                    p = _skip_leb(wasm, _skip_leb(wasm, p))
                else:
                    p = _skip_leb(wasm, p)
            elif op == 0xFD:
                sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
            else:
                return wasm

    hot = [g for g, _ in use_cnt.most_common() if g >= imp_globals and g not in has_refs][:top_k]
    hot_set = set(hot)
    indep_fu = [g for g in first_use if g not in hot_set and g not in has_refs]
    emitted = set(range(imp_globals))
    order = []

    def emit(g):
        if g in emitted:
            return
        for r in g_entries[g - imp_globals][1]:
            emit(r)
        emitted.add(g)
        order.append(g)

    for g in hot:
        emit(g)
    for g in indep_fu:
        emit(g)
    for g in range(imp_globals, imp_globals + ng):
        if g not in has_refs:
            emit(g)
    for g in sorted(has_refs):
        emit(g)
    if len(order) != ng:
        return wasm
    gmap = {i: i for i in range(imp_globals)}
    for new_pos, old_g in enumerate(order):
        gmap[old_g] = imp_globals + new_pos

    out = bytearray(wasm[:8])
    for sid, start, slen in _sections_of(wasm):
        if sid == 6:
            buf = bytearray(_encode_uleb(ng))
            for old_g in order:
                raw_g, refs = g_entries[old_g - imp_globals]
                if not refs:
                    buf += raw_g
                else:
                    gp = _skip_reftype(raw_g, 0) + 1
                    buf += raw_g[:gp]
                    while gp < len(raw_g):
                        op = raw_g[gp]; gp += 1; buf.append(op)
                        if op == 0x0B:
                            break
                        elif op == 0x23:
                            v, gp = _uleb(raw_g, gp); _put_uleb(buf, gmap[v])
                        elif op in (0x41, 0x42, 0xD0, 0xD2):
                            ep = _skip_leb(raw_g, gp); buf += raw_g[gp:ep]; gp = ep
                        elif op == 0x43:
                            buf += raw_g[gp:gp + 4]; gp += 4
                        elif op == 0x44:
                            buf += raw_g[gp:gp + 8]; gp += 8
                        elif op == 0xFB:
                            s0 = gp; sub, gp = _uleb(raw_g, gp); ep = _skip_fb_imms(raw_g, gp, sub)
                            buf += raw_g[s0:ep]; gp = ep
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 7:
            p = start; ne, p = _uleb(wasm, p)
            buf = bytearray(_encode_uleb(ne))
            for _ in range(ne):
                b0 = p; _, p = _name_at(wasm, p)
                kind = wasm[p]; kpos = p + 1; idx, p = _uleb(wasm, kpos)
                if kind == 3:
                    buf += wasm[b0:kpos] + _encode_uleb(gmap[idx])
                else:
                    buf += wasm[b0:p]
            out.append(sid); _put_uleb(out, len(buf)); out += buf
        elif sid == 10:
            p = start; nf, p = _uleb(wasm, p)
            c_out = bytearray(_encode_uleb(nf))
            for _ in range(nf):
                bsz, p = _uleb(wasm, p); bend = p + bsz; b0 = p
                nd, p = _uleb(wasm, p)
                for _ in range(nd):
                    _, p = _uleb(wasm, p); p = _skip_reftype(wasm, p)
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
                                if ck in (0, 1):
                                    p = _skip_leb(wasm, p)
                                p = _skip_leb(wasm, p)
                    elif op in (0x23, 0x24):
                        fbuf += wasm[run:p]
                        v, p = _uleb(wasm, p); _put_uleb(fbuf, gmap[v]); run = p
                    elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                                0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                        p = _skip_leb(wasm, p)
                    elif op == 0x0E:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt + 1):
                            p = _skip_leb(wasm, p)
                    elif op in (0x11, 0x13):
                        p = _skip_leb(wasm, _skip_leb(wasm, p))
                    elif op == 0x1C:
                        nt, p = _uleb(wasm, p)
                        for _ in range(nt):
                            p = _skip_reftype(wasm, p)
                    elif 0x28 <= op <= 0x3E:
                        al, p = _uleb(wasm, p)
                        if al & 0x40:
                            p = _skip_leb(wasm, p)
                        p = _skip_leb(wasm, p)
                    elif op == 0x43:
                        p += 4
                    elif op == 0x44:
                        p += 8
                    elif op == 0xFB:
                        sub, p = _uleb(wasm, p); p = _skip_fb_imms(wasm, p, sub)
                    elif op == 0xFC:
                        sub, p = _uleb(wasm, p)
                        if sub <= 7:
                            pass
                        elif sub in (8, 10, 12, 14):
                            p = _skip_leb(wasm, _skip_leb(wasm, p))
                        else:
                            p = _skip_leb(wasm, p)
                    elif op == 0xFD:
                        sub, p = _uleb(wasm, p); p = _skip_simd_imms(wasm, p, sub)
                fbuf += wasm[run:bend]
                _put_uleb(c_out, len(fbuf))
                c_out += fbuf
            out.append(sid); _put_uleb(out, len(c_out)); out += c_out
        else:
            out.append(sid); _put_uleb(out, slen); out += wasm[start:start + slen]
    return bytes(out)


# =============================================================================
# PART 2: UNIFIED INTEGER / FLOAT STREAM CODECS
# =============================================================================

def _encode_int_stream(vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=()):
    n_front = len(frontiers)
    assert n_top + n_mtf + 2 * d_half + n_front <= 255
    if not vals:
        return struct.pack("<BBBBBI", 0, 0, 0, 0, 0, 0), b"", b""

    top_list = [v for v, _ in collections.Counter(vals).most_common(n_top)]
    n_top = len(top_list)
    use_ident = (not signed and top_list == list(range(n_top)))
    if use_ident:
        top_map = None
        dict_b = b""
    else:
        top_map = {v: i for i, v in enumerate(top_list)}
        db = bytearray()
        for v in top_list:
            _put_uleb(db, _zz_enc(v) if signed else v)
        dict_b = bytes(db)

    fr = list(frontiers)
    base_mtf = n_top
    base_del = n_top + n_mtf
    base_fr = 255 - n_front

    cache = []
    tags = bytearray()
    esc = bytearray()
    prev = 0
    for v in vals:
        if use_ident:
            if 0 <= v < n_top:
                tags.append(v); prev = v; continue
        elif top_map is not None:
            ti = top_map.get(v)
            if ti is not None:
                tags.append(ti); prev = v; continue
        if n_front:
            matched_f = -1
            for fi in range(n_front):
                if v == fr[fi]:
                    matched_f = fi; break
            if matched_f >= 0:
                tags.append(base_fr + matched_f)
                fr[matched_f] += 1
                if n_mtf:
                    cache.insert(0, v)
                    if len(cache) > n_mtf:
                        cache.pop()
                prev = v
                continue
        if n_mtf:
            try:
                mi = cache.index(v)
                tags.append(base_mtf + mi)
                if mi > 0:
                    del cache[mi]; cache.insert(0, v)
                prev = v
                continue
            except ValueError:
                pass
        dv = v - prev
        if d_half > 0 and -d_half <= dv < d_half:
            tags.append(base_del + (dv + d_half))
        else:
            tags.append(255)
            _put_uleb(esc, _zz_enc(v) if signed else v)
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf:
                cache.pop()
        prev = v

    flags = (1 if signed else 0) | (2 if use_ident else 0)
    hdr = bytearray(struct.pack("<BBBBBI", flags, n_top, n_mtf, d_half, n_front, len(vals)))
    for f0 in frontiers:
        hdr += struct.pack("<I", f0)
    hdr += struct.pack("<I", len(dict_b)) + dict_b
    return bytes(hdr), bytes(tags), bytes(esc)


def _decode_int_stream(hdr_dict, tags, esc):
    flags, n_top, n_mtf, d_half, n_front, count = struct.unpack_from("<BBBBBI", hdr_dict, 0)
    if count == 0:
        if len(tags) != 0 or len(esc) != 0:
            raise ValueError("WSC03 unexpected bytes in empty int stream")
        return []
    if len(tags) != count:
        raise ValueError("WSC03 int stream tag length mismatch")
    signed = bool(flags & 1)
    use_ident = bool(flags & 2)
    off = 9
    fr = list(struct.unpack_from(f"<{n_front}I", hdr_dict, off)) if n_front else []
    off += 4 * n_front
    dlen = struct.unpack_from("<I", hdr_dict, off)[0]; off += 4
    if use_ident:
        top = list(range(n_top))
    else:
        top = []
        dp = off
        for _ in range(n_top):
            v, dp = _uleb(hdr_dict, dp)
            top.append(_zz_dec(v) if signed else v)
        if dp != off + dlen:
            raise ValueError("WSC03 int stream dict mismatch")

    base_mtf = n_top
    base_del = n_top + n_mtf
    end_del = base_del + 2 * d_half
    base_fr = 255 - n_front

    cache = []
    out = [0] * count
    prev = 0
    ep = 0
    for i in range(count):
        t = tags[i]
        if t < n_top:
            v = top[t]
            out[i] = v; prev = v
            continue
        if t < base_del:
            mi = t - base_mtf
            v = cache[mi]
            if mi > 0:
                del cache[mi]; cache.insert(0, v)
            out[i] = v; prev = v
            continue
        if t < end_del:
            v = prev + (t - base_del - d_half)
        elif base_fr <= t < 255:
            fi = t - base_fr
            v = fr[fi]; fr[fi] = v + 1
        elif t == 255:
            raw_v, ep = _uleb(esc, ep)
            v = _zz_dec(raw_v) if signed else raw_v
        else:
            raise ValueError(f"WSC03 invalid int stream tag {t}")
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf:
                cache.pop()
        out[i] = v; prev = v
    if ep != len(esc):
        raise ValueError("WSC03 int stream esc length mismatch")
    return out


def _encode_float_stream(raw_bytes, width, n_top, n_mtf):
    count = len(raw_bytes) // width
    if count == 0:
        return struct.pack("<BBBI", width, 0, 0, 0), b"", b""
    vals = [raw_bytes[i * width:(i + 1) * width] for i in range(count)]
    top = [v for v, _ in collections.Counter(vals).most_common(n_top)]
    n_top = len(top)
    tmap = {v: i for i, v in enumerate(top)}
    cache = []
    tags = bytearray(); esc = bytearray()
    for v in vals:
        ti = tmap.get(v)
        if ti is not None:
            tags.append(ti); continue
        if n_mtf:
            try:
                mi = cache.index(v)
                tags.append(n_top + mi)
                if mi > 0:
                    del cache[mi]; cache.insert(0, v)
                continue
            except ValueError:
                pass
        tags.append(255); esc += v
        if n_mtf:
            cache.insert(0, v)
            if len(cache) > n_mtf:
                cache.pop()
    hdr = struct.pack("<BBBI", width, n_top, n_mtf, count)
    return hdr, bytes(tags), b"".join(top) + bytes(esc)


def _decode_float_stream(hdr, tags, dict_and_esc):
    width, n_top, n_mtf, count = struct.unpack_from("<BBBI", hdr, 0)
    if count == 0:
        if len(tags) != 0 or len(dict_and_esc) != 0:
            raise ValueError("WSC03 unexpected bytes in empty float stream")
        return b""
    if len(tags) != count:
        raise ValueError("WSC03 float tag length mismatch")
    top = [dict_and_esc[i * width:(i + 1) * width] for i in range(n_top)]
    ep = n_top * width
    cache = []
    out = bytearray(count * width)
    wp = 0
    for i in range(count):
        t = tags[i]
        if t < n_top:
            v = top[t]
        elif t < n_top + n_mtf:
            mi = t - n_top; v = cache[mi]
            if mi > 0:
                del cache[mi]; cache.insert(0, v)
        elif t == 255:
            v = dict_and_esc[ep:ep + width]; ep += width
            if n_mtf:
                cache.insert(0, v)
                if len(cache) > n_mtf:
                    cache.pop()
        else:
            raise ValueError(f"WSC03 invalid float tag {t}")
        out[wp:wp + width] = v; wp += width
    if ep != len(dict_and_esc):
        raise ValueError("WSC03 float esc length mismatch")
    return bytes(out)


# =============================================================================
# PART 3: SECTION-LEVEL LOSSLESS TRANSFORMS (TYPE, FUNC, GLOBAL, ELEM, DATA)
# =============================================================================

def _encode_type_sec(raw):
    """T2: Superclass inheritance field-prefix elision + columnar split."""
    try:
        p = 0; n = len(raw)
        ngrp, p = _uleb(raw, p)
        c_meta = bytearray(); c_super = bytearray(); c_cnts = bytearray()
        c_vtags = bytearray(); c_htypes = bytearray(); c_muts = bytearray()
        struct_fields = {}
        tidx = 0

        def emit_vt(buf, pos):
            b = buf[pos]
            c_vtags.append(b)
            if b in (0x63, 0x64):
                hv, np = _sleb(buf, pos + 1)
                if _encode_sleb(hv) != buf[pos + 1:np]:
                    raise ValueError("non-canon sleb")
                _put_uleb(c_htypes, _zz_enc(hv))
                return np
            return pos + 1

        for _ in range(ngrp):
            if raw[p] == 0x4E:
                cnt, p = _uleb(raw, p + 1)
                c_meta.append(0x4E); _put_uleb(c_cnts, cnt)
            else:
                cnt = 1; c_meta.append(0x00)
            for _ in range(cnt):
                sub_b = 0; supers = []
                if raw[p] in (0x50, 0x4F):
                    sub_b = raw[p]; ns, p = _uleb(raw, p + 1)
                    for _ in range(ns):
                        sv, p = _uleb(raw, p); supers.append(sv)
                k = raw[p]; p += 1
                if k == 0x60:
                    c_meta.append(0x60 | (1 if sub_b == 0x50 else (2 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv in supers:
                            _put_uleb(c_super, sv)
                    np_, p = _uleb(raw, p); _put_uleb(c_cnts, np_)
                    for _ in range(np_):
                        p = emit_vt(raw, p)
                    nr_, p = _uleb(raw, p); _put_uleb(c_cnts, nr_)
                    for _ in range(nr_):
                        p = emit_vt(raw, p)
                elif k == 0x5F:
                    nf, p = _uleb(raw, p)
                    flds = []
                    for _ in range(nf):
                        f0 = p
                        if raw[p] in (0x78, 0x77):
                            p += 1
                        else:
                            p = _skip_reftype(raw, p)
                        p += 1
                        flds.append(raw[f0:p])
                    struct_fields[tidx] = flds
                    if sub_b == 0x50 and len(supers) == 1 and supers[0] in struct_fields:
                        sf = struct_fields[supers[0]]
                        if len(flds) >= len(sf) and flds[:len(sf)] == sf:
                            c_meta.append(0x11)
                            _put_uleb(c_super, supers[0])
                            rem = flds[len(sf):]
                            _put_uleb(c_cnts, len(rem))
                            for fl in rem:
                                fp = emit_vt(fl, 0); c_muts.append(fl[fp])
                            tidx += 1
                            continue
                    c_meta.append(0x10 | (2 if sub_b == 0x50 else (4 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv in supers:
                            _put_uleb(c_super, sv)
                    _put_uleb(c_cnts, len(flds))
                    for fl in flds:
                        fp = emit_vt(fl, 0); c_muts.append(fl[fp])
                elif k == 0x5E:
                    c_meta.append(0x20 | (1 if sub_b == 0x50 else (2 if sub_b == 0x4F else 0)))
                    if sub_b:
                        _put_uleb(c_cnts, len(supers))
                        for sv in supers:
                            _put_uleb(c_super, sv)
                    p = emit_vt(raw, p)
                    c_muts.append(raw[p]); p += 1
                else:
                    raise ValueError(f"unknown type kind {k}")
                tidx += 1
        if p != n or tidx < 32:
            raise ValueError("fallback")
        hdr = struct.pack("<B7I", 1, ngrp, len(c_meta), len(c_super), len(c_cnts), len(c_vtags), len(c_htypes), len(c_muts))
        packed = hdr + bytes(c_meta) + bytes(c_super) + bytes(c_cnts) + bytes(c_vtags) + bytes(c_htypes) + bytes(c_muts)
        if _decode_type_sec(packed) == raw:
            return packed
    except Exception:
        pass
    return b"\x00" + raw


def _decode_type_sec(buf):
    if buf[0] == 0:
        return buf[1:]
    _, ngrp, l_m, l_s, l_c, l_v, l_h, l_u = struct.unpack_from("<B7I", buf, 0)
    o = 29
    c_meta = buf[o:o + l_m]; o += l_m
    c_super = buf[o:o + l_s]; o += l_s
    c_cnts = buf[o:o + l_c]; o += l_c
    c_vtags = buf[o:o + l_v]; o += l_v
    c_htypes = buf[o:o + l_h]; o += l_h
    c_muts = buf[o:o + l_u]; o += l_u
    if o != len(buf):
        raise ValueError("WSC03 type section length mismatch")
    pm = ps = pc = pv = ph = pu = 0
    out = bytearray(); _put_uleb(out, ngrp)
    sf_span = {}
    tidx = 0

    def read_vt():
        nonlocal pv, ph
        b = c_vtags[pv]; pv += 1
        out.append(b)
        if b in (0x63, 0x64):
            z, ph = _uleb(c_htypes, ph)
            out.extend(_encode_sleb(_zz_dec(z)))

    for _ in range(ngrp):
        gm = c_meta[pm]; pm += 1
        if gm == 0x4E:
            cnt, pc = _uleb(c_cnts, pc)
            out.append(0x4E); _put_uleb(out, cnt)
        else:
            cnt = 1
        for _ in range(cnt):
            tm = c_meta[pm]; pm += 1
            if tm == 0x11:
                sv, ps = _uleb(c_super, ps)
                n_extra, pc = _uleb(c_cnts, pc)
                s_nf, s_b0, s_b1 = sf_span[sv]
                out.append(0x50); out.append(1); _put_uleb(out, sv)
                out.append(0x5F); _put_uleb(out, s_nf + n_extra)
                f0 = len(out)
                out += out[s_b0:s_b1]
                for _ in range(n_extra):
                    read_vt(); out.append(c_muts[pu]); pu += 1
                sf_span[tidx] = (s_nf + n_extra, f0, len(out))
            elif (tm & 0xF0) == 0x60:
                sb = tm & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns):
                        sv, ps = _uleb(c_super, ps); _put_uleb(out, sv)
                out.append(0x60)
                np_, pc = _uleb(c_cnts, pc); _put_uleb(out, np_)
                for _ in range(np_):
                    read_vt()
                nr_, pc = _uleb(c_cnts, pc); _put_uleb(out, nr_)
                for _ in range(nr_):
                    read_vt()
            elif (tm & 0xF0) == 0x10:
                sb = (tm >> 1) & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns):
                        sv, ps = _uleb(c_super, ps); _put_uleb(out, sv)
                nf, pc = _uleb(c_cnts, pc)
                out.append(0x5F); _put_uleb(out, nf)
                f0 = len(out)
                for _ in range(nf):
                    read_vt(); out.append(c_muts[pu]); pu += 1
                sf_span[tidx] = (nf, f0, len(out))
            elif (tm & 0xF0) == 0x20:
                sb = tm & 3
                if sb:
                    out.append(0x50 if sb == 1 else 0x4F)
                    ns, pc = _uleb(c_cnts, pc); _put_uleb(out, ns)
                    for _ in range(ns):
                        sv, ps = _uleb(c_super, ps); _put_uleb(out, sv)
                out.append(0x5E)
                read_vt(); out.append(c_muts[pu]); pu += 1
            else:
                raise ValueError(f"WSC03 invalid type meta {tm}")
            tidx += 1
    if pm != l_m or ps != l_s or pc != l_c or pv != l_v or ph != l_h or pu != l_u:
        raise ValueError("WSC03 type stream cursor mismatch")
    return bytes(out)


def _encode_func_sec(raw):
    try:
        p = 0; nf, p = _uleb(raw, p)
        ftypes = []
        for _ in range(nf):
            v, p = _uleb(raw, p); ftypes.append(v)
        if p != len(raw) or nf < 64:
            return b"\x00" + raw
        runs_v = bytearray(); runs_c = bytearray(); nruns = 0
        i = 0
        while i < nf:
            v = ftypes[i]; j = i + 1
            while j < nf and ftypes[j] == v:
                j += 1
            _put_uleb(runs_v, v); _put_uleb(runs_c, j - i); nruns += 1
            i = j
        if nruns * 4 < nf:
            res = struct.pack("<BIII", 2, nf, nruns, len(runs_v)) + bytes(runs_v) + bytes(runs_c)
            if _decode_func_sec(res) == raw:
                return res
        top = [v for v, _ in collections.Counter(ftypes).most_common(255)]
        tmap = {v: k for k, v in enumerate(top)}
        db = bytearray()
        for v in top:
            _put_uleb(db, v)
        ts = bytearray(); es = bytearray()
        for v in ftypes:
            c = tmap.get(v)
            if c is not None:
                ts.append(c)
            else:
                ts.append(255); _put_uleb(es, v)
        res = struct.pack("<BBII", 1, len(top), nf, len(db)) + bytes(db) + bytes(ts) + bytes(es)
        if _decode_func_sec(res) == raw:
            return res
    except Exception:
        pass
    return b"\x00" + raw


def _decode_func_sec(buf):
    mode = buf[0]
    if mode == 0:
        return buf[1:]
    if mode == 2:
        _, nf, nruns, lv = struct.unpack_from("<BIII", buf, 0)
        pv = 13; pc = 13 + lv
        out = bytearray(); _put_uleb(out, nf)
        for _ in range(nruns):
            v, pv = _uleb(buf, pv); cnt, pc = _uleb(buf, pc)
            out += _encode_uleb(v) * cnt
        if pv != 13 + lv or pc != len(buf):
            raise ValueError("WSC03 func RLE cursor mismatch")
        return bytes(out)
    if mode == 1:
        _, ntop, nf, ld = struct.unpack_from("<BBII", buf, 0)
        dp = 10; top = []
        for _ in range(ntop):
            v, dp = _uleb(buf, dp); top.append(_encode_uleb(v))
        tp = 10 + ld; ep = tp + nf
        out = bytearray(); _put_uleb(out, nf)
        for i in range(nf):
            t = buf[tp + i]
            if t < 255:
                out += top[t]
            else:
                v, ep = _uleb(buf, ep); _put_uleb(out, v)
        if dp != 10 + ld or ep != len(buf):
            raise ValueError("WSC03 func top255 cursor mismatch")
        return bytes(out)
    raise ValueError(f"WSC03 invalid func mode {mode}")


def _encode_global_sec(raw):
    try:
        p = 0; ng, p = _uleb(raw, p)
        if ng < 64:
            return b"\x00" + raw, []
        tags = bytearray(); t_vals = []; f_vals = []; other = bytearray()
        tkeys = []
        for _ in range(ng):
            g0 = p; vt0 = p; vt_b = raw[p]
            if vt_b in (0x63, 0x64):
                ht, p = _sleb(raw, p + 1)
            else:
                ht = None; p += 1
            mut = raw[p]; p += 1
            i0 = p
            while True:
                op = raw[p]; p += 1
                if op == 0x0B:
                    break
                elif op in (0x41, 0x42, 0x23, 0xD0, 0xD2):
                    p = _skip_leb(raw, p)
                elif op == 0x43:
                    p += 4
                elif op == 0x44:
                    p += 8
                elif op == 0xFB:
                    sub, p = _uleb(raw, p); p = _skip_fb_imms(raw, p, sub)
                    if p < 0:
                        raise ValueError("unknown fb")
                else:
                    raise ValueError("unsupported global init")
            init = raw[i0:p]
            tkeys.append((vt_b, ht, mut))
            if vt_b == 0x64 and mut == 0 and len(init) >= 4 and init[0] == 0xFB and init[1] == 0x01 and init[-1] == 0x0B:
                t2, ip = _uleb(init, 2)
                if ip == len(init) - 1 and t2 == ht and _encode_uleb(t2) == init[2:ip] and _encode_sleb(ht) == raw[vt0 + 1:i0 - 1]:
                    tags.append(0); t_vals.append(ht); continue
            if vt_b == 0x63 and mut == 1 and len(init) >= 3 and init[0] == 0xD0 and init[-1] == 0x0B:
                t2, ip = _sleb(init, 1)
                if ip == len(init) - 1 and t2 == ht and _encode_sleb(ht) == init[1:ip] and _encode_sleb(ht) == raw[vt0 + 1:i0 - 1]:
                    tags.append(1); t_vals.append(ht); continue
            if vt_b == 0x64 and ht == 0 and mut == 0 and len(init) >= 3 and init[0] == 0xD2 and init[-1] == 0x0B:
                fi, ip = _uleb(init, 1)
                if ip == len(init) - 1 and _encode_uleb(fi) == init[1:ip]:
                    tags.append(2); f_vals.append(fi); continue
            tags.append(3); other += raw[g0:p]
        if p != len(raw):
            raise ValueError("len mismatch")

        # Auto-detect contiguous type buckets (>=1500) on untouched WASM, else pure first-use [64]
        frontiers = []
        i = 0; last_big_end = 0
        while i < ng:
            j = i + 1
            while j < ng and tkeys[j] == tkeys[i]:
                j += 1
            if j - i >= 1500:
                frontiers.append(i); last_big_end = j
            i = j
        if last_big_end > 0 and last_big_end < ng and len(frontiers) < 6:
            frontiers.append(last_big_end)
        if not frontiers:
            frontiers = [64] if ng > 64 else [0]
        frontiers = frontiers[:6]

        t_raw = bytearray()
        for v in t_vals:
            _put_uleb(t_raw, _zz_enc(v))
        f_raw = bytearray()
        for v in f_vals:
            _put_uleb(f_raw, v)
        res = struct.pack("<B5I", 1, ng, len(tags), len(t_raw), len(f_raw), len(other)) + bytes(tags) + bytes(t_raw) + bytes(f_raw) + bytes(other)
        if _decode_global_sec(res) == raw:
            return res, frontiers
    except Exception:
        pass
    return b"\x00" + raw, []


def _decode_global_sec(buf):
    if buf[0] == 0:
        return buf[1:]
    _, ng, lt, ltv, lfv, lo = struct.unpack_from("<B5I", buf, 0)
    o = 21
    tags = buf[o:o + lt]; o += lt
    t_b = buf[o:o + ltv]; o += ltv
    f_b = buf[o:o + lfv]; o += lfv
    oth = buf[o:o + lo]; o += lo
    if o != len(buf) or lt != ng:
        raise ValueError("WSC03 global section length mismatch")
    pt = pf = po = 0
    out = bytearray(); _put_uleb(out, ng)
    for i in range(ng):
        tg = tags[i]
        if tg == 0:
            z, pt = _uleb(t_b, pt); ht = _zz_dec(z)
            out.append(0x64); out += _encode_sleb(ht); out += b"\x00\xFB\x01"; _put_uleb(out, ht); out.append(0x0B)
        elif tg == 1:
            z, pt = _uleb(t_b, pt); ht = _zz_dec(z)
            sb = _encode_sleb(ht)
            out.append(0x63); out += sb; out += b"\x01\xD0"; out += sb; out.append(0x0B)
        elif tg == 2:
            fi, pf = _uleb(f_b, pf)
            out += b"\x64\x00\x00\xD2"; _put_uleb(out, fi); out.append(0x0B)
        elif tg == 3:
            g0 = po
            po = _skip_reftype(oth, po) + 1
            while True:
                op = oth[po]; po += 1
                if op == 0x0B:
                    break
                elif op in (0x41, 0x42, 0x23, 0xD0, 0xD2):
                    po = _skip_leb(oth, po)
                elif op == 0x43:
                    po += 4
                elif op == 0x44:
                    po += 8
                elif op == 0xFB:
                    sub, po = _uleb(oth, po); po = _skip_fb_imms(oth, po, sub)
                else:
                    raise ValueError(f"WSC03 bad global init op {op}")
            out += oth[g0:po]
        else:
            raise ValueError(f"WSC03 bad global tag {tg}")
    if pt != ltv or pf != lfv or po != lo:
        raise ValueError("WSC03 global cursor mismatch")
    return bytes(out)


def _encode_elem_sec(raw):
    try:
        p = 0; ne, p = _uleb(raw, p)
        if ne != 1:
            return b"\x00" + raw
        fl, p = _uleb(raw, p)
        if fl != 3 or raw[p] != 0:
            return b"\x00" + raw
        p += 1; cnt, p = _uleb(raw, p)
        if cnt == 0:
            return b"\x00" + raw
        idxs = []; prev = -1
        for _ in range(cnt):
            v, p = _uleb(raw, p)
            if v <= prev:
                return b"\x00" + raw
            idxs.append(v); prev = v
        if p != len(raw):
            return b"\x00" + raw
        max_v = idxs[-1]
        if max_v // 8 + 1 < len(raw):
            bs = bytearray(max_v // 8 + 1)
            for v in idxs:
                bs[v >> 3] |= (1 << (v & 7))
            res = struct.pack("<BI", 1, cnt) + bytes(bs)
            if _decode_elem_sec(res) == raw:
                return res
    except Exception:
        pass
    return b"\x00" + raw


def _decode_elem_sec(buf):
    if buf[0] == 0:
        return buf[1:]
    _, cnt = struct.unpack_from("<BI", buf, 0)
    bs = buf[5:]
    out = bytearray(b"\x01\x03\x00"); _put_uleb(out, cnt)
    got = 0
    for bi, byte in enumerate(bs):
        if byte == 0:
            continue
        base = bi << 3
        for bit in range(8):
            if byte & (1 << bit):
                _put_uleb(out, base + bit); got += 1
    if got != cnt:
        raise ValueError("WSC03 elem bitset count mismatch")
    return bytes(out)


def _encode_data_sec(raw):
    try:
        p = 0; nseg, p = _uleb(raw, p)
        if nseg != 1:
            return b"\x00" + raw
        mode, p = _uleb(raw, p)
        if mode != 0:
            return b"\x00" + raw
        e0 = p
        while raw[p] != 0x0B:
            p += 1
        p += 1
        init_expr = raw[e0:p]
        sz, p = _uleb(raw, p)
        if p + sz != len(raw) or sz < 1024:
            return b"\x00" + raw
        seg = raw[p:p + sz]
        pos = 0; nstr = 0; out_s = bytearray()
        while pos < sz:
            l0 = pos
            ln, np = _uleb(seg, pos)
            if _encode_uleb(ln) != seg[l0:np] or np + ln > sz:
                return b"\x00" + raw
            s = seg[np:np + ln]
            if b"\x00" in s:
                return b"\x00" + raw
            out_s += s; out_s.append(0)
            pos = np + ln; nstr += 1
        if pos != sz or nstr < 64:
            return b"\x00" + raw
        res = struct.pack("<BHI", 1, len(init_expr), nstr) + init_expr + bytes(out_s)
        if _decode_data_sec(res) == raw:
            return res
    except Exception:
        pass
    return b"\x00" + raw


def _decode_data_sec(buf):
    if buf[0] == 0:
        return buf[1:]
    _, ilen, nstr = struct.unpack_from("<BHI", buf, 0)
    init_expr = buf[7:7 + ilen]
    sbuf = buf[7 + ilen:]
    seg = bytearray()
    p = 0; n = len(sbuf)
    for _ in range(nstr):
        end = sbuf.index(0, p)
        _put_uleb(seg, end - p)
        seg += sbuf[p:end]
        p = end + 1
    if p != n:
        raise ValueError("WSC03 data trailing bytes")
    return bytes(bytearray(b"\x01\x00") + init_expr + _encode_uleb(len(seg)) + seg)


def _encode_loc_col(loc_buf, nfuncs):
    try:
        p = 0; sigs = []
        for _ in range(nfuncs):
            s0 = p; nd, p = _uleb(loc_buf, p)
            for _ in range(nd):
                _, p = _uleb(loc_buf, p); p = _skip_reftype(loc_buf, p)
            sigs.append(loc_buf[s0:p])
        if p != len(loc_buf) or nfuncs < 256:
            return b"\x00" + loc_buf
        top = [s for s, _ in collections.Counter(sigs).most_common(255)]
        smap = {s: i for i, s in enumerate(top)}
        sd = bytearray()
        for s in top:
            _put_uleb(sd, len(s)); sd += s
        st = bytearray()
        e_nd = bytearray(); e_cn = bytearray(); e_vt = bytearray(); e_ht_vals = []
        for s in sigs:
            c = smap.get(s)
            if c is not None:
                st.append(c); continue
            st.append(255)
            q = 0; nd, q = _uleb(s, q); _put_uleb(e_nd, nd)
            for _ in range(nd):
                cn, q = _uleb(s, q); _put_uleb(e_cn, cn)
                b = s[q]; e_vt.append(b)
                if b in (0x63, 0x64):
                    hv, q = _sleb(s, q + 1); e_ht_vals.append(hv)
                else:
                    q += 1
        top_ht = [v for v, _ in collections.Counter(e_ht_vals).most_common(255)]
        ht_m = {v: i for i, v in enumerate(top_ht)}
        ht_d = bytearray()
        for v in top_ht:
            _put_uleb(ht_d, _zz_enc(v))
        ht_t = bytearray(); ht_e = bytearray()
        for v in e_ht_vals:
            c = ht_m.get(v)
            if c is not None:
                ht_t.append(c)
            else:
                ht_t.append(255); _put_uleb(ht_e, _zz_enc(v))
        hdr = struct.pack("<BBB9I", 1, len(top), len(top_ht), nfuncs,
                          len(sd), len(st), len(e_nd), len(e_cn), len(e_vt),
                          len(ht_d), len(ht_t), len(ht_e))
        packed = hdr + bytes(sd) + bytes(st) + bytes(e_nd) + bytes(e_cn) + bytes(e_vt) + bytes(ht_d) + bytes(ht_t) + bytes(ht_e)
        if _decode_loc_col(packed) == loc_buf:
            return packed
    except Exception:
        pass
    return b"\x00" + loc_buf


def _decode_loc_col(buf):
    if buf[0] == 0:
        return buf[1:]
    _, ntop, nht, nfuncs, l_sd, l_st, l_nd, l_cn, l_vt, l_hd, l_ht, l_he = struct.unpack_from("<BBB9I", buf, 0)
    o = 39
    sd = buf[o:o + l_sd]; o += l_sd
    st = buf[o:o + l_st]; o += l_st
    e_nd = buf[o:o + l_nd]; o += l_nd
    e_cn = buf[o:o + l_cn]; o += l_cn
    e_vt = buf[o:o + l_vt]; o += l_vt
    ht_d = buf[o:o + l_hd]; o += l_hd
    ht_t = buf[o:o + l_ht]; o += l_ht
    ht_e = buf[o:o + l_he]; o += l_he
    if o != len(buf) or l_st != nfuncs:
        raise ValueError("WSC03 loc_col length mismatch")
    top = []; p = 0
    for _ in range(ntop):
        ln, p = _uleb(sd, p); top.append(sd[p:p + ln]); p += ln
    ht_top = []; p = 0
    for _ in range(nht):
        z, p = _uleb(ht_d, p); ht_top.append(_encode_sleb(_zz_dec(z)))
    pnd = pcn = pvt = pht = phe = 0
    out = bytearray()
    for i in range(nfuncs):
        t = st[i]
        if t < 255:
            out += top[t]; continue
        nd, pnd = _uleb(e_nd, pnd); _put_uleb(out, nd)
        for _ in range(nd):
            cn, pcn = _uleb(e_cn, pcn); _put_uleb(out, cn)
            b = e_vt[pvt]; pvt += 1; out.append(b)
            if b in (0x63, 0x64):
                ht = ht_t[pht]; pht += 1
                if ht < 255:
                    out += ht_top[ht]
                else:
                    z, phe = _uleb(ht_e, phe); out += _encode_sleb(_zz_dec(z))
    if pnd != l_nd or pcn != l_cn or pvt != l_vt or pht != l_ht or phe != l_he:
        raise ValueError("WSC03 loc_col cursor mismatch")
    return bytes(out)


# =============================================================================
# PART 4: WSC03 PACK / UNPACK (100% BIT-EXACT ON WASM-GC & WASM-MVP)
# =============================================================================

def pack_wsc03_parts(wasm_bytes, enable_sset_t=True, enable_t128=True):
    """Pack any WASM-GC or WASM-MVP binary into WSC03. Returns (flat_bytes, parts_list)
    after verifying 100% bit-exact roundtrip, or (None, None) on unsupported input."""
    if len(wasm_bytes) < 16 or wasm_bytes[:4] != b"\x00asm":
        return None, None
    try:
        sec_list = []
        code_idx = -1
        for sid, start, slen in _sections_of(wasm_bytes):
            payload = wasm_bytes[start:start + slen]
            if sid == 10:
                code_idx = len(sec_list)
            sec_list.append((sid, payload))
        if code_idx < 0:
            return None, None

        global_frontiers = []
        enc_secs = []
        for sid, payload in sec_list:
            if sid == 10:
                enc_secs.append((10, None))
            elif sid == 1:
                enc_secs.append((1, _encode_type_sec(payload)))
            elif sid == 3:
                enc_secs.append((3, _encode_func_sec(payload)))
            elif sid == 6:
                gp, global_frontiers = _encode_global_sec(payload)
                enc_secs.append((6, gp))
            elif sid == 9:
                enc_secs.append((9, _encode_elem_sec(payload)))
            elif sid == 11:
                enc_secs.append((11, _encode_data_sec(payload)))
            else:
                enc_secs.append((sid, payload))

        code = sec_list[code_idx][1]
        nfuncs, p0 = _uleb(code, 0)

        # Auto-detect whether module has struct.set or hot GC types >= 128
        swap_pairs = []
        swap_map = {}
        has_sset = False
        if enable_t128 or enable_sset_t:
            tfreq = collections.Counter()
            p = p0
            for _ in range(nfuncs):
                bsz, p = _uleb(code, p); bend = p + bsz
                nd, p = _uleb(code, p)
                for _ in range(nd):
                    _, p = _uleb(code, p); p = _skip_reftype(code, p)
                while p < bend:
                    op = code[p]; p += 1
                    if op in (0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                        pass
                    elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                        if code[p] in (0x63, 0x64):
                            hv, p = _sleb(code, p + 1)
                            if hv >= 0:
                                tfreq[hv] += 1
                        else:
                            p = _skip_blocktype(code, p)
                        if op == 0x1F:
                            nc, p = _uleb(code, p)
                            for _ in range(nc):
                                ck = code[p]; p += 1
                                if ck in (0, 1):
                                    p = _skip_leb(code, p)
                                p = _skip_leb(code, p)
                    elif op in (0x14, 0x15):
                        v, p = _uleb(code, p); tfreq[v] += 1
                    elif op in (0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x18, 0x20, 0x21, 0x22,
                                0x23, 0x24, 0x25, 0x26, 0x3F, 0x40, 0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
                        p = _skip_leb(code, p)
                    elif op == 0x0E:
                        nt, p = _uleb(code, p)
                        for _ in range(nt + 1):
                            p = _skip_leb(code, p)
                    elif op in (0x11, 0x13):
                        p = _skip_leb(code, _skip_leb(code, p))
                    elif op == 0x1C:
                        nt, p = _uleb(code, p)
                        for _ in range(nt):
                            p = _skip_reftype(code, p)
                    elif 0x28 <= op <= 0x3E:
                        al, p = _uleb(code, p)
                        if al & 0x40:
                            p = _skip_leb(code, p)
                        p = _skip_leb(code, p)
                    elif op == 0x43:
                        p += 4
                    elif op == 0x44:
                        p += 8
                    elif op == 0xFB:
                        sub, p = _uleb(code, p)
                        if sub == 5:
                            has_sset = True
                        if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16):
                            v, p = _uleb(code, p); tfreq[v] += 1
                        elif sub in (20, 21, 22, 23):
                            v, p = _sleb(code, p)
                            if v >= 0:
                                tfreq[v] += 1
                        elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                            v, p = _uleb(code, p)
                            if not (enable_sset_t and sub == 5):
                                tfreq[v] += 1
                            p = _skip_leb(code, p)
                        elif sub in (24, 25):
                            p = _skip_leb(code, p + 1)
                            v1, p = _sleb(code, p); v2, p = _sleb(code, p)
                            if v1 >= 0:
                                tfreq[v1] += 1
                            if v2 >= 0:
                                tfreq[v2] += 1
                        elif sub in (15, 26, 27, 28, 29, 30, 31):
                            pass
                        else:
                            return None, None
                    elif op == 0xFC:
                        sub, p = _uleb(code, p)
                        if sub <= 7:
                            pass
                        elif sub in (8, 10, 12, 14):
                            p = _skip_leb(code, _skip_leb(code, p))
                        elif sub in (9, 11, 13, 15, 16, 17):
                            p = _skip_leb(code, p)
                        else:
                            return None, None
                    elif op == 0xFD:
                        sub, p = _uleb(code, p); p = _skip_simd_imms(code, p, sub)
                    else:
                        return None, None
            if enable_t128 and tfreq:
                top128 = [t for t, c in tfreq.most_common(128) if c >= 100]
                t_gt = [t for t in top128 if t >= 128]
                disp = [x for x in range(128) if x not in set(top128)]
                for a, b in zip(disp, t_gt):
                    swap_pairs.append((a, b))
                    swap_map[a] = b; swap_map[b] = a

        use_sset_t = bool(enable_sset_t and has_sset)

        loc_col = bytearray()
        ops = bytearray()
        loc_all = bytearray()
        g_vals = []
        rfn_vals = []
        i32_vals = []
        i64_raw = bytearray()
        f32_raw = bytearray()
        f64_raw = bytearray()
        sset_t_vals = []
        orig_ops_len = 0

        def map_t_uleb(buf, pos):
            v, np = _uleb(buf, pos)
            if _encode_uleb(v) != buf[pos:np]:
                raise ValueError("non-canon uleb")
            _put_uleb(ops, swap_map.get(v, v))
            return np

        def map_t_sleb(buf, pos):
            v, np = _sleb(buf, pos)
            if _encode_sleb(v) != buf[pos:np]:
                raise ValueError("non-canon sleb")
            mv = swap_map.get(v, v) if v >= 0 else v
            ops.extend(_encode_sleb(mv))
            return np

        p = p0
        for _ in range(nfuncs):
            bsz, p = _uleb(code, p); bend = p + bsz
            l0 = p; nd, p = _uleb(code, p)
            for _ in range(nd):
                _, p = _uleb(code, p); p = _skip_reftype(code, p)
            loc_col += code[l0:p]
            orig_ops_len += (bend - p)
            depth = 1
            while p < bend:
                op = code[p]; p += 1
                if op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                    ops.append(op)
                elif op == 0x0B:
                    ops.append(0x0B); depth -= 1
                    if depth == 0:
                        break
                elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                    depth += 1
                    bt0 = p; p = _skip_blocktype(code, p); bt = code[bt0:p]
                    extra = b""
                    if op == 0x1F:
                        e0 = p; nc, p = _uleb(code, p)
                        for _ in range(nc):
                            ck = code[p]; p += 1
                            if ck in (0, 1):
                                p = _skip_leb(code, p)
                            p = _skip_leb(code, p)
                        extra = code[e0:p]
                    if op == 0x02 and bt == b"\x40":
                        ops.append(_OP_BLK_V)
                    elif op == 0x03 and bt == b"\x40":
                        ops.append(_OP_LOOP_V)
                    elif op == 0x04 and bt == b"\x40":
                        ops.append(_OP_IF_V)
                    elif op == 0x02 and bt == b"\x7F":
                        ops.append(_OP_BLK_I32)
                    elif op == 0x04 and bt == b"\x7F":
                        ops.append(_OP_IF_I32)
                    elif swap_map and len(bt) >= 2 and bt[0] in (0x63, 0x64):
                        ops.append(op); ops.append(bt[0]); map_t_sleb(bt, 1); ops += extra
                    else:
                        ops.append(op); ops += bt + extra
                elif op == 0x09:
                    i0 = p; p = _skip_leb(code, p); ops.append(0x09); ops += code[i0:p]
                    depth -= 1
                    if depth == 0:
                        break
                elif op == 0x08:
                    i0 = p; v, p = _uleb(code, p)
                    if v == 0 and (p - i0) == 1:
                        ops.append(_OP_THROW0)
                    else:
                        ops.append(0x08); ops += code[i0:p]
                elif op == 0xD6:
                    i0 = p; v, p = _uleb(code, p)
                    if v == 0 and (p - i0) == 1:
                        ops.append(_OP_BRNN0)
                    else:
                        ops.append(0xD6); ops += code[i0:p]
                elif op == 0xD0:
                    i0 = p; v, p = _sleb(code, p)
                    if (p - i0) == 1 and v == -15:
                        ops.append(_OP_RN15)
                    elif (p - i0) == 1 and v == -13:
                        ops.append(_OP_RN13)
                    elif (p - i0) == 1 and v == -14:
                        ops.append(_OP_RN14)
                    else:
                        ops.append(0xD0); ops += code[i0:p]
                elif op == 0x0C:
                    i0 = p; v, p = _uleb(code, p)
                    if v == 0 and (p - i0) == 1:
                        ops.append(_OP_BR0)
                    else:
                        ops.append(0x0C); ops += code[i0:p]
                elif op == 0x0D:
                    i0 = p; v, p = _uleb(code, p)
                    if v == 0 and (p - i0) == 1:
                        ops.append(_OP_BRIF0)
                    elif v == 1 and (p - i0) == 1:
                        ops.append(_OP_BRIF1)
                    else:
                        ops.append(0x0D); ops += code[i0:p]
                elif op in (0x20, 0x21, 0x22):
                    i0 = p; v, p = _uleb(code, p)
                    if op == 0x20 and v == 0 and (p - i0) == 1:
                        ops.append(_OP_LGET0)
                    else:
                        ops.append(op); loc_all += code[i0:p]
                elif op in (0x23, 0x24):
                    i0 = p; v, p = _uleb(code, p)
                    if _encode_uleb(v) != code[i0:p]:
                        return None, None
                    ops.append(op); g_vals.append(v)
                elif op == 0xD2:
                    i0 = p; v, p = _uleb(code, p)
                    if _encode_uleb(v) != code[i0:p]:
                        return None, None
                    ops.append(0xD2); rfn_vals.append(v)
                elif op == 0x41:
                    i0 = p; v, p = _sleb(code, p)
                    if _encode_sleb(v) != code[i0:p]:
                        return None, None
                    ops.append(0x41); i32_vals.append(v)
                elif op == 0x42:
                    i0 = p; p = _skip_leb(code, p); ops.append(0x42); i64_raw += code[i0:p]
                elif op == 0x43:
                    ops.append(0x43); f32_raw += code[p:p + 4]; p += 4
                elif op == 0x44:
                    ops.append(0x44); f64_raw += code[p:p + 8]; p += 8
                elif op in (0x14, 0x15):
                    ops.append(op)
                    if swap_map:
                        p = map_t_uleb(code, p)
                    else:
                        i0 = p; p = _skip_leb(code, p); ops += code[i0:p]
                elif op in (0x07, 0x10, 0x12, 0x18, 0x25, 0x26, 0x3F, 0x40, 0xD5):
                    i0 = p; p = _skip_leb(code, p); ops.append(op); ops += code[i0:p]
                elif op == 0x0E:
                    i0 = p; nt, p = _uleb(code, p)
                    for _ in range(nt + 1):
                        p = _skip_leb(code, p)
                    ops.append(0x0E); ops += code[i0:p]
                elif op in (0x11, 0x13):
                    i0 = p; p = _skip_leb(code, _skip_leb(code, p)); ops.append(op); ops += code[i0:p]
                elif op == 0x1C:
                    i0 = p; nt, p = _uleb(code, p)
                    for _ in range(nt):
                        p = _skip_reftype(code, p)
                    ops.append(0x1C); ops += code[i0:p]
                elif 0x28 <= op <= 0x3E:
                    i0 = p; al, p = _uleb(code, p)
                    if al & 0x40:
                        p = _skip_leb(code, p)
                    p = _skip_leb(code, p)
                    ops.append(op); ops += code[i0:p]
                elif op == 0xFB:
                    s0 = p; sub, p = _uleb(code, p)
                    i0 = p; pe = _skip_fb_imms(code, p, sub)
                    if pe < 0:
                        return None, None
                    if sub <= 30 and (p - s0) == 1:
                        ops.append(_FB_TO_OP[sub])
                    else:
                        ops.append(0xFB); ops += code[s0:p]
                    if use_sset_t and sub == 5 and (p - s0) == 1:
                        tv, tp = _uleb(code, i0)
                        if _encode_uleb(tv) != code[i0:tp]:
                            return None, None
                        sset_t_vals.append(tv)
                        ops += code[tp:pe]
                    elif swap_map and sub <= 30 and (p - s0) == 1:
                        if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16):
                            map_t_uleb(code, i0)
                        elif sub in (20, 21, 22, 23):
                            map_t_sleb(code, i0)
                        elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                            tp = map_t_uleb(code, i0); ops += code[tp:pe]
                        elif sub in (24, 25):
                            dp = _skip_leb(code, i0 + 1)
                            ops += code[i0:dp]
                            p1 = map_t_sleb(code, dp); map_t_sleb(code, p1)
                        else:
                            ops += code[i0:pe]
                    else:
                        ops += code[i0:pe]
                    p = pe
                elif op == 0xFC:
                    i0 = p; sub, p = _uleb(code, p)
                    if sub <= 7:
                        pass
                    elif sub in (8, 10, 12, 14):
                        p = _skip_leb(code, _skip_leb(code, p))
                    elif sub in (9, 11, 13, 15, 16, 17):
                        p = _skip_leb(code, p)
                    else:
                        return None, None
                    ops.append(0xFC); ops += code[i0:p]
                elif op == 0xFD:
                    i0 = p; sub, p = _uleb(code, p)
                    p = _skip_simd_imms(code, p, sub)
                    ops.append(0xFD); ops += code[i0:p]
                else:
                    return None, None
            if depth != 0 or p != bend:
                return None, None
        if p != len(code):
            return None, None

        loc_enc = _encode_loc_col(bytes(loc_col), nfuncs)
        g_hdr, g_tags, g_esc = _encode_int_stream(g_vals, signed=False, n_top=64, n_mtf=64, d_half=56, frontiers=global_frontiers)
        rfn_hdr, rfn_tags, rfn_esc = _encode_int_stream(rfn_vals, signed=False, n_top=128, n_mtf=64, d_half=30, frontiers=(128,) if len(rfn_vals) > 256 else ())
        i32_hdr, i32_tags, i32_esc = _encode_int_stream(i32_vals, signed=True, n_top=160, n_mtf=32, d_half=31, frontiers=())
        sset_hdr, sset_tags, sset_esc = _encode_int_stream(sset_t_vals, signed=False, n_top=64, n_mtf=64, d_half=60, frontiers=())
        f32_hdr, f32_tags, f32_esc = _encode_float_stream(bytes(f32_raw), 4, 255, 0)
        f64_hdr, f64_tags, f64_esc = _encode_float_stream(bytes(f64_raw), 8, 191, 64)

        swap_b = bytearray(struct.pack("<H", len(swap_pairs)))
        for a, b in swap_pairs:
            swap_b.append(a); _put_uleb(swap_b, b)

        wsc_flags = (1 if use_sset_t else 0)
        meta_secs = bytearray(struct.pack("<B", len(enc_secs)))
        noncode_blobs = []
        for sid, ep in enc_secs:
            if sid == 10:
                meta_secs += struct.pack("<BI", 10, 0)
            else:
                meta_secs += struct.pack("<BI", sid, len(ep))
                noncode_blobs.append(ep)

        sub_hdr_lens = struct.pack("<7I", len(swap_b), len(g_hdr), len(rfn_hdr), len(i32_hdr), len(sset_hdr), len(f32_hdr), len(f64_hdr))
        hdrs_blob = sub_hdr_lens + bytes(swap_b) + g_hdr + rfn_hdr + i32_hdr + sset_hdr + f32_hdr + f64_hdr

        chunks = [
            ("noncode", b"".join(noncode_blobs)),
            ("swap_and_hdrs", hdrs_blob),
            ("loc_col", loc_enc),
            ("ops", bytes(ops)),
            ("loc_all", bytes(loc_all)),
            ("g_tags", g_tags),
            ("g_esc", g_esc),
            ("rfn_tags", rfn_tags),
            ("rfn_esc", rfn_esc),
            ("i32_tags", i32_tags),
            ("i32_esc", i32_esc),
            ("i64_raw", bytes(i64_raw)),
            ("f32_tags", f32_tags),
            ("f32_esc", f32_esc),
            ("f64_tags", f64_tags),
            ("f64_esc", f64_esc),
            ("sset_tags", sset_tags),
            ("sset_esc", sset_esc),
        ]

        fixed_hdr = (WSC03_MAGIC
                     + struct.pack("<5I", wsc_flags, nfuncs, orig_ops_len, len(meta_secs), len(chunks))
                     + struct.pack(f"<{len(chunks)}I", *(len(c[1]) for c in chunks))
                     + bytes(meta_secs))

        parts = [("hdr", fixed_hdr)] + chunks
        flat = b"".join(b for _, b in parts)
        if unpack_wsc03(flat) != wasm_bytes:
            return None, None
        return flat, parts
    except Exception:
        return None, None


def pack_wsc03(wasm_bytes, enable_sset_t=True, enable_t128=True):
    """Pack any WASM-GC or WASM-MVP binary into verified bit-exact WSC03 bytes (or None)."""
    flat, _ = pack_wsc03_parts(wasm_bytes, enable_sset_t=enable_sset_t, enable_t128=enable_t128)
    return flat


def unpack_wsc03(packed):
    """Losslessly reconstruct exact original WebAssembly binary from WSC03 bytes."""
    if len(packed) < 28 or packed[:8] != WSC03_MAGIC:
        raise ValueError("invalid WSC03 header")
    wsc_flags, nfuncs, orig_ops_len, meta_len, nchunks = struct.unpack_from("<5I", packed, 8)
    if nchunks != 18:
        raise ValueError(f"unsupported WSC03 chunk count {nchunks}")
    enable_sset_t = bool(wsc_flags & 1)
    if 28 + 4 * nchunks + meta_len > len(packed):
        raise ValueError("truncated WSC03 header")
    clens = struct.unpack_from(f"<{nchunks}I", packed, 28)
    off = 28 + 4 * nchunks
    meta_secs = packed[off:off + meta_len]; off += meta_len
    chunks = []
    for cl in clens:
        if off + cl > len(packed):
            raise ValueError("truncated WSC03 chunk")
        chunks.append(packed[off:off + cl]); off += cl
    if off != len(packed):
        raise ValueError("trailing WSC03 bytes")

    (noncode_b, hdrs_b, loc_enc, ops_b, loc_all,
     g_tags, g_esc, rfn_tags, rfn_esc, i32_tags, i32_esc,
     i64_raw, f32_tags, f32_esc, f64_tags, f64_esc, sset_tags, sset_esc) = chunks

    l_sw, l_gh, l_rh, l_ih, l_sh, l_f3h, l_f6h = struct.unpack_from("<7I", hdrs_b, 0)
    ho = 28
    swap_b = hdrs_b[ho:ho + l_sw]; ho += l_sw
    g_hdr = hdrs_b[ho:ho + l_gh]; ho += l_gh
    rfn_hdr = hdrs_b[ho:ho + l_rh]; ho += l_rh
    i32_hdr = hdrs_b[ho:ho + l_ih]; ho += l_ih
    sset_hdr = hdrs_b[ho:ho + l_sh]; ho += l_sh
    f32_hdr = hdrs_b[ho:ho + l_f3h]; ho += l_f3h
    f64_hdr = hdrs_b[ho:ho + l_f6h]; ho += l_f6h
    if ho != len(hdrs_b):
        raise ValueError("WSC03 sub-header mismatch")

    nswap = struct.unpack_from("<H", swap_b, 0)[0]
    swap_map = {}
    sp = 2
    for _ in range(nswap):
        a = swap_b[sp]; sp += 1
        b, sp = _uleb(swap_b, sp)
        swap_map[a] = b; swap_map[b] = a

    loc_buf = _decode_loc_col(loc_enc)
    g_vals = _decode_int_stream(g_hdr, g_tags, g_esc)
    rfn_vals = _decode_int_stream(rfn_hdr, rfn_tags, rfn_esc)
    i32_vals = _decode_int_stream(i32_hdr, i32_tags, i32_esc)
    sset_vals = _decode_int_stream(sset_hdr, sset_tags, sset_esc)
    f32_buf = _decode_float_stream(f32_hdr, f32_tags, f32_esc)
    f64_buf = _decode_float_stream(f64_hdr, f64_tags, f64_esc)

    l_spans = []
    lp = 0
    for _ in range(nfuncs):
        ls = lp; nd, lp = _uleb(loc_buf, lp)
        for _ in range(nd):
            lp = _skip_leb(loc_buf, lp); lp = _skip_reftype(loc_buf, lp)
        l_spans.append((ls, lp))
    if lp != len(loc_buf):
        raise ValueError("WSC03 locals span mismatch")

    raw_ops = bytearray()
    o_spans = []
    p = 0; ops_len = len(ops_b)
    ploc = pg = prfn = pi32 = pi64 = pf32 = pf64 = psset = 0

    def unmap_t_uleb(buf, pos):
        v, np = _uleb(buf, pos)
        _put_uleb(raw_ops, swap_map.get(v, v))
        return np

    def unmap_t_sleb(buf, pos):
        v, np = _sleb(buf, pos)
        raw_ops.extend(_encode_sleb(swap_map.get(v, v) if v >= 0 else v))
        return np

    for _ in range(nfuncs):
        os_ = len(raw_ops); depth = 1
        while p < ops_len:
            op = ops_b[p]; p += 1
            if op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                raw_ops.append(op)
            elif op == 0x0B:
                raw_ops.append(0x0B); depth -= 1
                if depth == 0:
                    break
            elif op == _OP_BLK_V: raw_ops += b"\x02\x40"; depth += 1
            elif op == _OP_LOOP_V: raw_ops += b"\x03\x40"; depth += 1
            elif op == _OP_IF_V: raw_ops += b"\x04\x40"; depth += 1
            elif op == _OP_BLK_I32: raw_ops += b"\x02\x7F"; depth += 1
            elif op == _OP_IF_I32: raw_ops += b"\x04\x7F"; depth += 1
            elif op == _OP_RN15: raw_ops += b"\xD0\x71"
            elif op == _OP_RN13: raw_ops += b"\xD0\x73"
            elif op == _OP_RN14: raw_ops += b"\xD0\x72"
            elif op == _OP_THROW0: raw_ops += b"\x08\x00"
            elif op == _OP_BRNN0: raw_ops += b"\xD6\x00"
            elif op == _OP_BR0: raw_ops += b"\x0C\x00"
            elif op == _OP_BRIF0: raw_ops += b"\x0D\x00"
            elif op == _OP_BRIF1: raw_ops += b"\x0D\x01"
            elif op == _OP_LGET0: raw_ops += b"\x20\x00"
            elif op in (0x20, 0x21, 0x22):
                raw_ops.append(op)
                pe = _skip_leb(loc_all, ploc); raw_ops += loc_all[ploc:pe]; ploc = pe
            elif op in (0x23, 0x24):
                raw_ops.append(op); _put_uleb(raw_ops, g_vals[pg]); pg += 1
            elif op == 0xD2:
                raw_ops.append(0xD2); _put_uleb(raw_ops, rfn_vals[prfn]); prfn += 1
            elif op == 0x41:
                raw_ops.append(0x41); raw_ops += _encode_sleb(i32_vals[pi32]); pi32 += 1
            elif op == 0x42:
                raw_ops.append(0x42); pe = _skip_leb(i64_raw, pi64); raw_ops += i64_raw[pi64:pe]; pi64 = pe
            elif op == 0x43:
                raw_ops.append(0x43); raw_ops += f32_buf[pf32:pf32 + 4]; pf32 += 4
            elif op == 0x44:
                raw_ops.append(0x44); raw_ops += f64_buf[pf64:pf64 + 8]; pf64 += 8
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                depth += 1; raw_ops.append(op)
                if swap_map and ops_b[p] in (0x63, 0x64):
                    raw_ops.append(ops_b[p]); p = unmap_t_sleb(ops_b, p + 1)
                else:
                    pe = _skip_blocktype(ops_b, p); raw_ops += ops_b[p:pe]; p = pe
                if op == 0x1F:
                    e0 = p; nc, p = _uleb(ops_b, p)
                    for _ in range(nc):
                        ck = ops_b[p]; p += 1
                        if ck in (0, 1):
                            p = _skip_leb(ops_b, p)
                        p = _skip_leb(ops_b, p)
                    raw_ops += ops_b[e0:p]
            elif op == 0x09:
                pe = _skip_leb(ops_b, p); raw_ops.append(0x09); raw_ops += ops_b[p:pe]; p = pe
                depth -= 1
                if depth == 0:
                    break
            elif op in (0x14, 0x15):
                raw_ops.append(op)
                if swap_map:
                    p = unmap_t_uleb(ops_b, p)
                else:
                    pe = _skip_leb(ops_b, p); raw_ops += ops_b[p:pe]; p = pe
            elif op in (0x07, 0x08, 0x0C, 0x0D, 0x10, 0x12, 0x18, 0x25, 0x26, 0x3F, 0x40, 0xD0, 0xD5, 0xD6):
                pe = _skip_leb(ops_b, p); raw_ops.append(op); raw_ops += ops_b[p:pe]; p = pe
            elif op == 0x0E:
                i0 = p; nt, p = _uleb(ops_b, p)
                for _ in range(nt + 1):
                    p = _skip_leb(ops_b, p)
                raw_ops.append(0x0E); raw_ops += ops_b[i0:p]
            elif op in (0x11, 0x13):
                pe = _skip_leb(ops_b, _skip_leb(ops_b, p))
                raw_ops.append(op); raw_ops += ops_b[p:pe]; p = pe
            elif op == 0x1C:
                i0 = p; nt, p = _uleb(ops_b, p)
                for _ in range(nt):
                    p = _skip_reftype(ops_b, p)
                raw_ops.append(0x1C); raw_ops += ops_b[i0:p]
            elif 0x28 <= op <= 0x3E:
                i0 = p; al, p = _uleb(ops_b, p)
                if al & 0x40:
                    p = _skip_leb(ops_b, p)
                p = _skip_leb(ops_b, p)
                raw_ops.append(op); raw_ops += ops_b[i0:p]
            elif op in _OP_TO_FB:
                sub = _OP_TO_FB[op]
                raw_ops.append(0xFB); raw_ops.append(sub)
                if enable_sset_t and sub == 5:
                    _put_uleb(raw_ops, sset_vals[psset]); psset += 1
                    pe = _skip_leb(ops_b, p); raw_ops += ops_b[p:pe]; p = pe
                elif swap_map:
                    if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16):
                        p = unmap_t_uleb(ops_b, p)
                    elif sub in (20, 21, 22, 23):
                        p = unmap_t_sleb(ops_b, p)
                    elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                        p = unmap_t_uleb(ops_b, p)
                        pe = _skip_leb(ops_b, p); raw_ops += ops_b[p:pe]; p = pe
                    elif sub in (24, 25):
                        dp = _skip_leb(ops_b, p + 1); raw_ops += ops_b[p:dp]
                        p1 = unmap_t_sleb(ops_b, dp); p = unmap_t_sleb(ops_b, p1)
                    else:
                        pe = _skip_fb_imms(ops_b, p, sub); raw_ops += ops_b[p:pe]; p = pe
                else:
                    pe = _skip_fb_imms(ops_b, p, sub); raw_ops += ops_b[p:pe]; p = pe
            elif op == 0xFB:
                i0 = p; sub, p = _uleb(ops_b, p); pe = _skip_fb_imms(ops_b, p, sub)
                if pe < 0:
                    raise ValueError(f"WSC03 invalid 0xFB sub {sub}")
                raw_ops.append(0xFB); raw_ops += ops_b[i0:pe]; p = pe
            elif op == 0xFC:
                i0 = p; sub, p = _uleb(ops_b, p)
                if sub <= 7:
                    pass
                elif sub in (8, 10, 12, 14):
                    p = _skip_leb(ops_b, _skip_leb(ops_b, p))
                elif sub in (9, 11, 13, 15, 16, 17):
                    p = _skip_leb(ops_b, p)
                else:
                    raise ValueError(f"WSC03 invalid 0xFC sub {sub}")
                raw_ops.append(0xFC); raw_ops += ops_b[i0:p]
            elif op == 0xFD:
                i0 = p; sub, p = _uleb(ops_b, p); p = _skip_simd_imms(ops_b, p, sub)
                raw_ops.append(0xFD); raw_ops += ops_b[i0:p]
            else:
                raise ValueError(f"WSC03 invalid opcode {op:#x}")
        if depth != 0:
            raise ValueError("WSC03 unclosed function body")
        o_spans.append((os_, len(raw_ops)))

    if (len(raw_ops) != orig_ops_len or p != ops_len or ploc != len(loc_all)
            or pg != len(g_vals) or prfn != len(rfn_vals) or pi32 != len(i32_vals)
            or pi64 != len(i64_raw) or pf32 != len(f32_buf) or pf64 != len(f64_buf)
            or psset != len(sset_vals)):
        raise ValueError("WSC03 code stream cursor mismatch")

    code_out = bytearray(); _put_uleb(code_out, nfuncs)
    for i in range(nfuncs):
        ls, le = l_spans[i]; os_, oe_ = o_spans[i]
        _put_uleb(code_out, (le - ls) + (oe_ - os_))
        code_out += loc_buf[ls:le]; code_out += raw_ops[os_:oe_]

    out = bytearray(b"\x00asm\x01\x00\x00\x00")
    nsecs = meta_secs[0]; mp = 1; ncp = 0
    for _ in range(nsecs):
        sid, elen = struct.unpack_from("<BI", meta_secs, mp); mp += 5
        if sid == 10:
            payload = code_out
        else:
            eb = noncode_b[ncp:ncp + elen]; ncp += elen
            if sid == 1: payload = _decode_type_sec(eb)
            elif sid == 3: payload = _decode_func_sec(eb)
            elif sid == 6: payload = _decode_global_sec(eb)
            elif sid == 9: payload = _decode_elem_sec(eb)
            elif sid == 11: payload = _decode_data_sec(eb)
            else: payload = eb
        out.append(sid); _put_uleb(out, len(payload)); out += payload
    if mp != len(meta_secs) or ncp != len(noncode_b):
        raise ValueError("WSC03 section cursor mismatch")
    return bytes(out)


# =============================================================================
# PART 5: STANDARD CRC32 MULTI-BLOCK XZ PACKER (DECODER.WASM COMPATIBLE)
# =============================================================================

def _extract_xz_block(xz_bytes):
    if xz_bytes[:6] != b"\xFD7zXZ\x00" or xz_bytes[6:8] != b"\x00\x01" or xz_bytes[-2:] != b"YZ":
        raise ValueError("expected CRC32 XZ stream")
    bwd = (struct.unpack_from("<I", xz_bytes, len(xz_bytes) - 8)[0] + 1) * 4
    idx_pos = len(xz_bytes) - 12 - bwd
    if xz_bytes[idx_pos] != 0x00:
        raise ValueError("bad XZ index indicator")
    nrec, ip = _uleb(xz_bytes, idx_pos + 1)
    if nrec != 1:
        raise ValueError("expected single-block XZ")
    unpadded, ip = _uleb(xz_bytes, ip)
    uncomp, ip = _uleb(xz_bytes, ip)
    return xz_bytes[12:idx_pos], unpadded, uncomp


def wsc03_multiblock_specs(parts):
    """Group WSC03 parts in exact stream order into homogeneous XZ blocks with tuned (lc, lp, pb)."""
    by_name = dict(parts)
    groups = [
        (["hdr", "noncode", "swap_and_hdrs"], (4, 0, 0)),
        (["loc_col"], (4, 0, 0)),
        (["ops"], (4, 0, 0)),
        (["loc_all"], (4, 0, 0)),
        (["g_tags"], (4, 0, 0)),
        (["g_esc"], (4, 0, 0)),
        (["rfn_tags"], (4, 0, 0)),
        (["rfn_esc"], (0, 0, 0)),
        (["i32_tags"], (4, 0, 0)),
        (["i32_esc"], (4, 0, 0)),
        (["i64_raw", "f32_tags"], (4, 0, 0)),
        (["f32_esc"], (0, 2, 2)),
        (["f64_tags"], (4, 0, 0)),
        (["f64_esc"], (1, 3, 3)),
        (["sset_tags", "sset_esc"], (4, 0, 0)),
    ]
    specs = []
    for names, (lc, lp, pb) in groups:
        blob = b"".join(by_name[n] for n in names)
        if blob:
            specs.append((blob, lc, lp, pb))
    return specs


def build_multiblock_xz(block_specs, preset=9, extreme=True, dict_mib=64, max_workers=6):
    """Compress [(bytes, lc, lp, pb), ...] into ONE standard CRC32 multi-block .xz stream."""
    flags_p = preset | (lzma.PRESET_EXTREME if extreme else 0)
    dict_sz = dict_mib * 1024 * 1024

    def comp_one(spec):
        data, lc, lp, pb = spec
        if not data:
            return None
        opts = {"id": lzma.FILTER_LZMA2, "preset": flags_p, "lc": lc, "lp": lp, "pb": pb, "dict_size": dict_sz}
        xb = lzma.compress(data, format=lzma.FORMAT_XZ, check=lzma.CHECK_CRC32, filters=[opts])
        return _extract_xz_block(xb)

    if len(block_specs) <= 1 or max_workers <= 1:
        results = [r for r in (comp_one(s) for s in block_specs) if r is not None]
    else:
        with ThreadPoolExecutor(max_workers=min(max_workers, len(block_specs))) as pool:
            results = [r for r in pool.map(comp_one, block_specs) if r is not None]

    flags = b"\x00\x01"
    hdr = b"\xFD7zXZ\x00" + flags + struct.pack("<I", zlib.crc32(flags) & 0xFFFFFFFF)
    out = bytearray(hdr)
    idx = bytearray(b"\x00")
    _put_uleb(idx, len(results))
    for blk, unpadded, uncomp in results:
        out += blk
        _put_uleb(idx, unpadded)
        _put_uleb(idx, uncomp)
    while len(idx) % 4 != 0:
        idx.append(0)
    idx += struct.pack("<I", zlib.crc32(idx) & 0xFFFFFFFF)
    out += idx
    bwd = (len(idx) // 4) - 1
    ftr_body = struct.pack("<I", bwd) + flags
    out += struct.pack("<I", zlib.crc32(ftr_body) & 0xFFFFFFFF) + ftr_body + b"YZ"
    return bytes(out)


def pack_wsc03_xz(wasm_bytes, preset=9, extreme=True, multiblock=True, dict_mib=64):
    """Pack wasm_bytes into WSC03 + CRC32 XZ (solid or multi-block). Returns (xz_bytes, wsc03_raw_len)."""
    flat, parts = pack_wsc03_parts(wasm_bytes)
    if flat is None:
        return None, 0
    if multiblock:
        specs = wsc03_multiblock_specs(parts)
        xz_b = build_multiblock_xz(specs, preset=preset, extreme=extreme, dict_mib=dict_mib)
    else:
        xz_b = build_multiblock_xz([(flat, 4, 0, 0)], preset=preset, extreme=extreme, dict_mib=dict_mib, max_workers=1)
    if lzma.decompress(xz_b) != flat:
        raise ValueError("WSC03 XZ roundtrip verification failed")
    return xz_b, len(flat)


# =============================================================================
# PART 6: SELF-CONTAINED STRICT-MODE JS UNPACKER (MAIN THREAD & WORKER SAFE)
# =============================================================================

WSC03_JS_UNPACKER = r"""globalThis.__minecraftUnpackWsc03 = function (packed) {
  'use strict';
  packed = packed instanceof Uint8Array ? packed : new Uint8Array(packed);
  if (packed.length < 28 || packed[0] !== 87 || packed[1] !== 83 || packed[2] !== 67 || packed[3] !== 48 || packed[4] !== 51 || packed[5] !== 0 || packed[6] !== 0 || packed[7] !== 0) {
    throw new Error('Invalid WSC03 header');
  }
  var dv = new DataView(packed.buffer, packed.byteOffset, packed.byteLength);
  var wscFlags = dv.getUint32(8, true), nfuncs = dv.getUint32(12, true), origOpsLen = dv.getUint32(16, true);
  var metaLen = dv.getUint32(20, true), nchunks = dv.getUint32(24, true);
  if (nchunks !== 18 || 28 + 4 * nchunks + metaLen > packed.length) { throw new Error('Truncated WSC03 header'); }
  var enableSsetT = (wscFlags & 1) !== 0;
  var off = 28 + 4 * nchunks;
  var metaSecs = packed.subarray(off, off + metaLen); off += metaLen;
  var chunks = new Array(nchunks);
  for (var ci = 0; ci < nchunks; ci++) {
    var cl = dv.getUint32(28 + 4 * ci, true);
    if (off + cl > packed.length) { throw new Error('Truncated WSC03 chunk'); }
    chunks[ci] = packed.subarray(off, off + cl);
    off += cl;
  }
  if (off !== packed.length) { throw new Error('WSC03 trailing bytes'); }

  var uVal = 0, sVal = 0;
  function readUleb(b, i) {
    var v = 0, s = 0, c;
    do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128);
    uVal = v >>> 0; return i;
  }
  function readSleb(b, i) {
    var v = 0, s = 0, c;
    do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128);
    if (s < 32 && (c & 64)) { v |= -(1 << s); }
    sVal = v | 0; return i;
  }
  function skipLeb(b, i) { while (b[i++] & 128) {} return i; }
  function skipRef(b, i) { var c = b[i]; return (c === 0x63 || c === 0x64) ? skipLeb(b, i + 1) : (i + 1); }
  function skipBT(b, i) {
    var c = b[i];
    if (c === 0x40) { return i + 1; }
    if (c === 0x63 || c === 0x64) { return skipLeb(b, i + 1); }
    if ((c >= 0x68 && c <= 0x73) || (c >= 0x7B && c <= 0x7F)) { return i + 1; }
    return skipLeb(b, i);
  }
  function skipFbImms(b, i, sub) {
    if (sub <= 1 || sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16 || (sub >= 20 && sub <= 23)) { return skipLeb(b, i); }
    if ((sub >= 2 && sub <= 5) || (sub >= 8 && sub <= 10) || (sub >= 17 && sub <= 19)) { return skipLeb(b, skipLeb(b, i)); }
    if (sub === 24 || sub === 25) { return skipLeb(b, skipLeb(b, skipLeb(b, i + 1))); }
    if (sub === 15 || (sub >= 26 && sub <= 31)) { return i; }
    throw new Error('WSC03 unknown FB ' + sub);
  }
  function putUleb(out, pos, v) {
    v >>>= 0;
    while (v >= 128) { out[pos++] = (v & 127) | 128; v >>>= 7; }
    out[pos++] = v; return pos;
  }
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

  function decodeIntStream(hdr, tags, esc) {
    var hdv = new DataView(hdr.buffer, hdr.byteOffset, hdr.byteLength);
    var fl = hdr[0], nTop = hdr[1], nMtf = hdr[2], dh = hdr[3], nFr = hdr[4], count = hdv.getUint32(5, true);
    var out = new Int32Array(count);
    if (!count) {
      if (tags.length !== 0 || esc.length !== 0) { throw new Error('WSC03 empty int stream non-empty'); }
      return out;
    }
    if (tags.length !== count) { throw new Error('WSC03 int tag len mismatch'); }
    var signed = (fl & 1) !== 0, useIdent = (fl & 2) !== 0;
    var ho = 9;
    var fr = new Uint32Array(nFr);
    for (var fi = 0; fi < nFr; fi++) { fr[fi] = hdv.getUint32(ho, true); ho += 4; }
    ho += 4;
    var top = new Int32Array(nTop);
    if (useIdent) { for (var ti = 0; ti < nTop; ti++) { top[ti] = ti; } }
    else {
      var dp = ho;
      for (var ti2 = 0; ti2 < nTop; ti2++) {
        dp = readUleb(hdr, dp);
        top[ti2] = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0);
      }
    }
    var baseDel = nTop + nMtf, endDel = baseDel + 2 * dh, baseFr = 255 - nFr;
    var cache = new Int32Array(nMtf || 1), cLen = 0;
    var prev = 0, ep = 0;
    for (var i = 0; i < count; i++) {
      var t = tags[i], v;
      if (t < nTop) {
        v = top[t]; out[i] = v; prev = v; continue;
      }
      if (t < baseDel) {
        var mi = t - nTop;
        v = cache[mi];
        if (mi > 0) {
          for (var j = mi; j > 0; j--) { cache[j] = cache[j - 1]; }
          cache[0] = v;
        }
        out[i] = v; prev = v; continue;
      }
      if (t < endDel) {
        v = (prev + (t - baseDel - dh)) | 0;
      } else if (t >= baseFr && t < 255) {
        var fidx = t - baseFr;
        v = fr[fidx] | 0; fr[fidx] = (fr[fidx] + 1) >>> 0;
      } else if (t === 255) {
        ep = readUleb(esc, ep);
        v = signed ? ((uVal >>> 1) ^ -(uVal & 1)) : (uVal | 0);
      } else {
        throw new Error('WSC03 bad int tag ' + t);
      }
      if (nMtf) {
        var lim = cLen < nMtf ? cLen++ : nMtf - 1;
        for (var k = lim; k > 0; k--) { cache[k] = cache[k - 1]; }
        cache[0] = v;
      }
      out[i] = v; prev = v;
    }
    if (ep !== esc.length) { throw new Error('WSC03 int esc len mismatch'); }
    return out;
  }

  function decodeFloatStream(hdr, tags, de) {
    var hdv = new DataView(hdr.buffer, hdr.byteOffset, hdr.byteLength);
    var w = hdr[0], nTop = hdr[1], nMtf = hdr[2], count = hdv.getUint32(3, true);
    var out = new Uint8Array(count * w);
    if (!count) {
      if (tags.length !== 0 || de.length !== 0) { throw new Error('WSC03 empty float stream non-empty'); }
      return out;
    }
    if (tags.length !== count) { throw new Error('WSC03 float tag len mismatch'); }
    var ep = nTop * w;
    var cacheOff = new Int32Array(nMtf || 1), cLen = 0, wp = 0;
    for (var i = 0; i < count; i++) {
      var t = tags[i], srcOff;
      if (t < nTop) { srcOff = t * w; }
      else if (t < nTop + nMtf) {
        var mi = t - nTop; srcOff = cacheOff[mi];
        if (mi > 0) {
          for (var j = mi; j > 0; j--) { cacheOff[j] = cacheOff[j - 1]; }
          cacheOff[0] = srcOff;
        }
      } else if (t === 255) {
        srcOff = ep; ep += w;
        if (nMtf) {
          var lim = cLen < nMtf ? cLen++ : nMtf - 1;
          for (var k = lim; k > 0; k--) { cacheOff[k] = cacheOff[k - 1]; }
          cacheOff[0] = srcOff;
        }
      } else {
        throw new Error('WSC03 bad float tag ' + t);
      }
      for (var b = 0; b < w; b++) { out[wp++] = de[srcOff + b]; }
    }
    if (ep !== de.length) { throw new Error('WSC03 float esc len mismatch'); }
    return out;
  }

  function decodeTypeSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var tdv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var ngrp = tdv.getUint32(1, true), lm = tdv.getUint32(5, true), ls = tdv.getUint32(9, true);
    var lc = tdv.getUint32(13, true), lv = tdv.getUint32(17, true), lh = tdv.getUint32(21, true), lu = tdv.getUint32(25, true);
    var o = 29;
    var cm = b.subarray(o, o + lm); o += lm;
    var cs = b.subarray(o, o + ls); o += ls;
    var cc = b.subarray(o, o + lc); o += lc;
    var cv = b.subarray(o, o + lv); o += lv;
    var ch = b.subarray(o, o + lh); o += lh;
    var cu = b.subarray(o, o + lu); o += lu;
    if (o !== b.length) { throw new Error('WSC03 type sec mismatch'); }
    var out = new Uint8Array(Math.max(65536, b.length * 6)), wp = 0;
    wp = putUleb(out, wp, ngrp);
    var sfNf = new Int32Array(65536), sfB0 = new Int32Array(65536), sfB1 = new Int32Array(65536);
    var pm = 0, ps = 0, pc = 0, pv = 0, ph = 0, pu = 0, tidx = 0;
    function growSf(idx) {
      if (idx < sfNf.length) { return; }
      var ns = sfNf.length * 2;
      var a = new Int32Array(ns), b0 = new Int32Array(ns), b1 = new Int32Array(ns);
      a.set(sfNf); b0.set(sfB0); b1.set(sfB1); sfNf = a; sfB0 = b0; sfB1 = b1;
    }
    function readVt() {
      var vt = cv[pv++];
      out = ensureCap(out, wp + 8);
      out[wp++] = vt;
      if (vt === 0x63 || vt === 0x64) {
        ph = readUleb(ch, ph);
        wp = putSleb(out, wp, (uVal >>> 1) ^ -(uVal & 1));
      }
    }
    for (var gi = 0; gi < ngrp; gi++) {
      var gm = cm[pm++], cnt = 1;
      if (gm === 0x4E) { pc = readUleb(cc, pc); cnt = uVal; out = ensureCap(out, wp + 8); out[wp++] = 0x4E; wp = putUleb(out, wp, cnt); }
      for (var ti = 0; ti < cnt; ti++) {
        var tm = cm[pm++];
        growSf(tidx);
        if (tm === 0x11) {
          ps = readUleb(cs, ps); var sv = uVal;
          pc = readUleb(cc, pc); var nex = uVal;
          var snf = sfNf[sv], sb0 = sfB0[sv], sb1 = sfB1[sv], sl = sb1 - sb0;
          out = ensureCap(out, wp + 24 + sl + nex * 8);
          out[wp++] = 0x50; out[wp++] = 1; wp = putUleb(out, wp, sv);
          out[wp++] = 0x5F; wp = putUleb(out, wp, snf + nex);
          var f0 = wp;
          out.copyWithin(wp, sb0, sb1); wp += sl;
          for (var fi = 0; fi < nex; fi++) { readVt(); out = ensureCap(out, wp + 2); out[wp++] = cu[pu++]; }
          sfNf[tidx] = snf + nex; sfB0[tidx] = f0; sfB1[tidx] = wp;
        } else if ((tm & 0xF0) === 0x60) {
          var sb = tm & 3;
          if (sb) {
            out = ensureCap(out, wp + 16); out[wp++] = sb === 1 ? 0x50 : 0x4F;
            pc = readUleb(cc, pc); var ns1 = uVal; wp = putUleb(out, wp, ns1);
            for (var k1 = 0; k1 < ns1; k1++) { ps = readUleb(cs, ps); out = ensureCap(out, wp + 6); wp = putUleb(out, wp, uVal); }
          }
          out = ensureCap(out, wp + 16); out[wp++] = 0x60;
          pc = readUleb(cc, pc); var np_ = uVal; wp = putUleb(out, wp, np_);
          for (var k2 = 0; k2 < np_; k2++) { readVt(); }
          pc = readUleb(cc, pc); var nr_ = uVal; out = ensureCap(out, wp + 8); wp = putUleb(out, wp, nr_);
          for (var k3 = 0; k3 < nr_; k3++) { readVt(); }
        } else if ((tm & 0xF0) === 0x10) {
          var sb2 = (tm >> 1) & 3;
          if (sb2) {
            out = ensureCap(out, wp + 16); out[wp++] = sb2 === 1 ? 0x50 : 0x4F;
            pc = readUleb(cc, pc); var ns2 = uVal; wp = putUleb(out, wp, ns2);
            for (var k4 = 0; k4 < ns2; k4++) { ps = readUleb(cs, ps); out = ensureCap(out, wp + 6); wp = putUleb(out, wp, uVal); }
          }
          pc = readUleb(cc, pc); var nf_ = uVal;
          out = ensureCap(out, wp + 16); out[wp++] = 0x5F; wp = putUleb(out, wp, nf_);
          var f0b = wp;
          for (var k5 = 0; k5 < nf_; k5++) { readVt(); out = ensureCap(out, wp + 2); out[wp++] = cu[pu++]; }
          sfNf[tidx] = nf_; sfB0[tidx] = f0b; sfB1[tidx] = wp;
        } else {
          var sb3 = tm & 3;
          if (sb3) {
            out = ensureCap(out, wp + 16); out[wp++] = sb3 === 1 ? 0x50 : 0x4F;
            pc = readUleb(cc, pc); var ns3 = uVal; wp = putUleb(out, wp, ns3);
            for (var k6 = 0; k6 < ns3; k6++) { ps = readUleb(cs, ps); out = ensureCap(out, wp + 6); wp = putUleb(out, wp, uVal); }
          }
          out = ensureCap(out, wp + 16); out[wp++] = 0x5E;
          readVt(); out = ensureCap(out, wp + 2); out[wp++] = cu[pu++];
        }
        tidx++;
      }
    }
    if (pm !== lm || ps !== ls || pc !== lc || pv !== lv || ph !== lh || pu !== lu) { throw new Error('WSC03 type cursor mismatch'); }
    return out.subarray(0, wp);
  }

  function decodeFuncSec(b) {
    var mode = b[0];
    if (mode === 0) { return b.subarray(1); }
    var fdv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    if (mode === 2) {
      var nf = fdv.getUint32(1, true), nruns = fdv.getUint32(5, true), lv = fdv.getUint32(9, true);
      var pv = 13, pc = 13 + lv;
      var out = new Uint8Array(nf * 4 + 8), wp = 0;
      wp = putUleb(out, wp, nf);
      var tmp = new Uint8Array(5);
      for (var ri = 0; ri < nruns; ri++) {
        pv = readUleb(b, pv); var tv = uVal;
        pc = readUleb(b, pc); var cnt = uVal;
        var tl = putUleb(tmp, 0, tv);
        out = ensureCap(out, wp + cnt * tl);
        if (tl === 1) { out.fill(tmp[0], wp, wp + cnt); wp += cnt; }
        else { for (var k = 0; k < cnt; k++) { for (var j = 0; j < tl; j++) { out[wp++] = tmp[j]; } } }
      }
      if (pv !== 13 + lv || pc !== b.length) { throw new Error('WSC03 func RLE mismatch'); }
      return out.subarray(0, wp);
    }
    if (mode !== 1) { throw new Error('WSC03 bad func mode ' + mode); }
    var ntop = b[1], nf2 = fdv.getUint32(2, true), ld = fdv.getUint32(6, true);
    var top = new Int32Array(ntop), dp = 10;
    for (var i = 0; i < ntop; i++) { dp = readUleb(b, dp); top[i] = uVal; }
    var tp = 10 + ld, ep = tp + nf2;
    var out2 = new Uint8Array(nf2 * 4 + 8), wp2 = 0;
    wp2 = putUleb(out2, wp2, nf2);
    for (var j2 = 0; j2 < nf2; j2++) {
      var t = b[tp + j2];
      if (t < 255) { wp2 = putUleb(out2, wp2, top[t]); }
      else { ep = readUleb(b, ep); wp2 = putUleb(out2, wp2, uVal); }
    }
    if (dp !== 10 + ld || ep !== b.length) { throw new Error('WSC03 func top255 mismatch'); }
    return out2.subarray(0, wp2);
  }

  function decodeGlobalSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var gdv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var ng = gdv.getUint32(1, true), lt = gdv.getUint32(5, true), ltv = gdv.getUint32(9, true), lfv = gdv.getUint32(13, true), lo = gdv.getUint32(17, true);
    var o = 21;
    var tags = b.subarray(o, o + lt); o += lt;
    var tb = b.subarray(o, o + ltv); o += ltv;
    var fb = b.subarray(o, o + lfv); o += lfv;
    var oth = b.subarray(o, o + lo); o += lo;
    if (o !== b.length || lt !== ng) { throw new Error('WSC03 global sec mismatch'); }
    var out = new Uint8Array(Math.max(65536, ng * 10 + lo)), wp = 0;
    wp = putUleb(out, wp, ng);
    var pt = 0, pf = 0, po = 0;
    for (var i = 0; i < ng; i++) {
      var tg = tags[i];
      out = ensureCap(out, wp + 24);
      if (tg === 0) {
        pt = readUleb(tb, pt); var ht = (uVal >>> 1) ^ -(uVal & 1);
        out[wp++] = 0x64; wp = putSleb(out, wp, ht);
        out[wp++] = 0; out[wp++] = 0xFB; out[wp++] = 1; wp = putUleb(out, wp, ht); out[wp++] = 0x0B;
      } else if (tg === 1) {
        pt = readUleb(tb, pt); var ht1 = (uVal >>> 1) ^ -(uVal & 1);
        out[wp++] = 0x63; wp = putSleb(out, wp, ht1);
        out[wp++] = 1; out[wp++] = 0xD0; wp = putSleb(out, wp, ht1); out[wp++] = 0x0B;
      } else if (tg === 2) {
        pf = readUleb(fb, pf);
        out[wp++] = 0x64; out[wp++] = 0; out[wp++] = 0; out[wp++] = 0xD2; wp = putUleb(out, wp, uVal); out[wp++] = 0x0B;
      } else if (tg === 3) {
        var g0 = po;
        po = skipRef(oth, po) + 1;
        while (true) {
          var op = oth[po++];
          if (op === 0x0B) { break; }
          else if (op === 0x41 || op === 0x42 || op === 0x23 || op === 0xD0 || op === 0xD2) { po = skipLeb(oth, po); }
          else if (op === 0x43) { po += 4; }
          else if (op === 0x44) { po += 8; }
          else if (op === 0xFB) { po = readUleb(oth, po); po = skipFbImms(oth, po, uVal); }
          else { throw new Error('WSC03 bad global init op ' + op); }
        }
        out = ensureCap(out, wp + (po - g0));
        out.set(oth.subarray(g0, po), wp); wp += (po - g0);
      } else {
        throw new Error('WSC03 bad global tag ' + tg);
      }
    }
    if (pt !== ltv || pf !== lfv || po !== lo) { throw new Error('WSC03 global cursor mismatch'); }
    return out.subarray(0, wp);
  }

  function decodeElemSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var edv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var cnt = edv.getUint32(1, true);
    var out = new Uint8Array(cnt * 4 + 16), wp = 0, got = 0;
    out[wp++] = 1; out[wp++] = 3; out[wp++] = 0; wp = putUleb(out, wp, cnt);
    for (var bi = 5; bi < b.length; bi++) {
      var byte = b[bi];
      if (!byte) { continue; }
      var base = (bi - 5) << 3;
      for (var bit = 0; bit < 8; bit++) {
        if (byte & (1 << bit)) { wp = putUleb(out, wp, base + bit); got++; }
      }
    }
    if (got !== cnt) { throw new Error('WSC03 elem count mismatch'); }
    return out.subarray(0, wp);
  }

  function decodeDataSec(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var ddv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var ilen = ddv.getUint16(1, true), nstr = ddv.getUint32(3, true);
    var initE = b.subarray(7, 7 + ilen), sb = b.subarray(7 + ilen);
    var seg = new Uint8Array(sb.length + nstr * 2), sp = 0, p = 0;
    for (var i = 0; i < nstr; i++) {
      var e = p; while (e < sb.length && sb[e] !== 0) { e++; }
      if (e >= sb.length) { throw new Error('WSC03 truncated data string'); }
      var ln = e - p;
      sp = putUleb(seg, sp, ln);
      seg.set(sb.subarray(p, e), sp); sp += ln;
      p = e + 1;
    }
    if (p !== sb.length) { throw new Error('WSC03 data trailing bytes'); }
    var out = new Uint8Array(2 + ilen + ulebLen(sp) + sp), wp = 0;
    out[wp++] = 1; out[wp++] = 0; out.set(initE, wp); wp += ilen;
    wp = putUleb(out, wp, sp); out.set(seg.subarray(0, sp), wp); wp += sp;
    return out.subarray(0, wp);
  }

  function decodeLocCol(b) {
    if (b[0] === 0) { return b.subarray(1); }
    var ldv = new DataView(b.buffer, b.byteOffset, b.byteLength);
    var ntop = b[1], nht = b[2], nf = ldv.getUint32(3, true);
    var lsd = ldv.getUint32(7, true), lst = ldv.getUint32(11, true), lnd = ldv.getUint32(15, true);
    var lcn = ldv.getUint32(19, true), lvt = ldv.getUint32(23, true), lhd = ldv.getUint32(27, true);
    var lht = ldv.getUint32(31, true), lhe = ldv.getUint32(35, true);
    var o = 39;
    var sd = b.subarray(o, o + lsd); o += lsd;
    var st = b.subarray(o, o + lst); o += lst;
    var end_ = b.subarray(o, o + lnd); o += lnd;
    var ecn = b.subarray(o, o + lcn); o += lcn;
    var evt = b.subarray(o, o + lvt); o += lvt;
    var htd = b.subarray(o, o + lhd); o += lhd;
    var htt = b.subarray(o, o + lht); o += lht;
    var hte = b.subarray(o, o + lhe); o += lhe;
    if (o !== b.length || lst !== nf) { throw new Error('WSC03 loc_col mismatch'); }
    var topS = new Int32Array(ntop), topE = new Int32Array(ntop), p = 0;
    for (var i = 0; i < ntop; i++) { p = readUleb(sd, p); topS[i] = p; p += uVal; topE[i] = p; }
    var htTop = new Int32Array(nht); p = 0;
    for (var j = 0; j < nht; j++) { p = readUleb(htd, p); htTop[j] = (uVal >>> 1) ^ -(uVal & 1); }
    var out = new Uint8Array(Math.max(65536, nf * 10)), wp = 0;
    var pnd = 0, pcn = 0, pvt = 0, pht = 0, phe = 0;
    for (var f = 0; f < nf; f++) {
      var t = st[f];
      if (t < 255) {
        var s0 = topS[t], s1 = topE[t], sl = s1 - s0;
        out = ensureCap(out, wp + sl);
        for (var q = s0; q < s1; q++) { out[wp++] = sd[q]; }
      } else {
        pnd = readUleb(end_, pnd); var nd = uVal;
        out = ensureCap(out, wp + 8 + nd * 8);
        wp = putUleb(out, wp, nd);
        for (var d = 0; d < nd; d++) {
          pcn = readUleb(ecn, pcn); wp = putUleb(out, wp, uVal);
          var vt = evt[pvt++]; out[wp++] = vt;
          if (vt === 0x63 || vt === 0x64) {
            var h = htt[pht++];
            if (h < 255) { wp = putSleb(out, wp, htTop[h]); }
            else { phe = readUleb(hte, phe); wp = putSleb(out, wp, (uVal >>> 1) ^ -(uVal & 1)); }
          }
        }
      }
    }
    if (pnd !== lnd || pcn !== lcn || pvt !== lvt || pht !== lht || phe !== lhe) { throw new Error('WSC03 loc_col cursor mismatch'); }
    return out.subarray(0, wp);
  }

  var noncodeB = chunks[0], hdrsB = chunks[1], locEnc = chunks[2], opsB = chunks[3], locAll = chunks[4];
  var hdv = new DataView(hdrsB.buffer, hdrsB.byteOffset, hdrsB.byteLength);
  var lsw = hdv.getUint32(0, true), lgh = hdv.getUint32(4, true), lrh = hdv.getUint32(8, true);
  var lih = hdv.getUint32(12, true), lsh = hdv.getUint32(16, true), lf3h = hdv.getUint32(20, true), lf6h = hdv.getUint32(24, true);
  var ho = 28;
  var swapB = hdrsB.subarray(ho, ho + lsw); ho += lsw;
  var gHdr = hdrsB.subarray(ho, ho + lgh); ho += lgh;
  var rfnHdr = hdrsB.subarray(ho, ho + lrh); ho += lrh;
  var i32Hdr = hdrsB.subarray(ho, ho + lih); ho += lih;
  var ssetHdr = hdrsB.subarray(ho, ho + lsh); ho += lsh;
  var f32Hdr = hdrsB.subarray(ho, ho + lf3h); ho += lf3h;
  var f64Hdr = hdrsB.subarray(ho, ho + lf6h); ho += lf6h;
  if (ho !== hdrsB.length) { throw new Error('WSC03 sub-hdr mismatch'); }

  var nswap = swapB[0] | (swapB[1] << 8);
  var hasSwap = nswap > 0;
  var swapArr = null, swapMax = 0;
  if (hasSwap) {
    var sp0 = 2, maxB = 127;
    for (var sj0 = 0; sj0 < nswap; sj0++) {
      sp0++; sp0 = readUleb(swapB, sp0);
      if (uVal > maxB) { maxB = uVal; }
    }
    swapMax = maxB;
    swapArr = new Int32Array(maxB + 1);
    for (var si = 0; si <= maxB; si++) { swapArr[si] = si; }
    var sp = 2;
    for (var sj = 0; sj < nswap; sj++) {
      var sa = swapB[sp++]; sp = readUleb(swapB, sp); var sb = uVal;
      swapArr[sa] = sb; swapArr[sb] = sa;
    }
  }
  function unmapT(v) { return (v >= 0 && v <= swapMax) ? swapArr[v] : v; }

  var locBuf = decodeLocCol(locEnc);
  var gVals = decodeIntStream(gHdr, chunks[5], chunks[6]);
  var rfnVals = decodeIntStream(rfnHdr, chunks[7], chunks[8]);
  var i32Vals = decodeIntStream(i32Hdr, chunks[9], chunks[10]);
  var i64Raw = chunks[11];
  var f32Buf = decodeFloatStream(f32Hdr, chunks[12], chunks[13]);
  var f64Buf = decodeFloatStream(f64Hdr, chunks[14], chunks[15]);
  var ssetVals = decodeIntStream(ssetHdr, chunks[16], chunks[17]);

  var lStarts = new Int32Array(nfuncs), lEnds = new Int32Array(nfuncs), lp = 0;
  for (var fi = 0; fi < nfuncs; fi++) {
    lStarts[fi] = lp;
    lp = readUleb(locBuf, lp); var nd = uVal;
    for (var di = 0; di < nd; di++) { lp = skipRef(locBuf, skipLeb(locBuf, lp)); }
    lEnds[fi] = lp;
  }
  if (lp !== locBuf.length) { throw new Error('WSC03 locals span mismatch'); }

  var okind = new Uint8Array(256); okind.fill(255);
  var ki;
  for (ki = 0x45; ki <= 0xC4; ki++) { okind[ki] = 0; }
  okind[0x00] = okind[0x01] = okind[0x05] = okind[0x0A] = okind[0x0F] = okind[0x1A] = okind[0x1B] = okind[0x19] = okind[0xD1] = okind[0xD3] = okind[0xD4] = 0;
  okind[0x07] = okind[0x08] = okind[0x0C] = okind[0x0D] = okind[0x10] = okind[0x12] = okind[0x18] = okind[0x25] = okind[0x26] = okind[0x3F] = okind[0x40] = okind[0xD0] = okind[0xD5] = okind[0xD6] = 1;
  okind[0x14] = okind[0x15] = 21;
  for (ki = 0xC5; ki <= 0xCF; ki++) { okind[ki] = 2; }
  for (ki = 0xD7; ki <= 0xEA; ki++) { okind[ki] = 2; }
  okind[0x41] = 3; okind[0x42] = 4; okind[0x23] = okind[0x24] = 5; okind[0xD2] = 7;
  okind[0x43] = 8; okind[0x44] = 9; okind[0x0B] = 10;
  okind[0x02] = okind[0x03] = okind[0x04] = okind[0x06] = 11; okind[0x1F] = 20;
  okind[0x09] = 12; okind[0x0E] = 13; okind[0x11] = okind[0x13] = 14; okind[0x1C] = 15;
  for (ki = 0x28; ki <= 0x3E; ki++) { okind[ki] = 16; }
  okind[0xFB] = 17; okind[0xFC] = 18; okind[0xFD] = 19;
  okind[0x20] = okind[0x21] = okind[0x22] = 22;
  for (ki = 0xEB; ki <= 0xF8; ki++) { okind[ki] = 23; }
  var foldB0 = new Uint8Array([0x02, 0x03, 0x04, 0x02, 0x04, 0xD0, 0xD0, 0xD0, 0x08, 0xD6, 0x0C, 0x0D, 0x0D, 0x20]);
  var foldB1 = new Uint8Array([0x40, 0x40, 0x40, 0x7F, 0x7F, 0x71, 0x73, 0x72, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00]);

  var rawOps = new Uint8Array(origOpsLen);
  var oStarts = new Int32Array(nfuncs), oEnds = new Int32Array(nfuncs);
  var p = 0, opsLen = opsB.length, rp = 0;
  var ploc = 0, pg = 0, prfn = 0, pi32 = 0, pi64 = 0, pf32 = 0, pf64 = 0, psset = 0;

  for (var fj = 0; fj < nfuncs; fj++) {
    oStarts[fj] = rp;
    var depth = 1, runStart = p;
    while (p < opsLen) {
      var at = p, op = opsB[p++], kd = okind[op];
      if (kd === 0) {
      } else if (kd === 1) {
        while (opsB[p++] & 128) {}
      } else if (kd === 23) {
        while (runStart < at) { rawOps[rp++] = opsB[runStart++]; }
        var idxF = op - 0xEB;
        rawOps[rp++] = foldB0[idxF]; rawOps[rp++] = foldB1[idxF];
        if (idxF <= 4) { depth++; }
        runStart = p;
      } else if (kd === 22) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        do { rawOps[rp++] = locAll[ploc]; } while (locAll[ploc++] & 128);
      } else if (kd === 2) {
        var sub = op <= 0xCF ? (op - 0xC5) : (op - 0xD7 + 11);
        while (runStart < at) { rawOps[rp++] = opsB[runStart++]; }
        rawOps[rp++] = 0xFB; rawOps[rp++] = sub;
        if (enableSsetT && sub === 5) {
          rp = putUleb(rawOps, rp, ssetVals[psset++]);
          runStart = p;
          p = skipLeb(opsB, p);
        } else if (hasSwap) {
          if (sub <= 1 || sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16) {
            p = readUleb(opsB, p); rp = putUleb(rawOps, rp, unmapT(uVal)); runStart = p;
          } else if (sub >= 20 && sub <= 23) {
            p = readSleb(opsB, p); rp = putSleb(rawOps, rp, unmapT(sVal)); runStart = p;
          } else if ((sub >= 2 && sub <= 5) || (sub >= 8 && sub <= 10) || (sub >= 17 && sub <= 19)) {
            p = readUleb(opsB, p); rp = putUleb(rawOps, rp, unmapT(uVal)); runStart = p; p = skipLeb(opsB, p);
          } else if (sub === 24 || sub === 25) {
            var dp2 = skipLeb(opsB, p + 1);
            while (p < dp2) { rawOps[rp++] = opsB[p++]; }
            p = readSleb(opsB, p); rp = putSleb(rawOps, rp, unmapT(sVal));
            p = readSleb(opsB, p); rp = putSleb(rawOps, rp, unmapT(sVal));
            runStart = p;
          } else {
            runStart = p; p = skipFbImms(opsB, p, sub);
          }
        } else {
          runStart = p; p = skipFbImms(opsB, p, sub);
        }
      } else if (kd === 3) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        rp = putSleb(rawOps, rp, i32Vals[pi32++]);
      } else if (kd === 4) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        do { rawOps[rp++] = i64Raw[pi64]; } while (i64Raw[pi64++] & 128);
      } else if (kd === 5) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        rp = putUleb(rawOps, rp, gVals[pg++]);
      } else if (kd === 7) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        rp = putUleb(rawOps, rp, rfnVals[prfn++]);
      } else if (kd === 8) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++];
        rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++];
      } else if (kd === 9) {
        while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
        for (var q8 = 0; q8 < 8; q8++) { rawOps[rp++] = f64Buf[pf64++]; }
      } else if (kd === 10) {
        if (--depth === 0) {
          while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
          break;
        }
      } else if (kd === 21) {
        if (hasSwap) {
          while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
          p = readUleb(opsB, p); rp = putUleb(rawOps, rp, unmapT(uVal)); runStart = p;
        } else {
          while (opsB[p++] & 128) {}
        }
      } else if (kd === 11 || kd === 20) {
        depth++;
        if (hasSwap && (opsB[p] === 0x63 || opsB[p] === 0x64)) {
          while (runStart < p) { rawOps[rp++] = opsB[runStart++]; }
          rawOps[rp++] = opsB[p++];
          p = readSleb(opsB, p); rp = putSleb(rawOps, rp, unmapT(sVal));
          runStart = p;
        } else {
          p = skipBT(opsB, p);
        }
        if (kd === 20) {
          p = readUleb(opsB, p); var nc2 = uVal;
          for (var ci2 = 0; ci2 < nc2; ci2++) {
            var ck2 = opsB[p++];
            if (ck2 === 0 || ck2 === 1) { p = skipLeb(opsB, p); }
            p = skipLeb(opsB, p);
          }
        }
      } else if (kd === 12) {
        p = skipLeb(opsB, p);
        if (--depth === 0) { while (runStart < p) { rawOps[rp++] = opsB[runStart++]; } break; }
      } else if (kd === 13) {
        p = readUleb(opsB, p); var nt2 = uVal + 1;
        for (var ti3 = 0; ti3 < nt2; ti3++) { p = skipLeb(opsB, p); }
      } else if (kd === 14) {
        p = skipLeb(opsB, skipLeb(opsB, p));
      } else if (kd === 15) {
        p = readUleb(opsB, p); var nst2 = uVal;
        for (var si2 = 0; si2 < nst2; si2++) { p = skipRef(opsB, p); }
      } else if (kd === 16) {
        p = readUleb(opsB, p); if (uVal & 0x40) { p = skipLeb(opsB, p); } p = skipLeb(opsB, p);
      } else if (kd === 17) {
        p = readUleb(opsB, p); p = skipFbImms(opsB, p, uVal);
      } else if (kd === 18) {
        p = readUleb(opsB, p); var fs2 = uVal;
        if (fs2 === 8 || fs2 === 10 || fs2 === 12 || fs2 === 14) { p = skipLeb(opsB, skipLeb(opsB, p)); }
        else if (fs2 === 9 || fs2 === 11 || fs2 === 13 || (fs2 >= 15 && fs2 <= 17)) { p = skipLeb(opsB, p); }
        else if (fs2 > 7) { throw new Error('WSC03 unknown FC ' + fs2); }
      } else if (kd === 19) {
        p = readUleb(opsB, p); var ss2 = uVal;
        if (ss2 <= 11 || ss2 === 92 || ss2 === 93) { p = readUleb(opsB, p); if (uVal & 0x40) { p = skipLeb(opsB, p); } p = skipLeb(opsB, p); }
        else if (ss2 === 12 || ss2 === 13) { p += 16; }
        else if (ss2 >= 21 && ss2 <= 34) { p += 1; }
        else if (ss2 >= 84 && ss2 <= 91) { p = readUleb(opsB, p); if (uVal & 0x40) { p = skipLeb(opsB, p); } p = skipLeb(opsB, p) + 1; }
      } else {
        throw new Error('WSC03 bad op ' + op);
      }
    }
    if (depth !== 0) { throw new Error('WSC03 unclosed func ' + fj); }
    oEnds[fj] = rp;
  }
  if (p !== opsLen || rp !== origOpsLen || ploc !== locAll.length || pg !== gVals.length || prfn !== rfnVals.length || pi32 !== i32Vals.length || pi64 !== i64Raw.length || pf32 !== f32Buf.length || pf64 !== f64Buf.length || psset !== ssetVals.length) {
    throw new Error('WSC03 stream cursor mismatch');
  }

  var mdv = new DataView(metaSecs.buffer, metaSecs.byteOffset, metaSecs.byteLength);
  var nsecs = metaSecs[0], mp = 1, ncp = 0;
  var secIds = new Uint8Array(nsecs), secPayloads = new Array(nsecs);
  var codeLen = ulebLen(nfuncs);
  for (var fk = 0; fk < nfuncs; fk++) {
    var bsz = (lEnds[fk] - lStarts[fk]) + (oEnds[fk] - oStarts[fk]);
    codeLen += ulebLen(bsz) + bsz;
  }
  var total = 8;
  for (var si3 = 0; si3 < nsecs; si3++) {
    var sid = metaSecs[mp], elen = mdv.getUint32(mp + 1, true); mp += 5;
    secIds[si3] = sid;
    if (sid === 10) {
      secPayloads[si3] = null;
      total += 1 + ulebLen(codeLen) + codeLen;
    } else {
      var eb = noncodeB.subarray(ncp, ncp + elen); ncp += elen;
      var dec;
      if (sid === 1) { dec = decodeTypeSec(eb); }
      else if (sid === 3) { dec = decodeFuncSec(eb); }
      else if (sid === 6) { dec = decodeGlobalSec(eb); }
      else if (sid === 9) { dec = decodeElemSec(eb); }
      else if (sid === 11) { dec = decodeDataSec(eb); }
      else { dec = eb; }
      secPayloads[si3] = dec;
      total += 1 + ulebLen(dec.length) + dec.length;
    }
  }
  if (mp !== metaSecs.length || ncp !== noncodeB.length) { throw new Error('WSC03 section cursor mismatch'); }
  var out = new Uint8Array(total), wp = 0;
  out[0] = 0; out[1] = 97; out[2] = 115; out[3] = 109; out[4] = 1; wp = 8;
  for (var si4 = 0; si4 < nsecs; si4++) {
    var sid4 = secIds[si4];
    out[wp++] = sid4;
    if (sid4 === 10) {
      wp = putUleb(out, wp, codeLen);
      wp = putUleb(out, wp, nfuncs);
      for (var fm = 0; fm < nfuncs; fm++) {
        var ls2 = lStarts[fm], le2 = lEnds[fm], os2 = oStarts[fm], oe2 = oEnds[fm];
        wp = putUleb(out, wp, (le2 - ls2) + (oe2 - os2));
        out.set(locBuf.subarray(ls2, le2), wp); wp += (le2 - ls2);
        out.set(rawOps.subarray(os2, oe2), wp); wp += (oe2 - os2);
      }
    } else {
      var pl = secPayloads[si4];
      wp = putUleb(out, wp, pl.length);
      out.set(pl, wp); wp += pl.length;
    }
  }
  return out;
};
"""


def _minify_js_safe(src):
    """Conservative strict-mode-safe JS minifier (strips comments/whitespace outside single-quoted strings)."""
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                elif src[j] == "'":
                    j += 1; break
                else:
                    j += 1
            out.append(src[i:j]); i = j
        elif c == "/" and i + 1 < n and src[i + 1] == "/":
            j = src.find("\n", i + 2)
            i = n if j < 0 else j + 1
        elif c in " \t\r\n":
            prev = out[-1][-1] if out and out[-1] else ""
            while i < n and src[i] in " \t\r\n":
                i += 1
            nxt = src[i] if i < n else ""
            if (prev.isalnum() or prev in "_$") and (nxt.isalnum() or nxt in "_$"):
                out.append(" ")
        else:
            out.append(c); i += 1
    return "".join(out)


_JS_MIN_CACHE = None


def get_wsc03_js_unpacker(minified=True):
    """Return strict-mode self-contained JS defining globalThis.__minecraftUnpackWsc03."""
    if not minified:
        return WSC03_JS_UNPACKER
    global _JS_MIN_CACHE
    if _JS_MIN_CACHE is not None:
        return _JS_MIN_CACHE
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    uglify_bin = os.path.join(repo, paths.UGLIFY)
    node_bin = shutil.which("node")
    if node_bin and os.path.isfile(uglify_bin):
        try:
            with tempfile.TemporaryDirectory(prefix="wsc03-min-") as td:
                in_p = os.path.join(td, "in.js")
                out_p = os.path.join(td, "out.js")
                with open(in_p, "w", encoding="utf-8", newline="\n") as f:
                    f.write(WSC03_JS_UNPACKER)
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
    _JS_MIN_CACHE = _minify_js_safe(WSC03_JS_UNPACKER)
    return _JS_MIN_CACHE


# =============================================================================
# PART 7: SELFCHECK (SYNTHETIC + REAL ENGINE + WGSL + WORKER-SERIALIZATION + V8)
# =============================================================================

def selfcheck(wasm_paths=None):
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    if wasm_paths is None:
        wasm_paths = []
        for rel in (paths.BUILD / "engine/classes263.wasm", os.path.join(paths.SITE, "wasm-gc/minecraft_web_wgsl.wasm")):
            p = os.path.join(repo, rel)
            if os.path.isfile(p):
                wasm_paths.append(p)
    node = shutil.which("node")
    if not node:
        raise RuntimeError("node not found for WSC03 selfcheck")

    js_min = get_wsc03_js_unpacker(minified=True)
    print(f"WSC03 JS unpacker: {len(WSC03_JS_UNPACKER):,} B raw -> {len(js_min):,} B min -> {len(lzma.compress(js_min.encode(), preset=9)):,} B xz", flush=True)

    # 1. Verify minified JS syntax + worker .toString() re-evaluation + malformed rejection
    node_unit = r"""
'use strict';
const fs = require('fs'), vm = require('vm');
const src = fs.readFileSync(process.argv[1], 'utf8');
const ctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, DataView, Array, Error, Math });
ctx.globalThis = ctx;
vm.runInContext(src, ctx);
// Re-serialize via .toString() just like minecraft_xz_loader.js does for Web Workers!
const wctx = vm.createContext({ Uint8Array, Int32Array, Uint32Array, DataView, Array, Error, Math });
wctx.globalThis = wctx;
vm.runInContext("'use strict'; globalThis.__minecraftUnpackWsc03 = " + ctx.__minecraftUnpackWsc03.toString() + ";", wctx);
for (const bad of [new Uint8Array(0), new Uint8Array(28), new Uint8Array([87,83,67,48,51,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,99,0,0,0])]) {
  let ok = false;
  try { wctx.__minecraftUnpackWsc03(bad); } catch (e) { ok = true; }
  if (!ok) throw new Error('Accepted malformed WSC03');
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
            flat, parts = pack_wsc03_parts(raw)
            assert flat is not None, f"pack_wsc03 returned None on {wp}"
            assert unpack_wsc03(flat) == raw, f"Python roundtrip failed on {wp}"
            xz_mb = build_multiblock_xz(wsc03_multiblock_specs(parts), preset=6, extreme=False)
            assert lzma.decompress(xz_mb) == flat, f"MB XZ roundtrip failed on {wp}"

            # V8 unpack + SHA-256 + validate + compile({ builtins: ['js-string'] })
            node_rt = r"""
'use strict';
const fs = require('fs'), vm = require('vm'), crypto = require('crypto');
vm.runInThisContext(fs.readFileSync(process.argv[1], 'utf8'));
const packed = fs.readFileSync(process.argv[2]);
const wantSha = process.argv[3];
(async () => {
  const t0 = performance.now();
  const out = globalThis.__minecraftUnpackWsc03(packed);
  const tCold = performance.now() - t0;
  const sha = crypto.createHash('sha256').update(out).digest('hex');
  if (sha !== wantSha) throw new Error('SHA mismatch: ' + sha + ' != ' + wantSha);
  const t1 = performance.now();
  globalThis.__minecraftUnpackWsc03(packed);
  const tWarm = performance.now() - t1;
  if (!WebAssembly.validate(out, { builtins: ['js-string'] })) throw new Error('WebAssembly.validate failed');
  await WebAssembly.compile(out, { builtins: ['js-string'] });
  // Also test corrupt tail rejection
  const bad = new Uint8Array(packed.length + 1); bad.set(packed);
  let rej = false; try { globalThis.__minecraftUnpackWsc03(bad); } catch (e) { rej = true; }
  if (!rej) throw new Error('Trailing byte accepted');
  console.log(`PASS len=${out.length} cold=${tCold.toFixed(1)}ms warm=${tWarm.toFixed(1)}ms sha=${sha.slice(0,16)}`);
})().catch(e => { console.error(e); process.exit(1); });
"""
            with tempfile.NamedTemporaryFile("wb", suffix=".wsc03", delete=False) as pf:
                pf.write(flat); p_path = pf.name
            try:
                r = subprocess.run([node, "-e", node_rt, js_p, p_path, want_sha], capture_output=True, text=True, check=True)
                print(f"  {os.path.basename(wp):26s}: WSC03_raw={len(flat):10,d} | xz6_mb={len(xz_mb):9,d} | {r.stdout.strip()}", flush=True)
            finally:
                os.unlink(p_path)
    finally:
        os.unlink(js_p)
    print("WSC03_SELFCHECK_PASS", flush=True)
    return 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--selfcheck", action="store_true")
    ap.add_argument("wasm", nargs="*")
    args = ap.parse_args()
    if args.selfcheck:
        raise SystemExit(selfcheck(args.wasm or None))
    ap.error("use --selfcheck")
