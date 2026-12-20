#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)

import argparse
import base64
import concurrent.futures
import gzip
import hashlib
import json
import lzma
import os
import re
import shutil
import struct
import subprocess
import tempfile
import threading
import xml.parsers.expat
import zlib

from build_xz_decoder import build as build_decoder
from buildlib import artifacts, io_utils

MAGIC = b"MCXZ001\0"
CONTAINER_MAGIC = b"MCXC001\0"
GZIP_CONTAINER_MAGIC = b"MCGC001\0"
DEFLATE_CONTAINER_MAGIC = b"MCDC001\0"
RAW_CONTAINER_MAGIC = b"MCSC001\0"
MAX_BUFFER_BYTES = 1024 * 1024 * 1024

# --- Opt-in Experiment Registry (shared across make_offline.py, stage_site.py, serve_minecraft_web.py, build.py) ---
EXPERIMENT_SPECS = {
    "super-compressed-audio": {
        "summary": "Re-encode SFX with ffmpeg to 16 kbps mono WebM Opus (~54 MB smaller sound HTML, lossy audio)",
        "expands": ("super-compressed-audio",),
    },
    "ultra-audio": {
        "summary": "Re-encode SFX with ffmpeg to 8 kbps mono WebM Opus VoIP (~62 MB smaller sound HTML, speech-grade audio)",
        "expands": ("ultra-audio",),
    },
    "aac-audio": {
        "summary": "Re-encode SFX with ffmpeg to 24 kbps mono M4A/MP4 AAC-LC (~47 MB smaller sound HTML, CoreAudio-native Safari/iOS)",
        "expands": ("aac-audio",),
    },
    "compact-textures": {
        "summary": "Lossy 512x512 WebP panoramas + quantized large PNG textures (~4 MB smaller offline HTML)",
        "expands": ("compact-textures",),
    },
    "english-only": {
        "summary": "Strip non-English language packs and unifont CJK/Unicode zip archives (~1 MB smaller offline HTML)",
        "expands": ("english-only",),
    },
    "win1252-html": {
        "summary": "Use windows-1252 raw-byte HTML encoding (+1.18% overhead, file:// local use only; unsafe on UTF-8 HTTP servers)",
        "expands": ("win1252-html",),
    },
    "all-size": {
        "summary": "Meta-experiment combining super-compressed-audio + compact-textures + english-only (stays UTF-8 HTTP-safe)",
        "expands": ("super-compressed-audio", "compact-textures", "english-only"),
    },
}
EXPERIMENT_ALIASES = {
    "en-only": "english-only",
    "compressed-audio": "super-compressed-audio",
    "opus-audio": "super-compressed-audio",
    "tiny-textures": "compact-textures",
    "win1252": "win1252-html",
}

def parse_experiments(values):
    """Parse CLI --experiment args (repeated or comma-separated) into a canonical sorted tuple of tags."""
    if not values:
        return ()
    if isinstance(values, str):
        values = [values]
    raw_tokens = []
    for item in values:
        if not item:
            continue
        for tok in str(item).split(","):
            t = tok.strip().lower()
            if t:
                raw_tokens.append(t)
    resolved = []
    seen = set()
    for tok in raw_tokens:
        canon = EXPERIMENT_ALIASES.get(tok, tok)
        spec = EXPERIMENT_SPECS.get(canon)
        if spec is None:
            valid = ", ".join(sorted(EXPERIMENT_SPECS))
            raise ValueError("unknown --experiment tag %r (valid: %s)" % (tok, valid))
        for tag in spec["expands"]:
            if tag not in seen:
                seen.add(tag)
                resolved.append(tag)
    # Audio codec precedence if multiple audio experiments are combined: ultra-audio > super-compressed-audio > aac-audio.
    if "ultra-audio" in seen:
        resolved = [t for t in resolved if t not in ("super-compressed-audio", "aac-audio")]
    elif "super-compressed-audio" in seen and "aac-audio" in seen:
        resolved = [t for t in resolved if t != "aac-audio"]
    return tuple(sorted(resolved))

def format_experiment_slug(experiments):
    """Short filesystem-safe filename suffix for an experiment tuple (empty if no experiments)."""
    if not experiments:
        return ""
    exps = set(experiments)
    if exps == set(EXPERIMENT_SPECS["all-size"]["expands"]):
        return "exp-all-size"
    return "exp-" + "+".join(sorted(exps))

def format_experiments_help():
    lines = ["Available --experiment tags (strictly opt-in; default builds stay 100% lossless):"]
    for name in sorted(EXPERIMENT_SPECS):
        lines.append("  %-24s %s" % (name, EXPERIMENT_SPECS[name]["summary"]))
    lines.append("Aliases: " + ", ".join("%s -> %s" % (k, v) for k, v in sorted(EXPERIMENT_ALIASES.items())))
    return "\n".join(lines)

def html85(data):
    return base64.b85encode(data).decode("ascii").replace("<", ".")

html85_encode = html85

# --- Base122-HTML (+14.29% UTF-8 overhead; zero C1 controls, zero 0x00/\n/\r/"/&/</\) ---
_B122_ILLEGAL = (0x00, 0x0A, 0x0D, 0x22, 0x26, 0x3C, 0x5C)
_B122_ILLEGAL_SET = frozenset(_B122_ILLEGAL)
_B122_RE = re.compile(rb'[\x00\x0a\x0d"&<\\].?', re.DOTALL)
_B122_REPL = {}
for _idx, _b in enumerate(_B122_ILLEGAL):
    _B122_REPL[bytes((_b,))] = chr(0x0100 + (7 << 7) + _b).encode("utf-8")
    for _lo in range(128):
        _B122_REPL[bytes((_b, _lo))] = chr(0x0100 + (_idx << 7) + _lo).encode("utf-8")

def _b122_sub(match, _repl=_B122_REPL):
    return _repl[match.group(0)]

def base122_html_encode(data):
    n = len(data)
    if n == 0:
        return ""
    m = (n * 8 + 6) // 7
    vals = bytearray(m)
    full = (n // 7) * 7
    j = 0
    mv = memoryview(data)
    for b0, b1, b2, b3, b4, b5, b6 in struct.iter_unpack("7B", mv[:full]):
        vals[j] = b0 >> 1
        vals[j + 1] = ((b0 & 1) << 6) | (b1 >> 2)
        vals[j + 2] = ((b1 & 3) << 5) | (b2 >> 3)
        vals[j + 3] = ((b2 & 7) << 4) | (b3 >> 4)
        vals[j + 4] = ((b3 & 15) << 3) | (b4 >> 5)
        vals[j + 5] = ((b4 & 31) << 2) | (b5 >> 6)
        vals[j + 6] = ((b5 & 63) << 1) | (b6 >> 7)
        vals[j + 7] = b6 & 127
        j += 8
    rem = n - full
    if rem:
        acc = 0
        for b in mv[full:]:
            acc = (acc << 8) | b
        acc <<= 7 - rem
        for k in range(rem, -1, -1):
            vals[j] = (acc >> (k * 7)) & 127
            j += 1
    return _B122_RE.sub(_b122_sub, bytes(vals)).decode("utf-8")

def base122_html_decode(text):
    if not text:
        return b""
    out = bytearray()
    bits = 0
    nbits = 0
    n = len(text)
    illegal = _B122_ILLEGAL
    illegal_set = _B122_ILLEGAL_SET
    for idx, ch in enumerate(text):
        c = ord(ch)
        if c < 0x80:
            if c in illegal_set:
                raise ValueError("invalid base122 payload character")
            bits = (bits << 7) | c
            nbits += 7
            if nbits >= 8:
                nbits -= 8
                out.append((bits >> nbits) & 255)
                bits &= (1 << nbits) - 1
        elif 0x0100 <= c <= 0x04FF:
            v = c - 0x0100
            tag = v >> 7
            lo = v & 127
            if tag < 7:
                bits = (bits << 14) | (illegal[tag] << 7) | lo
                nbits += 14
                nbits -= 8
                out.append((bits >> nbits) & 255)
                if nbits >= 8:
                    nbits -= 8
                    out.append((bits >> nbits) & 255)
                bits &= (1 << nbits) - 1
            else:
                if idx != n - 1:
                    raise ValueError("invalid base122 shortened marker position")
                bits = (bits << 7) | lo
                nbits += 7
                if nbits >= 8:
                    nbits -= 8
                    out.append((bits >> nbits) & 255)
                    bits &= (1 << nbits) - 1
        else:
            raise ValueError("invalid base122 payload character")
    if nbits == 7:
        raise ValueError("invalid base122 payload length")
    if nbits > 0 and bits != 0:
        raise ValueError("invalid base122 padding bits")
    return bytes(out)

# --- XML-UTF8-hybrid (+17.77% UTF-8 overhead; XML 1.0 safe, zero < & > C0/C1/DEL/surrogates) ---
_XUTF_ASCII = tuple([0x09] + [c for c in range(0x20, 0x7F) if c not in (0x26, 0x3C, 0x3E)])
assert len(_XUTF_ASCII) == 93
_XUTF_DECODE_ASCII = [-1] * 128
for _i, _c in enumerate(_XUTF_ASCII):
    _XUTF_DECODE_ASCII[_c] = _i
_XUTF_2B = tuple(chr(0x00A0 + i).encode("utf-8") for i in range(29 * 64))

def xml_utf8_encode(data):
    n = len(data)
    if n == 0:
        return ""
    out = bytearray()
    append = out.append
    extend = out.extend
    ascii_tbl = _XUTF_ASCII
    two_tbl = _XUTF_2B
    acc = 0
    nbits = 0
    full = (n // 4) * 4
    mv = memoryview(data)
    for (word,) in struct.iter_unpack(">I", mv[:full]):
        acc = (acc << 32) | word
        nbits += 32
        while nbits >= 20:
            v = (acc >> (nbits - 7)) & 127
            if v < 93:
                append(ascii_tbl[v])
                nbits -= 7
            elif v < 122:
                nbits -= 13
                extend(two_tbl[((v - 93) << 6) | ((acc >> nbits) & 63)])
            else:
                nbits -= 20
                cp = 0x0800 + (((v - 122) << 13) | ((acc >> nbits) & 8191))
                extend((0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63)))
        acc &= (1 << nbits) - 1
    for b in mv[full:]:
        acc = (acc << 8) | b
        nbits += 8
        while nbits >= 20:
            v = (acc >> (nbits - 7)) & 127
            if v < 93:
                append(ascii_tbl[v])
                nbits -= 7
            elif v < 122:
                nbits -= 13
                extend(two_tbl[((v - 93) << 6) | ((acc >> nbits) & 63)])
            else:
                nbits -= 20
                cp = 0x0800 + (((v - 122) << 13) | ((acc >> nbits) & 8191))
                extend((0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63)))
        acc &= (1 << nbits) - 1
    while nbits >= 7:
        v = (acc >> (nbits - 7)) & 127
        if v < 93:
            append(ascii_tbl[v])
            nbits -= 7
            acc &= (1 << nbits) - 1
        elif v < 122 and nbits >= 13:
            nbits -= 13
            extend(two_tbl[((v - 93) << 6) | ((acc >> nbits) & 63)])
            acc &= (1 << nbits) - 1
        else:
            break
    while nbits >= 8:
        nbits -= 8
        cp = 0xC800 + ((acc >> nbits) & 255)
        extend((0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63)))
        acc &= (1 << nbits) - 1
    if nbits > 0:
        cp = 0xC900 + ((nbits - 1) << 7) + acc
        extend((0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63)))
    return out.decode("utf-8")

def xml_utf8_decode(text):
    if not text:
        return b""
    out = bytearray()
    bits = 0
    nbits = 0
    tbl = _XUTF_DECODE_ASCII
    n = len(text)
    for idx, ch in enumerate(text):
        c = ord(ch)
        if c < 128:
            v = tbl[c]
            if v < 0:
                raise ValueError("invalid xml-utf8 payload character")
            bits = (bits << 7) | v
            nbits += 7
            if nbits >= 8:
                nbits -= 8
                out.append((bits >> nbits) & 255)
                bits &= (1 << nbits) - 1
        elif 0x00A0 <= c <= 0x07DF:
            d2 = c - 0x00A0
            v2 = ((93 + (d2 >> 6)) << 6) | (d2 & 63)
            bits = (bits << 13) | v2
            nbits += 13
            nbits -= 8
            out.append((bits >> nbits) & 255)
            if nbits >= 8:
                nbits -= 8
                out.append((bits >> nbits) & 255)
            bits &= (1 << nbits) - 1
        elif 0x0800 <= c <= 0xC7FF:
            d3 = c - 0x0800
            v3 = ((122 + (d3 >> 13)) << 13) | (d3 & 8191)
            bits = (bits << 20) | v3
            nbits += 20
            nbits -= 8
            out.append((bits >> nbits) & 255)
            nbits -= 8
            out.append((bits >> nbits) & 255)
            if nbits >= 8:
                nbits -= 8
                out.append((bits >> nbits) & 255)
            bits &= (1 << nbits) - 1
        elif 0xC800 <= c <= 0xC8FF:
            bits = (bits << 8) | (c - 0xC800)
            nbits += 8
            nbits -= 8
            out.append((bits >> nbits) & 255)
            bits &= (1 << nbits) - 1
        elif 0xC900 <= c <= 0xCC7F:
            dt = c - 0xC900
            k = (dt >> 7) + 1
            vt = dt & 127
            if vt >= (1 << k) or idx != n - 1:
                raise ValueError("invalid xml-utf8 tail character")
            bits = (bits << k) | vt
            nbits += k
            if nbits >= 8:
                nbits -= 8
                out.append((bits >> nbits) & 255)
                bits &= (1 << nbits) - 1
        else:
            raise ValueError("invalid xml-utf8 payload character")
    if nbits != 0:
        raise ValueError("invalid xml-utf8 payload length")
    return bytes(out)

