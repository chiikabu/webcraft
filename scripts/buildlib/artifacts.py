"""Local build cache. Each record binds its recipe and all outputs in one atomic file."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import sys
import threading
import time
import zlib

from .io_utils import atomic_path, bytes_sha256, file_sha256, json_bytes


def sources(*paths):
    return [[Path(path).name, file_sha256(path)] for path in paths]


_tools = None
_lock = threading.Lock()


@contextmanager
def tool_session():
    """Hash installed toolchains once per CLI invocation, including worker threads."""
    global _tools
    previous, _tools = _tools, {}
    try:
        yield
    finally:
        _tools = previous


def executable(path):
    if not path:
        return None
    path = Path(path) if os.path.isabs(path) else Path(shutil.which(str(path)) or path)
    if not path.is_file():
        return None
    if _tools is None:
        return file_sha256(path)
    with _lock:
        if path not in _tools:
            _tools[path] = file_sha256(path)
        return _tools[path]


def seven_zip(path):
    if not path:
        return None
    return [executable(path), executable(Path(path).with_name("7z.dll"))]


def minifier(node, cli):
    # Uglify's CLI loads its implementation from the adjacent package.
    root = Path(cli).parent.parent
    files = [Path(cli), root / "package.json", root / "tools" / "node.js",
             root / "tools" / "domprops.json", *sorted((root / "lib").glob("*.js"))]
    return [executable(node), [[p.name, executable(p)] for p in files]]


def contents(items):
    """Keep order and boundaries, including for archives where entry order matters."""
    return [[name, bytes_sha256(data)] for name, data in items]


class Entry:
    """A JSON object with optional binary fields. Never deserialize executable cache data."""

    def __init__(self, root, name, recipe):
        self.name = name
        self.key = bytes_sha256(json_bytes([
            1, name, sys.version, sys.platform, zlib.ZLIB_RUNTIME_VERSION, recipe,
        ]))
        self.path = Path(root) / (name + "-" + self.key) if root else None

    def load(self):
        if not self.path:
            return None
        try:
            with self.path.open("rb") as src:
                expected = src.read(32)
                digest = hashlib.sha256(bytes.fromhex(self.key))
                size = src.read(4)
                length, = struct.unpack("<I", size)
                if length > 1 << 20:
                    return None
                header = src.read(length)
                digest.update(size + header)
                fields, blobs = json.loads(header)
                if not isinstance(fields, dict) or not isinstance(blobs, list):
                    return None
                remaining = os.fstat(src.fileno()).st_size - src.tell()
                for name, count in blobs:
                    if not isinstance(count, int) or not 0 <= count <= remaining:
                        return None
                    fields[name] = src.read(count)
                    digest.update(fields[name])
                    remaining -= count
                if remaining == 0 and digest.digest() == expected:
                    return fields
        except (OSError, ValueError, TypeError, struct.error, RecursionError):
            pass
        return None

    def save(self, fields):
        if not self.path:
            return
        blobs = {k: v for k, v in fields.items() if isinstance(v, (bytes, bytearray))}
        header = json_bytes([{k: v for k, v in fields.items() if k not in blobs},
                             [[k, len(v)] for k, v in blobs.items()]])
        prefix = struct.pack("<I", len(header)) + header
        digest = hashlib.sha256(bytes.fromhex(self.key))
        digest.update(prefix)
        for value in blobs.values():
            digest.update(value)
        with atomic_path(self.path) as part, part.open("wb") as out:
            out.write(digest.digest())
            out.write(prefix)
            for value in blobs.values():
                out.write(value)

    def get(self, produce, *, validate=None, report=False):
        start = time.perf_counter()
        fields = self.load()
        hit = fields is not None
        if not hit:
            fields = produce()
        if validate:
            validate(fields)
        if not hit:
            self.save(fields)
        if report:
            label = report if isinstance(report, str) else self.name
            print("[%s] %s %.3fs" % (label, "hit" if hit else "built", time.perf_counter() - start), flush=True)
        return fields

    def blob(self, produce, **kwargs):
        return self.get(lambda: {"data": produce()}, **kwargs)["data"]
