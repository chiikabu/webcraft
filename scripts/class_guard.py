"""Optionally inline the small Rust class marker scanner when staging the JVM translator."""

import base64
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from buildlib import artifacts, tools


_ROOT = Path(__file__).resolve().parents[1]
_SOURCE = _ROOT / "tools" / "class-guard" / "lib.rs"
_MARKER = 'const CLASS_GUARD_WASM="";'
_FLAGS = ("--target=wasm32-unknown-unknown", "--crate-type=cdylib", "--edition=2021",
          "-Copt-level=s", "-Clto=fat", "-Cpanic=abort", "-Cstrip=symbols", "-Clink-arg=-zstack-size=16384")


def inject_class_guard(source: str, *, cache_dir=_ROOT / "build" / "stage-cache") -> str:
    """Set WEBCRAFT_CLASS_GUARD to 1 to require Wasm or 0 to force the JS implementation."""
    mode = os.environ.get("WEBCRAFT_CLASS_GUARD", "auto")
    if mode == "0":
        return source
    if source.count(_MARKER) != 1:
        if mode == "1":
            raise RuntimeError("Expected exactly one class guard placeholder in the JVM translator")
        return source

    exe = "rustc.exe" if os.name == "nt" else "rustc"
    cargo = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo")
    compiler = tools.find_tool("RUSTC", exe, [cargo / "bin" / exe])

    def compile_guard():
        with tempfile.TemporaryDirectory(prefix="class-guard-") as tmp:
            wasm = Path(tmp) / "guard.wasm"
            subprocess.run([compiler, *_FLAGS, _SOURCE, "-o", wasm], check=True,
                           capture_output=True, timeout=60)
            return wasm.read_bytes()

    try:
        if not compiler:
            raise FileNotFoundError("rustc not found")
        entry = artifacts.Entry(cache_dir, "class-guard", [
            artifacts.sources(_SOURCE), tools.tool_fingerprint(compiler, "-vV"), _FLAGS,
        ])
        data = entry.blob(compile_guard)
    except (OSError, subprocess.SubprocessError) as exc:
        detail = exc.stderr.decode(errors="replace") if getattr(exc, "stderr", None) else str(exc)
        if mode == "1":
            raise RuntimeError(f"Cannot build class guard: {detail}") from exc
        print("[class-guard] Using JavaScript:", detail.splitlines()[0], file=sys.stderr)
        return source
    return source.replace(_MARKER, f'const CLASS_GUARD_WASM="{base64.b64encode(data).decode("ascii")}";', 1)
