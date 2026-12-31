#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Pack the staged 26.3 WASM-GC game into single offline files that open from disk.

Reads what site/ serves (the page scripts, the linked client engine, the asset shards)
and writes self-contained files that run from file:// with no server and no network
(multiplayer still needs a relay or a ws:// server):

  * two parallel XZ archives hold (1) the client WASM module (`p-wasm`) and (2) assets.bin,
    the asset index, the object pack (sounds, languages), small JSON catalogs, the TeaVM
    runtime, and large non-boot page scripts (`p-rest`); a tiny WASM xz decoder unpacks both
    in parallel across 2 inline Web Workers while overlapping WebAssembly.compile;
  * `html` uses Win1252-HTML (`--encoding win1252`, default for extreme offline builds,
    +1.18% overhead, `<meta charset="windows-1252">`
    for ultra-compact `file://` HTML); `xhtml`, `xml`, and `svg` use XML-UTF8-hybrid
    (+17.77% UTF-8 overhead, strictly XML 1.0 & expat-safe);
  * the server worker runs the same client module, started via WebWorkerTransport's embedded
    or shared-module path;
  * the chunk mesh worker starts from a blob: URL unpacked from `p-rest`.

Formats (one archive pair, several containers):

  html   ordinary HTML page
  xhtml  the same page as XHTML (application/xhtml+xml)
  xml    the same XHTML document saved as .xml; browsers render XHTML-namespaced XML and run it
  svg    an SVG document whose foreignObject holds the XHTML page

MHTML is not produced: Chrome and Edge open .mhtml archives with scripts disabled, so a game
cannot run from one.

Sounds: "sound" embeds every sound effect (no music: the 290 MB of music would push a single file
past what a browser will hold as one string); "silent" embeds none.

    python scripts/make_offline.py                                  # all formats, both variants
    python scripts/make_offline.py --formats html svg --variants silent
"""

import _lzma
import argparse
import base64
import concurrent.futures
from functools import partial
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from buildlib import artifacts, io_utils, tools
import minecraft_xz
import build_xz_decoder
from minecraft_xz import (
    archive as xz_archive,
    base122_html_decode,
    base122_html_encode,
    container as xz_container,
    format_experiment_slug,
    format_experiments_help,
    html85,
    pack_ppmd7_pack,
    pack_wasm_c01,
    parse_experiments,
    ppmd7_decode,
    ppmd7_encode,
    unpack_archive,
    unpack_container,
    unpack_ppmd7_pack,
    unpack_wasm_c01,
    uutf4_html_decode,
    uutf4_html_encode,
    uutf_html_decode,
    uutf_html_encode,
    win1252_bytes_to_str,
    win1252_html_decode,
    win1252_html_encode,
    xml_utf8_decode,
    xml_utf8_encode,
    xutf2_xml_decode,
    xutf2_xml_encode,
    xutf3_xml_decode,
    xutf3_xml_encode,
)
import asset_pack as ap
import encode_relays
from ogvp_v7 import encode_ogg_pack, ordered_shas_for_pack, OGVP_V7_JS_DECODER
from optimize_engine import sort_declarative_elem, strip_custom_sections
import wsc03
import wsc04
import wsc05
import offline_lang
import ota_sign
from mod_engine import offline as offline_engine

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(REPO, "site")
STAGE_CACHE = os.path.join(REPO, "build", "stage-cache")
OFFLINE_CACHE = os.path.join(REPO, "build", "offline-cache")
MC_OBJECTS = os.path.join(tools.default_minecraft_dir(), "assets", "objects")
DEFAULT_ZIG = os.environ.get("ZIG", "")
MESH_WORKER_SPAWN = 'new Worker(new URL("minecraft-web-mesh-worker.js", location.href))'
MESH_WORKER_RE = re.compile(r'new Worker\(\s*new URL\(\s*["\']minecraft-web-mesh-worker\.js["\']\s*,\s*location\.href\s*\)\s*\)')
PAGE_SCRIPTS = (
    "minecraft-web-auth-vault.js",
    "minecraft_blobstore.js",
    "minecraft-web-shell.js",
    "minecraft-web-openal.js",
)
PACKED_SCRIPTS = (
    ("js_net", "minecraft-web-net.js"),
    ("js_mesh", "minecraft-web-mesh.js"),
    ("js_touch", "minecraft-web-touch.js"),
    ("js_translator", "minecraft-web-jvm-translator.js"),
    ("js_bridge", "minecraft-web-jvm-bridge.js"),
    ("js_modrinth", "minecraft-web-modrinth.js"),
    ("js_mesh_worker", "minecraft-web-mesh-worker.js"),
    ("js_simd_kernels", "minecraft-web-simd-kernels.js"),
    ("js_wgsl", "minecraft-web-wgsl.js"),
    ("js_updater", "minecraft-web-updater.js"),
)
FORMATS = ("html", "xhtml", "xml", "svg")
VARIANTS = {"sound": "sfx", "silent": "none"}
XHTML_NS = "http://www.w3.org/1999/xhtml"
BG = "#ef323d"

def read(path):
    with open(path, "rb") as handle:
        return handle.read()

def mc_class_pack_bytes():
    """The staged class pack (site/mc-classes.zip.gz), unzipped so the archive's stream compressor
    packs the class files itself (3.9 MB against 6 MB as gzip)."""
    path = os.path.join(SRC, "mc-classes.zip.gz")
    if not os.path.isfile(path):
        return None
    return gzip.decompress(read(path))

def text(path):
    return read(path).decode("utf-8")

def sha256(data):
    return io_utils.bytes_sha256(data)

def _strip_png_ancillary_bytes(data):
    return io_utils.strip_png_ancillary(data)

def _opt_palette_png_bytes(raw):
    """Losslessly optimize small UI PNGs (boot-logo, favicon) to PLTE+tRNS when <=256 RGBA colors."""
    best = _strip_png_ancillary_bytes(raw)
    try:
        from PIL import Image
        im = Image.open(io.BytesIO(raw)).convert("RGBA")
        px = list(im.get_flattened_data() if hasattr(im, "get_flattened_data") else im.getdata())
        uniq = list(dict.fromkeys(px))
        if len(uniq) <= 256:
            has_alpha = any(a < 255 for _, _, _, a in uniq)
            if has_alpha:
                uniq.sort(key=lambda c: c[3])
            cmap = {c: i for i, c in enumerate(uniq)}
            p_im = Image.new("P", im.size)
            p_im.putdata([cmap[c] for c in px])
            pal = []
            for r, g, b, _ in uniq:
                pal.extend((r, g, b))
            p_im.putpalette(pal)
            save_kw = {"format": "PNG", "optimize": True, "compress_level": 9}
            if has_alpha:
                save_kw["transparency"] = bytes(c[3] for c in uniq)
            buf = io.BytesIO()
            p_im.save(buf, **save_kw)
            cand = _strip_png_ancillary_bytes(buf.getvalue())
            if len(cand) < len(best) and Image.open(io.BytesIO(cand)).convert("RGBA").tobytes() == im.tobytes():
                best = cand
    except Exception:
        pass
    return best

def data_uri(path, mime):
    raw = read(path)
    if mime == "image/png":
        raw = _opt_palette_png_bytes(raw)
    return "data:%s;base64,%s" % (mime, base64.b64encode(raw).decode("ascii"))

def _opt_nbt(data):
    if len(data) < 2 or data[:2] != b"\x1f\x8b":
        return data, False
    try:
        raw = gzip.decompress(data)
        co = zlib.compressobj(0, zlib.DEFLATED, 31)
        repacked = co.compress(raw) + co.flush()
        return repacked, True
    except Exception:
        return data, False

def _opt_zip(data):
    if len(data) < 4 or data[:2] != b"PK":
        return data, False
    try:
        src_buf = io.BytesIO(data)
        dst_buf = io.BytesIO()
        with zipfile.ZipFile(src_buf, "r") as zin, zipfile.ZipFile(dst_buf, "w", compression=zipfile.ZIP_STORED) as zout:
            for info in zin.infolist():
                payload = zin.read(info.filename)
                out_info = zipfile.ZipInfo(filename=info.filename, date_time=(1980, 1, 1, 0, 0, 0))
                out_info.compress_type = zipfile.ZIP_STORED
                out_info.external_attr = info.external_attr
                zout.writestr(out_info, payload)
        return dst_buf.getvalue(), True
    except Exception:
        return data, False

def _png_chunk(ctype, body):
    return struct.pack(">I", len(body)) + ctype + body + struct.pack(">I", zlib.crc32(ctype + body) & 0xFFFFFFFF)

def _try_lossless_plte_stored(data, stored_cand):
    """Losslessly convert <=256-color RGB/RGBA/LA PNGs to 1/2/4/8-bit PLTE(+tRNS) stored PNG when smaller."""
    if len(stored_cand) < 45:
        return stored_cand
    w, h, bd, ct, _, _, inter = struct.unpack_from(">IIBBBBB", stored_cand, 16)
    if inter != 0 or ct not in (2, 4, 6) or bd != 8 or w * h > 524288:
        return stored_cand
    try:
        from PIL import Image
        im = Image.open(io.BytesIO(data)).convert("RGBA")
        px = list(im.get_flattened_data() if hasattr(im, "get_flattened_data") else im.getdata())
        uniq = sorted(set(px), key=lambda c: (c[3], c[0], c[1], c[2]))
        if len(uniq) > 256 or not uniq:
            return stored_cand
        has_alpha = uniq[0][3] < 255
        n = len(uniq)
        pbd = 1 if n <= 2 else (2 if n <= 4 else (4 if n <= 16 else 8))
        plte = bytearray()
        trns = bytearray()
        for r, g, b, a in uniq:
            plte += bytes((r, g, b))
            if has_alpha:
                trns.append(a)
        while trns and trns[-1] == 255:
            trns.pop()
        cmap = {c: i for i, c in enumerate(uniq)}
        indices = [cmap[c] for c in px]
        scan = bytearray()
        if pbd == 8:
            for y in range(h):
                scan.append(0)
                scan += bytes(indices[y * w:(y + 1) * w])
        elif pbd == 4:
            for y in range(h):
                scan.append(0)
                row = indices[y * w:(y + 1) * w]
                for x in range(0, w, 2):
                    scan.append((row[x] << 4) | (row[x + 1] if x + 1 < w else 0))
        elif pbd == 2:
            for y in range(h):
                scan.append(0)
                row = indices[y * w:(y + 1) * w]
                for x in range(0, w, 4):
                    v = 0
                    for k in range(4):
                        v = (v << 2) | (row[x + k] if x + k < w else 0)
                    scan.append(v)
        else:
            for y in range(h):
                scan.append(0)
                row = indices[y * w:(y + 1) * w]
                for x in range(0, w, 8):
                    v = 0
                    for k in range(8):
                        v = (v << 1) | (row[x + k] if x + k < w else 0)
                    scan.append(v)
        ihdr = struct.pack(">IIBBBBB", w, h, pbd, 3, 0, 0, 0)
        parts = [b"\x89PNG\r\n\x1a\n", _png_chunk(b"IHDR", ihdr), _png_chunk(b"PLTE", bytes(plte))]
        if trns:
            parts.append(_png_chunk(b"tRNS", bytes(trns)))
        parts.append(_png_chunk(b"IDAT", zlib.compress(bytes(scan), 0)))
        parts.append(_png_chunk(b"IEND", b""))
        cand = b"".join(parts)
        if len(cand) < len(stored_cand):
            return cand
    except Exception:
        pass
    return stored_cand

def _opt_png(data):
    if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return data, False
    try:
        pos = 8
        n = len(data)
        chunks = []
        idat_indices = []
        while pos + 12 <= n:
            clen = struct.unpack_from(">I", data, pos)[0]
            ctype = data[pos + 4:pos + 8]
            end = pos + 12 + clen
            if end > n:
                return data, False
            if ctype in (b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"):
                if ctype == b"IDAT":
                    idat_indices.append(len(chunks))
                chunks.append((ctype, data[pos + 8:pos + 8 + clen], data[pos:end]))
            pos = end
        if pos != n or not idat_indices:
            return data, False
        first_idat, last_idat = idat_indices[0], idat_indices[-1]
        if last_idat - first_idat + 1 != len(idat_indices):
            return data, False
        idat_zlib = b"".join(chunks[i][1] for i in idat_indices)
        raw_scanlines = zlib.decompress(idat_zlib)
        repacked_idat = zlib.compress(raw_scanlines, level=0)
        crc = zlib.crc32(b"IDAT" + repacked_idat) & 0xFFFFFFFF
        new_idat = struct.pack(">I", len(repacked_idat)) + b"IDAT" + repacked_idat + struct.pack(">I", crc)
        parts = [b"\x89PNG\r\n\x1a\n"]
        for c in chunks[:first_idat]:
            parts.append(c[2])
        parts.append(new_idat)
        for c in chunks[last_idat + 1:]:
            parts.append(c[2])
        stored = b"".join(parts)
        return _try_lossless_plte_stored(data, stored), True
    except Exception:
        return data, False

def _opt_wgsl(data):
    try:
        s = data.decode("utf-8")
        s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
        s = re.sub(r"//[^\n]*", "", s)
        lines = [re.sub(r"[ \t]+", " ", ln.strip()) for ln in s.splitlines()]
        out = ("\n".join(ln for ln in lines if ln)).encode("utf-8")
        if out and len(out) < len(data):
            return out, True
        return data, False
    except Exception:
        return data, False

def _cache_write_atomic(path, data):
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        part = "%s.%d.part" % (path, os.getpid())
        with open(part, "wb") as handle:
            handle.write(data)
        os.replace(part, path)
    except OSError:
        pass

def _opt_compact_png(data):
    """Opt-in --experiment compact-textures: 64-color quantize large non-font/non-colormap PNGs."""
    h = sha256(data)
    cpath = os.path.join(STAGE_CACHE, "tex-compact-v2-%s.png" % h)
    if OFFLINE_CACHE and os.path.isfile(cpath):
        try:
            cached = read(cpath)
            if cached[:8] == b"\x89PNG\r\n\x1a\n":
                return cached, True
        except OSError:
            pass
    try:
        from PIL import Image
        im = Image.open(io.BytesIO(data))
        if im.mode == "P":
            im = im.convert("RGBA")
        if im.mode in ("RGBA", "LA"):
            q = im.convert("RGBA").quantize(colors=64, method=Image.Quantize.FASTOCTREE)
        else:
            q = im.convert("RGB").quantize(colors=64, method=Image.Quantize.FASTOCTREE)
        buf = io.BytesIO()
        q.save(buf, format="PNG", optimize=True)
        q_png = buf.getvalue()
        if len(q_png) < len(data):
            cand, _ = _opt_png(q_png)
            if OFFLINE_CACHE:
                _cache_write_atomic(cpath, cand)
            return cand, True
    except Exception:
        pass
    return data, False

PANO_PATHS = tuple(
    "assets/minecraft/textures/gui/title/background/panorama_%d.png" % i for i in range(6)
)
UNIFONT_PATHS = (
    "assets/minecraft/font/unifont.zip",
    "assets/minecraft/font/unifont_jp.zip",
)

def pack_panorama_webp(pano_map, compact=False):
    """Encode 6 title panorama PNGs to WebP (default 100% pixel-exact lossless; compact=True -> 512x512 lossy q=75)."""
    if len(pano_map) != 6:
        return b""
    try:
        from PIL import Image
    except ImportError:
        return b""
    out = bytearray(b"PWEBP01\x00")
    out.append(6)
    for path in PANO_PATHS:
        raw = pano_map.get(path)
        if not raw:
            return b""
        h = sha256(raw)
        tag = "pano-compact-v1" if compact else "pano-lossless-v1"
        cpath = os.path.join(STAGE_CACHE, "%s-%s.webp" % (tag, h))
        webp = None
        if OFFLINE_CACHE and os.path.isfile(cpath):
            try:
                cand = read(cpath)
                if cand[:4] == b"RIFF" and cand[8:12] == b"WEBP":
                    webp = cand
            except OSError:
                webp = None
        im = Image.open(io.BytesIO(raw))
        if im.mode == "RGBA":
            amin, amax = im.getchannel("A").getextrema()
            if amin < 255:
                return b""
            im = im.convert("RGB")
        elif im.mode != "RGB":
            im = im.convert("RGB")
        if compact and (im.width > 512 or im.height > 512):
            im = im.resize((min(512, im.width), min(512, im.height)), Image.LANCZOS)
        w, ht = im.size
        if webp is None:
            buf = io.BytesIO()
            if compact:
                im.save(buf, format="WEBP", lossless=False, quality=75, method=6)
            else:
                im.save(buf, format="WEBP", lossless=True, quality=100, method=6)
            webp = buf.getvalue()
            if not compact:
                check_im = Image.open(io.BytesIO(webp)).convert("RGB")
                if check_im.size != im.size or check_im.tobytes() != im.tobytes():
                    raise ValueError("lossless WebP pixel mismatch on " + path)
            if OFFLINE_CACHE:
                _cache_write_atomic(cpath, webp)
        else:
            chk = Image.open(io.BytesIO(webp))
            w, ht = chk.size
        pb = path.encode("utf-8")
        out += struct.pack("<HHHI", len(pb), w, ht, len(webp))
        out += pb
        out += webp
    return bytes(out)

def pack_unifont_zips(zip_map):
    """Losslessly pack unifont*.zip .hex glyph tables into compact columnar binary UHEX01 (100% byte-exact ZIP content)."""
    if not zip_map:
        return b""
    out = bytearray(b"UHEX01")
    out.append(len(zip_map))
    for asset_path, zbytes in sorted(zip_map.items()):
        ap = asset_path.encode("utf-8")
        out += struct.pack("<H", len(ap)) + ap
        with zipfile.ZipFile(io.BytesIO(zbytes), "r") as zf:
            infos = zf.infolist()
            out.append(len(infos))
            for info in infos:
                fn = info.filename.encode("utf-8")
                raw = zf.read(info.filename)
                if info.filename.lower().endswith(".hex"):
                    crlf = b"\r\n" in raw
                    trailing_nl = raw.endswith(b"\n")
                    lines = raw.splitlines()
                    hdr = bytearray()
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
                        fmt_hx = hx.hex().upper().encode("ascii")
                        if cp_b != fmt_cp or hx_b != fmt_hx:
                            ok = False
                            break
                        delta = cp - prev_cp
                        prev_cp = cp
                        if len(hx) == 16:
                            if delta == 1:
                                hdr.append(0)
                            else:
                                hdr.append(2)
                                hdr += struct.pack("<I", cp)
                            g16 += hx
                        elif len(hx) == 32:
                            if delta == 1:
                                hdr.append(1)
                            else:
                                hdr.append(3)
                                hdr += struct.pack("<I", cp)
                            g32 += hx
                        else:
                            if len(hx) > 255:
                                ok = False
                                break
                            hdr.append(4)
                            hdr += struct.pack("<IB", cp, len(hx))
                            goth += hx
                    if ok:
                        flags = (1 if crlf else 0) | 2 | (4 if trailing_nl else 0)
                        g32_lr = g32[0::2] + g32[1::2]
                        out.append(1)
                        out += struct.pack("<H", len(fn)) + fn
                        out.append(flags)
                        out += struct.pack("<IIII", len(lines), len(hdr), len(g16) // 16, len(g32) // 32)
                        out += hdr + g16 + g32_lr
                        out += struct.pack("<I", len(goth)) + goth
                        continue
                out.append(0)
                out += struct.pack("<H", len(fn)) + fn
                out += struct.pack("<I", len(raw)) + raw
    return bytes(out)

def _find_ffmpeg():
    exe = "ffmpeg.exe" if os.name == "nt" else "ffmpeg"
    return tools.find_tool("FFMPEG", "ffmpeg", [os.path.join(os.path.expanduser("~"), ".local", "bin", exe)])

def _find_node():
    exe = "node.exe" if os.name == "nt" else "node"
    return tools.find_tool("NODE", "node", [os.path.join(os.path.expanduser("~"), "AppData", "Local", "nodejs", exe)])

def _find_7z():
    found = shutil.which("7z")
    if found:
        return found
    for cand in (r"C:\Program Files\7-Zip\7z.exe", r"C:\Program Files (x86)\7-Zip\7z.exe"):
        if os.path.isfile(cand):
            return cand
    return None

def _deflate_raw_best(data):
    """Compress bytes to raw DEFLATE (RFC 1951) using zopfli / 7-Zip -mfb=258 -mpass=15 / zlib -9, picking smallest."""
    raw = bytes(data)
    try:
        import zopfli.zlib as zz
        import zopfli.zopfli as native
    except ImportError:
        zz = None
    sevenz = _find_7z()
    entry = artifacts.Entry(OFFLINE_CACHE, "boot-deflate", [
        sha256(raw), artifacts.sources(__file__), artifacts.seven_zip(sevenz),
        artifacts.sources(native.__file__, zz.__file__) if zz else None,
    ])
    hit = entry.load()
    if hit is not None and zlib.decompress(hit["data"], -15) == raw:
        return hit["data"]
    best = None
    if zz:
        best = zz.compress(raw, numiterations=30)[2:-4]
        if zlib.decompress(best, -15) != raw:
            raise ValueError("Zopfli round trip failed")
    if sevenz:
        with tempfile.TemporaryDirectory(prefix="pboot-def-") as td:
            inp = os.path.join(td, "b.bin")
            outz = os.path.join(td, "b.zip")
            with open(inp, "wb") as f:
                f.write(raw)
            subprocess.run(
                [sevenz, "a", "-tzip", "-mx=9", "-mfb=258", "-mpass=15", "-mm=Deflate", outz, inp],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60, check=True,
            )
            zbytes = read(outz)
            with zipfile.ZipFile(io.BytesIO(zbytes), "r") as zf:
                zi = zf.infolist()[0]
                if zi.compress_type == zipfile.ZIP_DEFLATED:
                    pos = zi.header_offset
                    fn_len, ex_len = struct.unpack_from("<HH", zbytes, pos + 26)
                    start = pos + 30 + fn_len + ex_len
                    cand = zbytes[start:start + zi.compress_size]
                    if zlib.decompress(cand, -15) != raw:
                        raise ValueError("7-Zip DEFLATE round trip failed")
                    if best is None or len(cand) < len(best):
                        best = cand
    co = zlib.compressobj(9, zlib.DEFLATED, -15)
    zraw = co.compress(raw) + co.flush()
    if best is None or len(zraw) < len(best):
        best = zraw
    if zlib.decompress(best, -15) != raw:
        raise ValueError("raw deflate round trip verification failed")
    entry.save({"data": best})
    return best

def _pack_p_boot(slots):
    """Pack binary/UTF-8 boot slots into [u32 count, u32 lens..., bytes...] compressed as base64 raw-deflate."""
    out = bytearray(struct.pack("<I", len(slots)))
    for s in slots:
        out += struct.pack("<I", len(s))
    for s in slots:
        out += s
    return base64.b64encode(_deflate_raw_best(bytes(out))).decode("ascii")

def _unpack_p_boot(b64_text):
    """Decode base64 raw-deflate p-boot payload back into its list of byte slots."""
    raw = zlib.decompress(base64.b64decode(re.sub(r"\s+", "", b64_text)), -15)
    if len(raw) < 4:
        raise ValueError("truncated p-boot table")
    cnt = struct.unpack_from("<I", raw, 0)[0]
    if 4 + cnt * 4 > len(raw):
        raise ValueError("truncated p-boot lengths")
    lens = struct.unpack_from("<%dI" % cnt, raw, 4)
    off = 4 + cnt * 4
    slots = []
    for ln in lens:
        if off + ln > len(raw):
            raise ValueError("truncated p-boot slot")
        slots.append(raw[off:off + ln])
        off += ln
    if off != len(raw):
        raise ValueError("trailing p-boot bytes")
    return slots

CRITICAL_BOOT_CSS = (
    "html,body{margin:0;width:100%;height:100%;overflow:hidden;background:#ef323d;color:#fff;"
    "font-family:ui-monospace,Menlo,Consolas,monospace}"
    "#game_frame{width:100%;height:100%;display:block;border:0;background:#ef323d}#log{display:none}"
    "#boot{--lh:120px;--gu:2px;position:fixed;inset:0;z-index:2000;background:#ef323d}"
    "#logo{position:absolute;left:50%;top:50%;width:calc(var(--lh)*4);height:var(--lh);"
    "transform:translate(-50%,-50%);mix-blend-mode:plus-lighter}"
    "#bar{position:absolute;left:50%;top:calc(83.25% - var(--gu)*5);transform:translateX(-50%);"
    "box-sizing:border-box;width:calc(var(--lh)*4);height:calc(var(--gu)*10);border:var(--gu) solid #fff;padding:var(--gu)}"
    "#fill{height:100%;width:0;background:#fff;transition:width .35s ease-out}"
    "#stage,#joining{position:absolute;left:0;right:0;text-align:center;font-size:13px;color:rgba(255,255,255,.78)}"
    "#stage{top:calc(83.25% + var(--gu)*5 + 12px)}"
)

P_BOOT_BOOTSTRAP = r""""use strict";
(async function () {
	// FIPS 180-4. SHA-256 uses the high halves of the first 64 SHA-512
	// constants. Keep its hot path in 32-bit arithmetic for large game packs.
	const IV = [
		0x6a09e667f3bcc908n, 0xbb67ae8584caa73bn, 0x3c6ef372fe94f82bn, 0xa54ff53a5f1d36f1n,
		0x510e527fade682d1n, 0x9b05688c2b3e6c1fn, 0x1f83d9abfb41bd6bn, 0x5be0cd19137e2179n
	];
	const K = [
		0x428a2f98d728ae22n, 0x7137449123ef65cdn, 0xb5c0fbcfec4d3b2fn, 0xe9b5dba58189dbbcn,
		0x3956c25bf348b538n, 0x59f111f1b605d019n, 0x923f82a4af194f9bn, 0xab1c5ed5da6d8118n,
		0xd807aa98a3030242n, 0x12835b0145706fben, 0x243185be4ee4b28cn, 0x550c7dc3d5ffb4e2n,
		0x72be5d74f27b896fn, 0x80deb1fe3b1696b1n, 0x9bdc06a725c71235n, 0xc19bf174cf692694n,
		0xe49b69c19ef14ad2n, 0xefbe4786384f25e3n, 0x0fc19dc68b8cd5b5n, 0x240ca1cc77ac9c65n,
		0x2de92c6f592b0275n, 0x4a7484aa6ea6e483n, 0x5cb0a9dcbd41fbd4n, 0x76f988da831153b5n,
		0x983e5152ee66dfabn, 0xa831c66d2db43210n, 0xb00327c898fb213fn, 0xbf597fc7beef0ee4n,
		0xc6e00bf33da88fc2n, 0xd5a79147930aa725n, 0x06ca6351e003826fn, 0x142929670a0e6e70n,
		0x27b70a8546d22ffcn, 0x2e1b21385c26c926n, 0x4d2c6dfc5ac42aedn, 0x53380d139d95b3dfn,
		0x650a73548baf63den, 0x766a0abb3c77b2a8n, 0x81c2c92e47edaee6n, 0x92722c851482353bn,
		0xa2bfe8a14cf10364n, 0xa81a664bbc423001n, 0xc24b8b70d0f89791n, 0xc76c51a30654be30n,
		0xd192e819d6ef5218n, 0xd69906245565a910n, 0xf40e35855771202an, 0x106aa07032bbd1b8n,
		0x19a4c116b8d2d0c8n, 0x1e376c085141ab53n, 0x2748774cdf8eeb99n, 0x34b0bcb5e19b48a8n,
		0x391c0cb3c5c95a63n, 0x4ed8aa4ae3418acbn, 0x5b9cca4f7763e373n, 0x682e6ff3d6b2b8a3n,
		0x748f82ee5defb2fcn, 0x78a5636f43172f60n, 0x84c87814a1f0ab72n, 0x8cc702081a6439ecn,
		0x90befffa23631e28n, 0xa4506cebde82bde9n, 0xbef9a3f7b2c67915n, 0xc67178f2e372532bn,
		0xca273eceea26619cn, 0xd186b8c721c0c207n, 0xeada7dd6cde0eb1en, 0xf57d4f7fee6ed178n,
		0x06f067aa72176fban, 0x0a637dc5a2c898a6n, 0x113f9804bef90daen, 0x1b710b35131c471bn,
		0x28db77f523047d84n, 0x32caab7b40c72493n, 0x3c9ebe0a15c9bebcn, 0x431d67c49c100d4cn,
		0x4cc5d4becb3e42b6n, 0x597f299cfc657e2an, 0x5fcb6fab3ad6faecn, 0x6c44198c4a475817n
	];
	const hi = x => Number(x >> 32n);
	const K32 = Uint32Array.from(K.slice(0, 64), hi);
	function sha256Hex(bytes) {
		const state = Uint32Array.from(IV, hi), w = new Uint32Array(64);
		const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.length);
		const tail = new Uint8Array(bytes.length % 64 < 56 ? 64 : 128);
		const end = bytes.length - bytes.length % 64;
		tail.set(bytes.subarray(end));
		tail[bytes.length - end] = 128;
		const pad = new DataView(tail.buffer);
		pad.setBigUint64(tail.length - 8, BigInt(bytes.length) * 8n);
		function rr(x, n) { return (x >>> n) | (x << (32 - n)); }
		for (let off = 0; off < end + tail.length; off += 64) {
			const src = off < end ? view : pad, base = off < end ? off : off - end;
			for (let i = 0; i < 16; i++) w[i] = src.getUint32(base + i * 4);
			for (let i = 16; i < 64; i++) {
				const x = w[i-15], y = w[i-2];
				w[i] = w[i-16] + (rr(x, 7) ^ rr(x, 18) ^ (x >>> 3))
					+ w[i-7] + (rr(y, 17) ^ rr(y, 19) ^ (y >>> 10));
			}
			let a = state[0], b = state[1], c = state[2], d = state[3];
			let e = state[4], f = state[5], g = state[6], h = state[7];
			for (let i = 0; i < 64; i++) {
				const t = h + (rr(e, 6) ^ rr(e, 11) ^ rr(e, 25)) + ((e & f) ^ (~e & g)) + K32[i] + w[i];
				const u = (rr(a, 2) ^ rr(a, 13) ^ rr(a, 22)) + ((a & b) ^ (b & c) ^ (a & c));
				h = g; g = f; f = e; e = (d + t) | 0; d = c; c = b; b = a; a = (t + u) | 0;
			}
			state[0] += a; state[1] += b; state[2] += c; state[3] += d;
			state[4] += e; state[5] += f; state[6] += g; state[7] += h;
		}
		return Array.from(state, x => x.toString(16).padStart(8, "0")).join("");
	}
	function sha512(bytes) {
		const mask = (1n << 64n) - 1n, state = IV.slice(), w = [];
		const buf = new Uint8Array(Math.ceil((bytes.length + 17) / 128) * 128);
		const view = new DataView(buf.buffer);
		buf.set(bytes);
		buf[bytes.length] = 128;
		view.setBigUint64(buf.length - 8, BigInt(bytes.length) * 8n);
		function rr(x, n) { return (x >> n) | ((x << (64n - n)) & mask); }
		for (let off = 0; off < buf.length; off += 128) {
			for (let i = 0; i < 16; i++) w[i] = view.getBigUint64(off + i * 8);
			for (let i = 16; i < 80; i++) {
				const x = w[i-15], y = w[i-2];
				w[i] = (w[i-16] + (rr(x, 1n) ^ rr(x, 8n) ^ (x >> 7n))
					+ w[i-7] + (rr(y, 19n) ^ rr(y, 61n) ^ (y >> 6n))) & mask;
			}
			let [a,b,c,d,e,f,g,h] = state;
			for (let i = 0; i < 80; i++) {
				const t = h + (rr(e, 14n) ^ rr(e, 18n) ^ rr(e, 41n)) + ((e & f) ^ (~e & g)) + K[i] + w[i];
				const u = (rr(a, 28n) ^ rr(a, 34n) ^ rr(a, 39n)) + ((a & b) ^ (b & c) ^ (a & c));
				h = g; g = f; f = e; e = (d + t) & mask; d = c; c = b; b = a; a = (t + u) & mask;
			}
			[a,b,c,d,e,f,g,h].forEach((v, i) => { state[i] = (state[i] + v) & mask; });
		}
		state.forEach((v, i) => view.setBigUint64(i * 8, v));
		return buf.subarray(0, 64);
	}

	// RFC 8032, extended Edwards coordinates (X:Y:Z:T).
	const P = (1n << 255n) - 19n, L = (1n << 252n) + 27742317777372353535851937790883648493n;
	const mod = x => ((x % P) + P) % P;
	function pow(x, n) {
		let r = 1n;
		for (; n; n >>= 1n) {
			if (n & 1n) r = r * x % P;
			x = x * x % P;
		}
		return r;
	}
	const D = mod(-121665n * pow(121666n, P - 2n)), I = pow(2n, (P - 1n) / 4n);
	const identity = [0n, 1n, 1n, 0n];
	function le(bytes) {
		let n = 0n;
		for (let i = bytes.length - 1; i >= 0; i--) n = (n << 8n) | BigInt(bytes[i]);
		return n;
	}
	function point(n) {
		const sign = n >> 255n, y = n & ((1n << 255n) - 1n);
		if (y >= P) return null;
		const yy = y * y % P, xx = mod((yy - 1n) * pow(D * yy + 1n, P - 2n));
		let x = pow(xx, (P + 3n) / 8n);
		if (x * x % P !== xx) x = x * I % P;
		if (x * x % P !== xx || (!x && sign)) return null;
		if ((x & 1n) !== sign) x = P - x;
		return [x, y, 1n, x * y % P];
	}
	function add([x,y,z,t], [u,v,w,s]) {
		const a = (y-x)*(v-u) % P, b = (y+x)*(v+u) % P;
		const c = 2n*D*t*s % P, d = 2n*z*w % P;
		const e = b-a, f = d-c, g = d+c, h = b+a;
		return [e*f % P, g*h % P, f*g % P, e*h % P];
	}
	function mul(p, n) {
		let r = identity;
		for (; n; n >>= 1n) {
			if (n & 1n) r = add(r, p);
			p = add(p, p);
		}
		return r;
	}
	function equal(p, q) {
		return (p[0]*q[2] - q[0]*p[2]) % P === 0n && (p[1]*q[2] - q[1]*p[2]) % P === 0n;
	}
	function verifyEd25519(message, signature, key) {
		if (signature.length !== 64 || key.length !== 32) return false;
		const s = le(signature.subarray(32)), rBytes = signature.subarray(0, 32);
		const a = point(le(key)), r = point(le(rBytes));
		if (s >= L || !a || !r || equal(mul(a, 8n), identity)) return false;
		const input = new Uint8Array(64 + message.length);
		input.set(rBytes); input.set(key, 32); input.set(message, 64);
		const k = le(sha512(input)) % L, base = point(4n * pow(5n, P - 2n) % P);
		return equal(mul(base, s), add(r, mul(a, k)));
	}
	function unbase64(s) {
		if (typeof Uint8Array.fromBase64 === "function") return Uint8Array.fromBase64(s);
		return Uint8Array.from(atob(s), c => c.charCodeAt(0));
	}
	function verifyManifest(manifest, key) {
		try {
			if (typeof manifest.payload !== "string") return null;
			const msg = new TextEncoder().encode("webcraft-ota-v1\n" + manifest.payload);
			if (!verifyEd25519(msg, unbase64(manifest.signature), unbase64(key))) return null;
			const p = JSON.parse(manifest.payload);
			for (const field of ["schemaVersion", "version", "minecraftVersion", "releaseDate"]) {
				if (manifest[field] !== p[field]) return null;
			}
			return p.schemaVersion === 1 ? p : null;
		} catch (e) { return null; }
	}
	function compareVersions(a, b) {
		const re = /^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;
		const x = re.exec(a), y = re.exec(b);
		if (!x || !y) return NaN;
		for (let i = 1; i <= 3; i++) {
			if (+x[i] !== +y[i]) return +x[i] > +y[i] ? 1 : -1;
		}
		if (!x[4] || !y[4]) return Number(!!y[4]) - Number(!!x[4]);
		const lhs = x[4].split("."), rhs = y[4].split(".");
		for (let i = 0; i < Math.min(lhs.length, rhs.length); i++) {
			const l = lhs[i], r = rhs[i];
			if (l === r) continue;
			const ln = /^\d+$/.test(l), rn = /^\d+$/.test(r);
			if (ln !== rn) return ln ? -1 : 1;
			return (ln ? +l > +r : l > r) ? 1 : -1;
		}
		return Math.sign(lhs.length - rhs.length);
	}
	Object.defineProperty(window, "__webcraftOtaCrypto", {
		value: Object.freeze({ sha256Hex, verifyEd25519, verifyManifest, compareVersions })
	});

	function meta(name) {
		const el = document.querySelector('meta[name="' + name + '"]');
		return el ? el.content || el.getAttribute("content") : "";
	}
	function openOtaDb() {
		return new Promise((resolve, reject) => {
			const req = indexedDB.open("webcraft_ota_v1", 1);
			let failed = false;
			const timer = setTimeout(fail, 5000);
			function fail() {
				failed = true;
				clearTimeout(timer);
				reject(new Error("OTA storage unavailable"));
			}
			req.onblocked = req.onerror = fail;
			req.onupgradeneeded = () => {
				req.result.createObjectStore("chunks");
				req.result.createObjectStore("meta");
			};
			req.onsuccess = () => {
				clearTimeout(timer);
				const db = req.result;
				if (failed) { db.close(); return; }
				db.onversionchange = () => db.close();
				resolve(db);
			};
		});
	}
	function get(db, store, key) {
		return new Promise((resolve, reject) => {
			const req = db.transaction(store, "readonly").objectStore(store).get(key);
			const timer = setTimeout(() => reject(new Error("OTA read timeout")), store === "meta" ? 5000 : 30000);
			req.onsuccess = () => { clearTimeout(timer); resolve(req.result); };
			req.onerror = () => { clearTimeout(timer); reject(req.error); };
		});
	}
	function variantData(parsed, variant, version) {
		const mc = version.split(".").slice(0, 2).join(".");
		if (parsed.schemaVersion !== 1 || parsed.minecraftVersion !== mc ||
			!parsed.version.startsWith(mc + ".") || !(compareVersions(parsed.version, version) > 0)) {
			throw new Error("incompatible OTA version");
		}
		const data = parsed.variants && parsed.variants[variant], chunks = data && data.chunks;
		if (!chunks || !chunks["p-boot"] || !chunks["p-wasm"] || !chunks["p-rest"] ||
			typeof data.cacheKey !== "string" || !data.cacheKey) throw new Error("invalid OTA variant");
		for (const [id, c] of Object.entries(chunks)) {
			if (!/^p-[a-z-]+$/.test(id) || !/^[a-f0-9]{64}$/.test(c.sha256) ||
				!Number.isSafeInteger(c.size) || c.size < 0 || c.path !== "chunks/" + c.sha256 + ".bin" ||
				c.enc !== (id === "p-boot" ? "raw-deflate" : "bin")) throw new Error("invalid OTA chunk");
			Object.freeze(c);
		}
		Object.freeze(chunks);
		return data;
	}
	Object.defineProperty(window, "__webcraftOtaStore", {
		value: Object.freeze({ open: openOtaDb, get, variantData })
	});

	const pendingKey = "webcraft.ota.pendingBoot";
	async function loadActive() {
		const db = await openOtaDb();
		let keep = false;
		try {
			const rec = await get(db, "meta", "active");
			const variant = meta("minecraft-has-sfx") ? "sound" : "silent";
			const version = meta("webcraft-version");
			if (!rec || rec.variant !== variant || !(compareVersions(rec.version, version) > 0)) return null;
			const previous = localStorage.getItem(pendingKey);
			if (previous === rec.version + ":2") return null;
			const parsed = verifyManifest(rec, meta("webcraft-ota-pubkey"));
			if (!parsed) throw new Error("invalid OTA signature");
			const {cacheKey, chunks} = variantData(parsed, variant, version);
			const embeddedHashes = Object.freeze(JSON.parse(meta("webcraft-ota-hashes")));
			async function readChunk(id) {
				const chunk = chunks[id];
				if (!chunk || chunk.sha256 === embeddedHashes[id]) return null;
				const value = await get(db, "chunks", chunk.sha256);
				const bytes = value instanceof Uint8Array ? value : new Uint8Array(value);
				if (!value || bytes.length !== chunk.size || sha256Hex(bytes) !== chunk.sha256) {
					throw new Error("missing or corrupt OTA " + id);
				}
				return bytes;
			}
			localStorage.setItem(pendingKey, rec.version + (previous === rec.version + ":1" ? ":2" : ":1"));
			const raw = await readChunk("p-boot");
			const parts = raw && await inflateBoot(raw);
			keep = true;
			window.__webcraftVersion = parsed.version;
			window.__webcraftOtaActive = Object.freeze({version: parsed.version, cacheKey, variant, chunks, embeddedHashes, readChunk});
			return parts;
		} finally {
			if (!keep) db.close();
		}
	}
	async function inflateBoot(raw) {
		const input = new Blob([raw]).stream().pipeThrough(new DecompressionStream("deflate-raw"));
		const buf = new Uint8Array(await new Response(input).arrayBuffer());
		const dv = new DataView(buf.buffer), count = dv.getUint32(0, true), parts = [];
		let off = 4 + count * 4;
		for (let k = 0; k < count; k++) {
			const len = dv.getUint32(4 + k * 4, true);
			parts.push(buf.subarray(off, off + len));
			off += len;
		}
		if (off !== buf.length || count < 3) throw new Error("invalid p-boot table");
		return parts;
	}
	try {
		const el = document.getElementById("p-boot");
		if (!el) throw new Error("missing p-boot payload");
		let parts;
		try {
			if (location.protocol === "file:" && !/[?&]noota=1(?:[&]|$)/.test(location.search || "") &&
				typeof indexedDB !== "undefined") parts = await loadActive();
		} catch (err) {
			console.warn("[26.3-offline] OTA unavailable, starting embedded bundle", err);
		}
		if (!parts) parts = await inflateBoot(unbase64(el.textContent.replace(/\s+/g, "")));
		el.textContent = "";
		if (el.parentNode) el.parentNode.removeChild(el);
		window.__minecraftLoaderWasmBytes = (parts[0] && parts[0].byteLength) ? parts[0].slice() : null;
		var td = new TextDecoder();
		if (parts[1] && parts[1].byteLength) {
			var st = document.createElement("style");
			st.textContent = td.decode(parts[1]);
			(document.head || document.documentElement).appendChild(st);
		}
		for (var j = 2; j < parts.length; j++) {
			if (parts[j] && parts[j].byteLength) { (0, eval)(td.decode(parts[j])); }
		}
		const shell = window.MinecraftWeb;
		if (window.__webcraftOtaActive && shell) {
			const healthy = () => {
				try { localStorage.removeItem(pendingKey); } catch (e) {}
			};
			if (shell.on) {
				shell.on("title", healthy);
				shell.on("reloaded", healthy);
				shell.on("status", text => {
					if (typeof text === "string" && text.indexOf("overlay=LoadingOverlay") < 0) healthy();
				});
			}
			// Also catch a title event that fired before the listener was attached.
			setTimeout(() => { if (shell.titleSeen || shell.inWorld) healthy(); }, 15000);
		}
	} catch (e) {
		var stEl = document.getElementById("stage");
		if (stEl) { stEl.textContent = "Boot failed: " + (e && e.message ? e.message : e); }
		console.error("[26.3-offline] p-boot failed", e);
	}
})();"""

def _put_uvarint(out, v):
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)

def _put_svarint(out, v):
    zz = (v << 1) if v >= 0 else ((-v << 1) - 1)
    _put_uvarint(out, zz)

def _get_uvarint(buf, pos):
    v = 0
    sh = 0
    while True:
        b = buf[pos]
        pos += 1
        v |= (b & 0x7F) << sh
        if not (b & 0x80):
            return v, pos
        sh += 7

def _get_svarint(buf, pos):
    zz, pos = _get_uvarint(buf, pos)
    return ((zz >> 1) ^ -(zz & 1)), pos

def pack_assets_index_bin(index_bytes_or_dict):
    """Losslessly pack sorted assets_index {path: len} into compact prefix-coded AIDX01 binary."""
    if isinstance(index_bytes_or_dict, (bytes, bytearray)):
        index_dict = json.loads(index_bytes_or_dict.decode("utf-8"))
    else:
        index_dict = index_bytes_or_dict
    items = sorted(index_dict.items())
    paths_s = bytearray()
    lens_s = bytearray()
    prev = b""
    for path, val in items:
        length = int(val[1]) if isinstance(val, list) else int(val)
        pb = path.encode("utf-8")
        lcp = 0
        m = min(len(prev), len(pb), 255)
        while lcp < m and prev[lcp] == pb[lcp]:
            lcp += 1
        suf = pb[lcp:]
        paths_s.append(lcp)
        _put_uvarint(paths_s, len(suf))
        paths_s += suf
        prev = pb
        _put_uvarint(lens_s, length)
    out = bytearray(b"AIDX01\x00\x00")
    out += struct.pack("<II", len(items), len(paths_s))
    out += paths_s
    out += lens_s
    res = bytes(out)
    if unpack_assets_index_bin(res) != {k: (int(v[1]) if isinstance(v, list) else int(v)) for k, v in items}:
        raise ValueError("AIDX01 round trip verification failed")
    return res

def unpack_assets_index_bin(buf):
    if len(buf) < 16 or buf[:8] != b"AIDX01\x00\x00":
        raise ValueError("invalid AIDX01 magic")
    n, plen = struct.unpack_from("<II", buf, 8)
    p = 16
    q = 16 + plen
    prev = b""
    res = {}
    for _ in range(n):
        lcp = buf[p]
        p += 1
        sufl, p = _get_uvarint(buf, p)
        pb = prev[:lcp] + buf[p:p + sufl]
        p += sufl
        prev = pb
        ln, q = _get_uvarint(buf, q)
        res[pb.decode("utf-8")] = ln
    if p != 16 + plen or q != len(buf):
        raise ValueError("AIDX01 stream length mismatch")
    return res

def _nbt_skip_payload(buf, pos, tag):
    if tag == 1:
        return pos + 1
    if tag == 2:
        return pos + 2
    if tag == 3:
        return pos + 4
    if tag == 4:
        return pos + 8
    if tag == 5:
        return pos + 4
    if tag == 6:
        return pos + 8
    if tag == 7:
        n = struct.unpack_from(">i", buf, pos)[0]
        return pos + 4 + n
    if tag == 8:
        n = struct.unpack_from(">H", buf, pos)[0]
        return pos + 2 + n
    if tag == 9:
        et = buf[pos]
        n = struct.unpack_from(">i", buf, pos + 1)[0]
        p = pos + 5
        for _ in range(max(0, n)):
            p = _nbt_skip_payload(buf, p, et)
        return p
    if tag == 10:
        p = pos
        while True:
            t = buf[p]
            p += 1
            if t == 0:
                return p
            nl = struct.unpack_from(">H", buf, p)[0]
            p += 2 + nl
            p = _nbt_skip_payload(buf, p, t)
    if tag == 11:
        n = struct.unpack_from(">i", buf, pos)[0]
        return pos + 4 + 4 * n
    if tag == 12:
        n = struct.unpack_from(">i", buf, pos)[0]
        return pos + 4 + 8 * n
    raise ValueError("unknown NBT tag %d" % tag)

def _parse_structure_nbt(raw):
    if len(raw) < 4 or raw[0] != 10 or raw[1] != 0 or raw[2] != 0:
        return None
    p = 3
    size_xyz = None
    blocks_span = None
    try:
        while p < len(raw):
            t = raw[p]
            p += 1
            if t == 0:
                break
            nl = struct.unpack_from(">H", raw, p)[0]
            name = raw[p + 2:p + 2 + nl]
            p += 2 + nl
            val_start = p
            p = _nbt_skip_payload(raw, p, t)
            if name == b"size" and t == 9:
                et = raw[val_start]
                cnt = struct.unpack_from(">i", raw, val_start + 1)[0]
                if et == 3 and cnt == 3:
                    size_xyz = struct.unpack_from(">iii", raw, val_start + 5)
            elif name == b"blocks" and t == 9:
                et = raw[val_start]
                cnt = struct.unpack_from(">i", raw, val_start + 1)[0]
                if et == 10 and cnt >= 0:
                    blocks_span = (val_start, p, cnt)
    except Exception:
        return None
    if p != len(raw) or size_xyz is None or blocks_span is None:
        return None
    sx, sy, sz = size_xyz
    if sx <= 0 or sy <= 0 or sz <= 0 or sx * sy * sz > 0x7FFFFFFF:
        return None
    b_start, b_end, nb = blocks_span
    q = b_start + 5
    blocks = []
    try:
        for _ in range(nb):
            order = []
            pos_xyz = None
            state = None
            nbt_bytes = None
            while True:
                t = raw[q]
                q += 1
                if t == 0:
                    break
                nl = struct.unpack_from(">H", raw, q)[0]
                nm = raw[q + 2:q + 2 + nl]
                q += 2 + nl
                vs = q
                q = _nbt_skip_payload(raw, q, t)
                if nm == b"pos" and t == 9 and raw[vs] == 3 and struct.unpack_from(">i", raw, vs + 1)[0] == 3:
                    pos_xyz = struct.unpack_from(">iii", raw, vs + 5)
                    order.append("P")
                elif nm == b"state" and t == 3:
                    state = struct.unpack_from(">i", raw, vs)[0]
                    order.append("S")
                elif nm == b"nbt" and t == 10:
                    nbt_bytes = raw[vs:q]
                    order.append("E")
                else:
                    return None
            ord_s = "".join(order)
            if pos_xyz is None or state is None or state < 0:
                return None
            if (nbt_bytes is None and ord_s != "PS") or (nbt_bytes is not None and ord_s != "EPS"):
                return None
            x, y, z = pos_xyz
            if not (0 <= x < sx and 0 <= y < sy and 0 <= z < sz):
                return None
            blocks.append((x, y, z, state, nbt_bytes))
    except Exception:
        return None
    if q != b_end:
        return None
    return raw[:b_start + 5], raw[b_end:], sx, sy, sz, blocks

def unpack_structures_snbt(buf):
    """Decode SNBT02 pack to dict {path: (is_gzip, raw_bytes)}."""
    if len(buf) < 48 or buf[:8] != b"SNBT02\x00\x00":
        raise ValueError("invalid SNBT02 magic")
    nfiles = struct.unpack_from("<I", buf, 8)[0]
    lens = struct.unpack_from("<9I", buf, 12)
    off = 48
    parts = []
    for ln in lens:
        parts.append(buf[off:off + ln])
        off += ln
    if off != len(buf):
        raise ValueError("SNBT02 length mismatch")
    paths_s, fhdr_s, tpl_s, dlin_s, st_s, exsp_s, exlen_s, exdat_s, fb_s = parts
    hdr_nbt = b"\x0a\x00\x03nbt"
    hdr_pos = b"\x09\x00\x03pos\x03\x00\x00\x00\x03"
    hdr_state = b"\x03\x00\x05state"
    p_path = p_fhdr = p_tpl = p_dlin = p_st = p_exsp = p_exlen = p_exdat = p_fb = 0
    prev_path = b""
    out_files = {}
    for _ in range(nfiles):
        lcp = paths_s[p_path]
        p_path += 1
        sufl, p_path = _get_uvarint(paths_s, p_path)
        pb = prev_path[:lcp] + paths_s[p_path:p_path + sufl]
        p_path += sufl
        prev_path = pb
        path = pb.decode("utf-8")
        kind = fhdr_s[p_fhdr]
        p_fhdr += 1
        if kind != 1:
            rlen, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
            raw = fb_s[p_fb:p_fb + rlen]
            p_fb += rlen
            out_files[path] = (kind == 0, raw)
            continue
        pre_l, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        suf_l, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        nb, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        sx, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        sy, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        sz, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        n_ex, p_fhdr = _get_uvarint(fhdr_s, p_fhdr)
        pre = tpl_s[p_tpl:p_tpl + pre_l]
        p_tpl += pre_l
        suf_b = tpl_s[p_tpl:p_tpl + suf_l]
        p_tpl += suf_l
        ex_idx = {}
        cur_i = 0
        for _ in range(n_ex):
            run, p_exsp = _get_uvarint(exsp_s, p_exsp)
            cur_i += run
            elen, p_exlen = _get_uvarint(exlen_s, p_exlen)
            ex_idx[cur_i] = exdat_s[p_exdat:p_exdat + elen]
            p_exdat += elen
            cur_i += 1
        raw = bytearray(pre)
        prev_lin = -1
        sxz = sx * sz
        for bi in range(nb):
            dlin, p_dlin = _get_svarint(dlin_s, p_dlin)
            lin = prev_lin + 1 + dlin
            prev_lin = lin
            state, p_st = _get_uvarint(st_s, p_st)
            y, rem = divmod(lin, sxz)
            x, z = divmod(rem, sz)
            exb = ex_idx.get(bi)
            if exb is not None:
                raw += hdr_nbt
                raw += exb
            raw += hdr_pos
            raw += struct.pack(">iii", x, y, z)
            raw += hdr_state
            raw += struct.pack(">i", state)
            raw.append(0)
        raw += suf_b
        out_files[path] = (True, bytes(raw))
    return out_files

def pack_structures_snbt(raw_bin, raw_idx_bytes):
    """Losslessly pack structures.bin + structures_index.json into columnar 1D-grid SNBT02 (100% byte-exact NBT)."""
    spans = _decode_index_spans(json.loads(raw_idx_bytes.decode("utf-8")))
    spans_sorted = sorted(spans.items())
    paths_s = bytearray()
    fhdr_s = bytearray()
    tpl_s = bytearray()
    dlin_s = bytearray()
    st_s = bytearray()
    exsp_s = bytearray()
    exlen_s = bytearray()
    exdat_s = bytearray()
    fb_s = bytearray()
    prev_path = b""
    ok_cnt = 0
    fb_cnt = 0
    expected = {}
    for path, (off, ln) in spans_sorted:
        pb = path.encode("utf-8")
        lcp = 0
        m = min(len(prev_path), len(pb), 255)
        while lcp < m and prev_path[lcp] == pb[lcp]:
            lcp += 1
        suf = pb[lcp:]
        paths_s.append(lcp)
        _put_uvarint(paths_s, len(suf))
        paths_s += suf
        prev_path = pb
        blob = raw_bin[off:off + ln]
        is_gz = len(blob) >= 2 and blob[:2] == b"\x1f\x8b"
        raw = gzip.decompress(blob) if is_gz else blob
        expected[path] = (is_gz, raw)
        parsed = _parse_structure_nbt(raw) if is_gz else None
        if parsed is None:
            fb_cnt += 1
            fhdr_s.append(0 if is_gz else 2)
            _put_uvarint(fhdr_s, len(raw))
            fb_s += raw
            continue
        ok_cnt += 1
        pre, suf_b, sx, sy, sz, blocks = parsed
        fhdr_s.append(1)
        _put_uvarint(fhdr_s, len(pre))
        _put_uvarint(fhdr_s, len(suf_b))
        _put_uvarint(fhdr_s, len(blocks))
        _put_uvarint(fhdr_s, sx)
        _put_uvarint(fhdr_s, sy)
        _put_uvarint(fhdr_s, sz)
        tpl_s += pre
        tpl_s += suf_b
        prev_lin = -1
        run = 0
        ex_runs = []
        for x, y, z, state, nbt_bytes in blocks:
            lin = (y * sx + x) * sz + z
            _put_svarint(dlin_s, (lin - prev_lin) - 1)
            prev_lin = lin
            _put_uvarint(st_s, state)
            if nbt_bytes is not None:
                ex_runs.append(run)
                _put_uvarint(exlen_s, len(nbt_bytes))
                exdat_s += nbt_bytes
                run = 0
            else:
                run += 1
        _put_uvarint(fhdr_s, len(ex_runs))
        for r in ex_runs:
            _put_uvarint(exsp_s, r)
    streams = (paths_s, fhdr_s, tpl_s, dlin_s, st_s, exsp_s, exlen_s, exdat_s, fb_s)
    out = bytearray(b"SNBT02\x00\x00")
    out += struct.pack("<I", len(spans_sorted))
    for st in streams:
        out += struct.pack("<I", len(st))
    for st in streams:
        out += st
    packed = bytes(out)
    check = unpack_structures_snbt(packed)
    if check != expected:
        raise ValueError("SNBT02 round trip verification failed")
    return packed, ok_cnt, fb_cnt

def _transcode_sfx_opus(sfx_paths, audio_mode, staged_audio_tag=None, *, use_cache=True):
    """Opt-in --experiment super-compressed-audio / ultra-audio / aac-audio: ffmpeg transcode with disk cache."""
    ffmpeg = _find_ffmpeg()
    if audio_mode == "ultra-audio":
        profile = "opus8k-voip-webm"
        ext = ".webm"
        codec_label = "WebM Opus"
        ff_args = ["-c:a", "libopus", "-ac", "1", "-b:a", "8k", "-vbr", "on",
                   "-compression_level", "10", "-application", "voip", "-f", "webm"]
        valid_fn = lambda d: d[:4] == b"\x1a\x45\xdf\xa3"
    elif audio_mode == "aac-audio":
        profile = "aac24k-m4a"
        ext = ".m4a"
        codec_label = "M4A AAC-LC"
        ff_args = ["-c:a", "aac", "-ac", "1", "-b:a", "24k", "-movflags", "+faststart", "-f", "ipod"]
        valid_fn = lambda d: len(d) >= 8 and d[4:8] == b"ftyp"
    else:
        profile = "opus16k-audio-webm"
        ext = ".webm"
        codec_label = "WebM Opus"
        ff_args = ["-c:a", "libopus", "-ac", "1", "-b:a", "16k", "-vbr", "on",
                   "-compression_level", "10", "-application", "audio", "-f", "webm"]
        valid_fn = lambda d: d[:4] == b"\x1a\x45\xdf\xa3"
    cache_dir = os.path.join(STAGE_CACHE, "exp-audio-" + profile)
    if use_cache:
        os.makedirs(cache_dir, exist_ok=True)
    items = sorted(sfx_paths.items())

    def _one(pair):
        sha, src_path = pair
        if staged_audio_tag is None or staged_audio_tag == audio_mode:
            try:
                src_head = read(src_path)
                if valid_fn(src_head):
                    # Already in target experimental audio format (e.g., staged via matching --experiment); avoid double-transcoding!
                    return sha, src_head, True
            except OSError:
                pass
        cfile = os.path.join(cache_dir, sha + ext)
        if use_cache and os.path.isfile(cfile):
            try:
                data = read(cfile)
                if valid_fn(data):
                    return sha, data, True
            except OSError:
                pass
        if not ffmpeg:
            raise RuntimeError("ffmpeg not found (required for --experiment %s; install ffmpeg or set FFMPEG)" % audio_mode)
        with tempfile.NamedTemporaryFile(suffix=ext, delete=False) as tf:
            tmp_p = tf.name
        try:
            proc = subprocess.run(
                [ffmpeg, "-y", "-v", "error", "-i", src_path, "-vn", "-sn", "-map_metadata", "-1", *ff_args, tmp_p],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
            )
            if proc.returncode != 0 or not os.path.isfile(tmp_p):
                raise RuntimeError("ffmpeg failed on %s: %s" % (sha, proc.stderr.decode("utf-8", "replace").strip()))
            data = read(tmp_p)
            if not valid_fn(data):
                raise RuntimeError("ffmpeg output for %s is not valid %s" % (sha, codec_label))
            if use_cache:
                _cache_write_atomic(cfile, data)
            return sha, data, False
        finally:
            try:
                os.unlink(tmp_p)
            except OSError:
                pass

    idx_out = bytearray(b"SFXIDX01")
    idx_out += struct.pack("<I", len(items))
    blob_parts = []
    shas = []
    cached_hits = 0
    workers = max(2, min(os.cpu_count() or 4, 8))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        for sha, data, from_cache in pool.map(_one, items):
            if from_cache:
                cached_hits += 1
            shas.append(sha)
            idx_out += bytes.fromhex(sha) + struct.pack("<I", len(data))
            blob_parts.append(data)
    concat = b"".join(blob_parts)
    print("[exp:%s] transcoded %d SFX (%d cached) -> %.2f MB raw %s (%s)" % (
        audio_mode, len(items), cached_hits, len(concat) / 1e6, codec_label, profile), flush=True)
    return bytes(idx_out), concat, shas, profile

def _opt_json(data):
    try:
        parsed = json.loads(data.decode("utf-8"))
        minified = json.dumps(parsed, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        if len(minified) < len(data):
            return minified, True
        return data, False
    except Exception:
        return data, False

def _decode_index_spans(index_obj):
    spans = {}
    cur = 0
    for path, val in index_obj.items():
        if isinstance(val, list):
            off, length = int(val[0]), int(val[1])
        else:
            off, length = cur, int(val)
            cur += length
        spans[path] = (off, length)
    return spans

def optimize_assets_bundle(assets_bytes, index_bytes, compact_textures=False, exclude_paths=None):
    """Losslessly pre-unpack gzipped .nbt, .zip, PNG IDAT zlib streams, minify .json/.mcmeta/.wgsl inside assets.bin."""
    spans = _decode_index_spans(json.loads(index_bytes.decode("utf-8")))
    exclude = set(exclude_paths) if exclude_paths else set()
    out_chunks = []
    new_index = {}
    counts = {"nbt": 0, "zip": 0, "png": 0, "json": 0, "wgsl": 0, "compact_png": 0}
    for path in sorted(spans):
        if path in exclude:
            continue
        off, length = spans[path]
        data = assets_bytes[off:off + length]
        low = path.lower()
        if low.endswith(".nbt"):
            data, ok = _opt_nbt(data)
            if ok:
                counts["nbt"] += 1
        elif low.endswith(".zip"):
            data, ok = _opt_zip(data)
            if ok:
                counts["zip"] += 1
        elif low.endswith(".png"):
            if compact_textures and length >= 16384 and "/font/" not in low and "/colormap/" not in low:
                data, c_ok = _opt_compact_png(data)
                if c_ok:
                    counts["compact_png"] += 1
                else:
                    data, ok = _opt_png(data)
                    if ok:
                        counts["png"] += 1
            else:
                data, ok = _opt_png(data)
                if ok:
                    counts["png"] += 1
        elif low.endswith(".json") or low.endswith(".mcmeta"):
            data, ok = _opt_json(data)
            if ok:
                counts["json"] += 1
        elif low.endswith(".wgsl"):
            data, ok = _opt_wgsl(data)
            if ok:
                counts["wgsl"] += 1
        new_index[path] = len(data)
        out_chunks.append(data)
    new_index_bytes = json.dumps(new_index, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return b"".join(out_chunks), new_index_bytes, counts

def object_pack(sounds_mode, use_ogvp=True, zig="zig", experiments=(), staged_audio_tag=None, fast_raw_sfx=False, use_cache=True):
    served = gzip.decompress(read(os.path.join(SRC, "objects.bin.gz")))
    served_map = json.loads(text(os.path.join(SRC, "objects_sha.json")))
    sounds = json.loads(text(os.path.join(SRC, "sounds_index.json")))
    languages = json.loads(text(os.path.join(SRC, "lang_index.json")))
    exp_set = set(experiments or ())
    english_only = "english-only" in exp_set
    audio_exp = "ultra-audio" if "ultra-audio" in exp_set else (
        "super-compressed-audio" if "super-compressed-audio" in exp_set else (
            "aac-audio" if "aac-audio" in exp_set else None
        )
    )
    if english_only:
        languages["files"] = {name: sha for name, sha in languages.get("files", {}).items()
                              if name == "en_us" or name.startswith("en_")}
        languages["languages"] = {name: info for name, info in languages.get("languages", {}).items()
                                  if name == "en_us" or name.startswith("en_")}
    else:
        allow_langs = offline_lang.OFFLINE_POPULAR_LANGUAGES
        languages["files"] = {name: sha for name, sha in languages.get("files", {}).items()
                              if name in allow_langs}
        languages["languages"] = {name: info for name, info in languages.get("languages", {}).items()
                                  if name == "en_us" or name in allow_langs}
    keep_lang_shas = set(languages.get("files", {}).values())
    chunks, sha_map, offset = [], {}, 0
    for sha, (start, length) in served_map.items():
        if english_only and sha not in keep_lang_shas:
            continue
        raw, _ = _opt_json(served[start:start + length])
        chunks.append(raw)
        sha_map[sha] = [offset, len(raw)]
        offset += len(raw)
    missing = 0
    ogvp_paths = {}
    ogvp_blobs = {}
    exp_audio_paths = {}
    raw_sfx_blobs = {}
    if sounds_mode != "none":
        for name, sha in sorted(sounds.items()):
            if sha in sha_map or sha in ogvp_paths or sha in exp_audio_paths or sha in raw_sfx_blobs:
                continue
            if sounds_mode == "sfx" and ("/music/" in name or "/records/" in name):
                continue
            # Avoid two extra stat calls per loose sound on warm Windows builds.
            path = os.path.join(SRC, "objects", sha[:2], sha)
            try:
                data = read(path)
            except FileNotFoundError:
                path = os.path.join(MC_OBJECTS, sha[:2], sha)
                try:
                    data = read(path)
                except FileNotFoundError:
                    missing += 1
                    continue
            if not audio_exp and not fast_raw_sfx and use_ogvp and len(data) >= 64 and data[:4] == b"OggS":
                # encode_ogg_pack verifies the original SHA-1 and hashes these
                # same immutable bytes with SHA-256, including on cache hits.
                ogvp_paths[sha] = path
                ogvp_blobs[sha] = data
                continue
            if hashlib.sha1(data).hexdigest() != sha:
                raise ValueError("object %s does not match its hash" % path)
            if audio_exp:
                exp_audio_paths[sha] = path
            elif fast_raw_sfx:
                raw_sfx_blobs[sha] = data
            else:
                chunks.append(data)
                sha_map[sha] = [offset, len(data)]
                offset += len(data)
    if missing:
        print("warning: %d sound objects missing from %s" % (missing, MC_OBJECTS))

    lang_blobs = {}
    missing_langs = 0
    if not english_only:
        for code, sha in sorted(languages.get("files", {}).items()):
            if sha in sha_map:
                continue
            lpath = os.path.join(SRC, "objects", sha[:2], sha)
            if not os.path.isfile(lpath):
                lpath = os.path.join(MC_OBJECTS, sha[:2], sha)
            if not os.path.isfile(lpath):
                missing_langs += 1
                continue
            ldata = read(lpath)
            if hashlib.sha1(ldata).hexdigest() != sha:
                raise ValueError("language object %s does not match its hash" % lpath)
            lang_blobs[code] = ldata
        if missing_langs:
            print("warning: %d language objects missing from %s and %s" % (missing_langs, SRC, MC_OBJECTS))

    ogvp_meta, ogvp_audio, ogvp_wasm, ogvp_shas = b"", b"", b"", []
    sfx_idx, sfx_concat, sfx_shas, sfx_profile = b"", b"", [], ""
    if exp_audio_paths:
        sfx_idx, sfx_concat, sfx_shas, sfx_profile = _transcode_sfx_opus(
            exp_audio_paths, audio_exp, staged_audio_tag=staged_audio_tag, use_cache=use_cache)
    elif raw_sfx_blobs:
        items = sorted(raw_sfx_blobs.items())
        idx_out = bytearray(b"SFXIDX01")
        idx_out += struct.pack("<I", len(items))
        blob_parts = []
        for rsha, rdata in items:
            sfx_shas.append(rsha)
            idx_out += bytes.fromhex(rsha) + struct.pack("<I", len(rdata))
            blob_parts.append(rdata)
        sfx_idx = bytes(idx_out)
        sfx_concat = b"".join(blob_parts)
        sfx_profile = "ogg-vorbis"
    elif ogvp_paths:
        ogvp_meta, ogvp_audio, ogvp_wasm = encode_ogg_pack(
            ogvp_paths, zig=zig, blobs=ogvp_blobs, use_cache=use_cache,
            sounds=[(name, sha) for name, sha in sounds.items() if sha in ogvp_paths])
        ogvp_shas = ordered_shas_for_pack(ogvp_paths)

    present = set(sha_map) | set(ogvp_paths) | set(exp_audio_paths) | set(raw_sfx_blobs)
    sounds = {name: sha for name, sha in sounds.items() if sha in present}
    languages["files"] = {name: sha for name, sha in languages["files"].items()
                          if sha in sha_map or name in lang_blobs}
    languages["languages"] = {name: info for name, info in languages["languages"].items()
                              if name == "en_us" or name in languages["files"]}
    languages.pop("lazy", None)
    return {
        "objects": b"".join(chunks),
        "sha_map": sha_map,
        "sounds": sounds,
        "languages": languages,
        "lang_blobs": lang_blobs,
        "ogvp_meta": ogvp_meta,
        "ogvp_audio": ogvp_audio,
        "ogvp_wasm": ogvp_wasm,
        "ogvp_shas": ogvp_shas,
        "sfx_idx": sfx_idx,
        "sfx_concat": sfx_concat,
        "sfx_shas": sfx_shas,
        "sfx_profile": sfx_profile,
    }

XML_PRELUDE = r"""(function () {
	var X = "http://www.w3.org/1999/xhtml";
	var D = Document.prototype;
	if (document.createElement("div").namespaceURI !== X) {
		var createNS = D.createElementNS;
		D.createElement = function (name, options) {
			return createNS.call(this, X, String(name).toLowerCase(), options);
		};
	}
	if (!document.body) {
		Object.defineProperty(document, "body", { configurable: true, get: function () {
			return document.getElementsByTagNameNS(X, "body")[0] || null;
		} });
	}
	if (!document.head) {
		Object.defineProperty(document, "head", { configurable: true, get: function () {
			return document.getElementsByTagNameNS(X, "head")[0] || null;
		} });
	}
})();"""

BOOT_SHELL = r""""use strict";
(function () {
	window.__minecraftProbeGlRenderer = function () {
		try {
			var cached = sessionStorage.getItem("minecraft-web.glRenderer");
			if (cached !== null) { return cached; }
		} catch (e) {}
		var glName = "";
		try {
			var probeCanvas = document.createElement("canvas");
			var probeGl = probeCanvas.getContext("webgl2", { powerPreference: "high-performance" });
			var dbg = probeGl && probeGl.getExtension("WEBGL_debug_renderer_info");
			glName = dbg ? String(probeGl.getParameter(dbg.UNMASKED_RENDERER_WEBGL)) : "";
			var loseP = probeGl && probeGl.getExtension("WEBGL_lose_context");
			if (loseP) { loseP.loseContext(); }
		} catch (e) { glName = ""; }
		try { sessionStorage.setItem("minecraft-web.glRenderer", glName); } catch (e) {}
		return glName;
	};
	var earlyGpuWanted = true;
	try {
		var sp = new URLSearchParams(location.search);
		if ((sp.has("webgl") && sp.get("webgl") !== "0") || sp.get("webgpu") === "0") { earlyGpuWanted = false; }
		if (sessionStorage.getItem("minecraft-web.webgpuFailed")) { earlyGpuWanted = false; }
		if (sp.get("webgpushaders") === "0" && localStorage.getItem("minecraft.shaderpack.selected")) { earlyGpuWanted = false; }
	} catch (e) {}
	window.__minecraftEarlyWebGpuWanted = !!(earlyGpuWanted && typeof navigator !== "undefined" && navigator.gpu && navigator.gpu.requestAdapter);
	window.__minecraftEarlyWebGpu = null;
	if (window.__minecraftEarlyWebGpuWanted && !window.__minecraftWebGpuState) {
		window.__minecraftWebGpuState = "probing";
		var gpuT0 = performance.now();
		window.__minecraftEarlyWebGpu = new Promise(function (resolve) {
			setTimeout(function () {
				if (window.__minecraftWebGpuState !== "probing") { resolve(null); return; }
				navigator.gpu.requestAdapter({ powerPreference: "high-performance" }).then(function (adapter) {
					if (window.__minecraftWebGpuState !== "probing") { return null; }
					if (!adapter) { window.__minecraftWebGpuState = "no adapter"; return null; }
					var limits = {};
					if (adapter.limits) {
						for (var k in adapter.limits) { limits[k] = adapter.limits[k]; }
					}
					window.__minecraftWebGpuLimits = limits;
					window.__minecraftWebGpuAdapterInfo = adapter.info || {};
					if (adapter.isFallbackAdapter) { window.__minecraftWebGpuState = "software fallback adapter"; return null; }
					var info = window.__minecraftWebGpuAdapterInfo;
					var gpuDesc = [info.vendor, info.architecture, info.device, info.description].filter(Boolean).join(" ");
					var isDiscreteRe = /NVIDIA|GeForce|RTX|GTX|Quadro|Radeon\s*(RX|Pro)|Arc\s*A\d|Apple\s*M/i;
					var isIntegratedRe = /Intel|UHD|HD Graphics|Iris|Radeon\(TM\) Graphics|Vega|Mali|Adreno/i;
					var forceWebGpu = false;
					try { var sp2 = new URLSearchParams(location.search); forceWebGpu = sp2.get("webgpu") === "1"; } catch (e) {}
					if (!forceWebGpu && gpuDesc && isIntegratedRe.test(gpuDesc) && !isDiscreteRe.test(gpuDesc)) {
						try {
							var glName = window.__minecraftProbeGlRenderer();
							if (glName && isDiscreteRe.test(glName)) {
								console.info("[26.3-gpu] WebGPU selected integrated GPU (" + gpuDesc + ") while discrete GPU (" + glName + ") is available via WebGL2; preferring discrete GPU");
								window.__minecraftWebGpuState = "discrete-webgl2-preferred: " + glName;
								return null;
							}
						} catch (e) {}
					}
					var desc = {};
					var reqFeatures = [];
					var wantFeatures = [
						"indirect-first-instance", "chromium-experimental-multi-draw-indirect",
						"timestamp-query", "float32-filterable", "float32-blendable",
						"depth-clip-control", "depth32float-stencil8", "rg11b10ufloat-renderable",
						"texture-formats-tier1", "bgra8unorm-storage"
					];
					if (adapter.features && typeof adapter.features.has === "function") {
						for (var fi = 0; fi < wantFeatures.length; fi++) {
							if (adapter.features.has(wantFeatures[fi])) { reqFeatures.push(wantFeatures[fi]); }
						}
					}
					if (reqFeatures.length) { desc.requiredFeatures = reqFeatures; }
					var reqLimits = {}, hasLimits = false;
					var desired = {
						maxBufferSize: 536870912, maxStorageBufferBindingSize: 268435456,
						maxTextureDimension2D: 16384, maxUniformBufferBindingSize: 262144,
						maxComputeWorkgroupStorageSize: 32768, maxComputeInvocationsPerWorkgroup: 1024,
						maxColorAttachments: 8, maxColorAttachmentBytesPerSample: 128,
						maxDynamicUniformBuffersPerPipelineLayout: 64,
						maxSampledTexturesPerShaderStage: 64, maxSamplersPerShaderStage: 32,
						maxInterStageShaderVariables: 32
					};
					if (adapter.limits) {
						for (var lk in desired) {
							var av = adapter.limits[lk];
							if (typeof av === "number" && isFinite(av) && av > 0) {
								reqLimits[lk] = Math.min(desired[lk], av);
								hasLimits = true;
							}
						}
					}
					if (hasLimits) { desc.requiredLimits = reqLimits; }
					return adapter.requestDevice(desc).catch(function () { return adapter.requestDevice(); }).then(function (device) {
						if (window.__minecraftWebGpuState !== "probing") { try { device.destroy(); } catch (e) {} return null; }
						window.__minecraftWebGpuDevice = device;
						window.__minecraftWebGpuState = "ready";
						window.__minecraftWebGpuProbeMs = Math.round(performance.now() - gpuT0);
						if (device.lost && typeof device.lost.then === "function") {
							device.lost.then(function (info) { window.__minecraftWebGpuState = "lost: " + (info ? info.reason : "unknown"); });
						}
						return { adapter: adapter, device: device, info: window.__minecraftWebGpuAdapterInfo };
					});
				}).catch(function (e) {
					if (window.__minecraftWebGpuState === "probing") { window.__minecraftWebGpuState = "error: " + e; }
					return null;
				}).then(resolve);
			}, 0);
		});
	}
})();
(function () {
	var shell = window.MinecraftWeb;
	var stage = shell.bootStage;
	window.addEventListener("error", function (e) { console.error(e.error || e.message); });
	window.addEventListener("unhandledrejection", function (e) { console.error(e.reason); });
	window.__minecraftOffline = true;
	window.__minecraftOfflineMode = true;
	window.__minecraftReadJvmModSources = function () { return { translator: "", bridge: "" }; };
	function payload(id) {
		var el = document.getElementById(id);
		if (!el) { throw new Error("missing embedded payload " + id); }
		var text = el.textContent;
		try { el.textContent = ""; } catch (e0) {}
		if (el.parentNode) { el.parentNode.removeChild(el); }
		return text;
	}
	function removeEl(el) {
		if (!el) { return; }
		try { el.textContent = ""; } catch (e0) {}
		if (el.parentNode) { el.parentNode.removeChild(el); }
	}
	function b64(s) {
		s = String(s || "");
		if (/\s/.test(s)) { s = s.replace(/\s+/g, ""); }
		if (!s.length) { return new Uint8Array(0); }
		if (typeof Uint8Array.fromBase64 === "function") { return Uint8Array.fromBase64(s); }
		var out = new Uint8Array(((s.length / 4) * 3) | 0), n = 0, CH = 4 * 65536;
		for (var i = 0; i < s.length; i += CH) {
			var part = atob(s.slice(i, i + CH));
			for (var j = 0; j < part.length; j++) { out[n++] = part.charCodeAt(j); }
		}
		return out.subarray(0, n);
	}
	function getCacheKey() {
		if (window.__webcraftOtaActive) return window.__webcraftOtaActive.cacheKey;
		var m = document.querySelector('meta[name="minecraft-cache-key"]');
		return m ? (m.getAttribute("content") || "") : "";
	}
	var ota = window.__webcraftOtaActive;
	function hasPayload(id) {
		return !!(ota ? ota.chunks[id] : document.getElementById(id));
	}
	async function readOtaPayload(id) {
		if (!ota) return null;
		var bytes = await ota.readChunk(id);
		if (bytes || !ota.chunks[id]) removeEl(document.getElementById(id));
		return bytes;
	}
	async function unpackInput(id) {
		var bytes = await readOtaPayload(id);
		return bytes ? { textContent: bytes, enc: "bin" } : hasPayload(id) && document.getElementById(id);
	}
	function isWasmMagic(b) {
		return b && b.byteLength >= 8 && b[0] === 0 && b[1] === 97 && b[2] === 115 && b[3] === 109;
	}
	function getLoaderInput() {
		if (window.__minecraftLoaderWasmBytes) {
			var b = window.__minecraftLoaderWasmBytes;
			window.__minecraftLoaderWasmBytes = null;
			return b;
		}
		var pl = document.getElementById("p-loader");
		return pl ? payload("p-loader") : null;
	}
	async function bootShell() {
		try {
			var wasmEl = document.getElementById("p-wasm");
			var restEl = document.getElementById("p-rest");
			var ppmdEl = document.getElementById("p-ppmd");
			var td = new TextDecoder();
			var engineBytes = await readOtaPayload("p-engine");
			var engineMeta = engineBytes ? { textContent: td.decode(engineBytes) } : document.getElementById("p-engine");
			var engineOff = /[?&]nomods=1(?:[&]|$)/.test(location.search || "");
			var engineWanted = false;
			if (engineMeta) {
				window.__minecraftEngineParts = {};
				var hasJavaModsHint = false, hasSessionHint = false;
				try { hasJavaModsHint = window.localStorage.getItem("minecraft.webmods.hasJavaMods") === "1"; } catch (eJ) {}
				try { hasSessionHint = !!window.sessionStorage.getItem("minecraft.webmods.session"); } catch (eS) {}
				if (!hasSessionHint) {
					try { hasSessionHint = !!window.localStorage.getItem("minecraft.webmods.session.fb"); } catch (eF) {}
				}
				engineWanted = engineOff || hasJavaModsHint || hasSessionHint;
			}
			window.__minecraftEngineWanted = engineWanted;
			// Defer plain compilation on modded starts. Keep the vanilla bytes in
			// their usual cache for safe mode or a subsequent unmodded start.
			function compilePlain(bytes) {
				if (engineWanted && !engineOff) { return null; }
				return WebAssembly.compile(bytes, { builtins: ["js-string"] });
			}
			var wasm = null, rest = null, compilePromise = null, warmHit = false;
			var warmExtraAssets = null, warmExtraIndex = null;
			var sfxLoaderB64 = null, pendingOfflineCacheWrite = null, offlineCache = null, structKey = null;
			var hasSfxMeta = !!document.querySelector('meta[name="minecraft-has-sfx"]');
			var hasLangMeta = ota ? hasPayload("p-lang") : !!document.querySelector('meta[name="minecraft-has-langs"]');
			// Compact mod payloads are decoded on demand, including on warm starts
			// where the vanilla streams and sounds may both be cached or absent.
			// The engine elements may still be streaming in after the bootstrap.
			var needEngineLoader = engineWanted && !engineOff;
			var requiresExtraAssets = hasPayload("p-limg");
			var jvmPromise = hasPayload("p-jvm") ? (async function () {
				var input = await unpackInput("p-jvm");
				return window.__minecraftJvmScripts(input);
			})() : null;
			if (jvmPromise) { jvmPromise.catch(function () {}); }
			var needLoaderLater = !!(needEngineLoader || hasSfxMeta || hasPayload("p-sfx") || hasPayload("p-limg") || hasLangMeta || hasPayload("p-lang"));

			var cacheKey = getCacheKey();
			var engineMetaObj = engineMeta && JSON.parse(engineMeta.textContent);
			var engineTag = engineMetaObj && engineMetaObj.cacheTag;
			var engineCacheKey = cacheKey && engineTag ? (cacheKey + ":engine2:" + engineTag) : null;
			var skipCache = /[?&]nocache=1(?:[&]|$)/.test(location.search || "");
			try {
				var curVerMeta = document.querySelector('meta[name="webcraft-version"]');
				var curVerStr = String(window.__webcraftVersion || (curVerMeta && curVerMeta.getAttribute("content")) || "").trim();
				var curOfflineStamp = [curVerStr, cacheKey || "", engineTag || ""].join("|");
				if (typeof localStorage !== "undefined" && localStorage && curOfflineStamp.replace(/\|/g, "")) {
					var prevOfflineStamp = localStorage.getItem("webcraft.offline.build.stamp") || "";
					if (prevOfflineStamp && prevOfflineStamp !== curOfflineStamp) {
						try {
							if (typeof sessionStorage !== "undefined" && sessionStorage) {
								sessionStorage.removeItem("minecraft-web.webgpuFailed");
							}
						} catch (eSs) {}
						if (typeof indexedDB !== "undefined" && indexedDB && typeof indexedDB.deleteDatabase === "function") {
							["minecraft-web-shader-cache", "minecraft_web263_mxcache"].forEach(function (dbName) {
								try { indexedDB.deleteDatabase(dbName); } catch (eDb) {}
							});
						}
					}
					if (prevOfflineStamp !== curOfflineStamp) {
						localStorage.setItem("webcraft.offline.build.stamp", curOfflineStamp);
					}
				}
			} catch (eSt) {}
			if (wasmEl && restEl) {
				offlineCache = (!skipCache && cacheKey && window.__minecraftInstallOfflineCache)
					? window.__minecraftInstallOfflineCache() : null;
				var wasmKey = cacheKey + ":wasm";
				var miscKey = cacheKey + ":misc";
				var assetsKey = cacheKey + ":assets";
				var indexKey = cacheKey + ":index";
				var extraAssetsKey = cacheKey + ":xassets";
				var extraIndexKey = cacheKey + ":xindex";
				var restKey = cacheKey + ":rest";
				structKey = cacheKey + ":structures";
				var hasStructMeta = !!document.querySelector('meta[name="minecraft-has-structures"]');
				var warmHit = false;
				var splitHintKeys = hasStructMeta
					? [wasmKey, miscKey, assetsKey, indexKey, structKey]
					: [wasmKey, miscKey, assetsKey, indexKey];
				var legacyHintKeys = hasStructMeta ? [wasmKey, restKey, structKey] : [wasmKey, restKey];
				var hasHintsFn = window.__minecraftHasCacheHints;
				var mayHaveSplit = hasHintsFn ? hasHintsFn(offlineCache, splitHintKeys) : true;
				var mayHaveLegacy = !mayHaveSplit && (!hasHintsFn || hasHintsFn(offlineCache, legacyHintKeys));
				if (offlineCache && mayHaveSplit) {
					try {
						var cachedWasmP = Promise.resolve(offlineCache.get(wasmKey)).catch(function () { return null; }).then(function (w) {
							if (isWasmMagic(w)) {
								compilePromise = compilePlain(w);
								return w;
							}
							return null;
						});
						var cachedMiscP = Promise.resolve(offlineCache.get(miscKey)).catch(function () { return null; }).then(function (rawMisc) {
							if (!rawMisc || !rawMisc.length) { return null; }
							return window.__minecraftArchiveUnpack(rawMisc);
						});
						var cachedAssetsP = Promise.resolve(offlineCache.get(assetsKey)).catch(function () { return null; });
						var cachedIndexP = Promise.resolve(offlineCache.get(indexKey)).catch(function () { return null; });
						var splitReqs = [cachedWasmP, cachedMiscP, cachedAssetsP, cachedIndexP];
						if (requiresExtraAssets) {
							splitReqs.push(
								Promise.resolve(offlineCache.get(extraAssetsKey)).catch(function () { return null; }),
								Promise.resolve(offlineCache.get(extraIndexKey)).catch(function () { return null; })
							);
						}
						var cachedQuad = await Promise.all(splitReqs);
						splitReqs = null;
						cachedWasmP = cachedMiscP = cachedAssetsP = cachedIndexP = null;
						var extraOk = !requiresExtraAssets || (cachedQuad.length >= 6 && cachedQuad[4] && cachedQuad[4].length && cachedQuad[5] && cachedQuad[5].length);
						if (cachedQuad[0] && cachedQuad[1] && cachedQuad[2] && cachedQuad[2].length && cachedQuad[3] && cachedQuad[3].length && extraOk) {
							wasm = cachedQuad[0];
							rest = cachedQuad[1];
							rest.assets = cachedQuad[2];
							var idxRaw = cachedQuad[3];
							if (idxRaw.byteLength >= 6 && idxRaw[0] === 65 && idxRaw[1] === 73 && idxRaw[2] === 68 && idxRaw[3] === 88 && idxRaw[4] === 48 && idxRaw[5] === 49) {
								rest.index_bin = idxRaw;
							} else {
								rest.index = idxRaw;
							}
							if (cachedQuad.length >= 6 && cachedQuad[4] && cachedQuad[4].length && cachedQuad[5] && cachedQuad[5].length) {
								warmExtraAssets = cachedQuad[4];
								warmExtraIndex = cachedQuad[5];
							}
							cachedQuad = null;
							warmHit = true;
						} else {
							if (window.__minecraftRemoveCacheHint) {
								if (!cachedQuad[0]) { window.__minecraftRemoveCacheHint(offlineCache, wasmKey); }
								if (!cachedQuad[1]) { window.__minecraftRemoveCacheHint(offlineCache, miscKey); }
								if (!cachedQuad[2] || !cachedQuad[2].length) { window.__minecraftRemoveCacheHint(offlineCache, assetsKey); }
								if (!cachedQuad[3] || !cachedQuad[3].length) { window.__minecraftRemoveCacheHint(offlineCache, indexKey); }
								if (requiresExtraAssets) {
									if (cachedQuad.length >= 5 && (!cachedQuad[4] || !cachedQuad[4].length)) { window.__minecraftRemoveCacheHint(offlineCache, extraAssetsKey); }
									if (cachedQuad.length >= 6 && (!cachedQuad[5] || !cachedQuad[5].length)) { window.__minecraftRemoveCacheHint(offlineCache, extraIndexKey); }
								}
							}
							cachedQuad = null;
							if (compilePromise) { compilePromise.catch(function () {}); compilePromise = null; }
							if (!hasHintsFn || hasHintsFn(offlineCache, legacyHintKeys)) { mayHaveLegacy = true; }
						}
					} catch (cacheErr) {
						if (compilePromise) { compilePromise.catch(function () {}); }
						warmHit = false; wasm = null; rest = null; warmExtraAssets = null; warmExtraIndex = null; compilePromise = null;
					}
				}
				if (!warmHit && !requiresExtraAssets && offlineCache && mayHaveLegacy) {
					try {
						var cachedWasmP2 = Promise.resolve(offlineCache.get(wasmKey)).catch(function () { return null; }).then(function (w) {
							if (isWasmMagic(w)) {
								compilePromise = WebAssembly.compile(w, { builtins: ["js-string"] });
								return w;
							}
							return null;
						});
						var cachedRestP2 = Promise.resolve(offlineCache.get(restKey)).catch(function () { return null; }).then(function (rawRest) {
							if (!rawRest || !rawRest.length) { return null; }
							return window.__minecraftArchiveUnpack(rawRest);
						});
						var cachedPair = await Promise.all([cachedWasmP2, cachedRestP2]);
						cachedWasmP2 = null; cachedRestP2 = null;
						if (cachedPair[0] && cachedPair[1]) {
							rest = cachedPair[1]; wasm = cachedPair[0]; cachedPair = null; warmHit = true;
						} else {
							if (window.__minecraftRemoveCacheHint) {
								if (!cachedPair[0]) { window.__minecraftRemoveCacheHint(offlineCache, wasmKey); }
								if (!cachedPair[1]) { window.__minecraftRemoveCacheHint(offlineCache, restKey); }
							}
							cachedPair = null;
							if (compilePromise) { compilePromise.catch(function () {}); compilePromise = null; }
						}
					} catch (cacheErr2) {
						if (compilePromise) { compilePromise.catch(function () {}); }
						warmHit = false; wasm = null; rest = null; compilePromise = null;
					}
				}
				if (warmHit) {
					removeEl(wasmEl); removeEl(restEl); removeEl(ppmdEl);
					if (rest.assets && (rest.index || rest.index_bin)) {
						removeEl(document.getElementById("p-limg"));
						needLoaderLater = !!(needEngineLoader || hasSfxMeta || hasPayload("p-sfx") || hasLangMeta || hasPayload("p-lang"));
					}
					if (needLoaderLater) { sfxLoaderB64 = getLoaderInput(); }
					else { window.__minecraftLoaderWasmBytes = null; removeEl(document.getElementById("p-loader")); }
					stage("Compiling", 40);
					console.info("[26.3-offline] warm-boot hit from IndexedDB cache");
				}
				if (!warmHit) {
					stage("Unpacking", 10);
					var loaderB64 = getLoaderInput();
					if (needLoaderLater) { sfxLoaderB64 = loaderB64; }
					var rawRestToCache = null, rawPpmdToCache = null;
					if (ota) {
						[wasmEl, restEl, ppmdEl] = await Promise.all(["p-wasm", "p-rest", "p-ppmd"].map(unpackInput));
					}
					var unpack = window.__minecraftParallelUnpack(wasmEl, restEl, loaderB64, function (kind, data, rawRestBytes, rawPpmdBytes) {
						if (kind === "wasm") {
							wasm = data;
							compilePromise = compilePlain(wasm);
							stage("Compiling", 35);
							if (pendingOfflineCacheWrite) { pendingOfflineCacheWrite.wasm = wasm; }
						} else if (kind === "rest") {
							if (offlineCache && rawRestBytes) {
								rawRestToCache = rawRestBytes;
								rawPpmdToCache = rawPpmdBytes || null;
							}
						}
					}, ppmdEl);
					loaderB64 = null;
					var wasmReadyPromise = null;
					if (unpack.restPromise) {
						var restRes = await unpack.restPromise;
						rest = restRes.rest;
						if (offlineCache) {
							pendingOfflineCacheWrite = {
								cache: offlineCache, wasmKey: wasmKey, miscKey: miscKey,
								assetsKey: assetsKey, indexKey: indexKey,
								extraAssetsKey: extraAssetsKey, extraIndexKey: extraIndexKey,
								restKey: restKey, structKey: structKey, wasm: wasm,
								rest: rawRestToCache || restRes.rawRest,
								ppmd: rawPpmdToCache || restRes.rawPpmd
							};
						}
						rawRestToCache = null; rawPpmdToCache = null;
						wasmReadyPromise = unpack.then(function (u) {
							unpack = null;
							wasm = u.wasm;
							if (!compilePromise) {
								compilePromise = compilePlain(wasm);
							}
							if (pendingOfflineCacheWrite) { pendingOfflineCacheWrite.wasm = wasm; }
							return { wasm: wasm, compilePromise: compilePromise };
						});
					} else {
						var unpacked = await unpack;
						unpack = null;
						wasm = unpacked.wasm;
						rest = unpacked.rest;
						unpacked = null;
						if (!compilePromise) {
							compilePromise = compilePlain(wasm);
						}
						if (offlineCache && (wasm || rawRestToCache)) {
							pendingOfflineCacheWrite = {
								cache: offlineCache, wasmKey: wasmKey, miscKey: miscKey,
								assetsKey: assetsKey, indexKey: indexKey,
								extraAssetsKey: extraAssetsKey, extraIndexKey: extraIndexKey,
								restKey: restKey, structKey: structKey, wasm: wasm, rest: rawRestToCache, ppmd: rawPpmdToCache
							};
						}
						rawRestToCache = null; rawPpmdToCache = null;
					}
				}
			} else {
				var xzEl = document.getElementById("p-xz");
				var loaderRaw = getLoaderInput();
				var loader = loaderRaw instanceof Uint8Array ? loaderRaw : b64(loaderRaw);
				var packed = await window.__minecraftPayloadDecodeAsync(xzEl, null, loader);
				removeEl(xzEl);
				stage("Unpacking", 10);
				var singleArchive = await window.__minecraftXZDecode(packed, loader);
				packed = loader = null;
				wasm = singleArchive.wasm.slice();
				compilePromise = WebAssembly.compile(wasm, { builtins: ["js-string"] });
				rest = singleArchive;
				singleArchive = null;
			}
			if (!rest || !rest.js_boot_main || !rest.js_boot_main.length) {
				throw new Error("missing js_boot_main in offline archive");
			}
			if (jvmPromise) {
				var scripts = await jvmPromise;
				rest.js_translator = scripts.js_translator;
				rest.js_bridge = scripts.js_bridge;
				jvmPromise = scripts = null;
			}
			(0, eval)(td.decode(rest.js_boot_main));
			rest.js_boot_main = null;
			var bootMain = window.__minecraftBootMain;
			try { delete window.__minecraftBootMain; } catch (e) { window.__minecraftBootMain = null; }
			await bootMain({
				readOtaPayload: readOtaPayload, hasPayload: hasPayload, engineMeta: engineMetaObj,
				engineWanted: engineWanted, engineOff: engineOff,
				wasm: wasm, wasmReadyPromise: typeof wasmReadyPromise !== "undefined" ? wasmReadyPromise : null,
				rest: rest, compilePromise: compilePromise,
				extraAssets: warmExtraAssets, extraIndex: warmExtraIndex,
				sfxLoaderB64: sfxLoaderB64, offlineCache: offlineCache,
				pendingOfflineCacheWrite: pendingOfflineCacheWrite,
				structKey: structKey, engineCacheKey: engineCacheKey, warmHit: warmHit
			});
		} catch (error) {
			shell.bootFailed(error);
			console.error("[26.3-offline] startup failed", error);
		}
	}
	bootShell();
})();"""

BOOT_MAIN = r""""use strict";
window.__minecraftBootMain = async function (__ctx) {
	if (typeof WebGL2RenderingContext !== "undefined") {
		// 26.3's compiler emits two forms WebGL2 rejects (same fix as the served index.html).
		var proto = WebGL2RenderingContext.prototype;
		var shaderSource = proto.shaderSource;
		var unrolled = [
			"_frag_output_00[0][0] = coefficients[0];", "_frag_output_00[0][1] = coefficients[1];",
			"_frag_output_00[0][2] = coefficients[2];", "_frag_output_00[0][3] = coefficients[3];",
			"_frag_output_00[1][0] = coefficients[4];", "_frag_output_00[1][1] = coefficients[5];",
			"_frag_output_00[1][2] = coefficients[6];", "_frag_output_00[1][3] = coefficients[7];"
		].join("\n");
		proto.shaderSource = function (shader, source) {
			var t = String(source);
			if (t.indexOf("floatfloat(") >= 0) { t = t.split("floatfloat(").join("float("); }
			if (t.indexOf("_frag_output_00") >= 0) {
				t = t.replace(/_frag_output_00\s*\[\s*attachmentIndex\s*\]\s*\[\s*i_1\s*\]\s*=\s*coefficients\s*\[\s*\(\s*attachmentIndex\s*\*\s*4\s*\)\s*\+\s*i_1\s*\]\s*;/g, unrolled);
			}
			return shaderSource.call(this, shader, t);
		};
	}
	var shell = window.MinecraftWeb;
	var stage = shell.bootStage;
	var td = new TextDecoder();
	var engineWanted = __ctx.engineWanted, engineOff = __ctx.engineOff;
	var engineMetaObj = __ctx.engineMeta, readOtaPayload = __ctx.readOtaPayload, hasPayload = __ctx.hasPayload;
	var wasm = __ctx.wasm, wasmReadyPromise = __ctx.wasmReadyPromise || null;
	var rest = __ctx.rest, compilePromise = __ctx.compilePromise;
	var warmExtraAssets = __ctx.extraAssets || null, warmExtraIndex = __ctx.extraIndex || null;
	var sfxLoaderB64 = __ctx.sfxLoaderB64, offlineCache = __ctx.offlineCache;
	var pendingOfflineCacheWrite = __ctx.pendingOfflineCacheWrite, structKey = __ctx.structKey, engineCacheKey = __ctx.engineCacheKey || null, warmHit = !!__ctx.warmHit;
	__ctx = null;
	var earlyParsedIndex = null;
	var earlyPanoramaStarted = false;
	var panoPngPromise = null;
	var deferredExtras = null;

	var PHONE_PIXEL_BUDGET = 1150000;
	var WEAK_GPU_PIXEL_BUDGET = 786432;
	var WEAK_GPU_RE = /Intel.*\b(U?HD|Iris\(R\) Graphics [56]|GMA|gen-?(?:[7-9]|1[0-2])(?:lp)?)\b|Intel\(R\) Graphics\b|Mesa Intel|Mali|\b(midgard|bifrost|valhall)\b|PowerVR|\b(img|imagination)\b|Adreno\s*(?:\(TM\)\s*)?[- ]?[1-6][0-9x]|Panfrost|Freedreno|Turnip|virgl|V3D|AMD.*(Stoney|Radeon\(TM\) R[2-5]|Vega [1-3]|610M)|SwiftShader|llvmpipe/i;
	var forcedScale = parseFloat((/[?&]scale=([0-9.]+)/.exec(location.search) || [])[1]);
	// ?renderscale=0.5 .. 1: the 3D scene is drawn at that fraction of the canvas and stretched, the interface is not
	var sceneScale = parseFloat((/[?&]renderscale=([0-9.]+)/.exec(location.search) || [])[1]);
	if (!(sceneScale >= 0.5 && sceneScale < 1)) { sceneScale = 1; }
	if (sceneScale === 1 && shell && typeof shell.hasExperiment === "function" && (shell.hasExperiment("low-res") || shell.hasExperiment("half-scale"))) {
		sceneScale = 0.75;
	}
	// A weak GPU with a pack selected draws the scene at the pixel count the old whole-canvas 0.5 gave, keeping the interface sharp.
	window.__minecraftWebSceneScale = function () {
		if (sceneScale < 1) { return sceneScale; }
		if (forcedScale >= 0.25 || !isWeakGpu() || !shaderPackSelected()) { return 1; }
		var c = document.getElementById("game_frame");
		var r = c ? window.__minecraftWebPixelRatio(c) : 1;
		return r > 0.5 ? Math.max(0.5, 0.5 / r) : 1;
	};
	// Same as index.html: laptops with weak integrated GPUs stay within WEAK_GPU_PIXEL_BUDGET (~720p)
	// and avoid HiDPI over-rendering. Avoid blocking cold unpack with a throwaway WebGL2 context.
	var weakGpu = null;
	var glProbeReady = false;
	window.__minecraftWebWeakGpuReady = false;
	function isWeakGpu() {
		if (weakGpu !== null) {
			window.__minecraftWebWeakGpuReady = true;
			return weakGpu;
		}
		try {
			var cachedWeak = sessionStorage.getItem("minecraft-web.weakGpu");
			if (cachedWeak === "1" || cachedWeak === "0") {
				weakGpu = cachedWeak === "1";
				window.__minecraftWebWeakGpuReady = true;
				return weakGpu;
			}
		} catch (e) {}
		try {
			if (typeof navigator !== "undefined" && (/\bCrOS\b/.test(navigator.userAgent || "") || (navigator.deviceMemory > 0 && navigator.deviceMemory <= 4) || (navigator.hardwareConcurrency > 0 && navigator.hardwareConcurrency <= 4))) {
				weakGpu = true;
				window.__minecraftWebWeakGpuReady = true;
				try { sessionStorage.setItem("minecraft-web.weakGpu", "1"); } catch (e2) {}
				return weakGpu;
			}
			var gpuInfo = window.__minecraftWebGpuAdapterInfo;
			if (gpuInfo) {
				var detail = [gpuInfo.architecture, gpuInfo.device, gpuInfo.description].filter(Boolean).join(" ");
				var desc = [gpuInfo.vendor, detail].filter(Boolean).join(" ");
				if (detail) {
					weakGpu = WEAK_GPU_RE.test(desc);
					window.__minecraftWebWeakGpuReady = true;
					try { sessionStorage.setItem("minecraft-web.weakGpu", weakGpu ? "1" : "0"); } catch (e2) {}
					return weakGpu;
				}
				if (desc && WEAK_GPU_RE.test(desc)) {
					weakGpu = true;
					window.__minecraftWebWeakGpuReady = true;
					try { sessionStorage.setItem("minecraft-web.weakGpu", "1"); } catch (e2) {}
					return true;
				}
			}
			if (!glProbeReady) { return false; }
			var name = window.__minecraftProbeGlRenderer ? window.__minecraftProbeGlRenderer() : "";
			weakGpu = WEAK_GPU_RE.test(name);
			window.__minecraftWebWeakGpuReady = true;
			if (name) {
				try { sessionStorage.setItem("minecraft-web.weakGpu", weakGpu ? "1" : "0"); } catch (e2) {}
			}
		} catch (e) { weakGpu = false; window.__minecraftWebWeakGpuReady = true; }
		return !!weakGpu;
	}
	window.__minecraftWebWeakGpu = isWeakGpu;
	// The game mirrors its shader pack choice here (ShaderPacks.LS_SELECTED).
	function shaderPackSelected() {
		try { return !!window.localStorage.getItem("minecraft.shaderpack.selected"); } catch (e) { return false; }
	}
	var coarseMql = (window.matchMedia && typeof window.matchMedia === "function") ? window.matchMedia("(pointer: coarse)") : null;
	var coarseCached = !!(coarseMql && coarseMql.matches);
	if (coarseMql) {
		var onCoarseChange = function (ev) { coarseCached = !!(ev ? ev.matches : coarseMql.matches); };
		if (typeof coarseMql.addEventListener === "function") { coarseMql.addEventListener("change", onCoarseChange); }
		else if (typeof coarseMql.addListener === "function") { coarseMql.addListener(onCoarseChange); }
	}
	window.__minecraftWebPixelRatio = function (c) {
		var r = window.devicePixelRatio || 1;
		if (forcedScale >= 0.25 && forcedScale <= 3) { return forcedScale; }
		var coarse = coarseCached;
		var weak = isWeakGpu();
		var css = (c.clientWidth || 1) * (c.clientHeight || 1);
		if (coarse) {
			r = Math.min(r, 2);
			if (css * r * r > PHONE_PIXEL_BUDGET) { r = Math.max(1, Math.sqrt(PHONE_PIXEL_BUDGET / css)); }
		}
		if (weak) {
			if (!coarse && r > 1) { r = 1; }
			if (css * r * r > WEAK_GPU_PIXEL_BUDGET) {
				r = Math.min(r, Math.max(0.65, Math.sqrt(WEAK_GPU_PIXEL_BUDGET / css)));
			}
		}
		return r;
	};
	function fitCanvas() {
		var c = document.getElementById("game_frame");
		if (!c || c.clientWidth <= 0 || c.clientHeight <= 0) { return; }
		var r = window.__minecraftWebPixelRatio(c);
		var w = Math.max(1, Math.round(c.clientWidth * r) | 0);
		var h = Math.max(1, Math.round(c.clientHeight * r) | 0);
		if (c.width !== w || c.height !== h) {
			c.width = w;
			c.height = h;
		}
		var crisp = r <= 0.55 ? "pixelated" : "";
		if (c.style.imageRendering !== crisp) { c.style.imageRendering = crisp; }
		if (window.__minecraftSdlCheckResize) { window.__minecraftSdlCheckResize(); }
	}
	window.addEventListener("resize", fitCanvas);
	window.addEventListener("orientationchange", fitCanvas);
	function onShaderPackChange(e) {
		if (e && e.type === "storage" && e.key && e.key !== "minecraft.shaderpack.selected") { return; }
		fitCanvas();
	}
	window.addEventListener("minecraft-web:shaderpack", onShaderPackChange);
	window.addEventListener("storage", onShaderPackChange);
	document.addEventListener("fullscreenchange", fitCanvas);
	if (window.visualViewport) {
		window.visualViewport.addEventListener("resize", fitCanvas);
	}
	fitCanvas();

	var shaderWarmStarted = false;
	function startShaderWarm(warmBytes) {
		if (shaderWarmStarted || !warmBytes || !warmBytes.length) { return; }
		if (/[?&]noshaderwarm(?:[=&]|$)/.test(location.search)) { return; }
		if (window.__minecraftWebGpuState === "ready") { return; }
		if (typeof OffscreenCanvas === "undefined" || typeof Worker === "undefined") { return; }
		shaderWarmStarted = true;
		try {
			var src = "onmessage = function (e) {\n"
				+ "  var t0 = performance.now();\n"
				+ "  try {\n"
				+ "    var w = JSON.parse(new TextDecoder().decode(new Uint8Array(e.data.buf)));\n"
				+ "    if (!w || w.v !== 1 || !w.programs || !w.programs.length) { postMessage({ n: 0 }); return; }\n"
				+ "    var gl = new OffscreenCanvas(1, 1).getContext('webgl2', { alpha: false, antialias: false, depth: false, stencil: false, powerPreference: 'high-performance' });\n"
				+ "    if (!gl) { postMessage({ n: 0 }); return; }\n"
				+ "    (w.exts || []).forEach(function (x) { try { gl.getExtension(x); } catch (err) {} });\n"
				+ "    var par = gl.getExtension('KHR_parallel_shader_compile');\n"
				+ "    var sh = [];\n"
				+ "    var shader = function (i, type) { if (!sh[i]) { var s = gl.createShader(type); gl.shaderSource(s, w.sources[i]); gl.compileShader(s); sh[i] = s; } return sh[i]; };\n"
				+ "    var progs = w.programs.map(function (p) {\n"
				+ "      var pr = gl.createProgram();\n"
				+ "      gl.attachShader(pr, shader(p.vs, gl.VERTEX_SHADER)); gl.attachShader(pr, shader(p.fs, gl.FRAGMENT_SHADER));\n"
				+ "      (p.attribs || []).forEach(function (a) { gl.bindAttribLocation(pr, a[0], a[1]); });\n"
				+ "      if (p.tf) { gl.transformFeedbackVaryings(pr, p.tf[0], p.tf[1]); }\n"
				+ "      gl.linkProgram(pr); return pr;\n"
				+ "    });\n"
				+ "    gl.flush();\n"
				+ "    var next = 0;\n"
				+ "    var poll = function () {\n"
				+ "      if (par) {\n"
				+ "        while (next < progs.length) {\n"
				+ "          if (!gl.getProgramParameter(progs[next], 0x91B1)) { setTimeout(poll, 25); return; }\n"
				+ "          next++;\n"
				+ "        }\n"
				+ "      }\n"
				+ "      var ok = 0; for (var j = 0; j < progs.length; j++) { if (gl.getProgramParameter(progs[j], gl.LINK_STATUS)) { ok++; } }\n"
				+ "      postMessage({ n: progs.length, ok: ok, id: w.id, ms: Math.round(performance.now() - t0) });\n"
				+ "      var l = gl.getExtension('WEBGL_lose_context'); if (l) { l.loseContext(); }\n"
				+ "    };\n"
				+ "    if (par) { setTimeout(poll, 25); } else { poll(); }\n"
				+ "  } catch (err) { postMessage({ n: 0, error: String(err) }); }\n"
				+ "};\n";
			var url = URL.createObjectURL(new Blob([src], { type: "text/javascript" }));
			var worker = new Worker(url);
			var finish = function () { try { worker.terminate(); } catch (e) {} URL.revokeObjectURL(url); };
			worker.onmessage = function (e) {
				var d = e.data || {};
				window.__minecraftShaderWarm = { programs: d.n, linked: d.ok, workerMs: d.ms, doneAt: Math.round(performance.now()) };
				finish();
			};
			worker.onerror = finish;
			var copy = warmBytes.slice();
			worker.postMessage({ buf: copy.buffer }, [copy.buffer]);
		} catch (e) {}
	}

	var PANO_PREFIX = "assets/minecraft/textures/gui/title/background/panorama_";
	var WGSL_MANIFEST_KEY = "assets/minecraft/shaders/wgsl/manifest.json";
	function buildParsedAssetsIndex(indexVal) {
		var obj = typeof indexVal === "string" ? JSON.parse(indexVal) : indexVal;
		if (!obj || typeof obj !== "object") { return null; }
		var keys = Object.keys(obj);
		var n = keys.length;
		var offs = new Int32Array(n);
		var lens = new Int32Array(n);
		var sorted = true;
		var cur = 0;
		var serverTotal = 0;
		var structBytes = 0;
		var clientTotal = 0;
		var hasWgsl = false;
		var panoSpans = {};
		var panoCount = 0;
		for (var i = 0; i < n; i++) {
			var k = keys[i];
			if (i > 0 && keys[i - 1] > k) { sorted = false; }
			var e = obj[k], o0, l0;
			if (Array.isArray(e)) { o0 = e[0] | 0; l0 = e[1] | 0; }
			else { o0 = cur; l0 = e | 0; cur += l0; }
			offs[i] = o0;
			lens[i] = l0;
			if (k.indexOf("assets/minecraft/") !== 0) {
				serverTotal += l0;
				if (k.indexOf("data/minecraft/structure/") === 0) { structBytes += l0; }
				else { clientTotal += l0; }
			} else {
				clientTotal += l0;
				if (k.indexOf("assets/minecraft/lang/") === 0) { serverTotal += l0; }
				else if (k === WGSL_MANIFEST_KEY) { hasWgsl = true; }
				else if (panoCount < 6 && k.length === PANO_PREFIX.length + 5 && k.indexOf(PANO_PREFIX) === 0 && k.indexOf(".png", PANO_PREFIX.length + 1) === PANO_PREFIX.length + 1) {
					var ch = k.charCodeAt(PANO_PREFIX.length);
					if (ch >= 48 && ch <= 53 && !panoSpans[k]) {
						panoSpans[k] = [o0, l0];
						panoCount++;
					}
				}
			}
		}
		var sortedKeys = keys, sortedOffs = offs, sortedLens = lens;
		if (!sorted) {
			var ord = new Array(n);
			for (var j = 0; j < n; j++) { ord[j] = j; }
			ord.sort(function (a, b) { return keys[a] < keys[b] ? -1 : (keys[a] > keys[b] ? 1 : 0); });
			sortedKeys = new Array(n);
			sortedOffs = new Int32Array(n);
			sortedLens = new Int32Array(n);
			for (var m = 0; m < n; m++) {
				var p = ord[m];
				sortedKeys[m] = keys[p];
				sortedOffs[m] = offs[p];
				sortedLens[m] = lens[p];
			}
		}
		return {
			obj: obj,
			keys: keys,
			offs: offs,
			lens: lens,
			sortedOffs: sortedOffs,
			sortedLens: sortedLens,
			joinedPaths: sortedKeys.join("\n"),
			hasWgsl: hasWgsl,
			panoramaSpans: panoSpans,
			panoramaCount: panoCount,
			structBytes: structBytes,
			clientTotal: clientTotal,
			serverTotal: serverTotal
		};
	}

	function predecodePanorama(indexInput, assetsBin) {
		if (typeof createImageBitmap !== "function" || !indexInput || !assetsBin || !assetsBin.byteLength) { return; }
		if (/[?&]nopanoramabitmap(?:[=&]|$)/.test(location.search)) { return; }
		var suffixOrder = [1, 3, 5, 4, 0, 2];
		var spans;
		if (typeof indexInput === "object" && indexInput.panoramaSpans) {
			if (indexInput.panoramaCount < 6) { return; }
			spans = indexInput.panoramaSpans;
		} else {
			var idxObj = typeof indexInput === "string" ? JSON.parse(indexInput) : indexInput;
			if (!idxObj || typeof idxObj !== "object") { return; }
			spans = {};
			var wanted = {};
			var remaining = 6;
			for (var wi = 0; wi < 6; wi++) { wanted[PANO_PREFIX + suffixOrder[wi] + ".png"] = true; }
			var keys = Object.keys(idxObj);
			var cur = 0;
			for (var ki = 0; ki < keys.length && remaining > 0; ki++) {
				var k = keys[ki], e = idxObj[k], o0, l0;
				if (Array.isArray(e)) { o0 = e[0] | 0; l0 = e[1] | 0; }
				else { o0 = cur; l0 = e | 0; cur += l0; }
				if (wanted[k]) { spans[k] = [o0, l0]; remaining--; }
			}
			if (remaining > 0) { return; }
		}
		var promises = new Array(6);
		var opts = { imageOrientation: "flipY", premultiplyAlpha: "none", colorSpaceConversion: "none" };
		for (var i = 0; i < 6; i++) {
			var sp = spans[PANO_PREFIX + suffixOrder[i] + ".png"];
			if (!sp) { return; }
			var off = sp[0], len = sp[1];
			if (!(off >= 0 && len > 0 && off + len <= assetsBin.byteLength)) { return; }
			var slice = assetsBin.subarray(off, off + len);
			promises[i] = createImageBitmap(new Blob([slice], { type: "image/png" }), opts);
		}
		var state = { source: null, promise: null, bitmaps: null, width: 0, height: 0, ready: false, consumed: false };
		state.promise = Promise.all(promises).then(function (bmps) {
			if (!bmps || bmps.length !== 6) { return null; }
			var w = bmps[0] ? (bmps[0].width | 0) : 0;
			var h = bmps[0] ? (bmps[0].height | 0) : 0;
			if (!(w > 0 && w === h)) {
				for (var k = 0; k < bmps.length; k++) { try { if (bmps[k]) { bmps[k].close(); } } catch (e) {} }
				return null;
			}
			for (var j = 1; j < 6; j++) {
				if (!bmps[j] || (bmps[j].width | 0) !== w || (bmps[j].height | 0) !== h) {
					for (var k2 = 0; k2 < bmps.length; k2++) { try { if (bmps[k2]) { bmps[k2].close(); } } catch (e) {} }
					return null;
				}
			}
			if (state.consumed) {
				for (var k3 = 0; k3 < bmps.length; k3++) { try { if (bmps[k3]) { bmps[k3].close(); } } catch (e) {} }
				return null;
			}
			state.bitmaps = bmps;
			state.width = w;
			state.height = h;
			state.ready = true;
			return bmps;
		}, function () {
			return null;
		});
		window.__minecraftPanoramaBitmaps = state;
	}

	var crc32Table = null;
	function calcCrc32(bytes, off, len) {
		if (!crc32Table) {
			crc32Table = new Uint32Array(256);
			for (var i = 0; i < 256; i++) {
				var c = i;
				for (var k = 0; k < 8; k++) { c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1); }
				crc32Table[i] = c >>> 0;
			}
		}
		var crc = 0xFFFFFFFF;
		for (var j = off, end = off + len; j < end; j++) {
			crc = crc32Table[(crc ^ bytes[j]) & 255] ^ (crc >>> 8);
		}
		return (crc ^ 0xFFFFFFFF) >>> 0;
	}

	function unpackAssetsIndexBin(buf) {
		if (!buf || buf.byteLength < 16 || buf[0] !== 65 || buf[1] !== 73 || buf[2] !== 68 || buf[3] !== 88 || buf[4] !== 48 || buf[5] !== 49) {
			throw new Error("Invalid AIDX01 assets index");
		}
		var tdLocal = new TextDecoder();
		var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
		var count = dv.getUint32(8, true);
		var pLen = dv.getUint32(12, true);
		var p = 16, q = 16 + pLen;
		var prev = new Uint8Array(0);
		var out = {};
		for (var i = 0; i < count; i++) {
			var lcp = buf[p++];
			var sl = 0, sh = 0, b;
			do { b = buf[p++]; sl |= (b & 127) << sh; sh += 7; } while (b & 128);
			var pb = new Uint8Array(lcp + sl);
			if (lcp > 0) { pb.set(prev.subarray(0, lcp), 0); }
			pb.set(buf.subarray(p, p + sl), lcp);
			p += sl;
			prev = pb;
			var ln = 0; sh = 0;
			do { b = buf[q++]; ln |= (b & 127) << sh; sh += 7; } while (b & 128);
			out[tdLocal.decode(pb)] = ln;
		}
		return out;
	}

	function encodeUncompressedRgbPng(rgba, w, h) {
		var rowLen = w * 3 + 1, rawLen = h * rowLen;
		var scan = new Uint8Array(rawLen);
		var sp = 0, rp = 0;
		for (var y = 0; y < h; y++) {
			scan[sp++] = 0;
			for (var x = 0; x < w; x++) {
				scan[sp++] = rgba[rp]; scan[sp++] = rgba[rp + 1]; scan[sp++] = rgba[rp + 2];
				rp += 4;
			}
		}
		var nBlocks = Math.ceil(rawLen / 65535);
		var idatLen = 2 + rawLen + nBlocks * 5 + 4;
		var total = 8 + 25 + (12 + idatLen) + 12;
		var out = new Uint8Array(total), dv = new DataView(out.buffer), pos = 0;
		out.set([137, 80, 78, 71, 13, 10, 26, 10], 0); pos = 8;
		dv.setUint32(pos, 13, false); out.set([73, 72, 68, 82], pos + 4);
		dv.setUint32(pos + 8, w, false); dv.setUint32(pos + 12, h, false);
		out[pos + 16] = 8; out[pos + 17] = 2;
		dv.setUint32(pos + 21, calcCrc32(out, pos + 4, 17), false); pos += 25;
		var idatChunkStart = pos;
		dv.setUint32(pos, idatLen, false); out.set([73, 68, 65, 84], pos + 4); pos += 8;
		out[pos++] = 0x78; out[pos++] = 0x01;
		var s1 = 1, s2 = 0, MOD = 65521, off = 0;
		while (off < rawLen) {
			var blen = rawLen - off; if (blen > 65535) { blen = 65535; }
			var last = (off + blen === rawLen) ? 1 : 0;
			out[pos++] = last;
			out[pos++] = blen & 255; out[pos++] = (blen >>> 8) & 255;
			var nlen = (~blen) & 65535;
			out[pos++] = nlen & 255; out[pos++] = (nlen >>> 8) & 255;
			out.set(scan.subarray(off, off + blen), pos);
			pos += blen;
			var end = off + blen, i = off;
			while (i < end) {
				var chunkEnd = i + 5552; if (chunkEnd > end) { chunkEnd = end; }
				while (i < chunkEnd) { s1 += scan[i++]; s2 += s1; }
				s1 %= MOD; s2 %= MOD;
			}
			off = end;
		}
		dv.setUint32(pos, ((s2 << 16) | s1) >>> 0, false); pos += 4;
		dv.setUint32(pos, calcCrc32(out, idatChunkStart + 4, 4 + idatLen), false); pos += 4;
		dv.setUint32(pos, 0, false); out.set([73, 69, 78, 68], pos + 4);
		dv.setUint32(pos + 8, 0xAE426082, false);
		return out;
	}

	function parsePanoWebpPack(buf) {
		if (!buf || buf.byteLength < 9) { return null; }
		var tdLocal = new TextDecoder();
		if (tdLocal.decode(buf.subarray(0, 7)) !== "PWEBP01") { return null; }
		var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
		var count = buf[8], pos = 9, entries = {};
		for (var i = 0; i < count; i++) {
			var pl = dv.getUint16(pos, true);
			var w = dv.getUint16(pos + 2, true);
			var h = dv.getUint16(pos + 4, true);
			var dl = dv.getUint32(pos + 6, true);
			pos += 10;
			var path = tdLocal.decode(buf.subarray(pos, pos + pl));
			pos += pl;
			entries[path] = { w: w, h: h, data: buf.subarray(pos, pos + dl) };
			pos += dl;
		}
		return entries;
	}

	function predecodePanoramaFromWebp(panoWebpBuf) {
		if (typeof createImageBitmap !== "function" || !panoWebpBuf || !panoWebpBuf.byteLength) { return false; }
		if (/[?&]nopanoramabitmap(?:[=&]|$)/.test(location.search)) { return false; }
		var entries = parsePanoWebpPack(panoWebpBuf);
		if (!entries) { return false; }
		var suffixOrder = [1, 3, 5, 4, 0, 2];
		var promises = new Array(6);
		var opts = { imageOrientation: "flipY", premultiplyAlpha: "none", colorSpaceConversion: "none" };
		for (var i = 0; i < 6; i++) {
			var ent = entries[PANO_PREFIX + suffixOrder[i] + ".png"];
			if (!ent || !ent.data || !ent.data.byteLength) { return false; }
			promises[i] = createImageBitmap(new Blob([ent.data], { type: "image/webp" }), opts);
		}
		var state = { source: panoWebpBuf, promise: null, bitmaps: null, width: 0, height: 0, ready: false, consumed: false };
		state.promise = Promise.all(promises).then(function (bmps) {
			if (!bmps || bmps.length !== 6) { return null; }
			var w = bmps[0] ? (bmps[0].width | 0) : 0;
			var h = bmps[0] ? (bmps[0].height | 0) : 0;
			if (!(w > 0 && w === h)) {
				for (var k = 0; k < bmps.length; k++) { try { if (bmps[k]) { bmps[k].close(); } } catch (e) {} }
				return null;
			}
			for (var j = 1; j < 6; j++) {
				if (!bmps[j] || (bmps[j].width | 0) !== w || (bmps[j].height | 0) !== h) {
					for (var k2 = 0; k2 < bmps.length; k2++) { try { if (bmps[k2]) { bmps[k2].close(); } } catch (e) {} }
					return null;
				}
			}
			if (state.consumed) {
				for (var k3 = 0; k3 < bmps.length; k3++) { try { if (bmps[k3]) { bmps[k3].close(); } } catch (e) {} }
				return null;
			}
			state.bitmaps = bmps;
			state.width = w;
			state.height = h;
			state.ready = true;
			return bmps;
		}, function () {
			return null;
		});
		window.__minecraftPanoramaBitmaps = state;
		return true;
	}

	function encodePanoramaBitmaps(decoded, restoreFlipY, closeBitmaps) {
			var out = {};
			var c = document.createElement("canvas");
			var ctx = c.getContext("2d", { willReadFrequently: true });
			if (!ctx) {
				if (closeBitmaps) {
					for (var j = 0; j < decoded.length; j++) { try { decoded[j].bmp.close(); } catch (e) {} }
				}
				return null;
			}
			for (var i = 0; i < decoded.length; i++) {
				var item = decoded[i];
				var path = item.path || (PANO_PREFIX + [1, 3, 5, 4, 0, 2][i] + ".png");
				var bmp = item.bmp || item;
				var w = bmp.width | 0, h = bmp.height | 0;
				if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
				ctx.clearRect(0, 0, w, h);
				if (restoreFlipY) {
					ctx.save();
					ctx.translate(0, h);
					ctx.scale(1, -1);
					ctx.drawImage(bmp, 0, 0);
					ctx.restore();
				} else {
					ctx.drawImage(bmp, 0, 0);
				}
				if (closeBitmaps) { try { bmp.close(); } catch (e) {} }
				var imgData = ctx.getImageData(0, 0, w, h);
				out[path] = encodeUncompressedRgbPng(imgData.data, w, h);
			}
			c.width = 1; c.height = 1;
			return out;
	}

	function reconstructPanoramaPngs(panoWebpBuf) {
		var shared = window.__minecraftPanoramaBitmaps;
		if (shared && shared.source === panoWebpBuf && shared.promise) {
			return shared.promise.then(function (bmps) {
				if (!bmps) {
					shared.promise = null;
					return reconstructPanoramaPngs(panoWebpBuf);
				}
				return encodePanoramaBitmaps(bmps, true, false);
			}, function () {
				shared.promise = null;
				return reconstructPanoramaPngs(panoWebpBuf);
			});
		}
		var entries = parsePanoWebpPack(panoWebpBuf);
		if (!entries || typeof createImageBitmap !== "function") { return Promise.resolve(null); }
		var keys = Object.keys(entries);
		if (!keys.length) { return Promise.resolve(null); }
		var opts = { premultiplyAlpha: "none", colorSpaceConversion: "none" };
		var jobs = keys.map(function (path) {
			var ent = entries[path];
			return createImageBitmap(new Blob([ent.data], { type: "image/webp" }), opts).then(function (bmp) {
				return { path: path, bmp: bmp };
			});
		});
		return Promise.all(jobs).then(function (decoded) {
			return encodePanoramaBitmaps(decoded, false, true);
		}, function () {
			return null;
		});
	}

	function parseSfxIdx(idxBytes) {
		if (!idxBytes || idxBytes.byteLength < 12) { return null; }
		var magic = "";
		for (var mi = 0; mi < 8; mi++) { magic += String.fromCharCode(idxBytes[mi]); }
		if (magic !== "SFXIDX01") { return null; }
		var dv = new DataView(idxBytes.buffer, idxBytes.byteOffset, idxBytes.byteLength);
		var count = dv.getUint32(8, true);
		var HEX = "0123456789abcdef";
		var shas = new Array(count);
		var map = Object.create(null);
		var pos = 12, cur = 0;
		for (var i = 0; i < count; i++) {
			var sha = "";
			for (var hi = 0; hi < 20; hi++) {
				var b = idxBytes[pos + hi];
				sha += HEX[(b >>> 4) & 15] + HEX[b & 15];
			}
			pos += 20;
			var len = dv.getUint32(pos, true); pos += 4;
			shas[i] = sha;
			map[sha] = [cur, len];
			cur += len;
		}
		return { shas: shas, map: map, totalBytes: cur };
	}

	function sniffAudioMime(b) {
		if (!b || b.length < 4) { return "audio/ogg"; }
		if (b[0] === 0x1A && b[1] === 0x45 && b[2] === 0xDF && b[3] === 0xA3) { return "audio/webm"; }
		if (b[0] === 0x4F && b[1] === 0x67 && b[2] === 0x67 && b[3] === 0x53) { return "audio/ogg"; }
		if (b[0] === 0x49 && b[1] === 0x44 && b[2] === 0x33) { return "audio/mpeg"; }
		if (b.length >= 8 && b[4] === 0x66 && b[5] === 0x74 && b[6] === 0x79 && b[7] === 0x70) { return "audio/mp4"; }
		return "audio/ogg";
	}

	function payload(id) {
		var el = document.getElementById(id);
		var t = el ? el.textContent : null;
		if (el) {
			try { el.textContent = ""; } catch (e0) {}
			if (el.parentNode) { el.parentNode.removeChild(el); }
		}
		return t;
	}
	function removeEl(el) {
		if (!el) { return; }
		try { el.textContent = ""; } catch (e0) {}
		if (el.parentNode) { el.parentNode.removeChild(el); }
	}
	function b64(s) {
		s = String(s || "");
		if (/\s/.test(s)) { s = s.replace(/\s+/g, ""); }
		if (!s.length) { return new Uint8Array(0); }
		if (typeof Uint8Array.fromBase64 === "function") { return Uint8Array.fromBase64(s); }
		var out = new Uint8Array((s.length / 4) * 3 | 0), n = 0, CH = 4 * 65536;
		for (var i = 0; i < s.length; i += CH) {
			var part = atob(s.slice(i, i + CH));
			for (var j = 0; j < part.length; j++) { out[n++] = part.charCodeAt(j); }
		}
		return out.subarray(0, n);
	}
	function isWasmMagic(b) {
		return b && b.length >= 8 && b[0] === 0 && b[1] === 97 && b[2] === 115 && b[3] === 109;
	}

	async function seedPrecomputedMixinCache(loaderProvider) {
		var otaMx = window.__webcraftOtaActive;
		var raw = otaMx && otaMx.chunks && otaMx.chunks["p-mxcache"] ? await readOtaPayload("p-mxcache") : null;
		var el = document.getElementById("p-mxcache");
		if (!raw && el) {
			var mxEnc = (el.getAttribute("data-enc") || "b64").toLowerCase();
			if (mxEnc === "b64" || mxEnc === "base64") { raw = b64(payload("p-mxcache")); }
			else {
				var loaderSrc = loaderProvider ? loaderProvider() : null;
				raw = await window.__minecraftPayloadDecodeAsync(el, mxEnc, loaderSrc);
				removeEl(el);
			}
		}
		else if (el) { removeEl(el); }
		if (!raw || !raw.length || typeof DecompressionStream !== "function") { return false; }
		var ds = new DecompressionStream("gzip"), w = ds.writable.getWriter();
		w.write(raw).catch(function () {});
		w.close().catch(function () {});
		var obj = JSON.parse(new TextDecoder().decode(await new Response(ds.readable).arrayBuffer()));
		if (!obj || typeof obj.key !== "string" || obj.key.indexOf("v16:client:") !== 0 || !obj.entry) { return false; }
		function unpackMx(v) {
			if (v && typeof v === "object" && typeof v.__u8 === "string") { return b64(v.__u8); }
			if (Array.isArray(v)) { var a = new Array(v.length); for (var i = 0; i < v.length; i++) { a[i] = unpackMx(v[i]); } return a; }
			if (v && typeof v === "object") { var o = {}; for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) { o[k] = unpackMx(v[k]); } } return o; }
			return v;
		}
		var entry = unpackMx(obj.entry);
		var db = await new Promise(function (ok) {
			if (!window.indexedDB) { ok(null); return; }
			var rq;
			try { rq = indexedDB.open("minecraft_web263_mxcache", 1); } catch (e) { ok(null); return; }
			rq.onupgradeneeded = function () { try { if (!rq.result.objectStoreNames.contains("entries")) { rq.result.createObjectStore("entries"); } } catch (e) {} };
			rq.onerror = function () { ok(null); };
			rq.onblocked = function () { ok(null); };
			rq.onsuccess = function () { ok(rq.result); };
		});
		if (!db) { return false; }
		var seeded = await new Promise(function (done) {
			var finished = false;
			var finish = function (v) { if (!finished) { finished = true; try { db.close(); } catch (e) {} done(!!v); } };
			try {
				var tx = db.transaction("entries", "readwrite"), os = tx.objectStore("entries");
				var wrote = false, getRq = os.get(obj.key);
				getRq.onsuccess = function () { try { if (getRq.result == null) { os.put(entry, obj.key); wrote = true; } } catch (e) {} };
				tx.oncomplete = function () { finish(wrote); };
				tx.onerror = tx.onabort = function () { finish(false); };
				setTimeout(function () { finish(wrote); }, 5000);
			} catch (e) { finish(false); }
		});
		return seeded;
	}

	function bytesToBinaryString(bytes) {
		var len = bytes.length;
		if (!len) { return ""; }
		var parts = [];
		for (var i = 0; i < len; i += 8192) {
			parts.push(String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + 8192, len))));
		}
		return parts.length === 1 ? parts[0] : parts.join("");
	}

	/* __OFFLINE_LANG_D01__ */

	function installObjectShim(bin, map, getOgvp, ensureOgvp, langProvider) {
		var files = null;
		var langShaToCode = null;
		var objectUrls = {};
		var objectUrlOrder = [];
		var MAX_OBJECT_URLS = 8;
		var textFor = function (url) {
			if (files === null) {
				var rawFiles = window.__minecraftFiles;
				if (rawFiles && typeof rawFiles === "object") { files = rawFiles; }
				else { try { files = JSON.parse(rawFiles || "{}"); } catch (e) { files = {}; } }
			}
			var name = String(url || "").replace(/^.*\//, "").replace(/[?#].*$/, "");
			return Object.prototype.hasOwnProperty.call(files, name) ? files[name] : null;
		};
		var langCodeForSha = function (sha) {
			if (!langProvider || !sha) { return null; }
			if (langShaToCode === null) {
				langShaToCode = Object.create(null);
				var rawIdx = textFor("lang_index.json");
				if (rawIdx) {
					try {
						var parsedLi = JSON.parse(rawIdx);
						var lf = (parsedLi && parsedLi.files) ? parsedLi.files : {};
						var lk = Object.keys(lf);
						for (var li = 0; li < lk.length; li++) {
							langShaToCode[lf[lk[li]]] = lk[li];
						}
					} catch (le) {}
				}
			}
			return langShaToCode[sha] || null;
		};
		var shaFor = function (url) {
			var m = /objects\/[0-9a-f]{2}\/([0-9a-f]{40})/.exec(url || "");
			return m ? m[1] : null;
		};
		var sliceForSha = function (sha) {
			if (!sha) { return null; }
			var span = map[sha];
			if (span) { return bin.subarray(span[0], span[0] + span[1]); }
			var lcode = langCodeForSha(sha);
			if (lcode) {
				var lbytes = langProvider.decode(lcode);
				if (lbytes) { return lbytes; }
			}
			var dec = getOgvp ? getOgvp() : null;
			return dec ? dec.decode(sha) : null;
		};
		var sliceFor = function (url) { return sliceForSha(shaFor(url)); };
		window.__minecraftObjectUrl = function (url) {
			var sha = shaFor(url);
			if (!sha) { return url; }
			if (objectUrls[sha]) {
				var idx = objectUrlOrder.indexOf(sha);
				if (idx >= 0 && idx !== objectUrlOrder.length - 1) {
					objectUrlOrder.splice(idx, 1);
					objectUrlOrder.push(sha);
				}
				return objectUrls[sha];
			}
			var slice = sliceForSha(sha);
			if (!slice) { return url; }
			var blobUrl = URL.createObjectURL(new Blob([slice], { type: sniffAudioMime(slice) }));
			objectUrls[sha] = blobUrl;
			objectUrlOrder.push(sha);
			while (objectUrlOrder.length > MAX_OBJECT_URLS) {
				var oldSha = objectUrlOrder.shift();
				var oldUrl = objectUrls[oldSha];
				delete objectUrls[oldSha];
				if (oldUrl) { try { URL.revokeObjectURL(oldUrl); } catch (e) {} }
			}
			return blobUrl;
		};
		var P = XMLHttpRequest.prototype, open = P.open, send = P.send, overrideMime = P.overrideMimeType;
		P.open = function (method, url, async) {
			this.__eagText = textFor(url);
			var sha = this.__eagText === null ? shaFor(url) : null;
			this.__eagHit = sha ? sliceForSha(sha) : null;
			if (deferredExtras && typeof url === "string" && deferredExtras.external[url]) {
				this.__eagHit = deferredExtras.read(url);
			}
			this.__eagAsync = async !== false;
			this.__eagBinaryText = false;
			this.__eagOgvpSha = (sha && !this.__eagHit && this.__eagAsync && ensureOgvp && (!getOgvp || !getOgvp())) ? sha : null;
			if (this.__eagText !== null || this.__eagHit || this.__eagOgvpSha) { return; }
			return open.apply(this, arguments);
		};
		P.overrideMimeType = function (mime) {
			if (this.__eagText !== null || this.__eagHit || this.__eagOgvpSha) {
				this.__eagBinaryText = typeof mime === "string" && mime.indexOf("x-user-defined") >= 0;
				return;
			}
			return overrideMime.apply(this, arguments);
		};
		function finishShim(self, text, hit, binaryText, isAsync) {
			var define = function (key, value) { Object.defineProperty(self, key, { value: value, configurable: true }); };
			var isArrayBuffer = self.responseType === "arraybuffer" && hit;
			var body = "";
			if (text !== null) {
				if (binaryText && /[^\x00-\x7f]/.test(text) && typeof TextEncoder === "function") {
					body = bytesToBinaryString(new TextEncoder().encode(text));
				} else {
					body = text;
				}
			} else if (!isArrayBuffer) {
				body = bytesToBinaryString(hit);
			}
			define("status", 200); define("readyState", 4); define("statusText", "OK");
			if (!isArrayBuffer) { define("responseText", body); }
			define("response", isArrayBuffer
				? hit.buffer.slice(hit.byteOffset, hit.byteOffset + hit.byteLength) : body);
			var fire = function () {
				if (self.onreadystatechange) { self.onreadystatechange(); }
				if (self.onload) { self.onload(); }
			};
			if (isAsync) { setTimeout(fire, 0); } else { fire(); }
		}
		P.send = function () {
			var self = this, hit = this.__eagHit, text = this.__eagText, ogvpSha = this.__eagOgvpSha;
			if (text === null && !hit && !ogvpSha) { return send.apply(this, arguments); }
			if (ogvpSha) {
				var binText = this.__eagBinaryText;
				ensureOgvp().then(function (dec) {
					var decoded = dec ? dec.decode(ogvpSha) : null;
					if (decoded) {
						finishShim(self, null, decoded, binText, true);
					} else {
						Object.defineProperty(self, "status", { value: 404, configurable: true });
						Object.defineProperty(self, "readyState", { value: 4, configurable: true });
						if (self.onreadystatechange) { self.onreadystatechange(); }
						if (self.onerror) { self.onerror(); }
					}
				}, function () {
					Object.defineProperty(self, "status", { value: 500, configurable: true });
					Object.defineProperty(self, "readyState", { value: 4, configurable: true });
					if (self.onreadystatechange) { self.onreadystatechange(); }
					if (self.onerror) { self.onerror(); }
				});
				return;
			}
			finishShim(self, text, hit, this.__eagBinaryText, this.__eagAsync);
		};
	}

	// The bundled shader packs go through the game's own pack picker (silent, no toast) once the game
	// is up, so they appear in Options > Video Settings > Shader Packs. Each is added once per browser:
	// one the player deletes stays deleted.
	function seedShaderPacks(bin, list) {
		if (!bin || !list || !list.length || typeof DataTransfer !== "function") { return; }
		var KEY = "minecraft.offline.shaderpacks";
		var done = {};
		try { done = JSON.parse(window.localStorage.getItem(KEY) || "{}") || {}; } catch (e) { done = {}; }
		if (list.every(function (p) { return done[p.file]; })) { return; }
		var tries = 0;
		var wait = function () {
			var input = document.getElementById("minecraft-shaderpack-file");
			if (typeof window.__shaderPackStatus !== "function" || !input) {
				if (++tries < 1200) { setTimeout(wait, 500); }
				return;
			}
			setTimeout(function () {
				var stored = (/(?:^|\n)stored: (.*)$/m.exec(String(window.__shaderPackStatus())) || [])[1] || "";
				var have = stored.split(", ");
				var todo = list.filter(function (p) {
					if (have.indexOf(p.file) >= 0) { done[p.file] = 1; }
					return !done[p.file];
				});
				var next = function () {
					var p = todo.shift();
					if (!p) {
						bin = null;
						try { window.localStorage.setItem(KEY, JSON.stringify(done)); } catch (e) { /* re-adds next time */ }
						return;
					}
					try {
						var dt = new DataTransfer();
						dt.items.add(new File([bin.subarray(p.offset, p.offset + p.size)], p.file, { type: "application/zip" }));
						input.files = dt.files;
						input.dispatchEvent(new Event("change"));
						done[p.file] = 1;
						console.log("[26.3-offline] added shader pack " + p.file);
					} catch (e) { console.error("[26.3-offline] could not add shader pack " + p.file, e); }
					setTimeout(next, 400);
				};
				next();
			}, 3000); // let the saved /config folder load first
		};
		wait();
	}

	async function boot() {
		try {
			// A one-struct-type module validates only with Wasm GC.
			if (typeof WebAssembly !== "object"
				|| !WebAssembly.validate(new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 95, 1, 127, 0]))) {
				throw new Error("this browser has no WebAssembly GC: use current Chrome, Edge or Firefox, or Safari 18.2+");
			}
			if (navigator.storage && navigator.storage.persist) { try { navigator.storage.persist().catch(function () {}); } catch (e) {} }
			if (!warmHit) {
				stage("Unpacking", 3);
			}

			function packArchive(entries) {
				var te = new TextEncoder();
				var names = Object.keys(entries);
				var hdrSize = 12;
				var encodedNames = [];
				var dataSize = 0;
				for (var i = 0; i < names.length; i++) {
					var nb = te.encode(names[i]);
					encodedNames.push(nb);
					hdrSize += 12 + nb.length;
					dataSize += entries[names[i]].byteLength;
				}
				var out = new Uint8Array(hdrSize + dataSize);
				out.set([77, 67, 88, 90, 48, 48, 49, 0], 0);
				var dv = new DataView(out.buffer);
				dv.setUint32(8, names.length, true);
				var hCur = 12, dCur = hdrSize;
				for (var j = 0; j < names.length; j++) {
					var nBytes = encodedNames[j];
					var payload = entries[names[j]];
					dv.setUint16(hCur, nBytes.length, true);
					dv.setUint16(hCur + 2, 0, true);
					dv.setUint32(hCur + 4, dCur, true);
					dv.setUint32(hCur + 8, payload.byteLength, true);
					hCur += 12;
					out.set(nBytes, hCur);
					hCur += nBytes.length;
					out.set(payload, dCur);
					dCur += payload.byteLength;
				}
				return out;
			}

			var jsAssetPackBytes = (rest.js_asset_pack && rest.js_asset_pack.length) ? rest.js_asset_pack.slice() : null;
			if (rest.js_asset_pack && rest.js_asset_pack.length) {
				(0, eval)(td.decode(rest.js_asset_pack));
			}
			var apLib = window.__minecraftAssetPack || null;
			var meta = apLib ? apLib.unpackMeta02(rest.meta) : JSON.parse(td.decode(rest.meta));
			if (rest.js_ogvp_v7 && rest.js_ogvp_v7.length) {
				(0, eval)(td.decode(rest.js_ogvp_v7));
			} else if (rest.js_ogvp_v6 && rest.js_ogvp_v6.length) {
				(0, eval)(td.decode(rest.js_ogvp_v6));
			} else if (rest.js_ogvp_v5 && rest.js_ogvp_v5.length) {
				(0, eval)(td.decode(rest.js_ogvp_v5));
			}

			// WebPackResources already treats negative offsets as synchronous external
			// reads. Keep the paths visible to vanilla listings and resource packs while
			// workers run. An early read decodes just that face or the shared font stream.
			function extraStore() {
				var external = Object.create(null), files = Object.create(null), fallback = Object.create(null);
				var store = { external: external, bytes: null, index: null, ready: null };
				store.register = function (path, decode) {
					external[path] = [-1, 1];
					if (!files[path]) { fallback[path] = decode; }
				};
				store.accept = function (path, bytes) {
					if (!bytes || !bytes.length) { throw new Error("Empty offline asset " + path); }
					files[path] = bytes;
					delete fallback[path];
				};
				store.read = function (path) {
					if (store.bytes) {
						var span = store.index[path];
						return store.bytes.subarray(span[0], span[0] + span[1]);
					}
					if (!files[path]) { fallback[path](); }
					return files[path];
				};
				store.finish = function () {
					var keys = Object.keys(external), total = 0, index = {};
					keys.forEach(function (path) {
						var size = store.read(path).length;
						index[path] = [total, size];
						total += size;
					});
					var bytes = new Uint8Array(total);
					keys.forEach(function (path) {
						bytes.set(files[path], index[path][0]);
						delete files[path];
					});
					store.bytes = bytes;
					store.index = index;
					try { predecodePanorama(index, bytes); } catch (e) {}
				};
				return store;
			}

			async function unpackPanoLimgParallel(parsed, wBytes, ex, store, decoder) {
				var items = parsed.items, workers = [], url;
				function decodeFace(item) {
					store.accept(item.path, apLib.decodeLimg6ToPng(ex, item.blob).png);
				}
				items.forEach(function (item) {
					store.register(item.path, function () { decodeFace(item); });
				});
				try {
					var mod = await WebAssembly.compile(wBytes);
					// Transfer each finished PNG immediately. Native bitmap decode uses the
					// same PNG bytes, so no second full-size RGB result crosses the boundary.
					var glue = '\n"use strict";self.onmessage=async function(e){try{'
						+ 'var d=e.data,ap=self.__minecraftAssetPack,ex=await ap.initLimg6(d.mod);'
						+ 'for(var i=0;i<d.tasks.length;i++){var t=d.tasks[i];'
						+ 'var png=ap.decodeLimg6ToPng(ex,new Uint8Array(t.buf)).png;'
						+ 'self.postMessage({path:t.path,png:png},[png.buffer]);t.buf=null;}'
						+ 'self.postMessage({done:true});'
						+ '}catch(err){self.postMessage({error:String(err)});}};';
					url = URL.createObjectURL(new Blob([decoder, glue], { type: "text/javascript" }));
					var low = /\bCrOS\b/.test(navigator.userAgent || "") || (navigator.deviceMemory || 8) <= 4
						|| (navigator.hardwareConcurrency || 8) <= 4;
					var buckets = Array.from({length: Math.min(items.length, low ? 2 : 4)}, function () { return []; });
					items.forEach(function (item, i) { buckets[i % buckets.length].push(item); });
					await Promise.all(buckets.map(function (bucket) {
						return new Promise(function (resolve, reject) {
							var wk = new Worker(url);
							workers.push(wk);
							wk.onmessage = function (ev) {
								if (ev.data.done) { wk.terminate(); resolve(); }
								else if (ev.data.error) { reject(new Error(ev.data.error)); }
								else { store.accept(ev.data.path, ev.data.png); }
							};
							wk.onerror = wk.onmessageerror = reject;
							var tasks = bucket.map(function (it) { return { path: it.path, buf: it.blob.slice().buffer }; });
							wk.postMessage({mod: mod, tasks: tasks}, tasks.map(function (t) { return t.buf; }));
						});
					}));
				} catch (error) {
					// Includes browsers that prohibit blob workers or cloning compiled modules.
					items.forEach(function (item) { store.read(item.path); });
				} finally {
					workers.forEach(function (wk) { wk.terminate(); });
					if (url) { URL.revokeObjectURL(url); }
				}
			}

			async function unpackUhex03Parallel(uBuf, uhexWasmBytes, loaderMod) {
				if (uBuf.byteLength < 6 || td.decode(uBuf.subarray(0, 6)) !== "UHEX03" || !apLib.unpackUhex03 || !uhexWasmBytes) {
					var uhexRawFb = await window.__minecraftXZRawDecode(uBuf, loaderMod);
					return apLib.unpackUhex02(uhexRawFb);
				}
				if (jsAssetPackBytes && typeof Worker === "function" && typeof Blob === "function"
					&& typeof URL !== "undefined" && typeof URL.createObjectURL === "function"
					&& typeof window.__minecraftXZRawDecode === "function"
					&& typeof window.__minecraftDecodeBase64 === "function") {
					var wUrl = null, wk = null;
					try {
						var uParts = [
							jsAssetPackBytes,
							'\n"use strict";',
							'globalThis.__minecraftDecodeBase64=' + window.__minecraftDecodeBase64.toString() + ';',
							'globalThis.__minecraftXZRawDecode=' + window.__minecraftXZRawDecode.toString() + ';',
							'self.onmessage=async function(e){try{'
							+ 'var d=e.data,ap=self.__minecraftAssetPack;'
							+ 'var uEx=await ap.initUhex3(new Uint8Array(d.uhexWasm));'
							+ 'var res=await ap.unpackUhex03(new Uint8Array(d.uBuf),uEx,function(mcxc){return globalThis.__minecraftXZRawDecode(mcxc,d.loaderMod);});'
							+ 'var out={},xfer=[],ks=Object.keys(res);'
							+ 'for(var i=0;i<ks.length;i++){var b=res[ks[i]];out[ks[i]]=b.buffer;xfer.push(b.buffer);}'
							+ 'self.postMessage({ok:true,out:out},xfer);'
							+ '}catch(err){self.postMessage({ok:false,error:String(err&&(err.stack||err.message)||err)});}};'
						];
						wUrl = URL.createObjectURL(new Blob(uParts, { type: "text/javascript" }));
						wk = new Worker(wUrl);
						var wRes = await new Promise(function (resolve, reject) {
							var settled = false;
							function done() {
								try { if (wk) { wk.terminate(); } } catch (e) {}
								try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
							}
							wk.onmessage = function (ev) {
								if (settled) { return; }
								settled = true; done();
								if (ev.data && ev.data.ok) { resolve(ev.data.out); }
								else { reject(new Error((ev.data && ev.data.error) || "uhex worker failed")); }
							};
							wk.onerror = wk.onmessageerror = function (ev) {
								if (settled) { return; }
								settled = true; done();
								reject(new Error((ev && ev.message) || "uhex worker error"));
							};
							var ubCopy = uBuf.slice(), uwCopy = uhexWasmBytes.slice();
							wk.postMessage({ uBuf: ubCopy.buffer, uhexWasm: uwCopy.buffer, loaderMod: loaderMod }, [ubCopy.buffer, uwCopy.buffer]);
						});
						var mapped = {}, wks = Object.keys(wRes);
						for (var wi = 0; wi < wks.length; wi++) { mapped[wks[wi]] = new Uint8Array(wRes[wks[wi]]); }
						return mapped;
					} catch (uWkErr) {
						try { if (wk) { wk.terminate(); } } catch (e) {}
						try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
					}
				}
				var uhexEx = await apLib.initUhex3(uhexWasmBytes);
				return apLib.unpackUhex03(uBuf, uhexEx, function (mcxc) {
					return window.__minecraftXZRawDecode(mcxc, loaderMod);
				});
			}

			var compiledLoaderMod = null;
			function getLoaderModPromise() {
				if (window.__minecraftLoaderModulePromise) {
					return Promise.resolve(window.__minecraftLoaderModulePromise).then(function (m) {
						if (m instanceof WebAssembly.Module) { compiledLoaderMod = m; }
						return m;
					});
				}
				if (!sfxLoaderB64) { return null; }
				var lb = (sfxLoaderB64 instanceof Uint8Array)
					? sfxLoaderB64
					: (window.__minecraftDecodeBase64 ? window.__minecraftDecodeBase64(sfxLoaderB64) : b64(sfxLoaderB64));
				var lp = (typeof WebAssembly === "object" && typeof WebAssembly.compile === "function")
					? WebAssembly.compile(lb).then(function (m) { compiledLoaderMod = m; return m; }).catch(function () { return lb; })
					: Promise.resolve(lb);
				window.__minecraftLoaderModulePromise = lp;
				return lp;
			}

			var limgEl = document.getElementById("p-limg");
			var limgReadyPromise = null;
			if (hasPayload("p-limg") && !(warmHit && rest.assets && (rest.index || rest.index_bin))) {
				limgReadyPromise = (async function () {
					var loaderSrc = getLoaderModPromise();
					var sidecar = await readOtaPayload("p-limg") || await window.__minecraftPayloadDecodeAsync(limgEl, null, loaderSrc);
					removeEl(limgEl);
					limgEl = null;
					if (!sidecar || sidecar.byteLength < 24 || td.decode(sidecar.subarray(0, 8)) !== "LMGS02\0\0") {
						throw new Error("Invalid LMGS02 p-limg sidecar");
					}
					var sdv = new DataView(sidecar.buffer, sidecar.byteOffset, sidecar.byteLength);
					var panoLen = sdv.getUint32(8, true);
					var pngLimgLen = sdv.getUint32(12, true);
					var uhexLen = sdv.getUint32(16, true);
					var off = 24;
					var panoBuf = panoLen ? sidecar.subarray(off, off + panoLen) : null; off += panoLen;
					var pngLimgBuf = pngLimgLen ? sidecar.subarray(off, off + pngLimgLen) : null; off += pngLimgLen;
					var uhexMcxc = uhexLen ? sidecar.subarray(off, off + uhexLen) : null; off += uhexLen;
					if (off !== sidecar.byteLength) { throw new Error("LMGS02 length mismatch"); }
					return { panoBuf: panoBuf, pngLimgBuf: pngLimgBuf, uhexMcxc: uhexMcxc, loaderSrc: loaderSrc };
				})();
			}

			var isAssetsV2 = !!(rest && rest.assets_pngp02 && rest.assets_nonpng && rest.index_bin && apLib);
			var hadSidecarUnpack = !!(isAssetsV2 || limgReadyPromise);
			var assetsV2Promise = null;
			var uhexV2Promise = null;
			var v2UhexWasm = rest && rest.uhex_wasm ? rest.uhex_wasm.slice() : null;
			if (isAssetsV2) {
				var v2IndexBin = rest.index_bin.slice();
				var v2Pngp02 = rest.assets_pngp02.slice();
				var v2Lang01 = rest.assets_lang01 ? rest.assets_lang01.slice() : null;
				var v2NonPng = rest.assets_nonpng.slice();
				var v2LimgWasm = rest.limg_wasm ? rest.limg_wasm.slice() : null;
				var v2Limg5Wasm = rest.limg5_wasm ? rest.limg5_wasm.slice() : null;
				var v2Limg6Wasm = rest.limg6_wasm ? rest.limg6_wasm.slice() : null;
				var wantPanoBmp = !/[?&]nopanoramabitmap(?:[=&]|$)/.test(location.search);
				assetsV2Promise = (async function () {
					var limgExP = v2LimgWasm ? apLib.initLimg(v2LimgWasm) : null;
					var limg5ExP = v2Limg5Wasm ? apLib.initLimg5(v2Limg5Wasm) : null;
					var limg6ExP = v2Limg6Wasm ? apLib.initLimg6(v2Limg6Wasm) : null;
					var inputs = await Promise.all([limgReadyPromise, limgExP, limg5ExP, limg6ExP]);
					var limgData = inputs[0], limgEx = inputs[1], limg5Ex = inputs[2], limg6Ex = inputs[3];
					inputs = limgReadyPromise = null;
					var pano = limgData && limgData.panoBuf, fonts = limgData && limgData.uhexMcxc;
					var nativeExtras = meta.profile === "fast-boot";
					var main = [], background = [], store = extraStore();
					function acceptFiles(files) {
						Object.keys(files).forEach(function (path) {
							store.accept(path, files[path]);
							files[path] = null;
						});
					}
					if (pano && !nativeExtras) {
						var parsed = apLib.parsePanoLimg(pano);
						if (!parsed || parsed.items.length !== 6) { throw new Error("Invalid panorama sidecar"); }
						if (parsed.codec === "limg06" && limg6Ex) {
							background.push(unpackPanoLimgParallel(parsed, v2Limg6Wasm, limg6Ex, store, jsAssetPackBytes));
						} else {
							main.push(Promise.resolve(apLib.unpackPanoLimg(pano, limgEx, wantPanoBmp, limg5Ex, limg6Ex).pngs));
						}
					} else if (pano) {
						main.push(window.__minecraftXZDecode(pano));
					}
					if (fonts && !nativeExtras) {
						var loader = await limgData.loaderSrc;
						var fontJob = unpackUhex03Parallel(fonts, v2UhexWasm, loader);
						if (meta.fontPaths && meta.fontPaths.length) {
							background.push(fontJob.then(acceptFiles));
							// Prepare only the small metadata and WASM fallback here. Actual
							// glyph reconstruction stays on the worker unless a read races it.
							var unpackFont = await apLib.unpackUhex03(fonts, v2UhexWasm, function (bytes) {
								return window.__minecraftXZRawDecode(bytes, loader);
							}, true);
							if (typeof unpackFont === "function") {
								meta.fontPaths.forEach(function (path) {
									store.register(path, function () { acceptFiles(unpackFont()); });
								});
							} else {
								Object.keys(unpackFont).forEach(function (path) { store.register(path, null); });
								acceptFiles(unpackFont);
							}
						} else { main.push(fontJob); }
					} else if (fonts) {
						main.push(window.__minecraftXZDecode(fonts));
					}
					v2LimgWasm = v2Limg5Wasm = v2Limg6Wasm = v2UhexWasm = jsAssetPackBytes = null;
					var av2Res = apLib.unpackAssetsV2({
						indexBin: v2IndexBin,
						pngp02: v2Pngp02,
						pngLimg: limgData ? limgData.pngLimgBuf : null,
						lang01: v2Lang01,
						nonPng: v2NonPng,
						limgEx: limgEx,
						limg5Ex: limg5Ex,
						limg6Ex: limg6Ex
					});
					v2IndexBin = v2Pngp02 = v2Lang01 = v2NonPng = limgEx = limg5Ex = limg6Ex = null;
					limgData = pano = fonts = null;
					if (main.length) {
						var parts = await Promise.all(main);
						var extra = {};
						parts.forEach(function (files) {
							Object.keys(files).forEach(function (path) { extra[path] = files[path]; });
						});
						if (!background.length) { return {assets: av2Res.assets, index: av2Res.index, extra: extra}; }
						Object.keys(extra).forEach(function (path) {
							store.register(path, null);
							store.accept(path, extra[path]);
						});
					}
					if (background.length) {
						deferredExtras = store;
						store.ready = Promise.all(background).then(store.finish);
						store.ready.catch(function (err) { shell.bootFailed(err); });
					}
					return av2Res;
				})();
			} else if (limgReadyPromise && apLib) {
				uhexV2Promise = (async function () {
					var limgData2 = await limgReadyPromise;
					limgReadyPromise = null;
					if (!limgData2 || !limgData2.uhexMcxc) { v2UhexWasm = null; jsAssetPackBytes = null; return null; }
					var loaderMod2 = await limgData2.loaderSrc;
					var uWasm2 = v2UhexWasm; v2UhexWasm = null;
					var uRes2 = await unpackUhex03Parallel(limgData2.uhexMcxc, uWasm2, loaderMod2);
					limgData2 = null; jsAssetPackBytes = null;
					return uRes2;
				})();
			} else {
				limgReadyPromise = null; v2UhexWasm = null; jsAssetPackBytes = null;
			}

			if (!isAssetsV2 && rest && rest.pano_webp && rest.pano_webp.byteLength) {
				try {
					if (predecodePanoramaFromWebp(rest.pano_webp)) {
						earlyPanoramaStarted = true;
					}
					panoPngPromise = reconstructPanoramaPngs(rest.pano_webp);
				} catch (e) {}
			}
			if (!isAssetsV2 && !earlyPanoramaStarted && warmExtraAssets && warmExtraIndex) {
				try {
					var wExIdx = (typeof warmExtraIndex === "string")
						? JSON.parse(warmExtraIndex)
						: (warmExtraIndex instanceof Uint8Array ? JSON.parse(td.decode(warmExtraIndex)) : warmExtraIndex);
					warmExtraIndex = wExIdx;
					if (wExIdx) {
						predecodePanorama(wExIdx, warmExtraAssets);
						if (window.__minecraftPanoramaBitmaps) { earlyPanoramaStarted = true; }
					}
				} catch (e) {}
			}
			if (!isAssetsV2 && rest && (rest.index_bin || rest.index) && rest.assets) {
				try {
					var rawIdx1 = rest.index_bin ? unpackAssetsIndexBin(rest.index_bin) : td.decode(rest.index);
					earlyParsedIndex = buildParsedAssetsIndex(rawIdx1);
					if (earlyParsedIndex && !earlyPanoramaStarted) {
						predecodePanorama(earlyParsedIndex, rest.assets);
						earlyPanoramaStarted = true;
					}
				} catch (e) {}
			}

			function b64EncodeBytes(u8) {
				var out = [], CH = 0x8000;
				for (var i = 0; i < u8.length; i += CH) {
					out.push(String.fromCharCode.apply(null, u8.subarray(i, i + CH)));
				}
				return btoa(out.join(""));
			}
			function rehydrateWasmB64(rawBytes, prefix) {
				if (!rawBytes || !rawBytes.length) { return ""; }
				var src = td.decode(rawBytes);
				for (var i = 0; ; i++) {
					var tok = "__MC_WASM_B64_" + prefix + "_" + i + "__";
					if (src.indexOf(tok) < 0) { break; }
					var w5 = rest["wsc5_b64_" + prefix + "_" + i];
					var w4 = rest["wsc4_b64_" + prefix + "_" + i];
					var wRaw = rest["wasm_b64_" + prefix + "_" + i];
					var bytes = null;
					if (w5 && w5.length && window.__minecraftUnpackWsc05) {
						bytes = window.__minecraftUnpackWsc05(w5);
					} else if (w4 && w4.length && window.__minecraftUnpackWsc04) {
						bytes = window.__minecraftUnpackWsc04(w4);
					} else if (wRaw && wRaw.length) {
						bytes = wRaw;
					}
					if (!bytes) { throw new Error("Missing hoisted WASM payload: " + tok); }
					src = src.split(tok).join(b64EncodeBytes(bytes));
				}
				return src;
			}
			var simdSrc = "";
			if (rest.js_net && rest.js_net.length) {
				(0, eval)(td.decode(rest.js_net));
			}
			if (rest.js_mesh_worker && rest.js_mesh_worker.length) {
				var meshWorkerSrc = rehydrateWasmB64(rest.js_mesh_worker, "js_mesh_worker");
				window.__minecraftWebMeshWorkerUrl = URL.createObjectURL(
					new Blob([meshWorkerSrc], { type: "text/javascript" })
				);
			}
			if (rest.js_mesh && rest.js_mesh.length) {
				(0, eval)(td.decode(rest.js_mesh));
			}
			if (rest.js_touch && rest.js_touch.length
				&& ((typeof navigator !== "undefined" && navigator.maxTouchPoints > 0) || /[?&]touch=1(?:&|$)/.test(location.search || ""))) {
				(0, eval)(td.decode(rest.js_touch));
			}
			if (rest.js_simd_kernels && rest.js_simd_kernels.length) {
				simdSrc = rehydrateWasmB64(rest.js_simd_kernels, "js_simd_kernels");
				(0, eval)(simdSrc);
			} else {
				var simdEl = document.getElementById("simd-kernels-src");
				if (simdEl) { simdSrc = simdEl.textContent; }
			}
			var runtime = td.decode(rest.runtime);
			(0, eval)(runtime);
			if (!window.TeaVM || !TeaVM.wasmGC) { throw new Error("TeaVM WASM-GC runtime did not load"); }

			var hasSavedJavaMods = false;
			try { hasSavedJavaMods = window.localStorage.getItem("minecraft.webmods.hasJavaMods") === "1"; } catch (e) {}
			var canGzipLazy = typeof CompressionStream === "function" && typeof DecompressionStream === "function";
			var lazyGzipQueue = [];
			var lazyGzipScheduled = false;
			function compressSlotAsync(slot) {
				if (!slot || !slot.raw || slot.evaled || !canGzipLazy) { return Promise.resolve(); }
				try {
					var cs = new CompressionStream("gzip");
					var w = cs.writable.getWriter();
					w.write(slot.raw).catch(function () {});
					w.close().catch(function () {});
					return new Response(cs.readable).arrayBuffer().then(function (ab) {
						if (slot.raw && !slot.evaled) {
							slot.gz = new Uint8Array(ab);
							slot.raw = null;
						}
					}, function () {});
				} catch (e) {
					return Promise.resolve();
				}
			}
			function drainLazyGzipQueue() {
				var next = lazyGzipQueue.shift();
				if (!next) { return; }
				compressSlotAsync(next).then(function () {
					if (lazyGzipQueue.length) {
						setTimeout(drainLazyGzipQueue, 250);
					}
				});
			}
			function makeLazyJsSlot(srcU8, keepRaw) {
				if (!srcU8 || !srcU8.length) { return null; }
				var slot = { raw: srcU8.slice(), gz: null, evaled: false };
				if (canGzipLazy && !keepRaw) {
					lazyGzipQueue.push(slot);
					if (!lazyGzipScheduled) {
						lazyGzipScheduled = true;
						setTimeout(drainLazyGzipQueue, 3000);
					}
				}
				return slot;
			}
			function evalLazyJsSlot(slot, onText) {
				if (!slot || slot.evaled) { return Promise.resolve(); }
				if (slot.raw) {
					try {
						var txt0 = td.decode(slot.raw);
						if (onText) { onText(txt0); }
						(0, eval)(txt0);
						slot.evaled = true;
						slot.raw = null;
						slot.gz = null;
						return Promise.resolve();
					} catch (err) {
						return Promise.reject(err);
					}
				}
				if (slot.gz) {
					var ds = new DecompressionStream("gzip");
					var w = ds.writable.getWriter();
					w.write(slot.gz).catch(function () {});
					w.close().catch(function () {});
					return new Response(ds.readable).text().then(function (txt) {
						if (onText) { onText(txt); }
						(0, eval)(txt);
						slot.evaled = true;
						slot.gz = null;
					});
				}
				return Promise.resolve();
			}
			var packedTranslator = null, packedBridge = null, packedModrinth = null;
			var jvmModSources = { translator: "", bridge: "" };
			// The class pack (scripts/mc_class_pack.py) for the mod translator: raw in the archive, gzipped in
			// the background like the lazy script slots until mods load. The page's translator gets the zip;
			// a worker's gets a blob URL (it inflates gzip itself).
			var mcClassSlot = makeLazyJsSlot(rest.mc_classes, hasSavedJavaMods);
			var mcClassUrl = "";
			function provideMcClassPack() {
				if (window.__minecraftMcClassPack || !mcClassSlot) { return Promise.resolve(); }
				if (mcClassSlot.raw) {
					window.__minecraftMcClassPack = mcClassSlot.raw;
					return Promise.resolve();
				}
				if (!mcClassSlot.gz) { return Promise.resolve(); }
				var gz = mcClassSlot.gz;
				try {
					var ds = new DecompressionStream("gzip");
					var w = ds.writable.getWriter();
					w.write(gz).catch(function () {});
					w.close().catch(function () {});
					return new Response(ds.readable).arrayBuffer().then(function (ab) {
						if (!window.__minecraftMcClassPack) { window.__minecraftMcClassPack = new Uint8Array(ab); }
					}, function () {
						if (!window.__minecraftMcClassPack) { window.__minecraftMcClassPack = gz; }
					});
				} catch (e) {
					window.__minecraftMcClassPack = gz;
					return Promise.resolve();
				}
			}
			function mcClassPackPrefix() {
				if (!mcClassSlot) { return ""; }
				if (!mcClassUrl) {
					var src = mcClassSlot.gz || mcClassSlot.raw || window.__minecraftMcClassPack;
					if (src) {
						try { mcClassUrl = URL.createObjectURL(new Blob([src], { type: "application/octet-stream" })); } catch (e) { mcClassUrl = ""; }
					}
				}
				return mcClassUrl ? "self.__minecraftMcClassPackUrl=" + JSON.stringify(mcClassUrl) + ";" : "";
			}
			if (hasSavedJavaMods) {
				provideMcClassPack();
				if (rest.js_translator && rest.js_translator.length) {
					jvmModSources.translator = td.decode(rest.js_translator);
					(0, eval)(jvmModSources.translator);
				}
				if (rest.js_bridge && rest.js_bridge.length) {
					jvmModSources.bridge = td.decode(rest.js_bridge);
					(0, eval)(jvmModSources.bridge);
				}
			} else {
				// Keep raw Uint8Array intact (do not async-gzip wipe .raw) so synchronous
				// __minecraftReadJvmModSources() for server-only/per-world mods works at any time.
				packedTranslator = makeLazyJsSlot(rest.js_translator, true);
				packedBridge = makeLazyJsSlot(rest.js_bridge, true);
			}
			window.__minecraftReadJvmModSources = function () {
				if (!jvmModSources.translator && packedTranslator && packedTranslator.raw) {
					jvmModSources.translator = td.decode(packedTranslator.raw);
				}
				if (!jvmModSources.bridge && packedBridge && packedBridge.raw) {
					jvmModSources.bridge = td.decode(packedBridge.raw);
				}
				return { translator: jvmModSources.translator ? mcClassPackPrefix() + jvmModSources.translator : "", bridge: jvmModSources.bridge };
			};
			var jvmModsLazyPromise = null;
			window.__minecraftEnsureJvmMods = function () {
				if (window.EaglerJvmTranslator && window.EaglerJvmBridge) { return Promise.resolve(true); }
				if (!jvmModsLazyPromise) {
					jvmModsLazyPromise = provideMcClassPack().then(function () {
						return evalLazyJsSlot(packedTranslator, function (s) {
							jvmModSources.translator = s;
						});
					}).then(function () {
						return evalLazyJsSlot(packedBridge, function (s) {
							jvmModSources.bridge = s;
						});
					}).then(function () {
						var ok = !!(window.EaglerJvmTranslator && window.EaglerJvmBridge);
						if (ok) {
							packedTranslator = null;
							packedBridge = null;
						} else {
							jvmModsLazyPromise = null;
						}
						return ok;
					}, function (err) {
						console.error("[26.3-offline] lazy JVM mod runtime eval failed", err);
						jvmModsLazyPromise = null;
						return false;
					});
				}
				return jvmModsLazyPromise;
			};
			packedModrinth = makeLazyJsSlot(rest.js_modrinth);
			var packedUpdater = (rest.js_updater && rest.js_updater.length) ? rest.js_updater.slice() : null;
			window.__minecraftOffline = true;
			window.__minecraftOfflineMode = true;
			var modrinthLazyPromise = null;
			window.__minecraftEnsureModrinth = function () {
				if (window.MinecraftWebModrinth) { return Promise.resolve(true); }
				if (!modrinthLazyPromise) {
					modrinthLazyPromise = evalLazyJsSlot(packedModrinth).then(function () {
						var ok = !!window.MinecraftWebModrinth;
						if (ok) {
							packedModrinth = null;
						} else {
							modrinthLazyPromise = null;
						}
						return ok;
					}, function (err) {
						console.error("[26.3-offline] lazy Modrinth eval failed", err);
						modrinthLazyPromise = null;
						return false;
					});
				}
				return modrinthLazyPromise;
			};
			var packedWgslJs = null, packedWgslWasm = null, packedWgslWsc03 = null, packedWgslWsc04 = null, packedWgslWsc05 = null;
			if (window.__minecraftEarlyWebGpuWanted) {
				if (shaderPackSelected() || hasSavedJavaMods || window.__minecraftEngineParts) {
					if (rest.wgsl_wasm && rest.wgsl_wasm.length) { window.__minecraftWgslTranslatorBytes = rest.wgsl_wasm.slice(); }
					else if (rest.wgsl_wsc05 && rest.wgsl_wsc05.length && window.__minecraftUnpackWsc05) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc05(rest.wgsl_wsc05);
					} else if (rest.wgsl_wsc04 && rest.wgsl_wsc04.length && window.__minecraftUnpackWsc04) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc04(rest.wgsl_wsc04);
					} else if (rest.wgsl_wsc03 && rest.wgsl_wsc03.length && window.__minecraftUnpackWsc03) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc03(rest.wgsl_wsc03);
					}
					if (rest.js_wgsl && rest.js_wgsl.length) {
						(0, eval)(td.decode(rest.js_wgsl));
						if (window.__mcwgsl && typeof window.__mcwgsl.preloadModule === "function") {
							window.__mcwgsl.preloadModule();
						}
					}
				} else {
					packedWgslJs = (rest.js_wgsl && rest.js_wgsl.length) ? rest.js_wgsl.slice() : null;
					packedWgslWasm = (rest.wgsl_wasm && rest.wgsl_wasm.length) ? rest.wgsl_wasm.slice() : null;
					packedWgslWsc05 = (!packedWgslWasm && rest.wgsl_wsc05 && rest.wgsl_wsc05.length) ? rest.wgsl_wsc05.slice() : null;
					packedWgslWsc04 = (!packedWgslWasm && !packedWgslWsc05 && rest.wgsl_wsc04 && rest.wgsl_wsc04.length) ? rest.wgsl_wsc04.slice() : null;
					packedWgslWsc03 = (!packedWgslWasm && !packedWgslWsc05 && !packedWgslWsc04 && rest.wgsl_wsc03 && rest.wgsl_wsc03.length) ? rest.wgsl_wsc03.slice() : null;
				}
			}
			window.__minecraftEnsureWgsl = function () {
				if (window.__mcwgsl) {
					if (typeof window.__mcwgsl.preloadModule === "function") { window.__mcwgsl.preloadModule(); }
					return Promise.resolve(true);
				}
				try {
					if (packedWgslWasm) { window.__minecraftWgslTranslatorBytes = packedWgslWasm; packedWgslWasm = null; }
					else if (packedWgslWsc05 && window.__minecraftUnpackWsc05) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc05(packedWgslWsc05);
						packedWgslWsc05 = null;
					} else if (packedWgslWsc04 && window.__minecraftUnpackWsc04) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc04(packedWgslWsc04);
						packedWgslWsc04 = null;
					} else if (packedWgslWsc03 && window.__minecraftUnpackWsc03) {
						window.__minecraftWgslTranslatorBytes = window.__minecraftUnpackWsc03(packedWgslWsc03);
						packedWgslWsc03 = null;
					}
					if (packedWgslJs) { (0, eval)(td.decode(packedWgslJs)); packedWgslJs = null; }
					if (window.__mcwgsl && typeof window.__mcwgsl.preloadModule === "function") {
						window.__mcwgsl.preloadModule();
					}
					return Promise.resolve(!!window.__mcwgsl);
				} catch (err) {
					console.error("[26.3-offline] lazy WGSL compiler eval failed", err);
					return Promise.resolve(false);
				}
			};

			window.__minecraftFiles = meta.files || {};
			var parsedIndex = earlyParsedIndex;
			earlyParsedIndex = null;
			if (!isAssetsV2) {
				if (!parsedIndex) {
					try {
						var rawIdx2 = rest.index_bin ? unpackAssetsIndexBin(rest.index_bin) : td.decode(rest.index);
						parsedIndex = buildParsedAssetsIndex(rawIdx2);
					} catch (e) { parsedIndex = null; }
				}
				window.__minecraftAssetsIndex = parsedIndex ? parsedIndex.obj : (rest.index_bin ? unpackAssetsIndexBin(rest.index_bin) : td.decode(rest.index));
				window.__minecraftParsedAssetsIndex = parsedIndex;
			}
			var packedStructuresSnbt = (rest.structures_snbt && rest.structures_snbt.length) ? rest.structures_snbt.slice() : null;
			if (packedStructuresSnbt) {
				var lazySnbtPromise = null;
				var sStore0 = offlineCache, sKey0 = structKey;
				window.__minecraftEnsureStructures = function () {
					if (window.__minecraftStructuresReady) {
						return Promise.resolve(window.__minecraftStructuresReady);
					}
					if (!lazySnbtPromise) {
						lazySnbtPromise = Promise.resolve().then(function () {
							if (packedStructuresSnbt) {
								var ready0 = apLib.unpackSnbt03(packedStructuresSnbt, true);
								window.__minecraftStructuresReady = ready0;
								return ready0;
							}
							if (!sStore0 || !sKey0) { return null; }
							return Promise.resolve(sStore0.get(sKey0)).then(function (rawS) {
								if (!rawS || !rawS.length) {
									if (window.__minecraftRemoveCacheHint) { window.__minecraftRemoveCacheHint(sStore0, sKey0); }
									return null;
								}
								var sEnt = window.__minecraftArchiveUnpack(rawS);
								if (!sEnt) { return null; }
								var ready1 = null;
								if (sEnt.structures_snbt && sEnt.structures_snbt.length) {
									ready1 = apLib.unpackSnbt03(sEnt.structures_snbt, true);
								} else if (sEnt.structures && sEnt.structures_index) {
									ready1 = { bin: sEnt.structures, index: td.decode(sEnt.structures_index) };
								}
								if (ready1) { window.__minecraftStructuresReady = ready1; }
								return ready1;
							});
						}).catch(function (sErr) {
							console.error("[26.3-offline] SNBT03 structures unpack failed", sErr);
							lazySnbtPromise = null;
							return null;
						});
					}
					return lazySnbtPromise;
				};
				window.__minecraftReleaseStructures = function () {
					window.__minecraftStructuresReady = null;
					lazySnbtPromise = null;
					packedStructuresSnbt = null;
				};
			} else if (rest.structures && rest.structures.length && rest.structures_index && rest.structures_index.length) {
				window.__minecraftStructuresReady = {
					bin: rest.structures.slice(),
					index: td.decode(rest.structures_index)
				};
				window.__minecraftReleaseStructures = function () {
					window.__minecraftStructuresReady = null;
				};
			} else if (meta.hasStructures && offlineCache && structKey) {
				var lazyStructPromise = null;
				var sStore = offlineCache, sKey = structKey;
				window.__minecraftEnsureStructures = function () {
					if (window.__minecraftStructuresReady) {
						return Promise.resolve(window.__minecraftStructuresReady);
					}
					if (!lazyStructPromise) {
						lazyStructPromise = Promise.resolve(sStore.get(sKey)).then(function (rawS) {
							if (!rawS || !rawS.length) {
								if (window.__minecraftRemoveCacheHint) { window.__minecraftRemoveCacheHint(sStore, sKey); }
								return null;
							}
							var sEnt = window.__minecraftArchiveUnpack(rawS);
							if (!sEnt) { return null; }
							var ready = null;
							if (sEnt.structures_snbt && sEnt.structures_snbt.length) {
								ready = apLib.unpackSnbt03(sEnt.structures_snbt, true);
							} else if (sEnt.structures && sEnt.structures_index) {
								ready = { bin: sEnt.structures, index: td.decode(sEnt.structures_index) };
							}
							if (ready) { window.__minecraftStructuresReady = ready; }
							return ready;
						}, function () {
							return null;
						});
					}
					return lazyStructPromise;
				};
				window.__minecraftReleaseStructures = function () {
					window.__minecraftStructuresReady = null;
					lazyStructPromise = null;
				};
			}
			// Only slice assets.bin if non-asset slack in the backing buffer exceeds 16 MiB
			// (avoids a peak RAM spike and memcpy on default 2-stream offline boots).
			var assets = (!isAssetsV2 && rest.assets)
				? ((rest.assets.buffer.byteLength - rest.assets.byteLength > 16 * 1024 * 1024) ? rest.assets.slice() : rest.assets)
				: null;
			var panoWebp = (!isAssetsV2 && rest.pano_webp) ? rest.pano_webp.slice() : null;
			if (!isAssetsV2) {
				if (panoWebp) {
					if (!earlyPanoramaStarted) {
						predecodePanoramaFromWebp(panoWebp);
						earlyPanoramaStarted = true;
					}
					if (!panoPngPromise) {
						panoPngPromise = reconstructPanoramaPngs(panoWebp);
					}
					panoWebp = null;
				} else if (!earlyPanoramaStarted && assets) {
					predecodePanorama(parsedIndex || window.__minecraftAssetsIndex, assets);
				}
			}
			var extraAssetParts = null;
			var objects = rest.objects.slice();
			var shaderPacks = rest.shaderpacks ? rest.shaderpacks.slice() : null;
			var shaderWarm = rest.shader_warm ? rest.shader_warm.slice() : null;
			var ogvpWasm = rest.ogvp_wasm ? rest.ogvp_wasm.slice() : null;
			var ogvpMeta = rest.ogvp_meta ? rest.ogvp_meta.slice() : null;
			var sfxIdxRaw = rest.sfx_idx ? rest.sfx_idx.slice() : null;
			rest = null;
			var sfxIdxParsed = sfxIdxRaw ? parseSfxIdx(sfxIdxRaw) : null;
			sfxIdxRaw = null;
			var extractOgvpKeysFn = window.extractOgvpV7Keys || window.extractOgvpV6Keys || window.extractOgvpV5Keys;
			if (!window.__minecraftFiles["sounds_index.json"]) {
				if (meta.soundsByOgvpIdx && ogvpMeta && extractOgvpKeysFn) {
					var ogvpKeys = extractOgvpKeysFn(ogvpMeta);
					var sMap = {};
					var sk = Object.keys(meta.soundsByOgvpIdx);
					for (var si = 0; si < sk.length; si++) {
						var kStr = ogvpKeys[meta.soundsByOgvpIdx[sk[si]]];
						if (kStr) { sMap[sk[si]] = kStr; }
					}
					if (meta.soundsExtra) {
						var exk = Object.keys(meta.soundsExtra);
						for (var exi = 0; exi < exk.length; exi++) { sMap[exk[exi]] = meta.soundsExtra[exk[exi]]; }
					}
					window.__minecraftFiles["sounds_index.json"] = JSON.stringify(sMap);
				} else if (meta.soundsBySfxIdx && sfxIdxParsed) {
					var sMap2 = {};
					var sk2 = Object.keys(meta.soundsBySfxIdx);
					for (var si2 = 0; si2 < sk2.length; si2++) {
						var shaStr2 = sfxIdxParsed.shas[meta.soundsBySfxIdx[sk2[si2]]];
						if (shaStr2) { sMap2[sk2[si2]] = shaStr2; }
					}
					if (meta.soundsExtra) {
						var exk2 = Object.keys(meta.soundsExtra);
						for (var exi2 = 0; exi2 < exk2.length; exi2++) { sMap2[exk2[exi2]] = meta.soundsExtra[exk2[exi2]]; }
					}
					window.__minecraftFiles["sounds_index.json"] = JSON.stringify(sMap2);
				}
			}
			window.__minecraftHasSounds = !!(window.__minecraftFiles && window.__minecraftFiles["sounds_index.json"] && window.__minecraftFiles["sounds_index.json"].length > 2);
			var hasWgsl = parsedIndex
				? parsedIndex.hasWgsl
				: (typeof meta.hasWgsl === "boolean"
					? meta.hasWgsl
					: (typeof window.__minecraftAssetsIndex === "string" && window.__minecraftAssetsIndex.indexOf(WGSL_MANIFEST_KEY) >= 0));
			if (!hasWgsl) {
				if (window.__minecraftWebGpuDevice) {
					try { window.__minecraftWebGpuDevice.destroy(); } catch (e) {}
					window.__minecraftWebGpuDevice = null;
				}
				window.__minecraftWebGpuState = "no wgsl";
				window.__minecraftEarlyWebGpu = null;
				startShaderWarm(shaderWarm);
			} else if (!window.__minecraftEarlyWebGpu) {
				startShaderWarm(shaderWarm);
			} else if (shaderWarm) {
				var warmForFallback = shaderWarm;
				window.__minecraftEarlyWebGpu.then(function (res) {
					var wf = warmForFallback; warmForFallback = null;
					if (!res && wf) { startShaderWarm(wf); }
				}, function () {
					var wf = warmForFallback; warmForFallback = null;
					if (wf) { startShaderWarm(wf); }
				});
			}
			shaderWarm = null;
			var ogvp = null;
			var ogvpPromise = null;
			var hasSfxTag = !!(document.getElementById("p-sfx") || document.querySelector('meta[name="minecraft-has-sfx"]'));
			var ensureOgvp = null;
			var createOgvpFn = window.createOgvpV7Decoder || window.createOgvpV6Decoder || window.createOgvpV5Decoder;
			var ogvpLabel = window.createOgvpV7Decoder ? "OGVP-V7" : (window.createOgvpV6Decoder ? "OGVP-V6" : "OGVP-V5");
			async function getReadySfxEl() {
				if (document.readyState === "loading") {
					await new Promise(function (resolve) { document.addEventListener("DOMContentLoaded", resolve, { once: true }); });
				}
				return await readOtaPayload("p-sfx") || document.getElementById("p-sfx");
			}
			function makeB64SfxSlicer(b64Str, sMapRef, sCount) {
				if (b64Str.indexOf("\n") !== -1 || b64Str.indexOf("\r") !== -1 || b64Str.indexOf(" ") !== -1 || b64Str.indexOf("\t") !== -1 || b64Str.indexOf("\f") !== -1) {
					b64Str = b64Str.replace(/\s+/g, "");
				}
				var hasNativeB64 = typeof Uint8Array.fromBase64 === "function";
				return {
					count: sCount,
					decode: function (sha) {
						var sp = sMapRef[sha];
						if (!sp) { return null; }
						var byteOff = sp[0], byteLen = sp[1];
						if (!byteLen) { return new Uint8Array(0); }
						var g0 = Math.floor(byteOff / 3);
						var c0 = g0 * 4;
						var lead = byteOff - g0 * 3;
						var c1 = Math.ceil((byteOff + byteLen) / 3) * 4;
						var sub = b64Str.slice(c0, c1);
						var dec;
						if (hasNativeB64) {
							dec = Uint8Array.fromBase64(sub);
						} else {
							var binStr = atob(sub), n = binStr.length;
							dec = new Uint8Array(n);
							for (var i = 0; i < n; i++) { dec[i] = binStr.charCodeAt(i); }
						}
						return (lead === 0 && dec.length === byteLen) ? dec : dec.subarray(lead, lead + byteLen);
					}
				};
			}
			if (hasSfxTag && meta.sfxMode === "raw-blobs" && sfxIdxParsed) {
				var sMapRaw = sfxIdxParsed.map;
				var sCountRaw = sfxIdxParsed.shas.length;
				sfxIdxParsed = null;
				var initRawSfx = function (el) {
					if (!el) { return null; }
					var enc = el instanceof Uint8Array ? "bin" : (el.getAttribute && el.getAttribute("data-enc")) || "b64";
					if (enc === "b64" || enc === "base64") {
						var txt = el.textContent || "";
						removeEl(el);
						ogvp = makeB64SfxSlicer(txt, sMapRaw, sCountRaw);
						console.info("[26.3-offline] instant random-access audio (" + (meta.sfxCodec || "ogg") + ") ready (" + sCountRaw + " sounds, 0ms)");
						return ogvp;
					}
					var sfxT0 = performance.now();
					var loaderSrc = getLoaderModPromise();
					var decodeP = enc === "bin" ? Promise.resolve(el) : window.__minecraftDecodePayloadInWorker
						? window.__minecraftDecodePayloadInWorker(el, enc, loaderSrc, "")
						: window.__minecraftPayloadDecodeAsync(el, enc, loaderSrc).then(function (b) { removeEl(el); return b; });
					return decodeP.then(function (sfxBin) {
						if (!sfxBin) { throw new Error("p-sfx decode returned empty"); }
						ogvp = {
							count: sCountRaw,
							decode: function (sha) {
								var sp = sMapRaw[sha];
								return sp ? sfxBin.subarray(sp[0], sp[0] + sp[1]) : null;
							}
						};
						console.info("[26.3-offline] worker audio (" + (meta.sfxCodec || "ogg") + ") ready (" + sCountRaw + " sounds, " + Math.round(performance.now() - sfxT0) + "ms)");
						return ogvp;
					});
				};
				var immediateSfxEl = (!window.__webcraftOtaActive && document.readyState !== "loading") ? document.getElementById("p-sfx") : null;
				if (immediateSfxEl && ((immediateSfxEl.getAttribute && immediateSfxEl.getAttribute("data-enc")) === "b64" || (immediateSfxEl.getAttribute && immediateSfxEl.getAttribute("data-enc")) === "base64")) {
					initRawSfx(immediateSfxEl);
				} else {
					ensureOgvp = function () {
						if (!ogvpPromise) {
							ogvpPromise = getReadySfxEl().then(initRawSfx).catch(function (err) {
								console.error("[26.3-offline] audio init failed", err);
								return null;
							});
						}
						return ogvpPromise;
					};
				}
			} else if (hasSfxTag && ogvpWasm && ogvpMeta && createOgvpFn) {
				ensureOgvp = function () {
					if (!ogvpPromise) {
						ogvpPromise = (async function () {
							var el = await getReadySfxEl();
							if (!el) { return null; }
							var sfxT0 = performance.now();
							var loaderSrc = getLoaderModPromise();
							var ogvpAudio = el instanceof Uint8Array ? el : window.__minecraftDecodePayloadInWorker
								? await window.__minecraftDecodePayloadInWorker(el, null, loaderSrc, "")
								: await window.__minecraftPayloadDecodeAsync(el, null, loaderSrc);
							loaderSrc = null;
							removeEl(el);
							var wBytes = ogvpWasm, mBytes = ogvpMeta;
							ogvpWasm = null; ogvpMeta = null;
							ogvp = await createOgvpFn(wBytes, mBytes, ogvpAudio);
							console.info("[26.3-offline] " + ogvpLabel + " audio decoder ready (" + (ogvp ? ogvp.count : 0) + " sounds, " + Math.round(performance.now() - sfxT0) + "ms)");
							return ogvp;
						})().catch(function (err) {
							console.error("[26.3-offline] " + ogvpLabel + " audio decoder failed", err);
							return null;
						});
					}
					return ogvpPromise;
				};
			} else if (hasSfxTag && meta.sfxMode === "xz-blobs" && sfxIdxParsed && (sfxLoaderB64 || window.__minecraftLoaderModulePromise)) {
				ensureOgvp = function () {
					if (!ogvpPromise) {
						ogvpPromise = (async function () {
							var el = await getReadySfxEl();
							if (!el) { return null; }
							var sfxT0 = performance.now();
							var loaderSrc = getLoaderModPromise();
							var sfxBin;
							if (!(el instanceof Uint8Array) && window.__minecraftDecodePayloadInWorker) {
								sfxBin = await window.__minecraftDecodePayloadInWorker(el, null, loaderSrc, "sfx_bin");
							} else {
								var packedSfx = el instanceof Uint8Array ? el : await window.__minecraftPayloadDecodeAsync(el, null, loaderSrc);
								removeEl(el);
								var loaderResolved = await loaderSrc;
								var unpackedSfx = await window.__minecraftXZDecode(packedSfx, loaderResolved);
								packedSfx = null; loaderResolved = null;
								sfxBin = unpackedSfx && unpackedSfx.sfx_bin ? unpackedSfx.sfx_bin : null;
								unpackedSfx = null;
							}
							loaderSrc = null;
							var sMapRef = sfxIdxParsed.map;
							var sCount = sfxIdxParsed.shas.length;
							sfxIdxParsed = null;
							if (!sfxBin) { throw new Error("sfx_bin missing from p-sfx container"); }
							ogvp = {
								count: sCount,
								decode: function (sha) {
									var sp = sMapRef[sha];
									return sp ? sfxBin.subarray(sp[0], sp[0] + sp[1]) : null;
								}
							};
							console.info("[26.3-offline] compressed audio (" + (meta.sfxCodec || "opus") + ") ready (" + sCount + " sounds, " + Math.round(performance.now() - sfxT0) + "ms)");
							return ogvp;
						})().catch(function (err) {
							console.error("[26.3-offline] compressed audio unpack failed", err);
							return null;
						});
					}
					return ogvpPromise;
				};
			} else {
				var unusedSfxEl = document.getElementById("p-sfx");
				if (unusedSfxEl) { removeEl(unusedSfxEl); }
			}
			var langReader = null;
			var langInitFailed = false;
			var langCacheOrder = [];
			var langCacheMap = Object.create(null);
			// Language lookups are synchronous. Fetch only a changed stream up front.
			var otaLang = await readOtaPayload("p-lang");
			var hasLangTag = !!(meta.hasLangs || hasPayload("p-lang"));
			function decodeLangElBytes(el) {
				var enc = String((el.getAttribute("data-enc") || "b64")).toLowerCase();
				var text = el.textContent || "";
				removeEl(el);
				if (enc === "b64" || enc === "base64") {
					return window.__minecraftDecodeBase64 ? window.__minecraftDecodeBase64(text) : b64(text);
				}
				if ((enc === "uutf4" || enc === "xutf3") && typeof decodeUutf4Sync === "function") {
					return decodeUutf4Sync(text, enc === "xutf3" ? 1 : 0, compiledLoaderMod);
				}
				if (window.__minecraftPayloadDecode) {
					return window.__minecraftPayloadDecode(text, enc);
				}
				throw new Error("Unsupported p-lang encoding: " + enc);
			}
			var langProvider = hasLangTag ? {
				decode: function (code) {
					if (langCacheMap[code]) { return langCacheMap[code]; }
					if (langInitFailed) { return null; }
					if (!langReader) {
						try {
							var lEl = document.getElementById("p-lang");
							if (!lEl && !otaLang) { langInitFailed = true; return null; }
							var packedLang = otaLang || decodeLangElBytes(lEl);
							otaLang = null;
							var rawLang = decodeLangContainerSync(packedLang, compiledLoaderMod);
							packedLang = null;
							langReader = createLangD01Reader(rawLang);
						} catch (langErr) {
							console.error("[26.3-offline] p-lang decode failed", langErr);
							langInitFailed = true;
							return null;
						}
					}
					if (!langReader.has(code)) { return null; }
					try {
						var jsonBytes = langReader.decodeJsonBytes(code);
						if (!jsonBytes) { return null; }
						langCacheMap[code] = jsonBytes;
						langCacheOrder.push(code);
						while (langCacheOrder.length > 2) {
							delete langCacheMap[langCacheOrder.shift()];
						}
						return jsonBytes;
					} catch (decErr) {
						console.error("[26.3-offline] language decode failed: " + code, decErr);
						return null;
					}
				}
			} : null;
			function needLangLoaderMod() {
				if (!hasLangTag || compiledLoaderMod) { return false; }
				if (otaLang) return meta.langFormat === "xz";
				var lEl = document.getElementById("p-lang");
				if (!lEl) { return false; }
				var enc = String(lEl.getAttribute("data-enc") || "b64").toLowerCase();
				return meta.langFormat === "xz" || enc === "uutf4" || enc === "xutf3";
			}
			installObjectShim(objects, meta.objects, function () { return ogvp; }, ensureOgvp, langProvider);
			objects = null;
			shell.mark("assets");

			stage("Compiling", 45);
			if (wasmReadyPromise) {
				var wReady = await wasmReadyPromise;
				wasmReadyPromise = null;
				if (!wasm && wReady && wReady.wasm) { wasm = wReady.wasm; }
				if (!compilePromise && wReady && wReady.compilePromise) { compilePromise = wReady.compilePromise; }
			}
			// Install the embedded worker runtime before engineBegin wraps it.
			var simdBindHook = "\n;(function(){var G=typeof globalThis!=='undefined'?globalThis:self;"
				+ "var T=G.TeaVM&&G.TeaVM.wasmGC;if(T&&T.load&&!T.__mcWebSimdHook){T.__mcWebSimdHook=1;"
				+ "var origLoad=T.load;T.load=function(){return Promise.resolve(origLoad.apply(this,arguments)).then(function(inst){"
				+ "try{var s=G.__mcWebSimd||G.__twitSimd;var m=G.__teavmMemory||(inst&&inst.exports&&inst.exports['teavm.memory']);"
				+ "if(s&&m){s.bind(m);}}catch(e){}return inst;});};}})();";
			window.__minecraftWorkerServerRuntime = simdSrc ? (simdSrc + "\n" + runtime + simdBindHook) : runtime;
			simdSrc = "";
			runtime = "";
			var splitWasm = /[?&]splitwasm(?:[=&]|$)/.test(location.search || "");
			var engineMods = null, startingMods = engineWanted && !engineOff;
			var engineWasmPrefetch = null, engineWasmBytes = null;
			// An element can exist while the HTML parser is still filling its text.
			var engineParsed = document.readyState === "loading" && engineMetaObj
				? new Promise(function (resolve) { document.addEventListener("DOMContentLoaded", resolve, {once: true}); })
				: Promise.resolve();
			async function finishEngineData(name, bytes) {
				var xzParts = engineMetaObj && engineMetaObj.xzParts;
				if (!bytes || !xzParts || xzParts.indexOf(name) < 0) { return bytes; }
				var loader = await getLoaderModPromise();
				if (!window.__minecraftXZDecode) { throw new Error("XZ engine decoder is unavailable"); }
				var entries = await window.__minecraftXZDecode(bytes, loader);
				var out = entries && entries[name];
				if (!out) { throw new Error("XZ engine part " + name + " is missing"); }
				return out;
			}
			async function readEnginePart(name) {
				var id = "p-engine-" + name;
				var bytes = await readOtaPayload(id);
				if (bytes) { return bytes; }
				// Unchanged OTA chunks reuse the original embedded data.
				if (window.__webcraftOtaActive && !hasPayload(id)) { throw new Error("Missing OTA engine part " + name); }
				await engineParsed;
				var el = document.getElementById(id);
				var enc = el && el.getAttribute("data-enc");
				var s = payload(id);
				if (!s) { throw new Error("Missing embedded mod engine part " + name); }
				if (!enc || enc === "b64") { return b64(s); }
				var loader = getLoaderModPromise();
				if ((name === "classes" || name === "wasm") && window.__minecraftDecodePayloadInWorker) {
					return window.__minecraftDecodePayloadInWorker(s, enc, loader, "");
				}
				return window.__minecraftPayloadDecodeAsync(s, enc, loader);
			}
			async function engineData(name) {
				return finishEngineData(name, await readEnginePart(name));
			}
			function startEngineWasmCompile(capturedWasmRef) {
				if (engineMetaObj && (engineMetaObj.wasmFormat === "wsc05-xz" || engineMetaObj.wasmFormat === "xz")) {
					return engineData("wasm").then(async function (packedWasm) {
						var loader = await getLoaderModPromise();
						if (!window.__minecraftXZDecode) { throw new Error(engineMetaObj.wasmFormat === "wsc05-xz" ? "WSC05 engine decoder is unavailable" : "XZ engine decoder is unavailable"); }
						var entries = await window.__minecraftXZDecode(packedWasm, loader);
						var wasmBytes = entries && entries.wasm;
						if (!wasmBytes || !isWasmMagic(wasmBytes)) { throw new Error("Mod engine Wasm decode failed"); }
						engineWasmBytes = wasmBytes;
						if (capturedWasmRef) { capturedWasmRef.promise = Promise.resolve(wasmBytes); }
						return WebAssembly.compile(wasmBytes, { builtins: ["js-string"] });
					});
				}
				return engineData("wasm").then(function (rawWasmGz) {
					var gz = new Blob([rawWasmGz]);
					var stream = gz.stream().pipeThrough(new DecompressionStream("gzip"));
					var needCapture = !!(capturedWasmRef && offlineCache && engineCacheKey);
					if (!needCapture && !splitWasm && typeof WebAssembly.compileStreaming === "function") {
						var response = new Response(stream, { headers: { "Content-Type": "application/wasm" } });
						return WebAssembly.compileStreaming(response, { builtins: ["js-string"] });
					}
					if (needCapture && !splitWasm && typeof WebAssembly.compileStreaming === "function" && typeof stream.tee === "function") {
						var pair = stream.tee();
						capturedWasmRef.promise = new Response(pair[1]).arrayBuffer().then(function (buf) {
							return new Uint8Array(buf);
						}, function () { return null; });
						var responseT = new Response(pair[0], { headers: { "Content-Type": "application/wasm" } });
						return WebAssembly.compileStreaming(responseT, { builtins: ["js-string"] });
					}
					return new Response(stream).arrayBuffer().then(function (buf) {
						engineWasmBytes = new Uint8Array(buf);
						if (capturedWasmRef) { capturedWasmRef.promise = Promise.resolve(engineWasmBytes); }
						return WebAssembly.compile(engineWasmBytes, { builtins: ["js-string"] });
					});
				});
			}
			var pendingEngineCacheEntry = null;
			if (engineWanted) {
				if (!await window.__minecraftEnsureJvmMods() || typeof window.EaglerJvmTranslator.engineBegin !== "function") {
					throw new Error("The embedded Java mod runtime did not load");
				}
				var parts = { wasm: "embedded:classes263m.wasm", sizes: engineMetaObj.sizes };
				var rawEngine = null;
				if (!engineOff) {
					// Pass embedded payloads directly instead of blob: URLs so file:// integrated
					// server workers receive them via postMessage without Chromium's opaque-origin block.
					parts.translator = "embedded:minecraft-web-jvm-translator.js";
					parts.bridge = "embedded:minecraft-web-jvm-bridge.js";
					parts.table = "embedded:engine-table.json.gz";
					parts.classes = "embedded:engine-classes.wcp.gz";
					parts.mixins = "embedded:mixin-classes.wcp.gz";
					if (engineMetaObj.fabric) { parts.fabric = "embedded:fabric-api.jar"; }
					if (engineMetaObj.intermediary) { parts.intermediary = "embedded:intermediary-121.pack"; }
					var cachedEngine = null;
					if (offlineCache && engineCacheKey) {
						try {
							var ewKey = engineCacheKey + ":w", etKey = engineCacheKey + ":t", ecKey = engineCacheKey + ":c", emKey = engineCacheKey + ":m", efKey = engineCacheKey + ":f", eiKey = engineCacheKey + ":i";
							var ceReqs = [
								Promise.resolve(offlineCache.get(ewKey)).catch(function () { return null; }),
								Promise.resolve(offlineCache.get(etKey)).catch(function () { return null; }),
								Promise.resolve(offlineCache.get(ecKey)).catch(function () { return null; }),
								Promise.resolve(offlineCache.get(emKey)).catch(function () { return null; })
							];
							if (engineMetaObj.fabric) {
								ceReqs.push(Promise.resolve(offlineCache.get(efKey)).catch(function () { return null; }));
							} else {
								ceReqs.push(Promise.resolve(null));
							}
							if (engineMetaObj.intermediary) {
								ceReqs.push(Promise.resolve(offlineCache.get(eiKey)).catch(function () { return null; }));
							} else {
								ceReqs.push(Promise.resolve(null));
							}
							var ceArr = await Promise.all(ceReqs);
							if (ceArr[0] && isWasmMagic(ceArr[0]) && ceArr[1] && ceArr[1].byteLength && ceArr[2] && ceArr[2].byteLength && ceArr[3] && ceArr[3].byteLength
								&& (!engineMetaObj.fabric || (ceArr[4] && ceArr[4].byteLength))
								&& (!engineMetaObj.intermediary || (ceArr[5] && ceArr[5].byteLength))) {
								cachedEngine = { wasm: ceArr[0], table: ceArr[1], classes: ceArr[2], mixins: ceArr[3], fabric: ceArr[4] || null, intermediary: ceArr[5] || null };
							}
						} catch (eCe) { cachedEngine = null; }
					}
					if (cachedEngine) {
						engineWasmPrefetch = WebAssembly.compile(cachedEngine.wasm, { builtins: ["js-string"] });
						if (splitWasm) { engineWasmBytes = cachedEngine.wasm; }
						rawEngine = {
							translator: jvmModSources.translator,
							bridge: jvmModSources.bridge,
							table: cachedEngine.table,
							classes: cachedEngine.classes,
							mixins: cachedEngine.mixins,
							fabric: cachedEngine.fabric || null,
							intermediary: cachedEngine.intermediary || null
						};
						cachedEngine = null;
						console.info("[26.3-offline] warm-boot mod engine hit from IndexedDB cache");
					} else {
						// Decode all engine parts and start streaming WasmGC compilation in parallel with engineBegin.
						var capturedWasmRef = { promise: null };
						engineWasmPrefetch = startEngineWasmCompile(capturedWasmRef);
						var decodedParts = await Promise.all([
							engineData("table"),
							engineData("classes"),
							engineData("mixins"),
							engineMetaObj.fabric ? engineData("fabric") : Promise.resolve(null),
							engineMetaObj.intermediary ? engineData("intermediary") : Promise.resolve(null)
						]);
						rawEngine = {
							translator: jvmModSources.translator,
							bridge: jvmModSources.bridge,
							table: decodedParts[0],
							classes: decodedParts[1],
							mixins: decodedParts[2],
							fabric: decodedParts[3],
							intermediary: decodedParts[4]
						};
						if (offlineCache && engineCacheKey) {
							pendingEngineCacheEntry = {
								// Wasm decoding can still be in flight when the smaller parts finish.
								wasmCapture: capturedWasmRef,
								table: decodedParts[0],
								classes: decodedParts[1],
								mixins: decodedParts[2],
								fabric: decodedParts[3],
								intermediary: decodedParts[4]
							};
						}
						decodedParts = null;
					}
				}
				if (!engineOff) {
					try { if (await seedPrecomputedMixinCache(getLoaderModPromise)) { console.info("[26.3-offline] embedded Mixin cache ready"); } }
					catch (eMx) { console.warn("[26.3-offline] embedded Mixin cache skipped", eMx); }
				}
				try {
					engineMods = await window.EaglerJvmTranslator.engineBegin({
						parts: parts, raw: rawEngine, off: engineOff,
						onStage: function (msg, pct) { if (!engineOff && msg) { stage(msg, pct == null ? null : pct); } }
					});
				} catch (enginePrepErr) {
					console.error("[26.3-offline] mods failed to prepare; continuing without broken mods", enginePrepErr);
					var prepRec = null;
					try {
						if (window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.engineRecoverFromFailure === "function") {
							prepRec = window.EaglerJvmTranslator.engineRecoverFromFailure(enginePrepErr, "Preparing mods");
						}
					} catch (_pr) {}
					if (prepRec && prepRec.action === "reload" && prepRec.isolated === true && prepRec.filename) {
						if (shell && typeof shell.bootRecovery === "function") {
							shell.bootRecovery("mods", (prepRec.culprit ? prepRec.culprit : "A mod") + " failed to load \u2014 restarting without it...");
						}
						var prepPersist = (prepRec.persistPromise && typeof prepRec.persistPromise.then === "function")
							? Promise.race([
								prepRec.persistPromise.catch(function () { return false; }),
								new Promise(function (resolve) { setTimeout(function () { resolve(false); }, 1500); })
							])
							: Promise.resolve(true);
						var prepDelay = new Promise(function (resolve) { setTimeout(resolve, 450); });
						Promise.all([prepPersist, prepDelay]).then(function () {
							if (window.__webcraftOtaActive) { try { window.localStorage.removeItem("webcraft.ota.pendingBoot"); } catch (e) {} }
							if (shell && typeof shell.allowUnload === "function") { shell.allowUnload(); }
							location.reload();
						});
						return;
					}
					if (!prepRec && shell.modBootFailure) { shell.modBootFailure("Preparing mods", enginePrepErr); }
					engineMods = null;
				}
				rawEngine = null;
			}
			startingMods = !!engineMods;
			if (engineMods) {
				window.__minecraftEngineChosen = true;
				compilePromise = engineWasmPrefetch || startEngineWasmCompile();
				engineWasmPrefetch = null;
			} else {
				if (engineWasmPrefetch) { engineWasmPrefetch.catch(function () {}); engineWasmPrefetch = null; }
				engineWasmBytes = null;
				if (!compilePromise) {
					compilePromise = WebAssembly.compile(wasm, { builtins: ["js-string"] });
				}
				pendingEngineCacheEntry = null;
			}
			// Do not hold vanilla startup for the parser. Clean up late elements too.
			function removeEngineParts() {
				["", "-table", "-classes", "-mixins", "-fabric", "-intermediary", "-wasm"].forEach(function (suffix) {
					removeEl(document.getElementById("p-engine" + suffix));
				});
			}
			if (document.readyState === "loading") {
				document.addEventListener("DOMContentLoaded", removeEngineParts, {once: true});
			} else { removeEngineParts(); }
			var module = await compilePromise;
			compilePromise = null;
			if (engineMods && engineWasmBytes) { wasm = engineWasmBytes; engineWasmBytes = null; }
			shell.mark("engine");
			window.__minecraftWebSharedModule = module;
			window.__minecraftClientModule = module;
			if (splitWasm) {
				window.__minecraftWorkerServerWasm = pendingOfflineCacheWrite && !engineMods ? wasm.slice() : wasm;
			}
			if (pendingOfflineCacheWrite && pendingOfflineCacheWrite.cache) {
				var ewJob = pendingOfflineCacheWrite;
				var ewStore = ewJob.cache;
				var earlyEntries = [];
				var earlyKeys = [];
				var earlyWasmBytes = ewJob.wasm || wasm;
				ewJob.wasm = null;
				if (earlyWasmBytes && ewJob.wasmKey) {
					earlyEntries.push([ewJob.wasmKey, earlyWasmBytes]);
					earlyKeys.push(ewJob.wasmKey);
				}
				earlyWasmBytes = null;
				if ((isAssetsV2 || hadSidecarUnpack) && ewJob.rest && ewJob.miscKey) {
					try {
						var eEnts = window.__minecraftArchiveUnpack(ewJob.rest);
						if (ewJob.ppmd && window.__minecraftMergePpmdEntries) {
							window.__minecraftMergePpmdEntries(eEnts, window.__minecraftArchiveUnpack(ewJob.ppmd));
						}
						delete eEnts.assets;
						delete eEnts.index;
						delete eEnts.index_bin;
						delete eEnts.assets_pngp02;
						delete eEnts.assets_nonpng;
						delete eEnts.assets_lang01;
						delete eEnts.limg_wasm;
						delete eEnts.limg5_wasm;
						delete eEnts.limg6_wasm;
						delete eEnts.uhex_wasm;
						delete eEnts.pano_webp;
						if (ewJob.structKey && eEnts.structures_snbt && eEnts.structures_snbt.length) {
							earlyEntries.push([ewJob.structKey, packArchive({ structures_snbt: eEnts.structures_snbt })]);
							earlyKeys.push(ewJob.structKey);
							delete eEnts.structures_snbt;
							ewJob.hasStruct = true;
						} else if (ewJob.structKey && eEnts.structures && eEnts.structures.length && eEnts.structures_index && eEnts.structures_index.length) {
							earlyEntries.push([ewJob.structKey, packArchive({ structures: eEnts.structures, structures_index: eEnts.structures_index })]);
							earlyKeys.push(ewJob.structKey);
							delete eEnts.structures;
							delete eEnts.structures_index;
							ewJob.hasStruct = true;
						}
						earlyEntries.push([ewJob.miscKey, packArchive(eEnts)]);
						earlyKeys.push(ewJob.miscKey);
						eEnts = null;
						ewJob.rest = null;
						ewJob.ppmd = null;
						ewJob.miscPersisted = true;
					} catch (earlyMiscErr) {}
				}
				if (earlyEntries.length) {
					var hadEarlyStruct = !!ewJob.hasStruct;
					var ePutP = (typeof ewStore.putMany === "function")
						? Promise.resolve(ewStore.putMany(earlyEntries))
						: Promise.all(earlyEntries.map(function (ent) { return Promise.resolve(ewStore.put(ent[0], ent[1])); }));
					earlyEntries = null;
					ewJob.earlyWritePromise = ePutP.then(function () {
						if (window.__minecraftAddCacheHints) { window.__minecraftAddCacheHints(ewStore, earlyKeys); }
						else if (window.__minecraftAddCacheHint) {
							for (var eki = 0; eki < earlyKeys.length; eki++) { window.__minecraftAddCacheHint(ewStore, earlyKeys[eki]); }
						}
						if (hadEarlyStruct) { packedStructuresSnbt = null; }
						return true;
					}, function () {
						return false;
					});
				}
				ewJob = null;
			}
			wasm = null;
			window.__minecraftServerModuleUrl = "embedded:";
			var compile = WebAssembly.compile;
			WebAssembly.compile = function (src, opts) {
				return src instanceof WebAssembly.Module ? Promise.resolve(src) : compile.call(WebAssembly, src, opts);
			};
			var rawV2Index = null;
			if (assetsV2Promise) {
				var v2Done = await assetsV2Promise;
				assetsV2Promise = null;
				assets = v2Done.assets;
				rawV2Index = v2Done.index;
				if (v2Done.extra) { extraAssetParts = v2Done.extra; }
				v2Done = null;
			} else if (uhexV2Promise) {
				var u2Res = await uhexV2Promise;
				uhexV2Promise = null;
				if (u2Res) {
					if (!extraAssetParts) { extraAssetParts = {}; }
					var u2ks = Object.keys(u2Res);
					for (var u2i = 0; u2i < u2ks.length; u2i++) { extraAssetParts[u2ks[u2i]] = u2Res[u2ks[u2i]]; }
				}
			}
			if (panoPngPromise) {
				try {
					var panoPngs = await panoPngPromise;
					panoPngPromise = null;
					if (panoPngs) {
						if (!extraAssetParts) { extraAssetParts = {}; }
						var pks = Object.keys(panoPngs);
						for (var pki = 0; pki < pks.length; pki++) { extraAssetParts[pks[pki]] = panoPngs[pks[pki]]; }
					}
				} catch (pErr) {
					panoPngPromise = null;
				}
			}
			var extraAssetsBin = null, extraAssetsIdx = null;
			if (extraAssetParts) {
				var exAssetKeys = Object.keys(extraAssetParts);
				if (exAssetKeys.length) {
					var addBytes = 0;
					for (var ai = 0; ai < exAssetKeys.length; ai++) { addBytes += extraAssetParts[exAssetKeys[ai]].byteLength; }
					if (addBytes > 0) {
						// Pack extra assets (panoramas/unifont) into a standalone side-bundle so we never reallocate or copy ~35-45 MB assets.bin.
						extraAssetsBin = new Uint8Array(addBytes);
						extraAssetsIdx = {};
						var writeOff = 0;
						for (var aj = 0; aj < exAssetKeys.length; aj++) {
							var ekName = exAssetKeys[aj], eBytes = extraAssetParts[ekName];
							extraAssetParts[ekName] = null;
							extraAssetsBin.set(eBytes, writeOff);
							extraAssetsIdx[ekName] = [writeOff, eBytes.byteLength];
							writeOff += eBytes.byteLength;
						}
					}
				}
				extraAssetParts = null;
				if (meta.profile === "fast-boot") {
					try { predecodePanorama(extraAssetsIdx, extraAssetsBin); } catch (e) {}
				}
			} else if (deferredExtras) {
				extraAssetsBin = deferredExtras.bytes || new Uint8Array(0);
				extraAssetsIdx = deferredExtras.index || deferredExtras.external;
			} else if (warmExtraAssets && warmExtraIndex) {
				extraAssetsBin = warmExtraAssets;
				extraAssetsIdx = (typeof warmExtraIndex === "string")
					? JSON.parse(warmExtraIndex)
					: (warmExtraIndex instanceof Uint8Array ? JSON.parse(td.decode(warmExtraIndex)) : warmExtraIndex);
			}
			warmExtraAssets = null;
			warmExtraIndex = null;
			if (rawV2Index) {
				parsedIndex = buildParsedAssetsIndex(rawV2Index);
				window.__minecraftAssetsIndex = parsedIndex ? parsedIndex.obj : rawV2Index;
				window.__minecraftParsedAssetsIndex = parsedIndex;
				rawV2Index = null;
			}
			if (pendingOfflineCacheWrite && assets) {
				window.__minecraftPendingAssetsCache = true;
				if (isAssetsV2 || hadSidecarUnpack) {
					pendingOfflineCacheWrite.unpackedAssets = assets;
					pendingOfflineCacheWrite.unpackedIndex = window.__minecraftAssetsIndex;
					if (deferredExtras) {
						pendingOfflineCacheWrite.deferredExtras = deferredExtras;
					} else if (extraAssetsBin && extraAssetsIdx) {
						pendingOfflineCacheWrite.extraAssets = extraAssetsBin;
						pendingOfflineCacheWrite.extraIndex = extraAssetsIdx;
					}
				}
			}
			// Publish embedded asset globals before TeaVM.wasmGC.load so mod preLaunch
			// entrypoints that read Language / WebPackResources see the packed assets.
			window.__minecraftAssetsBinRaw = assets;
			window.__minecraftWorkerAssetsRaw = assets;
			window.__minecraftWorkerAssetsIndex = window.__minecraftAssetsIndex;
			if (extraAssetsBin && extraAssetsIdx) {
				window.__minecraftExtraAssetsRaw = extraAssetsBin;
				window.__minecraftExtraAssetsIndex = extraAssetsIdx;
				window.__minecraftWorkerExtraAssetsRaw = extraAssetsBin;
				window.__minecraftWorkerExtraAssetsIndex = extraAssetsIdx;
			}
			assets = null;
			extraAssetsBin = null;
			extraAssetsIdx = null;
			if (needLangLoaderMod()) {
				var langModP = getLoaderModPromise();
				if (langModP) {
					var langMod = await langModP;
					if (langMod instanceof WebAssembly.Module) {
						compiledLoaderMod = langMod;
					} else if (langMod && (langMod instanceof Uint8Array || langMod instanceof ArrayBuffer)
						&& typeof WebAssembly === "object" && typeof WebAssembly.compile === "function") {
						try { compiledLoaderMod = await WebAssembly.compile(langMod); } catch (_langModErr) {}
					}
				}
			}
			var before = Promise.resolve(shell.beforeMain ? shell.beforeMain() : null).catch(function () {});
			var teavm = (await Promise.all([TeaVM.wasmGC.load(module), before]))[0];
			startingMods = false;
			if (typeof teavm.exports.main !== "function") { throw new Error("TeaVM WASM-GC module did not export main"); }
			var simd = window.__mcWebSimd || window.__twitSimd;
			if (simd) {
				var simdMem = window.__teavmMemory || teavm.exports["teavm.memory"];
				if (simdMem) { simd.bind(simdMem); }
			}
			glProbeReady = true;
			stage("Starting", 96);
			fitCanvas();
			shell.engineStarting();
			startingMods = !!engineMods;
			// Clear OTA pendingBoot once the engine reaches any post-loading frame or resource reload
			// (covers Quick Play, custom title screens, and older HTML shells whose bootstrap only listens for title).
			function clearOtaPending() {
				if (!window.__webcraftOtaActive) { return; }
				try { window.localStorage.removeItem("webcraft.ota.pendingBoot"); } catch (e) {}
			}
			if (window.__webcraftOtaActive && typeof shell.on === "function") {
				shell.on("title", clearOtaPending);
				shell.on("reloaded", clearOtaPending);
				shell.on("status", function (text) {
					if (typeof text === "string" && text.indexOf("overlay=LoadingOverlay") < 0) { clearOtaPending(); }
				});
			}
			// Count only unfinished mod starts. The cache flush timer is not a title event.
			if (typeof shell.on === "function" && window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.engineTitle === "function") {
				shell.on("title", window.EaglerJvmTranslator.engineTitle);
			}
			var offlineModRecovering = false;
			function recoverOfflineModCrash(err) {
				if (offlineModRecovering) { return true; }
				if (!engineMods) { return false; }
				offlineModRecovering = true;
				pendingEngineCacheEntry = null;
				console.error("[26.3-offline] modded game failed; recovering so game still loads", err);
				var rec = null;
				try {
					if (window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.engineRecoverFromFailure === "function") {
						rec = window.EaglerJvmTranslator.engineRecoverFromFailure(err, "Starting game with mods", { persistHeld: true });
					}
				} catch (_re) {}
				if (!rec && shell.modBootFailure) { shell.modBootFailure("Starting game with mods", err); }
				var canReload = !!(rec && ((rec.action === "reload" && rec.isolated === true && rec.filename) || rec.persisted === true));
				if (!canReload) {
					return false;
				}
				var notice = (rec.culprit ? rec.culprit + " failed to load" : "A mod failed to load")
					+ (rec.isolated ? " \u2014 restarting without it..." : " \u2014 restarting without broken mods...");
				if (shell && typeof shell.bootRecovery === "function") {
					shell.bootRecovery("mods", notice);
				} else {
					stage(notice, null);
				}
				var recPersist = (rec.persistPromise && typeof rec.persistPromise.then === "function")
					? Promise.race([
						rec.persistPromise.catch(function () { return false; }),
						new Promise(function (resolve) { setTimeout(function () { resolve(false); }, 1500); })
					])
					: Promise.resolve(true);
				var recDelay = new Promise(function (resolve) { setTimeout(resolve, 500); });
				Promise.all([recPersist, recDelay]).then(function () {
					clearOtaPending();
					if (shell && typeof shell.allowUnload === "function") { shell.allowUnload(); }
					location.reload();
				});
				return true;
			}
			var mainResult;
			try {
				mainResult = teavm.exports.main([]);
			} catch (syncMainErr) {
				if (recoverOfflineModCrash(syncMainErr)) { return; }
				throw syncMainErr;
			}
			if (engineMods && mainResult && typeof mainResult.catch === "function") {
				mainResult.catch(function (err) {
					if (!recoverOfflineModCrash(err)) {
						pendingEngineCacheEntry = null;
						if (shell.modBootFailure) shell.modBootFailure("Starting game with mods", err);
						shell.bootFailed(err);
						console.error("[26.3-offline] modded game failed", err);
					}
				});
			}
			startingMods = false;
			var offlineTitleNotified = false;
			function notifyOfflineTitle() {
				if (offlineTitleNotified) { return; }
				offlineTitleNotified = true;
				if (typeof window.__minecraftNotifyWorkerTitle === "function") {
					window.__minecraftNotifyWorkerTitle();
				}
				if (packedUpdater) {
					try {
						(0, eval)(td.decode(packedUpdater));
						packedUpdater = null;
						if (window.WebcraftUpdater && typeof window.WebcraftUpdater.checkNow === "function") {
							window.WebcraftUpdater.checkNow(false);
						}
					} catch (uErr) {}
				}
			}
			var offlineCacheFlushed = false;
			async function flushOfflineCache() {
				if (offlineCacheFlushed) { return; }
				offlineCacheFlushed = true;
				notifyOfflineTitle();
				var job = pendingOfflineCacheWrite;
				pendingOfflineCacheWrite = null;
				if (job && job.deferredExtras) {
					try { await job.deferredExtras.ready; }
					catch (err) { window.__minecraftPendingAssetsCache = false; return; }
					job.extraAssets = job.deferredExtras.bytes;
					job.extraIndex = job.deferredExtras.index;
					job.deferredExtras = null;
				}
				var clearPending = function () { window.__minecraftPendingAssetsCache = false; };
				var flushEngineToCache = function () {
					var eJob = pendingEngineCacheEntry;
					pendingEngineCacheEntry = null;
					if (!eJob || !offlineCache || !engineCacheKey || !eJob.wasmCapture.promise) { return Promise.resolve(); }
					return Promise.resolve(eJob.wasmCapture.promise).then(function (wasmBytes) {
						if (!wasmBytes || !isWasmMagic(wasmBytes)) { return; }
						var ePuts = [
							[engineCacheKey + ":w", wasmBytes],
							[engineCacheKey + ":t", eJob.table],
							[engineCacheKey + ":c", eJob.classes],
							[engineCacheKey + ":m", eJob.mixins]
						];
						var eKeys = [engineCacheKey + ":w", engineCacheKey + ":t", engineCacheKey + ":c", engineCacheKey + ":m"];
						if (eJob.fabric) {
							ePuts.push([engineCacheKey + ":f", eJob.fabric]);
							eKeys.push(engineCacheKey + ":f");
						}
						if (eJob.intermediary) {
							ePuts.push([engineCacheKey + ":i", eJob.intermediary]);
							eKeys.push(engineCacheKey + ":i");
						}
						var putP = (typeof offlineCache.putMany === "function")
							? Promise.resolve(offlineCache.putMany(ePuts))
							: Promise.all(ePuts.map(function (ent) { return Promise.resolve(offlineCache.put(ent[0], ent[1])); }));
						return putP.then(function () {
							if (window.__minecraftAddCacheHints) { window.__minecraftAddCacheHints(offlineCache, eKeys); }
							else if (window.__minecraftAddCacheHint) {
								for (var ei = 0; ei < eKeys.length; ei++) { window.__minecraftAddCacheHint(offlineCache, eKeys[ei]); }
							}
							if (typeof offlineCache.keys === "function" && typeof offlineCache.delMany === "function") {
								var keepEng = Object.create(null);
								for (var eki = 0; eki < eKeys.length; eki++) { keepEng[eKeys[eki]] = true; }
								return Promise.resolve(offlineCache.keys()).then(function (allKs) {
									var staleEng = [];
									for (var aki = 0; aki < allKs.length; aki++) {
										var ak = allKs[aki];
										if (typeof ak === "string" && ak.indexOf(":engine2:") >= 0 && !keepEng[ak]) {
											staleEng.push(ak);
										}
									}
									if (!staleEng.length) { return; }
									if (window.__minecraftRemoveCacheHint) {
										for (var sri = 0; sri < staleEng.length; sri++) { window.__minecraftRemoveCacheHint(offlineCache, staleEng[sri]); }
									}
									return offlineCache.delMany(staleEng);
								}).catch(function () {});
							}
						}, function () {});
					}, function () {});
				};
				if (!job || !job.cache) {
					flushEngineToCache().then(clearPending, clearPending);
					return;
				}
				var cStore = job.cache, wKey = job.wasmKey, mKey = job.miscKey, aKey = job.assetsKey, iKey = job.indexKey, xaKey = job.extraAssetsKey, xiKey = job.extraIndexKey, rKey = job.restKey, sKey = job.structKey;
				var wRef = job.wasm, rRef = job.rest, pRef = job.ppmd;
				var uaRef = job.unpackedAssets || null, uiRef = job.unpackedIndex || null;
				var xeRef = job.extraAssets || null, xiRef = job.extraIndex || null;
				var earlyWriteP = job.earlyWritePromise || Promise.resolve(true);
				var miscPersisted = !!job.miscPersisted;
				var hasStruct = !!job.hasStruct;
				job.wasm = null; job.rest = null; job.ppmd = null;
				job.unpackedAssets = null; job.unpackedIndex = null;
				job.extraAssets = null; job.extraIndex = null;
				job.earlyWritePromise = null;
				Promise.resolve(earlyWriteP).then(function (earlyOk) {
					if (!earlyOk && miscPersisted) {
						wRef = null; rRef = null; pRef = null; uaRef = null; uiRef = null; xeRef = null; xiRef = null;
						flushEngineToCache().then(clearPending, clearPending);
						return;
					}
					var putEntries = [];
					var putKeys = [];
					var keepKeys = engineCacheKey ? [wKey, engineCacheKey + ":w", engineCacheKey + ":t", engineCacheKey + ":c", engineCacheKey + ":m", engineCacheKey + ":f", engineCacheKey + ":i"] : [wKey];
					var wroteStruct = hasStruct;
					if (wRef) {
						putEntries.push([wKey, wRef]);
						putKeys.push(wKey);
						wRef = null;
					}
					var useSplit = false;
					if (miscPersisted && uaRef && uiRef && mKey && aKey && iKey) {
						var uiBytes = new TextEncoder().encode(typeof uiRef === "string" ? uiRef : JSON.stringify(uiRef));
						putEntries.push([aKey, uaRef], [iKey, uiBytes]);
						putKeys.push(aKey, iKey);
						keepKeys.push(mKey, aKey, iKey);
						if (xeRef && xiRef && xaKey && xiKey) {
							var xiBytes = new TextEncoder().encode(typeof xiRef === "string" ? xiRef : JSON.stringify(xiRef));
							putEntries.push([xaKey, xeRef], [xiKey, xiBytes]);
							putKeys.push(xaKey, xiKey);
							keepKeys.push(xaKey, xiKey);
						}
						if (hasStruct && sKey) { keepKeys.push(sKey); }
						useSplit = true;
					} else if (rRef) {
						var rawBuf = rRef; rRef = null;
						var ppmdBuf = pRef; pRef = null;
						try {
							var ents = window.__minecraftArchiveUnpack(rawBuf);
							if (ppmdBuf && window.__minecraftMergePpmdEntries) {
								window.__minecraftMergePpmdEntries(ents, window.__minecraftArchiveUnpack(ppmdBuf));
							}
							var assetsBuf = null, indexBuf = null;
							if (uaRef && uiRef) {
								// Store unpacked assets+index directly under separate keys so warm boots skip LIMG06/PNGP02/UHEX03 without copying ~50 MB into packArchive.
								assetsBuf = uaRef;
								indexBuf = new TextEncoder().encode(typeof uiRef === "string" ? uiRef : JSON.stringify(uiRef));
								delete ents.assets; delete ents.index; delete ents.index_bin;
								delete ents.assets_pngp02; delete ents.assets_nonpng; delete ents.assets_lang01;
								delete ents.limg_wasm; delete ents.limg5_wasm; delete ents.limg6_wasm; delete ents.uhex_wasm;
								delete ents.pano_webp;
							} else if (ents && ents.assets && ents.assets.length && (ents.index || ents.index_bin)) {
								assetsBuf = ents.assets;
								indexBuf = ents.index || ents.index_bin;
								delete ents.assets; delete ents.index; delete ents.index_bin;
							}
							if (sKey && ents && ents.structures_snbt && ents.structures_snbt.length) {
								putEntries.push([sKey, packArchive({ structures_snbt: ents.structures_snbt })]);
								putKeys.push(sKey);
								keepKeys.push(sKey);
								delete ents.structures_snbt;
								wroteStruct = true;
							} else if (sKey && ents && ents.structures && ents.structures.length && ents.structures_index && ents.structures_index.length) {
								putEntries.push([sKey, packArchive({ structures: ents.structures, structures_index: ents.structures_index })]);
								putKeys.push(sKey);
								keepKeys.push(sKey);
								delete ents.structures; delete ents.structures_index;
								wroteStruct = true;
							}
							if (assetsBuf && indexBuf && mKey && aKey && iKey) {
								putEntries.push([mKey, packArchive(ents)], [aKey, assetsBuf], [iKey, indexBuf]);
								putKeys.push(mKey, aKey, iKey);
								keepKeys.push(mKey, aKey, iKey);
								if (xeRef && xiRef && xaKey && xiKey) {
									var xiBytes2 = new TextEncoder().encode(typeof xiRef === "string" ? xiRef : JSON.stringify(xiRef));
									putEntries.push([xaKey, xeRef], [xiKey, xiBytes2]);
									putKeys.push(xaKey, xiKey);
									keepKeys.push(xaKey, xiKey);
								}
								useSplit = true;
							} else if (rKey) {
								var slimBuf = (ppmdBuf || uaRef || wroteStruct) ? packArchive(ents) : rawBuf;
								putEntries.push([rKey, slimBuf]);
								putKeys.push(rKey);
								keepKeys.push(rKey);
							}
							ents = null; assetsBuf = null; indexBuf = null;
						} catch (e) {
							if (!ppmdBuf && !uaRef && rKey) {
								putEntries.push([rKey, rawBuf]);
								putKeys.push(rKey);
								keepKeys.push(rKey);
							}
						}
						rawBuf = null; ppmdBuf = null;
					}
					uaRef = null; uiRef = null; xeRef = null; xiRef = null; rRef = null; pRef = null;
					if (!putEntries.length) {
						clearPending();
						return;
					}
					var batchP = (typeof cStore.putMany === "function")
						? Promise.resolve(cStore.putMany(putEntries))
						: Promise.all(putEntries.map(function (ent) { return Promise.resolve(cStore.put(ent[0], ent[1])); }));
					putEntries = null;
					return batchP.then(function () {
						clearPending();
						if (wroteStruct) { packedStructuresSnbt = null; }
						if (window.__minecraftAddCacheHints) { window.__minecraftAddCacheHints(cStore, putKeys); }
						else if (window.__minecraftAddCacheHint) {
							for (var kpi = 0; kpi < putKeys.length; kpi++) { window.__minecraftAddCacheHint(cStore, putKeys[kpi]); }
						}
						if ((useSplit || keepKeys.length > 1) && window.__minecraftPruneStore) {
							return Promise.resolve(window.__minecraftPruneStore(cStore, keepKeys)).then(flushEngineToCache);
						}
						return flushEngineToCache();
					}, clearPending);
				}, clearPending).catch(clearPending);
			}
			if (shell && typeof shell.on === "function") {
				shell.on("title", function () {
					notifyOfflineTitle();
					setTimeout(flushOfflineCache, 250);
				});
				shell.on("reloaded", function () {
					notifyOfflineTitle();
					setTimeout(flushOfflineCache, 500);
				});
			}
			setTimeout(flushOfflineCache, 15000);
			if (ensureOgvp) {
				var ogvpScheduled = false;
				var scheduleOgvp = function () {
					if (ogvpScheduled) { return; }
					ogvpScheduled = true;
					if (typeof requestIdleCallback === "function") {
						requestIdleCallback(function () { ensureOgvp(); }, { timeout: 2000 });
					} else {
						setTimeout(function () { ensureOgvp(); }, 250);
					}
				};
				if (shell && typeof shell.on === "function") {
					shell.on("title", scheduleOgvp);
					shell.on("reloaded", function () { setTimeout(scheduleOgvp, 2000); });
				} else {
					setTimeout(scheduleOgvp, 2500);
				}
			}
			seedShaderPacks(shaderPacks, meta.shaderpacks);
			shaderPacks = null;
		} catch (error) {
			if (startingMods) {
				try {
					var catchRec = window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.engineRecoverFromFailure === "function"
						? window.EaglerJvmTranslator.engineRecoverFromFailure(error, "Starting game with mods", { persistHeld: true })
						: null;
					var catchCanReload = !!(catchRec && ((catchRec.action === "reload" && catchRec.isolated === true && catchRec.filename) || catchRec.persisted === true));
					if (catchCanReload) {
						var catchNotice = (catchRec.culprit ? catchRec.culprit + " failed to load" : "A mod failed to load")
							+ " \u2014 restarting without broken mods...";
						if (shell && typeof shell.bootRecovery === "function") { shell.bootRecovery("mods", catchNotice); }
						var catchPersist = (catchRec.persistPromise && typeof catchRec.persistPromise.then === "function")
							? Promise.race([
								catchRec.persistPromise.catch(function () { return false; }),
								new Promise(function (resolve) { setTimeout(function () { resolve(false); }, 1500); })
							])
							: Promise.resolve(true);
						var catchDelay = new Promise(function (resolve) { setTimeout(resolve, 500); });
						Promise.all([catchPersist, catchDelay]).then(function () {
							if (window.__webcraftOtaActive) { try { window.localStorage.removeItem("webcraft.ota.pendingBoot"); } catch (e) {} }
							if (shell && typeof shell.allowUnload === "function") { shell.allowUnload(); }
							location.reload();
						});
						console.error("[26.3-offline] modded startup failed; recovering", error);
						return;
					}
				} catch (_ce) {}
				if (shell.modBootFailure) shell.modBootFailure("Starting game with mods", error);
			}
			shell.bootFailed(error);
			console.error("[26.3-offline] startup failed", error);
		}
	}
	await boot();
};"""

def shader_pack_bundle(folder):
    if not folder:
        return b"", []
    listing = json.loads(text(os.path.join(folder, "packs.json")))
    blob, spans = bytearray(), []
    for entry in listing:
        data = read(os.path.join(folder, entry["file"]))
        if data[:2] != b"PK":
            raise ValueError("%s is not a zip" % entry["file"])
        data, _ = _opt_zip(data)
        spans.append({"file": entry["file"], "offset": len(blob), "size": len(data)})
        blob += data
    return bytes(blob), spans

def _check_index_html():
    index_html = text(os.path.join(SRC, "index.html"))
    # Staging can minify the launcher. Match stable API and event names here.
    for needle in ("minecraft-web-auth-vault.js", "floatfloat(", "_frag_output_00", "classes263.wasm-runtime.js",
                   "minecraft-web-mesh.js", "minecraft-web-simd-kernels.js", "minecraft-web-openal.js",
                   "minecraft-web-jvm-translator.js", "minecraft-web-jvm-bridge.js",
                   "minecraft-web-modrinth.js", "WEAK_GPU_PIXEL_BUDGET",
                   "__minecraftSdlCheckResize", "orientationchange", "fullscreenchange",
                   "visualViewport", "minecraft-web:shaderpack",
                   "__minecraftEngineParts", "__minecraftEngineWanted", "engineBegin"):
        if needle not in index_html:
            raise ValueError("served index.html changed (%s missing); update this packager's BOOT" % needle)

def _extract_script_payload_with_enc(doc, script_id):
    pattern = r'<script\s+([^>]*\bid="%s"[^>]*)>(.*?)</script>' % re.escape(script_id)
    match = re.search(pattern, doc, re.S)
    if not match:
        return None, None
    attrs, body = match.group(1), match.group(2)
    enc_match = re.search(r'\bdata-enc="([^"]+)"', attrs)
    enc = enc_match.group(1) if enc_match else "h85"
    if body.startswith("<![CDATA[") and body.endswith("]]>"):
        body = body[9:-3].replace("]]]]><![CDATA[>", "]]>")
    elif script_id == "p-loader" or enc == "h85":
        body = body.strip()
    return body, enc

def _decode_payload_text(body, enc):
    if enc in ("b64", "base64"):
        return base64.b64decode(re.sub(r"\s+", "", body))
    if enc == "uutf4":
        return uutf4_html_decode(body)
    if enc == "xutf3":
        return xutf3_xml_decode(body)
    if enc == "uutf":
        return uutf_html_decode(body)
    if enc == "xutf2":
        return xutf2_xml_decode(body)
    if enc == "b122":
        return base122_html_decode(body)
    if enc == "xutf":
        return xml_utf8_decode(body)
    if enc == "win1252":
        return win1252_html_decode(body)
    if enc == "h85":
        cleaned = re.sub(r"[\t\n\f\r ]+", "", body)
        return base64.b85decode(cleaned.replace(".", "<"))
    raise ValueError("unknown payload encoding: %s" % enc)

def _read_bundle_text(path):
    raw = read(path)
    head = raw[:2048].lower()
    if b'charset="windows-1252"' in head or b"charset=windows-1252" in head:
        return win1252_bytes_to_str(raw)
    return raw.decode("utf-8")

def _check_container_header(packed, label):
    if len(packed) < 16 or packed[:8] not in (b"MCXC001\x00", b"MCGC001\x00", b"MCDC001\x00", b"MCSC001\x00"):
        raise ValueError("%s has invalid compressed container magic" % label)
    raw_size, packed_size = struct.unpack_from("<II", packed, 8)
    if raw_size < 12 or packed_size != len(packed) - 16 or raw_size + packed_size > 1024 * 1024 * 1024:
        raise ValueError("%s failed container size check (raw=%d, packed=%d, len=%d)" % (
            label, raw_size, packed_size, len(packed)))
    return raw_size, packed_size

def _extract_loader_from_doc(doc, path):
    loader_body, _ = _extract_script_payload_with_enc(doc, "p-loader")
    if loader_body is not None:
        wasm = base64.b64decode(loader_body)
        if wasm[:4] != b"\x00asm":
            raise ValueError("p-loader in %s is not a valid WebAssembly module" % path)
        return wasm, loader_body.strip(), ""
    boot_body, _ = _extract_script_payload_with_enc(doc, "p-boot")
    if boot_body is not None:
        slots = _unpack_p_boot(boot_body)
        if not slots or (len(slots[0]) > 0 and slots[0][:4] != b"\x00asm"):
            raise ValueError("p-boot slot 0 in %s is not a valid WebAssembly module" % path)
        loader_js = slots[2].decode("utf-8", "replace") if len(slots) > 2 else ""
        return slots[0], base64.b64encode(slots[0]).decode("ascii"), loader_js
    raise ValueError("neither p-loader nor p-boot found in %s" % path)

def load_prebuilt_decoder(path):
    """Load the compiled XZ decoder WASM from a .wasm file or an existing offline HTML/XML/SVG bundle."""
    raw = read(path)
    if raw[:4] == b"\x00asm":
        return raw
    doc = _read_bundle_text(path)
    wasm, _, _ = _extract_loader_from_doc(doc, path)
    return wasm

def _display_path(path):
    try:
        return os.path.relpath(path, REPO)
    except ValueError:  # Different Windows drives.
        return path


def _archive_labels(archive, variant, experiments):
    slug = format_experiment_slug(experiments)
    tag = variant + "-" + slug if slug else variant
    wasm_sha = archive["meta"]["wasmSha256"]
    build_tag = "%s offline, engine %s, %s" % (archive["version"], wasm_sha[:12], tag)
    if "rest_packed" not in archive:
        return build_tag, "%s_%s" % (wasm_sha, tag)
    digest = hashlib.sha256(archive["rest_packed"])
    digest.update(archive.get("ppmd_packed", b""))
    digest.update(archive.get("limg_packed", b""))
    digest.update(archive.get("jvm_packed", b""))
    return build_tag, "%s_%s_%s" % (wasm_sha[:32], digest.hexdigest()[:16], tag)


def _reuse_metadata(doc, meta_bytes, streams):
    # Page labels alone cannot establish which sound variant or engine is packed.
    if not meta_bytes:
        raise ValueError("reused archive is missing packed metadata")
    meta = ap.unpack_meta_v2(meta_bytes)
    version = json.loads(text(os.path.join(SRC, "version.json")))["id"]
    if not isinstance(meta, dict) or meta.get("version") != version:
        raise ValueError("reused archive version does not match the staged site")
    variant = next((key for key, mode in VARIANTS.items() if meta.get("sounds") == mode), None)
    digest = meta.get("wasmSha256")
    if not variant or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("reused archive has invalid variant or engine metadata")
    if meta.get("profile", "extreme") not in ("fast", "fast-boot", "extreme"):
        raise ValueError("reused archive has an unknown profile")
    experiments = parse_experiments(meta.get("experiments"))
    streams.update(version=version, meta=meta, variant=variant, experiments=experiments)
    build_tag, cache_key = _archive_labels(streams, variant, experiments)
    build = re.search(r'<meta\s+name="minecraft-build"\s+content="([^"]*)"', doc)
    cache = re.search(r'<meta\s+name="minecraft-cache-key"\s+content="([^"]*)"', doc)
    exp = re.search(r'<meta\s+name="webcraft-experiments"\s+content="([^"]*)"', doc)
    if (not build or build[1] != build_tag or (cache and cache[1] != cache_key)
            or parse_experiments(exp[1] if exp else ()) != experiments):
        raise ValueError("reused archive variant or metadata differs from its page")
    app_version = io_utils.read_stamp(Path(SRC) / "webcraft-version.json").get("version")
    app = re.search(r'<meta\s+name="webcraft-version"\s+content="([^"]*)"', doc)
    if app_version and (not app or app[1] != app_version):
        raise ValueError("reused archive Webcraft version differs from the staged site")
    wasm_path = os.path.join(SRC, "wasm-gc", "classes263.wasm")
    if os.path.isfile(wasm_path):
        wasm, _ = strip_custom_sections(read(wasm_path))
        if meta.get("profile") != "fast":
            wasm, _ = sort_declarative_elem(wasm)
        if sha256(wasm) != digest:
            raise ValueError("reused archive engine differs from staged classes263.wasm")
    return streams


def _unpack_wasm_stream(packed, ppmd_decode):
    """Return the engine bytes and format tag from the single entry in p-wasm."""
    (name, data), = unpack_container(packed).items()
    if name == "wasm":
        return data, name
    if name == "wsc05":
        return wsc05.unpack_wsc05(data, ppmd_decode=ppmd_decode), name
    if name == "wsc04":
        return wsc04.unpack_wsc04(data, ppmd_decode=ppmd_decode), name
    if name == "wsc03":
        return wsc03.unpack_wsc03(data), name
    if name == "wsc01":
        return unpack_wasm_c01(data), data[:5].decode("ascii").lower()
    raise ValueError("unknown p-wasm entry: " + name)


def load_archive_from_bundle(path, verify_archive=False, zig=None):
    """Reuse packed streams only after checking the embedded manifest against the page and site."""
    started = time.time()
    _check_index_html()
    doc = _read_bundle_text(path)
    if 'id="p-engine"' in doc:
        raise ValueError("rebuild the archive for a bundle containing a mod engine")
    loader_wasm, loader_b64, boot_loader_js = _extract_loader_from_doc(doc, path)

    wasm_body, wasm_enc = _extract_script_payload_with_enc(doc, "p-wasm")
    rest_body, rest_enc = _extract_script_payload_with_enc(doc, "p-rest")
    if wasm_body is not None and rest_body is not None:
        wasm_packed = _decode_payload_text(wasm_body, wasm_enc)
        rest_packed = _decode_payload_text(rest_body, rest_enc)
        w_raw, _ = _check_container_header(wasm_packed, "p-wasm in " + path)
        r_raw, _ = _check_container_header(rest_packed, "p-rest in " + path)
        ppmd_body, ppmd_enc = _extract_script_payload_with_enc(doc, "p-ppmd")
        ppmd_packed = _decode_payload_text(ppmd_body, ppmd_enc) if ppmd_body is not None else None
        meta_bytes = unpack_container(rest_packed).get("meta")
        if ppmd_packed is not None and (verify_archive or meta_bytes is None):
            ppmd_entries = unpack_ppmd7_pack(ppmd_packed, zig=zig)
            if meta_bytes is None:
                meta_bytes = ppmd_entries.get("meta")
        print("[reuse] loaded 2-stream archive from %s (loader %d B, wasm %.1f MB + rest %.1f MB -> %.1f MB raw) in %.2fs" % (
            _display_path(path), len(loader_wasm), len(wasm_packed) / 1e6, len(rest_packed) / 1e6,
            (w_raw + r_raw) / 1e6, time.time() - started), flush=True)
        out = {"wasm_packed": wasm_packed, "rest_packed": rest_packed, "loader": loader_b64}
        if wasm_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
            out["wasm_" + wasm_enc] = wasm_body
        if rest_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
            out["rest_" + rest_enc] = rest_body
        if ppmd_packed is not None:
            out["ppmd_packed"] = ppmd_packed
            if ppmd_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
                out["ppmd_" + ppmd_enc] = ppmd_body
        jvm_body, jvm_enc = _extract_script_payload_with_enc(doc, "p-jvm")
        if jvm_body is not None:
            out["jvm_packed"] = _decode_payload_text(jvm_body, jvm_enc)
            if set(unpack_container(out["jvm_packed"])) != {"js_translator", "js_bridge"}:
                raise ValueError("invalid JVM script payload")
        limg_body, limg_enc = _extract_script_payload_with_enc(doc, "p-limg")
        if limg_body is not None:
            out["limg_packed"] = _decode_payload_text(limg_body, limg_enc)
            if limg_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
                out["limg_" + limg_enc] = limg_body
        sfx_body, sfx_enc = _extract_script_payload_with_enc(doc, "p-sfx")
        if sfx_body is not None:
            out["sfx_packed"] = _decode_payload_text(sfx_body, sfx_enc)
            if sfx_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
                out["sfx_" + sfx_enc] = sfx_body
        lang_body, lang_enc = _extract_script_payload_with_enc(doc, "p-lang")
        if lang_body is not None:
            out["langs_packed"] = _decode_payload_text(lang_body, lang_enc)
            if lang_enc in ("b64", "uutf4", "uutf", "b122", "xutf", "xutf2", "xutf3"):
                out["langs_" + lang_enc] = lang_body
        _reuse_metadata(doc, meta_bytes, out)
        meta = out["meta"]
        if verify_archive:
            wasm, _ = _unpack_wasm_stream(wasm_packed, partial(ppmd7_decode, zig=zig))
            if sha256(wasm) != meta["wasmSha256"]:
                raise ValueError("reused archive p-wasm SHA-256 differs from metadata")
        if bool(meta.get("hasLangs")) != bool(out.get("langs_packed")):
            raise ValueError("reused archive language stream differs from metadata")
        has_sfx = bool(out.get("sfx_packed"))
        if has_sfx != bool(meta.get("sfxMode") or meta.get("ogvp")) or (has_sfx and meta["sounds"] == "none"):
            raise ValueError("reused archive sound stream differs from metadata")
        if "__minecraftUnpackWsc05" in doc or "__minecraftUnpackWsc05" in boot_loader_js or meta.get("wsc") == "v5":
            out["wasm_format"] = "wsc05"
        elif "__minecraftUnpackWsc04" in doc or "__minecraftUnpackWsc04" in boot_loader_js or meta.get("wsc") == "v4":
            out["wasm_format"] = "wsc04"
        elif "__minecraftUnpackWsc03" in doc or "__minecraftUnpackWsc03" in boot_loader_js or meta.get("wsc") == "v3":
            out["wasm_format"] = "wsc03"
        return out

    # Legacy single-stream bundle reuse
    xz_body, xz_enc = _extract_script_payload_with_enc(doc, "p-xz")
    if xz_body is None:
        raise ValueError("neither p-wasm/p-rest nor p-xz found in %s" % path)
    packed_bytes = _decode_payload_text(xz_body, xz_enc)
    raw_size, _ = _check_container_header(packed_bytes, "p-xz in " + path)
    out = _reuse_metadata(doc, unpack_container(packed_bytes).get("meta"),
                          {"xz": xz_body, "xz_enc": xz_enc, "loader": loader_b64})
    print("[reuse] loaded legacy archive from %s (loader %d B, container %.1f MB -> %.1f MB raw) in %.2fs" % (
        _display_path(path), len(loader_wasm), len(packed_bytes) / 1e6, raw_size / 1e6,
        time.time() - started), flush=True)
    return out

def _archive_timestamp():
    # For reproducible release builds keep the clock out of the rest
    # stream's digest and the corresponding browser cache key.
    epoch = os.environ.get("SOURCE_DATE_EPOCH")
    if epoch is not None:
        return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(int(epoch)))
    # Use the release date when staged. A fresh wall clock would invalidate
    # both rest streams even for changes confined to the JS or page scripts.
    version = Path(SRC) / "webcraft-version.json"
    if version.is_file():
        date = json.loads(text(version))["releaseDate"]
        time.strptime(date, "%Y-%m-%d")
        return date + "T00:00:00"
    return "1970-01-01T00:00:00"


def _maybe_minify_js_bytes(raw_bytes):
    # Uglify preserves newlines inside template strings. The staged JVM
    # translator still contains hundreds of them on an otherwise single
    # line. Avoid a second compressor pass on large dense scripts.
    if len(raw_bytes) >= 256 * 1024 and raw_bytes.count(b"\n") * 1024 < len(raw_bytes):
        return raw_bytes
    try:
        src = raw_bytes.decode("utf-8")
    except UnicodeDecodeError:
        return raw_bytes
    if "\n\t" in src or "\n  " in src or src.count("\n") > 25:
        out = _minify_inline_js(src).encode("utf-8")
        if len(out) < len(raw_bytes):
            return out
    return raw_bytes

def _build_wsc03_container(wsc03_flat, wsc03_parts, preset, extreme):
    mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(wsc03_flat)) + b"wsc03"
    specs = wsc03.wsc03_multiblock_specs(wsc03_parts)
    specs[0] = (mcxz_hdr + specs[0][0], specs[0][1], specs[0][2], specs[0][3])
    wsc_preset = 9 if (preset >= 8 and extreme) else preset
    xz_bytes = wsc03.build_multiblock_xz(specs, preset=wsc_preset, extreme=extreme, dict_mib=64, max_workers=6)
    raw_len = len(mcxz_hdr) + len(wsc03_flat)
    packed = b"MCXC001\x00" + struct.pack("<II", raw_len, len(xz_bytes)) + xz_bytes
    return packed, raw_len, len(xz_bytes)

def _build_wsc04_container(wsc04_flat, wsc04_parts, wsc04_pnames, preset, extreme):
    mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(wsc04_flat)) + b"wsc04"
    specs = wsc04.wsc04_multiblock_specs(wsc04_parts, ppmd_names=wsc04_pnames, prefix=mcxz_hdr)
    wsc_preset = 9 if (preset >= 8 and extreme) else preset
    xz_bytes = wsc04.build_multiblock_xz(specs, preset=wsc_preset, extreme=extreme, dict_mib=64, max_workers=6)
    raw_len = len(mcxz_hdr) + len(wsc04_flat)
    packed = b"MCXC001\x00" + struct.pack("<II", raw_len, len(xz_bytes)) + xz_bytes
    return packed, raw_len, len(xz_bytes)

def _build_wsc05_container(wsc05_flat, wsc05_parts, wsc05_pnames, preset, extreme):
    mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(wsc05_flat)) + b"wsc05"
    specs = wsc05.wsc05_multiblock_specs(wsc05_parts, ppmd_names=wsc05_pnames, prefix=mcxz_hdr)
    wsc_preset = 9 if (preset >= 8 and extreme) else preset
    xz_bytes = wsc05.build_multiblock_xz(specs, preset=wsc_preset, extreme=extreme, dict_mib=64, max_workers=6)
    raw_len = len(mcxz_hdr) + len(wsc05_flat)
    packed = b"MCXC001\x00" + struct.pack("<II", raw_len, len(xz_bytes)) + xz_bytes
    return packed, raw_len, len(xz_bytes)

def _build_boot_main_js():
    return BOOT_MAIN.replace("/* __OFFLINE_LANG_D01__ */", offline_lang.LANG_D01_JS_DECODER)

def _extract_en_us_bytes(raw_assets, spans_map):
    span = spans_map.get("assets/minecraft/lang/en_us.json")
    if not span:
        return None
    off, length = span
    return raw_assets[off:off + length]

def _pack_langs_cached(lang_blobs, en_us_bytes, shared_cache, profile, xz_preset, deflate_level):
    if not lang_blobs:
        return b"", ""
    comp = "xz" if profile == "extreme" else "deflate-raw"
    preset = min(int(xz_preset), 6) if comp == "xz" else max(1, min(9, int(deflate_level)))
    entry = artifacts.Entry(OFFLINE_CACHE, "lang", [
        artifacts.sources(__file__, offline_lang.__file__, _lzma.__file__), comp, preset,
        artifacts.contents(sorted(lang_blobs.items())), sha256(en_us_bytes) if en_us_bytes is not None else None,
    ])
    if shared_cache is not None and entry.key in shared_cache:
        return shared_cache[entry.key]

    def pack():
        return offline_lang.pack_langs_container(
            lang_blobs, en_us_bytes, compression=comp, preset=preset, extreme=False,
            deflate_level=preset)

    def verify(fields):
        decoded = offline_lang.unpack_langs_d01(offline_lang.unpack_langs_container(fields["data"]))
        if set(decoded) != set(lang_blobs):
            raise ValueError("LNGD01 language set mismatch after round-trip")
        for code, blob in lang_blobs.items():
            if decoded[code] != json.loads(blob.decode("utf-8")):
                raise ValueError("LNGD01 round-trip mismatch for language: " + code)

    result = (entry.blob(pack, validate=verify, report=True), comp)
    if shared_cache is not None:
        shared_cache[entry.key] = result
    return result


def _pack_wasm(wasm, preset, extreme, zig, cache_dir, source_sha=None):
    """Cache the final checked container, including the expensive WSC transform."""
    scripts = Path(__file__).parent
    codec = minecraft_xz._get_ppmd7_native_codec(zig)
    digest = sha256(wasm)
    entry = artifacts.Entry(cache_dir, "wasm", [
        source_sha or digest, digest, preset, extreme, 64, 128, wsc05.PPMD7_DEFAULT_SPEC, wsc04.PPMD7_DEFAULT_SPEC,
        artifacts.sources(__file__, wsc05.__file__, wsc04.__file__, wsc03.__file__, minecraft_xz.__file__,
                          scripts / "wsc_native.py", scripts.parent / "tools/wsc-native/scan.rs",
                          scripts.parent / "tools/wsc-native/bpe.rs",
                          scripts / "ppmd7.c", scripts / "optimize_engine.py",
                          scripts.parent / "port263/split_huge_wasm.py", codec, _lzma.__file__),
    ])
    enc = lambda d, o, m: ppmd7_encode(d, order=o, mem_mb=m, zig=zig)
    dec = partial(ppmd7_decode, zig=zig)

    def pack():
        start = time.perf_counter()
        for name, transform, builder in (("wsc05", wsc05.pack_wsc05_parts, _build_wsc05_container),
                                         ("wsc04", wsc04.pack_wsc04_parts, _build_wsc04_container)):
            flat, parts, names = transform(wasm, ppmd_encode=enc, ppmd_decode=dec)
            if flat is not None:
                print("[%s + PPMd7] %.3fs" % (name, time.perf_counter() - start), flush=True)
                start = time.perf_counter()
                packed = builder(flat, parts, names, preset, extreme)[0]
                print("[%s XZ] %.3fs" % (name, time.perf_counter() - start), flush=True)
                return packed
        flat, parts = wsc03.pack_wsc03_parts(wasm)
        if flat is not None:
            return _build_wsc03_container(flat, parts, preset, extreme)[0]
        legacy = pack_wasm_c01(wasm)
        valid = legacy is not None and unpack_wasm_c01(legacy) == wasm
        return xz_container({"wsc01": legacy} if valid else {"wasm": wasm}, preset, extreme, 128)[0]

    def produce():
        packed = pack()
        got, tag = _unpack_wasm_stream(packed, dec)
        if got != wasm:
            raise ValueError("wasm archive round trip failed")
        # Bind the verified packed bytes to the exact decoded module. A hit
        # must match both hashes, including the recipe and decoder sources.
        return {"packed": packed, "format": tag, "decoded": sha256(got)}

    fields = entry.get(produce, report=True)
    if fields["decoded"] != digest:
        raise ValueError("cached wasm digest mismatch")
    return fields["packed"], fields["format"]


def _pack_aux_wasm(raw, kind):
    """Small embedded modules use the main engine's decoder without PPMd."""
    if kind not in ("wsc05", "wsc04", "wsc03"):
        return None
    entry = artifacts.Entry(OFFLINE_CACHE, "aux-wasm", [
        sha256(raw), kind, artifacts.sources(__file__, wsc05.__file__, wsc04.__file__, wsc03.__file__),
    ])

    def pack():
        encode, decode = {
            "wsc05": (wsc05.pack_wsc05, wsc05.unpack_wsc05),
            "wsc04": (wsc04.pack_wsc04, wsc04.unpack_wsc04),
            "wsc03": (wsc03.pack_wsc03, wsc03.unpack_wsc03),
        }[kind]
        packed = encode(raw)
        if packed is not None and decode(packed) != raw:
            raise ValueError(kind + " auxiliary module round trip failed")
        return {"data": packed}

    return entry.get(pack)["data"]


def _pack_xz(name, entries, preset, extreme, prefer_7z=False):
    entry = artifacts.Entry(OFFLINE_CACHE, name, [
        artifacts.sources(__file__, minecraft_xz.__file__, _lzma.__file__),
        artifacts.contents(entries.items()), preset, extreme, 128, prefer_7z,
        artifacts.seven_zip(minecraft_xz._find_7z_for_xz()) if prefer_7z else None,
    ])

    def verify(fields):
        if unpack_container(fields["data"]) != entries:
            raise ValueError(name + " archive round trip failed")

    return entry.blob(lambda: xz_container(entries, preset, extreme, 128, "xz", prefer_7z)[0],
                      validate=verify, report=True)


def _offline_asset_decoder():
    """Expose the existing synchronous UHEX reconstruction after its async inputs are ready.

    A synchronous resource read can race the worker. Share its exact decoder instead
    of duplicating the glyph/ZIP implementation or relying on shared memory.
    """
    source = ap.get_js_decoder_source(minify=False)
    start = "function unpackUhex03(buf, uhexEx, xzDecodeFn) {"
    body = "return Promise.all([exP, metaP]).then(function (pair) {"
    end = "    return res;\n  });\n}\nfunction unpackMeta02"
    if any(source.count(needle) != 1 for needle in (start, body, end)):
        raise ValueError("UHEX03 decoder changed, check the offline on-demand path")
    source = source.replace(start, "function unpackUhex03(buf, uhexEx, xzDecodeFn, defer) {")
    source = source.replace(body, body + "\n    function reconstruct() {")
    source = source.replace(end, "    return res;\n    }\n    return defer ? reconstruct : reconstruct();\n"
                                 "  });\n}\nfunction unpackMeta02")
    return _minify_inline_js(source)


def _native_archive(entries, level):
    packed = xz_container(entries, compression="deflate-raw", compress_level=level)[0]
    if unpack_container(packed) != entries:
        raise ValueError("native DEFLATE archive round trip failed")
    return packed


def _split_jvm_scripts(entries, level):
    # Keep legacy/partial archives readable. Only the complete pair is usable on its own.
    keys = ("js_translator", "js_bridge")
    if not all(entries.get(k) for k in keys):
        return b""
    scripts = {k: entries.pop(k) for k in keys}
    entry = artifacts.Entry(OFFLINE_CACHE, "jvm-deflate", [
        "MCDC001-v1", level, artifacts.contents(scripts.items()),
    ])
    return entry.blob(lambda: _native_archive(scripts, level))


def _native_wasm(wasm, level):
    return _native_archive({"wasm": wasm}, level), "deflate"


def _extreme_assets(compact_textures, english_only, xz_preset, xz_extreme, zig, native_level=None):
    raw_assets = gzip.decompress(read(os.path.join(SRC, "assets.bin.gz")))
    raw_index = gzip.decompress(read(os.path.join(SRC, "assets_index.json.gz")))
    spans_map = _decode_index_spans(json.loads(raw_index.decode("utf-8")))
    extra_chunks = []
    cursor = len(raw_assets)
    unifont_blobs = {}
    lazy_path = os.path.join(SRC, "lazy_assets.json")
    if os.path.isfile(lazy_path):
        lazy_map = json.loads(text(lazy_path))
        if lazy_map:
            for asset_path, sha in sorted(lazy_map.items()):
                if english_only and asset_path in UNIFONT_PATHS:
                    continue
                if asset_path in spans_map:
                    continue
                obj_path = os.path.join(SRC, "objects", sha[:2], sha)
                if not os.path.isfile(obj_path):
                    obj_path = os.path.join(MC_OBJECTS, sha[:2], sha)
                if not os.path.isfile(obj_path):
                    raise FileNotFoundError("lazy asset %s (%s) missing from %s" % (asset_path, sha, SRC))
                blob = read(obj_path)
                if hashlib.sha1(blob).hexdigest() != sha:
                    raise ValueError("lazy asset %s does not match its hash" % obj_path)
                if asset_path in UNIFONT_PATHS:
                    unifont_blobs[asset_path] = blob
                    continue
                spans_map[asset_path] = (cursor, len(blob))
                extra_chunks.append(blob)
                cursor += len(blob)
    for up in UNIFONT_PATHS:
        if up in spans_map and not english_only and up not in unifont_blobs:
            o0, l0 = spans_map[up]
            unifont_blobs[up] = raw_assets[o0:o0 + l0]
    if english_only and "assets/minecraft/font/include/unifont.json" in spans_map:
        stub = b'{"providers":[{"type":"space","advances":{" ":4}}]}'
        spans_map["assets/minecraft/font/include/unifont.json"] = (cursor, len(stub))
        extra_chunks.append(stub)
        cursor += len(stub)
    if extra_chunks:
        raw_assets = raw_assets + b"".join(extra_chunks)
        raw_index = json.dumps(
            {k: [off, length] for k, (off, length) in sorted(spans_map.items())},
            separators=(",", ":")
        ).encode("utf-8")

    s_raw_bin = s_raw_idx = None
    struct_bin_path = os.path.join(SRC, "structures.bin.gz")
    struct_idx_path = os.path.join(SRC, "structures_index.json.gz")
    if os.path.isfile(struct_bin_path) and os.path.isfile(struct_idx_path):
        s_raw_bin = gzip.decompress(read(struct_bin_path))
        s_raw_idx = gzip.decompress(read(struct_idx_path))

    # Hash the resolved lazy objects too. The index alone cannot prove that
    # the staged assets, fonts or optional structure files still match.
    import PIL
    codec = [artifacts.sources(__file__, ap.__file__, ap.LIMG04_C_PATH, ap.LIMG06_C_PATH,
                               ap.UHEX03_C_PATH, _lzma.__file__),
             artifacts.executable(ap._find_zig(zig)), artifacts.executable(ap._limg06_clang()),
             artifacts.executable(shutil.which("clang")), ap.np.__version__, PIL.__version__]
    entry = artifacts.Entry(OFFLINE_CACHE, "assets-limg", [
        codec, compact_textures, english_only, xz_preset, xz_extreme, 256, native_level,
        sha256(raw_assets), sha256(raw_index), artifacts.contents(sorted(unifont_blobs.items())),
        [sha256(s_raw_bin), sha256(s_raw_idx)] if s_raw_bin is not None else None,
    ])

    def pack():
        exclude_paths = set()
        if english_only:
            exclude_paths.update(UNIFONT_PATHS)
        uhex03_buf = b""
        uhex_wasm = b""
        if unifont_blobs and not english_only:
            if native_level:
                uhex03_buf = _native_archive(unifont_blobs, native_level)
            else:
                uhex03_buf = ap.pack_unifont_uhex03(
                    unifont_blobs, meta_comp="xz", preset=xz_preset, extreme=xz_extreme, zig=zig
                )
                uhex_wasm = ap.get_uhex03_decoder_wasm(zig=zig)
            exclude_paths.update(unifont_blobs.keys())

        pano_blobs = {}
        for pp in PANO_PATHS:
            if pp in spans_map:
                o0, l0 = spans_map[pp]
                pano_blobs[pp] = raw_assets[o0:o0 + l0]
        has_wgsl = "assets/minecraft/shaders/wgsl/manifest.json" in spans_map and \
            "assets/minecraft/shaders/wgsl/manifest.json" not in exclude_paths

        struct_snbt = b""
        struct_ok = 0
        struct_fb = 0
        raw_struct_len = 0
        if s_raw_bin is not None:
            struct_snbt, struct_ok, struct_fb = ap.pack_structures_snbt03(s_raw_bin, s_raw_idx)
            raw_struct_len = len(s_raw_bin)
        raw_assets_len = len(raw_assets) + sum(len(v) for v in unifont_blobs.values()) + raw_struct_len
        en_us_bytes = _extract_en_us_bytes(raw_assets, spans_map)

        if not compact_textures:
            pano_limg = b""
            if len(pano_blobs) == 6:
                pano_limg = (_native_archive(pano_blobs, native_level) if native_level else
                             ap.pack_panorama_limg06(pano_blobs, zig=zig))
            if pano_limg:
                exclude_paths.update(PANO_PATHS)
            av2 = ap.pack_assets_v2(
                raw_assets, raw_index, exclude_paths=exclude_paths,
                limg_min_gain=256, use_limg06=True, strip_glsl=True, zig=zig
            )
            limg_wasm = ap.get_limg04_decoder_wasm(zig=zig)
            limg6_wasm = ap.get_limg06_decoder_wasm(zig=zig)
            png_limg = av2["assets_png_limg"]
            limg_packed = (
                b"LMGS02\x00\x00"
                + struct.pack("<IIII", len(pano_limg), len(png_limg), len(uhex03_buf), 0)
                + pano_limg + png_limg + uhex03_buf
            ) if (pano_limg or png_limg or uhex03_buf) else b""
            assets_sha = sha256(av2["index_bin"] + av2["assets_pngp02"] + png_limg + av2["assets_lang01"] + av2["assets_nonpng"])
            a_cache = {
                "mode": "v2",
                "font_paths": sorted(unifont_blobs) if uhex03_buf else [],
                "index_bin": av2["index_bin"],
                "assets_pngp02": av2["assets_pngp02"],
                "assets_lang01": av2["assets_lang01"],
                "assets_nonpng": av2["assets_nonpng"],
                "limg_wasm": limg_wasm,
                "limg6_wasm": limg6_wasm,
                "uhex_wasm": uhex_wasm,
                "limg_packed": limg_packed,
                "struct_snbt": struct_snbt,
                "assets_sha": assets_sha,
                "has_wgsl": has_wgsl,
                "raw_assets_len": raw_assets_len,
                "en_us_bytes": en_us_bytes,
            }
            st = av2["stats"]
            print("[assets] OPT V2 lossless (%s): raw %.1f MB -> pngp02 %.2f MB + nonpng %.2f MB + snbt03 %.2f MB [%d ok/%d fb] + aidx02 %.2f MB | p-limg %.2f MB (panorama %.2f + png_limg %.2f [%d L4/%d L6] + fonts %.2f)" % (
                "native extras" if native_level else "LIMG06+UHEX03", raw_assets_len / 1e6, len(av2["assets_pngp02"]) / 1e6, len(av2["assets_nonpng"]) / 1e6,
                len(struct_snbt) / 1e6, struct_ok, struct_fb, len(av2["index_bin"]) / 1e6,
                len(limg_packed) / 1e6, len(pano_limg) / 1e6, len(png_limg) / 1e6,
                st.get("png_limg04", st["png_limg"]), st.get("png_limg06", 0),
                len(uhex03_buf) / 1e6), flush=True)
        else:
            pano_webp = pack_panorama_webp(pano_blobs, compact=True) if len(pano_blobs) == 6 else b""
            if pano_webp:
                exclude_paths.update(PANO_PATHS)
            assets, index, opt_counts = optimize_assets_bundle(
                raw_assets, raw_index, compact_textures=True, exclude_paths=exclude_paths
            )
            index_bin = pack_assets_index_bin(index)
            limg_packed = (
                b"LMGS02\x00\x00" + struct.pack("<IIII", 0, 0, len(uhex03_buf), 0) + uhex03_buf
            ) if uhex03_buf else b""
            a_cache = {
                "mode": "v1",
                "assets": assets,
                "index_bin": index_bin,
                "pano_webp": pano_webp,
                "uhex_wasm": uhex_wasm,
                "limg_packed": limg_packed,
                "struct_snbt": struct_snbt,
                "assets_sha": sha256(assets),
                "has_wgsl": has_wgsl,
                "raw_assets_len": raw_assets_len,
                "en_us_bytes": en_us_bytes,
            }
            print("[assets] OPT compact-textures: assets %.1f MB -> %.1f MB (+ snbt03 %.2f MB [%d ok/%d fb], pano_webp %.2f MB, uhex03 %.2f MB, compact_png=%d)" % (
                raw_assets_len / 1e6, len(assets) / 1e6, len(struct_snbt) / 1e6, struct_ok, struct_fb,
                len(pano_webp) / 1e6, len(uhex03_buf) / 1e6, opt_counts["compact_png"]), flush=True)
        return a_cache

    return entry.get(pack, report=True)


def _packed_net_js(relays_file, auto_relays, shared_cache):
    key = ("js_net", relays_file, auto_relays)
    if shared_cache is not None and key in shared_cache:
        return shared_cache[key]
    source = _resolve_net_js(relays_file=relays_file, auto_relays=auto_relays)
    data = _maybe_minify_js_bytes(source.encode("utf-8"))
    if shared_cache is not None:
        shared_cache[key] = data
    return data


def _packed_sounds_json(sounds_mode):
    raw = read(os.path.join(SRC, "sounds.json"))
    if sounds_mode != "none":
        return _opt_json(raw)[0].decode("utf-8")
    try:
        events = json.loads(raw)
    except ValueError:
        return "{}"
    if not isinstance(events, dict):
        return "{}"
    subtitles = {key: {"sounds": [], "subtitle": event["subtitle"]}
                 for key, event in events.items() if isinstance(event, dict) and event.get("subtitle")}
    return json.dumps(subtitles, sort_keys=True, separators=(",", ":"))


def build_archive(sounds_mode, xz_preset, xz_extreme, zig, shaderpacks_dir=None, prebuilt_decoder=None,
                  use_ogvp=True, shared_cache=None, experiments=(), staged_audio_tag=None,
                  relays_file=None, auto_relays=True, profile="extreme", deflate_level=6, need_loader_wasm=False,
                  finish_pool=None):
    started = time.time()
    fast_profile = (profile == "fast")
    exp_set = set(experiments or ())
    compact_textures = "compact-textures" in exp_set
    english_only = "english-only" in exp_set
    wasm_dir = os.path.join(SRC, "wasm-gc")
    wasm_raw = read(os.path.join(wasm_dir, "classes263.wasm"))
    runtime_raw = read(os.path.join(wasm_dir, "classes263.wasm-runtime.js"))
    if wasm_raw[:4] != b"\x00asm":
        raise ValueError("classes263.wasm has no WebAssembly header (is a link running?)")
    if b"callInFiber" not in runtime_raw:
        raise ValueError("classes263.wasm-runtime.js is unpatched (patchWasmGCRuntime did not run)")
    _check_index_html()

    if fast_profile:
        if shared_cache is not None and "wasm_fast" in shared_cache:
            wasm = shared_cache["wasm_fast"]
        else:
            wasm, _ = strip_custom_sections(wasm_raw)
            if shared_cache is not None:
                shared_cache["wasm_fast"] = wasm
        runtime = _maybe_minify_js_bytes(runtime_raw)
        if b"callInFiber" not in runtime:
            runtime = runtime_raw
        if shared_cache is not None and "assets_fast" in shared_cache:
            a_fast = shared_cache["assets_fast"]
        else:
            raw_assets = gzip.decompress(read(os.path.join(SRC, "assets.bin.gz")))
            raw_index = gzip.decompress(read(os.path.join(SRC, "assets_index.json.gz")))
            spans_map = _decode_index_spans(json.loads(raw_index.decode("utf-8")))
            extra_chunks = []
            cursor = len(raw_assets)
            lazy_path = os.path.join(SRC, "lazy_assets.json")
            if os.path.isfile(lazy_path):
                lazy_map = json.loads(text(lazy_path))
                if lazy_map:
                    for asset_path, sha in sorted(lazy_map.items()):
                        if english_only and asset_path in UNIFONT_PATHS:
                            continue
                        if asset_path in spans_map:
                            continue
                        obj_path = os.path.join(SRC, "objects", sha[:2], sha)
                        if not os.path.isfile(obj_path):
                            obj_path = os.path.join(MC_OBJECTS, sha[:2], sha)
                        if not os.path.isfile(obj_path):
                            raise FileNotFoundError("lazy asset %s (%s) missing from %s" % (asset_path, sha, SRC))
                        blob = read(obj_path)
                        if hashlib.sha1(blob).hexdigest() != sha:
                            raise ValueError("lazy asset %s does not match its hash" % obj_path)
                        spans_map[asset_path] = (cursor, len(blob))
                        extra_chunks.append(blob)
                        cursor += len(blob)
            if english_only and "assets/minecraft/font/include/unifont.json" in spans_map:
                stub = b'{"providers":[{"type":"space","advances":{" ":4}}]}'
                spans_map["assets/minecraft/font/include/unifont.json"] = (cursor, len(stub))
                extra_chunks.append(stub)
                cursor += len(stub)
            if extra_chunks:
                raw_assets = raw_assets + b"".join(extra_chunks)
                raw_index = json.dumps(
                    {k: [off, length] for k, (off, length) in sorted(spans_map.items())},
                    separators=(",", ":")
                ).encode("utf-8")
            elif english_only:
                kept = {k: [off, length] for k, (off, length) in sorted(spans_map.items()) if k not in UNIFONT_PATHS}
                raw_index = json.dumps(kept, separators=(",", ":")).encode("utf-8")
            en_us_bytes = _extract_en_us_bytes(raw_assets, spans_map)
            if compact_textures:
                raw_assets, raw_index_obj, _ = optimize_assets_bundle(
                    raw_assets, raw_index, compact_textures=True,
                    exclude_paths=(set(UNIFONT_PATHS) if english_only else set()),
                )
                raw_index = raw_index_obj if isinstance(raw_index_obj, bytes) else json.dumps(
                    raw_index_obj, separators=(",", ":")
                ).encode("utf-8")
            has_wgsl = "assets/minecraft/shaders/wgsl/manifest.json" in spans_map
            struct_bin = b""
            struct_idx = b""
            struct_bin_path = os.path.join(SRC, "structures.bin.gz")
            struct_idx_path = os.path.join(SRC, "structures_index.json.gz")
            if os.path.isfile(struct_bin_path) and os.path.isfile(struct_idx_path):
                struct_bin = gzip.decompress(read(struct_bin_path))
                struct_idx = gzip.decompress(read(struct_idx_path))
            a_fast = {
                "assets": raw_assets,
                "index": raw_index,
                "assets_sha": sha256(raw_assets),
                "has_wgsl": has_wgsl,
                "struct_bin": struct_bin,
                "struct_idx": struct_idx,
                "en_us_bytes": en_us_bytes,
            }
            if shared_cache is not None:
                shared_cache["assets_fast"] = a_fast

        op = object_pack(
            sounds_mode, use_ogvp=False, zig=zig, experiments=experiments,
            staged_audio_tag=staged_audio_tag, fast_raw_sfx=True, use_cache=bool(OFFLINE_CACHE),
        )
        objects = op["objects"]
        sha_map = op["sha_map"]
        sounds = op["sounds"]
        languages = op["languages"]
        lang_blobs = op["lang_blobs"]
        langs_packed, lang_format = _pack_langs_cached(
            lang_blobs, a_fast.get("en_us_bytes"), shared_cache, "fast", xz_preset, deflate_level
        )
        sfx_idx = op["sfx_idx"]
        sfx_concat = op["sfx_concat"]
        sfx_shas = op["sfx_shas"]
        sfx_profile = op["sfx_profile"]

        version_raw = text(os.path.join(SRC, "version.json"))
        version = json.loads(version_raw)["id"]
        packed_sounds_json = _packed_sounds_json(sounds_mode)
        opt_version_bytes, _ = _opt_json(version_raw.encode("utf-8"))
        files = {
            "lang_index.json": json.dumps(languages, separators=(",", ":")),
            "version.json": opt_version_bytes.decode("utf-8"),
            "sounds.json": packed_sounds_json,
        }
        meta = {
            "version": version, "profile": "fast", "files": files, "objects": sha_map,
            "sounds": sounds_mode, "hasStructures": bool(a_fast["struct_bin"]),
            "hasWgsl": bool(a_fast["has_wgsl"]),
            "wasmSha256": sha256(wasm), "runtimeSha256": sha256(runtime),
            "assetsSha256": a_fast["assets_sha"],
            "built": _archive_timestamp(),
        }
        if experiments:
            meta["experiments"] = list(experiments)
        if langs_packed:
            meta["hasLangs"] = True
            meta["langFormat"] = lang_format
        if sfx_idx and sfx_concat:
            sha_to_idx = {s: i for i, s in enumerate(sfx_shas)}
            sounds_by_idx = {}
            sounds_extra = {}
            for sname, ssha in sorted(sounds.items()):
                idx_val = sha_to_idx.get(ssha)
                if idx_val is not None:
                    sounds_by_idx[sname] = idx_val
                else:
                    sounds_extra[sname] = ssha
            meta["sfxMode"] = "raw-blobs"
            meta["sfxCodec"] = sfx_profile or "ogg-vorbis"
            meta["sfxSha256"] = sha256(sfx_concat)
            meta["soundsBySfxIdx"] = sounds_by_idx
            if sounds_extra:
                meta["soundsExtra"] = sounds_extra
        else:
            files["sounds_index.json"] = json.dumps(sounds, separators=(",", ":"))

        packs, pack_spans = shader_pack_bundle(shaderpacks_dir)
        if pack_spans:
            meta["shaderpacks"] = pack_spans

        rest_entries = {
            "meta": json.dumps(meta, separators=(",", ":")).encode("utf-8"),
            "runtime": runtime,
            "index": a_fast["index"],
            "assets": a_fast["assets"],
            "objects": objects,
        }
        if a_fast["struct_bin"] and a_fast["struct_idx"]:
            rest_entries["structures"] = a_fast["struct_bin"]
            rest_entries["structures_index"] = a_fast["struct_idx"]
        for entry_key, filename in PACKED_SCRIPTS:
            if entry_key == "js_net":
                rest_entries[entry_key] = _packed_net_js(relays_file, auto_relays, shared_cache)
                continue
            script_path = os.path.join(SRC, filename)
            if os.path.isfile(script_path):
                if entry_key == "js_mesh":
                    mesh_src = text(script_path)
                    if "__minecraftWebMeshWorkerUrl" not in mesh_src:
                        mesh_src, mesh_subs = MESH_WORKER_RE.subn(
                            'new Worker(window.__minecraftWebMeshWorkerUrl || new URL("minecraft-web-mesh-worker.js", location.href))',
                            mesh_src)
                        if mesh_subs != 1:
                            raise ValueError("minecraft-web-mesh.js no longer spawns its worker the expected way")
                    rest_entries[entry_key] = _maybe_minify_js_bytes(mesh_src.encode("utf-8"))
                else:
                    # Keep hoisted inline WASMs intact (zero WSC05/btoa boot round-trip in fast mode)
                    rest_entries[entry_key] = _maybe_minify_js_bytes(read(script_path))
        if shared_cache is not None and "js_boot_main" in shared_cache:
            rest_entries["js_boot_main"] = shared_cache["js_boot_main"]
        else:
            boot_main_bytes = _minify_inline_js(_build_boot_main_js()).encode("utf-8")
            rest_entries["js_boot_main"] = boot_main_bytes
            if shared_cache is not None:
                shared_cache["js_boot_main"] = boot_main_bytes
        wgsl_wasm_path = os.path.join(wasm_dir, "minecraft_web_wgsl.wasm")
        if os.path.isfile(wgsl_wasm_path):
            rest_entries["wgsl_wasm"] = read(wgsl_wasm_path)
        shader_warm_path = os.path.join(SRC, "shader-warm.json")
        if os.path.isfile(shader_warm_path):
            sw_bytes, _ = _opt_json(read(shader_warm_path))
            rest_entries["shader_warm"] = sw_bytes
        if sfx_idx:
            rest_entries["sfx_idx"] = sfx_idx
        if pack_spans:
            rest_entries["shaderpacks"] = packs
        mc_pack = mc_class_pack_bytes()
        if mc_pack:
            rest_entries["mc_classes"] = mc_pack

        loader_wasm = b""
        if need_loader_wasm:
            if shared_cache is not None and "loader_wasm" in shared_cache:
                loader_wasm = shared_cache["loader_wasm"]
            else:
                loader_wasm = (load_prebuilt_decoder(prebuilt_decoder) if prebuilt_decoder
                               else build_xz_decoder.cached(zig, STAGE_CACHE if OFFLINE_CACHE else None))
                if shared_cache is not None:
                    shared_cache["loader_wasm"] = loader_wasm

        wasm_cached = shared_cache.get("wasm_fast_dc") if shared_cache is not None else None
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            f_wasm = None if wasm_cached is not None else pool.submit(
                xz_container, {"wasm": wasm}, compression="deflate-raw", compress_level=deflate_level
            )
            f_rest = pool.submit(
                xz_container, rest_entries, compression="deflate-raw", compress_level=deflate_level
            )
            if wasm_cached is not None:
                wasm_packed, wasm_raw_b, wasm_packed_b = wasm_cached
            else:
                wasm_packed, wasm_raw_b, wasm_packed_b = f_wasm.result()
                if shared_cache is not None:
                    shared_cache["wasm_fast_dc"] = (wasm_packed, wasm_raw_b, wasm_packed_b)
            rest_packed, rest_raw_b, rest_packed_b = f_rest.result()

        if wasm_cached is None:
            if unpack_container(wasm_packed).get("wasm") != wasm:
                raise ValueError("fast wasm archive round trip failed")
        unpacked_rest = unpack_container(rest_packed)
        for rk, rv in rest_entries.items():
            if unpacked_rest.get(rk) != rv:
                raise ValueError("fast rest archive round trip failed: " + rk)

        sfx_summary = (" + raw-%s %.2f MB" % (meta["sfxCodec"], len(sfx_concat) / 1e6)) if sfx_concat else ""
        print("[%s] FAST profile (deflate-raw-%d): %.1f MB -> %.2f MB (wasm %.2f MB + rest %.2f MB%s) in %.1fs" % (
            sounds_mode, deflate_level,
            (wasm_raw_b + rest_raw_b + len(sfx_concat)) / 1e6,
            (wasm_packed_b + rest_packed_b + len(sfx_concat)) / 1e6,
            wasm_packed_b / 1e6, rest_packed_b / 1e6, sfx_summary, time.time() - started), flush=True)
        res = {
            "version": version,
            "profile": "fast",
            "meta": meta,
            "wasm_packed": wasm_packed,
            "rest_packed": rest_packed,
            "loader": base64.b64encode(loader_wasm).decode("ascii") if loader_wasm else "",
            "experiments": tuple(experiments),
        }
        if sfx_concat:
            res["sfx_packed"] = sfx_concat
        if langs_packed:
            res["langs_packed"] = langs_packed
        return res

    # The native OGVP passes, Wasm transform and asset codecs have independent
    # inputs. Only the first variant pays for the common work.
    wasm_sha = sha256(wasm_raw)
    wasm_clean, _ = strip_custom_sections(wasm_raw)
    wasm, _ = sort_declarative_elem(wasm_clean)
    def pack_objects():
        start = time.perf_counter()
        result = object_pack(sounds_mode, use_ogvp=use_ogvp, zig=zig,
                             experiments=experiments, staged_audio_tag=staged_audio_tag,
                             use_cache=bool(OFFLINE_CACHE))
        print("[%s objects including reads and hashing] %.3fs" % (sounds_mode, time.perf_counter() - start),
              flush=True)
        return result

    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        objects_job = pool.submit(pack_objects)
        # Shared only by the fixed arguments of a single CLI batch.
        native_level = deflate_level if profile == "fast-boot" else None
        common_key = ("extreme_inputs", native_level, wasm_sha, xz_preset, xz_extreme, tuple(experiments), zig, prebuilt_decoder)
        common = shared_cache.get(common_key) if shared_cache is not None and finish_pool else None
        if common is None:
            wasm_job = (pool.submit(_native_wasm, wasm, native_level) if native_level else
                        pool.submit(_pack_wasm, wasm, xz_preset, xz_extreme, zig, OFFLINE_CACHE, wasm_sha))
            assets_job = pool.submit(_extreme_assets, compact_textures, english_only,
                                     xz_preset, xz_extreme, zig, native_level if not compact_textures else None)
            loader_wasm = (load_prebuilt_decoder(prebuilt_decoder) if prebuilt_decoder
                           else build_xz_decoder.cached(zig, STAGE_CACHE if OFFLINE_CACHE else None))
            common = wasm_job.result(), assets_job.result(), loader_wasm
            if shared_cache is not None and finish_pool:
                shared_cache[common_key] = common
        (wasm_packed, wasm_format), a_cache, loader_wasm = common
        op = objects_job.result()
    runtime = _maybe_minify_js_bytes(runtime_raw)
    if b"callInFiber" not in runtime:
        runtime = runtime_raw
    struct_snbt = a_cache["struct_snbt"]
    limg_packed = a_cache["limg_packed"]
    objects = op["objects"]
    sha_map = op["sha_map"]
    sounds = op["sounds"]
    languages = op["languages"]
    lang_blobs = op["lang_blobs"]
    langs_packed, lang_format = _pack_langs_cached(
        lang_blobs, a_cache.get("en_us_bytes"), shared_cache, "extreme", xz_preset, deflate_level
    )
    ogvp_meta = op["ogvp_meta"]
    ogvp_audio = op["ogvp_audio"]
    ogvp_wasm = op["ogvp_wasm"]
    ogvp_shas = op["ogvp_shas"]
    sfx_idx = op["sfx_idx"]
    sfx_concat = op["sfx_concat"]
    sfx_shas = op["sfx_shas"]
    sfx_profile = op["sfx_profile"]

    version_raw = text(os.path.join(SRC, "version.json"))
    version = json.loads(version_raw)["id"]
    packed_sounds_json = _packed_sounds_json(sounds_mode)
    opt_version_bytes, _ = _opt_json(version_raw.encode("utf-8"))
    files = {
        "lang_index.json": json.dumps(languages, separators=(",", ":")),
        "version.json": opt_version_bytes.decode("utf-8"),
        "sounds.json": packed_sounds_json,
    }
    meta = {"version": version, "files": files, "objects": sha_map, "sounds": sounds_mode,
            "hasStructures": bool(struct_snbt), "hasWgsl": bool(a_cache["has_wgsl"]),
            "wasmSha256": sha256(wasm), "runtimeSha256": sha256(runtime), "assetsSha256": a_cache["assets_sha"],
            "built": _archive_timestamp()}
    if native_level:
        meta["profile"] = profile
    if a_cache.get("font_paths"):
        meta["fontPaths"] = a_cache["font_paths"]
    if wasm_format == "wsc05":
        meta["wsc"] = "v5"
    elif wasm_format == "wsc04":
        meta["wsc"] = "v4"
    elif wasm_format == "wsc03":
        meta["wsc"] = "v3"
    if experiments:
        meta["experiments"] = list(experiments)
    if langs_packed:
        meta["hasLangs"] = True
        meta["langFormat"] = lang_format

    if ogvp_meta and ogvp_audio:
        sha_to_idx = {s: i for i, s in enumerate(ogvp_shas)}
        sounds_by_idx = {}
        sounds_extra = {}
        for sname, ssha in sorted(sounds.items()):
            idx_val = sha_to_idx.get(ssha)
            if idx_val is not None:
                sounds_by_idx[sname] = idx_val
            else:
                sounds_extra[sname] = ssha
        meta["ogvp"] = "v7"
        meta["sfxSha256"] = sha256(ogvp_audio)
        meta["soundsByOgvpIdx"] = sounds_by_idx
        if sounds_extra:
            meta["soundsExtra"] = sounds_extra
    elif sfx_idx and sfx_concat:
        sha_to_idx = {s: i for i, s in enumerate(sfx_shas)}
        sounds_by_idx = {}
        sounds_extra = {}
        for sname, ssha in sorted(sounds.items()):
            idx_val = sha_to_idx.get(ssha)
            if idx_val is not None:
                sounds_by_idx[sname] = idx_val
            else:
                sounds_extra[sname] = ssha
        meta["sfxMode"] = "xz-blobs"
        meta["sfxCodec"] = sfx_profile
        meta["sfxSha256"] = sha256(sfx_concat)
        meta["soundsBySfxIdx"] = sounds_by_idx
        if sounds_extra:
            meta["soundsExtra"] = sounds_extra
    else:
        files["sounds_index.json"] = json.dumps(sounds, separators=(",", ":"))

    packs, pack_spans = shader_pack_bundle(shaderpacks_dir)
    if pack_spans:
        meta["shaderpacks"] = pack_spans

    meta_packed = ap.pack_meta_v2(meta)
    # Build grouped binary p-rest (XZ) + text/structured p-ppmd (PPMd7) for maximum lossless ratio.
    ppmd_items = []
    js_entries = {"runtime": runtime}
    if shared_cache is not None and "js_asset_pack" in shared_cache:
        js_entries["js_asset_pack"] = shared_cache["js_asset_pack"]
    else:
        ap_js_bytes = (_offline_asset_decoder() if a_cache.get("uhex_wasm") else
                       ap.get_js_decoder_source(minify=True)).encode("utf-8")
        js_entries["js_asset_pack"] = ap_js_bytes
        if shared_cache is not None:
            shared_cache["js_asset_pack"] = ap_js_bytes
    if ogvp_meta and ogvp_wasm:
        ogvp_v7_js_src = (
            '"use strict";(function(g){\n'
            + OGVP_V7_JS_DECODER
            + "\ng.ogvpV7Key=ogvpV7Key;g.extractOgvpV7Keys=extractOgvpV7Keys;g.createOgvpV7Decoder=createOgvpV7Decoder;})(window);"
        )
        js_entries["js_ogvp_v7"] = _minify_inline_js(ogvp_v7_js_src).encode("utf-8")
    hoisted_wasms = []
    for entry_key, filename in PACKED_SCRIPTS:
        if entry_key == "js_net":
            js_entries[entry_key] = _packed_net_js(relays_file, auto_relays, shared_cache)
            continue
        script_path = os.path.join(SRC, filename)
        if os.path.isfile(script_path):
            if entry_key == "js_mesh":
                mesh_src = text(script_path)
                if "__minecraftWebMeshWorkerUrl" not in mesh_src:
                    mesh_src, mesh_subs = MESH_WORKER_RE.subn(
                        'new Worker(window.__minecraftWebMeshWorkerUrl || new URL("minecraft-web-mesh-worker.js", location.href))',
                        mesh_src)
                    if mesh_subs != 1:
                        raise ValueError("minecraft-web-mesh.js no longer spawns its worker the expected way")
                js_entries[entry_key] = _maybe_minify_js_bytes(mesh_src.encode("utf-8"))
            else:
                js_bytes = _maybe_minify_js_bytes(read(script_path))
                if entry_key in ("js_simd_kernels", "js_mesh_worker"):
                    js_bytes, h_wasms = _hoist_base64_wasms(
                        entry_key, js_bytes,
                        use_wsc05=(wasm_format == "wsc05"),
                        use_wsc04=(wasm_format == "wsc04"),
                    )
                    hoisted_wasms.extend(h_wasms)
                js_entries[entry_key] = js_bytes
    if shared_cache is not None and "js_boot_main" in shared_cache:
        js_entries["js_boot_main"] = shared_cache["js_boot_main"]
    else:
        boot_main_bytes = _minify_inline_js(_build_boot_main_js()).encode("utf-8")
        js_entries["js_boot_main"] = boot_main_bytes
        if shared_cache is not None:
            shared_cache["js_boot_main"] = boot_main_bytes
    jvm_packed = _split_jvm_scripts(js_entries, deflate_level)
    js_all_raw = xz_archive(js_entries)

    rest_entries = {"meta": meta_packed}
    if a_cache["mode"] == "v2":
        rest_entries["assets_pngp02"] = a_cache["assets_pngp02"]
        av2_nonpng = a_cache["assets_nonpng"]
        jlen, olen = struct.unpack_from("<II", av2_nonpng, 0)
        json_nl_bytes = av2_nonpng[8:8 + jlen]
        assets_other_bytes = av2_nonpng[8 + jlen:8 + jlen + olen]
        rest_entries["assets_other"] = assets_other_bytes
        ppmd_items.append(("json_nl", json_nl_bytes, 32, 64))
        if a_cache["assets_lang01"]:
            ppmd_items.append(("assets_lang01", a_cache["assets_lang01"], 12, 8))
    else:
        rest_entries["assets"] = a_cache["assets"]
        if a_cache["pano_webp"]:
            rest_entries["pano_webp"] = a_cache["pano_webp"]
    if struct_snbt:
        rest_entries["structures_snbt"] = struct_snbt
    wgsl_wasm_path = os.path.join(wasm_dir, "minecraft_web_wgsl.wasm")
    if os.path.isfile(wgsl_wasm_path):
        wgsl_raw = read(wgsl_wasm_path)
        wgsl_packed = _pack_aux_wasm(wgsl_raw, wasm_format)
        if wgsl_packed is not None:
            rest_entries["wgsl_" + wasm_format] = wgsl_packed
        else:
            rest_entries["wgsl_wasm"] = wgsl_raw
    # Group small WASM decoders & hoisted inline WASMs consecutively for solid LZMA2 cross-module synergy
    for h_key, h_val in hoisted_wasms:
        rest_entries[h_key] = h_val
    if a_cache["mode"] == "v2":
        rest_entries["limg_wasm"] = a_cache["limg_wasm"]
        if a_cache.get("limg6_wasm"):
            rest_entries["limg6_wasm"] = a_cache["limg6_wasm"]
        elif a_cache.get("limg5_wasm"):
            rest_entries["limg5_wasm"] = a_cache["limg5_wasm"]
    if a_cache.get("uhex_wasm"):
        rest_entries["uhex_wasm"] = a_cache["uhex_wasm"]
    if ogvp_meta and ogvp_wasm:
        rest_entries["ogvp_wasm"] = ogvp_wasm
        rest_entries["ogvp_meta"] = ogvp_meta
    shader_warm_path = os.path.join(SRC, "shader-warm.json")
    if os.path.isfile(shader_warm_path):
        sw_bytes, _ = _opt_json(read(shader_warm_path))
        ppmd_items.append(("shader_warm", sw_bytes, 32, 16))
    rest_entries["objects"] = objects
    if sfx_idx:
        rest_entries["sfx_idx"] = sfx_idx
    if pack_spans:
        rest_entries["shaderpacks"] = packs
        print("[%s] shader packs: %d, %.1f MB" % (sounds_mode, len(pack_spans), len(packs) / 1e6), flush=True)
    mc_pack = mc_class_pack_bytes()
    if mc_pack:
        rest_entries["mc_classes"] = mc_pack
        print("[%s] class pack: %.1f MB" % (sounds_mode, len(mc_pack) / 1e6), flush=True)

    ppmd_items.append(("js_all", js_all_raw, 20, 64))
    ppmd_items.append(("index_bin", a_cache["index_bin"], 32, 16))
    ppmd_raw_b = sum(len(it[1]) for it in ppmd_items)

    sfx_note = ""
    if ogvp_audio:
        sfx_note = ", OGVP-V7 %.2f MB raw audio" % (len(ogvp_audio) / 1e6)
    elif sfx_concat:
        sfx_note = ", %s %.2f MB raw audio" % (sfx_profile, len(sfx_concat) / 1e6)
    wsc_tag = " (" + wasm_format.upper() + ("+PPMd7)" if wasm_format in ("wsc04", "wsc05") else ")")
    rest_raw_mb = sum(len(v) for v in rest_entries.values()) / 1e6
    print("[%s] 3-stream archive: wasm %.1f MB%s | rest %.1f MB + ppmd %.1f MB (%d streams, %d sounds%s, %d packed JS)%s; xz -%d%s ..." % (
        sounds_mode, len(wasm) / 1e6, wsc_tag, rest_raw_mb, ppmd_raw_b / 1e6, len(ppmd_items),
        len(sounds), sfx_note, len(PACKED_SCRIPTS),
        (" | p-limg %.2f MB" % (len(limg_packed) / 1e6)) if limg_packed else "",
        xz_preset, "e" if xz_extreme else ""), flush=True)
    def finish():
        # Preserve entry order in each solid archive, and overlap the two
        # variants only after all shared preparation and JS rewriting.
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            rest_job = pool.submit(_pack_xz, sounds_mode + "-rest", rest_entries, xz_preset, xz_extreme, True)
            ppmd_job = pool.submit(pack_ppmd7_pack, ppmd_items, zig, 4, cache_dir=OFFLINE_CACHE)
            sfx_packed_xz = (_pack_xz("sfx", {"sfx_bin": sfx_concat}, xz_preset, xz_extreme)
                             if sfx_concat else b"")
            rest_packed = rest_job.result()
            ppmd_packed = ppmd_job.result()
        wasm_raw_b, wasm_packed_b = struct.unpack_from("<II", wasm_packed, 8)
        rest_raw_b, rest_packed_b = struct.unpack_from("<II", rest_packed, 8)
        sfx_final = ogvp_audio or sfx_packed_xz
        sfx_summary = ""
        if ogvp_audio:
            sfx_summary = " + ogvp-v7 %.2f MB" % (len(ogvp_audio) / 1e6)
        elif sfx_packed_xz:
            sfx_summary = " + %s-xz %.2f MB" % (sfx_profile, len(sfx_packed_xz) / 1e6)
        limg_summary = (" + p-limg %.2f MB" % (len(limg_packed) / 1e6)) if limg_packed else ""
        ppmd_summary = " + p-ppmd %.2f MB + p-jvm %.2f MB" % (len(ppmd_packed) / 1e6, len(jvm_packed) / 1e6)
        print("[%s] compressed %.1f MB -> %.2f MB (wasm %.2f MB + rest %.2f MB%s%s%s) in %.3fs" % (
            sounds_mode, (wasm_raw_b + rest_raw_b + ppmd_raw_b + len(limg_packed) + len(sfx_concat)) / 1e6,
            (wasm_packed_b + rest_packed_b + len(ppmd_packed) + len(jvm_packed) + len(limg_packed) + len(sfx_final)) / 1e6,
            wasm_packed_b / 1e6, rest_packed_b / 1e6, ppmd_summary, limg_summary, sfx_summary,
            time.time() - started), flush=True)
        res = {
            "version": version,
            "meta": meta,
            "wasm_packed": wasm_packed,
            "rest_packed": rest_packed,
            "ppmd_packed": ppmd_packed,
            "loader": base64.b64encode(loader_wasm).decode("ascii"),
            "experiments": tuple(experiments),
        }
        if wasm_format in ("wsc05", "wsc04", "wsc03"):
            res["wasm_format"] = wasm_format
        if jvm_packed:
            res["jvm_packed"] = jvm_packed
        if limg_packed:
            res["limg_packed"] = limg_packed
        if sfx_final:
            res["sfx_packed"] = sfx_final
        if langs_packed:
            res["langs_packed"] = langs_packed
        return res

    return finish_pool.submit(finish) if finish_pool else finish()


_MINIFY_CACHE = {}

def _minify_css(css):
    if "</style" in css.lower() or "]]>" in css:
        return css
    key = ("css", io_utils.text_sha256(css))
    if key in _MINIFY_CACHE:
        return _MINIFY_CACHE[key]
    out = re.sub(r"/\*.*?\*/", "", css, flags=re.S)
    out = re.sub(r"\s+", " ", out)
    out = re.sub(r"\s*([{};,])\s*", r"\1", out)
    out = re.sub(r":\s+", ":", out)
    out = out.replace(";}", "}").strip()
    if not out or "</style" in out.lower() or "]]>" in out:
        out = css
    _MINIFY_CACHE[key] = out
    return out

def _minify_net_js(source):
    node_bin = _find_node()
    uglify_bin = ap.DEFAULT_UGLIFY
    if not node_bin or not os.path.isfile(uglify_bin):
        return source
    had_strict = ('"use strict"' in source) or ("'use strict'" in source)
    try:
        with tempfile.TemporaryDirectory(prefix="offline-net-") as work:
            src_path = os.path.join(work, "in.js")
            out_path = os.path.join(work, "out.js")
            with open(src_path, "w", encoding="utf-8", newline="\n") as handle:
                handle.write(source)
            proc = subprocess.run(
                [node_bin, uglify_bin, src_path, "-c", "directives=false,passes=3,inline=false", "-m",
                 "-b", "beautify=false,inline_script=true", "-o", out_path],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
            )
            if proc.returncode != 0 or not os.path.isfile(out_path):
                return source
            with open(out_path, encoding="utf-8") as handle:
                minified = handle.read()
            if not minified or re.search(r"</script|<!--|\]\]>", minified, re.I):
                return source
            if had_strict and '"use strict"' not in minified and "'use strict'" not in minified:
                return source
            chk = subprocess.run([node_bin, "--check", out_path],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
            return minified if chk.returncode == 0 else source
    except (OSError, subprocess.SubprocessError):
        return source

def _minify_inline_js(source):
    key = ("js", io_utils.text_sha256(source))
    had_strict = bool(re.search(r"[\"']use strict[\"']\s*;", source))
    if key in _MINIFY_CACHE:
        cached = _MINIFY_CACHE[key]
        if not had_strict or re.search(r"[\"']use strict[\"']", cached):
            return cached
        del _MINIFY_CACHE[key]
    node = _find_node()
    has_uglify = node and os.path.isfile(ap.DEFAULT_UGLIFY)
    entry = artifacts.Entry(OFFLINE_CACHE if node else None, "inline-js", [
        key, artifacts.sources(__file__),
        artifacts.minifier(node, ap.DEFAULT_UGLIFY) if has_uglify else artifacts.executable(node),
    ])
    hit = entry.load()
    if hit is not None:
        cached = hit["data"].decode("utf-8")
        if not had_strict or re.search(r"[\"']use strict[\"']", cached):
            _MINIFY_CACHE[key] = cached
            return cached
    minified = _minify_net_js(source)
    if minified is not source:
        entry.save({"data": minified.encode("utf-8")})
    if minified is source and "`" not in source:
        # Zero-dependency fallback: strip full-line // comments, blank lines, and indentation.
        lines = []
        for raw_line in source.replace("\r\n", "\n").split("\n"):
            s = raw_line.strip()
            if not s or s.startswith("//"):
                continue
            lines.append(s)
        cand = "\n".join(lines)
        if cand and len(cand) < len(source) and not re.search(r"</script|<!--|\]\]>", cand, re.I):
            node_bin = _find_node()
            if node_bin:
                try:
                    with tempfile.NamedTemporaryFile("w", suffix=".js", encoding="utf-8", delete=False) as tf:
                        tf.write(cand)
                        tf_path = tf.name
                    try:
                        chk = subprocess.run([node_bin, "--check", tf_path],
                                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15)
                        if chk.returncode == 0:
                            minified = cand
                            if not has_uglify:
                                entry.save({"data": cand.encode("utf-8")})
                    finally:
                        try:
                            os.unlink(tf_path)
                        except OSError:
                            pass
                except (OSError, subprocess.SubprocessError):
                    pass
            else:
                minified = cand
    _MINIFY_CACHE[key] = minified
    return minified

def _resolve_net_js(relays_file=None, auto_relays=True):
    staged_path = os.path.join(SRC, "minecraft-web-net.js")
    tpl_path = os.path.join(REPO, "target_teavm_263", "wasm-gc", "minecraft-web-net.js")
    if relays_file:
        if not os.path.isfile(relays_file):
            raise ValueError("relays file not found: %s" % relays_file)
        entries = encode_relays.load_file(relays_file)
        if not entries:
            raise ValueError("no relays found in %s" % relays_file)
        patched = encode_relays.patch_source(io_utils.read_text(tpl_path), entries)
        print("relays: %d built-in (obfuscated from %s)" % (len(entries), relays_file), flush=True)
        return _minify_inline_js(patched)
    staged = text(staged_path)
    if not auto_relays:
        # The staged copy may be minified and already contain a local table.
        clean = encode_relays.patch_source(io_utils.read_text(tpl_path), [])
        return _minify_inline_js(clean)
    if encode_relays.has_baked_relays(staged):
        return staged
    entries, filename = encode_relays.local_entries(REPO)
    if entries:
        patched = encode_relays.patch_source(io_utils.read_text(tpl_path), entries)
        print("relays: %d built-in (obfuscated from %s)" % (len(entries), filename), flush=True)
        return _minify_inline_js(patched)
    print("NOTE: offline bundle has 0 built-in relays (add relays.local.txt or pass --relays <file>)", flush=True)
    return staged

def _logo_data_uri(png_path):
    raw_png = read(png_path)
    try:
        from PIL import Image
        import io
        im = Image.open(io.BytesIO(raw_png))
        buf = io.BytesIO()
        im.save(buf, format="WEBP", lossless=True, quality=100, method=6)
        wb = buf.getvalue()
        if len(wb) < len(raw_png):
            # Verify 100% pixel-exact RGBA roundtrip
            im2 = Image.open(io.BytesIO(wb))
            if im.convert("RGBA").tobytes() == im2.convert("RGBA").tobytes():
                return "data:image/webp;base64," + base64.b64encode(wb).decode("ascii")
    except Exception:
        pass
    return "data:image/png;base64," + base64.b64encode(raw_png).decode("ascii")

def _hoist_base64_wasms(entry_key, js_bytes, use_wsc05=False, use_wsc04=False):
    """Extract embedded base64-encoded WebAssembly binaries from JS strings into p-rest for lossless XZ/WSC05 compression."""
    hoisted = []
    out = js_bytes
    idx = 0
    for m in re.finditer(rb"[A-Za-z0-9+/=]{500,}", js_bytes):
        orig_b64 = m.group(0)
        try:
            raw = base64.b64decode(orig_b64, validate=True)
        except Exception:
            continue
        if len(raw) < 256 or raw[:4] != b"\x00asm":
            continue
        if base64.b64encode(raw) != orig_b64:
            continue
        tok = ("__MC_WASM_B64_%s_%d__" % (entry_key, idx)).encode("ascii")
        if tok in out:
            continue
        packed5 = _pack_aux_wasm(raw, "wsc05") if use_wsc05 else None
        if packed5 is not None:
            hoisted.append(("wsc5_b64_%s_%d" % (entry_key, idx), packed5))
        else:
            packed4 = _pack_aux_wasm(raw, "wsc04") if use_wsc04 else None
            if packed4 is not None:
                hoisted.append(("wsc4_b64_%s_%d" % (entry_key, idx), packed4))
            else:
                hoisted.append(("wasm_b64_%s_%d" % (entry_key, idx), raw))
        out = out.replace(orig_b64, tok, 1)
        idx += 1
    return out, hoisted

def _strip_legacy_loader_decoders(source):
    return re.sub(
        r"/\*\s*LEGACY_DECODERS_START\s*\*/.*?/\*\s*LEGACY_DECODERS_END\s*\*/",
        "",
        source,
        flags=re.S,
    )

def _strip_site_only_loader(source):
    # The parallel unpacker serializes this same function into workers. Accept
    # verified binary input before it tries to read an encoded DOM string.
    needle = "globalThis.__minecraftPayloadDecodeAsync = async function (el, explicitEnc, loaderInput) {"
    if source.count(needle) != 1:
        raise ValueError("offline loader payload decoder changed")
    source = source.replace(needle, needle + "\n  if (el instanceof Uint8Array) return el;")
    return re.sub(
        r"/\*\s*SITE_ONLY_START\s*\*/.*?/\*\s*SITE_ONLY_END\s*\*/",
        "",
        source,
        flags=re.S,
    )

def _strip_legacy_wsc01_decoder(source):
    return re.sub(
        r"/\*\s*LEGACY_WSC01_START\s*\*/.*?/\*\s*LEGACY_WSC01_END\s*\*/",
        "",
        source,
        flags=re.S,
    )

def _pack_mod_engine_wsc05(meta_text, payloads):
    """Replace the gzip-linked mod engine Wasm with an opt-in WSC05 MCXC payload."""
    if "wasm" not in payloads:
        raise ValueError("mod engine payload has no Wasm component")
    try:
        raw = gzip.decompress(payloads["wasm"])
    except (OSError, zlib.error) as exc:
        raise ValueError("mod engine Wasm gzip payload is invalid") from exc
    if not raw.startswith(b"\0asm"):
        raise ValueError("mod engine Wasm is missing the Wasm magic")
    flat = wsc05.pack_wsc05(raw)
    if not flat:
        raise ValueError("WSC05 could not pack the mod engine Wasm")
    packed, raw_len, packed_len = xz_container(
        {"wsc05": flat}, preset=9, extreme=True, dictionary_mib=64,
    )
    unpacked = unpack_container(packed)
    if unpacked.get("wsc05") != flat or wsc05.unpack_wsc05(unpacked["wsc05"]) != raw:
        raise ValueError("mod engine WSC05 MCXC roundtrip failed")
    meta = json.loads(meta_text)
    if not isinstance(meta, dict):
        raise ValueError("mod engine metadata is not an object")
    meta["wasmFormat"] = "wsc05-xz"
    meta["wasmSha256"] = hashlib.sha256(raw).hexdigest()
    meta["wasmRawSize"] = len(raw)
    meta["wasmWsc05Size"] = len(flat)
    meta["wasmPackedSize"] = len(packed)
    # The decoded Wasm bytes are cached separately by the runtime. Include the
    # transport format in the cache identity so an old gzip entry cannot win.
    meta["cacheTag"] = hashlib.sha256(
        (str(meta.get("cacheTag", "")) + "|wasmFormat:wsc05-xz").encode("utf-8")
    ).hexdigest()[:12]
    payloads = dict(payloads)
    payloads["wasm"] = packed
    print("[engine-wsc05] wasm %.2f MB -> WSC05 %.2f MB -> MCXC %.2f MB" % (
        len(raw) / 1e6, len(flat) / 1e6, len(packed) / 1e6), flush=True)
    return json.dumps(meta, separators=(",", ":")), payloads


def _engine_xz_container(raw, cache_name, cache_extra, produce):
    """Cache a lossless engine container by the SHA-256 of its raw input."""
    entry = artifacts.Entry(OFFLINE_CACHE, "engine-xz",
                            ["engine-xz-v1", cache_name, sha256(raw), 9, True, 64, *cache_extra])
    fields = entry.load() if entry is not None and len(raw) >= 16384 else None
    if not fields or not fields.get("data"):
        fields = produce()
        if entry is not None and len(raw) >= 16384:
            entry.save(fields)
    return fields


def _pack_mod_engine_compact(meta_text, payloads, use_wsc05=False):
    """Recompress engine modules with lossless MCXC/XZ containers for compact pages.

    The page loader decodes classes, mixins and table through its XZ loader before
    handing raw bytes to the mod runtime. The Wasm uses WSC05 when the page already
    ships that loader, otherwise plain XZ. Gzip stays for the ZIP-packaged Fabric
    API and mappings pack, because XZ cannot shrink them.
    """
    meta = json.loads(meta_text)
    if not isinstance(meta, dict):
        raise ValueError("mod engine metadata is not an object")
    out = dict(payloads)
    xz_parts = []
    changed = False
    if "wasm" in out and meta.get("wasmFormat", "gzip") == "gzip":
        try:
            raw = gzip.decompress(out["wasm"])
        except (OSError, zlib.error) as exc:
            raise ValueError("mod engine Wasm gzip payload is invalid") from exc
        if not raw.startswith(b"\0asm"):
            raise ValueError("mod engine Wasm is missing the Wasm magic")
        digest = hashlib.sha256(raw).hexdigest()
        if use_wsc05:
            def produce_wsc05():
                flat = wsc05.pack_wsc05(raw)
                if not flat:
                    raise ValueError("WSC05 could not pack the mod engine Wasm")
                packed, _, _ = xz_container({"wsc05": flat}, preset=9, extreme=True, dictionary_mib=64)
                unpacked = unpack_container(packed)
                if unpacked.get("wsc05") != flat or wsc05.unpack_wsc05(unpacked["wsc05"]) != raw:
                    raise ValueError("mod engine WSC05 MCXC roundtrip failed")
                return {"data": packed, "flatLen": len(flat)}
            fields = _engine_xz_container(raw, "wasm-wsc05", ["wsc05"], produce_wsc05)
            packed = fields["data"]
            meta["wasmFormat"] = "wsc05-xz"
            meta["wasmSha256"] = digest
            meta["wasmRawSize"] = len(raw)
            meta["wasmWsc05Size"] = int(fields["flatLen"])
            meta["wasmPackedSize"] = len(packed)
        else:
            def produce_wasm_xz():
                packed, _, _ = xz_container({"wasm": raw}, preset=9, extreme=True, dictionary_mib=64)
                if unpack_container(packed).get("wasm") != raw:
                    raise ValueError("mod engine Wasm XZ roundtrip failed")
                return {"data": packed}
            fields = _engine_xz_container(raw, "wasm-xz", ["xz"], produce_wasm_xz)
            packed = fields["data"]
            meta["wasmFormat"] = "xz"
            meta["wasmSha256"] = digest
            meta["wasmRawSize"] = len(raw)
            meta["wasmPackedSize"] = len(packed)
        out["wasm"] = packed
        changed = True
    for key in ("classes", "mixins", "table"):
        if key not in out:
            continue
        try:
            raw = gzip.decompress(out[key])
        except (OSError, zlib.error) as exc:
            raise ValueError("mod engine %s gzip payload is invalid" % key) from exc
        if key in ("classes", "mixins") and not raw.startswith(offline_engine.MAGIC):
            raise ValueError("Unsupported class pack format in mod engine " + key)
        def produce_part(raw=raw, key=key):
            packed, _, _ = xz_container({key: raw}, preset=9, extreme=True, dictionary_mib=64)
            if unpack_container(packed).get(key) != raw:
                raise ValueError("mod engine %s XZ roundtrip failed" % key)
            return {"data": packed}
        out[key] = _engine_xz_container(raw, key, ["xz"], produce_part)["data"]
        xz_parts.append(key)
        changed = True
    if xz_parts:
        meta["xzParts"] = xz_parts
    if changed:
        meta["cacheTag"] = hashlib.sha256(
            (str(meta.get("cacheTag", "")) + "|enginePack:v1|xz:" + ",".join(xz_parts)
             + "|wasm:" + str(meta.get("wasmFormat", "gzip"))).encode("utf-8")
        ).hexdigest()[:12]
    print("[engine-compact] " + ", ".join(
        "%s %.2f MB" % (key, len(out[key]) / 1e6)
        for key in ("wasm", "classes", "mixins", "table", "fabric", "intermediary") if key in out
    ), flush=True)
    return json.dumps(meta, separators=(",", ":")), out


def _collect_mod_engine(site, experiments=()):
    use_wsc05 = "engine-wsc05" in set(experiments or ())

    def collect(root):
        result = offline_engine.collect(root)
        return _pack_mod_engine_wsc05(*result) if use_wsc05 and result else result

    root = Path(site)
    index = (root / "index.html").read_text(encoding="utf-8")
    parts = offline_engine._descriptor(index)
    if not parts:
        return collect(root)
    runtime = "wasm-gc/classes263.wasm-runtime.js"
    simd = "minecraft-web-simd-kernels.js"
    needs_view = False
    for key, filename in (("runtime", runtime), ("simd", simd)):
        actual = parts.get(key)
        if actual == filename:
            continue
        target = root / filename
        if not target.is_file() or actual != filename + "?v=" + io_utils.file_sha256(target)[:12]:
            raise ValueError("Stale or mismatched mod engine " + key)
        parts[key] = filename
        needs_view = True
    if not needs_view:
        return collect(root)
    with tempfile.TemporaryDirectory(prefix="offline-engine-") as tmp:
        view = Path(tmp)
        (view / "index.html").write_text("window.__minecraftEngineParts=" + json.dumps(parts), encoding="utf-8")
        for filename in (*offline_engine._FILES.values(), offline_engine._FILES["wasm"] + ".gz"):
            if (root / filename).is_file():
                dest = view / filename
                dest.parent.mkdir(exist_ok=True)
                try:
                    os.link(root / filename, dest)
                except OSError:
                    shutil.copyfile(root / filename, dest)
        return collect(view)


def page_parts(relays_file=None, auto_relays=True, experiments=()):
    scripts = []
    # Install minecraft-web-auth-vault.js FIRST in <head> before any other script snapshots browser globals.
    vault_name = "minecraft-web-auth-vault.js"
    vault_path = os.path.join(SRC, vault_name)
    if not os.path.isfile(vault_path):
        vault_path = os.path.join(REPO, "target_teavm_263", "wasm-gc", vault_name)
    scripts.append((vault_name, text(vault_path)))
    scripts.append(("minecraft_xz_loader.js", text(os.path.join(REPO, "scripts", "minecraft_xz_loader.js"))))
    for name in PAGE_SCRIPTS:
        if name == vault_name:
            continue
        if name == "minecraft-web-net.js":
            body = _resolve_net_js(relays_file=relays_file, auto_relays=auto_relays)
        else:
            body = text(os.path.join(SRC, name))
        scripts.append((name, body))
    for required in ("boot-logo.png", "favicon.png"):
        if not os.path.isfile(os.path.join(SRC, required)):
            raise ValueError("%s missing from %s: stage the site first" % (required, SRC))
    return {
        "css": text(os.path.join(SRC, "minecraft-web.css")),
        "mod_engine": _collect_mod_engine(SRC, experiments=experiments),
        "scripts": scripts,
        "logo": _logo_data_uri(os.path.join(SRC, "boot-logo.png")),
        "icon": data_uri(os.path.join(SRC, "favicon.png"), "image/png"),
    }

def html_raw(source, name):
    if re.search(r"</script|<!--", source, re.I):
        raise ValueError("%s cannot be inlined into HTML: contains </script or <!--" % name)
    return source

def _js_escape_non_ascii(source):
    def repl(m):
        cp = ord(m.group(0))
        if cp <= 0xFFFF:
            return "\\u%04x" % cp
        cp -= 0x10000
        return "\\u%04x\\u%04x" % (0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF))
    return re.sub(r"[^\x00-\x7f]", repl, source)

def cdata(source):
    return "<![CDATA[" + source.replace("]]>", "]]]]><![CDATA[>") + "]]>"

def _encode_stream(archive, key, fmt, html_encoding="uutf4", xml_encoding="xutf3", zig="zig"):
    enc = html_encoding if fmt == "html" else xml_encoding
    cache_field = "%s_%s" % (key, enc)
    if cache_field in archive:
        return archive[cache_field], enc
    raw = archive[key + "_packed"]
    if enc == "b64":
        encoded = base64.b64encode(raw).decode("ascii")
    elif enc in ("uutf4", "xutf3"):
        encode = uutf4_html_encode if enc == "uutf4" else xutf3_xml_encode
        if len(raw) >= 16384 and OFFLINE_CACHE:
            codec = minecraft_xz._get_uutf4_native_codec(zig)
            entry = artifacts.Entry(OFFLINE_CACHE, enc, [
                sha256(raw), artifacts.sources(__file__, minecraft_xz.__file__, Path(__file__).with_name("uutf4.c")),
                artifacts.executable(codec),
            ])
            encoded = entry.blob(lambda: encode(raw, zig=zig).encode("utf-8")).decode("utf-8")
        else:
            encoded = encode(raw, zig=zig)
    elif enc == "uutf":
        encoded = uutf_html_encode(raw, zig=zig)
    elif enc == "xutf2":
        encoded = xutf2_xml_encode(raw, zig=zig)
    elif enc == "b122":
        encoded = base122_html_encode(raw)
    elif enc == "win1252":
        encoded = win1252_html_encode(raw)
    else:
        encoded = xml_utf8_encode(raw)
    archive[cache_field] = encoded
    return encoded, enc

def _load_mixin_cache_seed(path):
    raw = read(path)
    if not raw or len(raw) > 16 * 1024 * 1024:
        raise ValueError("Mixin cache seed is empty or larger than 16 MiB")
    try:
        doc = json.loads(gzip.decompress(raw).decode("utf-8"))
    except (OSError, zlib.error, ValueError) as err:
        raise ValueError("Mixin cache seed is not a gzip JSON file: %s" % err) from err
    key = doc.get("key") if isinstance(doc, dict) else None
    entry = doc.get("entry") if isinstance(doc, dict) else None
    if not isinstance(key, str) or not key.startswith("v16:client:") or len(key) > 256:
        raise ValueError("Mixin cache seed has no client incremental key")
    if (not isinstance(entry, dict) or entry.get("v") != 5 or entry.get("side") != "client"
            or not isinstance(entry.get("runtimeStamp"), str)
            or not entry["runtimeStamp"].startswith("embedded:minecraft-web-jvm-translator.js|embedded:minecraft-web-jvm-bridge.js|")
            or not isinstance(entry.get("byKey"), list) or not entry["byKey"] or len(entry["byKey"]) > 1500):
        raise ValueError("Mixin cache seed entry is not a compatible offline client cache")
    return raw, key, len(entry["byKey"])

def _app_version_info():
    for root in (SRC, REPO):
        candidate = os.path.join(root, "webcraft-version.json")
        if os.path.isfile(candidate):
            return json.loads(text(candidate))
    return {}


def render(fmt, parts, archive, variant, html_encoding="uutf4", xml_encoding="xutf3", zig="zig", experiments=(),
           *, ota_pubkey=ota_sign.DEFAULT_OTA_PUBKEY_B64, ota_manifest_url=None, ota_variants=None, version_info=None):
    xml = fmt != "html"
    use_win1252 = (fmt == "html" and html_encoding == "win1252")
    active_exps = tuple(experiments) if experiments else tuple(archive.get("experiments") or ())
    build_tag, cache_key = _archive_labels(archive, variant, active_exps)

    def script(source, name, attrs="", preminified=False):
        if not preminified:
            source = _minify_inline_js(source)
        if use_win1252:
            source = _js_escape_non_ascii(source)
        body = cdata("\n" + source + "\n") if xml else "\n" + html_raw(source, name) + "\n"
        return "<script%s>%s</script>" % (attrs, body)

    def data(sid, payload, enc=None):
        enc_attr = (' data-enc="%s"' % enc) if enc else ""
        if isinstance(payload, (bytes, bytearray)):
            if b"\x00" in payload or b"\x0d" in payload or re.search(rb"</script|<!--", payload, re.I):
                raise ValueError("binary payload %s contains forbidden HTML sequence" % sid)
            return (('<script type="application/octet-stream" id="%s"%s>' % (sid, enc_attr)).encode("ascii")
                    + bytes(payload) + b"</script>")
        if re.search(r"</script|<!--", payload, re.I):
            raise ValueError("payload %s contains </script or <!--" % sid)
        if xml and enc == "b64":
            body = payload
        elif xml and enc == "xutf3":
            if "]]>" in payload:
                raise ValueError("xutf3 payload %s contains forbidden ]]>" % sid)
            body = "<![CDATA[" + payload + "]]>"
        elif xml and enc in ("xutf", "xutf2"):
            if "<" in payload or "&" in payload or "]]>" in payload:
                raise ValueError("%s payload %s contains forbidden XML sequence" % (enc, sid))
            body = payload
        else:
            if enc == "uutf4":
                if "\x00" in payload or "\r" in payload or "]]>" in payload:
                    raise ValueError("uutf4 payload %s contains forbidden HTML sequence" % sid)
            body = cdata(payload) if xml else payload
        return '<script type="application/octet-stream" id="%s"%s>%s</script>' % (sid, enc_attr, body)

    css = _minify_css(parts["css"])
    if "</style" in css:
        raise ValueError("minecraft-web.css contains </style")
    if use_win1252:
        css = re.sub(r"[^\x00-\x7f]", lambda m: "\\%x " % ord(m.group(0)), css)
    use_p_boot = ("wasm_packed" in archive and "rest_packed" in archive)
    inline_css = CRITICAL_BOOT_CSS if use_p_boot else css
    style = "<style>%s</style>" % (("/*" + cdata("*/\n" + inline_css + "\n/*") + "*/") if xml else "\n" + inline_css + "\n")
    charset = "windows-1252" if use_win1252 else "UTF-8"
    def _xml_attr(val):
        return str(val).replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    app_ver_info = _app_version_info() if version_info is None else version_info

    head = [
        '<meta charset="%s" />' % charset,
        '<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />',
        '<title>webcraft</title>',
        '<meta name="author" content="chiikabu (github.com/chiikabu)" />',
        '<meta name="theme-color" content="%s" />' % BG,
        '<meta name="minecraft-build" content="%s" />' % build_tag,
        '<meta name="minecraft-cache-key" content="%s" />' % cache_key,
    ]
    if active_exps:
        head.append('<meta name="webcraft-experiments" content="%s" />' % _xml_attr(",".join(active_exps)))
    if app_ver_info.get("version"):
        head.append('<meta name="webcraft-version" content="%s" />' % _xml_attr(app_ver_info["version"]))
        # A single-file bundle has no sibling webcraft-version.json to probe.
        head.append('<meta name="webcraft-local-version" content="0" />')
    if app_ver_info.get("feedUrl"):
        head.append('<meta name="webcraft-update-feed" content="%s" />' % _xml_attr(app_ver_info["feedUrl"]))
    if app_ver_info.get("downloadUrl"):
        head.append('<meta name="webcraft-download-url" content="%s" />' % _xml_attr(app_ver_info["downloadUrl"]))
    if app_ver_info.get("offlineHtmlUrl"):
        head.append('<meta name="webcraft-offline-url" content="%s" />' % _xml_attr(app_ver_info["offlineHtmlUrl"]))
    if app_ver_info.get("offlineSilentHtmlUrl"):
        head.append('<meta name="webcraft-offline-silent-url" content="%s" />' % _xml_attr(app_ver_info["offlineSilentHtmlUrl"]))
    if archive["meta"].get("hasStructures"):
        head.append('<meta name="minecraft-has-structures" content="1" />')
    if archive.get("sfx_packed"):
        head.append('<meta name="minecraft-has-sfx" content="1" />')
    if archive.get("langs_packed"):
        head.append('<meta name="minecraft-has-langs" content="1" />')
    head.extend([
        '<link rel="icon" href="%s" />' % parts["icon"],
        style,
    ])
    active_enc = html_encoding if fmt == "html" else xml_encoding
    strip_legacy = (active_enc in ("b64", "uutf4", "xutf3")) and use_p_boot
    use_wsc05 = (archive.get("wasm_format") == "wsc05") or (archive.get("meta", {}).get("wsc") == "v5") or ("engine-wsc05" in active_exps)
    compact_transport = bool(use_p_boot and archive.get("loader") and active_enc in ("uutf4", "xutf3", "win1252"))
    if parts.get("mod_engine") and compact_transport:
        parts = dict(parts)
        parts["mod_engine"] = _pack_mod_engine_compact(*parts["mod_engine"], use_wsc05=use_wsc05)
    use_wsc04 = (not use_wsc05) and ((archive.get("wasm_format") == "wsc04") or (archive.get("meta", {}).get("wsc") == "v4"))
    use_wsc03 = (not use_wsc05) and (not use_wsc04) and ((archive.get("wasm_format") == "wsc03") or (archive.get("meta", {}).get("wsc") == "v3"))
    if xml:
        head.append(script(XML_PRELUDE, "xml prelude"))
    p_boot_slots = None
    if use_p_boot:
        p_boot_slots = [base64.b64decode(archive["loader"]) if archive.get("loader") else b"", css.encode("utf-8")]
        for name, source in parts["scripts"]:
            if name == "minecraft-web-auth-vault.js":
                # Keep auth-vault 100% static raw untouched as <script> #1 in <head>!
                head.append(script(source, name))
                continue
            if name == "minecraft_xz_loader.js":
                source = _strip_site_only_loader(source)
                if strip_legacy:
                    source = _strip_legacy_loader_decoders(source)
                if use_wsc05:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc05.get_wsc05_js_unpacker(minified=True)
                    p_boot_slots.append(loader_min.encode("utf-8"))
                    continue
                if use_wsc04:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc04.get_wsc04_js_unpacker(minified=True)
                    p_boot_slots.append(loader_min.encode("utf-8"))
                    continue
                if use_wsc03:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc03.get_wsc03_js_unpacker(minified=True)
                    p_boot_slots.append(loader_min.encode("utf-8"))
                    continue
                if archive.get("profile") == "fast" or archive.get("meta", {}).get("profile") == "fast":
                    source = _strip_legacy_wsc01_decoder(source)
            p_boot_slots.append(_minify_inline_js(source).encode("utf-8"))
        p_boot_slots.append(_minify_inline_js(BOOT_SHELL).encode("utf-8"))
        boot_b64 = _pack_p_boot(p_boot_slots)
        chunks = {"p-boot": base64.b64decode(boot_b64)}
        for key in ("wasm", "rest", "ppmd", "limg", "jvm", "langs", "sfx"):
            raw = archive.get(key + "_packed")
            if raw or key in ("wasm", "rest"):
                chunks["p-lang" if key == "langs" else "p-" + key] = raw
        if parts.get("mod_engine"):
            engine_meta, engine_payloads = parts["mod_engine"]
            chunks["p-engine"] = engine_meta.encode("utf-8")
            chunks.update(("p-engine-" + key, raw) for key, raw in engine_payloads.items())
        if parts.get("mixin_cache"):
            chunks["p-mxcache"] = parts["mixin_cache"]
        hashes = {key: sha256(raw) for key, raw in chunks.items()}
        manifest_url = ota_manifest_url or app_ver_info.get("otaManifestUrl") or "https://chiikabu.moe/dl/ota/manifest.json"
        github_url = app_ver_info.get("githubUrl") or "https://github.com/chiikabu/webcraft"
        head.extend([
            '<meta name="webcraft-ota-pubkey" content="%s" />' % _xml_attr(ota_pubkey),
            '<meta name="webcraft-ota-url" content="%s" />' % _xml_attr(manifest_url),
            '<meta name="webcraft-ota-hashes" content="%s" />' % _xml_attr(json.dumps(hashes, separators=(",", ":"))),
            '<meta name="webcraft-github-url" content="%s" />' % _xml_attr(github_url),
        ])
        if ota_variants is not None and (fmt == "html" or variant not in ota_variants):
            ota_variants[variant] = {"cacheKey": cache_key, "chunks": chunks}
    else:
        if ota_variants is not None:
            raise ValueError("OTA requires a split offline archive with p-boot")
        for name, source in parts["scripts"]:
            if name == "minecraft_xz_loader.js":
                source = _strip_site_only_loader(source)
                if strip_legacy:
                    source = _strip_legacy_loader_decoders(source)
                if use_wsc05:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc05.get_wsc05_js_unpacker(minified=True)
                    head.append(script(loader_min, name, preminified=True))
                    continue
                if use_wsc04:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc04.get_wsc04_js_unpacker(minified=True)
                    head.append(script(loader_min, name, preminified=True))
                    continue
                if use_wsc03:
                    source = _strip_legacy_wsc01_decoder(source)
                    loader_min = _minify_inline_js(source) + "\n" + wsc03.get_wsc03_js_unpacker(minified=True)
                    head.append(script(loader_min, name, preminified=True))
                    continue
            head.append(script(source, name))

    body = [
        '<canvas id="game_frame" width="854" height="480"></canvas>',
        '<div id="log"></div>',
        '<div id="boot" role="progressbar" aria-label="Loading webcraft" aria-valuemin="0" aria-valuemax="100" aria-valuenow="0">',
        '<img id="logo" src="%s" alt="Mojang Studios" />' % parts["logo"],
        '<div id="bar"><div id="fill"></div></div>',
        '<div id="stage">Loading. If this stays here, open the file with Chrome, Edge or Safari instead of a file viewer.</div>',
        '<div id="joining" hidden="hidden"></div>',
        '</div>',
    ]
    engine_tail = []
    if parts.get("mod_engine"):
        engine_meta, engine_payloads = parts["mod_engine"]
        body.append(data("p-engine", engine_meta))
        # Only split archives ship the compact transport decoder in p-boot.
        # Preserve Base64 for fast, legacy and loader-free builds.
        compact = compact_transport
        for key, raw in engine_payloads.items():
            if compact:
                encoded, enc = _encode_stream({"engine_packed": raw}, "engine", fmt,
                                              html_encoding, xml_encoding, zig=zig)
            else:
                encoded, enc = base64.b64encode(raw).decode("ascii"), "b64"
            (engine_tail if use_p_boot else body).append(data("p-engine-" + key, encoded, enc))
    if parts.get("mixin_cache"):
        if compact_transport:
            mx_payload, mx_enc = _encode_stream({"mixin_cache_packed": parts["mixin_cache"]}, "mixin_cache", fmt,
                                                html_encoding, xml_encoding, zig=zig)
        else:
            mx_payload, mx_enc = base64.b64encode(parts["mixin_cache"]).decode("ascii"), "b64"
        (engine_tail if use_p_boot else body).append(data("p-mxcache", mx_payload, mx_enc))
    if use_p_boot:
        wasm_text, wasm_enc = _encode_stream(archive, "wasm", fmt, html_encoding, xml_encoding, zig=zig)
        rest_text, rest_enc = _encode_stream(archive, "rest", fmt, html_encoding, xml_encoding, zig=zig)
        body.append(data("p-wasm", wasm_text, wasm_enc))
        body.append(data("p-rest", rest_text, rest_enc))
        if archive.get("ppmd_packed"):
            ppmd_text, ppmd_enc = _encode_stream(archive, "ppmd", fmt, html_encoding, xml_encoding, zig=zig)
            body.append(data("p-ppmd", ppmd_text, ppmd_enc))
        if archive.get("limg_packed"):
            limg_text, limg_enc = _encode_stream(archive, "limg", fmt, html_encoding, xml_encoding, zig=zig)
            body.append(data("p-limg", limg_text, limg_enc))
        if archive.get("jvm_packed"):
            # Native streaming Base64 on cold and warm boots, independent of the XZ loader.
            body.append(data("p-jvm", base64.b64encode(archive["jvm_packed"]).decode("ascii"), "b64"))
        # Let the parser stream the optional engine and sound data during startup.
        body.append(data("p-boot", boot_b64))
        body.append(script(P_BOOT_BOOTSTRAP, "p-boot"))
        body.extend(engine_tail)
        if archive.get("sfx_packed"):
            sfx_text, sfx_enc = _encode_stream(archive, "sfx", fmt, html_encoding, xml_encoding, zig=zig)
            body.append(data("p-sfx", sfx_text, sfx_enc))
        if archive.get("langs_packed"):
            lang_text, lang_enc = _encode_stream(archive, "langs", fmt, html_encoding, xml_encoding, zig=zig)
            body.append(data("p-lang", lang_text, lang_enc))
    else:
        body.append(data("p-loader", archive["loader"]))
        body.append(data("p-xz", archive["xz"], archive.get("xz_enc", "h85")))
        body.append(script(BOOT_SHELL, "boot"))

    html_attrs = 'lang="en" style="width:100%%;height:100%%;margin:0;background:%s;"' % BG
    if use_win1252:
        out_parts = [
            ("<!DOCTYPE html>\n<html %s>\n<head>\n" % html_attrs).encode("ascii"),
            ("\n".join(head)).encode("ascii"),
            b"\n</head>\n<body>\n",
        ]
        for idx, item in enumerate(body):
            if idx:
                out_parts.append(b"\n")
            out_parts.append(item if isinstance(item, bytes) else item.encode("ascii"))
        out_parts.append(b"\n</body>\n</html>\n")
        return b"".join(out_parts)

    page = "<head>\n%s\n</head>\n<body>\n%s\n</body>" % ("\n".join(head), "\n".join(body))
    if fmt == "html":
        return "<!DOCTYPE html>\n<html %s>\n%s\n</html>\n" % (html_attrs, page)
    if fmt in ("xhtml", "xml"):
        return ('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE html>\n<html xmlns="%s" %s>\n%s\n</html>\n'
                % (XHTML_NS, html_attrs, page))

    return ('<?xml version="1.0" encoding="UTF-8"?>\n'
            '<svg xmlns="http://www.w3.org/2000/svg" width="100%%" height="100%%" style="display:block;background:%s;">\n'
            '<title>webcraft</title>\n'
            '<foreignObject x="0" y="0" width="100%%" height="100%%">\n'
            '<html xmlns="%s" %s>\n%s\n</html>\n'
            '</foreignObject>\n</svg>\n' % (BG, XHTML_NS, html_attrs, page))

def check_xml(path):
    import xml.parsers.expat
    parser = xml.parsers.expat.ParserCreate()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(1 << 22)
            parser.Parse(chunk, not chunk)
            if not chunk:
                break

@artifacts.tool_session()
def main():
    global SRC, OFFLINE_CACHE, MC_OBJECTS
    original = SRC, OFFLINE_CACHE, MC_OBJECTS
    try:
        return _main()
    finally:
        SRC, OFFLINE_CACHE, MC_OBJECTS = original


def _main():
    global SRC, OFFLINE_CACHE, MC_OBJECTS
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--web", help="the staged site folder to pack (default: site)")
    parser.add_argument("--minecraft-dir", help="launcher folder for fallback sound, language and lazy assets")
    parser.add_argument("--out-dir", default=os.path.join(REPO, "dist"))
    parser.add_argument("--ota-out", metavar="DIR", help="publish signed OTA manifest.json and chunks/")
    parser.add_argument("--ota-key", metavar="PATH", help="JSON signing key with base64 seed (default WEBCRAFT_OTA_KEY)")
    parser.add_argument("--ota-pubkey", metavar="B64", default=ota_sign.DEFAULT_OTA_PUBKEY_B64,
                        help="trusted Ed25519 public key embedded in offline files")
    parser.add_argument("--ota-manifest-url", metavar="URL", help="override the offline OTA manifest URL")
    parser.add_argument("--out", metavar="FILE",
                        help="write a single output file to this exact path (requires one format and one variant)")
    parser.add_argument("--formats", nargs="+", choices=FORMATS, default=list(FORMATS))
    parser.add_argument("--variants", nargs="+", choices=sorted(VARIANTS), default=None)
    parser.add_argument("--profile", choices=("fast", "fast-boot", "extreme"),
                        help="extreme (default): WSC05+PPMd7+XZ+LIMG06+UHEX03+SNBT03+OGVP-V7; "
                             "fast-boot: extreme with native DEFLATE for WASM, panorama and Unifont; "
                             "fast: native DEFLATE + base64 + raw stored OGG SFX")
    parser.add_argument("--deflate-level", type=int, choices=range(1, 10),
                        help="native DEFLATE level (default 6). Implies fast unless --profile is set")
    parser.add_argument("--encoding", choices=("b64", "uutf4", "uutf", "b122", "win1252"), default=None,
                        help="HTML payload encoding: win1252 (default in --profile extreme, compact file:// bytes), b64 (default in --profile fast, streaming SIMD/atob), uutf4, uutf, or b122")
    parser.add_argument("--xml-encoding", choices=("b64", "xutf3", "xutf2", "xutf"), default=None,
                        help="XHTML/XML/SVG payload encoding: b64 (default in --profile fast, ASCII XML-safe), xutf3 (default in --profile extreme), xutf2, or xutf")
    parser.add_argument("--experiment", action="append", default=[], metavar="TAG",
                        help="opt-in lossy/behavior-altering experiment tag (repeatable or comma-separated; default builds stay 100%% lossless). Use --list-experiments to inspect tags.")
    parser.add_argument("--list-experiments", action="store_true",
                        help="print available --experiment tags and exit")
    parser.add_argument("--xz-preset", type=int, choices=range(0, 10), default=9)
    parser.add_argument("--no-xz-extreme", action="store_true")
    parser.add_argument("--no-cache", action="store_true", help="bypass the persistent archive stream caches")
    parser.add_argument("--no-ogvp", action="store_true",
                        help="disable OGVP-V7 lossless Vorbis bitstream re-coding for sound variants")
    parser.add_argument("--zig", default=DEFAULT_ZIG if os.path.isfile(DEFAULT_ZIG) else "zig")
    parser.add_argument("--prebuilt-decoder", metavar="PATH",
                        help="use a prebuilt XZ decoder .wasm or extract p-loader from an existing offline bundle instead of running zig")
    parser.add_argument("--reuse-archive-from", "--reuse-archive", metavar="BUNDLE",
                        help="reuse a compatible bundle's packed streams and decoder, including its relay settings")
    parser.add_argument("--verify-archive", action="store_true",
                        help="with --reuse-archive-from, fully decompress and verify the reused XZ archive before writing")
    parser.add_argument("--shaderpacks", metavar="DIR",
                        help="optionally bundle shader packs listed in DIR/packs.json (none bundled by default)")
    parser.add_argument("--no-shaderpacks", action="store_true",
                        help="do not bundle any shader packs (default)")
    parser.add_argument("--relays", "--relay-file", metavar="FILE", default=None,
                        help="bake obfuscated built-in relays from FILE into the offline bundle "
                             "(default: keep staged site relays or use local relay settings)")
    parser.add_argument("--no-relays", action="store_true",
                        help="exclude all built-in relay entries, including those from the staged site")
    parser.add_argument("--mixin-cache", metavar="PATH",
                        help="embed a precomputed offline incremental Mixin cache (gzip JSON) for the stored mods")
    args = parser.parse_args()
    requested_profile = args.profile
    args.profile = args.profile or ("fast" if args.deflate_level is not None else "extreme")
    args.deflate_level = args.deflate_level or 6
    if args.zig == "zig":
        args.zig = minecraft_xz._find_zig_for_uutf(args.zig) or args.zig
    if args.no_cache:
        OFFLINE_CACHE = None
    _MINIFY_CACHE.clear()
    if args.reuse_archive_from and (args.no_relays or args.relays is not None):
        parser.error("--reuse-archive-from cannot change packed relays. Rebuild without archive reuse "
                     "when using --no-relays, --relays or --relay-file.")
    if args.no_relays and args.relays:
        parser.error("Choose either --relays or --no-relays")
    if args.list_experiments:
        print(format_experiments_help())
        return 0
    if args.no_shaderpacks:
        args.shaderpacks = None
    if args.web:
        SRC = os.path.abspath(args.web)
    version_info = _app_version_info()
    ota_variants = {} if args.ota_out else None
    try:
        pubkey = base64.b64decode(args.ota_pubkey, validate=True)
        if len(pubkey) != 32:
            parser.error("--ota-pubkey must be a base64 32-byte Ed25519 public key")
        if args.ota_out and ota_sign.public_key(ota_sign.load_signing_key(args.ota_key)) != pubkey:
            parser.error("signing key does not match --ota-pubkey")
    except (OSError, ValueError) as err:
        parser.error(str(err))
    if args.minecraft_dir:
        MC_OBJECTS = os.path.join(os.path.abspath(args.minecraft_dir), "assets", "objects")
    staged_exps = []
    shard_meta_path = os.path.join(SRC, "shard_meta.json")
    if os.path.isfile(shard_meta_path):
        try:
            sm_obj = json.loads(text(shard_meta_path))
            if isinstance(sm_obj.get("experiments"), list):
                staged_exps = [str(x) for x in sm_obj["experiments"] if x]
        except Exception:
            staged_exps = []
    try:
        cli_exps = parse_experiments(args.experiment)
        staged_parsed = parse_experiments(staged_exps) if staged_exps else ()
        audio_tags = {"super-compressed-audio", "ultra-audio", "aac-audio"}
        staged_audio_set = set(staged_parsed) & audio_tags
        staged_audio_tag = "ultra-audio" if "ultra-audio" in staged_audio_set else (
            "super-compressed-audio" if "super-compressed-audio" in staged_audio_set else (
                "aac-audio" if "aac-audio" in staged_audio_set else None
            )
        )
        cli_has_audio = bool(set(cli_exps) & audio_tags)
        merged_exps = [t for t in staged_parsed if not (cli_has_audio and t in audio_tags)] + list(cli_exps)
        experiments = parse_experiments(merged_exps) if merged_exps else ()
    except ValueError as err:
        parser.error(str(err))
    default_html_enc = "win1252" if (args.profile != "fast" or "win1252-html" in experiments) else "b64"
    html_encoding = args.encoding if args.encoding else default_html_enc
    xml_encoding = args.xml_encoding if args.xml_encoding else ("b64" if args.profile == "fast" else "xutf3")
    if experiments:
        print("experiments enabled: %s" % ", ".join(experiments), flush=True)
    parts = page_parts(relays_file=args.relays, auto_relays=(not args.no_relays), experiments=experiments)
    if args.mixin_cache:
        if not parts.get("mod_engine"):
            parser.error("--mixin-cache requires a staged site with a mod engine")
        try:
            mx_raw, mx_key, mx_rows = _load_mixin_cache_seed(args.mixin_cache)
        except ValueError as err:
            parser.error(str(err))
        parts["mixin_cache"] = mx_raw
        print("mixin cache seed: %d rows, %.2f MB (%s)" % (mx_rows, len(mx_raw) / 1e6, mx_key[:24]), flush=True)

    if args.reuse_archive_from:
        if parts.get("mod_engine"):
            parser.error("Rebuild the archive for a mod engine site to keep its startup scripts and module in sync")
        if args.variants is not None and len(args.variants) != 1:
            parser.error("--reuse-archive-from holds one archive; pass at most one --variants value")
        if args.out and len(args.formats) != 1:
            parser.error("--out requires exactly one format and one variant")
        try:
            archive = load_archive_from_bundle(args.reuse_archive_from, verify_archive=args.verify_archive, zig=args.zig)
        except ValueError as err:
            parser.error(str(err))
        if args.variants and args.variants[0] != archive["variant"]:
            parser.error("--variants does not match the reused archive")
        if experiments and experiments != archive["experiments"]:
            parser.error("--experiment or staged experiments differ from the reused archive")
        if requested_profile and requested_profile != archive["meta"].get("profile", "extreme"):
            parser.error("--profile does not match the reused archive")
        if args.prebuilt_decoder:
            archive["loader"] = base64.b64encode(load_prebuilt_decoder(args.prebuilt_decoder)).decode("ascii")
        archive_iter = [(archive["variant"], archive)]
    else:
        variants = args.variants if args.variants is not None else ["sound", "silent"]
        if args.out and (len(variants) != 1 or len(args.formats) != 1):
            parser.error("--out requires exactly one format and one variant")
        need_loader_wasm = (
            args.profile != "fast"
            or ("html" in args.formats and html_encoding == "uutf4")
            or (any(f != "html" for f in args.formats) and xml_encoding == "xutf3")
        )
        shared_cache = {}

        def assemble(variant, pool=None):
            return build_archive(VARIANTS[variant], args.xz_preset, not args.no_xz_extreme, args.zig,
                                    args.shaderpacks, prebuilt_decoder=args.prebuilt_decoder,
                                    use_ogvp=(args.profile != "fast" and not args.no_ogvp),
                                    shared_cache=shared_cache,
                                    experiments=experiments, staged_audio_tag=staged_audio_tag,
                                    relays_file=args.relays, auto_relays=(not args.no_relays),
                                    profile=args.profile, deflate_level=args.deflate_level,
                                    need_loader_wasm=need_loader_wasm, finish_pool=pool)

        if args.profile != "fast" and len(variants) > 1:
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                jobs = [(variant, assemble(variant, pool)) for variant in variants]
                archive_iter = [(variant, job.result()) for variant, job in jobs]
        else:
            archive_iter = ((variant, assemble(variant)) for variant in variants)

    if args.out:
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    else:
        os.makedirs(args.out_dir, exist_ok=True)

    for variant, archive in archive_iter:
        active_exps = experiments or tuple(archive.get("experiments") or ())
        exp_slug = format_experiment_slug(active_exps)
        for fmt in args.formats:
            if args.out:
                out = os.path.abspath(args.out)
            elif exp_slug:
                out = os.path.join(
                    args.out_dir, "minecraft-%s-offline-%s-%s.%s" % (archive["version"], variant, exp_slug, fmt))
            else:
                out = os.path.join(
                    args.out_dir, "minecraft-%s-offline-%s.%s" % (archive["version"], variant, fmt))
            document = render(fmt, parts, archive, variant, html_encoding=html_encoding,
                              xml_encoding=xml_encoding, zig=args.zig, experiments=active_exps,
                              version_info=version_info, ota_pubkey=args.ota_pubkey,
                              ota_manifest_url=args.ota_manifest_url, ota_variants=ota_variants)
            with io_utils.atomic_path(out) as tmp:
                if isinstance(document, bytes):
                    tmp.write_bytes(document)
                else:
                    tmp.write_text(document, encoding="utf-8", newline="\n")
                if fmt != "html":
                    check_xml(tmp)
            print("wrote %s (%.1f MB)" % (_display_path(out), os.path.getsize(out) / 1e6), flush=True)
    if args.ota_out:
        ota_sign.write_ota_release(args.ota_out, version_info, ota_variants, args.ota_key)
        print("wrote signed OTA release to %s" % _display_path(args.ota_out), flush=True)
    return 0

if __name__ == "__main__":
    sys.exit(main())
