"""Hashing, atomic publication, and shared byte transformations."""

import hashlib
import json
import os
import shutil
import struct
import tempfile
from contextlib import contextmanager
from pathlib import Path


def file_hash(path, kind="sha256"):
    digest = hashlib.new(kind)
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def file_sha256(path):
    return file_hash(path)


def bytes_sha256(data):
    return hashlib.sha256(data).hexdigest()


def text_sha256(text):
    return bytes_sha256(text.encode("utf-8"))


def read_text(path):
    return Path(path).read_bytes().decode("utf-8").replace("\r\n", "\n")


@contextmanager
def atomic_path(path):
    """Yield a private sibling path. Close files before leaving the context on Windows."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, suffix=".part", delete=False) as tmp:
        part = Path(tmp.name)
    try:
        yield part
        os.replace(part, path)
    finally:
        part.unlink(missing_ok=True)


def write_bytes_atomic(path, data):
    with atomic_path(path) as part:
        part.write_bytes(data)


def write_text_atomic(path, text):
    write_bytes_atomic(path, text.replace("\r\n", "\n").encode("utf-8"))


def copy_file_atomic(src, dst):
    with atomic_path(dst) as part:
        shutil.copyfile(src, part)


def json_bytes(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")


def read_stamp(path):
    """An interrupted, old-format or missing stamp is a cache miss."""
    try:
        data = json.loads(read_text(path))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def write_stamp(path, value):
    write_bytes_atomic(path, json_bytes(value) + b"\n")


def strip_png_ancillary(data):
    if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return data
    pos, n = 8, len(data)
    parts = [data[:8]]
    dropped = False
    while pos + 12 <= n:
        clen = struct.unpack_from(">I", data, pos)[0]
        ctype = data[pos + 4:pos + 8]
        end = pos + 12 + clen
        if end > n:
            return data
        if ctype in (b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"):
            parts.append(data[pos:end])
        else:
            dropped = True
        pos = end
    return b"".join(parts) if dropped and pos == n else data
