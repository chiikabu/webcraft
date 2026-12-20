#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Stage the playable web folder from a vanilla client jar, the launcher's asset store and a linked engine.

    python scripts/stage_site.py --jar <.minecraft>/versions/26.3/26.3.jar \\
        --assets <.minecraft>/assets --engine <dir with classes263.wasm> --out <new dir>

Everything in the output comes from those three inputs and this repository:

  index.html, minecraft-web*.js, minecraft-web.css,       page layer (target_teavm_263/wasm-gc,
  minecraft_blobstore.js                          scripts/minecraft_blobstore.js)
  boot-logo.png, favicon.png                      drawn from the jar
  wasm-gc/classes263.wasm (+ runtime)             the engine, copied as given; it must already be
                                                  split (port263/split_huge_wasm.py)
  assets.bin.gz, assets_index.json.gz             jar assets, the launcher's title panorama, the
                                                  shader bake and WebGPU shaders (unifont zips lazy
                                                  under objects/ unless --inline-unifont)
  objects.bin.gz, objects_sha.json                boot object pack (empty by default; regional
                                                  English variants if --pack-english)
  shard_meta.json                                 sha256 of each shard; the page's cache keys
  lang_index.json, sounds_index.json,             what objects/ holds
  lazy_assets.json
  assets/minecraft/sounds.json                    sound manifest
  objects/<2>/<sha1>                              sounds, languages and lazy font zips, fetched on
                                                  demand (hard links into the launcher store)
  version.json, sounds.json, pipelines.json       not fetched by the page; scripts/make_offline.py
                                                  reads them from a staged folder

Two build steps run the game's own classes on a desktop JVM, so a JDK of the game's Java version
(26.3: Java 25) is needed, plus the launcher's version JSON and libraries. Those are looked for
next to the jar and next to the asset store; --version-json and --libraries name other places.

  * The shader bake (scripts/bake_shaders_263.py). The engine cannot draw without it.
    --shader-bake reuses the baked263.bin of an earlier run and needs no JVM.
  * The pipeline list for the WebGPU shaders, which also need naga (cargo install naga-cli).
    Without naga they are left out: WebGL2, the default, does not use them, and ?webgpu falls
    back to WebGL2.

Nothing is fetched from the network. Sounds or languages the launcher store lacks are counted,
named and left out; --download fetches them (sha1-checked) into the store from the server the
launcher uses.

The engine and page files also get .br/.gz siblings (--no-precompress skips them); a server should
send those with Content-Encoding, as serve_minecraft_web.py does, so the browser can keep the engine
in its HTTP cache and reuse its compiled code. The shards (*.bin.gz, *.json.gz) are sent as they are
(no Content-Encoding):

    python scripts/serve_minecraft_web.py --web <out> --port 8262
