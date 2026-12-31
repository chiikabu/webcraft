#!/usr/bin/env python3
"""Offline HTML/XHTML size, integrity, XML/HTML safety, Pass 1 & Pass 2 lossless, and --experiment verifier.

Validates generated offline bundles (silent & sound, HTML/XHTML/XML/SVG, default & --experiment):
1. Exact byte breakdown (p-boot/p-loader, p-wasm, p-rest, p-ppmd, p-limg, p-sfx, shell) & delta vs baseline.
2. HTML/XHTML structural safety:
   - For .xhtml/.xml/.svg: strict expat XML well-formedness check.
   - Inside every inline <script> body AND every p-boot/p-ppmd/p-rest JS script: zero raw '</script', '<!--', ']]>'.
   - Zero '.innerHTML' calls in executable JS (except js_touch).
   - auth-vault MUST be the FIRST app script (exec#0 in HTML, exec#1 after XML_PRELUDE in XHTML)
     and MUST preserve "use strict".
   - __minecraftReadJvmModSources hook MUST be present (inline shell, p-boot, or js_boot_main).
3. Full payload decode + decompression (uutf4 / xutf3 / uutf / xutf2 / b122 / win1252 / xutf / h85):
   - Validates p-boot (b64-dr raw-deflate) slots (loader_wasm, full_css, loader_js, blobstore_js, shell_js, boot_shell_js)
     OR legacy p-loader WASM32 module (0 imports, exports decode/malloc/u4_*/ppmd7_decode).
   - Cross-verifies embedded WASM32 uutf4/xutf3 decoder in Node against Python SHA-256 on p-rest!
   - Validates p-ppmd (PP7P01): Python unpack + embedded WASM32 ppmd7_decode SHA-256 parity in Node!
   - Validates p-wasm WSC05 and legacy WSC04 / WSC03 / WSC01: Python unpack +
     embedded JS __minecraftUnpackWsc05 and legacy decoder SHA-256 parity +
     V8 WebAssembly.compile({ builtins: ['js-string'] }) + meta.wasmSha256 match!
   - Validates wgsl_wsc05/wgsl_wsc04/wgsl_wsc03/wgsl_wasm, limg_wasm (0 imports), limg5_wasm (0 imports),
     uhex_wasm (0 imports), ogvp_wasm (0 imports).
   - Validates every unpacked JS script passes `node --check`, zero forbidden tokens, and preserves
     "use strict" across all js_* and p-boot JS scripts.
   - Validates META02 (or JSON) metadata via both Python and embedded js_asset_pack.unpackMeta02.
   - Validates p-limg (LMGS02 sidecar: PLMG02/PLMG01 panoramas, hybrid LIMG04+LIMG05 PNGs, UHEX03/UHEX02).
   - Validates Assets V2 (AIDX02 + PNGP02 + LIMG04/LIMG05 + LANG01 + json_nl/assets_other + PLMG02/01 + UHEX03/02)
     using the bundle's OWN embedded js_asset_pack + limg_wasm + limg5_wasm + uhex_wasm + p-loader in Node
     (AND Assets V1 for compact-textures).
   - Validates SNBT03 (or SNBT02) structures via Python + embedded js_asset_pack.unpackSnbt03.
   - Validates english-only unifont.json stub parses as valid JSON with providers.
4. Audio verification for sound bundles:
   - Lossless OGVP-V7 (OGVP7M01) and legacy OGVP-V6/V5: executes the bundle's OWN embedded JS + SIMD128
     WASM decoder in Node on sampled tracks, asserts OggS header, meta.sfxSha256 match, and runs
     ffprobe + ffmpeg full null decode (vorbis).
   - Experiment compressed audio (SFXIDX01 WebM Opus / M4A AAC-LC): unpacks MCXC001 container,
     verifies index bounds, and runs ffprobe + ffmpeg full null decode.
5. Experiment metadata verification (--expect-experiment / --expect-no-experiment).
"""

from __future__ import annotations

import argparse
import base64
import gzip
import hashlib
import json
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Literal
from xml.parsers import expat

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "scripts"))

import asset_pack as ap  # noqa: E402
import make_offline as moff  # noqa: E402
import minecraft_xz as mxz  # noqa: E402
import ogvp_v5  # noqa: E402
import ogvp_v6  # noqa: E402
import ogvp_v7  # noqa: E402
import wsc03  # noqa: E402
import wsc04  # noqa: E402
import wsc05  # noqa: E402

BASELINE_BYTES = {
    "minecraft-26.3-offline-silent.html": 15_745_567,
    "minecraft-26.3-offline-silent.xhtml": 16_222_589,
    "minecraft-26.3-offline-sound.html": 83_433_370,
    "minecraft-26.3-offline-sound.xhtml": 85_973_332,
}

def _find_tool(name: str, extra: list[Path]) -> Path:
    found = shutil.which(name)
    if found:
        return Path(found)
    for cand in extra:
        if cand.is_file():
            return cand
    return Path(name)


_HOME = Path.home()
_EXE = ".exe" if os.name == "nt" else ""
NODE_BIN = _find_tool("node", [_HOME / "AppData" / "Local" / "nodejs" / f"node{_EXE}"])
ZIG_BIN = _find_tool("zig", [*sorted((_HOME / "Tools").glob(f"zig-*/zig{_EXE}"), reverse=True)])
FFMPEG_BIN = _find_tool("ffmpeg", [_HOME / ".local" / "bin" / f"ffmpeg{_EXE}"])
FFPROBE_BIN = _find_tool("ffprobe", [_HOME / ".local" / "bin" / f"ffprobe{_EXE}"])

SCRIPT_TAG_RE = re.compile(
    rb"<script\b([^>]*)>(.*?)</script>",
    re.S | re.I,
)
ATTR_RE = re.compile(rb'([a-zA-Z0-9_-]+)\s*=\s*"([^"]*)"')


def parse_attrs(raw_attrs: bytes) -> dict[str, str]:
    out = {}
    for m in ATTR_RE.finditer(raw_attrs):
        out[m.group(1).decode("ascii", "replace").lower()] = m.group(2).decode("utf-8", "replace")
    return out


def strip_cdata(raw_bytes: bytes) -> bytes:
    body = raw_bytes
    if body.startswith(b"<![CDATA[") and body.endswith(b"]]>"):
        return body[9:-3].replace(b"]]]]><![CDATA[>", b"]]>")
    s = body.strip()
    if s.startswith(b"/*<![CDATA[*/") and s.endswith(b"/*]]>*/"):
        return s[13:-7]
    if s.startswith(b"<![CDATA[") and s.endswith(b"]]>"):
        return s[9:-3].replace(b"]]]]><![CDATA[>", b"]]>")
    return body


def decode_payload(raw_bytes: bytes, attrs: dict[str, str], is_xml: bool) -> tuple[bytes, str]:
    """Decode an embedded offline payload block according to its encoding."""
    enc = attrs.get("data-enc", "").lower()
    body = strip_cdata(raw_bytes)
    pid = attrs.get("id", "")

    if pid == "p-loader" and not enc:
        s = body.decode("ascii").strip()
        try:
            b64 = base64.b64decode(s)
            if b64[:4] == b"\x00asm":
                return b64, "base64"
        except Exception:
            pass
        if hasattr(mxz, "html85_decode"):
            try:
                return mxz.html85_decode(s), "html85"
            except Exception:
                pass
        return base64.b64decode(s), "base64"

    if enc in ("uutf4", "uutf4-html") and hasattr(mxz, "uutf4_html_decode"):
        return mxz.uutf4_html_decode(body.decode("utf-8")), "uutf4"
    if enc in ("xutf3", "xutf3-xml") and hasattr(mxz, "xutf3_xml_decode"):
        return mxz.xutf3_xml_decode(body.decode("utf-8")), "xutf3"
    if enc in ("uutf", "uutf-html") and hasattr(mxz, "uutf_html_decode"):
        return mxz.uutf_html_decode(body.decode("utf-8")), "uutf"
    if enc in ("xutf2", "xutf2-xml") and hasattr(mxz, "xutf2_xml_decode"):
        return mxz.xutf2_xml_decode(body.decode("utf-8")), "xutf2"
    if enc in ("win1252", "w1252"):
        return mxz.win1252_html_decode(body), "win1252"
    if enc in ("xutf", "xml-utf8", "xml"):
        return mxz.xml_utf8_decode(body.decode("utf-8")), "xutf"
    if enc in ("b122", "base122"):
        return mxz.base122_html_decode(body.decode("utf-8")), "b122"
    if enc in ("base64", "b64"):
        return base64.b64decode(body), "base64"

    if is_xml:
        return mxz.xml_utf8_decode(body.decode("utf-8")), "xutf"
    try:
        txt = body.decode("utf-8")
        return mxz.base122_html_decode(txt), "b122"
    except Exception:
        return mxz.win1252_html_decode(body), "win1252"


def probe_audio_bytes(blob: bytes) -> tuple[Literal["PASS", "FAIL", "SKIP"], str]:
    """Run ffprobe + ffmpeg full null decode on audio bytes."""
    if not FFPROBE_BIN.is_file() or not FFMPEG_BIN.is_file():
        return "SKIP", "ffmpeg/ffprobe unavailable"
    with tempfile.NamedTemporaryFile(suffix=".audio", delete=False) as tf:
        tf.write(blob)
        tmp = tf.name
    try:
        p = subprocess.run(
            [
                str(FFPROBE_BIN),
                "-v",
                "error",
                "-select_streams",
                "a:0",
                "-show_entries",
                "format=format_name:stream=codec_name,sample_rate,channels,duration",
                "-of",
                "json",
                tmp,
            ],
            capture_output=True,
            text=True,
            timeout=20,
        )
        if p.returncode != 0:
            return "FAIL", f"ffprobe failed: {(p.stderr or p.stdout).strip()}"
        info = json.loads(p.stdout or "{}")
        fmt_name = (info.get("format") or {}).get("format_name", "?")
        st = (info.get("streams") or [{}])[0]
        codec = st.get("codec_name", "unknown")
        sr = st.get("sample_rate", "?")
        ch = st.get("channels", "?")
        dur = st.get("duration", "?")
        d = subprocess.run(
            [str(FFMPEG_BIN), "-v", "error", "-i", tmp, "-f", "null", "-"],
            capture_output=True,
            text=True,
            timeout=25,
        )
        if d.returncode != 0 or d.stderr.strip():
            return "FAIL", f"ffmpeg decode error ({codec}): {d.stderr.strip()}"
        if codec not in ("vorbis", "opus", "mp3", "aac", "flac", "pcm_s16le", "pcm_f32le", "pcm_u8"):
            return "FAIL", f"unsupported browser WebAudio codec {codec!r}"
        return "PASS", f"{codec}({fmt_name}) {sr}Hz {ch}ch {dur}s"
    finally:
        try:
            os.unlink(tmp)
        except OSError:
            pass