# --- Win1252-HTML (+1.18% overhead; file:// HTML with <meta charset="windows-1252">) ---
# Exact WHATWG windows-1252 C1 table (0x80..0x9F); all other bytes 0x00..0xFF map 1:1.
_W1252_C1 = (
    0x20AC, 0x0081, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021,
    0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0x008D, 0x017D, 0x008F,
    0x0090, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014,
    0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0x009D, 0x017E, 0x0178,
)
_W1252_LATIN1_TO_STR = {0x80 + _i: _cp for _i, _cp in enumerate(_W1252_C1) if _cp != 0x80 + _i}
_W1252_HIGH_TO_LATIN1 = {_cp: 0x80 + _i for _i, _cp in enumerate(_W1252_C1) if _cp != 0x80 + _i}
_W1252_FORBIDDEN_C1_RE = re.compile(
    "[" + "".join(chr(0x80 + _i) for _i, _cp in enumerate(_W1252_C1) if _cp != 0x80 + _i) + "]"
)
_W1252_ENC_RE = re.compile(rb'[\x00\x0d\\]|<(?=[/!]|$)')
_W1252_ENC_REPL = {b'\x00': b'\\0', b'\x0d': b'\\r', b'\\': b'\\\\', b'<': b'\\L'}
_W1252_DEC_RE = re.compile(rb'\\(.?)', re.DOTALL)
_W1252_DEC_REPL = {b'0': b'\x00', b'r': b'\x0d', b'\\': b'\\', b'L': b'<'}

def _w1252_enc_sub(match, _repl=_W1252_ENC_REPL):
    return _repl[match.group(0)]

def _w1252_dec_sub(match, _repl=_W1252_DEC_REPL):
    out = _repl.get(match.group(1))
    if out is None:
        raise ValueError("invalid win1252 escape sequence")
    return out

def win1252_bytes_to_str(data):
    """Decode raw bytes using the exact WHATWG windows-1252 256-entry mapping."""
    return data.decode("latin1").translate(_W1252_LATIN1_TO_STR)

def win1252_str_to_bytes(text):
    """Encode WHATWG windows-1252 decoded text back to raw bytes, rejecting U+FFFD and invalid chars."""
    if "\ufffd" in text:
        raise ValueError("win1252 payload corrupted (U+FFFD found: decoded as UTF-8 instead of windows-1252)")
    if _W1252_FORBIDDEN_C1_RE.search(text):
        raise ValueError("invalid win1252 payload character (unmapped C1 code point)")
    try:
        return text.translate(_W1252_HIGH_TO_LATIN1).encode("latin1")
    except UnicodeEncodeError as err:
        raise ValueError("invalid win1252 payload character") from err

def win1252_html_encode(data):
    """Encode arbitrary binary bytes into raw windows-1252 HTML <script> bytes (+1.18% overhead)."""
    if not data:
        return b""
    return _W1252_ENC_RE.sub(_w1252_enc_sub, bytes(data))

def win1252_html_decode(payload):
    """Decode a win1252 HTML payload from either raw bytes or WHATWG windows-1252 decoded text."""
    if not payload:
        return b""
    raw = win1252_str_to_bytes(payload) if isinstance(payload, str) else bytes(payload)
    if b"\x00" in raw or b"\x0d" in raw:
        raise ValueError("invalid raw NUL or CR in win1252 payload")
    return _W1252_DEC_RE.sub(_w1252_dec_sub, raw)

# --- UTF-8 Optimal Range Codecs ---
# uutf  (HTML5 <script>): +12.17% UTF-8 overhead; zero \0/\r/</>/C1/surrogates/nonchars (no </script, <!--, ]]>)
# xutf2 (XML 1.0 strict): +16.90% UTF-8 overhead; zero </>/&/C0(except \t\n)/C1/DEL/surrogates/nonchars (expat-safe)
_UUTF_M = 1 << 24
_UUTF_TOP = 1 << 40
_UUTF_BOT = 1 << 32
_UUTF_MASK40 = _UUTF_TOP - 1
_UUTF_CARRY_LIM = 0xFF << 32

_UUTF_ASCII = tuple(c for c in range(1, 128) if c not in (0x0D, 0x3C, 0x3E))
assert len(_UUTF_ASCII) == 124
_UUTF_DECODE_ASCII = [-1] * 128
for _i, _c in enumerate(_UUTF_ASCII):
    _UUTF_DECODE_ASCII[_c] = _i
_UUTF_SPEC = (124, 1888, 61416, 119356, 852, 6, _UUTF_ASCII, _UUTF_DECODE_ASCII)
assert 124 * 119356 + 1888 * 852 + 61416 * 6 == _UUTF_M

_XUTF2_ASCII = tuple([0x09, 0x0A] + [c for c in range(0x20, 0x7F) if c not in (0x26, 0x3C, 0x3E)])
assert len(_XUTF2_ASCII) == 94
_XUTF2_DECODE_ASCII = [-1] * 128
for _i, _c in enumerate(_XUTF2_ASCII):
    _XUTF2_DECODE_ASCII[_c] = _i
_XUTF2_SPEC = (94, 1888, 61400, 145828, 1268, 11, _XUTF2_ASCII, _XUTF2_DECODE_ASCII)
assert 94 * 145828 + 1888 * 1268 + 61400 * 11 == _UUTF_M

_UUTF_C_SRC = r"""
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>

typedef struct {
    int n1, n2, n3;
    uint32_t f1, f2, f3, b1, b2;
    uint8_t ascii[128];
} Spec;

static void init_spec(Spec *s, int mode) {
    int k = 0;
    if (mode == 0) {
        for (int c = 1; c < 128; c++) {
            if (c == 0x0D || c == 0x3C || c == 0x3E) continue;
            s->ascii[k++] = (uint8_t)c;
        }
        s->n1 = 124; s->n2 = 1888; s->n3 = 61416;
        s->f1 = 119356; s->f2 = 852; s->f3 = 6;
    } else {
        s->ascii[k++] = 0x09;
        s->ascii[k++] = 0x0A;
        for (int c = 0x20; c <= 0x7E; c++) {
            if (c == 0x26 || c == 0x3C || c == 0x3E) continue;
            s->ascii[k++] = (uint8_t)c;
        }
        s->n1 = 94; s->n2 = 1888; s->n3 = 61400;
        s->f1 = 145828; s->f2 = 1268; s->f3 = 11;
    }
    s->b1 = (uint32_t)s->n1 * s->f1;
    s->b2 = s->b1 + (uint32_t)s->n2 * s->f2;
}

static inline void emit_utf8(uint8_t **p, uint32_t cp) {
    uint8_t *o = *p;
    if (cp < 0x80u) { *o++ = (uint8_t)cp; }
    else if (cp < 0x800u) { *o++ = (uint8_t)(0xC0u | (cp >> 6)); *o++ = (uint8_t)(0x80u | (cp & 63u)); }
    else { *o++ = (uint8_t)(0xE0u | (cp >> 12)); *o++ = (uint8_t)(0x80u | ((cp >> 6) & 63u)); *o++ = (uint8_t)(0x80u | (cp & 63u)); }
    *p = o;
}

static size_t encode_buf(int mode, const uint8_t *in, size_t in_len, uint8_t *out) {
    Spec s;
    init_spec(&s, mode);
    uint8_t *op = out;
    uint64_t lv = (uint64_t)in_len;
    uint8_t hdr[5];
    for (int i = 4; i >= 0; i--) {
        hdr[i] = s.ascii[lv % (uint64_t)s.n1];
        lv /= (uint64_t)s.n1;
    }
    memcpy(op, hdr, 5); op += 5;
    if (in_len == 0) return 5;

    const uint64_t TOP = 1ULL << 40;
    const uint64_t BOT = 1ULL << 32;
    const uint64_t MASK40 = TOP - 1;
    const uint64_t CARRY_LIM = 0xFFULL << 32;

    size_t rpos = 0;
    uint64_t code = 0;
    for (int i = 0; i < 5; i++) {
        uint8_t b = (rpos < in_len) ? in[rpos] : (rpos == in_len ? 0x80u : 0x00u);
        rpos++;
        code = (code << 8) | b;
    }
    uint64_t range = TOP;
    uint64_t elow = 0;
    uint32_t ecache_sz = 1;
    size_t finalized = 0;
    int started = 0;

    while (finalized < in_len) {
        uint64_t step = range >> 24;
        uint64_t val = code / step;
        if (val >= (1ULL << 24)) val = (1ULL << 24) - 1;
        uint32_t v = (uint32_t)val;
        uint32_t start, freq, cp;
        if (v < s.b1) {
            uint32_t idx = v / s.f1;
            start = idx * s.f1;
            freq = s.f1;
            cp = s.ascii[idx];
        } else if (v < s.b2) {
            uint32_t idx = (v - s.b1) / s.f2;
            start = s.b1 + idx * s.f2;
            freq = s.f2;
            cp = 0x00A0u + idx;
        } else {
            uint32_t idx = (v - s.b2) / s.f3;
            if ((int)idx >= s.n3) idx = (uint32_t)(s.n3 - 1);
            start = s.b2 + idx * s.f3;
            freq = s.f3;
            cp = 0x0800u + idx;
            if (cp >= 0xD800u) cp += 0x0800u;
        }
        emit_utf8(&op, cp);

        uint64_t delta = (uint64_t)start * step;
        code -= delta;
        elow += delta;
        if (start + freq == (1u << 24)) range -= delta;
        else range = (uint64_t)freq * step;

        while (range < BOT) {
            uint8_t b = (rpos < in_len) ? in[rpos] : (rpos == in_len ? 0x80u : 0x00u);
            rpos++;
            code = ((code << 8) | b) & MASK40;
            range <<= 8;
            if ((elow & MASK40) < CARRY_LIM || (elow >> 40) != 0) {
                if (started) finalized += ecache_sz;
                else { started = 1; if (ecache_sz > 1) finalized += (ecache_sz - 1); }
                ecache_sz = 1;
            } else {
                ecache_sz++;
            }
            elow = (elow & (BOT - 1)) << 8;
        }
    }
    return (size_t)(op - out);
}

static int decode_buf(int mode, const uint8_t *in, size_t in_len, uint8_t **out_ptr, size_t *out_len_ptr) {
    Spec s;
    init_spec(&s, mode);
    int8_t dec_ascii[128];
    for (int i = 0; i < 128; i++) dec_ascii[i] = -1;
    for (int i = 0; i < s.n1; i++) dec_ascii[s.ascii[i]] = (int8_t)i;
    if (in_len < 5) return -1;
    uint64_t out_len = 0;
    for (int i = 0; i < 5; i++) {
        uint8_t c = in[i];
        int d = (c < 128) ? dec_ascii[c] : -1;
        if (d < 0) return -1;
        out_len = out_len * (uint64_t)s.n1 + (uint64_t)d;
    }
    if (out_len > 0xFFFFFFFFULL) return -1;
    if (out_len == 0) {
        if (in_len != 5) return -1;
        *out_ptr = (uint8_t *)malloc(1);
        *out_len_ptr = 0;
        return 0;
    }
    uint8_t *out = (uint8_t *)malloc((size_t)out_len);
    if (!out) return -2;
    size_t w = 0, pos = 5;
    uint64_t low = 0, range = TOP;
    uint32_t cache = 0, cache_sz = 1;
    int started = 0;

    while (pos < in_len) {
        uint32_t cp;
        uint8_t b0 = in[pos++];
        if (b0 < 0x80u) {
            cp = b0;
        } else if ((b0 & 0xE0u) == 0xC0u) {
            if (pos >= in_len) { free(out); return -1; }
            uint8_t b1 = in[pos++];
            if ((b1 & 0xC0u) != 0x80u) { free(out); return -1; }
            cp = ((uint32_t)(b0 & 0x1Fu) << 6) | (uint32_t)(b1 & 0x3Fu);
            if (cp < 0x80u) { free(out); return -1; }
        } else if ((b0 & 0xF0u) == 0xE0u) {
            if (pos + 1 >= in_len) { free(out); return -1; }
            uint8_t b1 = in[pos++], b2 = in[pos++];
            if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u) { free(out); return -1; }
            cp = ((uint32_t)(b0 & 0x0Fu) << 12) | ((uint32_t)(b1 & 0x3Fu) << 6) | (uint32_t)(b2 & 0x3Fu);
            if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) { free(out); return -1; }
        } else {
            free(out); return -1;
        }
        uint32_t start, freq;
        if (cp < 128u) {
            int idx = dec_ascii[cp];
            if (idx < 0) { free(out); return -1; }
            start = (uint32_t)idx * s.f1;
            freq = s.f1;
        } else if (cp >= 0x00A0u && cp <= 0x07FFu) {
            start = s.b1 + (cp - 0x00A0u) * s.f2;
            freq = s.f2;
        } else if ((cp >= 0x0800u && cp <= 0xD7FFu) || (cp >= 0xE000u && cp <= 0xFFFDu)) {
            uint32_t idx = (cp < 0xD800u) ? (cp - 0x0800u) : (cp - 0x1000u);
            if ((int)idx >= s.n3) { free(out); return -1; }
            start = s.b2 + idx * s.f3;
            freq = s.f3;
        } else {
            free(out); return -1;
        }
        uint64_t step = range >> 24;
        uint64_t delta = (uint64_t)start * step;
        low += delta;
        if (start + freq == (1u << 24)) range -= delta;
        else range = (uint64_t)freq * step;
        while (range < BOT) {
            if (low < CARRY_LIM || low >= TOP) {
                uint32_t carry = (low >= TOP) ? 1u : 0u;
                if (carry) low -= TOP;
                uint8_t fill = (uint8_t)((0xFFu + carry) & 0xFFu);
                if (started) {
                    if (w < out_len) out[w++] = (uint8_t)((cache + carry) & 0xFFu);
                    cache_sz--;
                    while (cache_sz > 0) { if (w < out_len) out[w++] = fill; cache_sz--; }
                } else {
                    started = 1;
                    cache_sz--;
                    while (cache_sz > 0) { if (w < out_len) out[w++] = fill; cache_sz--; }
                }
                cache = (uint32_t)(low >> 32);
                cache_sz = 1;
            } else {
                cache_sz++;
            }
            low = (low & (BOT - 1)) << 8;
            range <<= 8;
        }
    }
    for (int i = 0; i < 5; i++) {
        if (low < CARRY_LIM || low >= TOP) {
            uint32_t carry = (low >= TOP) ? 1u : 0u;
            if (carry) low -= TOP;
            uint8_t fill = (uint8_t)((0xFFu + carry) & 0xFFu);
            if (started) {
                if (w < out_len) out[w++] = (uint8_t)((cache + carry) & 0xFFu);
                cache_sz--;
                while (cache_sz > 0) { if (w < out_len) out[w++] = fill; cache_sz--; }
            } else {
                started = 1;
                cache_sz--;
                while (cache_sz > 0) { if (w < out_len) out[w++] = fill; cache_sz--; }
            }
            cache = (uint32_t)(low >> 32);
            cache_sz = 1;
        } else {
            cache_sz++;
        }
        low = (low & (BOT - 1)) << 8;
    }
    if (w != out_len) { free(out); return -1; }
    *out_ptr = out;
    *out_len_ptr = (size_t)out_len;
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 4) return 1;
    int mode = atoi(argv[1]);
    FILE *fi = fopen(argv[2], "rb");
    if (!fi) return 2;
    fseek(fi, 0, SEEK_END); long sz = ftell(fi); fseek(fi, 0, SEEK_SET);
    if (sz < 0) { fclose(fi); return 2; }
    size_t n = (size_t)sz;
    uint8_t *in = (uint8_t *)malloc(n ? n : 1);
    if (!in || (n && fread(in, 1, n, fi) != n)) { free(in); fclose(fi); return 3; }
    fclose(fi);
    uint8_t *out = NULL;
    size_t olen = 0;
    if (mode >= 2) {
        if (decode_buf(mode - 2, in, n, &out, &olen) != 0) { free(in); return 6; }
    } else {
        out = (uint8_t *)malloc(n + (n >> 2) + 128);
        if (!out) { free(in); return 4; }
        olen = encode_buf(mode, in, n, out);
    }
    FILE *fo = fopen(argv[3], "wb");
    if (!fo || (olen && fwrite(out, 1, olen, fo) != olen)) { if (fo) fclose(fo); free(in); free(out); return 5; }
    fclose(fo);
    free(in); free(out);
    return 0;
}
"""