"""
import argparse
import concurrent.futures
import gzip
import hashlib
import json
import mmap
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
STAGE_CACHE = REPO / "build" / "stage-cache"
UGLIFY_BIN = REPO / "build" / "teavm" / "source" / "core" / "node_modules" / "uglify-js" / "bin" / "uglifyjs"
sys.path.insert(0, str(HERE))
from buildlib import io_utils, tools
import asset_pack as ap
from bake_shaders_263 import library_classpath
import encode_relays
from gen_asset_index import LAZY_UNIFONT_ASSETS, extract_lazy_assets, object_overlay, wanted
from gen_lang_index import langs_of
from gen_sound_index import download, stage
from minecraft_xz import (
    format_experiments_help, parse_experiments, ppmd7_decode, ppmd7_encode, unpack_container
)
import build_xz_decoder
import wsc05

TEMPLATES = REPO / "target_teavm_263" / "wasm-gc"
PAGE_FILES = ("index.html", "minecraft-web.css", "minecraft-web-auth-vault.js",
              "minecraft-web-net.js", "minecraft-web-shell.js", "minecraft-web-openal.js",
              "minecraft-web-touch.js", "minecraft-web-mesh.js", "minecraft-web-mesh-worker.js",
              "minecraft-web-simd-kernels.js",
              "minecraft-web-jvm-translator.js", "minecraft-web-jvm-bridge.js",
              "minecraft-web-modrinth.js", "minecraft-web-wgsl.js", "minecraft-web-updater.js")
ENGINE_FILES = ("classes263.wasm", "classes263.wasm-runtime.js")
# The engine that runs Java mods with the game (--mod-engine): its module, and what the page loads with it.
MOD_ENGINE_WASM = "classes263m.wasm"
MOD_ENGINE_PARTS = (("table", "engine-table.json"), ("classes", "engine-classes.zip"), ("mixins", "mixin-classes.zip"))
MOD_ENGINE_FABRIC = "fabric-api.jar"
MOD_ENGINE_INTERMEDIARY = "intermediary-121.pack"
MOD_ENGINE_PIN = REPO / "scripts" / "mod_engine" / "fabric_api.json"
ENGINE_PARTS_MARK = "/*ENGINE_PARTS*/null/*ENGINE_PARTS_END*/"
WGSL_TRANSLATOR_WASM = "minecraft_web_wgsl.wasm"

ENGINE_DEBUG_FILES = ("classes263.wasm-deobfuscator.wasm", "classes263.wasm.teadbg")
PIPELINE_SOURCE = REPO / "game263" / "src" / "desktop" / "java" / "net" / "minecraft" / "web263" / "WgslManifest.java"
BAKE_ASSET = "assets/minecraft/shaders/baked263.bin"
WGSL_ASSETS = "assets/minecraft/shaders/wgsl/"
SOUNDS = "minecraft/sounds/"
SOUND_MANIFEST = "minecraft/sounds.json"
PACK_META = "pack.mcmeta"

BOOT_PACK_LANGUAGE = re.compile(r"en_[a-z]+")

MAX_FUNCTION_BYTES = 7654321

class StageError(Exception):
    pass

def sha256(data):
    return io_utils.bytes_sha256(data)

def file_hash(path, kind="sha256"):
    return io_utils.file_hash(path, kind)

def find_naga(explicit=None):
    path = tools.find_naga(explicit)
    return str(Path(path).resolve()) if path else None

def find_wgsl_translator_wasm(explicit=None, engine_dir=None):
    candidates = [
        explicit,
        os.environ.get("WGSL_TRANSLATOR_WASM"),
        (Path(engine_dir) / WGSL_TRANSLATOR_WASM) if engine_dir else None,
        REPO / "build" / "wgsl-translator" / WGSL_TRANSLATOR_WASM,
        REPO / "tools" / "wgsl-translator" / "target" / "wasm32-unknown-unknown" / "release" / WGSL_TRANSLATOR_WASM,
    ]
    for cand in candidates:
        if not cand:
            continue
        path = Path(cand)
        if not path.is_file():
            continue
        try:
            with open(path, "rb") as handle:
                if handle.read(8) == b"\0asm\1\0\0\0":
                    return path.resolve()
        except OSError:
            continue
    return None

def naga_fingerprint(naga_path):
    try:
        identity = tools.tool_fingerprint(naga_path)
        ver = identity.get("version") or "%d:%d" % (identity["size"], identity["mtime"])
        return "%s:%s" % (ver, identity["sha256"][:16])
    except OSError:
        return str(naga_path)

def cache_write_bytes(path, data):
    try:
        io_utils.write_bytes_atomic(path, data)
    except OSError:
        pass

def cache_copy_in(src, dst):
    try:
        io_utils.copy_file_atomic(src, dst)
    except OSError:
        pass

def minify_json_bytes(data):
    try:
        parsed = json.loads(data.decode("utf-8"))
        minified = json.dumps(parsed, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        return minified if len(minified) < len(data) else data
    except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
        return data

def minify_json_assets(files):
    saved = 0
    count = 0
    for name in list(files):
        low = name.lower()
        if not (low.endswith(".json") or low.endswith(".mcmeta")):
            continue
        raw = files[name]
        out = minify_json_bytes(raw)
        if len(out) < len(raw):
            saved += len(raw) - len(out)
            count += 1
            files[name] = out
    return count, saved

def minify_wgsl_bytes(data):
    try:
        s = data.decode("utf-8")
        s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
        s = re.sub(r"//[^\n]*", "", s)
        lines = [re.sub(r"[ \t]+", " ", l.strip()) for l in s.splitlines()]
        out = ("\n".join(l for l in lines if l)).encode("utf-8")
        return out if out and len(out) < len(data) else data
    except Exception:
        return data

def strip_png_ancillary(data):
    return io_utils.strip_png_ancillary(data)

def optimize_lossless_assets(files):
    wgsl_saved = 0
    png_saved = 0
    for name in list(files):
        low = name.lower()
        raw = files[name]
        if low.endswith(".wgsl"):
            out = minify_wgsl_bytes(raw)
            if len(out) < len(raw):
                wgsl_saved += len(raw) - len(out)
                files[name] = out
        elif low.endswith(".png"):
            out = strip_png_ancillary(raw)
            if len(out) < len(raw):
                png_saved += len(raw) - len(out)
                files[name] = out
    return wgsl_saved, png_saved

def apply_compact_textures(files):
    """Opt-in --experiment compact-textures: 512x512 quantized PNG panoramas + 64-color large UI/painting PNGs."""
    from io import BytesIO
    from PIL import Image
    saved = 0
    count = 0
    for name in list(files):
        low = name.lower()
        if not low.endswith(".png"):
            continue
        if "/font/" in low or "/colormap/" in low:
            continue
        raw = files[name]
        is_pano = "textures/gui/title/background/panorama_" in low
        if not is_pano and len(raw) < 16384:
            continue
        try:
            im = Image.open(BytesIO(raw))
            if is_pano:
                im = im.convert("RGB")
                if im.width > 512 or im.height > 512:
                    im = im.resize((min(512, im.width), min(512, im.height)), Image.LANCZOS)
                q = im.quantize(colors=128, method=Image.Quantize.FASTOCTREE)
            else:
                if im.mode == "P":
                    im = im.convert("RGBA")
                if im.mode in ("RGBA", "LA"):
                    q = im.convert("RGBA").quantize(colors=64, method=Image.Quantize.FASTOCTREE)
                else:
                    q = im.convert("RGB").quantize(colors=64, method=Image.Quantize.FASTOCTREE)
            buf = BytesIO()
            q.save(buf, format="PNG", optimize=True)
            cand = strip_png_ancillary(buf.getvalue())
            if len(cand) < len(raw):
                saved += len(raw) - len(cand)
                count += 1
                files[name] = cand
        except Exception:
            continue
    return count, saved

def find_ffmpeg():
    exe = "ffmpeg.exe" if os.name == "nt" else "ffmpeg"
    path = tools.find_tool("FFMPEG", "ffmpeg", [Path.home() / ".local" / "bin" / exe])
    return str(Path(path).resolve()) if path else None

def find_zig():
    exe = "zig.exe" if os.name == "nt" else "zig"
    path = tools.find_tool("ZIG", "zig", [Path.home() / "Tools" / "zig-0.16.0" / exe])
    return str(Path(path).resolve()) if path else "zig"

def _asset_pack_tag():
    h = hashlib.sha256(b"av2-limg06-v2:")
    for name in ("asset_pack.py", "limg04.c", "limg05.c", "limg06.c", "uhex03.c"):
        p = HERE / name
        if p.is_file():
            h.update(name.encode("ascii"))
            h.update(p.read_bytes())
    return h.hexdigest()[:16]

def _build_xz_loader_wasm_cached(zig_bin, use_cache=True):
    h = hashlib.sha256()
    for name in ("build_xz_decoder.py", "xz_decoder.c", "uutf4.c", "ppmd7.c"):
        p = HERE / name
        if p.is_file():
            h.update(name.encode("ascii"))
            h.update(p.read_bytes())
    key = h.hexdigest()[:20]
    cpath = STAGE_CACHE / ("site-xz-loader-%s.wasm" % key)
    if use_cache and cpath.is_file():
        data = cpath.read_bytes()
        if data[:4] == b"\x00asm":
            return data
    data = build_xz_decoder.build(zig_bin)
    if data[:4] != b"\x00asm":
        raise StageError("built xz_loader.wasm has invalid magic")
    if use_cache:
        cache_write_bytes(cpath, data)
    return data

def _build_engine_wsc05_cached(wasm_bytes, zig_bin, use_cache=True):
    wasm_sha = sha256(wasm_bytes)
    h = hashlib.sha256(wasm_sha.encode("ascii"))
    for name in ("wsc05.py", "wsc04.py", "ppmd7.c"):
        p = HERE / name
        if p.is_file():
            h.update(p.read_bytes())
    cpath = STAGE_CACHE / ("site-wsc05-%s-%s.wsc05" % (wasm_sha[:16], h.hexdigest()[:12]))
    if use_cache and cpath.is_file():
        data = cpath.read_bytes()
        if len(data) >= 16 and data[:8] == b"MCXC001\x00":
            return data, wasm_sha
    enc_cb = lambda d, o, m: ppmd7_encode(d, order=o, mem_mb=m, zig=zig_bin)
    dec_cb = lambda c, n, o, m: ppmd7_decode(c, n, order=o, mem_mb=m, zig=zig_bin)
    flat, parts, pnames = wsc05.pack_wsc05_parts(wasm_bytes, ppmd_encode=enc_cb, ppmd_decode=dec_cb)
    if flat is None:
        return b"", wasm_sha
    mcxz_hdr = b"MCXZ001\x00" + struct.pack("<IHHII", 1, 5, 0, 29, len(flat)) + b"wsc05"
    specs = wsc05.wsc05_multiblock_specs(parts, ppmd_names=pnames, prefix=mcxz_hdr)
    xz_bytes = wsc05.build_multiblock_xz(specs, preset=9, extreme=True, dict_mib=64, max_workers=6)
    raw_len = len(mcxz_hdr) + len(flat)
    packed = b"MCXC001\x00" + struct.pack("<II", raw_len, len(xz_bytes)) + xz_bytes
    if wsc05.unpack_wsc05(unpack_container(packed)["wsc05"], ppmd_decode=dec_cb) != wasm_bytes:
        raise StageError("site WSC05 engine round-trip verification failed")
    if use_cache:
        cache_write_bytes(cpath, packed)
    print("engine_wsc05: %.2f MB raw -> %.2f MB WSC05+PPMd7" % (len(wasm_bytes) / 1e6, len(packed) / 1e6), flush=True)
    return packed, wasm_sha

def _build_wsc05_loader_js(node_bin, work, do_minify=True, use_cache=True):
    src = (HERE / "minecraft_xz_loader.js").read_text(encoding="utf-8")
    src = re.sub(r"/\*\s*LEGACY_DECODERS_START\s*\*/.*?/\*\s*LEGACY_DECODERS_END\s*\*/", "", src, flags=re.S)
    src = re.sub(r"/\*\s*LEGACY_WSC01_START\s*\*/.*?/\*\s*LEGACY_WSC01_END\s*\*/", "", src, flags=re.S)
    combined = (src + "\n" + wsc05.get_wsc05_js_unpacker(minified=True)).encode("utf-8")
    if do_minify:
        wdir = work / "wscmin"
        wdir.mkdir(exist_ok=True)
        _, minified, _ = _minify_js_one(node_bin, UGLIFY_BIN, "wsc05_loader.js", combined, wdir, use_cache)
        return minified
    return combined

def reencode_sfx_for_experiment(sounds, store, out, audio_mode, use_cache=True):
    """Opt-in --experiment super-compressed-audio / ultra-audio / aac-audio: transcode SFX with disk cache."""
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        raise StageError("ffmpeg not found (required for --experiment %s; install ffmpeg or set FFMPEG)" % audio_mode)
    if audio_mode == "ultra-audio":
        profile = "opus8k-voip-webm"
        ext = ".webm"
        ff_args = ["-c:a", "libopus", "-ac", "1", "-b:a", "8k", "-vbr", "on",
                   "-compression_level", "10", "-application", "voip", "-f", "webm"]
        valid_fn = lambda d: d[:4] == b"\x1a\x45\xdf\xa3"
    elif audio_mode == "aac-audio":
        profile = "aac24k-m4a"
        ext = ".m4a"
        ff_args = ["-c:a", "aac", "-ac", "1", "-b:a", "24k", "-movflags", "+faststart", "-f", "ipod"]
        valid_fn = lambda d: len(d) >= 8 and d[4:8] == b"ftyp"
    else:
        profile = "opus16k-audio-webm"
        ext = ".webm"
        ff_args = ["-c:a", "libopus", "-ac", "1", "-b:a", "16k", "-vbr", "on",
                   "-compression_level", "10", "-application", "audio", "-f", "webm"]
        valid_fn = lambda d: d[:4] == b"\x1a\x45\xdf\xa3"
    cache_dir = STAGE_CACHE / ("exp-audio-" + profile)
    if use_cache:
        cache_dir.mkdir(parents=True, exist_ok=True)
    sfx_shas = sorted({sha for name, sha in sounds.items() if "/music/" not in name and "/records/" not in name})
    orig_total = 0
    new_total = 0
    sha_remap = {}

    def transcode_one(sha):
        src = store / "objects" / sha[:2] / sha
        if not src.is_file():
            return sha, None, 0, 0
        osz = src.stat().st_size
        cfile = cache_dir / (sha + ext)
        if use_cache and cfile.is_file():
            data = cfile.read_bytes()
            if valid_fn(data):
                return sha, data, osz, len(data)
        with tempfile.NamedTemporaryFile(suffix=ext, delete=False) as tf:
            tmp_p = tf.name
        try:
            proc = subprocess.run(
                [ffmpeg, "-y", "-v", "error", "-i", str(src), "-vn", "-sn", "-map_metadata", "-1", *ff_args, tmp_p],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
            )
            if proc.returncode != 0 or not os.path.isfile(tmp_p):
                return sha, None, osz, osz
            data = Path(tmp_p).read_bytes()
            if not valid_fn(data):
                return sha, None, osz, osz
            if use_cache:
                cache_write_bytes(cfile, data)
            return sha, data, osz, len(data)
        finally:
            try:
                os.unlink(tmp_p)
            except OSError:
                pass

    workers = max(2, min(os.cpu_count() or 4, 8))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        for old_sha, data, osz, nsz in pool.map(transcode_one, sfx_shas):
            orig_total += osz
            if data is not None:
                new_sha = hashlib.sha1(data).hexdigest()
                dst = out / "objects" / new_sha[:2] / new_sha
                dst.parent.mkdir(parents=True, exist_ok=True)
                if not dst.is_file():
                    dst.write_bytes(data)
                sha_remap[old_sha] = new_sha
                new_total += nsz
            else:
                new_total += osz
    new_sounds = {name: sha_remap.get(sha, sha) for name, sha in sounds.items()}
    print("exp audio: %s (%d SFX, %.1f MB -> %.1f MB, -%.1f%%)" % (
        audio_mode, len(sha_remap), orig_total / 1e6, new_total / 1e6,
        100.0 * (1.0 - new_total / max(1, orig_total))), flush=True)
    return new_sounds, set(sha_remap.values()), new_total

def compact_json(value):
    return io_utils.json_bytes(value)

def gz(data, use_cache=True):
    if len(data) >= 1000000:
        from serve_minecraft_web import gzip_best, _find_7z
        if _find_7z():
            cpath = (STAGE_CACHE / ("gz7z15-%s.gz" % sha256(data)[:24])) if use_cache else None
            if cpath and cpath.is_file():
                return cpath.read_bytes()
            out = gzip_best(data)
            if cpath:
                cache_write_bytes(cpath, out)
            return out
    return gzip.compress(data, 9, mtime=0)

def br_cached(data, quality=11, use_cache=True):
    try:
        import brotli
    except ImportError:
        return None
    cpath = (STAGE_CACHE / ("br%d-%s.br" % (quality, sha256(data)[:24]))) if use_cache else None
    if cpath and cpath.is_file():
        return cpath.read_bytes()
    out = brotli.compress(data, quality=quality, lgwin=24)
    if cpath:
        cache_write_bytes(cpath, out)
    return out

def megabytes(count):
    return "%.1f MB" % (count / 1e6)

def some(names, limit=4):
    return ", ".join(names[:limit]) + (", ..." if len(names) > limit else "")

def run(command, what, cwd=None):
    result = subprocess.run(command, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace")
    if result.returncode:
        raise StageError("%s failed:\n%s" % (what, result.stdout[-4000:]))
    return result.stdout

def launcher_metadata(args):
    path = args.version_json or args.jar.with_suffix(".json")
    if not path.is_file():
        if args.version_json:
            raise StageError("version JSON not found: %s" % path)
        return None, path
    meta = json.loads(path.read_text(encoding="utf-8"))
    if "inheritsFrom" in meta:
        raise StageError("%s is a mod loader profile; pass the vanilla version JSON" % path)
    return meta, path

def find_asset_index(args, meta):
    indexes = args.assets / "indexes"
    name = args.asset_index or (meta or {}).get("assetIndex", {}).get("id")
    if name:
        path = Path(name) if name.endswith(".json") else indexes / (name + ".json")
        if not path.is_file():
            raise StageError("asset index not found: %s (start this version once in the launcher)" % path)
        return path
    found = sorted(indexes.glob("*.json"))
    if len(found) != 1:
        raise StageError("cannot tell which of the %d asset indexes in %s belongs to this jar; "
                         "pass --asset-index or --version-json" % (len(found), indexes))
    return found[0]

def find_jdk(args, meta, meta_path, needed):
    java = tools.resolve_java_tool(explicit=args.java)
    if not java:
        return None, "no java found"
    java = Path(java)
    if not java.with_name("javac" + java.suffix).is_file():
        return None, "%s is not a JDK (no javac next to it)" % java
    version = subprocess.run([str(java), "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    major = re.search(r'version "(\d+)', version.stdout)
    if not major or int(major.group(1)) < needed:
        return None, "%s is Java %s" % (java, major.group(1) if major else "?")
    if not meta:
        return None, "no launcher version JSON at %s" % meta_path
    if not args.libraries.is_dir():
        return None, "no launcher libraries at %s" % args.libraries
    return java, None

def uleb(data, at):
    value = shift = 0
    while True:
        byte = data[at]
        at += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value, at
        shift += 7

def check_engine(folder):
    for name in ENGINE_FILES:
        if not (folder / name).is_file():
            raise StageError("engine file missing: %s" % (folder / name))
    if b"callInFiber" not in (folder / ENGINE_FILES[1]).read_bytes():
        raise StageError("%s is unpatched: the link did not finish (patchWasmGCRuntime)" % ENGINE_FILES[1])
    not_wasm = StageError("%s is not a WebAssembly module (is a link running?)" % ENGINE_FILES[0])
    if (folder / ENGINE_FILES[0]).stat().st_size < 8:
        raise not_wasm
    largest = 0
    with open(folder / ENGINE_FILES[0], "rb") as handle, \
            mmap.mmap(handle.fileno(), 0, access=mmap.ACCESS_READ) as data:
        if data[:8] != b"\0asm\1\0\0\0":
            raise not_wasm
        at = 8
        while at < len(data):
            section = data[at]
            size, at = uleb(data, at + 1)
            if section == 10:
                count, body = uleb(data, at)
                for _ in range(count):
                    length, body = uleb(data, body)
                    largest = max(largest, length)
                    body += length
            at += size
    if largest > MAX_FUNCTION_BYTES:
        raise StageError("%s is not split: its largest function is %d bytes and browsers stop at %d. "
                         "Run port263/split_huge_wasm.py on it first." % (ENGINE_FILES[0], largest, MAX_FUNCTION_BYTES))

def jar_assets(jar, index_path, store):
    entries = sorted((e for e in jar.infolist() if not e.is_dir() and wanted(e.filename)), key=lambda e: e.filename)
    try:
        overlay = object_overlay(jar, str(index_path), str(store / "objects"))
    except (OSError, ValueError) as error:
        raise StageError("the launcher store lacks files the asset bundle needs (title panorama, unifont): %s\n"
                         "Start this version once in the launcher, or re-run with --download." % error)
    files = {e.filename: overlay[e.filename] if e.filename in overlay else jar.read(e) for e in entries}
    files.update((name, overlay[name]) for name in sorted(overlay) if name not in files and wanted(name))
    return files

def bake_shaders(args, java, meta_path, work):
    out = work / "baked263.bin"

    log = run([sys.executable, str(HERE / "bake_shaders_263.py"), "--jar", str(args.jar),
               "--version-json", str(meta_path), "--libraries", str(args.libraries),
               "--java", str(java), "--output", str(out)], "shader bake", cwd=work)
    for line in log.splitlines():
        if line.startswith("[bake] pipelines"):
            print("shader bake: " + line[len("[bake] "):])
    return out.read_bytes()

def pipeline_list(args, java, meta_path, work):
    out = work / "pipelines.json"
    classpath = os.pathsep.join([str(args.jar)] + library_classpath(str(meta_path), str(args.libraries)))
    run([str(java), "-Xmx512m", "--class-path", classpath, str(PIPELINE_SOURCE), str(out)],
        "pipeline list (WgslManifest)", cwd=work)
    return out.read_bytes()

def _wgsl_cache_key(jar_sha1, manifest_sha, naga):
    files = (HERE / "webgpu_generate_wgsl.py", HERE / "webgpu_shader_audit.py")
    digests = [file_hash(path) if path.is_file() else "none" for path in files]
    return sha256(":".join([jar_sha1, manifest_sha, *digests, naga_fingerprint(naga)]).encode())[:24]

def wgsl_modules(files, pipelines, naga, work):
    from webgpu_generate_wgsl import generate
    shaders = work / "assets" / "minecraft" / "shaders"
    for name, data in files.items():
        if name.startswith(("assets/minecraft/shaders/", "assets/minecraft/post_effect/")):
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    out = shaders / "wgsl"
    renderpearl = any(p.get("backend") == "renderpearl" for p in json.loads(pipelines))
    try:
        generate(shaders, out, Path(naga), work / "pipelines.json", emit_locations=renderpearl)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        raise StageError("WebGPU shader translation failed: %s" % error)
    return {WGSL_ASSETS + path.relative_to(out).as_posix(): path.read_bytes()
            for path in sorted(out.rglob("*")) if path.is_file()}

def bundle(entries):
    index, parts, offset = {}, [], 0
    for name, data in entries:
        index[name] = [offset, len(data)]
        parts.append(data)
        offset += len(data)
    return b"".join(parts), index

def bundle_compact(entries):
    index, parts = {}, []
    for name, data in sorted(entries, key=lambda kv: kv[0]):
        index[name] = len(data)
        parts.append(data)
    return b"".join(parts), index

def intact(store, objects, name, verify=False):
    entry = objects.get(name)
    if not entry:
        return None
    digest = entry["hash"]
    path = store / "objects" / digest[:2] / digest
    try:
        st = path.stat()
    except OSError:
        return None
    if st.st_size != entry["size"]:
        return None
    if verify:
        try:
            data = path.read_bytes()
        except OSError:
            return None
        if len(data) != entry["size"] or hashlib.sha1(data).hexdigest() != digest:
            return None
    return path

def split_present(store, objects, names, verify=False):
    present, missing = [], []
    for name in sorted(names):
        (present if intact(store, objects, name, verify=verify) else missing).append(name)
    return present, missing

def selected(args, objects):
    codes = {"minecraft/lang/%s.json" % code: code for code in langs_of(objects)
             if args.languages == "all" or BOOT_PACK_LANGUAGE.fullmatch(code)}
    sounds = [name for name in objects if name.startswith(SOUNDS)] if args.sounds == "all" else []
    return codes, sounds

def launcher_content(args, objects, notes):
    store = args.assets
    verify = bool(getattr(args, "verify_objects", False))
    codes, names = selected(args, objects)
    listing = {}
    pack_meta = intact(store, objects, PACK_META, verify=verify)
    if pack_meta:
        listing = json.loads(pack_meta.read_text(encoding="utf-8")).get("language", {})
    else:
        notes.append("%s is not in the launcher store: English (US) only" % PACK_META)
        codes = {}
    present, missing = split_present(store, objects, codes, verify=verify)
    if missing:
        notes.append("%d languages missing or damaged in the launcher store, left out: %s"
                     % (len(missing), some([codes[name] for name in missing])))
    languages = {codes[name]: objects[name]["hash"] for name in present}
    listing = {code: entry for code, entry in listing.items() if code == "en_us" or code in languages}

    manifest = intact(store, objects, SOUND_MANIFEST, verify=verify)
    if names and not manifest:
        notes.append("%s is not in the launcher store: no sounds" % SOUND_MANIFEST)
        names = []
    present, lost = split_present(store, objects, names, verify=verify)
    if lost:
        notes.append("%d of %d sounds missing or damaged in the launcher store, left out: %s"
                     % (len(lost), len(names), some(lost)))
    sounds = {name: objects[name]["hash"] for name in present}
    if sounds:
        sound_manifest = minify_json_bytes(manifest.read_bytes())
    else:

        events = json.loads(manifest.read_text(encoding="utf-8")) if manifest else {}
        for event in events.values():
            event["sounds"] = []
        sound_manifest = compact_json(events)
    if missing or lost:
        notes.append("what is still left out is damaged in the store: delete those objects there and re-run"
                     if args.download else "--download fetches what the launcher store lacks")
    return languages, listing, sounds, sound_manifest

def _save_lossless_png(im, dest):
    """Save RGBA/RGB Pillow image as smallest exact lossless PNG (PLTE+tRNS when <=256 unique RGBA colors)."""
    from io import BytesIO
    buf = BytesIO()
    im.save(buf, format="PNG", optimize=True)
    best = strip_png_ancillary(buf.getvalue())
    try:
        rgba = im.convert("RGBA")
        w, h = rgba.size
        raw = rgba.tobytes()
        colors = {}
        idxs = bytearray(w * h)
        ok = True
        for i in range(w * h):
            px = raw[i * 4:i * 4 + 4]
            idx = colors.get(px)
            if idx is None:
                idx = len(colors)
                if idx >= 256:
                    ok = False
                    break
                colors[px] = idx
            idxs[i] = idx
        if ok and colors:
            # Sort palette by alpha ascending so opaque entries omit trailing 0xFF in tRNS.
            ordered = sorted(colors.keys(), key=lambda px: (px[3], px[0], px[1], px[2]))
            remap = [0] * len(ordered)
            for new_i, px in enumerate(ordered):
                remap[colors[px]] = new_i
            scan = bytearray(h * (w + 1))
            src_i = 0
            dst_i = 0
            for _ in range(h):
                scan[dst_i] = 0
                dst_i += 1
                for _ in range(w):
                    scan[dst_i] = remap[idxs[src_i]]
                    src_i += 1
                    dst_i += 1
            plte = b"".join(px[:3] for px in ordered)
            alphas = bytes(px[3] for px in ordered)
            trns_end = len(alphas)
            while trns_end > 0 and alphas[trns_end - 1] == 255:
                trns_end -= 1
            trns = alphas[:trns_end]
            def _ch(t, d):
                return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
            ihdr = struct.pack(">IIBBBBB", w, h, 8, 3, 0, 0, 0)
            idat = zlib.compress(bytes(scan), level=9)
            cand = (b"\x89PNG\r\n\x1a\n" + _ch(b"IHDR", ihdr) + _ch(b"PLTE", plte)
                    + (_ch(b"tRNS", trns) if trns else b"") + _ch(b"IDAT", idat) + _ch(b"IEND", b""))
            if len(cand) < len(best):
                best = cand
    except Exception:
        pass
    dest.write_bytes(best)

def page_images(jar, out):
    from io import BytesIO
    from PIL import Image
    studio = Image.open(BytesIO(jar.read("assets/minecraft/textures/gui/title/mojangstudios.png"))).convert("RGBA")
    half = studio.height // 2
    logo = Image.new("RGBA", (studio.width * 2, half), (0, 0, 0, 0))
    logo.paste(studio.crop((0, 0, studio.width, half)), (0, 0))
    logo.paste(studio.crop((0, half, studio.width, studio.height)), (studio.width, 0))
    _save_lossless_png(logo, out / "boot-logo.png")
    grass = Image.open(BytesIO(jar.read("assets/minecraft/textures/block/grass_block_side.png"))).convert("RGBA")
    _save_lossless_png(grass.resize((192, 192), Image.NEAREST), out / "favicon.png")

def _minify_js_one(node_bin, uglify_bin, name, raw_bytes, work_dir, use_cache=True, reserved=None):
    try:
        from asset_pack import js_minify_args_for
        opt_args = js_minify_args_for(name, reserved=reserved)
    except Exception:
        opt_args = ["-c", "directives=false,reduce_vars=false,collapse_vars=false,unused=false"] if reserved else ["-c", "directives=false", "-m"]
    cache_tag = ("|" + " ".join(opt_args) + ("-" + ",".join(reserved) if reserved else "")).encode("utf-8")
    cache_path = STAGE_CACHE / ("js-v2-%s.min.js" % sha256(raw_bytes + cache_tag)[:24]) if use_cache else None
    had_strict = (b'"use strict"' in raw_bytes) or (b"'use strict'" in raw_bytes)
    if cache_path and cache_path.is_file():
        cached = cache_path.read_bytes()
        if cached and len(cached) < len(raw_bytes) and (not had_strict or b'"use strict"' in cached or b"'use strict'" in cached):
            return name, cached, True
    src_path = work_dir / ("in_" + name)
    out_path = work_dir / ("out_" + name)
    try:
        src_path.write_bytes(raw_bytes)
        proc = subprocess.run(
            [node_bin, str(uglify_bin), str(src_path), *opt_args,
             "-b", "beautify=false,inline_script=true", "-o", str(out_path)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=180,
        )
        if proc.returncode != 0 or not out_path.is_file():
            return name, raw_bytes, False
        minified = out_path.read_bytes()
        if not minified or len(minified) >= len(raw_bytes):
            return name, raw_bytes, False
        if had_strict and b'"use strict"' not in minified and b"'use strict'" not in minified:
            return name, raw_bytes, False
        if re.search(rb"</script|<!--|\]\]>", minified, re.I):
            return name, raw_bytes, False
        chk = subprocess.run([node_bin, "--check", str(out_path)],
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
        if chk.returncode != 0:
            return name, raw_bytes, False
        if cache_path:
            cache_write_bytes(cache_path, minified)
        return name, minified, True
    except (OSError, subprocess.SubprocessError):
        return name, raw_bytes, False

def _apply_relays_to_net_js(args, data):
    src = data.decode("utf-8")
    relays_arg = getattr(args, "relays", None)
    no_relays = getattr(args, "no_relays", False)
    if no_relays:
        if relays_arg:
            raise StageError("Choose either --relays or --no-relays")
        if encode_relays.count_relays(src):
            return encode_relays.patch_source(src, []).encode("utf-8"), 0, "", True
        return data, 0, "", False
    if relays_arg:
        rpath = Path(relays_arg)
        if not rpath.is_file():
            raise StageError("relays file not found: %s" % rpath)
        entries = encode_relays.load_file(str(rpath))
        if not entries:
            raise StageError("no relays found in %s" % rpath)
        patched = encode_relays.patch_source(src, entries)
        return patched.encode("utf-8"), len(entries), str(rpath), True
    existing = encode_relays.count_relays(src)
    if existing > 0:
        return data, existing, "minecraft-web-net.js", False
    entries, filename = encode_relays.local_entries(REPO)
    if entries:
        patched = encode_relays.patch_source(src, entries)
        return patched.encode("utf-8"), len(entries), filename, True
    return data, 0, "", False

def _minify_css_bytes(data):
    try:
        css = data.decode("utf-8")
        if "</style" in css.lower() or "]]>" in css:
            return data
        out = re.sub(r"/\*.*?\*/", "", css, flags=re.S)
        out = re.sub(r"\s+", " ", out)
        out = re.sub(r"\s*([{};,])\s*", r"\1", out)
        out = re.sub(r":\s+", ":", out)
        out = out.replace(";}", "}").strip()
        if not out or "</style" in out.lower() or "]]>" in out:
            return data
        return out.encode("utf-8")
    except Exception:
        return data

def stage_class_pack(args, out, work):
    """mc-classes.zip.gz: the vanilla and library classes the mod translator loads when a mod touches
    a class the bridge has no facade for, or a member a facade lacks (scripts/mc_class_pack.py).
    Gzipped here because static hosts do not compress zips; the page inflates it with
    DecompressionStream and a worker's translator inflates it itself."""
    sys.path.insert(0, str(HERE))
    import mc_class_pack
    from serve_minecraft_web import gzip_best
    meta_path = args.version_json or args.jar.with_suffix(".json")
    lib_jars = mc_class_pack.library_jars(str(meta_path), str(args.libraries)) if meta_path.is_file() else []
    names = mc_class_pack.pack_names(with_libs=bool(lib_jars))
    stored = Path(work) / "mc-classes.zip"
    count, size = mc_class_pack.build(str(args.jar), str(stored), names, lib_jars=lib_jars)
    packed = gzip_best(stored.read_bytes())
    (out / "mc-classes.zip.gz").write_bytes(packed)
    print("class pack: %d classes from the client jar and %d library jar(s), %s (%s gzipped)" % (
        count, len(lib_jars), megabytes(size), megabytes(len(packed))))


