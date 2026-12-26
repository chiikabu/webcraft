"""Assemble an optional, self-contained copy of the staged Java mod engine."""

import gzip
import hashlib
import json
import re
import zlib
from pathlib import Path

from .class_pack import MAGIC


_FILES = {
    "wasm": "wasm-gc/classes263m.wasm",
    "translator": "minecraft-web-jvm-translator.js",
    "bridge": "minecraft-web-jvm-bridge.js",
    "classes": "engine/engine-classes.wcp.gz",
    "mixins": "engine/mixin-classes.wcp.gz",
    "table": "engine/engine-table.json.gz",
    "fabric": "engine/fabric-api.jar",
    "intermediary": "engine/intermediary-121.pack",
}


def _descriptor(index):
    # Both unminified HTML and the Uglify output contain a literal object.
    # Accept bare object keys, never execute JavaScript from a staged page.
    match = re.search(r"\bwindow\.__minecraftEngineParts\s*=\s*", index)
    if not match:
        raise ValueError("No mod engine declaration in staged index.html. Re-stage this site.")
    literal = re.match(r"null\b|\{(?:[^{}]|\{[^{}]*\})*\}", index[match.end():])
    if not literal:
        raise ValueError("Unrecognised mod engine declaration in staged index.html")
    value = re.sub(r'([,{]\s*)([a-z]+)\s*:', r'\1"\2":', literal[0])
    return json.loads(value)


def _tag(data):
    return hashlib.sha256(data).hexdigest()[:12]


def _compress_module(path, module):
    # Reuse the site's precompression only after proving it decodes to the
    # validated module. Reject stale, truncated, trailing or oversized data.
    sidecar = path.with_suffix(path.suffix + ".gz")
    try:
        if sidecar.stat().st_size < len(module):
            packed = sidecar.read_bytes()
            decoder = zlib.decompressobj(16 + zlib.MAX_WBITS)
            if (decoder.decompress(packed, len(module) + 1) == module
                    and decoder.eof and not decoder.unused_data):
                return packed
    except (OSError, zlib.error):
        pass
    return gzip.compress(module, compresslevel=6, mtime=0)


def collect(site):
    """Keep the linked module and its own table, classes and scripts together.

    The JS bridge, translator, SIMD and runtime are already in the main archive.
    All lookup paths here are constants, never input taken from index.html.
    Keep binary payloads until render chooses the page's transport encoding.
    """
    root = Path(site)
    parts = _descriptor((root / "index.html").read_text(encoding="utf8"))
    if parts is None:
        return None
    sizes = parts.get("sizes")
    if not isinstance(sizes, dict) or sizes.keys() != {"classes", "mixins", "table"}:
        raise ValueError("Missing or invalid mod engine part sizes")
    for key, filename in (("runtime", "wasm-gc/classes263.wasm-runtime.js"),
                          ("simd", "minecraft-web-simd-kernels.js")):
        actual = parts.get(key)
        if actual == filename:
            continue
        target = root / filename
        if not target.is_file() or actual != filename + "?v=" + _tag(target.read_bytes()):
            raise ValueError("Unexpected mod engine runtime or SIMD script")
    content = {}
    for key, filename in _FILES.items():
        if key in ("fabric", "intermediary") and key not in parts:
            continue
        data = (root / filename).read_bytes()
        tag = _tag(data)
        if key == "wasm":
            if not data.startswith(b"\0asm"):
                raise ValueError("Invalid mod engine Wasm")
            engine_tag = tag
            data = _compress_module(root / filename, data)
        elif key in sizes:
            expanded = gzip.decompress(data)
            if not expanded or len(expanded) != sizes[key]:
                raise ValueError("Incorrect staged size for " + filename)
            if key == "table":
                tag = _tag(expanded)
            elif not expanded.startswith(MAGIC):
                raise ValueError("Unsupported class pack format in " + filename)
            del expanded
            tag = engine_tag + "-" + tag
        if parts.get(key) != filename + "?v=" + tag:
            raise ValueError("Stale or mismatched mod engine component " + filename)
        if key not in ("translator", "bridge"):
            content[key] = data
    # These validated, versioned paths cover the linked module and every payload
    # outside the vanilla archive, including optional mappings and Fabric API.
    identity = json.dumps({key: parts[key] for key in content}, sort_keys=True)
    meta = {"sizes": sizes, "fabric": "fabric" in content, "cacheTag": _tag(identity.encode("utf8"))}
    if "intermediary" in content:
        meta["intermediary"] = True
    return json.dumps(meta, separators=(",", ":")), content