_UUTF_NATIVE_CACHE = {}

def _find_zig_for_uutf(zig=None):
    cands = [
        zig,
        os.environ.get("ZIG"),
        shutil.which("zig"),
        os.path.join(os.path.expanduser("~"), "Tools", "zig-0.16.0", "zig.exe" if os.name == "nt" else "zig"),
    ]
    for c in cands:
        if not c:
            continue
        r = shutil.which(c) or c
        if os.path.isfile(r):
            return r
    return None

def _get_uutf_native_encoder(zig=None):
    zig_bin = _find_zig_for_uutf(zig)
    if not zig_bin:
        return None
    if zig_bin in _UUTF_NATIVE_CACHE:
        return _UUTF_NATIVE_CACHE[zig_bin]
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    build_dir = os.path.join(repo, "build", "uutf_codec")
    os.makedirs(build_dir, exist_ok=True)
    tag = hashlib.sha256(_UUTF_C_SRC.encode("utf-8")).hexdigest()[:16]
    ext = ".exe" if os.name == "nt" else ""
    exe = os.path.join(build_dir, "uutf_enc_%s%s" % (tag, ext))
    if not os.path.isfile(exe):
        with tempfile.TemporaryDirectory(prefix="uutf-cc-") as td:
            src_p = os.path.join(td, "uutf_enc.c")
            tmp_exe = exe + ".%d.tmp" % os.getpid() + ext
            with open(src_p, "w", encoding="utf-8", newline="\n") as f:
                f.write(_UUTF_C_SRC)
            try:
                subprocess.run([zig_bin, "cc", "-O3", src_p, "-o", tmp_exe], check=True, timeout=60,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                os.replace(tmp_exe, exe)
            except (OSError, subprocess.SubprocessError):
                if os.path.exists(tmp_exe):
                    try:
                        os.unlink(tmp_exe)
                    except OSError:
                        pass
                _UUTF_NATIVE_CACHE[zig_bin] = None
                return None
    _UUTF_NATIVE_CACHE[zig_bin] = exe
    return exe

def _range_utf8_encode_py(data, spec):
    n1, n2, n3, f1, f2, f3, ascii_tbl, _ = spec
    in_len = len(data)
    if in_len > 0xFFFFFFFF:
        raise ValueError("payload exceeds 4 GiB")
    out = bytearray()
    lv = in_len
    hdr = [0] * 5
    for i in range(4, -1, -1):
        hdr[i] = ascii_tbl[lv % n1]
        lv //= n1
    out.extend(hdr)
    if in_len == 0:
        return out.decode("ascii")
    b1 = n1 * f1
    b2 = b1 + n2 * f2
    TOP = _UUTF_TOP
    BOT = _UUTF_BOT
    MASK40 = _UUTF_MASK40
    CARRY_LIM = _UUTF_CARRY_LIM
    M = _UUTF_M
    rpos = 0
    code = 0
    for _ in range(5):
        b = data[rpos] if rpos < in_len else (0x80 if rpos == in_len else 0)
        rpos += 1
        code = (code << 8) | b
    rng = TOP
    elow = 0
    ecache_sz = 1
    finalized = 0
    started = False
    append = out.append
    extend = out.extend
    while finalized < in_len:
        step = rng >> 24
        v = code // step
        if v >= M:
            v = M - 1
        if v < b1:
            idx = v // f1
            start = idx * f1
            freq = f1
            append(ascii_tbl[idx])
        elif v < b2:
            idx = (v - b1) // f2
            start = b1 + idx * f2
            freq = f2
            cp = 0x00A0 + idx
            extend((0xC0 | (cp >> 6), 0x80 | (cp & 63)))
        else:
            idx = (v - b2) // f3
            if idx >= n3:
                idx = n3 - 1
            start = b2 + idx * f3
            freq = f3
            cp = 0x0800 + idx
            if cp >= 0xD800:
                cp += 0x0800
            extend((0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63)))
        delta = start * step
        code -= delta
        elow += delta
        if start + freq == M:
            rng -= delta
        else:
            rng = freq * step
        while rng < BOT:
            b = data[rpos] if rpos < in_len else (0x80 if rpos == in_len else 0)
            rpos += 1
            code = ((code << 8) | b) & MASK40
            rng <<= 8
            if (elow & MASK40) < CARRY_LIM or (elow >> 40) != 0:
                if started:
                    finalized += ecache_sz
                else:
                    started = True
                    if ecache_sz > 1:
                        finalized += ecache_sz - 1
                ecache_sz = 1
            else:
                ecache_sz += 1
            elow = (elow & (BOT - 1)) << 8
    return out.decode("utf-8")

def _range_utf8_encode(data, mode, spec, zig=None):
    data = bytes(data)
    if len(data) >= 65536:
        exe = _get_uutf_native_encoder(zig)
        if exe:
            with tempfile.TemporaryDirectory(prefix="uutf-run-") as td:
                ip = os.path.join(td, "in.bin")
                op = os.path.join(td, "out.txt")
                with open(ip, "wb") as f:
                    f.write(data)
                subprocess.run([exe, str(mode), ip, op], check=True, timeout=120)
                with open(op, "rb") as f:
                    return f.read().decode("utf-8")
    return _range_utf8_encode_py(data, spec)

def _range_utf8_decode(text, spec):
    n1, n2, n3, f1, f2, f3, _, dec_ascii = spec
    tlen = len(text)
    if tlen < 5:
        raise ValueError("truncated range-utf8 payload header")
    out_len = 0
    for i in range(5):
        c = ord(text[i])
        d = dec_ascii[c] if c < 128 else -1
        if d < 0:
            raise ValueError("invalid range-utf8 payload header character")
        out_len = out_len * n1 + d
    if out_len > 0xFFFFFFFF:
        raise ValueError("range-utf8 payload length overflow")
    if out_len == 0:
        if tlen != 5:
            raise ValueError("trailing range-utf8 bytes after empty payload")
        return b""
    b1 = n1 * f1
    b2 = b1 + n2 * f2
    TOP = _UUTF_TOP
    BOT = _UUTF_BOT
    CARRY_LIM = _UUTF_CARRY_LIM
    M = _UUTF_M
    out = bytearray(out_len)
    w = 0
    low = 0
    rng = TOP
    cache = 0
    cache_sz = 1
    started = False
    for p in range(5, tlen):
        c = ord(text[p])
        if c < 128:
            idx = dec_ascii[c]
            if idx < 0:
                raise ValueError("invalid range-utf8 ASCII character")
            start = idx * f1
            freq = f1
        elif 0x00A0 <= c <= 0x07FF:
            start = b1 + (c - 0x00A0) * f2
            freq = f2
        elif (0x0800 <= c <= 0xD7FF) or (0xE000 <= c <= 0xFFFD):
            idx = (c - 0x0800) if c < 0xD800 else (c - 0x1000)
            if idx >= n3:
                raise ValueError("invalid range-utf8 3-byte character")
            start = b2 + idx * f3
            freq = f3
        else:
            raise ValueError("invalid range-utf8 character")
        step = rng >> 24
        delta = start * step
        low += delta
        rng = (rng - delta) if (start + freq == M) else (freq * step)
        while rng < BOT:
            if low < CARRY_LIM or low >= TOP:
                carry = 1 if low >= TOP else 0
                if carry:
                    low -= TOP
                if started:
                    if w < out_len:
                        out[w] = (cache + carry) & 255
                        w += 1
                    fill = (0xFF + carry) & 255
                    cache_sz -= 1
                    while cache_sz > 0:
                        if w < out_len:
                            out[w] = fill
                            w += 1
                        cache_sz -= 1
                else:
                    started = True
                    fill = (0xFF + carry) & 255
                    cache_sz -= 1
                    while cache_sz > 0:
                        if w < out_len:
                            out[w] = fill
                            w += 1
                        cache_sz -= 1
                cache = low >> 32
                cache_sz = 1
            else:
                cache_sz += 1
            low = (low & (BOT - 1)) << 8
            rng <<= 8
    for _ in range(5):
        if low < CARRY_LIM or low >= TOP:
            carry = 1 if low >= TOP else 0
            if carry:
                low -= TOP
            if started:
                if w < out_len:
                    out[w] = (cache + carry) & 255
                    w += 1
                fill = (0xFF + carry) & 255
                cache_sz -= 1
                while cache_sz > 0:
                    if w < out_len:
                        out[w] = fill
                        w += 1
                    cache_sz -= 1
            else:
                started = True
                fill = (0xFF + carry) & 255
                cache_sz -= 1
                while cache_sz > 0:
                    if w < out_len:
                        out[w] = fill
                        w += 1
                    cache_sz -= 1
            cache = low >> 32
            cache_sz = 1
        else:
            cache_sz += 1
        low = (low & (BOT - 1)) << 8
    if w != out_len:
        raise ValueError("truncated range-utf8 payload (%d != %d)" % (w, out_len))
    return bytes(out)