def stage_mod_engine(args, out):
    """The engine that runs Java mods together with the game, when --mod-engine names its folder: the
    module goes next to the plain one, and engine/ gets the table of what mods may call, the classes
    mods are run against and the Mixin library, gzipped here because static hosts do not compress
    them (the page unpacks them itself), plus the Fabric API the page adds for mods that ask for it
    without bringing it. Returns the addresses for index.html, or None on a site without it."""
    folder = getattr(args, "mod_engine", None)
    if not folder:
        return None
    for name in (MOD_ENGINE_WASM,) + tuple(n for _, n in MOD_ENGINE_PARTS):
        if not (folder / name).is_file():
            raise StageError("--mod-engine: %s is missing in %s" % (name, folder))
    sys.path.insert(0, str(HERE))
    from serve_minecraft_web import gzip_best
    from mod_engine import class_pack
    use_cache = not getattr(args, "no_cache", False)
    wasm = (folder / MOD_ENGINE_WASM).read_bytes()
    if wasm[:4] != b"\0asm":
        raise StageError("%s is not a WebAssembly module (is a link running?)" % MOD_ENGINE_WASM)
    # A new class or mixin pack can accompany unchanged WebAssembly. Include
    # both hashes in each pack address so browsers won't reuse a stale pack.
    tag = sha256(wasm)[:12]
    (out / "wasm-gc").mkdir(exist_ok=True)
    (out / "wasm-gc" / MOD_ENGINE_WASM).write_bytes(wasm)
    engine = out / "engine"
    engine.mkdir(exist_ok=True)
    parts = {"wasm": "wasm-gc/%s?v=%s" % (MOD_ENGINE_WASM, tag), "runtime": "wasm-gc/" + ENGINE_FILES[1],
             "simd": "minecraft-web-simd-kernels.js", "translator": "minecraft-web-jvm-translator.js",
             "bridge": "minecraft-web-jvm-bridge.js", "sizes": {}}
    sizes = []
    for key, name in MOD_ENGINE_PARTS:
        data = (folder / name).read_bytes()
        digest = sha256(data)
        # Keep prepare.py's ordinary ZIP archives. Only the staged downloads
        # share class constants. Cache by source bytes and format version.
        classes = key in ("classes", "mixins")
        variant = "wcp%d-" % class_pack.MAGIC[-1] if classes else ""
        cpath = (STAGE_CACHE / ("modengine-%s%s.gz" % (variant, digest[:24]))) if use_cache else None
        if cpath is not None and cpath.is_file():
            packed = cpath.read_bytes()
        else:
            if classes:
                data = class_pack.pack(data)
            packed = gzip_best(data)
            if cpath is not None:
                cache_write_bytes(cpath, packed)
        if classes:
            name = Path(name).with_suffix(".wcp").name
            digest = sha256(packed)
        (engine / (name + ".gz")).write_bytes(packed)
        parts[key] = "engine/%s.gz?v=%s-%s" % (name, tag, digest[:12])
        expanded = int.from_bytes(packed[-4:], "little")
        parts["sizes"][key] = expanded
        sizes.append("%s %s (%s gzipped)" % (name, megabytes(expanded), megabytes(len(packed))))
    fabric = folder / MOD_ENGINE_FABRIC
    if fabric.is_file():
        data = fabric.read_bytes()
        if MOD_ENGINE_PIN.is_file():
            pin = json.loads(MOD_ENGINE_PIN.read_text(encoding="utf-8"))
            if hashlib.sha512(data).hexdigest() != pin.get("sha512"):
                raise StageError("%s is not the Fabric API that %s names" % (fabric, MOD_ENGINE_PIN.name))
        (engine / MOD_ENGINE_FABRIC).write_bytes(data)
        parts["fabric"] = "engine/%s?v=%s" % (MOD_ENGINE_FABRIC, sha256(data)[:12])
    intermediary = folder / MOD_ENGINE_INTERMEDIARY
    if intermediary.is_file():
        idata = intermediary.read_bytes()
        (engine / MOD_ENGINE_INTERMEDIARY).write_bytes(idata)
        parts["intermediary"] = "engine/%s?v=%s" % (MOD_ENGINE_INTERMEDIARY, sha256(idata)[:12])
        sizes.append("%s %s" % (MOD_ENGINE_FABRIC, megabytes(len(data))))
    print("mod engine: %s %s; %s" % (MOD_ENGINE_WASM, megabytes(len(wasm)), "; ".join(sizes)))
    return parts


