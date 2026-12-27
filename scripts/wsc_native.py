"""Optional host-only accelerators for WSC packing. WEBCRAFT_WSC_NATIVE=0/1 disables/requires them."""

from collections import Counter
from functools import lru_cache
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile

_ROOT = Path(__file__).resolve().parents[1]
_SRC = _ROOT / "tools" / "wsc-native"
_CACHE = _ROOT / "build" / "wsc-native"
_SUFFIX = ".exe" if os.name == "nt" else ""


def rustc() -> str | None:
    if os.environ.get("RUSTC"):
        return shutil.which(os.environ["RUSTC"])
    return shutil.which("rustc") or shutil.which(str(Path.home() / ".cargo" / "bin" / ("rustc" + _SUFFIX)))


def required() -> bool:
    return os.environ.get("WEBCRAFT_WSC_NATIVE") == "1"


def enabled() -> bool:
    return os.environ.get("WEBCRAFT_WSC_NATIVE") != "0" and (required() or rustc() is not None)


@lru_cache
def _version(compiler):
    # rustup's rustc shim stays the same across toolchain updates. Include the host triple.
    return subprocess.check_output([compiler, "-vV"], stderr=subprocess.PIPE, timeout=20)


def _build(tool, compiler):
    src = (_SRC / (tool + ".rs")).read_bytes()
    flags = ["--edition=2021", "-O", "--crate-name", "webcraft_" + tool]
    recipe = repr((compiler, _version(compiler), flags)).encode()
    key = hashlib.sha256(recipe + src).hexdigest()
    dest = _CACHE / (tool + "-" + key + _SUFFIX)
    stamp = dest.with_name(dest.name + ".sha256")
    if dest.is_file() and stamp.is_file() and hashlib.sha256(dest.read_bytes()).digest() == stamp.read_bytes():
        return dest
    _CACHE.mkdir(parents=True, exist_ok=True)
    # Build privately, even when independent packers start at the same time.
    with tempfile.TemporaryDirectory(dir=_CACHE) as tmp:
        binary = Path(tmp) / (tool + _SUFFIX)
        subprocess.run([compiler, *flags, "-", "-o", binary], input=src, capture_output=True,
                       check=True, timeout=120)
        digest = Path(tmp) / "sha256"
        digest.write_bytes(hashlib.sha256(binary.read_bytes()).digest())
        os.replace(binary, dest)
        os.replace(digest, stamp)
    return dest


def executable(tool: str) -> Path | None:
    if tool not in ("scan", "bpe"):
        raise ValueError(f"Unknown WSC tool {tool}")
    if not enabled():
        return None
    try:
        compiler = rustc()
        if not compiler:
            raise FileNotFoundError("rustc not found")
        return _build(tool, compiler)
    except (OSError, subprocess.SubprocessError) as exc:
        if required():
            detail = getattr(exc, "stderr", None)
            raise RuntimeError(f"WSC {tool} build failed: {detail.decode(errors='replace') if detail else exc}") from exc
        return None


def _decode_counts(raw, length):
    # Two little-endian tables, each with an entry count followed by (index, frequency) pairs.
    pos = 0
    tables = []
    for _ in range(2):
        count, = struct.unpack_from("<I", raw, pos)
        pos += 4
        table = Counter()
        for _ in range(count):
            index, freq = struct.unpack_from("<II", raw, pos)
            pos += 8
            if not freq or index in table:
                raise ValueError("invalid WSC frequency entry")
            table[index] = freq
        tables.append(table)
    if pos != len(raw) or sum(t.total() for t in tables) > length // 2:
        raise ValueError("invalid WSC frequency tables")
    return tuple(tables)


def scan(code):
    """Return ordered type and call counts, or None to let WSC05 scan in Python."""
    binary = executable("scan")
    if binary is None:
        return None
    try:
        result = subprocess.run([binary], input=code, capture_output=True, check=True, timeout=60)
        return _decode_counts(result.stdout, len(code))
    except (OSError, subprocess.SubprocessError, ValueError, struct.error) as exc:
        if required():
            raise RuntimeError(f"WSC scan failed: {exc}") from exc
        return None