def _range_utf8_decode_native(text_bytes, mode, zig=None):
    exe = _get_uutf_native_encoder(zig)
    if not exe:
        return None
    with tempfile.TemporaryDirectory(prefix="uutf-dec-") as td:
        in_p = os.path.join(td, "in.txt")
        out_p = os.path.join(td, "out.bin")
        with open(in_p, "wb") as f:
            f.write(text_bytes)
        proc = subprocess.run([exe, str(mode + 2), in_p, out_p],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if proc.returncode != 0:
            raise ValueError("invalid range-utf8 payload (native decoder rc=%d)" % proc.returncode)
        with open(out_p, "rb") as f:
            return f.read()

def uutf_html_encode(data, zig=None):
    """Encode binary bytes into UTF-8 HTML5 <script> text (+12.17% overhead; zero NUL/CR/</>/C1/surrogates)."""
    return _range_utf8_encode(data, 0, _UUTF_SPEC, zig=zig)

def uutf_html_decode(text, zig=None):
    """Decode uutf HTML5 payload back to exact raw bytes."""
    if len(text) >= 65536:
        raw_t = text.encode("utf-8") if isinstance(text, str) else bytes(text)
        nat = _range_utf8_decode_native(raw_t, 0, zig=zig)
        if nat is not None:
            return nat
    if isinstance(text, (bytes, bytearray)):
        text = text.decode("utf-8")
    return _range_utf8_decode(text, _UUTF_SPEC)

def xutf2_xml_encode(data, zig=None):
    """Encode binary bytes into strict XML 1.0 UTF-8 text (+16.90% overhead; expat-safe)."""
    return _range_utf8_encode(data, 1, _XUTF2_SPEC, zig=zig)

def xutf2_xml_decode(text, zig=None):
    """Decode xutf2 XML 1.0 payload back to exact raw bytes."""
    if len(text) >= 65536:
        raw_t = text.encode("utf-8") if isinstance(text, str) else bytes(text)
        nat = _range_utf8_decode_native(raw_t, 1, zig=zig)
        if nat is not None:
            return nat
    if isinstance(text, (bytes, bytearray)):
        text = text.decode("utf-8")
    return _range_utf8_decode(text, _XUTF2_SPEC)

# --- uutf4 (HTML5 1-4 byte state-safe UTF-8, 1.11766x) & xutf3 (XHTML CDATA 1-4 byte state-safe UTF-8, 1.16014x) ---
def _build_uutf4_spec(mode):
    if mode == 0:
        ascii_tbl = [c for c in range(1, 128) if c not in (0x0D, 0x3C, 0x5D, 0x3E, 0x2F, 0x21)]
        ascii_tbl.extend([0x3C, 0x5D, 0x3E, 0x2F, 0x21])  # '<', ']', '>', '/', '!'
        n1, n4 = 126, 1048576
        f1, f2, f3, f4 = 7515665, 52643, 367, 3
    else:
        ascii_tbl = [0x09, 0x0A] + [c for c in range(0x20, 0x80) if c not in (0x3C, 0x5D, 0x3E, 0x2F, 0x21)]
        ascii_tbl.extend([0x3C, 0x5D, 0x3E, 0x2F, 0x21])  # '<', ']', '>', '/', '!'
        n1, n4 = 98, 1048574
        f1, f2, f3, f4 = 9020817, 75721, 636, 5
    dec = [-1] * 128
    for i, c in enumerate(ascii_tbl):
        dec[c] = i
    b1 = n1 * f1
    b2 = b1 + 1920 * f2
    b3 = b2 + 61438 * f3
    tot = b3 + n4 * f4  # 1 << 30
    return (mode, n1, n4, f1, f2, f3, f4, b1, b2, b3, tot, tuple(ascii_tbl), tuple(dec))

_UUTF4_SPEC = _build_uutf4_spec(0)
_XUTF3_SPEC = _build_uutf4_spec(1)
_UUTF4_NATIVE_CACHE = {}

_UUTF4_CLI_MAIN_C = r"""
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
size_t u4_encode_buf(int mode, const uint8_t *in, size_t in_len, uint8_t *out);
int u4_decode_buf(int mode, const uint8_t *in, size_t in_len, uint8_t *out, size_t max_out, size_t *out_len_ptr);
int main(int argc, char **argv) {
    if (argc != 4) return 2;
    int op = atoi(argv[1]);
    FILE *fi = fopen(argv[2], "rb");
    if (!fi) return 3;
    fseek(fi, 0, SEEK_END);
    long fl = ftell(fi);
    if (fl < 0) { fclose(fi); return 4; }
    size_t n = (size_t)fl;
    fseek(fi, 0, SEEK_SET);
    uint8_t *in = (uint8_t *)malloc(n ? n : 1);
    if (!in) { fclose(fi); return 5; }
    if (n && fread(in, 1, n, fi) != n) { free(in); fclose(fi); return 6; }
    fclose(fi);
    FILE *fo = fopen(argv[3], "wb");
    if (!fo) { free(in); return 7; }
    if (op == 0 || op == 1) {
        size_t cap = n + (n >> 2) + 64;
        uint8_t *out = (uint8_t *)malloc(cap);
        if (!out) { free(in); fclose(fo); return 8; }
        size_t on = u4_encode_buf(op, in, n, out);
        int ok = (on == 0 || fwrite(out, 1, on, fo) == on);
        free(out); free(in); fclose(fo);
        return ok ? 0 : 9;
    } else if (op == 2 || op == 3) {
        int mode = op - 2;
        size_t cap = n + 64;
        uint8_t *out = (uint8_t *)malloc(cap);
        if (!out) { free(in); fclose(fo); return 10; }
        size_t olen = 0;
        int rc = u4_decode_buf(mode, in, n, out, cap, &olen);
        int ok = (rc == 0) && (olen == 0 || fwrite(out, 1, olen, fo) == olen);
        free(out); free(in); fclose(fo);
        return ok ? 0 : (rc ? 20 - rc : 11);
    }
    free(in); fclose(fo);
    return 12;
}
"""

def _get_uutf4_native_codec(zig=None):
    zig_bin = _find_zig_for_uutf(zig)
    if not zig_bin:
        return None
    if zig_bin in _UUTF4_NATIVE_CACHE:
        return _UUTF4_NATIVE_CACHE[zig_bin]
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    u4_c = os.path.join(repo, "scripts", "uutf4.c")
    if not os.path.isfile(u4_c):
        _UUTF4_NATIVE_CACHE[zig_bin] = None
        return None
    with open(u4_c, "rb") as f:
        c_bytes = f.read()
    build_dir = os.path.join(repo, "build", "uutf_codec")
    os.makedirs(build_dir, exist_ok=True)
    tag = io_utils.bytes_sha256(io_utils.json_bytes([
        io_utils.bytes_sha256(c_bytes), _UUTF4_CLI_MAIN_C, "-O3", artifacts.executable(zig_bin),
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe = os.path.join(build_dir, "uutf4_codec_%s%s" % (tag, ext))
    if not os.path.isfile(exe):
        with tempfile.TemporaryDirectory(prefix="uutf4-cc-") as td:
            main_p = os.path.join(td, "main.c")
            tmp_exe = exe + ".%d.tmp" % os.getpid() + ext
            with open(main_p, "w", encoding="utf-8", newline="\n") as f:
                f.write(_UUTF4_CLI_MAIN_C)
            try:
                subprocess.run([zig_bin, "cc", "-O3", u4_c, main_p, "-o", tmp_exe], check=True, timeout=60,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                os.replace(tmp_exe, exe)
            except (OSError, subprocess.SubprocessError):
                if os.path.exists(tmp_exe):
                    try:
                        os.unlink(tmp_exe)
                    except OSError:
                        pass
                _UUTF4_NATIVE_CACHE[zig_bin] = None
                return None
    _UUTF4_NATIVE_CACHE[zig_bin] = exe
    return exe

def _u4_tail_forbid(mode, prev2, prev1):
    if prev1 == 0x3C:
        return 3
    if prev2 == 0x5D and prev1 == 0x5D:
        return 3
    return 0

def _uutf4_encode_py(data, spec):
    mode, n1, n4, f1, f2, f3, f4, b1, b2, b3, tot, ascii_tbl, _ = spec
    in_len = len(data)
    if in_len > 0x7FFFFFFF:
        raise ValueError("payload exceeds 2 GiB")
    hdr_base = n1 - 5
    lv = in_len
    hdr = [0] * 5
    for i in range(4, -1, -1):
        hdr[i] = ascii_tbl[lv % hdr_base]
        lv //= hdr_base
    out = bytearray(hdr)
    if in_len == 0:
        return out.decode("ascii")
    TOP = 1 << 56
    BOT = 1 << 48
    MASK = TOP - 1
    CARRY = 0xFF << 48
    rpos = 0
    code = 0
    for _ in range(7):
        b = data[rpos] if rpos < in_len else (0x80 if rpos == in_len else 0)
        rpos += 1
        code = (code << 8) | b
    rng = TOP
    elow = 0
    ecache = 1
    finalized = 0
    started = False
    prev2 = 0
    prev1 = hdr[4]
    while finalized < in_len:
        fb = _u4_tail_forbid(mode, prev2, prev1)
        cut = fb * f1
        cur_tot = tot - cut
        cb1 = b1 - cut
        cb2 = b2 - cut
        cb3 = b3 - cut
        step = (rng >> 30) if fb == 0 else (rng // cur_tot)
        v = code // step
        if v >= cur_tot:
            v = cur_tot - 1
        if v < cb1:
            idx = v // f1
            start = idx * f1
            freq = f1
            cp = ascii_tbl[idx]
            out.append(cp)
        elif v < cb2:
            idx = (v - cb1) // f2
            start = cb1 + idx * f2
            freq = f2
            cp = 0x0080 + idx
            out.append(0xC0 | (cp >> 6))
            out.append(0x80 | (cp & 63))
        elif v < cb3:
            idx = (v - cb2) // f3
            start = cb2 + idx * f3
            freq = f3
            cp = 0x0800 + idx
            if cp >= 0xD800:
                cp += 0x0800
            out.append(0xE0 | (cp >> 12))
            out.append(0x80 | ((cp >> 6) & 63))
            out.append(0x80 | (cp & 63))
        else:
            idx = (v - cb3) // f4
            if idx >= n4:
                idx = n4 - 1
            start = cb3 + idx * f4
            freq = f4
            cp = 0x10000 + idx
            out.append(0xF0 | (cp >> 18))
            out.append(0x80 | ((cp >> 12) & 63))
            out.append(0x80 | ((cp >> 6) & 63))
            out.append(0x80 | (cp & 63))
        prev2 = prev1
        prev1 = cp
        delta = start * step
        code -= delta
        elow += delta
        if start + freq == cur_tot:
            rng -= delta
        else:
            rng = freq * step
        while rng < BOT:
            b = data[rpos] if rpos < in_len else (0x80 if rpos == in_len else 0)
            rpos += 1
            code = ((code << 8) | b) & MASK
            rng <<= 8
            if (elow & MASK) < CARRY or (elow >> 56) != 0:
                if started:
                    finalized += ecache
                else:
                    started = True
                    if ecache > 1:
                        finalized += ecache - 1
                ecache = 1
            else:
                ecache += 1
            elow = (elow & (BOT - 1)) << 8
    return out.decode("utf-8")

def _uutf4_decode_py(text, spec):
    mode, n1, n4, f1, f2, f3, f4, b1, b2, b3, tot, _, dec_ascii = spec
    if len(text) < 5:
        raise ValueError("invalid uutf4/xutf3 header")
    hdr_base = n1 - 5
    out_len = 0
    for ch in text[:5]:
        oc = ord(ch)
        d = dec_ascii[oc] if oc < 128 else -1
        if d < 0 or d >= hdr_base:
            raise ValueError("invalid uutf4/xutf3 header character")
        out_len = out_len * hdr_base + d
    if out_len > 0x7FFFFFFF:
        raise ValueError("uutf4/xutf3 payload length overflow")
    if out_len == 0:
        if len(text) != 5:
            raise ValueError("trailing uutf4/xutf3 bytes")
        return b""
    TOP = 1 << 56
    BOT = 1 << 48
    MASK = TOP - 1
    CARRY = 0xFF << 48
    out = bytearray(out_len)
    w = 0
    low = 0
    rng = TOP
    cache = 0
    cache_sz = 1
    started = False
    prev2 = 0
    prev1 = ord(text[4])
    for ch in text[5:]:
        if w >= out_len:
            raise ValueError("trailing uutf4/xutf3 symbols")
        cp = ord(ch)
        fb = _u4_tail_forbid(mode, prev2, prev1)
        cut = fb * f1
        cur_tot = tot - cut
        if cp < 0x80:
            d = dec_ascii[cp]
            if d < 0 or d >= n1 - fb:
                raise ValueError("invalid uutf4/xutf3 ASCII character")
            start = d * f1
            freq = f1
        elif cp < 0x0800:
            start = (b1 - cut) + (cp - 0x0080) * f2
            freq = f2
        elif cp < 0xFFFE and not (0xD800 <= cp <= 0xDFFF):
            idx = (cp - 0x0800) if cp < 0xD800 else (cp - 0x1000)
            start = (b2 - cut) + idx * f3
            freq = f3
        elif 0x10000 <= cp < 0x10000 + n4:
            start = (b3 - cut) + (cp - 0x10000) * f4
            freq = f4
        else:
            raise ValueError("invalid uutf4/xutf3 codepoint U+%04X" % cp)
        prev2 = prev1
        prev1 = cp
        step = (rng >> 30) if fb == 0 else (rng // cur_tot)
        delta = start * step
        low += delta
        if start + freq == cur_tot:
            rng -= delta
        else:
            rng = freq * step
        while rng < BOT:
            if (low & MASK) < CARRY or (low >> 56) != 0:
                carry = low >> 56
                if started:
                    if w < out_len:
                        out[w] = (cache + carry) & 0xFF
                        w += 1
                    fill = (0xFF + carry) & 0xFF
                    for _ in range(1, cache_sz):
                        if w < out_len:
                            out[w] = fill
                            w += 1
                else:
                    started = True
                    fill = (0xFF + carry) & 0xFF
                    for _ in range(1, cache_sz):
                        if w < out_len:
                            out[w] = fill
                            w += 1
                cache = (low >> 48) & 0xFF
                cache_sz = 1
            else:
                cache_sz += 1
            low = (low & (BOT - 1)) << 8
            rng <<= 8
    if w != out_len:
        raise ValueError("truncated uutf4/xutf3 payload (%d != %d)" % (w, out_len))
    return bytes(out)

def _uutf4_encode(data, mode, spec, zig=None):
    if len(data) >= 16384:
        exe = _get_uutf4_native_codec(zig)
        if exe:
            with tempfile.TemporaryDirectory(prefix="uutf4-enc-") as td:
                in_p = os.path.join(td, "in.bin")
                out_p = os.path.join(td, "out.txt")
                with open(in_p, "wb") as f:
                    f.write(data)
                subprocess.run([exe, str(mode), in_p, out_p], check=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                with open(out_p, "rb") as f:
                    return f.read().decode("utf-8")
    return _uutf4_encode_py(data, spec)

def _uutf4_decode(text, mode, spec, zig=None):
    if len(text) >= 16384:
        exe = _get_uutf4_native_codec(zig)
        if exe:
            raw_t = text.encode("utf-8") if isinstance(text, str) else bytes(text)
            with tempfile.TemporaryDirectory(prefix="uutf4-dec-") as td:
                in_p = os.path.join(td, "in.txt")
                out_p = os.path.join(td, "out.bin")
                with open(in_p, "wb") as f:
                    f.write(raw_t)
                proc = subprocess.run([exe, str(mode + 2), in_p, out_p],
                                      stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                if proc.returncode != 0:
                    raise ValueError("invalid uutf4/xutf3 payload (native rc=%d)" % proc.returncode)
                with open(out_p, "rb") as f:
                    return f.read()
    if isinstance(text, (bytes, bytearray)):
        text = text.decode("utf-8")
    return _uutf4_decode_py(text, spec)

def uutf4_html_encode(data, zig=None):
    """Encode binary bytes into state-safe 1-4 byte UTF-8 HTML5 <script> text (+11.77% overhead)."""
    return _uutf4_encode(data, 0, _UUTF4_SPEC, zig=zig)

def uutf4_html_decode(text, zig=None):
    """Decode uutf4 HTML5 payload back to exact raw bytes."""
    return _uutf4_decode(text, 0, _UUTF4_SPEC, zig=zig)

def xutf3_xml_encode(data, zig=None):
    """Encode binary bytes into state-safe 1-4 byte UTF-8 XML 1.0 CDATA text (+16.01% overhead)."""
    return _uutf4_encode(data, 1, _XUTF3_SPEC, zig=zig)

def xutf3_xml_decode(text, zig=None):
    """Decode xutf3 XML 1.0 CDATA payload back to exact raw bytes."""
    return _uutf4_decode(text, 1, _XUTF3_SPEC, zig=zig)

WSC01_MAGIC = b"WSC01\x00\x00\x00"
WSC02_MAGIC = b"WSC02\x00\x00\x00"
_WSC02_FB_TO_OP = tuple(range(0xC5, 0xD0)) + tuple(range(0xD7, 0xEB))  # 31 unused 1-byte opcodes for 0xFB sub 0..30
_WSC02_OP_TO_FB = {op: sub for sub, op in enumerate(_WSC02_FB_TO_OP)}

def _wsc_uleb(buf, i):
    v = s = 0
    while True:
        c = buf[i]
        i += 1
        v |= (c & 0x7F) << s
        if not (c & 0x80):
            return v, i
        s += 7

def _wsc_put_uleb(out, v):
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)

def _wsc_uleb_len(v):
    n = 1
    while v >= 0x80:
        v >>= 7
        n += 1
    return n

def _wsc_skip_leb(buf, i):
    while buf[i] & 0x80:
        i += 1
    return i + 1

def _wsc_skip_reftype(buf, i):
    if buf[i] in (0x63, 0x64):
        return _wsc_skip_leb(buf, i + 1)
    return i + 1

def _wsc_skip_blocktype(buf, i):
    c = buf[i]
    if c == 0x40:
        return i + 1
    if c in (0x63, 0x64):
        return _wsc_skip_leb(buf, i + 1)
    if c in (0x7F, 0x7E, 0x7D, 0x7C, 0x7B, 0x70, 0x6F, 0x6E, 0x6D, 0x6C, 0x6B, 0x6A, 0x69, 0x68, 0x73, 0x72, 0x71):
        return i + 1
    return _wsc_skip_leb(buf, i)

def _wsc_walk_func_ops(buf, p, end):
    """Walk one WASM-GC function body instruction stream until depth-0 end (0x0B). Returns end offset or -1."""
    depth = 1
    while p < end:
        op = buf[p]
        p += 1
        if op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
            pass
        elif op == 0x0B:
            depth -= 1
            if depth == 0:
                return p
        elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
            depth += 1
            p = _wsc_skip_blocktype(buf, p)
            if op == 0x1F:
                nc, p = _wsc_uleb(buf, p)
                for _ in range(nc):
                    ck = buf[p]
                    p += 1
                    if ck in (0, 1):
                        p = _wsc_skip_leb(buf, p)
                    p = _wsc_skip_leb(buf, p)
        elif op == 0x09:
            depth -= 1
            p = _wsc_skip_leb(buf, p)
            if depth == 0:
                return p
        elif op in (0x07, 0x08, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                    0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x3F, 0x40,
                    0x41, 0x42, 0xD0, 0xD2, 0xD5, 0xD6):
            p = _wsc_skip_leb(buf, p)
        elif op == 0x0E:
            nt, p = _wsc_uleb(buf, p)
            for _ in range(nt + 1):
                p = _wsc_skip_leb(buf, p)
        elif op in (0x11, 0x13):
            p = _wsc_skip_leb(buf, p)
            p = _wsc_skip_leb(buf, p)
        elif op == 0x1C:
            nt, p = _wsc_uleb(buf, p)
            for _ in range(nt):
                p = _wsc_skip_reftype(buf, p)
        elif 0x28 <= op <= 0x3E:
            al, p = _wsc_uleb(buf, p)
            if al & 0x40:
                p = _wsc_skip_leb(buf, p)
            p = _wsc_skip_leb(buf, p)
        elif op == 0x43:
            p += 4
        elif op == 0x44:
            p += 8
        elif op == 0xFB:
            sub, p = _wsc_uleb(buf, p)
            if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16, 20, 21, 22, 23):
                p = _wsc_skip_leb(buf, p)
            elif sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
                p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
            elif sub in (15, 26, 27, 28, 29, 30, 31):
                pass
            elif sub in (24, 25):
                p += 1
                p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
            else:
                return -1
        elif op == 0xFC:
            sub, p = _wsc_uleb(buf, p)
            if sub <= 7:
                pass
            elif sub in (8, 10, 12, 14):
                p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
            elif sub in (9, 11, 13, 15, 16, 17):
                p = _wsc_skip_leb(buf, p)
            else:
                return -1
        elif op == 0xFD:
            sub, p = _wsc_uleb(buf, p)
            if sub <= 11 or sub in (92, 93):
                al, p = _wsc_uleb(buf, p)
                if al & 0x40:
                    p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
            elif sub in (12, 13):
                p += 16
            elif 21 <= sub <= 34:
                p += 1
            elif 84 <= sub <= 91:
                al, p = _wsc_uleb(buf, p)
                if al & 0x40:
                    p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
                p += 1
        else:
            return -1
    return -1

def _wsc02_skip_fb_imms(buf, p, sub):
    if sub in (0, 1, 6, 7, 11, 12, 13, 14, 16, 20, 21, 22, 23):
        return _wsc_skip_leb(buf, p)
    if sub in (2, 3, 4, 5, 8, 9, 10, 17, 18, 19):
        return _wsc_skip_leb(buf, _wsc_skip_leb(buf, p))
    if sub in (15, 26, 27, 28, 29, 30, 31):
        return p
    if sub in (24, 25):
        return _wsc_skip_leb(buf, _wsc_skip_leb(buf, _wsc_skip_leb(buf, p + 1)))
    return -1

def _wsc02_encode_func_ops(buf, p, bend, ops_out, i32_out, i64_out, f32_out, f64_out, gget_out, gset_out, rfn_out):
    """Transform one WASM-GC function body into WSC02 compact ops + literal/global/ref.func side streams."""
    depth = 1
    run_start = p
    while p < bend:
        at = p
        op = buf[p]
        p += 1
        if op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
            pass
        elif op == 0x0B:
            depth -= 1
            if depth == 0:
                ops_out += buf[run_start:p]
                return p == bend
        elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
            depth += 1
            p = _wsc_skip_blocktype(buf, p)
            if op == 0x1F:
                nc, p = _wsc_uleb(buf, p)
                for _ in range(nc):
                    ck = buf[p]
                    p += 1
                    if ck in (0, 1):
                        p = _wsc_skip_leb(buf, p)
                    p = _wsc_skip_leb(buf, p)
        elif op == 0x09:
            depth -= 1
            p = _wsc_skip_leb(buf, p)
            if depth == 0:
                ops_out += buf[run_start:p]
                return p == bend
        elif op in (0x23, 0x24, 0x41, 0x42, 0xD2):
            p_end = _wsc_skip_leb(buf, p)
            ops_out += buf[run_start:p]
            imm = buf[p:p_end]
            if op == 0x41:
                i32_out += imm
            elif op == 0x42:
                i64_out += imm
            elif op == 0x23:
                gget_out += imm
            elif op == 0x24:
                gset_out += imm
            else:
                rfn_out += imm
            p = p_end
            run_start = p
        elif op == 0x43:
            p_end = p + 4
            ops_out += buf[run_start:p]
            f32_out += buf[p:p_end]
            p = p_end
            run_start = p
        elif op == 0x44:
            p_end = p + 8
            ops_out += buf[run_start:p]
            f64_out += buf[p:p_end]
            p = p_end
            run_start = p
        elif op in (0x07, 0x08, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                    0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0xD0, 0xD5, 0xD6):
            p = _wsc_skip_leb(buf, p)
        elif op == 0x0E:
            nt, p = _wsc_uleb(buf, p)
            for _ in range(nt + 1):
                p = _wsc_skip_leb(buf, p)
        elif op in (0x11, 0x13):
            p = _wsc_skip_leb(buf, _wsc_skip_leb(buf, p))
        elif op == 0x1C:
            nt, p = _wsc_uleb(buf, p)
            for _ in range(nt):
                p = _wsc_skip_reftype(buf, p)
        elif 0x28 <= op <= 0x3E:
            al, p = _wsc_uleb(buf, p)
            if al & 0x40:
                p = _wsc_skip_leb(buf, p)
            p = _wsc_skip_leb(buf, p)
        elif op == 0xFB:
            sub_start = p
            sub, p = _wsc_uleb(buf, p)
            p_end = _wsc02_skip_fb_imms(buf, p, sub)
            if p_end < 0:
                return False
            if sub <= 30 and (p - sub_start) == 1:
                ops_out += buf[run_start:at]
                ops_out.append(_WSC02_FB_TO_OP[sub])
                run_start = p
            p = p_end
        elif op == 0xFC:
            sub, p = _wsc_uleb(buf, p)
            if sub <= 7:
                pass
            elif sub in (8, 10, 12, 14):
                p = _wsc_skip_leb(buf, _wsc_skip_leb(buf, p))
            elif sub in (9, 11, 13, 15, 16, 17):
                p = _wsc_skip_leb(buf, p)
            else:
                return False
        elif op == 0xFD:
            sub, p = _wsc_uleb(buf, p)
            if sub <= 11 or sub in (92, 93):
                al, p = _wsc_uleb(buf, p)
                if al & 0x40:
                    p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p)
            elif sub in (12, 13):
                p += 16
            elif 21 <= sub <= 34:
                p += 1
            elif 84 <= sub <= 91:
                al, p = _wsc_uleb(buf, p)
                if al & 0x40:
                    p = _wsc_skip_leb(buf, p)
                p = _wsc_skip_leb(buf, p) + 1
        else:
            return False
    return False

def _unpack_wasm_c02(packed):
    """Losslessly reconstruct exact original WebAssembly binary from WSC02 packed representation."""
    if len(packed) < 60 or packed[:8] != WSC02_MAGIC:
        raise ValueError("invalid WSC02 header")
    (pre_len, post_len, nfuncs, loc_len, ops_len, orig_ops_len,
     i32_len, i64_len, f32_len, f64_len, gget_len, gset_len, rfn_len) = struct.unpack_from("<13I", packed, 8)
    off = 60
    total_in = (off + pre_len + post_len + loc_len + ops_len + i32_len + i64_len
                + f32_len + f64_len + gget_len + gset_len + rfn_len)
    if total_in != len(packed):
        raise ValueError("truncated WSC02 payload")
    pre = packed[off:off + pre_len]; off += pre_len
    post = packed[off:off + post_len]; off += post_len
    loc_buf = packed[off:off + loc_len]; off += loc_len
    ops_buf = packed[off:off + ops_len]; off += ops_len
    i32_buf = packed[off:off + i32_len]; off += i32_len
    i64_buf = packed[off:off + i64_len]; off += i64_len
    f32_buf = packed[off:off + f32_len]; off += f32_len
    f64_buf = packed[off:off + f64_len]; off += f64_len
    gget_buf = packed[off:off + gget_len]; off += gget_len
    gset_buf = packed[off:off + gset_len]; off += gset_len
    rfn_buf = packed[off:off + rfn_len]

    l_spans = []
    lp = 0
    for _ in range(nfuncs):
        ls = lp
        ndecls, lp = _wsc_uleb(loc_buf, lp)
        for _ in range(ndecls):
            lp = _wsc_skip_leb(loc_buf, lp)
            lp = _wsc_skip_reftype(loc_buf, lp)
        l_spans.append((ls, lp))
    if lp != loc_len:
        raise ValueError("WSC02 locals column length mismatch")

    raw_ops = bytearray()
    o_spans = []
    p = pi32 = pi64 = pf32 = pf64 = pgget = pgset = prfn = 0
    for _ in range(nfuncs):
        os_ = len(raw_ops)
        depth = 1
        run_start = p
        while p < ops_len:
            at = p
            op = ops_buf[p]
            p += 1
            if op == 0x0B:
                depth -= 1
                if depth == 0:
                    raw_ops += ops_buf[run_start:p]
                    break
            elif op in (0x00, 0x01, 0x05, 0x0A, 0x0F, 0x1A, 0x1B, 0x19, 0xD1, 0xD3, 0xD4) or (0x45 <= op <= 0xC4):
                pass
            elif op in _WSC02_OP_TO_FB:
                sub = _WSC02_OP_TO_FB[op]
                raw_ops += ops_buf[run_start:at]
                raw_ops.append(0xFB)
                raw_ops.append(sub)
                run_start = p
                p = _wsc02_skip_fb_imms(ops_buf, p, sub)
                if p < 0:
                    raise ValueError("WSC02 invalid compact FB subop")
            elif op in (0x23, 0x24, 0x41, 0x42, 0xD2):
                raw_ops += ops_buf[run_start:p]
                run_start = p
                if op == 0x41:
                    pe = _wsc_skip_leb(i32_buf, pi32); raw_ops += i32_buf[pi32:pe]; pi32 = pe
                elif op == 0x42:
                    pe = _wsc_skip_leb(i64_buf, pi64); raw_ops += i64_buf[pi64:pe]; pi64 = pe
                elif op == 0x23:
                    pe = _wsc_skip_leb(gget_buf, pgget); raw_ops += gget_buf[pgget:pe]; pgget = pe
                elif op == 0x24:
                    pe = _wsc_skip_leb(gset_buf, pgset); raw_ops += gset_buf[pgset:pe]; pgset = pe
                else:
                    pe = _wsc_skip_leb(rfn_buf, prfn); raw_ops += rfn_buf[prfn:pe]; prfn = pe
            elif op == 0x43:
                raw_ops += ops_buf[run_start:p]
                run_start = p
                raw_ops += f32_buf[pf32:pf32 + 4]; pf32 += 4
            elif op == 0x44:
                raw_ops += ops_buf[run_start:p]
                run_start = p
                raw_ops += f64_buf[pf64:pf64 + 8]; pf64 += 8
            elif op in (0x02, 0x03, 0x04, 0x06, 0x1F):
                depth += 1
                p = _wsc_skip_blocktype(ops_buf, p)
                if op == 0x1F:
                    nc, p = _wsc_uleb(ops_buf, p)
                    for _ in range(nc):
                        ck = ops_buf[p]
                        p += 1
                        if ck in (0, 1):
                            p = _wsc_skip_leb(ops_buf, p)
                        p = _wsc_skip_leb(ops_buf, p)
            elif op == 0x09:
                depth -= 1
                p = _wsc_skip_leb(ops_buf, p)
                if depth == 0:
                    raw_ops += ops_buf[run_start:p]
                    break
            elif op in (0x07, 0x08, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                        0x20, 0x21, 0x22, 0x25, 0x26, 0x3F, 0x40, 0xD0, 0xD5, 0xD6):
                p = _wsc_skip_leb(ops_buf, p)
            elif op == 0x0E:
                nt, p = _wsc_uleb(ops_buf, p)
                for _ in range(nt + 1):
                    p = _wsc_skip_leb(ops_buf, p)
            elif op in (0x11, 0x13):
                p = _wsc_skip_leb(ops_buf, _wsc_skip_leb(ops_buf, p))
            elif op == 0x1C:
                nt, p = _wsc_uleb(ops_buf, p)
                for _ in range(nt):
                    p = _wsc_skip_reftype(ops_buf, p)
            elif 0x28 <= op <= 0x3E:
                al, p = _wsc_uleb(ops_buf, p)
                if al & 0x40:
                    p = _wsc_skip_leb(ops_buf, p)
                p = _wsc_skip_leb(ops_buf, p)
            elif op == 0xFB:
                sub, p = _wsc_uleb(ops_buf, p)
                p = _wsc02_skip_fb_imms(ops_buf, p, sub)
                if p < 0:
                    raise ValueError("WSC02 unknown FB subop")
            elif op == 0xFC:
                sub, p = _wsc_uleb(ops_buf, p)
                if sub <= 7:
                    pass
                elif sub in (8, 10, 12, 14):
                    p = _wsc_skip_leb(ops_buf, _wsc_skip_leb(ops_buf, p))
                elif sub in (9, 11, 13, 15, 16, 17):
                    p = _wsc_skip_leb(ops_buf, p)
                else:
                    raise ValueError("WSC02 unknown FC subop")
            elif op == 0xFD:
                sub, p = _wsc_uleb(ops_buf, p)
                if sub <= 11 or sub in (92, 93):
                    al, p = _wsc_uleb(ops_buf, p)
                    if al & 0x40:
                        p = _wsc_skip_leb(ops_buf, p)
                    p = _wsc_skip_leb(ops_buf, p)
                elif sub in (12, 13):
                    p += 16
                elif 21 <= sub <= 34:
                    p += 1
                elif 84 <= sub <= 91:
                    al, p = _wsc_uleb(ops_buf, p)
                    if al & 0x40:
                        p = _wsc_skip_leb(ops_buf, p)
                    p = _wsc_skip_leb(ops_buf, p) + 1
            else:
                raise ValueError("WSC02 unknown opcode %#x" % op)
        if depth != 0:
            raise ValueError("WSC02 unclosed function")
        o_spans.append((os_, len(raw_ops)))
    if (p != ops_len or len(raw_ops) != orig_ops_len or pi32 != i32_len or pi64 != i64_len
            or pf32 != f32_len or pf64 != f64_len or pgget != gget_len
            or pgset != gset_len or prfn != rfn_len):
        raise ValueError("WSC02 stream length mismatch")

    code_len = _wsc_uleb_len(nfuncs)
    for i in range(nfuncs):
        bsz = (l_spans[i][1] - l_spans[i][0]) + (o_spans[i][1] - o_spans[i][0])
        code_len += _wsc_uleb_len(bsz) + bsz

    out = bytearray()
    out += pre
    _wsc_put_uleb(out, code_len)
    _wsc_put_uleb(out, nfuncs)
    for i in range(nfuncs):
        ls, le = l_spans[i]
        os_, oe = o_spans[i]
        _wsc_put_uleb(out, (le - ls) + (oe - os_))
        out += loc_buf[ls:le]
        out += raw_ops[os_:oe]
    out += post
    return bytes(out)

def unpack_wasm_c01(packed):
    """Losslessly reconstruct exact original WebAssembly binary from WSC01 or WSC02 packed representation."""
    if len(packed) >= 8 and packed[:8] == WSC02_MAGIC:
        return _unpack_wasm_c02(packed)
    if len(packed) < 28 or packed[:8] != WSC01_MAGIC:
        raise ValueError("invalid WSC01 header")
    pre_len, post_len, nfuncs, loc_len, ops_len = struct.unpack_from("<IIIII", packed, 8)
    off = 28
    if off + pre_len + post_len + loc_len + ops_len != len(packed):
        raise ValueError("truncated WSC01 payload")
    pre = packed[off:off + pre_len]; off += pre_len
    post = packed[off:off + post_len]; off += post_len
    loc_buf = packed[off:off + loc_len]; off += loc_len
    ops_buf = packed[off:off + ops_len]

    l_spans = []
    lp = 0
    for _ in range(nfuncs):
        ls = lp
        ndecls, lp = _wsc_uleb(loc_buf, lp)
        for _ in range(ndecls):
            lp = _wsc_skip_leb(loc_buf, lp)
            lp = _wsc_skip_reftype(loc_buf, lp)
        l_spans.append((ls, lp))
    if lp != loc_len:
        raise ValueError("WSC01 locals column length mismatch")

    o_spans = []
    op_p = 0
    for _ in range(nfuncs):
        os_ = op_p
        op_p = _wsc_walk_func_ops(ops_buf, op_p, ops_len)
        if op_p < 0:
            raise ValueError("WSC01 function body walk failed")
        o_spans.append((os_, op_p))
    if op_p != ops_len:
        raise ValueError("WSC01 ops column length mismatch")

    code_len = _wsc_uleb_len(nfuncs)
    for i in range(nfuncs):
        bsz = (l_spans[i][1] - l_spans[i][0]) + (o_spans[i][1] - o_spans[i][0])
        code_len += _wsc_uleb_len(bsz) + bsz

    out = bytearray()
    out += pre
    _wsc_put_uleb(out, code_len)
    _wsc_put_uleb(out, nfuncs)
    for i in range(nfuncs):
        ls, le = l_spans[i]
        os_, oe = o_spans[i]
        _wsc_put_uleb(out, (le - ls) + (oe - os_))
        out += loc_buf[ls:le]
        out += ops_buf[os_:oe]
    out += post
    return bytes(out)

def pack_wasm_c01(wasm_bytes):
    """Losslessly pack WASM-GC code section (WSC02: strip body_size + locals split + 0xFB 1-byte + literal/global/ref.func streams; -564 KB XZ vs raw).
    Verifies 100% bit-exact roundtrip; falls back to WSC01 or None on unsupported opcodes."""
    if len(wasm_bytes) < 16 or wasm_bytes[:4] != b"\x00asm":
        return None
    i = 8
    n = len(wasm_bytes)
    code_sid_end = code_start = code_end = -1
    while i < n:
        sid = wasm_bytes[i]
        i += 1
        sid_end = i
        slen, i = _wsc_uleb(wasm_bytes, i)
        if i + slen > n:
            return None
        if sid == 10:
            code_sid_end = sid_end
            code_start = i
            code_end = i + slen
            break
        i += slen
    if code_start < 0:
        return None
    code = wasm_bytes[code_start:code_end]
    try:
        nfuncs, p = _wsc_uleb(code, 0)
        loc_col = bytearray()
        ops_raw_len = 0
        ops_c2 = bytearray()
        i32_c = bytearray()
        i64_c = bytearray()
        f32_c = bytearray()
        f64_c = bytearray()
        gget_c = bytearray()
        gset_c = bytearray()
        rfn_c = bytearray()
        c2_ok = True
        p0 = p
        for _ in range(nfuncs):
            bsz, p = _wsc_uleb(code, p)
            bend = p + bsz
            if bend > len(code):
                return None
            lstart = p
            ndecls, p = _wsc_uleb(code, p)
            for _ in range(ndecls):
                p = _wsc_skip_leb(code, p)
                p = _wsc_skip_reftype(code, p)
            if p > bend:
                return None
            loc_col += code[lstart:p]
            ops_raw_len += (bend - p)
            if c2_ok:
                c2_ok = _wsc02_encode_func_ops(
                    code, p, bend, ops_c2, i32_c, i64_c, f32_c, f64_c, gget_c, gset_c, rfn_c
                )
            p = bend
        if p != len(code):
            return None
        pre = wasm_bytes[:code_sid_end]
        post = wasm_bytes[code_end:]
        if c2_ok:
            packed2 = (WSC02_MAGIC
                       + struct.pack("<13I", len(pre), len(post), nfuncs, len(loc_col), len(ops_c2), ops_raw_len,
                                     len(i32_c), len(i64_c), len(f32_c), len(f64_c),
                                     len(gget_c), len(gset_c), len(rfn_c))
                       + pre + post + bytes(loc_col) + bytes(ops_c2)
                       + bytes(i32_c) + bytes(i64_c) + bytes(f32_c) + bytes(f64_c)
                       + bytes(gget_c) + bytes(gset_c) + bytes(rfn_c))
            if unpack_wasm_c01(packed2) == wasm_bytes:
                return packed2
        # Fallback to WSC01
        ops_col = bytearray()
        p = p0
        for _ in range(nfuncs):
            bsz, p = _wsc_uleb(code, p)
            bend = p + bsz
            ndecls, p = _wsc_uleb(code, p)
            for _ in range(ndecls):
                p = _wsc_skip_leb(code, p)
                p = _wsc_skip_reftype(code, p)
            ops_col += code[p:bend]
            p = bend
        packed = (WSC01_MAGIC
                  + struct.pack("<IIIII", len(pre), len(post), nfuncs, len(loc_col), len(ops_col))
                  + pre + post + bytes(loc_col) + bytes(ops_col))
        if unpack_wasm_c01(packed) != wasm_bytes:
            return None
        return packed
    except Exception:
        return None

_PPMD7_BUILD_LOCK = threading.Lock()


def _get_ppmd7_native_codec(zig=None):
    zig_bin = _find_zig_for_uutf(zig)
    if not zig_bin:
        raise RuntimeError("Zig toolchain required for PPMd7 native codec")
    scripts = os.path.dirname(os.path.abspath(__file__))
    ppmd_c = os.path.join(scripts, "ppmd7.c")
    build_dir = os.path.join(os.path.dirname(scripts), "build", "ppmd7_codec")
    flags = ["cc", "-O3", "-DPPMD7_CLI"]
    tag = io_utils.bytes_sha256(io_utils.json_bytes([
        artifacts.sources(ppmd_c), artifacts.executable(zig_bin), flags, os.name,
    ]))
    ext = ".exe" if os.name == "nt" else ""
    exe = os.path.join(build_dir, "ppmd7_%s%s" % (tag, ext))
    with _PPMD7_BUILD_LOCK:
        if not os.path.isfile(exe):
            os.makedirs(build_dir, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=build_dir) as tmp:
                out = os.path.join(tmp, "codec" + ext)
                subprocess.run([zig_bin, *flags, ppmd_c, "-o", out], check=True, timeout=120,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                os.replace(out, exe)
    return exe


def _validate_ppmd7_params(order, mem_mb):
    if not isinstance(order, int) or isinstance(order, bool) or not (2 <= order <= 64):
        raise ValueError("PPMd7 order must be int in 2..64, got %r" % (order,))
    if not isinstance(mem_mb, int) or isinstance(mem_mb, bool) or not (1 <= mem_mb <= 128):
        raise ValueError("PPMd7 mem_mb must be int in 1..128, got %r" % (mem_mb,))

def ppmd7_encode(data, order=16, mem_mb=64, zig=None):
    """Losslessly compress bytes using Shkarin PPMdH / Pavlov PPMd7 (RESTART).
    Exact wire format: raw PPMd7 range-coded bitstream (0-byte header; caller stores out_len, order, mem_mb).
    Empty input returns b''. Built-in native decoder self-verifies 100% bit-exactness before returning."""
    _validate_ppmd7_params(order, mem_mb)
    raw = bytes(data)
    if len(raw) == 0:
        return b""
    if len(raw) > 0x7FFFFFFF:
        raise ValueError("PPMd7 input exceeds 2 GiB")
    exe = _get_ppmd7_native_codec(zig=zig)
    with tempfile.TemporaryDirectory(prefix="ppmd7-enc-") as td:
        in_p = os.path.join(td, "in.bin")
        out_p = os.path.join(td, "out.ppmd")
        with open(in_p, "wb") as f:
            f.write(raw)
        proc = subprocess.run(
            [exe, "e", in_p, out_p, str(order), str(mem_mb)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300,
        )
        if proc.returncode != 0:
            raise RuntimeError(
                "ppmd7_encode failed (rc=%d): %s"
                % (proc.returncode, proc.stderr.decode("utf-8", "replace").strip())
            )
        with open(out_p, "rb") as f:
            return f.read()

def ppmd7_decode(packed, out_len, order=16, mem_mb=64, zig=None):
    """Losslessly decompress a raw PPMd7 bitstream back to exact bytes."""
    _validate_ppmd7_params(order, mem_mb)
    if not isinstance(out_len, int) or isinstance(out_len, bool) or not (0 <= out_len <= 0x7FFFFFFF):
        raise ValueError("PPMd7 out_len must be int in 0..0x7FFFFFFF, got %r" % (out_len,))
    src = bytes(packed)
    if out_len == 0:
        if len(src) != 0:
            raise ValueError("PPMd7 trailing bytes on empty output")
        return b""
    exe = _get_ppmd7_native_codec(zig=zig)
    with tempfile.TemporaryDirectory(prefix="ppmd7-dec-") as td:
        in_p = os.path.join(td, "in.ppmd")
        out_p = os.path.join(td, "out.bin")
        with open(in_p, "wb") as f:
            f.write(src)
        proc = subprocess.run(
            [exe, "d", in_p, out_p, str(out_len), str(order), str(mem_mb)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300,
        )
        if proc.returncode != 0:
            raise ValueError(
                "ppmd7_decode failed (rc=%d): %s"
                % (proc.returncode, proc.stderr.decode("utf-8", "replace").strip())
            )
        with open(out_p, "rb") as f:
            out = f.read()
        if len(out) != out_len:
            raise ValueError("ppmd7_decode output length mismatch (%d != %d)" % (len(out), out_len))
        return out

PPMD7_PACK_MAGIC = b"PP7P01\x00\x00"
_PPMD_LOCKS = [threading.Lock() for _ in range(64)]

def pack_ppmd7_pack(items, zig=None, max_workers=4, *, cache_dir=None):
    """Pack sequence of (name, raw_bytes, order, mem_mb) into a PP7P01 raw-PPMd7 container.
    Encodes entries in parallel with built-in per-stream bit-exact decode self-verification."""
    items = list(items)
    for name, data, order, mem_mb in items:
        _validate_ppmd7_params(order, mem_mb)
        nb = name.encode("utf-8")
        if len(nb) > 65535:
            raise ValueError("PP7P01 entry name too long: " + name)
    codec = None
    if cache_dir and items:
        codec = artifacts.sources(__file__, _get_ppmd7_native_codec(zig))

    def _enc_one(item):
        name, data, order, mem_mb = item
        raw = bytes(data)
        entry = artifacts.Entry(cache_dir, "ppmd7", [codec, io_utils.bytes_sha256(raw), order, mem_mb])
        # Concurrent variants share non-JS streams. Serialize identical misses,
        # preserving the input order of the assembled PP7P01 records.
        with _PPMD_LOCKS[int(entry.key[:2], 16) % len(_PPMD_LOCKS)]:
            packed = entry.blob(lambda: ppmd7_encode(raw, order=order, mem_mb=mem_mb, zig=zig),
                                report="ppmd7/" + name if cache_dir else False)
        return name, len(raw), order, mem_mb, packed
    workers = max(1, min(len(items), max_workers))
    if workers > 1:
        # Ensure native codec is compiled once before fanning out threads
        if not codec:
            _get_ppmd7_native_codec(zig=zig)
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            encoded = list(pool.map(_enc_one, items))
    else:
        encoded = [_enc_one(it) for it in items]
    out = bytearray(PPMD7_PACK_MAGIC + struct.pack("<I", len(encoded)))
    for name, raw_len, order, mem_mb, packed in encoded:
        nb = name.encode("utf-8")
        out += struct.pack("<HBBII", len(nb), order, mem_mb, raw_len, len(packed))
        out += nb
        out += packed
    return bytes(out)

def unpack_ppmd7_pack(data, zig=None):
    """Unpack a PP7P01 container back to {name: raw_bytes}."""
    if len(data) < 12 or data[:8] != PPMD7_PACK_MAGIC:
        raise ValueError("invalid PP7P01 header")
    count = struct.unpack_from("<I", data, 8)[0]
    pos = 12
    entries = {}
    for _ in range(count):
        if pos + 12 > len(data):
            raise ValueError("truncated PP7P01 record header")
        nlen, order, mem_mb, raw_len, plen = struct.unpack_from("<HBBII", data, pos)
        pos += 12
        if pos + nlen + plen > len(data):
            raise ValueError("truncated PP7P01 record payload")
        name = data[pos:pos + nlen].decode("utf-8")
        pos += nlen
        packed = data[pos:pos + plen]
        pos += plen
        if name in entries:
            raise ValueError("duplicate PP7P01 entry name: " + name)
        entries[name] = ppmd7_decode(packed, raw_len, order=order, mem_mb=mem_mb, zig=zig)
    if pos != len(data):
        raise ValueError("trailing PP7P01 bytes")
    return entries

def archive(entries):
    ordered = list(entries.items())
    names = []
    header_bytes = 12
    for name, data in ordered:
        encoded = name.encode("utf-8")
        if len(encoded) > 65535:
            raise ValueError("archive entry name is too long: " + name)
        names.append(encoded)
        header_bytes += 12 + len(encoded)
        if len(data) > 0xFFFFFFFF:
            raise ValueError("archive entry exceeds 4 GiB: " + name)

    if header_bytes + sum(len(data) for _, data in ordered) > MAX_BUFFER_BYTES:
        raise ValueError("archive exceeds the 1 GiB decoder buffer limit")
    out = bytearray(MAGIC + struct.pack("<I", len(ordered)))
    offset = header_bytes
    for (name, data), encoded in zip(ordered, names):
        out += struct.pack("<HHII", len(encoded), 0, offset, len(data))
        out += encoded
        offset += len(data)
    for _, data in ordered:
        out += data
    return bytes(out)

def unpack_archive(data):
    if len(data) < 12 or data[:8] != MAGIC:
        raise ValueError("invalid MCXZ archive magic")
    count = struct.unpack_from("<I", data, 8)[0]
    if count > (len(data) - 12) // 12:
        raise ValueError("invalid MCXZ archive count")
    cursor = 12
    entries = {}
    spans = []
    for _ in range(count):
        if cursor + 12 > len(data):
            raise ValueError("truncated MCXZ archive record")
        name_len, reserved, offset, length = struct.unpack_from("<HHII", data, cursor)
        cursor += 12
        if reserved or offset + length > len(data) or cursor + name_len > len(data):
            raise ValueError("invalid MCXZ archive record")
        name = data[cursor:cursor + name_len].decode("utf-8")
        cursor += name_len
        if name in entries:
            raise ValueError("duplicate MCXZ archive name")
        entries[name] = data[offset:offset + length]
        spans.append((offset, length))
    for offset, length in spans:
        if offset != cursor:
            raise ValueError("overlapping or noncontiguous MCXZ payload")
        cursor += length
    if cursor != len(data):
        raise ValueError("trailing MCXZ archive bytes")
    return entries

def _find_7z_for_xz():
    found = shutil.which("7z")
    if found:
        return found
    for cand in (r"C:\Program Files\7-Zip\7z.exe", r"C:\Program Files (x86)\7-Zip\7z.exe"):
        if os.path.isfile(cand):
            return cand
    return None

def _compress_xz_7z(data, dict_mib=64):
    sevenz = _find_7z_for_xz()
    if not sevenz:
        return None
    d_mb = max(1, min(int(dict_mib or 64), 64))
    with tempfile.TemporaryDirectory(prefix="mcxz-7z-") as td:
        ip = os.path.join(td, "in.bin")
        op = os.path.join(td, "out.xz")
        with open(ip, "wb") as f:
            f.write(data)
        subprocess.run(
            [sevenz, "a", "-txz", "-mx=9",
             "-m0=lzma2:d=%dm:fb=273:lc=3:lp=0:pb=0" % d_mb, op, ip],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=600, check=True,
        )
        with open(op, "rb") as f:
            cand = f.read()
        if lzma.decompress(cand, format=lzma.FORMAT_XZ) != data:
            raise ValueError("7-Zip XZ round trip failed")
        # Only CRC32 streams are compatible with the freestanding WASM decoder.
        return cand if (cand[7] & 0x0F) == 1 else None

def compress(data, preset=8, extreme=True, dictionary_mib=None, prefer_7z=False):
    if not 0 <= preset <= 9:
        raise ValueError("XZ preset must be 0..9")
    flags = preset | (lzma.PRESET_EXTREME if extreme else 0)
    options = {"id": lzma.FILTER_LZMA2, "preset": flags, "lc": 4, "lp": 0, "pb": 0}
    if dictionary_mib is not None:
        if not 1 <= dictionary_mib <= 128:
            raise ValueError("XZ dictionary must be 1..128 MiB")
        options["dict_size"] = dictionary_mib * 1024 * 1024
    py_packed = lzma.compress(data, format=lzma.FORMAT_XZ, check=lzma.CHECK_CRC32,
                              filters=[options])
    if prefer_7z and preset >= 8 and extreme and len(data) >= 65536:
        z7_packed = _compress_xz_7z(data, dict_mib=min(dictionary_mib or 64, 64))
        if z7_packed is not None and len(z7_packed) < len(py_packed):
            return z7_packed
    return py_packed

def container(entries, preset=8, extreme=True, dictionary_mib=None, compression="xz", prefer_7z=False, compress_level=None):
    if compression not in ("xz", "gzip", "deflate-raw", "stored"):
        raise ValueError("compression must be xz, gzip, deflate-raw, or stored")
    raw = archive(entries)
    if compression == "deflate-raw":
        magic = DEFLATE_CONTAINER_MAGIC
        lvl = 6 if compress_level is None else int(compress_level)
        cobj = zlib.compressobj(lvl, zlib.DEFLATED, -15)
        packed = cobj.compress(raw) + cobj.flush()
    elif compression == "stored":
        magic = RAW_CONTAINER_MAGIC
        packed = raw
    elif compression == "gzip":
        magic = GZIP_CONTAINER_MAGIC
        lvl = 9 if compress_level is None else int(compress_level)
        packed = gzip.compress(raw, compresslevel=lvl, mtime=0)
    else:
        magic = CONTAINER_MAGIC
        packed = compress(raw, preset, extreme, dictionary_mib, prefer_7z=prefer_7z)
    if len(raw) + len(packed) > MAX_BUFFER_BYTES:
        raise ValueError("compressed and decoded data exceed the 1 GiB decoder buffer limit")
    return magic + struct.pack("<II", len(raw), len(packed)) + packed, len(raw), len(packed)

def unpack_container(data):
    valid_magics = (CONTAINER_MAGIC, GZIP_CONTAINER_MAGIC, DEFLATE_CONTAINER_MAGIC, RAW_CONTAINER_MAGIC)
    if len(data) < 16 or data[:8] not in valid_magics:
        raise ValueError("invalid compressed container header")
    raw_size, packed_size = struct.unpack_from("<II", data, 8)
    if raw_size < 12 or packed_size != len(data) - 16 or raw_size + packed_size > MAX_BUFFER_BYTES:
        raise ValueError("invalid compressed container sizes")
    magic = data[:8]
    if magic == RAW_CONTAINER_MAGIC:
        if raw_size != packed_size:
            raise ValueError("stored stream length differs from its container")
        return unpack_archive(data[16:])
    if magic == DEFLATE_CONTAINER_MAGIC:
        decoder = zlib.decompressobj(-15)
    elif magic == GZIP_CONTAINER_MAGIC:
        decoder = zlib.decompressobj(31)
    else:
        decoder = lzma.LZMADecompressor(memlimit=MAX_BUFFER_BYTES)
    raw = decoder.decompress(data[16:], max_length=raw_size + 1)
    if len(raw) != raw_size or not decoder.eof or decoder.unused_data:
        raise ValueError("compressed stream length differs from its container")
    return unpack_archive(raw)

def selfcheck(zig="zig"):
    expected = {
        "hello.txt": "Hello, 世界".encode(),
        "empty.bin": b"",
        "binary.bin": bytes(range(256)) * 31,
        "__proto__": b"ordinary entry",
        "../literal-name": b"opaque archive name, not a filesystem path",
    }
    valid = [container(expected, preset)[0] for preset in (0, 8, 9)]
    valid.append(container(expected, dictionary_mib=128)[0])
    valid.append(container(expected, compression="gzip")[0])
    for dictionary_mib in (0, 129):
        try:
            compress(b"", dictionary_mib=dictionary_mib)
        except ValueError:
            pass
        else:
            raise AssertionError("invalid dictionary size accepted")
    invalid = []
    for good in (valid[0], valid[-1]):
        invalid.extend(good[:n] for n in (0, 7, 15, 16, len(good) - 1))
        invalid.append(good + b"extra")
        for offset in (0, 8, 12, 32):
            changed = bytearray(good); changed[offset] ^= 1; invalid.append(bytes(changed))
        for raw_size in (MAX_BUFFER_BYTES, len(archive(expected)) - 1, len(archive(expected)) + 1):
            changed = bytearray(good)
            struct.pack_into("<I", changed, 8, raw_size)
            invalid.append(bytes(changed))
    malformed = [b"bad", archive({}) + b"extra"]
    for offset, value in ((8, 255), (12, 255), (14, 1), (16, 0), (24, 255), (37, ord("a"))):
        changed = bytearray(archive({"a": b"x", "b": b"y"}))
        changed[offset] = value
        malformed.append(bytes(changed))
    for raw in malformed:
        for magic, packed in ((CONTAINER_MAGIC, compress(raw)),
                              (GZIP_CONTAINER_MAGIC, gzip.compress(raw, mtime=0))):
            invalid.append(magic + struct.pack("<II", len(raw), len(packed)) + packed)
    for tail in (b"extra", gzip.compress(b"", mtime=0), gzip.compress(b"x", mtime=0)):
        changed = bytearray(valid[-1] + tail)
        struct.pack_into("<I", changed, 12, len(changed) - 16)
        invalid.append(bytes(changed))
    changed = bytearray(valid[-1]); changed[-8] ^= 1; invalid.append(bytes(changed))
    for data in valid:
        assert unpack_container(data) == expected
    for data in invalid:
        try:
            unpack_container(data)
        except (ValueError, lzma.LZMAError, zlib.error):
            pass
        else:
            raise AssertionError("invalid container accepted")

    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    browser_loader = os.path.join(repo, "scripts", "minecraft_xz_loader.js")
    loader = build_decoder(zig)
    assert loader == build_decoder(zig), "decoder build is not reproducible"
    node_test = r"""
const fs=require('fs'),vm=require('vm');
vm.runInThisContext(fs.readFileSync(process.argv[1],'utf8'));
const vectors=JSON.parse(fs.readFileSync(process.argv[3],'utf8'));
const loader=fs.readFileSync(process.argv[2]);
if(WebAssembly.Module.imports(new WebAssembly.Module(loader)).length) throw Error('decoder has host imports');
for(const [encoded,hex] of vectors.base85) {
  for(const text of [encoded, '\n'+(encoded.match(/.{1,17}/g)||[]).join(' \r\n')+'\t']) {
    if(Buffer.from(__minecraftHTML85Decode(text)).toString('hex')!==hex) throw Error('base85 mismatch');
  }
}
for(const invalid of ['0', '000000', '/', '<0', 'é0', '~~~~~']) {
  let rejected=false;
  try { __minecraftHTML85Decode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid base85 accepted: '+invalid);
}
for(const [encoded,hex] of vectors.b122) {
  if(Buffer.from(__minecraftBase122Decode(encoded)).toString('hex')!==hex) throw Error('base122 mismatch');
  if(Buffer.from(__minecraftPayloadDecode({textContent:encoded,getAttribute:()=>'b122'})).toString('hex')!==hex) throw Error('payload b122 mismatch');
}
for(const invalid of ['\x00', '\n', '<', '"', '&', '\\', '\x80', '\u0500', 'A', '\u0480A']) {
  let rejected=false;
  try { __minecraftBase122Decode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid base122 accepted: '+JSON.stringify(invalid));
}
for(const [encoded,hex] of vectors.xutf) {
  if(Buffer.from(__minecraftXmlUtf8Decode(encoded)).toString('hex')!==hex) throw Error('xutf mismatch');
  if(Buffer.from(__minecraftPayloadDecode({textContent:encoded,getAttribute:()=>'xutf'})).toString('hex')!==hex) throw Error('payload xutf mismatch');
}
for(const invalid of ['\x00', '\x08', '\n', '\r', '<', '>', '&', '\x7f', '\x80', '\u009f', '\uD800', 'A', '\uC900A']) {
  let rejected=false;
  try { __minecraftXmlUtf8Decode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid xutf accepted: '+JSON.stringify(invalid));
}
const w1252Td = new TextDecoder('windows-1252');
for(const [rawB64,hex] of vectors.win1252) {
  const rawBytes = Buffer.from(rawB64, 'base64');
  const decodedStr = w1252Td.decode(rawBytes);
  if(decodedStr.indexOf('\uFFFD') >= 0) throw Error('win1252 TextDecoder produced U+FFFD');
  if(Buffer.from(__minecraftWin1252Decode(decodedStr)).toString('hex')!==hex) throw Error('win1252 mismatch');
  if(Buffer.from(__minecraftPayloadDecode({textContent:decodedStr,getAttribute:()=>'win1252'})).toString('hex')!==hex) throw Error('payload win1252 mismatch');
}
{
  let fffdErr = '';
  try { __minecraftWin1252Decode('abc\uFFFDdef'); } catch(e) { fffdErr = e.message; }
  if(!/FFFD|windows-1252/i.test(fffdErr)) throw Error('win1252 did not guard U+FFFD: ' + fffdErr);
}
for(const invalid of ['\x00', '\r', '\\', '\\x', 'abc\\', '\u0080', '\u0082', '\u009F', '\u2603']) {
  let rejected=false;
  try { __minecraftWin1252Decode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid win1252 accepted: '+JSON.stringify(invalid));
}
for(const [encoded,hex] of vectors.uutf) {
  if(Buffer.from(__minecraftUutfDecode(encoded)).toString('hex')!==hex) throw Error('uutf mismatch');
  if(Buffer.from(__minecraftPayloadDecode({textContent:encoded,getAttribute:()=>'uutf'})).toString('hex')!==hex) throw Error('payload uutf mismatch');
}
for(const invalid of ['', 'AAAA', 'AAAAA\x00', 'AAAAA\r', 'AAAAA<', 'AAAAA>', 'AAAAA\u0080', 'AAAAA\u009f', 'AAAAA\uD800', 'AAAAA\uFFFE']) {
  let rejected=false;
  try { __minecraftUutfDecode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid uutf accepted: '+JSON.stringify(invalid));
}
for(const [encoded,hex] of vectors.xutf2) {
  if(Buffer.from(__minecraftXutf2Decode(encoded)).toString('hex')!==hex) throw Error('xutf2 mismatch');
  if(Buffer.from(__minecraftPayloadDecode({textContent:encoded,getAttribute:()=>'xutf2'})).toString('hex')!==hex) throw Error('payload xutf2 mismatch');
}
for(const invalid of ['', 'AAAA', '     \x00', '     \x08', '     \r', '     <', '     >', '     &', '     \x7f', '     \u0080', '     \uD800', '     \uFFFE']) {
  let rejected=false;
  try { __minecraftXutf2Decode(invalid); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid xutf2 accepted: '+JSON.stringify(invalid));
}
(async()=>{
 const gzip=Buffer.from(vectors.valid.at(-1),'base64');
 const native=globalThis.DecompressionStream;
 globalThis.DecompressionStream=undefined;
 let unavailable=false;
 try { await __minecraftXZDecode(gzip); } catch(e) { unavailable=/DecompressionStream unavailable/.test(e.message); }
 globalThis.DecompressionStream=native;
 if(!unavailable) throw Error('missing native decoder was not reported');
 for(const text of vectors.valid) {
  const bytes=Buffer.from(text,'base64');
  const a=await __minecraftXZDecode(bytes,bytes.subarray(0,8).toString()==='MCGC001\0'?undefined:loader);
  if(Object.getPrototypeOf(a)!==null) throw Error('archive has an inherited prototype');
  for(const [name,hex] of Object.entries(vectors.expected)) {
   if(Buffer.from(a[name]).toString('hex')!==hex) throw Error('archive bytes differ: '+name);
  }
 }
 for(const text of vectors.invalid) {
  let rejected=false;
  try { await __minecraftXZDecode(Buffer.from(text,'base64'),loader); } catch(e) { rejected=true; }
  if(!rejected) throw Error('invalid container accepted');
 }
 const loaderMod = new WebAssembly.Module(loader);
 const ppmdJobs = [];
 for(const v of vectors.ppmd7_valid) {
  const src = Buffer.from(v.packed, 'base64');
  const got = await __minecraftPpmd7Decode(src, v.out_len, v.order, v.mem_mb, loaderMod);
  if(Buffer.from(got).toString('hex') !== v.hex) throw Error('ppmd7 mismatch: ' + v.name);
  ppmdJobs.push({ src, outLen: v.out_len, order: v.order, memMb: v.mem_mb });
 }
 const batchGot = await __minecraftPpmd7DecodeBatch(ppmdJobs, loaderMod);
 for(let bi = 0; bi < vectors.ppmd7_valid.length; bi++) {
  if(Buffer.from(batchGot[bi]).toString('hex') !== vectors.ppmd7_valid[bi].hex) throw Error('ppmd7 batch mismatch: ' + vectors.ppmd7_valid[bi].name);
 }
 const ppmdPackGot = await __minecraftPpmd7PackDecode(Buffer.from(vectors.ppmd7_pack, 'base64'), loaderMod);
 if(Object.getPrototypeOf(ppmdPackGot) !== null) throw Error('ppmd7 pack has inherited prototype');
 for(const v of vectors.ppmd7_valid) {
  if(Buffer.from(ppmdPackGot[v.name]).toString('hex') !== v.hex) throw Error('ppmd7 pack mismatch: ' + v.name);
 }
 const repacked = __minecraftArchivePack(ppmdPackGot);
 const reunpacked = __minecraftArchiveUnpack(repacked);
 for(const v of vectors.ppmd7_valid) {
  if(Buffer.from(reunpacked[v.name]).toString('hex') !== v.hex) throw Error('archive pack/unpack mismatch: ' + v.name);
 }
 for(const v of vectors.ppmd7_invalid) {
  let rejected = false;
  try { await __minecraftPpmd7Decode(Buffer.from(v.packed, 'base64'), v.out_len, v.order, v.mem_mb, loaderMod); } catch(e) { rejected = true; }
  if(!rejected) throw Error('invalid ppmd7 accepted: ' + v.name);
 }
 console.log('XZ_GZIP_SOURCE_PASS exact bytes; malformed streams/archives/ppmd7 rejected; bounded output; prototype/opaque names safe; no host imports');
})().catch(e=>{console.error(e);process.exitCode=1});
"""
    with tempfile.NamedTemporaryFile(suffix=".wasm", delete=False) as compiled:
        compiled.write(loader)
        compiled_path = compiled.name
    vectors_path = None
    try:
        samples = [bytes(range(256)) * 31, b"", *(bytes((n + i * 73) & 255 for i in range(n)) for n in range(1, 258)),
                   *(bytes([255]) * n for n in range(1, 9)), *(bytes([0]) * n for n in range(1, 16)),
                   b"</script></SCRIPT><!--<!/</<\\0\\r\\\\\\L\x00\x0d\\",
                   b"".join(b"<" + bytes((x,)) for x in range(256)) + b"<"]
        b122_vecs = []
        xutf_vecs = []
        w1252_vecs = []
        uutf_vecs = []
        xutf2_vecs = []
        for data in samples:
            h = html85(data)
            assert "<" not in h
            assert base64.b85decode(h.replace(".", "<")) == data
            b = base122_html_encode(data)
            assert not any(c in b for c in '\x00\n\r"&<\\')
            assert not any(0x80 <= ord(c) <= 0x9F for c in b)
            assert base122_html_decode(b) == data
            b122_vecs.append((b, data.hex()))
            x = xml_utf8_encode(data)
            assert not any(c in x for c in '<>&\n\r')
            assert not any(ord(c) <= 0x08 or (0x0B <= ord(c) <= 0x1F) or ord(c) == 0x7F or (0x80 <= ord(c) <= 0x9F) for c in x)
            assert xml_utf8_decode(x) == data
            p = xml.parsers.expat.ParserCreate()
            p.Parse(("<r>" + x + "</r>").encode("utf-8"), True)
            xutf_vecs.append((x, data.hex()))
            w = win1252_html_encode(data)
            assert b"\x00" not in w and b"\x0d" not in w
            assert not re.search(rb"</script|<!--|</|<!", w, re.I)
            assert win1252_html_decode(w) == data
            assert win1252_html_decode(win1252_bytes_to_str(w)) == data
            w1252_vecs.append((base64.b64encode(w).decode("ascii"), data.hex()))
            u = uutf_html_encode(data, zig=zig)
            assert not any(c in u for c in "\x00\r<>")
            assert not any(0x80 <= ord(c) <= 0x9F or 0xD800 <= ord(c) <= 0xDFFF or ord(c) >= 0xFFFE for c in u)
            assert uutf_html_decode(u) == data
            uutf_vecs.append((u, data.hex()))
            x2 = xutf2_xml_encode(data, zig=zig)
            assert not any(c in x2 for c in "<>&\r")
            assert not any(ord(c) <= 0x08 or (0x0B <= ord(c) <= 0x1F) or ord(c) == 0x7F or (0x80 <= ord(c) <= 0x9F) for c in x2)
            assert xutf2_xml_decode(x2) == data
            p2 = xml.parsers.expat.ParserCreate()
            p2.Parse(("<r>" + x2 + "</r>").encode("utf-8"), True)
            xutf2_vecs.append((x2, data.hex()))
        # High-miss binary burst: triggers PPMD_UPDATE_PROB_1 down to its floor (>1000 misses in a 1-state binary context)
        bin_miss_burst = b"".join(bytes((0xAA, (i * 37 + 1) & 255)) for i in range(4000))
        ppmd7_cases = [
            ("empty", b"", 16, 4),
            ("tiny", b"Hello PPMd7! " * 5, 8, 4),
            ("json_like", (b'{"block":"minecraft:stone","props":{"facing":"north","id":123}}\n' * 120), 16, 4),
            ("bin_miss_burst", bin_miss_burst, 8, 4),
            ("oom_restart_1m", (bytes((i * 73 + (i >> 3) * 19 + (i & 31)) & 255 for i in range(60000)) + b'{"k":"v"}\n' * 12000), 16, 1),
        ]
        ppmd7_pack_bytes = pack_ppmd7_pack(ppmd7_cases, zig=zig)
        ppmd7_pack_check = unpack_ppmd7_pack(ppmd7_pack_bytes, zig=zig)
        for pname, pdata, _, _ in ppmd7_cases:
            assert ppmd7_pack_check[pname] == pdata, f"PP7P01 roundtrip mismatch for {pname}"
        ppmd7_valid = []
        ppmd7_invalid = []
        for pname, pdata, pord, pmem in ppmd7_cases:
            enc = ppmd7_encode(pdata, order=pord, mem_mb=pmem, zig=zig)
            dec = ppmd7_decode(enc, len(pdata), order=pord, mem_mb=pmem, zig=zig)
            assert dec == pdata, f"ppmd7 native roundtrip mismatch for {pname}"
            ppmd7_valid.append({
                "name": pname,
                "packed": base64.b64encode(enc).decode("ascii"),
                "out_len": len(pdata),
                "order": pord,
                "mem_mb": pmem,
                "hex": pdata.hex(),
            })
        # Malformed PPMd7 vectors
        good_json_enc = base64.b64decode(ppmd7_valid[2]["packed"])
        good_json_len = ppmd7_valid[2]["out_len"]
        bad_first = bytearray(good_json_enc); bad_first[0] = 1
        ppmd7_invalid.extend([
            {"name": "empty_with_trailing", "packed": base64.b64encode(b"\x00").decode(), "out_len": 0, "order": 16, "mem_mb": 4},
            {"name": "too_short_hdr", "packed": base64.b64encode(b"\x00\x01\x02").decode(), "out_len": 10, "order": 16, "mem_mb": 4},
            {"name": "bad_leading_byte", "packed": base64.b64encode(bytes(bad_first)).decode(), "out_len": good_json_len, "order": 16, "mem_mb": 4},
            {"name": "truncated_mid", "packed": base64.b64encode(good_json_enc[:max(5, len(good_json_enc) // 2)]).decode(), "out_len": good_json_len, "order": 16, "mem_mb": 4},
            {"name": "trailing_garbage", "packed": base64.b64encode(good_json_enc + b"\x00" * 16).decode(), "out_len": good_json_len, "order": 16, "mem_mb": 4},
            {"name": "bad_order_low", "packed": base64.b64encode(good_json_enc).decode(), "out_len": good_json_len, "order": 1, "mem_mb": 4},
            {"name": "bad_order_high", "packed": base64.b64encode(good_json_enc).decode(), "out_len": good_json_len, "order": 65, "mem_mb": 4},
            {"name": "bad_mem_zero", "packed": base64.b64encode(good_json_enc).decode(), "out_len": good_json_len, "order": 16, "mem_mb": 0},
        ])
        for bv in ppmd7_invalid:
            try:
                ppmd7_decode(base64.b64decode(bv["packed"]), bv["out_len"], order=bv["order"], mem_mb=bv["mem_mb"], zig=zig)
            except ValueError:
                pass
            else:
                raise AssertionError("invalid ppmd7 accepted natively: " + bv["name"])
        with tempfile.NamedTemporaryFile("w", suffix=".json", encoding="utf-8", delete=False) as vectors:
            json.dump({"base85": [(html85(data), data.hex()) for data in samples],
                       "b122": b122_vecs,
                       "xutf": xutf_vecs,
                       "win1252": w1252_vecs,
                       "uutf": uutf_vecs,
                       "xutf2": xutf2_vecs,
                       "ppmd7_valid": ppmd7_valid,
                       "ppmd7_pack": base64.b64encode(ppmd7_pack_bytes).decode("ascii"),
                       "ppmd7_invalid": ppmd7_invalid,
                       "valid": [base64.b64encode(data).decode() for data in valid],
                       "invalid": [base64.b64encode(data).decode() for data in invalid],
                       "expected": {name: data.hex() for name, data in expected.items()}}, vectors)
            vectors_path = vectors.name
        subprocess.run(["node", "-e", node_test, browser_loader, compiled_path, vectors_path], check=True, timeout=60)
    finally:
        for p in (compiled_path, vectors_path):
            if p and os.path.exists(p):
                os.unlink(p)
    return 0

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--selfcheck", action="store_true")
    parser.add_argument("--zig", default="zig")
    args = parser.parse_args()
    raise SystemExit(selfcheck(args.zig) if args.selfcheck else parser.error("use --selfcheck"))