def stage_page(args, jar, out, work):
    sources = [(TEMPLATES / name, name) for name in PAGE_FILES]
    sources.append((HERE / "minecraft_blobstore.js", "minecraft_blobstore.js"))
    node_bin = shutil.which("node")
    minify_enabled = not getattr(args, "no_minify", False)
    do_minify = minify_enabled and bool(node_bin) and UGLIFY_BIN.is_file()
    use_cache = not getattr(args, "no_cache", False)
    js_jobs = []
    relay_info = (0, "")
    for source, name in sources:
        data = source.read_bytes().replace(b"\r\n", b"\n")
        file_cache = use_cache
        if name == "minecraft-web-net.js":
            data, rcount, rsrc, freshly_encoded = _apply_relays_to_net_js(args, data)
            relay_info = (rcount, rsrc)
            if freshly_encoded or rcount > 0:
                file_cache = False
        if do_minify and name.endswith(".js"):
            js_jobs.append((name, data, file_cache))
        elif minify_enabled and name.endswith(".css"):
            (out / name).write_bytes(_minify_css_bytes(data))
        else:
            (out / name).write_bytes(data)
    if js_jobs:
        min_work = work / "jsmin"
        min_work.mkdir(exist_ok=True)
        raw_total = sum(len(d) for _, d, _ in js_jobs)
        min_total = 0
        min_ok = 0
        workers = min(len(js_jobs), max(2, min(os.cpu_count() or 4, 6)))
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            futs = [pool.submit(_minify_js_one, node_bin, UGLIFY_BIN, name, data, min_work, fcache)
                    for name, data, fcache in js_jobs]
            for fut in futs:
                name, result, ok = fut.result()
                (out / name).write_bytes(result)
                min_total += len(result)
                if ok:
                    min_ok += 1
        print("js minify: %d/%d files, %.2f MB -> %.2f MB (-%.1f%%)" % (
            min_ok, len(js_jobs), raw_total / 1e6, min_total / 1e6,
            100.0 * (1.0 - min_total / max(1, raw_total))))
    try:
        page_images(jar, out)
    except ImportError as error:
        raise StageError("the boot logo and favicon need Pillow (pip install pillow): %s" % error)
    engine = out / "wasm-gc"
    engine.mkdir(exist_ok=True)
    for name in ENGINE_FILES + ENGINE_DEBUG_FILES:
        if (args.engine / name).is_file():
            if do_minify and name == ENGINE_FILES[1]:
                rt_work = work / "rtmin"
                rt_work.mkdir(exist_ok=True)
                _, rt_min, _ = _minify_js_one(node_bin, UGLIFY_BIN, name, (args.engine / name).read_bytes(), rt_work, use_cache)
                (engine / name).write_bytes(rt_min)
            else:
                shutil.copyfile(args.engine / name, engine / name)
    wgsl_wasm = find_wgsl_translator_wasm(getattr(args, "wgsl_translator_wasm", None), args.engine)
    if wgsl_wasm:
        shutil.copyfile(wgsl_wasm, engine / WGSL_TRANSLATOR_WASM)
    want_wsc = bool(getattr(args, "wsc", False) or getattr(args, "profile", "fast") == "extreme")
    want_extreme_assets = bool(getattr(args, "extreme_assets", False) or getattr(args, "profile", "fast") == "extreme")
    if want_wsc or want_extreme_assets:
        zig_bin = find_zig()
        if want_extreme_assets:
            (out / "asset_pack.js").write_bytes(ap.get_js_decoder_source(minify=minify_enabled).encode("utf-8"))
            (engine / "limg04_decoder.wasm").write_bytes(ap.get_limg04_decoder_wasm(zig=zig_bin))
            (engine / "limg06_decoder.wasm").write_bytes(ap.get_limg06_decoder_wasm(zig=zig_bin))
            (engine / "uhex03_decoder.wasm").write_bytes(ap.get_uhex03_decoder_wasm(zig=zig_bin))
        if want_wsc:
            (engine / "xz_loader.wasm").write_bytes(_build_xz_loader_wasm_cached(zig_bin, use_cache=use_cache))
            (out / "wsc05_loader.js").write_bytes(_build_wsc05_loader_js(node_bin, work, do_minify=do_minify, use_cache=use_cache))
    app_ver_src = REPO / "webcraft-version.json"
    app_ver_meta = {}
    if app_ver_src.is_file():
        app_ver_bytes = app_ver_src.read_bytes().replace(b"\r\n", b"\n")
        (out / "webcraft-version.json").write_bytes(app_ver_bytes)
        try:
            app_ver_meta = json.loads(app_ver_bytes.decode("utf-8"))
        except Exception as err:
            raise StageError("webcraft-version.json is invalid JSON: %s" % err)
    html = (out / "index.html").read_text(encoding="utf-8")
    if html.count(ENGINE_PARTS_MARK) != 1:
        raise StageError("index.html has no place for the mod engine's addresses (%s)" % ENGINE_PARTS_MARK)
    engine_parts = getattr(args, "engine_parts", None)
    if engine_parts:
        # Both the client and server need the decoder matching this build.
        engine_parts = dict(engine_parts)
        for key in ("translator", "bridge"):
            file = engine_parts[key]
            engine_parts[key] = file + "?v=" + sha256((out / file).read_bytes())[:12]
    html = html.replace(ENGINE_PARTS_MARK, compact_json(engine_parts).decode("utf-8") if engine_parts else "null")
    experiments = getattr(args, "experiments", ()) or ()
    exp_content = ",".join(experiments)
    if 'name="webcraft-experiments"' in html:
        html = re.sub(
            r'(<meta\s+name="webcraft-experiments"\s+content=")[^"]*(")',
            lambda m, v=exp_content: m.group(1) + v + m.group(2),
            html,
        )
    elif exp_content:
        html = html.replace(
            '<meta name="webcraft-version"',
            '<meta name="webcraft-experiments" content="%s" />\n\t<meta name="webcraft-version"' % exp_content,
            1,
        )
    if app_ver_meta:
        meta_pairs = (
            ("webcraft-version", app_ver_meta.get("version", "")),
            ("webcraft-update-feed", app_ver_meta.get("feedUrl", "")),
            ("webcraft-download-url", app_ver_meta.get("downloadUrl", "")),
            ("webcraft-offline-url", app_ver_meta.get("offlineHtmlUrl", "")),
            ("webcraft-offline-silent-url", app_ver_meta.get("offlineSilentHtmlUrl", "")),
        )
        for mname, mval in meta_pairs:
            if mval:
                safe_val = str(mval).replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;").replace(">", "&gt;")
                html = re.sub(
                    r'(<meta\s+name="' + re.escape(mname) + r'"\s+content=")[^"]*(")',
                    lambda m, v=safe_val: m.group(1) + v + m.group(2),
                    html,
                )
    if do_minify:
        # Minify inline <script> blocks in index.html while keeping all script/HTML needles intact.
        idx_work = work / "idxmin"
        idx_work.mkdir(exist_ok=True)
        sc_idx = [0]
        def _min_inline(m):
            body = m.group(1)
            if not body.strip():
                return m.group(0)
            sc_idx[0] += 1
            _, mb, ok = _minify_js_one(node_bin, UGLIFY_BIN, "inline_%d.js" % sc_idx[0], body.encode("utf-8"), idx_work, use_cache,
                                       reserved=("WEAK_GPU_PIXEL_BUDGET",))
            if ok:
                txt = mb.decode("utf-8")
                if not re.search(r"</script|<!--|\]\]>", txt, re.I):
                    return "<script>" + txt + "</script>"
            return m.group(0)
        cand_html = re.sub(r"<script>(.*?)</script>", _min_inline, html, flags=re.S)
        if all(n in cand_html for n in ("floatfloat(", "_frag_output_00", "WEAK_GPU_PIXEL_BUDGET", "__minecraftInstallWebStore")):
            html = cand_html
    (out / "index.html").write_text(html, encoding="utf-8")
    for needle in ("id=\"boot\"", "__minecraftInstallWebStore"):
        if needle not in html:
            raise StageError("index.html is not the shard launcher (%s missing)" % needle)
    for ref in re.findall(r'(?:src|href)="([^":?#]+)"', html):
        if not (out / ref).is_file():
            raise StageError("index.html loads %s, which was not staged" % ref)
    return relay_info