def _run_node_json(js_code: str, arg_obj: dict, timeout: int = 90) -> tuple[bool, dict | str]:
    if not NODE_BIN.is_file():
        return False, "node binary missing"
    with tempfile.TemporaryDirectory(prefix="offcheck-") as td:
        script_path = os.path.join(td, "probe.js")
        arg_path = os.path.join(td, "arg.json")
        Path(script_path).write_text(js_code, encoding="utf-8")
        Path(arg_path).write_text(json.dumps(arg_obj), encoding="utf-8")
        p = subprocess.run(
            [str(NODE_BIN), script_path, arg_path],
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        if p.returncode != 0:
            return False, (p.stderr or p.stdout).strip()
        lines = [ln for ln in p.stdout.splitlines() if ln.strip()]
        if not lines:
            return False, "empty stdout from node probe"
        try:
            return True, json.loads(lines[-1])
        except Exception as e:
            return False, f"invalid JSON from node probe ({e}): {lines[-1][:200]}"


def verify_bundle(
    bundle_path: Path,
    expect_experiment: list[str] | None = None,
    expect_no_experiment: bool = False,
    sample_audio: int = 12,
    check_js_syntax: bool = True,
) -> tuple[bool, dict]:
    errors: list[str] = []
    warnings: list[str] = []
    skips: list[str] = []

    def check_audio_samples(label, samples, total):
        details = []
        failures_before = len(errors)
        for name, blob in samples:
            status, detail = probe_audio_bytes(blob)
            if status == "SKIP":
                skips.append(f"{label} ffprobe/ffmpeg decode: {detail}")
                return
            if status == "FAIL":
                errors.append(f"{label} {name} invalid: {detail}")
            else:
                details.append(detail)
        if len(errors) != failures_before:
            return
        if not details:
            skips.append(f"{label} ffprobe/ffmpeg decode: no samples")
            return
        codecs = sorted({d.split()[0] for d in details})
        print(f"  [PASS] {label} ffprobe/ffmpeg decode ({len(details)}/{total} sampled, "
              f"codecs={codecs}, ex={details[0]})")

    raw = bundle_path.read_bytes()
    size = len(raw)
    suffix = bundle_path.suffix.lower()
    is_xml = suffix in (".xhtml", ".xml", ".svg")
    is_win1252 = b'charset="windows-1252"' in raw[:4096].lower() or b"charset=windows-1252" in raw[:4096].lower()
    zig_str = str(ZIG_BIN) if ZIG_BIN.is_file() else None

    print(f"\n=== Auditing {bundle_path.name} ({size:,} B / {size / 1_000_000:.2f} MB) ===")
    base_ref = BASELINE_BYTES.get(bundle_path.name)
    if base_ref:
        delta = size - base_ref
        pct = (delta / base_ref) * 100.0
        print(f"  [SIZE] vs original baseline ({base_ref:,} B): {delta:+,} B ({pct:+.2f}%)")

    # 1. Strict XML well-formedness check for XHTML/XML/SVG
    if is_xml:
        try:
            parser = expat.ParserCreate()
            parser.Parse(raw, True)
            print("  [PASS] expat strict XML well-formedness")
        except Exception as e:
            errors.append(f"expat XML parse FAILED: {e}")

    # 2. Extract all <script> blocks & verify safety
    scripts = []
    payloads: dict[str, tuple[dict[str, str], bytes]] = {}
    exec_scripts_checked = 0
    total_payload_bytes = 0
    for m in SCRIPT_TAG_RE.finditer(raw):
        attrs = parse_attrs(m.group(1))
        body = m.group(2)
        sid = attrs.get("id", "")
        stype = attrs.get("type", "").lower()
        scripts.append((sid, stype, attrs, body, m.start(), m.end()))
        if sid.startswith("p-"):
            payloads[sid] = (attrs, body)
            total_payload_bytes += len(m.group(0))
        else:
            exec_scripts_checked += 1
            check_body = strip_cdata(body) if is_xml else body
            if b"</script" in check_body.lower():
                errors.append(f"inline script #{exec_scripts_checked} (id={sid!r}) contains raw '</script'")
            if b"<!--" in check_body:
                errors.append(f"inline script #{exec_scripts_checked} (id={sid!r}) contains raw '<!--'")
            if b"]]>" in check_body:
                errors.append(f"inline script #{exec_scripts_checked} (id={sid!r}) contains raw ']]>'")
            if b".innerHTML" in check_body:
                errors.append(f"inline script #{exec_scripts_checked} (id={sid!r}) contains forbidden '.innerHTML'")

    shell_bytes = size - total_payload_bytes
    breakdown = {"total": size, "shell": shell_bytes, "payloads": {}}
    print(f"  [INFO] shell={shell_bytes:,} B | payload blocks={len(payloads)} | exec scripts={exec_scripts_checked}")
    for pid, (attrs, body) in sorted(payloads.items()):
        breakdown["payloads"][pid] = len(body)
        print(f"    - {pid}: {len(body):,} B (attrs={attrs})")

    # 3. Check metadata / webcraft-version / auth-vault ordering / experiment tags
    head_snip = raw[: min(size, 300_000)].decode("latin-1", "replace")
    has_version_meta = 'name="webcraft-version"' in head_snip or "webcraft-version" in head_snip
    if not has_version_meta:
        warnings.append("no webcraft-version metadata found in head")

    exec_bodies = [
        (strip_cdata(body) if is_xml else body)
        for sid, stype, attrs, body, _, _ in scripts
        if not sid.startswith("p-")
    ]
    vault_idx = next((i for i, b in enumerate(exec_bodies) if b"__webcraftAuthVault" in b or b"__webcraftAuthGuard" in b), -1)
    if vault_idx == 0 or (is_xml and vault_idx == 1 and b"http://www.w3.org/1999/xhtml" in exec_bodies[0] and len(exec_bodies[0]) < 1500):
        print(f"  [PASS] auth-vault is FIRST app script in document (exec#{vault_idx})")
        vault_head = exec_bodies[vault_idx][:256]
        if b'"use strict"' in vault_head or b"'use strict'" in vault_head:
            print('  [PASS] auth-vault preserves strict mode ("use strict")')
        else:
            errors.append('auth-vault is missing "use strict" directive (sloppy-mode security hazard!)')
    else:
        errors.append(f"auth-vault (__webcraftAuthVault/__webcraftAuthGuard) is NOT first app script (vault_idx={vault_idx})!")

    m_exp = re.search(r'<meta\s+name="webcraft-experiments?"\s+content="([^"]*)"', head_snip, re.I)
    found_exps = [x.strip() for x in m_exp.group(1).split(",") if x.strip()] if m_exp else []
    english_only_active = "english-only" in found_exps
    if expect_no_experiment and found_exps:
        errors.append(f"default build unexpectedly has experiments enabled: {found_exps}")
    if expect_experiment:
        for exp in expect_experiment:
            if exp == "all-size":
                needed = ("super-compressed-audio", "compact-textures", "english-only")
                if not (exp in found_exps or all(n in found_exps for n in needed)):
                    errors.append(f"expected experiment 'all-size' not found in HTML metadata (found={found_exps})")
            elif exp not in found_exps and exp not in head_snip:
                errors.append(f"expected experiment {exp!r} not found in HTML metadata (found={found_exps})")
        print(f"  [PASS] experiment metadata present: {found_exps or expect_experiment}")

    # 3b. Validate p-boot (Pass 2 b64-dr raw-deflate) OR legacy p-loader WASM32
    loader_wasm: bytes | None = None
    inline_loader_js: str | None = None
    boot_scripts: list[tuple[str, bytes]] = []
    if "p-boot" in payloads:
        pb_attrs, pb_body = payloads["p-boot"]
        try:
            slots = moff._unpack_p_boot(strip_cdata(pb_body).decode("ascii"))
            if len(slots) < 6:
                errors.append(f"p-boot expected >=6 slots, got {len(slots)}")
            else:
                loader_wasm = slots[0]
                if len(loader_wasm) > 0 and loader_wasm[:4] != b"\x00asm":
                    errors.append(f"p-boot/slot[0] loader_wasm invalid magic {loader_wasm[:8]!r}")
                css_txt = slots[1].decode("utf-8")
                if "</style" in css_txt.lower() or "]]>" in css_txt:
                    errors.append("p-boot/slot[1] CSS contains forbidden </style or ]]>")
                slot_names = ["p-boot/loader_js", "p-boot/blobstore_js", "p-boot/shell_js", "p-boot/boot_shell_js"]
                for si, sb in enumerate(slots[2:]):
                    sn = slot_names[si] if si < len(slot_names) else f"p-boot/script_{si}"
                    boot_scripts.append((sn, sb))
                inline_loader_js = slots[2].decode("utf-8")
                print(
                    f"  [PASS] p-boot (b64-dr): {len(pb_body):,} B -> {len(slots)} slots "
                    f"(loader_wasm={len(loader_wasm):,} B, css={len(slots[1]):,} B, js={len(slots) - 2})"
                )
        except Exception as e:
            errors.append(f"p-boot unpack FAILED: {e}")
    elif "p-loader" in payloads:
        l_attrs, l_body = payloads["p-loader"]
        try:
            loader_wasm, l_enc = decode_payload(l_body, l_attrs, is_xml)
            if loader_wasm[:4] != b"\x00asm":
                errors.append(f"p-loader decoded({l_enc}) invalid WASM magic {loader_wasm[:8]!r}")
            else:
                print(f"  [PASS] p-loader decode({l_enc}): valid WASM ({len(loader_wasm):,} B)")
        except Exception as e:
            errors.append(f"p-loader decode FAILED: {e}")
        inline_loader_js = next(
            (b.decode("utf-8", "replace") for b in exec_bodies if b"__minecraftDecodeBase64" in b or b"__minecraftUnpackWsc03" in b or b"__minecraftXZRawDecode" in b),
            None,
        )
    else:
        errors.append("missing both 'p-boot' and 'p-loader' payload blocks")

    # 4. Decode & decompress p-wasm, p-rest, and p-ppmd (Pass 2 PP7P01)
    unpacked_entries: dict[str, bytes] = {}
    rest_raw_text: str | None = None
    rest_enc_used: str = ""
    rest_comp_bytes: bytes | None = None
    ppmd_raw_bytes: bytes | None = None
    ppmd_py_shas: dict[str, str] = {}
    wasm_unpacked_sha: str | None = None

    ppmd_dec_cb = lambda c, n, o, m: mxz.ppmd7_decode(c, n, order=o, mem_mb=m, zig=zig_str)

    for pid in ("p-wasm", "p-rest"):
        if pid not in payloads:
            errors.append(f"missing required payload block {pid!r}")
            continue
        attrs, body = payloads[pid]
        if is_win1252 and "data-enc" not in attrs and not is_xml:
            attrs = dict(attrs, **{"data-enc": "win1252"})
        try:
            comp, enc_used = decode_payload(body, attrs, is_xml)
            if pid == "p-rest":
                rest_raw_text = strip_cdata(body).decode("utf-8", "replace")
                rest_enc_used = enc_used
                rest_comp_bytes = comp
            magic8 = comp[:8]
            valid_magics = (
                mxz.CONTAINER_MAGIC,
                mxz.GZIP_CONTAINER_MAGIC,
                getattr(mxz, "DEFLATE_CONTAINER_MAGIC", b"MCDC001\x00"),
                getattr(mxz, "RAW_CONTAINER_MAGIC", b"MCSC001\x00"),
            )
            if magic8 in valid_magics:
                entries_dict = mxz.unpack_container(comp)
                raw_total = sum(len(v) for v in entries_dict.values())
                print(
                    f"  [PASS] {pid} decode({enc_used}) + container({magic8[:4].decode()}): "
                    f"{len(body):,} -> {len(comp):,} packed -> {raw_total:,} raw B ({len(entries_dict)} entries)"
                )
                for name, data in entries_dict.items():
                    unpacked_entries[name] = data
                    if name == "wsc05":
                        wasm_out = wsc05.unpack_wsc05(data, ppmd_decode=ppmd_dec_cb)
                        unpacked_entries["wasm"] = wasm_out
                        wasm_unpacked_sha = hashlib.sha256(wasm_out).hexdigest()
                        if wasm_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wsc05: unpacked WASM has invalid magic {wasm_out[:4]!r}")
                        else:
                            print(f"      * wsc05 -> wasm: valid WASM ({len(data):,} WSC05 -> {len(wasm_out):,} B, sha={wasm_unpacked_sha[:16]})")
                    elif name == "wsc04":
                        wasm_out = wsc04.unpack_wsc04(data, ppmd_decode=ppmd_dec_cb)
                        unpacked_entries["wasm"] = wasm_out
                        wasm_unpacked_sha = hashlib.sha256(wasm_out).hexdigest()
                        if wasm_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wsc04: unpacked WASM has invalid magic {wasm_out[:4]!r}")
                        else:
                            print(f"      * wsc04 -> wasm: valid WASM ({len(data):,} WSC04 -> {len(wasm_out):,} B, sha={wasm_unpacked_sha[:16]})")
                    elif name == "wsc03":
                        wasm_out = wsc03.unpack_wsc03(data)
                        unpacked_entries["wasm"] = wasm_out
                        wasm_unpacked_sha = hashlib.sha256(wasm_out).hexdigest()
                        if wasm_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wsc03: unpacked WASM has invalid magic {wasm_out[:4]!r}")
                        else:
                            print(f"      * wsc03 -> wasm: valid WASM ({len(data):,} WSC03 -> {len(wasm_out):,} B, sha={wasm_unpacked_sha[:16]})")
                    elif name == "wsc01":
                        wasm_out = mxz.unpack_wasm_c01(data)
                        unpacked_entries["wasm"] = wasm_out
                        wasm_unpacked_sha = hashlib.sha256(wasm_out).hexdigest()
                        if wasm_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wsc01: unpacked WASM has invalid magic {wasm_out[:4]!r}")
                        else:
                            print(f"      * wsc01 -> wasm: valid WASM ({len(data):,} WSC01 -> {len(wasm_out):,} B)")
                    elif name == "wgsl_wsc05":
                        wgsl_out = wsc05.unpack_wsc05(data)
                        unpacked_entries["wgsl_wasm_unpacked"] = wgsl_out
                        if wgsl_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wgsl_wsc05: unpacked WASM has invalid magic {wgsl_out[:4]!r}")
                        else:
                            print(f"      * wgsl_wsc05 -> wgsl_wasm: valid WASM ({len(data):,} WSC05 -> {len(wgsl_out):,} B)")
                    elif name == "wgsl_wsc04":
                        wgsl_out = wsc04.unpack_wsc04(data)
                        unpacked_entries["wgsl_wasm_unpacked"] = wgsl_out
                        if wgsl_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wgsl_wsc04: unpacked WASM has invalid magic {wgsl_out[:4]!r}")
                        else:
                            print(f"      * wgsl_wsc04 -> wgsl_wasm: valid WASM ({len(data):,} WSC04 -> {len(wgsl_out):,} B)")
                    elif name == "wgsl_wsc03":
                        wgsl_out = wsc03.unpack_wsc03(data)
                        unpacked_entries["wgsl_wasm_unpacked"] = wgsl_out
                        if wgsl_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/wgsl_wsc03: unpacked WASM has invalid magic {wgsl_out[:4]!r}")
                        else:
                            print(f"      * wgsl_wsc03 -> wgsl_wasm: valid WASM ({len(data):,} WSC03 -> {len(wgsl_out):,} B)")
                    elif name.startswith("wsc5_b64_"):
                        hoist_out = wsc05.unpack_wsc05(data)
                        unpacked_entries[name + "_unpacked"] = hoist_out
                        if hoist_out[:4] != b"\x00asm":
                            errors.append(f"{pid}/{name}: unpacked hoisted WASM invalid magic {hoist_out[:4]!r}")
                        else:
                            print(f"      * {name} -> hoisted wasm: valid WASM ({len(data):,} WSC05 -> {len(hoist_out):,} B)")
                    elif name.startswith("wasm_b64_") or name.endswith(".wasm") or name == "wasm" or name.endswith("_wasm"):
                        if data[:4] != b"\x00asm":
                            errors.append(f"{pid}/{name}: invalid WASM magic {data[:4]!r}")
                        else:
                            if name == "wasm":
                                wasm_unpacked_sha = hashlib.sha256(data).hexdigest()
                            print(f"      * {name}: valid WASM ({len(data):,} B)")
                    else:
                        print(f"      * {name}: {len(data):,} B")
            elif comp[:6] == b"\xfd7zXZ\x00":
                decomp = lzma.decompress(comp)
                print(f"  [PASS] {pid} decode({enc_used}) + raw XZ: {len(body):,} -> {len(comp):,} XZ -> {len(decomp):,} raw B")
                if decomp[:4] == b"\x00asm":
                    unpacked_entries["wasm"] = decomp
                    wasm_unpacked_sha = hashlib.sha256(decomp).hexdigest()
                elif decomp[:8] == mxz.MAGIC:
                    for name, data in mxz.unpack_archive(decomp).items():
                        unpacked_entries[name] = data
                else:
                    unpacked_entries[pid] = decomp
            else:
                errors.append(f"{pid} unknown container magic {magic8!r}")
        except Exception as e:
            errors.append(f"{pid} decode/decompress FAILED: {e}")

    # 4aa. Validate the optional mod-engine Wasm transport independently from
    # the main archive. Default engine builds remain gzip and use the same
    # check, while engine-wsc05 bundles must roundtrip MCXC -> WSC05 -> Wasm.
    if "p-engine" in payloads:
        try:
            engine_meta = json.loads(strip_cdata(payloads["p-engine"][1]).decode("utf-8"))
            if not isinstance(engine_meta, dict):
                raise ValueError("p-engine metadata is not an object")
            if "p-engine-wasm" not in payloads:
                raise ValueError("p-engine metadata exists without p-engine-wasm")
            ew_attrs, ew_body = payloads["p-engine-wasm"]
            if is_win1252 and "data-enc" not in ew_attrs and not is_xml:
                ew_attrs = dict(ew_attrs, **{"data-enc": "win1252"})
            ew_packed, ew_enc = decode_payload(ew_body, ew_attrs, is_xml)
            ew_format = engine_meta.get("wasmFormat", "gzip")
            if ew_format == "wsc05-xz":
                ew_entries = mxz.unpack_container(ew_packed)
                ew_flat = ew_entries.get("wsc05")
                if not ew_flat:
                    raise ValueError("WSC05 engine MCXC has no wsc05 entry")
                ew_raw = wsc05.unpack_wsc05(ew_flat, ppmd_decode=ppmd_dec_cb)
                if ew_raw[:4] != b"\0asm":
                    raise ValueError("WSC05 engine Wasm has invalid magic")
                if engine_meta.get("wasmSha256") != hashlib.sha256(ew_raw).hexdigest():
                    raise ValueError("WSC05 engine Wasm SHA-256 metadata mismatch")
                if engine_meta.get("wasmRawSize") != len(ew_raw):
                    raise ValueError("WSC05 engine raw size metadata mismatch")
                if engine_meta.get("wasmWsc05Size") != len(ew_flat):
                    raise ValueError("WSC05 engine transform size metadata mismatch")
                if engine_meta.get("wasmPackedSize") != len(ew_packed):
                    raise ValueError("WSC05 engine packed size metadata mismatch")
                print(
                    f"  [PASS] p-engine-wasm decode({ew_enc}) + MCXC/WSC05 roundtrip: "
                    f"{len(ew_packed):,} packed -> {len(ew_flat):,} WSC05 -> {len(ew_raw):,} Wasm B"
                )
            elif ew_format == "xz":
                ew_entries = mxz.unpack_container(ew_packed)
                ew_raw = ew_entries.get("wasm")
                if not ew_raw or ew_raw[:4] != b"\0asm":
                    raise ValueError("XZ engine MCXC has no valid wasm entry")
                if engine_meta.get("wasmSha256") != hashlib.sha256(ew_raw).hexdigest():
                    raise ValueError("XZ engine Wasm SHA-256 metadata mismatch")
                if engine_meta.get("wasmRawSize") != len(ew_raw):
                    raise ValueError("XZ engine raw size metadata mismatch")
                if engine_meta.get("wasmPackedSize") != len(ew_packed):
                    raise ValueError("XZ engine packed size metadata mismatch")
                print(
                    f"  [PASS] p-engine-wasm decode({ew_enc}) + MCXC/XZ roundtrip: "
                    f"{len(ew_packed):,} packed -> {len(ew_raw):,} Wasm B"
                )
            elif ew_format == "gzip":
                ew_raw = gzip.decompress(ew_packed)
                if ew_raw[:4] != b"\0asm":
                    raise ValueError("gzip engine Wasm has invalid magic")
                if engine_meta.get("wasmSha256") and engine_meta["wasmSha256"] != hashlib.sha256(ew_raw).hexdigest():
                    raise ValueError("gzip engine Wasm SHA-256 metadata mismatch")
                print(f"  [PASS] p-engine-wasm decode({ew_enc}) + gzip: {len(ew_packed):,} -> {len(ew_raw):,} B")
            else:
                raise ValueError(f"unsupported p-engine wasmFormat {ew_format!r}")
            engine_sizes = engine_meta.get("sizes") if isinstance(engine_meta.get("sizes"), dict) else {}
            for part in engine_meta.get("xzParts", []):
                if part not in ("classes", "mixins", "table"):
                    raise ValueError(f"unsupported engine xzParts entry {part!r}")
                pid = "p-engine-" + part
                if pid not in payloads:
                    raise ValueError(f"p-engine metadata lists missing {pid}")
                ep_attrs, ep_body = payloads[pid]
                if is_win1252 and "data-enc" not in ep_attrs and not is_xml:
                    ep_attrs = dict(ep_attrs, **{"data-enc": "win1252"})
                ep_packed, ep_enc = decode_payload(ep_body, ep_attrs, is_xml)
                ep_raw = mxz.unpack_container(ep_packed).get(part)
                if not ep_raw:
                    raise ValueError(f"{pid} MCXC has no {part} entry")
                if part in engine_sizes and engine_sizes[part] != len(ep_raw):
                    raise ValueError(f"{pid} raw size differs from sizes metadata")
                print(f"  [PASS] {pid} decode({ep_enc}) + MCXC/XZ: {len(ep_packed):,} -> {len(ep_raw):,} B")
        except Exception as e:
            errors.append(f"p-engine-wasm decode/decompress FAILED: {e}")

    # 4a. Unpack p-ppmd (Pass 2 PP7P01 container)
    if "p-ppmd" in payloads:
        p_attrs, p_body = payloads["p-ppmd"]
        if is_win1252 and "data-enc" not in p_attrs and not is_xml:
            p_attrs = dict(p_attrs, **{"data-enc": "win1252"})
        try:
            ppmd_comp, p_enc = decode_payload(p_body, p_attrs, is_xml)
            ppmd_raw_bytes = ppmd_comp
            ppmd_entries = mxz.unpack_ppmd7_pack(ppmd_comp, zig=zig_str)
            p_raw_total = sum(len(v) for v in ppmd_entries.values())
            print(
                f"  [PASS] p-ppmd decode({p_enc}) + PP7P01: "
                f"{len(p_body):,} -> {len(ppmd_comp):,} packed -> {p_raw_total:,} raw B ({len(ppmd_entries)} entries)"
            )
            for name, data in ppmd_entries.items():
                ppmd_py_shas[name] = hashlib.sha256(data).hexdigest()
                if name == "js_all":
                    js_sub = mxz.unpack_archive(data)
                    print(f"      * js_all (MCXZ): {len(data):,} B ({len(js_sub)} scripts)")
                    for jk, jv in js_sub.items():
                        unpacked_entries[jk] = jv
                else:
                    unpacked_entries[name] = data
                    print(f"      * {name}: {len(data):,} B")
            if "json_nl" in unpacked_entries and "assets_other" in unpacked_entries and "assets_nonpng" not in unpacked_entries:
                j_b = unpacked_entries["json_nl"]
                o_b = unpacked_entries["assets_other"]
                unpacked_entries["assets_nonpng"] = struct.pack("<II", len(j_b), len(o_b)) + j_b + o_b
        except Exception as e:
            errors.append(f"p-ppmd decode/unpack FAILED: {e}")

    # 4b. Verify __minecraftReadJvmModSources hook & __minecraftOffline flag (inline shell, p-boot scripts, OR unpacked js_boot_main)
    has_inline_jvm_hook = any(b"__minecraftReadJvmModSources" in b for b in exec_bodies)
    has_boot_jvm_hook = any(b"__minecraftReadJvmModSources" in sb for _, sb in boot_scripts)
    has_packed_jvm_hook = b"__minecraftReadJvmModSources" in unpacked_entries.get("js_boot_main", b"")
    if has_inline_jvm_hook or has_boot_jvm_hook or has_packed_jvm_hook:
        loc = "inline boot shell" if has_inline_jvm_hook else ("p-boot" if has_boot_jvm_hook else "js_boot_main")
        print(f"  [PASS] offline server-side mod source hook (__minecraftReadJvmModSources) present in {loc}")
    else:
        errors.append("missing __minecraftReadJvmModSources hook in inline shell, p-boot, and js_boot_main!")
    offline_flag_re = re.compile(rb"\b__minecraftOffline\s*=")
    has_offline_flag = (
        any(offline_flag_re.search(b) for b in exec_bodies)
        or any(offline_flag_re.search(sb) for _, sb in boot_scripts)
        or bool(offline_flag_re.search(unpacked_entries.get("js_boot_main", b"")))
    )
    if has_offline_flag:
        print("  [PASS] offline server-worker flag (window.__minecraftOffline) set")
    else:
        errors.append("missing window.__minecraftOffline = true flag (WebWorkerLifecycle.isWorkerHttpImportScriptsJs would skip server mods over HTTP!)")

    # 4c. Cross-verify embedded loader (uutf4/xutf3/b64 streaming, PPMd7, WSC) + V8 WASM compile in Node
    if not NODE_BIN.is_file():
        skips.append("embedded WASM/loader cross-check: Node unavailable")
    elif loader_wasm is not None and inline_loader_js:
        with tempfile.TemporaryDirectory(prefix="offwasm-") as td:
            loader_wasm_path = ""
            if len(loader_wasm) > 0:
                loader_wasm_path = os.path.join(td, "loader.wasm")
                Path(loader_wasm_path).write_bytes(loader_wasm)
            loader_js_path = os.path.join(td, "loader.js")
            Path(loader_js_path).write_text(inline_loader_js, encoding="utf-8")

            arg: dict = {
                "loaderWasm": loader_wasm_path,
                "loaderJs": loader_js_path,
                "restEnc": rest_enc_used,
            }
            if rest_raw_text and rest_comp_bytes and rest_enc_used in ("uutf4", "xutf3"):
                rest_txt_path = os.path.join(td, "rest.txt")
                Path(rest_txt_path).write_bytes(rest_raw_text.encode("utf-8"))
                arg["restTxtPath"] = rest_txt_path
                arg["restSha"] = hashlib.sha256(rest_comp_bytes).hexdigest()
            elif rest_raw_text and rest_comp_bytes and rest_enc_used in ("base64", "b64") and rest_comp_bytes[:8] in (
                mxz.GZIP_CONTAINER_MAGIC,
                getattr(mxz, "DEFLATE_CONTAINER_MAGIC", b"MCDC001\x00"),
                getattr(mxz, "RAW_CONTAINER_MAGIC", b"MCSC001\x00"),
            ):
                rest_txt_path = os.path.join(td, "rest.b64")
                Path(rest_txt_path).write_bytes(rest_raw_text.encode("ascii"))
                arg["restB64Path"] = rest_txt_path
                arg["restRawLen"] = struct.unpack_from("<I", rest_comp_bytes, 8)[0]
                if "meta" in unpacked_entries:
                    arg["restMetaSha"] = hashlib.sha256(unpacked_entries["meta"]).hexdigest()

            if ppmd_raw_bytes and ppmd_py_shas:
                ppmd_path = os.path.join(td, "ppmd.bin")
                Path(ppmd_path).write_bytes(ppmd_raw_bytes)
                arg["ppmdPath"] = ppmd_path
                arg["ppmdShas"] = ppmd_py_shas

            if "wsc05" in unpacked_entries and "wasm" in unpacked_entries:
                p = os.path.join(td, "classes.wsc05")
                Path(p).write_bytes(unpacked_entries["wsc05"])
                arg["wsc05Path"] = p
                arg["wsc05Sha"] = hashlib.sha256(unpacked_entries["wasm"]).hexdigest()
            elif "wsc04" in unpacked_entries and "wasm" in unpacked_entries:
                p = os.path.join(td, "classes.wsc04")
                Path(p).write_bytes(unpacked_entries["wsc04"])
                arg["wsc04Path"] = p
                arg["wsc04Sha"] = hashlib.sha256(unpacked_entries["wasm"]).hexdigest()
            elif "wsc03" in unpacked_entries and "wasm" in unpacked_entries:
                p = os.path.join(td, "classes.wsc03")
                Path(p).write_bytes(unpacked_entries["wsc03"])
                arg["wsc03Path"] = p
                arg["wsc03Sha"] = hashlib.sha256(unpacked_entries["wasm"]).hexdigest()
            elif "wsc01" in unpacked_entries and "wasm" in unpacked_entries:
                p = os.path.join(td, "classes.wsc01")
                Path(p).write_bytes(unpacked_entries["wsc01"])
                arg["wsc01Path"] = p
                arg["wsc01Sha"] = hashlib.sha256(unpacked_entries["wasm"]).hexdigest()
            elif "wasm" in unpacked_entries:
                p = os.path.join(td, "classes.wasm")
                Path(p).write_bytes(unpacked_entries["wasm"])
                arg["rawWasmPath"] = p
                arg["rawWasmSha"] = hashlib.sha256(unpacked_entries["wasm"]).hexdigest()

            if "wgsl_wsc05" in unpacked_entries and "wgsl_wasm_unpacked" in unpacked_entries:
                p = os.path.join(td, "wgsl.wsc05")
                Path(p).write_bytes(unpacked_entries["wgsl_wsc05"])
                arg["wgslWsc05Path"] = p
                arg["wgslSha"] = hashlib.sha256(unpacked_entries["wgsl_wasm_unpacked"]).hexdigest()
            elif "wgsl_wsc04" in unpacked_entries and "wgsl_wasm_unpacked" in unpacked_entries:
                p = os.path.join(td, "wgsl.wsc04")
                Path(p).write_bytes(unpacked_entries["wgsl_wsc04"])
                arg["wgslWsc04Path"] = p
                arg["wgslSha"] = hashlib.sha256(unpacked_entries["wgsl_wasm_unpacked"]).hexdigest()
            elif "wgsl_wsc03" in unpacked_entries and "wgsl_wasm_unpacked" in unpacked_entries:
                p = os.path.join(td, "wgsl.wsc03")
                Path(p).write_bytes(unpacked_entries["wgsl_wsc03"])
                arg["wgslWsc03Path"] = p
                arg["wgslSha"] = hashlib.sha256(unpacked_entries["wgsl_wasm_unpacked"]).hexdigest()

            hoisted_checks = []
            for hk, hv in sorted(unpacked_entries.items()):
                if hk.startswith("wsc5_b64_") and not hk.endswith("_unpacked"):
                    hp = os.path.join(td, f"{hk}.wsc05")
                    Path(hp).write_bytes(hv)
                    hoisted_checks.append({
                        "name": hk,
                        "kind": "wsc05",
                        "path": hp,
                        "sha": hashlib.sha256(unpacked_entries[hk + "_unpacked"]).hexdigest(),
                    })
                elif hk.startswith("wasm_b64_"):
                    hp = os.path.join(td, f"{hk}.wasm")
                    Path(hp).write_bytes(hv)
                    hoisted_checks.append({"name": hk, "kind": "raw", "path": hp})
            if hoisted_checks:
                arg["hoistedWasms"] = hoisted_checks

            for wkey in ("limg_wasm", "limg5_wasm", "limg6_wasm", "uhex_wasm", "ogvp_wasm"):
                if wkey in unpacked_entries:
                    p = os.path.join(td, f"{wkey}.wasm")
                    Path(p).write_bytes(unpacked_entries[wkey])
                    arg[wkey] = p

            probe_js = r"""
const fs = require('fs'), crypto = require('crypto'), vm = require('vm');
const arg = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
(async () => {
  const res = { ok: true, errs: [] };
  let lwMod = null, lwExports = [];
  if (arg.loaderWasm) {
    const lwBytes = new Uint8Array(fs.readFileSync(arg.loaderWasm));
    lwMod = new WebAssembly.Module(lwBytes);
    const lwImports = WebAssembly.Module.imports(lwMod).length;
    lwExports = WebAssembly.Module.exports(lwMod).map(e => e.name);
    res.loaderImports = lwImports;
    if (lwImports !== 0) res.errs.push('loader_wasm has non-zero imports: ' + lwImports);
    for (const req of ['decode', 'malloc']) {
      if (!lwExports.includes(req)) res.errs.push('loader_wasm missing export: ' + req);
    }
  } else {
    res.loaderImports = 'none';
  }
  const ctx = {
    Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array,
    DataView, ArrayBuffer, Error, Math, WebAssembly, TextDecoder, TextEncoder,
    ReadableStream, DecompressionStream, Response,
    atob, btoa, Promise, Object, Array, Number, String, Boolean, RegExp, console,
  };
  ctx.globalThis = ctx;
  ctx.window = ctx;
  vm.runInNewContext(fs.readFileSync(arg.loaderJs, 'utf8'), ctx);

  if (arg.restB64Path) {
    const b64Txt = fs.readFileSync(arg.restB64Path, 'ascii');
    if (typeof ctx.__minecraftStreamB64ContainerDecode !== 'function') {
      res.errs.push('missing __minecraftStreamB64ContainerDecode in embedded loader_js');
    } else {
      const raw = await ctx.__minecraftStreamB64ContainerDecode(b64Txt);
      if (!raw || raw.byteLength !== arg.restRawLen) {
        res.errs.push('stream b64 container length mismatch: ' + (raw && raw.byteLength) + ' vs ' + arg.restRawLen);
      } else {
        const ents = ctx.__minecraftArchiveUnpack(raw);
        if (arg.restMetaSha) {
          const msha = crypto.createHash('sha256').update(ents.meta).digest('hex');
          if (msha !== arg.restMetaSha) res.errs.push('stream b64 meta SHA mismatch: ' + msha + ' vs ' + arg.restMetaSha);
        }
        res.streamB64Parity = true;
      }
    }
  }

  if (arg.restTxtPath) {
    for (const req of ['u4_inbuf', 'u4_init', 'u4_feed', 'u4_finish']) {
      if (!lwExports.includes(req)) res.errs.push('loader_wasm missing uutf4 export: ' + req);
    }
    const mode = arg.restEnc === 'xutf3' ? 1 : 0;
    const txt = fs.readFileSync(arg.restTxtPath, 'utf8');
    const dec = await ctx.__minecraftUutf4WasmDecode(txt, mode, lwMod);
    const sha = crypto.createHash('sha256').update(dec).digest('hex');
    res.u4Parity = (sha === arg.restSha);
    if (!res.u4Parity) res.errs.push('uutf4/xutf3 WASM32 decode SHA mismatch: ' + sha + ' vs ' + arg.restSha);
  }

  let ppmdFn = null;
  if (arg.ppmdPath || arg.wsc04Path || arg.wsc05Path) {
    if (!lwExports.includes('ppmd7_decode')) {
      res.errs.push('loader_wasm missing ppmd7_decode export');
    } else {
      const inst = await WebAssembly.instantiate(lwMod, {});
      ppmdFn = ctx.__minecraftMakePpmd7Decoder(inst);
    }
  }

  if (arg.ppmdPath && ppmdFn) {
    const raw = new Uint8Array(fs.readFileSync(arg.ppmdPath));
    const dv = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
    const td = new TextDecoder('utf-8', { fatal: true });
    if (td.decode(raw.subarray(0, 8)) !== 'PP7P01\0\0') {
      res.errs.push('invalid PP7P01 header in p-ppmd');
    } else {
      const count = dv.getUint32(8, true);
      let pos = 12, matched = 0;
      for (let i = 0; i < count; i++) {
        const nlen = dv.getUint16(pos, true);
        const order = raw[pos + 2], memMb = raw[pos + 3];
        const rawLen = dv.getUint32(pos + 4, true), plen = dv.getUint32(pos + 8, true);
        pos += 12;
        const name = td.decode(raw.subarray(pos, pos + nlen)); pos += nlen;
        const packed = raw.subarray(pos, pos + plen); pos += plen;
        const out = ppmdFn(packed, rawLen, order, memMb);
        const sha = crypto.createHash('sha256').update(out).digest('hex');
        if (sha !== arg.ppmdShas[name]) {
          res.errs.push('PP7P01 WASM32 parity mismatch on ' + name + ': ' + sha + ' vs ' + arg.ppmdShas[name]);
        } else {
          matched++;
        }
      }
      res.ppmdParity = (matched === Object.keys(arg.ppmdShas).length && pos === raw.length);
      res.ppmdCount = matched;
    }
  }

  if (arg.wsc05Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wsc05Path));
    const out = ctx.__minecraftUnpackWsc05(packed, ppmdFn);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const mod = await WebAssembly.compile(out, { builtins: ['js-string'] });
    res.wsc05Parity = (sha === arg.wsc05Sha);
    res.wscImports = WebAssembly.Module.imports(mod).length;
    res.wscExports = WebAssembly.Module.exports(mod).length;
    if (!res.wsc05Parity) res.errs.push('wsc05 JS+PPMd7 unpack SHA mismatch: ' + sha + ' vs ' + arg.wsc05Sha);
  } else if (arg.rawWasmPath) {
    const out = new Uint8Array(fs.readFileSync(arg.rawWasmPath));
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const mod = await WebAssembly.compile(out, { builtins: ['js-string'] });
    res.rawWasmParity = (sha === arg.rawWasmSha);
    res.wscImports = WebAssembly.Module.imports(mod).length;
    res.wscExports = WebAssembly.Module.exports(mod).length;
    if (!res.rawWasmParity) res.errs.push('raw wasm SHA mismatch');
  } else if (arg.wsc04Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wsc04Path));
    const out = ctx.__minecraftUnpackWsc04(packed, ppmdFn);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const mod = await WebAssembly.compile(out, { builtins: ['js-string'] });
    res.wsc04Parity = (sha === arg.wsc04Sha);
    res.wscImports = WebAssembly.Module.imports(mod).length;
    res.wscExports = WebAssembly.Module.exports(mod).length;
    if (!res.wsc04Parity) res.errs.push('wsc04 JS+PPMd7 unpack SHA mismatch: ' + sha + ' vs ' + arg.wsc04Sha);
  } else if (arg.wsc03Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wsc03Path));
    const out = ctx.__minecraftUnpackWsc03(packed);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const mod = await WebAssembly.compile(out, { builtins: ['js-string'] });
    res.wsc03Parity = (sha === arg.wsc03Sha);
    res.wscImports = WebAssembly.Module.imports(mod).length;
    res.wscExports = WebAssembly.Module.exports(mod).length;
    if (!res.wsc03Parity) res.errs.push('wsc03 JS unpack SHA mismatch: ' + sha + ' vs ' + arg.wsc03Sha);
  } else if (arg.wsc01Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wsc01Path));
    const out = ctx.__minecraftUnpackWsc01(packed);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const valid = WebAssembly.validate(out);
    res.wsc01Parity = (sha === arg.wsc01Sha && valid);
    if (!res.wsc01Parity) res.errs.push('wsc01 JS unpack/validate failed');
  }

  if (arg.wgslWsc05Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wgslWsc05Path));
    const out = ctx.__minecraftUnpackWsc05(packed);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const valid = WebAssembly.validate(out);
    res.wgslParity = (sha === arg.wgslSha && valid);
    res.wgslFmt = 'wgsl_wsc05';
    if (!res.wgslParity) res.errs.push('wgsl_wsc05 JS unpack/validate failed');
  } else if (arg.wgslWsc04Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wgslWsc04Path));
    const out = ctx.__minecraftUnpackWsc04(packed);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const valid = WebAssembly.validate(out);
    res.wgslParity = (sha === arg.wgslSha && valid);
    res.wgslFmt = 'wgsl_wsc04';
    if (!res.wgslParity) res.errs.push('wgsl_wsc04 JS unpack/validate failed');
  } else if (arg.wgslWsc03Path) {
    const packed = new Uint8Array(fs.readFileSync(arg.wgslWsc03Path));
    const out = ctx.__minecraftUnpackWsc03(packed);
    const sha = crypto.createHash('sha256').update(out).digest('hex');
    const valid = WebAssembly.validate(out);
    res.wgslParity = (sha === arg.wgslSha && valid);
    res.wgslFmt = 'wgsl_wsc03';
    if (!res.wgslParity) res.errs.push('wgsl_wsc03 JS unpack/validate failed');
  }

  if (Array.isArray(arg.hoistedWasms)) {
    let hOk = 0;
    for (const h of arg.hoistedWasms) {
      const b = new Uint8Array(fs.readFileSync(h.path));
      const out = h.kind === 'wsc05' ? ctx.__minecraftUnpackWsc05(b) : b;
      if (h.sha) {
        const sha = crypto.createHash('sha256').update(out).digest('hex');
        if (sha !== h.sha) { res.errs.push('hoisted ' + h.name + ' SHA mismatch'); continue; }
      }
      if (!WebAssembly.validate(out)) { res.errs.push('hoisted ' + h.name + ' invalid WASM'); continue; }
      hOk++;
    }
    res.hoistedOk = hOk;
  }

  for (const wkey of ['limg_wasm', 'limg5_wasm', 'limg6_wasm', 'uhex_wasm', 'ogvp_wasm']) {
    if (arg[wkey]) {
      const wb = new Uint8Array(fs.readFileSync(arg[wkey]));
      const m = new WebAssembly.Module(wb);
      const imps = WebAssembly.Module.imports(m).length;
      res[wkey + '_imports'] = imps;
      if (imps !== 0) res.errs.push(wkey + ' has non-zero imports: ' + imps);
    }
  }
  if (res.errs.length) res.ok = false;
  console.log(JSON.stringify(res));
})().catch(e => { console.error(e && e.stack || e); process.exit(1); });
"""
            ok, out = _run_node_json(probe_js, arg, timeout=90)
            if not ok or not isinstance(out, dict):
                errors.append(f"Node WASM/loader cross-check FAILED: {out}")
            elif not out.get("ok"):
                for e in out.get("errs", ["unknown error"]):
                    errors.append(f"Node WASM/loader check: {e}")
            else:
                parts = [f"loader_wasm(imp={out.get('loaderImports')})"]
                if out.get("u4Parity"):
                    parts.append(f"{rest_enc_used}-WASM32=EXACT")
                if out.get("streamB64Parity"):
                    parts.append("b64-stream-deflate=EXACT")
                if out.get("ppmdParity"):
                    parts.append(f"PP7P01({out.get('ppmdCount')})=WASM32-EXACT")
                if out.get("rawWasmParity"):
                    parts.append(f"raw-wasm=EXACT+V8(imp={out.get('wscImports')},exp={out.get('wscExports')})")
                if out.get("wsc05Parity"):
                    parts.append(f"wsc05=EXACT+V8(imp={out.get('wscImports')},exp={out.get('wscExports')})")
                elif out.get("wsc04Parity"):
                    parts.append(f"wsc04=EXACT+V8(imp={out.get('wscImports')},exp={out.get('wscExports')})")
                elif out.get("wsc03Parity"):
                    parts.append(f"wsc03=EXACT+V8(imp={out.get('wscImports')},exp={out.get('wscExports')})")
                elif out.get("wsc01Parity"):
                    parts.append("wsc01=EXACT+valid")
                if out.get("wgslParity"):
                    parts.append(f"{out.get('wgslFmt')}=EXACT+valid")
                if out.get("hoistedOk"):
                    parts.append(f"hoisted_wasms({out['hoistedOk']})=EXACT+valid")
                for wk in ("limg_wasm", "limg5_wasm", "limg6_wasm", "uhex_wasm", "ogvp_wasm"):
                    if f"{wk}_imports" in out:
                        parts.append(f"{wk}(imp={out[f'{wk}_imports']})")
                print("  [PASS] embedded WASM/loader cross-check: " + ", ".join(parts))

    # 5. Validate p-boot scripts + unpacked JS scripts + JSON/META02 entries
    node_bin = str(NODE_BIN) if NODE_BIN.is_file() else None
    js_errors_before = len(errors)
    js_checked = 0
    json_checked = 0
    meta_obj: dict | None = None

    def _validate_js(name: str, data: bytes, require_strict: bool) -> None:
        nonlocal js_checked
        js_checked += 1
        try:
            js_txt = data.decode("utf-8")
        except UnicodeDecodeError as e:
            errors.append(f"{name}: invalid UTF-8: {e}")
            return
        if "</script" in js_txt.lower():
            errors.append(f"{name}: contains '</script'")
        if "<!--" in js_txt:
            errors.append(f"{name}: contains '<!--'")
        if "]]>" in js_txt:
            errors.append(f"{name}: contains ']]>'")
        if ".innerHTML" in js_txt and not name.endswith("js_touch"):
            errors.append(f"{name}: contains '.innerHTML'")
        if require_strict:
            if '"use strict"' not in js_txt[:256] and "'use strict'" not in js_txt[:256]:
                errors.append(f'{name}: missing "use strict" directive (minifier stripped strict mode!)')
        if check_js_syntax and node_bin:
            with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
                tf.write(js_txt)
                tf_path = tf.name
            try:
                p = subprocess.run([node_bin, "--check", tf_path], capture_output=True, text=True, timeout=20)
                if p.returncode != 0:
                    errors.append(f"{name}: node --check FAILED: {(p.stderr or p.stdout).strip()}")
            finally:
                os.unlink(tf_path)

    for bname, bdata in boot_scripts:
        _validate_js(bname, bdata, require_strict=True)

    for name, data in sorted(unpacked_entries.items()):
        if name.startswith("js_") or name.endswith(".js") or name in ("runtime", "runtime_js"):
            _validate_js(f"unpacked {name}", data, require_strict=name.startswith("js_"))
        elif name == "meta":
            try:
                if data[:6] == b"META02":
                    meta_obj = ap.unpack_meta_v2(data)
                    json_checked += 1
                    print(
                        f"  [PASS] meta (META02): unpacked cleanly (version={meta_obj.get('version')}, "
                        f"sounds={meta_obj.get('sounds')}, wsc={meta_obj.get('wsc')}, ogvp={meta_obj.get('ogvp')})"
                    )
                elif data[:1] == b"{":
                    meta_obj = json.loads(data.decode("utf-8"))
                    json_checked += 1
                else:
                    errors.append(f"unpacked meta: unknown format {data[:8]!r}")
            except Exception as e:
                errors.append(f"unpacked meta unpack FAILED: {e}")
        elif name.endswith(".json") or name in ("index", "shader_warm", "sounds_index", "lang_index"):
            if data[:1] in (b"{", b"["):
                try:
                    json.loads(data.decode("utf-8"))
                    json_checked += 1
                except Exception as e:
                    errors.append(f"unpacked {name}: JSON parse FAILED: {e}")

    if isinstance(meta_obj, dict) and wasm_unpacked_sha:
        if meta_obj.get("wasmSha256") != wasm_unpacked_sha:
            errors.append(f"meta.wasmSha256 mismatch: meta={meta_obj.get('wasmSha256')} unpacked={wasm_unpacked_sha}")
        else:
            print(f"  [PASS] meta.wasmSha256 matches unpacked WASM ({wasm_unpacked_sha[:16]})")

    if not check_js_syntax or not node_bin:
        skips.append("node --check: " + ("Node unavailable" if not node_bin else "--skip-js-syntax"))
    if len(errors) == js_errors_before and (js_checked or json_checked):
        print(f"  [PASS] JS safety and JSON/meta validation: js={js_checked}, json/meta={json_checked}")
        if check_js_syntax and node_bin and js_checked:
            print(f"  [PASS] node --check: {js_checked} scripts")

    # 5b. Decode & verify p-limg (LMGS02 sidecar: PLMG02/PLMG01 + png_limg + UHEX03 / MCXC001(UHEX02 pb=4))
    pano_limg = b""
    native_pano_entries = {}
    png_limg = b""
    uhex02_raw = b""
    uhex03_raw = b""
    if "p-limg" in payloads:
        li_attrs, li_body = payloads["p-limg"]
        if is_win1252 and "data-enc" not in li_attrs and not is_xml:
            li_attrs = dict(li_attrs, **{"data-enc": "win1252"})
        try:
            limg_bytes, li_enc = decode_payload(li_body, li_attrs, is_xml)
            if len(limg_bytes) < 24 or limg_bytes[:8] != b"LMGS02\x00\x00":
                errors.append(f"p-limg invalid LMGS02 header: {limg_bytes[:8]!r}")
            else:
                pano_len, png_limg_len, uhex_len, reserved = struct.unpack_from("<IIII", limg_bytes, 8)
                expected_len = 24 + pano_len + png_limg_len + uhex_len
                if reserved != 0 or expected_len != len(limg_bytes):
                    errors.append(
                        f"p-limg LMGS02 length/reserved mismatch: expected={expected_len}, actual={len(limg_bytes)}, reserved={reserved}"
                    )
                else:
                    off = 24
                    pano_limg = limg_bytes[off : off + pano_len]
                    off += pano_len
                    png_limg = limg_bytes[off : off + png_limg_len]
                    off += png_limg_len
                    uhex_sec = limg_bytes[off : off + uhex_len]
                    native_magics = (
                        getattr(mxz, "DEFLATE_CONTAINER_MAGIC", b"MCDC001\x00"),
                        getattr(mxz, "GZIP_CONTAINER_MAGIC", b"MCGC001\x00"),
                        getattr(mxz, "CONTAINER_MAGIC", b"MCXC001\x00"),
                        getattr(mxz, "RAW_CONTAINER_MAGIC", b"MCSC001\x00"),
                    )
                    pano_tag = pano_limg[:6].decode("ascii", "replace") if pano_len >= 6 else "none"
                    if pano_len > 0 and pano_limg[:8] in native_magics:
                        try:
                            native_pano_entries = mxz.unpack_container(pano_limg)
                            pano_paths = [value for key, value in native_pano_entries.items()
                                          if key.startswith("assets/minecraft/textures/gui/title/background/panorama_")]
                            if len(pano_paths) != 6 or any(value[:8] != b"\x89PNG\r\n\x1a\n" for value in pano_paths):
                                errors.append(f"native panorama archive expected 6 PNGs, got {len(pano_paths)}")
                            pano_tag = pano_limg[:6].decode("ascii", "replace") + "-native"
                        except Exception as native_error:
                            errors.append(f"native panorama archive decode FAILED: {native_error}")
                    elif pano_len > 0 and pano_limg[:6] not in (b"PLMG01", b"PLMG02", b"PLMG03"):
                        errors.append(f"p-limg pano section invalid magic {pano_limg[:8]!r}")
                    uhex_note = "none"
                    if uhex_len > 0:
                        if uhex_sec[:6] == b"UHEX03":
                            uhex03_raw = uhex_sec
                            uhex_note = f"UHEX03 ({uhex_len:,} B)"
                        elif len(uhex_sec) >= 16 and uhex_sec[:8] == b"MCXC001\x00":
                            u_raw_len, u_xz_len = struct.unpack_from("<II", uhex_sec, 8)
                            if u_xz_len != len(uhex_sec) - 16:
                                errors.append(f"p-limg uhex MCXC001 size mismatch: {u_xz_len} != {len(uhex_sec) - 16}")
                            else:
                                uhex02_raw = lzma.decompress(uhex_sec[16:])
                                if len(uhex02_raw) != u_raw_len or uhex02_raw[:6] != b"UHEX02":
                                    errors.append(f"p-limg UHEX02 decompress/magic mismatch: len={len(uhex02_raw)}/{u_raw_len}")
                                else:
                                    members = ap.unpack_unifont_uhex02_members(uhex02_raw)
                                    uhex_note = f"UHEX02 {len(members)} zips ({u_xz_len:,} -> {u_raw_len:,} B)"
                        elif uhex_sec[:8] in native_magics:
                            try:
                                members = mxz.unpack_container(uhex_sec)
                                if not members or not all(name.endswith(".zip") for name in members):
                                    errors.append("native UHEX archive has invalid members")
                                else:
                                    uhex_note = f"native UHEX archive ({len(members)} zips)"
                            except Exception as native_error:
                                errors.append(f"native UHEX archive decode FAILED: {native_error}")
                        else:
                            errors.append(f"p-limg uhex section unknown magic {uhex_sec[:8]!r}")
                    print(
                        f"  [PASS] p-limg decode({li_enc}) LMGS02: pano={pano_tag}({pano_len:,} B), "
                        f"png_limg={png_limg_len:,} B, uhex={uhex_note}"
                    )
        except Exception as e:
            errors.append(f"p-limg decode FAILED: {e}")

    # 6. Validate Assets V2 (embedded js_asset_pack + limg_wasm + limg5_wasm + uhex_wasm) OR Assets V1 (compact-textures)
    idx_key = "index_bin" if "index_bin" in unpacked_entries else ("index" if "index" in unpacked_entries else None)
    if "assets_pngp02" in unpacked_entries and idx_key and "js_asset_pack" in unpacked_entries and "limg_wasm" in unpacked_entries:
        if not NODE_BIN.is_file():
            errors.append("Node required to validate Assets V2 with embedded js_asset_pack")
        else:
            with tempfile.TemporaryDirectory(prefix="offav2-") as td:
                def _w(fn: str, b: bytes) -> str:
                    fp = os.path.join(td, fn)
                    Path(fp).write_bytes(b)
                    return fp

                arg = {
                    "jsAssetPack": _w("ap.js", unpacked_entries["js_asset_pack"]),
                    "limgWasm": _w("limg.wasm", unpacked_entries["limg_wasm"]),
                    "limg5Wasm": _w("limg5.wasm", unpacked_entries["limg5_wasm"]) if "limg5_wasm" in unpacked_entries else "",
                    "limg6Wasm": _w("limg6.wasm", unpacked_entries["limg6_wasm"]) if "limg6_wasm" in unpacked_entries else "",
                    "uhexWasm": _w("uhex3.wasm", unpacked_entries["uhex_wasm"]) if "uhex_wasm" in unpacked_entries else "",
                    "loaderWasm": _w("loader.wasm", loader_wasm) if loader_wasm else "",
                    "loaderJs": _w("loader.js", inline_loader_js.encode("utf-8")) if inline_loader_js else "",
                    "indexBin": _w("index.bin", unpacked_entries[idx_key]),
                    "pngp02": _w("pngp02.bin", unpacked_entries["assets_pngp02"]),
                    "pngLimg": _w("pnglimg.bin", png_limg) if png_limg else "",
                    "lang01": _w("lang01.bin", unpacked_entries.get("assets_lang01", b"")) if unpacked_entries.get("assets_lang01") else "",
                    "nonPng": _w("nonpng.bin", unpacked_entries.get("assets_nonpng", b"")),
                    "panoLimg": _w("pano.bin", pano_limg) if pano_limg and not native_pano_entries else "",
                    "panoNative": _w("pano-native.bin", pano_limg) if native_pano_entries else "",
                    "uhex02": _w("uhex02.bin", uhex02_raw) if uhex02_raw else "",
                    "uhex03": _w("uhex03.bin", uhex03_raw) if uhex03_raw else "",
                    "meta": _w("meta.bin", unpacked_entries["meta"]) if "meta" in unpacked_entries else "",
                    "snbt03": _w("snbt03.bin", unpacked_entries["structures_snbt"]) if unpacked_entries.get("structures_snbt", b"")[:6] == b"SNBT03" else "",
                    "englishOnly": english_only_active,
                }
                av2_probe = r"""
const fs = require('fs'), vm = require('vm');
const arg = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
(async () => {
  const res = { ok: true, errs: [] };
  const ctx = {
    Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array,
    DataView, ArrayBuffer, Error, Math, WebAssembly, TextDecoder, TextEncoder,
    DecompressionStream, ReadableStream, Object, Array, Number, String, Boolean, JSON, Promise, atob, btoa, console,
  };
  ctx.globalThis = ctx;
  ctx.window = ctx;
  if (arg.loaderJs) {
    vm.runInNewContext(fs.readFileSync(arg.loaderJs, 'utf8'), ctx);
  }
  vm.runInNewContext(fs.readFileSync(arg.jsAssetPack, 'utf8'), ctx);
  const ap = ctx.__minecraftAssetPack;
  if (!ap) throw new Error('__minecraftAssetPack not exported');
  const limgEx = await ap.initLimg(new Uint8Array(fs.readFileSync(arg.limgWasm)));
  const limg5Ex = arg.limg5Wasm ? await ap.initLimg5(new Uint8Array(fs.readFileSync(arg.limg5Wasm))) : null;
  const limg6Ex = arg.limg6Wasm ? await ap.initLimg6(new Uint8Array(fs.readFileSync(arg.limg6Wasm))) : null;
  const uhexEx = arg.uhexWasm ? await ap.initUhex3(new Uint8Array(fs.readFileSync(arg.uhexWasm))) : null;

  if (arg.panoNative) {
    if (!arg.loaderWasm || typeof ctx.__minecraftXZRawDecode !== 'function' || typeof ctx.__minecraftArchiveUnpack !== 'function') {
      res.errs.push('native panorama archive requires the XZ loader');
    } else {
      const loaderMod = new WebAssembly.Module(new Uint8Array(fs.readFileSync(arg.loaderWasm)));
      const raw = await ctx.__minecraftXZRawDecode(new Uint8Array(fs.readFileSync(arg.panoNative)), loaderMod);
      const ents = ctx.__minecraftArchiveUnpack(raw) || {};
      const keys = Object.keys(ents).filter((k) => k.indexOf('assets/minecraft/textures/gui/title/background/panorama_') === 0);
      res.panoCount = keys.length;
      if (keys.length !== 6) res.errs.push('native panorama expected 6 panoramas, got ' + keys.length);
      for (const k of keys) {
        const b = ents[k];
        if (!b || b.length < 32 || b[0] !== 0x89 || b[1] !== 0x50 || b[2] !== 0x4E || b[3] !== 0x47) {
          res.errs.push('native panorama invalid PNG magic for ' + k);
        }
      }
    }
  } else if (arg.panoLimg) {
    const p = ap.unpackPanoLimg(new Uint8Array(fs.readFileSync(arg.panoLimg)), limgEx, false, limg5Ex, limg6Ex);
    const keys = p && p.pngs ? Object.keys(p.pngs) : [];
    res.panoCount = keys.length;
    if (keys.length !== 6) res.errs.push('PLMG expected 6 panoramas, got ' + keys.length);
    for (const k of keys) {
      const b = p.pngs[k];
      if (!b || b.length < 32 || b[0] !== 0x89 || b[1] !== 0x50 || b[2] !== 0x4E || b[3] !== 0x47) {
        res.errs.push('PLMG invalid PNG magic for ' + k);
      }
    }
  }

  const av2 = ap.unpackAssetsV2({
    indexBin: new Uint8Array(fs.readFileSync(arg.indexBin)),
    pngp02: new Uint8Array(fs.readFileSync(arg.pngp02)),
    pngLimg: arg.pngLimg ? new Uint8Array(fs.readFileSync(arg.pngLimg)) : null,
    lang01: arg.lang01 ? new Uint8Array(fs.readFileSync(arg.lang01)) : null,
    nonPng: new Uint8Array(fs.readFileSync(arg.nonPng)),
    limgEx,
    limg5Ex,
    limg6Ex,
  });
  const keys = Object.keys(av2.index);
  res.assetCount = keys.length;
  res.assetBytes = av2.assets.byteLength;
  if (keys.length < 4000) res.errs.push('AIDX02 too few assets: ' + keys.length);
  let off = 0, pngOk = 0, jsonOk = 0, td = new TextDecoder('utf-8', { fatal: true });
  let unifontJsonOk = false;
  for (let i = 0; i < keys.length; i++) {
    const k = keys[i], ln = av2.index[k];
    if (ln < 0 || off + ln > av2.assets.byteLength) {
      res.errs.push('AIDX02 out of bounds: ' + k);
      break;
    }
    const sl = av2.assets.subarray(off, off + ln);
    if (k.endsWith('.png') && (pngOk < 25 || (i % 197 === 0))) {
      if (sl.length < 24 || sl[0] !== 0x89 || sl[1] !== 0x50 || sl[2] !== 0x4E || sl[3] !== 0x47) {
        res.errs.push('AssetsV2 invalid PNG magic for ' + k);
      } else {
        pngOk++;
      }
    } else if (k === 'assets/minecraft/font/include/unifont.json') {
      const obj = JSON.parse(td.decode(sl));
      if (!obj || !Array.isArray(obj.providers)) res.errs.push('unifont.json invalid structure');
      else unifontJsonOk = true;
    } else if (k.endsWith('.json') && jsonOk < 25) {
      JSON.parse(td.decode(sl));
      jsonOk++;
    }
    off += ln;
  }
  if (off !== av2.assets.byteLength) res.errs.push('AIDX02 byte total mismatch: ' + off + ' vs ' + av2.assets.byteLength);
  if (arg.englishOnly && !unifontJsonOk) res.errs.push('english-only bundle missing valid unifont.json stub!');
  res.pngOk = pngOk;
  res.jsonOk = jsonOk;

  if (arg.uhex03) {
    if (!uhexEx || !arg.loaderWasm) {
      res.errs.push('UHEX03 present but uhex_wasm or loader_wasm missing');
    } else {
      const loaderMod = new WebAssembly.Module(new Uint8Array(fs.readFileSync(arg.loaderWasm)));
      const zips = await ap.unpackUhex03(
        new Uint8Array(fs.readFileSync(arg.uhex03)),
        uhexEx,
        (mcxc) => ctx.__minecraftXZRawDecode(mcxc, loaderMod)
      );
      const zkeys = Object.keys(zips);
      res.uhexZips = zkeys.length;
      res.uhexFmt = 'UHEX03';
      if (zkeys.length < 2) res.errs.push('UHEX03 expected >=2 zips, got ' + zkeys.length);
      for (const zk of zkeys) {
        const zb = zips[zk];
        if (!zb || zb.length < 30 || zb[0] !== 0x50 || zb[1] !== 0x4B || zb[2] !== 0x03 || zb[3] !== 0x04) {
          res.errs.push('UHEX03 invalid ZIP magic for ' + zk);
        }
      }
    }
  } else if (arg.uhex02) {
    const zips = ap.unpackUhex02(new Uint8Array(fs.readFileSync(arg.uhex02)));
    const zkeys = Object.keys(zips);
    res.uhexZips = zkeys.length;
    res.uhexFmt = 'UHEX02';
    if (zkeys.length < 1) res.errs.push('UHEX02 unpacked 0 zips');
    for (const zk of zkeys) {
      const zb = zips[zk];
      if (!zb || zb.length < 30 || zb[0] !== 0x50 || zb[1] !== 0x4B || zb[2] !== 0x03 || zb[3] !== 0x04) {
        res.errs.push('UHEX02 invalid ZIP magic for ' + zk);
      }
    }
  }

  if (arg.meta) {
    const m = ap.unpackMeta02(new Uint8Array(fs.readFileSync(arg.meta)));
    if (!m || !m.version || !m.files || !m.wasmSha256) res.errs.push('JS unpackMeta02 missing required keys');
    else res.metaJsOk = true;
  }

  if (arg.snbt03) {
    const sn = ap.unpackSnbt03(new Uint8Array(fs.readFileSync(arg.snbt03)), false);
    const skeys = Object.keys(sn.index);
    res.snbtJsCount = skeys.length;
    let soff = 0, badNbt = 0;
    for (const sk of skeys) {
      const sl = sn.index[sk];
      if (sl < 3 || sn.bin[soff] !== 0x0A) badNbt++;
      soff += sl;
    }
    if (skeys.length < 1000 || badNbt > 0 || soff !== sn.bin.byteLength) {
      res.errs.push('JS unpackSnbt03 invalid: count=' + skeys.length + ' badNbt=' + badNbt);
    }
  }

  if (res.errs.length) res.ok = false;
  console.log(JSON.stringify(res));
})().catch(e => { console.error(e && e.stack || e); process.exit(1); });
"""
                ok, out = _run_node_json(av2_probe, arg, timeout=120)
                if not ok or not isinstance(out, dict):
                    errors.append(f"Assets V2 embedded JS+WASM check FAILED: {out}")
                elif not out.get("ok"):
                    for e in out.get("errs", ["unknown error"]):
                        errors.append(f"Assets V2 JS+WASM: {e}")
                else:
                    print(
                        f"  [PASS] Assets V2 embedded js_asset_pack + WASMs: "
                        f"assets={out.get('assetCount')} ({out.get('assetBytes', 0):,} B, png_ok={out.get('pngOk')}, json_ok={out.get('jsonOk')}), "
                        f"pano={out.get('panoCount', 0)}, {out.get('uhexFmt', 'uhex')}={out.get('uhexZips', 0)} zips, "
                        f"snbt03_js={out.get('snbtJsCount', 0)}, meta02_js={out.get('metaJsOk')}"
                    )
    elif "assets" in unpacked_entries and idx_key:
        try:
            assets_bin = unpacked_entries["assets"]
            idx_raw = unpacked_entries[idx_key]
            idx_fmt = "JSON"
            if idx_raw[:8] == b"AIDX01\x00\x00":
                idx = moff.unpack_assets_index_bin(idx_raw)
                idx_fmt = "AIDX01"
            else:
                idx = json.loads(idx_raw.decode("utf-8"))
            if isinstance(idx, dict):
                checked_assets = 0
                bad_bounds = 0
                png_ok = 0
                json_ok = 0
                unifont_json_ok = False
                cur_off = 0
                for k, v in idx.items():
                    if isinstance(v, list) and len(v) >= 2 and isinstance(v[0], int) and isinstance(v[1], int):
                        off, ln = v[0], v[1]
                    elif isinstance(v, int) and v >= 0:
                        off, ln = cur_off, v
                        cur_off += ln
                    else:
                        continue
                    checked_assets += 1
                    if off < 0 or ln < 0 or off + ln > len(assets_bin):
                        bad_bounds += 1
                        continue
                    if k.endswith(".png") and png_ok < 15:
                        chunk = assets_bin[off : off + ln]
                        if chunk[:8] != b"\x89PNG\r\n\x1a\n" and chunk[:4] != b"RIFF" and chunk[:2] != b"\xff\xd8":
                            errors.append(f"assets.bin entry {k}: unexpected image header {chunk[:8]!r}")
                        else:
                            png_ok += 1
                    elif k == "assets/minecraft/font/include/unifont.json":
                        try:
                            uobj = json.loads(assets_bin[off : off + ln].decode("utf-8"))
                            if isinstance(uobj, dict) and isinstance(uobj.get("providers"), list):
                                unifont_json_ok = True
                            else:
                                errors.append("assets.bin unifont.json stub has invalid providers structure")
                        except Exception as e:
                            errors.append(f"assets.bin unifont.json invalid: {e}")
                    elif k.endswith(".json") and json_ok < 20:
                        try:
                            json.loads(assets_bin[off : off + ln].decode("utf-8"))
                            json_ok += 1
                        except Exception as e:
                            errors.append(f"assets.bin JSON {k} invalid: {e}")
                if bad_bounds:
                    errors.append(f"assets.bin had {bad_bounds} out-of-bounds entries")
                elif english_only_active and not unifont_json_ok:
                    errors.append("english-only V1 bundle missing valid assets/minecraft/font/include/unifont.json stub!")
                else:
                    extra_uf = ", unifont_stub=OK" if (english_only_active and unifont_json_ok) else ""
                    print(f"  [PASS] assets.bin integrity ({idx_fmt}, {checked_assets} entries, sampled png={png_ok}, json={json_ok}{extra_uf})")
            if "pano_webp" in unpacked_entries:
                pw = unpacked_entries["pano_webp"]
                if pw[:8] != b"PWEBP01\x00":
                    errors.append(f"pano_webp invalid magic {pw[:8]!r}")
                else:
                    print(f"  [PASS] pano_webp PWEBP01 intact ({len(pw):,} B)")
        except Exception as e:
            errors.append(f"assets.bin check failed: {e}")

    # 6b. Validate structures (SNBT03 or SNBT02) in Python
    st_key = "structures_snbt" if "structures_snbt" in unpacked_entries else ("structures" if "structures" in unpacked_entries else None)
    if st_key:
        try:
            st_raw = unpacked_entries[st_key]
            if st_raw[:6] == b"SNBT03":
                st_list = ap.unpack_structures_snbt03(st_raw)
                gz_cnt = sum(1 for _path, _nbt, is_gz in st_list if is_gz)
                bad_nbt = sum(1 for _path, b, _is_gz in st_list if len(b) < 3 or b[:1] != b"\x0a")
                if bad_nbt or len(st_list) < 1000:
                    errors.append(f"SNBT03 structures invalid: count={len(st_list)} bad_nbt={bad_nbt}")
                else:
                    print(f"  [PASS] SNBT03 structures Python integrity ({len(st_raw):,} B -> {len(st_list)} NBT files, gz={gz_cnt})")
            elif st_raw[:8] == b"SNBT02\x00\x00":
                st_map = moff.unpack_structures_snbt(st_raw)
                gz_cnt = sum(1 for is_gz, _ in st_map.values() if is_gz)
                bad_nbt = sum(1 for _is_gz, b in st_map.values() if len(b) < 3 or b[:1] != b"\x0a")
                if bad_nbt or len(st_map) < 1000:
                    errors.append(f"SNBT02 structures invalid: count={len(st_map)} bad_nbt={bad_nbt}")
                else:
                    print(f"  [PASS] SNBT02 structures integrity ({len(st_raw):,} B -> {len(st_map)} NBT files, gz={gz_cnt})")
        except Exception as e:
            errors.append(f"structures check failed: {e}")

    # 7. Validate p-sfx audio payload if present
    if "p-sfx" in payloads:
        attrs, body = payloads["p-sfx"]
        if is_win1252 and "data-enc" not in attrs and not is_xml:
            attrs = dict(attrs, **{"data-enc": "win1252"})
        try:
            sfx_bytes, enc_used = decode_payload(body, attrs, is_xml)
            magic8 = sfx_bytes[:8]
            print(f"  [INFO] p-sfx decoded({enc_used}): {len(sfx_bytes):,} B, magic={magic8[:4]!r}")

            ogvp_meta_bytes = unpacked_entries.get("ogvp_meta", b"")
            ogvp_ver = None
            if ogvp_meta_bytes[:8] == b"OGVP7M01":
                ogvp_ver = 7
            elif ogvp_meta_bytes[:8] == b"OGVP6M01":
                ogvp_ver = 6
            elif ogvp_meta_bytes[:8] == b"OGVP5M01":
                ogvp_ver = 5

            if isinstance(meta_obj, dict) and meta_obj.get("sfxSha256") and ogvp_ver in (5, 6, 7):
                actual_sfx_sha = hashlib.sha256(sfx_bytes).hexdigest()
                if actual_sfx_sha != meta_obj["sfxSha256"]:
                    errors.append(f"meta.sfxSha256 mismatch on OGVP-V{ogvp_ver}: meta={meta_obj['sfxSha256']} actual={actual_sfx_sha}")
                else:
                    print(f"  [PASS] meta.sfxSha256 matches OGVP-V{ogvp_ver} p-sfx ({actual_sfx_sha[:16]})")

            if ogvp_ver in (5, 6, 7):
                if ogvp_ver == 7:
                    n_ogvp = ogvp_v7.ogvp_v7_count(ogvp_meta_bytes)
                elif ogvp_ver == 6:
                    n_ogvp = ogvp_v6.ogvp_v6_count(ogvp_meta_bytes)
                else:
                    n_ogvp = ogvp_v5.ogvp_v5_count(ogvp_meta_bytes)
                js_key = f"js_ogvp_v{ogvp_ver}"
                if "ogvp_wasm" not in unpacked_entries or js_key not in unpacked_entries:
                    errors.append(f"OGVP-V{ogvp_ver} bundle missing ogvp_wasm or {js_key}")
                elif n_ogvp < 1000:
                    errors.append(f"OGVP-V{ogvp_ver} sound count unexpectedly low: {n_ogvp}")
                elif NODE_BIN.is_file():
                    with tempfile.TemporaryDirectory(prefix=f"offogvp{ogvp_ver}-") as td:
                        js_p = os.path.join(td, "ogvp.js")
                        wm_p = os.path.join(td, "ogvp.wasm")
                        mt_p = os.path.join(td, "ogvp.meta")
                        au_p = os.path.join(td, "ogvp.audio")
                        out_dir = os.path.join(td, "out")
                        os.makedirs(out_dir, exist_ok=True)
                        Path(js_p).write_bytes(unpacked_entries[js_key])
                        Path(wm_p).write_bytes(unpacked_entries["ogvp_wasm"])
                        Path(mt_p).write_bytes(ogvp_meta_bytes)
                        Path(au_p).write_bytes(sfx_bytes)

                        step = max(1, n_ogvp // max(1, sample_audio))
                        idxs = sorted(set([0, n_ogvp - 1] + list(range(0, n_ogvp, step))[:sample_audio]))[: max(sample_audio, 2)]
                        ogvp_probe = r"""
const fs = require('fs'), path = require('path'), vm = require('vm');
const arg = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
(async () => {
  const ctx = {
    Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array,
    DataView, ArrayBuffer, Error, Math, WebAssembly, TextDecoder, TextEncoder,
    Object, Array, Number, String, Boolean, Promise, console,
  };
  ctx.globalThis = ctx;
  ctx.window = ctx;
  vm.runInNewContext(fs.readFileSync(arg.jsPath, 'utf8'), ctx);
  const createFn = arg.ver === 7 ? ctx.createOgvpV7Decoder : (arg.ver === 6 ? ctx.createOgvpV6Decoder : ctx.createOgvpV5Decoder);
  const keyFn = arg.ver === 7 ? ctx.ogvpV7Key : (arg.ver === 6 ? ctx.ogvpV6Key : ctx.ogvpV5Key);
  const dec = await createFn(
    new Uint8Array(fs.readFileSync(arg.wasmPath)),
    new Uint8Array(fs.readFileSync(arg.metaPath)),
    new Uint8Array(fs.readFileSync(arg.audioPath))
  );
  if (!dec || dec.count !== arg.expectedCount) {
    throw new Error('createOgvpDecoder count mismatch: ' + (dec && dec.count));
  }
  const files = [];
  for (const idx of arg.idxs) {
    const key = keyFn(idx);
    const ogg = dec.decode(key);
    if (!ogg || ogg.length < 64 || ogg[0] !== 0x4F || ogg[1] !== 0x67 || ogg[2] !== 0x67 || ogg[3] !== 0x53) {
      throw new Error('OGVP decode invalid OggS for idx=' + idx);
    }
    const fp = path.join(arg.outDir, 's_' + idx + '.ogg');
    fs.writeFileSync(fp, ogg);
    files.push({ idx, path: fp, bytes: ogg.length });
  }
  console.log(JSON.stringify({ ok: true, count: dec.count, memBytes: dec.memBytes(), files }));
})().catch(e => { console.error(e && e.stack || e); process.exit(1); });
"""
                        ok, out = _run_node_json(
                            ogvp_probe,
                            {
                                "ver": ogvp_ver,
                                "jsPath": js_p,
                                "wasmPath": wm_p,
                                "metaPath": mt_p,
                                "audioPath": au_p,
                                "outDir": out_dir,
                                "expectedCount": n_ogvp,
                                "idxs": idxs,
                            },
                            timeout=120,
                        )
                        if not ok or not isinstance(out, dict) or not out.get("ok"):
                            errors.append(f"OGVP-V{ogvp_ver} embedded JS+WASM decode FAILED: {out}")
                        else:
                            label = f"p-sfx OGVP-V{ogvp_ver}"
                            if sorted(item["idx"] for item in out["files"]) != idxs:
                                errors.append(f"{label} embedded decoder returned unexpected samples")
                            else:
                                print(f"  [PASS] {label} embedded SIMD128 decode ({len(idxs)}/{n_ogvp} sampled, "
                                      f"mem={out.get('memBytes', 0) / 1e6:.1f} MB)")
                            samples = ((f"idx={item['idx']}", Path(item["path"]).read_bytes())
                                       for item in out["files"])
                            check_audio_samples(label, samples, n_ogvp)
                else:
                    skips.append(f"p-sfx OGVP-V{ogvp_ver} embedded decode and ffprobe/ffmpeg: Node unavailable")
            elif magic8[:4] in (b"OGV4", b"OGVP") or "ogvp_meta" in unpacked_entries:
                print(f"  [PASS] p-sfx legacy OGVP lossless audio pack intact ({len(sfx_bytes):,} B)")
            else:
                audio_blobs = []
                probe_data = sfx_bytes
                if probe_data[:8] in (
                    mxz.CONTAINER_MAGIC,
                    mxz.GZIP_CONTAINER_MAGIC,
                    getattr(mxz, "DEFLATE_CONTAINER_MAGIC", b"MCDC001\x00"),
                    getattr(mxz, "RAW_CONTAINER_MAGIC", b"MCSC001\x00"),
                ):
                    sfx_container = mxz.unpack_container(probe_data)
                    print(
                        f"    [PASS] p-sfx {probe_data[:4].decode()} container unpacked: {list(sfx_container.keys())} "
                        f"({sum(len(v) for v in sfx_container.values()):,} B)"
                    )
                    if "sfx_bin" in sfx_container:
                        probe_data = sfx_container["sfx_bin"]
                        if isinstance(meta_obj, dict) and meta_obj.get("sfxSha256"):
                            if hashlib.sha256(probe_data).hexdigest() != meta_obj["sfxSha256"]:
                                errors.append("meta.sfxSha256 mismatch on sfx_bin!")
                    else:
                        for cname, cdata in sfx_container.items():
                            audio_blobs.append((cname, cdata))
                elif probe_data[:6] == b"\xfd7zXZ\x00":
                    probe_data = lzma.decompress(probe_data)
                    print(f"    [INFO] p-sfx XZ decompressed to {len(probe_data):,} B")
                elif isinstance(meta_obj, dict) and meta_obj.get("sfxMode") == "raw-blobs" and meta_obj.get("sfxSha256"):
                    actual_raw_sha = hashlib.sha256(probe_data).hexdigest()
                    if actual_raw_sha != meta_obj["sfxSha256"]:
                        errors.append(f"meta.sfxSha256 mismatch on raw-blobs p-sfx: meta={meta_obj['sfxSha256']} actual={actual_raw_sha}")
                    else:
                        print(f"  [PASS] meta.sfxSha256 matches raw-blobs p-sfx ({actual_raw_sha[:16]})")

                if not audio_blobs and "sfx_idx" in unpacked_entries:
                    sidx = unpacked_entries["sfx_idx"]
                    if len(sidx) >= 12 and sidx[:8] == b"SFXIDX01":
                        cnt = struct.unpack_from("<I", sidx, 8)[0]
                        pos = 12
                        off = 0
                        for i in range(cnt):
                            if pos + 24 > len(sidx):
                                errors.append(f"sfx_idx truncated at entry {i}/{cnt}")
                                break
                            sha_hex = sidx[pos : pos + 20].hex()
                            blen = struct.unpack_from("<I", sidx, pos + 20)[0]
                            pos += 24
                            if off + blen > len(probe_data):
                                errors.append(f"sfx_idx entry {i} ({sha_hex}) out of bounds ({off}+{blen} > {len(probe_data)})")
                                break
                            audio_blobs.append((f"{sha_hex[:12]}.audio", probe_data[off : off + blen]))
                            off += blen
                        if off != len(probe_data):
                            warnings.append(f"sfx_bin trailing bytes: consumed {off} of {len(probe_data)}")
                        print(f"    [PASS] SFXIDX01 indexed {len(audio_blobs)} compressed audio blobs ({off:,} B)")
                    else:
                        errors.append(f"sfx_idx has invalid magic {sidx[:8]!r}")

                if not audio_blobs and probe_data[:4] == b"OggS":
                    audio_blobs.append(("sfx_0.ogg", probe_data[: min(len(probe_data), 256 * 1024)]))

                if audio_blobs:
                    step = max(1, len(audio_blobs) // max(1, sample_audio))
                    sampled = audio_blobs[::step][:sample_audio]
                    check_audio_samples("p-sfx audio", sampled, len(audio_blobs))
                else:
                    errors.append(f"p-sfx format unrecognized or empty for audio decode verification (magic={magic8[:4]!r})")
        except Exception as e:
            errors.append(f"p-sfx decode FAILED: {e}")

    for w in warnings:
        print(f"  [WARN] {w}")
    for reason in skips:
        print(f"  [SKIP] {reason}")
    breakdown["status"] = "FAIL" if errors else "SKIP" if skips else "PASS"
    if errors:
        for e in errors:
            print(f"  [FAIL] {e}")
        return False, breakdown
    if skips:
        print(f"  [SKIP] {bundle_path.name}: {len(skips)} checks skipped")
    else:
        print(f"  [PASS] {bundle_path.name} ALL CHECKS PASSED")
    return True, breakdown


def main() -> int:
    ap_cli = argparse.ArgumentParser(description="Verify offline HTML/XHTML size, safety, payloads, and --experiment builds.")
    ap_cli.add_argument("bundles", nargs="*", help="Offline bundle file(s) to audit (default: dist/*.html & dist/*.xhtml)")
    ap_cli.add_argument("--expect-experiment", action="append", help="Assert this experiment tag is present")
    ap_cli.add_argument("--expect-no-experiment", action="store_true", help="Assert no lossy experiment tag is present")
    ap_cli.add_argument("--sample-audio", type=int, default=12, help="Number of audio blobs to ffprobe/ffmpeg decode")
    ap_cli.add_argument("--skip-js-syntax", action="store_true", help="Skip node --check on unpacked JS")
    args = ap_cli.parse_args()

    if args.bundles:
        paths = [Path(p) if Path(p).is_absolute() else (REPO / p) for p in args.bundles]
    else:
        dist = REPO / "dist"
        paths = sorted(
            p for p in list(dist.glob("minecraft-26.3-offline-*.html")) + list(dist.glob("minecraft-26.3-offline-*.xhtml"))
            if p.is_file()
        )
    if not paths:
        print("No bundles found to audit.", file=sys.stderr)
        return 2

    all_ok = True
    any_skipped = False
    for p in paths:
        if not p.is_file():
            print(f"[FAIL] Bundle not found: {p}", file=sys.stderr)
            all_ok = False
            continue
        ok, breakdown = verify_bundle(
            p,
            expect_experiment=args.expect_experiment,
            expect_no_experiment=args.expect_no_experiment,
            sample_audio=args.sample_audio,
            check_js_syntax=not args.skip_js_syntax,
        )
        all_ok = all_ok and ok
        any_skipped |= breakdown["status"] == "SKIP"

    if not all_ok:
        print("\nOFFLINE_SIZE_SELFCHECK_FAIL")
        return 1
    print("\nOFFLINE_SIZE_SELFCHECK_SKIP" if any_skipped else "\nOFFLINE_SIZE_SELFCHECK_PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