def build(args, out, work):
    with open(REPO / "port_version.json", encoding="utf-8") as handle:
        port_version = json.load(handle)["version"]
    notes = []

    check_engine(args.engine)
    meta, meta_path = launcher_metadata(args)
    index_path = find_asset_index(args, meta)
    objects = json.loads(index_path.read_text(encoding="utf-8"))["objects"]
    store = args.assets

    with zipfile.ZipFile(args.jar) as jar:
        version_json = jar.read("version.json")
        version = json.loads(version_json)
        if version["id"] != port_version:
            raise StageError("this port is for Minecraft %s; the jar is %s" % (port_version, version["id"]))
        jar_sha1 = file_hash(args.jar, "sha1")
        client = (meta or {}).get("downloads", {}).get("client", {})
        if client.get("sha1") and jar_sha1 != client["sha1"]:
            notes.append("the jar is not the vanilla client that %s names" % meta_path.name)

        if args.download:
            jar_names = {e.filename for e in jar.infolist()}
            codes, names = selected(args, objects)
            names = set(names)
            needed = {name: entry["hash"] for name, entry in objects.items()
                      if name in codes or name in names or name in (PACK_META, SOUND_MANIFEST)
                      or "assets/" + name in jar_names or name.startswith("minecraft/font/")}
            print("downloaded %d objects into %s" % (download(needed, str(store)), store))

        files = jar_assets(jar, index_path, store)
        use_cache = not getattr(args, "no_cache", False)
        manifest_sha = sha256(PIPELINE_SOURCE.read_bytes()) if PIPELINE_SOURCE.is_file() else "none"
        bake_hasher = hashlib.sha256()
        bake_hasher.update((HERE / "bake_shaders_263.py").read_bytes())
        for bake_src in sorted((HERE / "shader_bake_263" / "src").rglob("*.java")):
            bake_hasher.update(bake_src.relative_to(HERE).as_posix().encode("utf-8"))
            bake_hasher.update(bake_src.read_bytes())
        bake_script_sha = bake_hasher.hexdigest()
        bake_cache = STAGE_CACHE / ("baked263-v2-%s.bin" % sha256(
            ("%s:%s:%s" % (jar_sha1, manifest_sha, bake_script_sha)).encode())[:24])
        pipes_cache = STAGE_CACHE / ("pipelines-%s.json" % sha256(
            ("%s:%s" % (jar_sha1, manifest_sha)).encode())[:24])

        java = None
        why = None
        if args.shader_bake:
            baked = args.shader_bake.read_bytes()
        elif use_cache and bake_cache.is_file() and bake_cache.read_bytes()[:4] == b"MCSB":
            baked = bake_cache.read_bytes()
            print("shader bake: cached (%s)" % bake_cache.name)
        else:
            java, why = find_jdk(args, meta, meta_path, int(version.get("java_version", 0)))
            if java:
                baked = bake_shaders(args, java, meta_path, work)
                if use_cache and baked[:4] == b"MCSB":
                    cache_write_bytes(bake_cache, baked)
            else:
                raise StageError("the shader bake runs the game's shader compiler on a Java %s JDK (%s). "
                                 "Pass --java <jdk>/bin/java, or --shader-bake <baked263.bin> from an earlier run."
                                 % (version.get("java_version"), why))
        if baked[:4] != b"MCSB":
            raise StageError("the shader bake has the wrong header")

        if use_cache and pipes_cache.is_file():
            pipelines = pipes_cache.read_bytes()
            (work / "pipelines.json").write_bytes(pipelines)
        else:
            if java is None and why is None:
                java, why = find_jdk(args, meta, meta_path, int(version.get("java_version", 0)))
            pipelines = pipeline_list(args, java, meta_path, work) if java else None
            if pipelines and use_cache:
                cache_write_bytes(pipes_cache, pipelines)

        wgsl_count = 0
        if pipelines and args.naga:
            wgsl_key = _wgsl_cache_key(jar_sha1, manifest_sha, args.naga)
            wgsl_cache = STAGE_CACHE / ("wgsl-%s.zip" % wgsl_key)
            wgsl_files = None
            if use_cache and wgsl_cache.is_file():
                try:
                    with zipfile.ZipFile(wgsl_cache, "r") as zf:
                        wgsl_files = {name: zf.read(name) for name in zf.namelist()}
                    print("wgsl:      cached (%d files, %s)" % (len(wgsl_files), wgsl_cache.name))
                except (OSError, zipfile.BadZipFile):
                    wgsl_files = None
            if wgsl_files is None:
                wgsl_files = wgsl_modules(files, pipelines, args.naga, work)
                if use_cache and wgsl_files:
                    try:
                        with io_utils.atomic_path(wgsl_cache) as part, zipfile.ZipFile(part, "w", zipfile.ZIP_STORED) as zf:
                            for wname, wdata in sorted(wgsl_files.items()):
                                zf.writestr(zipfile.ZipInfo(wname, (1980, 1, 1, 0, 0, 0)), wdata)
                    except OSError:
                        pass
            wgsl_count = len(wgsl_files)
            files.update(wgsl_files)
        elif pipelines:
            notes.append("no WebGPU shaders (naga not found, see --naga); WebGL2, the default, does not use them")
        else:
            notes.append("no pipelines.json and no WebGPU shaders (%s); WebGL2, the default, needs neither" % why)
        files[BAKE_ASSET] = baked
        extra_assets_dir = REPO / "target_teavm_263" / "src" / "main" / "resources" / "assets"
        extra_count = 0
        if extra_assets_dir.is_dir():
            for p in sorted(extra_assets_dir.rglob("*")):
                if p.is_file():
                    rel = "assets/" + p.relative_to(extra_assets_dir).as_posix()
                    files[rel] = p.read_bytes()
                    extra_count += 1
        via_assets_dir = REPO / "target_teavm_263" / "build" / "viaversion-assets"
        if via_assets_dir.is_dir():
            for p in sorted(via_assets_dir.rglob("*")):
                if p.is_file():
                    rel_posix = p.relative_to(via_assets_dir).as_posix()
                    key = ("assets/" + rel_posix) if rel_posix.startswith("viaversion/") else rel_posix
                    files[key] = p.read_bytes()
                    extra_count += 1
        if extra_count:
            print("extra:     %d bundled web resource asset(s)" % extra_count)
        experiments = getattr(args, "experiments", ()) or ()
        if "english-only" in experiments:
            args.languages = "english"
        if "english-only" in experiments:
            for lazy_name in LAZY_UNIFONT_ASSETS:
                files.pop(lazy_name, None)
            if "assets/minecraft/font/include/unifont.json" in files:
                files["assets/minecraft/font/include/unifont.json"] = b'{"providers":[{"type":"space","advances":{" ":4}}]}'
            lazy_assets, lazy_blobs = {}, {}
        else:
            lazy_assets, lazy_blobs = ({}, {}) if args.inline_unifont else extract_lazy_assets(files, LAZY_UNIFONT_ASSETS)
        json_min_count, json_min_saved = minify_json_assets(files)
        wgsl_saved, png_anc_saved = optimize_lossless_assets(files)
        if wgsl_saved or png_anc_saved:
            print("lossless:  wgsl -%.1f KB, png ancillary -%.1f KB" % (wgsl_saved / 1000.0, png_anc_saved / 1000.0))
        if "compact-textures" in experiments:
            ct_cnt, ct_saved = apply_compact_textures(files)
            print("exp tex:   compact-textures quantized %d PNGs (-%.2f MB)" % (ct_cnt, ct_saved / 1e6))
        struct_files = {name: files.pop(name) for name in sorted(files) if name.startswith("data/minecraft/structure/")}
        assets, assets_index = bundle_compact(files.items())
        index_json = compact_json(assets_index)
        structures_bin, structures_index = bundle_compact(struct_files.items()) if struct_files else (b"", {})
        structures_index_json = compact_json(structures_index) if struct_files else b""

        languages, listing, sounds, sound_manifest = launcher_content(args, objects, notes)
        exp_audio_shas = set()
        exp_audio_bytes = 0
        audio_exp = "ultra-audio" if "ultra-audio" in experiments else (
            "super-compressed-audio" if "super-compressed-audio" in experiments else (
                "aac-audio" if "aac-audio" in experiments else None
            )
        )
        if audio_exp and sounds:
            sounds, exp_audio_shas, exp_audio_bytes = reencode_sfx_for_experiment(
                sounds, store, out, audio_exp, use_cache=use_cache)

        merged = ["assets/" + SOUND_MANIFEST] + ["assets/" + name for name in sounds] \
            + ["assets/minecraft/lang/%s.json" % code for code in languages] \
            + list(lazy_assets)
        bundled_keys = set(assets_index) | set(structures_index)
        if set(merged) & bundled_keys:
            raise StageError("launcher objects collide with bundled assets: %s"
                             % some(sorted(set(merged) & bundled_keys)))
        packed = (sorted(digest for code, digest in languages.items() if BOOT_PACK_LANGUAGE.fullmatch(code))
                  if args.pack_english else [])
        if packed:
            objects_bin, objects_map = bundle((digest, (store / "objects" / digest[:2] / digest).read_bytes())
                                              for digest in packed)
        else:
            # 1-byte sentinel (21 B gzipped) so minecraft_blobstore.js (cached && cached.length) hits IDB on warm boots.
            objects_bin, objects_map = b"\x00", {}
        objects_map_json = compact_json(objects_map)

        shard_meta = {
            "v": 1,
            "hasWgsl": bool(wgsl_count),
            "hasSounds": bool(sounds),
            "objectsEmpty": not bool(packed),
            "bakedSha256": sha256(baked),
            "indexSha256": sha256(index_json),
            "assetsSha256": sha256(assets),
            "objectsSha256": sha256(objects_bin),
            "objectsMapSha256": sha256(objects_map_json),
            "shards": [
                {"key": "index", "url": "assets_index.json.gz", "gzip": True},
                {"key": "assets", "url": "assets.bin.gz", "gzip": True},
                {"key": "objects", "url": "objects.bin.gz", "gzip": True},
                {"key": "objectsMap", "url": "objects_sha.json", "gzip": False},
            ],
        }
        if experiments:
            shard_meta["experiments"] = list(experiments)

        want_wsc = bool(getattr(args, "wsc", False) or getattr(args, "profile", "fast") == "extreme")
        want_extreme_assets = bool(getattr(args, "extreme_assets", False) or getattr(args, "profile", "fast") == "extreme")
        zig_bin = find_zig() if (want_wsc or want_extreme_assets) else None
        ap_tag = _asset_pack_tag() if want_extreme_assets else ""
        engine_wsc05_bytes = b""
        if want_wsc:
            engine_wsc05_bytes, engine_wasm_sha = _build_engine_wsc05_cached(
                (args.engine / ENGINE_FILES[0]).read_bytes(), zig_bin, use_cache=use_cache
            )
            if engine_wsc05_bytes:
                shard_meta["engineWsc"] = {
                    "url": "wasm-gc/classes263.wsc05",
                    "loaderWasm": "wasm-gc/xz_loader.wasm",
                    "loaderJs": "wsc05_loader.js",
                    "wasmSha256": engine_wasm_sha,
                    "wscSha256": sha256(engine_wsc05_bytes),
                    "format": "wsc05",
                }
        snbt03_bytes = b""
        if struct_files:
            shard_meta["structuresIndexSha256"] = sha256(structures_index_json)
            shard_meta["structuresSha256"] = sha256(structures_bin)
            if want_extreme_assets:
                snbt_key = sha256(structures_bin + structures_index_json + ap_tag.encode())[:24]
                snbt_cache = STAGE_CACHE / ("site-snbt03-%s.bin" % snbt_key)
                if use_cache and snbt_cache.is_file() and snbt_cache.read_bytes()[:6] == b"SNBT03":
                    snbt03_bytes = snbt_cache.read_bytes()
                else:
                    snbt03_bytes, s_ok, s_fb = ap.pack_structures_snbt03(structures_bin, structures_index_json)
                    if use_cache:
                        cache_write_bytes(snbt_cache, snbt03_bytes)
                    print("snbt03:    %d ok / %d fb -> %.2f MB raw" % (s_ok, s_fb, len(snbt03_bytes) / 1e6), flush=True)
                shard_meta["structuresSnbt03Sha256"] = sha256(snbt03_bytes)

        av2_pack_bytes = b""
        av2_limg_bytes = b""
        if want_extreme_assets and "compact-textures" not in experiments:
            av2_key = sha256(assets + index_json + ap_tag.encode())[:24]
            av2_p_cache = STAGE_CACHE / ("site-av2p-%s.pack" % av2_key)
            av2_l_cache = STAGE_CACHE / ("site-av2l-%s.limg" % av2_key)
            if (use_cache and av2_p_cache.is_file() and av2_l_cache.is_file()
                    and av2_p_cache.read_bytes()[:8] == b"AV2P01\x00\x00"
                    and av2_l_cache.read_bytes()[:8] == b"AV2L01\x00\x00"):
                av2_pack_bytes = av2_p_cache.read_bytes()
                av2_limg_bytes = av2_l_cache.read_bytes()
            else:
                pano_blobs = {p: files[p] for p in ap.PANO_PATHS if p in files}
                pano_limg = ap.pack_panorama_limg06(pano_blobs, zig=zig_bin) if len(pano_blobs) == 6 else b""
                excl_p = set(ap.PANO_PATHS) if pano_limg else set()
                av2 = ap.pack_assets_v2(
                    assets, index_json, exclude_paths=excl_p,
                    limg_min_gain=256, use_limg06=True, strip_glsl=True, zig=zig_bin,
                )
                ib, pp2, l01, npb = av2["index_bin"], av2["assets_pngp02"], av2["assets_lang01"], av2["assets_nonpng"]
                av2_pack_bytes = (
                    b"AV2P01\x00\x00"
                    + struct.pack("<4I", len(ib), len(pp2), len(l01), len(npb))
                    + ib + pp2 + l01 + npb
                )
                png_limg = av2["assets_png_limg"]
                av2_limg_bytes = (
                    b"AV2L01\x00\x00"
                    + struct.pack("<2I", len(pano_limg), len(png_limg))
                    + pano_limg + png_limg
                )
                if use_cache:
                    cache_write_bytes(av2_p_cache, av2_pack_bytes)
                    cache_write_bytes(av2_l_cache, av2_limg_bytes)
                print("assets_v2: pack %.2f MB raw + limg %.2f MB (pano_l6 %.2f + png_limg %.2f)" % (
                    len(av2_pack_bytes) / 1e6, len(av2_limg_bytes) / 1e6,
                    len(pano_limg) / 1e6, len(png_limg) / 1e6), flush=True)
            shard_meta["assetsV2"] = {
                "packSha256": sha256(av2_pack_bytes),
                "limgSha256": sha256(av2_limg_bytes),
            }

        uhex03_bytes = b""
        uhex_paths = {}
        unifont_map = {k: v[1] for k, v in sorted(lazy_blobs.items()) if k in LAZY_UNIFONT_ASSETS} if want_extreme_assets else {}
        if unifont_map:
            uh_hasher = hashlib.sha256(ap_tag.encode())
            for up, udata in sorted(unifont_map.items()):
                uh_hasher.update(up.encode("utf-8"))
                uh_hasher.update(udata)
                uhex_paths[up] = lazy_blobs[up][0]
            uh_cache = STAGE_CACHE / ("site-uhex03-%s.bin" % uh_hasher.hexdigest()[:24])
            if use_cache and uh_cache.is_file() and uh_cache.read_bytes()[:6] == b"UHEX03":
                uhex03_bytes = uh_cache.read_bytes()
            else:
                uhex03_bytes = ap.pack_unifont_uhex03(unifont_map, meta_comp="raw", zig=zig_bin)
                if use_cache:
                    cache_write_bytes(uh_cache, uhex03_bytes)
                print("uhex03:    %d zips -> %.2f KB raw (for Brotli-11 lazy font)" % (
                    len(unifont_map), len(uhex03_bytes) / 1e3), flush=True)
            shard_meta["unifontUhex03"] = {
                "sha256": sha256(uhex03_bytes),
                "paths": uhex_paths,
            }

        outputs = {
            "assets.bin.gz": gz(assets, use_cache),
            "assets_index.json.gz": gz(index_json, use_cache),
            "objects.bin.gz": gz(objects_bin, use_cache),
            "objects_sha.json": objects_map_json,
            "shard_meta.json": json.dumps(shard_meta, separators=(",", ":")).encode() + b"\n",
            "lang_index.json": compact_json({"files": languages, "languages": listing, "lazy": lazy_assets}),
            "lazy_assets.json": compact_json(lazy_assets),
            "sounds_index.json": compact_json(sounds),
            "assets/minecraft/sounds.json": sound_manifest,

            "version.json": version_json,
            "sounds.json": sound_manifest,
        }
        if struct_files:
            outputs["structures.bin.gz"] = gz(structures_bin, use_cache)
            outputs["structures_index.json.gz"] = gz(structures_index_json, use_cache)
            if snbt03_bytes:
                outputs["structures.snbt03"] = snbt03_bytes
        if av2_pack_bytes and av2_limg_bytes:
            outputs["assets_v2.pack"] = av2_pack_bytes
            outputs["assets_v2.limg"] = av2_limg_bytes
        if uhex03_bytes:
            outputs["unifont.uhex03"] = uhex03_bytes
        if engine_wsc05_bytes:
            outputs["wasm-gc/classes263.wsc05"] = engine_wsc05_bytes
        if not args.no_precompress:
            br_targets = [
                ("assets.bin.br", assets),
                ("assets_index.json.br", index_json),
            ]
            if struct_files:
                br_targets.extend((("structures.bin.br", structures_bin), ("structures_index.json.br", structures_index_json)))
            for br_name, br_raw in br_targets:
                br_data = br_cached(br_raw, args.brotli_quality, use_cache)
                if br_data is not None:
                    outputs[br_name] = br_data
            # Also seed cached .br/.gz siblings for large Pass 2 shards so precompress() stays fast!
            for p2_name, p2_raw in (
                ("assets_v2.pack", av2_pack_bytes),
                ("structures.snbt03", snbt03_bytes),
                ("unifont.uhex03", uhex03_bytes),
            ):
                if not p2_raw:
                    continue
                br_d = br_cached(p2_raw, args.brotli_quality, use_cache)
                if br_d is not None:
                    outputs[p2_name + ".br"] = br_d
                outputs[p2_name + ".gz"] = gz(p2_raw, use_cache)
        if pipelines:
            outputs["pipelines.json"] = pipelines
        if args.raw_assets:
            outputs["assets.bin"] = assets
            outputs["assets_index.json"] = index_json
            if struct_files:
                outputs["structures.bin"] = structures_bin
                outputs["structures_index.json"] = structures_index_json
        for name, data in outputs.items():
            path = out / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)

        loose = {name: digest for name, digest in sounds.items() if digest not in exp_audio_shas}
        loose.update((code, digest) for code, digest in languages.items() if digest not in objects_map)
        lazy_inline_bytes = 0
        for lazy_name, (digest, data) in lazy_blobs.items():
            store_obj = store / "objects" / digest[:2] / digest
            if store_obj.is_file() and store_obj.stat().st_size == len(data):
                loose[lazy_name] = digest
            else:
                dst = out / "objects" / digest[:2] / digest
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(data)
                lazy_inline_bytes += len(data)
        loose_bytes, _, _, gone = stage(loose, str(store), str(out))
        loose_bytes += lazy_inline_bytes + exp_audio_bytes
        if gone:
            raise StageError("objects disappeared from the launcher store while staging: %s" % some(gone))
        args.engine_parts = stage_mod_engine(args, out)
        relay_count, relay_source = stage_page(args, jar, out, work)
        if not args.engine_parts:
            # With the mod engine its own class pack takes this one's place.
            stage_class_pack(args, out, work)
        if not args.no_precompress:
            # .br/.gz/.zst siblings of the engine and the page files, sent with Content-Encoding by
            # serve_minecraft_web.py. The uncompressed 57 MB engine is too big for Chrome's HTTP cache,
            # so without them every visit downloads it again and V8's compiled-code cache never applies
            # (measured: warm boot to the title screen 8.9-9.5 s uncompressed, 7.4-7.9 s with .br).
            cached_wasms = []
            for wasm_rel, prefix in ((ENGINE_FILES[0], "wasm"), (MOD_ENGINE_WASM, "wasm-mods"), ("minecraft_web_wgsl.wasm", "wgsl-wasm")):
                wasm_out = out / "wasm-gc" / wasm_rel
                if not wasm_out.is_file():
                    continue
                wasm_sha = file_hash(wasm_out, "sha256") if use_cache else None
                if not wasm_sha:
                    continue
                from serve_minecraft_web import _find_7z
                gz_tag = "-7z15.gz" if _find_7z() else ".gz"
                cmap = {
                    ".br": STAGE_CACHE / ("%s-%s-br%d.br" % (prefix, wasm_sha[:24], args.brotli_quality)),
                    ".gz": STAGE_CACHE / ("%s-%s%s" % (prefix, wasm_sha[:24], gz_tag)),
                    ".zst": STAGE_CACHE / ("%s-%s-zst19.zst" % (prefix, wasm_sha[:24])),
                }
                for suffix, cpath in cmap.items():
                    if cpath.is_file():
                        dst = wasm_out.with_name(wasm_out.name + suffix)
                        shutil.copyfile(cpath, dst)
                        os.utime(dst, None)
                        print("  %-60s cached %s (%6.1f MB)" % (
                            os.path.relpath(str(wasm_out), str(out)), suffix, dst.stat().st_size / 1e6))
                cached_wasms.append((wasm_out, cmap))
            from serve_minecraft_web import precompress
            precompress(str(out), args.brotli_quality)
            for wasm_out, cmap in cached_wasms:
                for suffix, cpath in cmap.items():
                    dst = wasm_out.with_name(wasm_out.name + suffix)
                    if dst.is_file() and not cpath.is_file():
                        cache_copy_in(dst, cpath)

    print("assets:    %d files, %s (%s gzipped; %d JSON minified, -%s)" % (
        len(assets_index), megabytes(len(assets)), megabytes(len(outputs["assets.bin.gz"])),
        json_min_count, megabytes(json_min_saved)))
    if lazy_assets:
        lazy_total = sum(len(data) for _, data in lazy_blobs.values())
        print("lazy:      %d files, %s (in objects/ via lazy_assets.json)" % (
            len(lazy_assets), megabytes(lazy_total)))
    if wgsl_count:
        print("wgsl:      %d files" % wgsl_count)
    print("languages: %d (%d in the boot pack, %s)" % (
        len(languages) + 1, len(packed), megabytes(len(objects_bin) if packed else 0)))
    print("sounds:    %d" % len(sounds))
    print("objects/:  %d files, %s" % (len(loose), megabytes(loose_bytes)))
    print("engine:    %s" % megabytes((out / "wasm-gc" / ENGINE_FILES[0]).stat().st_size))
    if relay_count:
        print("relays:    %d built-in (obfuscated from %s)" % (relay_count, relay_source))
    else:
        notes.append("no built-in relays configured (add relays.local.txt or pass --relays <file>)")
    wgsl_wasm_out = out / "wasm-gc" / WGSL_TRANSLATOR_WASM
    if wgsl_wasm_out.is_file():
        print("wgsl wasm: %s (%s)" % (megabytes(wgsl_wasm_out.stat().st_size), WGSL_TRANSLATOR_WASM))
    else:
        notes.append("no WebGPU shader pack translator (%s not found in build/wgsl-translator/); "
                     "run 'python build.py wgsl-translator' to build it" % WGSL_TRANSLATOR_WASM)
    for note in notes:
        print("NOTE: " + note)

def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--jar", type=Path, required=True, help="vanilla client jar")
    parser.add_argument("--assets", type=Path, required=True, help="launcher asset store (indexes/ and objects/)")
    parser.add_argument("--engine", type=Path, required=True,
                        help="folder with the split classes263.wasm and classes263.wasm-runtime.js")
    parser.add_argument("--mod-engine", type=Path, default=None,
                        help="folder with the engine that runs Java mods (classes263m.wasm, engine-table.json,"
                             " engine-classes.zip, mixin-classes.zip and, to add it for mods that lack it,"
                             " fabric-api.jar); without it mods run in the older translator")
    parser.add_argument("--out", type=Path, required=True, help="output folder; must not exist yet")
    parser.add_argument("--version-json", type=Path, help="launcher version JSON (default: next to the jar)")
    parser.add_argument("--libraries", type=Path, help="launcher libraries folder (default: next to the asset store)")
    parser.add_argument("--asset-index", help="asset index id or file (default: the one the version JSON names)")
    parser.add_argument("--java", help="java of a JDK for the game's Java version (default: JAVA_HOME, then PATH)")
    parser.add_argument("--shader-bake", type=Path, help="baked263.bin from an earlier run; skips the bake")
    parser.add_argument("--naga", default=None,
                        help="naga binary for the WebGPU shaders (default: NAGA, PATH, or cargo bin)")
    parser.add_argument("--wgsl-translator-wasm", type=Path, default=None,
                        help="prebuilt minecraft_web_wgsl.wasm for WebGPU shader pack translation "
                             "(default: build/wgsl-translator/minecraft_web_wgsl.wasm)")
    parser.add_argument("--sounds", choices=("all", "none"), default="all",
                        help="all: every sound in the launcher store, under objects/; none: a silent build")
    parser.add_argument("--languages", choices=("all", "english"), default="all",
                        help="all: every language in the launcher store; english: the English variants only")
    parser.add_argument("--pack-english", action="store_true",
                        help="pack regional English variants (en_*) into objects.bin.gz at boot instead of lazy objects/")
    parser.add_argument("--inline-unifont", action="store_true",
                        help="inline unifont.zip and unifont_jp.zip inside assets.bin.gz instead of lazy objects/")
    parser.add_argument("--download", action="store_true",
                        help="fetch objects the launcher store lacks from the launcher's download server")
    parser.add_argument("--verify-objects", action="store_true",
                        help="SHA-1 verify every sound/language object in the launcher store instead of size only")
    parser.add_argument("--no-minify", action="store_true",
                        help="do not minify staged site/*.js with uglify-js even when present")
    parser.add_argument("--relays", type=Path, default=None,
                        help="bake obfuscated built-in relays from this file into staged minecraft-web-net.js "
                             "(default: use local relay settings if the template has none)")
    parser.add_argument("--no-relays", action="store_true",
                        help="stage with an empty built-in relay table")
    parser.add_argument("--no-cache", action="store_true",
                        help="ignore and do not update build/stage-cache/")
    parser.add_argument("--raw-assets", action="store_true",
                        help="also write assets.bin and assets_index.json uncompressed")
    parser.add_argument("--no-precompress", action="store_true",
                        help="skip the .br/.gz siblings of the engine and page files (serve_minecraft_web.py"
                             " sends them with Content-Encoding; without them the engine is not HTTP-cached)")
    parser.add_argument("--brotli-quality", type=int, default=11, choices=range(12), metavar="0-11",
                        help="Brotli quality of the .br siblings (default 11; SHA-256 cached in build/stage-cache/)")
    parser.add_argument("--profile", choices=("fast", "extreme"), default="fast",
                        help="fast: native HTTP br/gzip shards + streaming WASM compile (default, fastest boot); "
                             "extreme: also generate opt-in WSC05/assets_v2/SNBT03/UHEX03 compact shards")
    parser.add_argument("--wsc", action="store_true",
                        help="also generate opt-in WSC05+PPMd7 engine shard (loadable via ?wsc=1)")
    parser.add_argument("--extreme-assets", action="store_true",
                        help="also generate opt-in assets_v2/SNBT03/UHEX03 shards (loadable via ?av2=1)")
    parser.add_argument("--experiment", action="append", default=[], metavar="TAG[,TAG...]",
                        help="opt-in experimental lossy/altering optimizations (use --list-experiments to see tags)")
    parser.add_argument("--list-experiments", action="store_true",
                        help="print available --experiment tags and exit")
    if "--list-experiments" in sys.argv[1:]:
        print(format_experiments_help())
        return 0
    args = parser.parse_args()
    try:
        args.experiments = parse_experiments(args.experiment)
    except ValueError as err:
        parser.error(str(err))
    args.naga = find_naga(args.naga)
    for name in ("jar", "assets", "engine", "mod_engine", "out", "version_json", "libraries", "shader_bake",
                 "wgsl_translator_wasm", "relays"):
        if getattr(args, name):
            setattr(args, name, getattr(args, name).resolve())
    args.libraries = args.libraries or args.assets.parent / "libraries"

    out = args.out
    staging = None
    try:
        if not args.jar.is_file():
            raise StageError("client jar not found: %s" % args.jar)
        if not (args.assets / "indexes").is_dir() or not (args.assets / "objects").is_dir():
            raise StageError("%s is not a launcher asset store (no indexes/ and objects/)" % args.assets)
        if out.exists() and (not out.is_dir() or any(out.iterdir())):
            raise StageError("%s already exists; --out must be a new folder" % out)
        out.parent.mkdir(parents=True, exist_ok=True)

        staging = Path(tempfile.mkdtemp(prefix=out.name + ".", suffix=".staging", dir=out.parent))
        with tempfile.TemporaryDirectory(prefix="stage-site-") as work:
            build(args, staging, Path(work))
        if out.exists():
            out.rmdir()
        staging.rename(out)
        staging = None
    except (StageError, OSError, KeyError, zipfile.BadZipFile, json.JSONDecodeError) as error:
        print("stage_site: %s" % error, file=sys.stderr)
        return 1
    finally:
        if staging:
            shutil.rmtree(staging, ignore_errors=True)
    print("staged %s" % out)
    print("serve:  python scripts/serve_minecraft_web.py --web %s --port 8262" % out)
    return 0

if __name__ == "__main__":
    sys.exit(main())
