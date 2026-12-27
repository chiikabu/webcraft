#!/usr/bin/env python3
"""Build and compare streaming Blood and C UUTF4/XUTF3 decoders."""
import base64
import json
import random
import shutil
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPTS = HERE.parents[1]
PACKAGE = """Package {
    name: "stream"
    version: "0.1.0"
    toolchain: "0.0.25"
    caps: []
    ffi: Ffi {
        symbols: ["blood_u4_init", "blood_u4_feed", "blood_u4_finish"]
        common: Link { ld_flags: ["--export-memory"] }
    }
}
"""


def cases():
    import sys
    sys.path.insert(0, str(SCRIPTS))
    import minecraft_xz as xz

    rng = random.Random(263)
    raw_values = [
        b"", bytes(range(256)), rng.randbytes(1), rng.randbytes(255),
        rng.randbytes(65537), b"abc" * 50000,
    ]
    result = []
    for mode, spec in enumerate((xz._UUTF4_SPEC, xz._XUTF3_SPEC)):
        for raw in raw_values:
            encoded = xz._uutf4_encode_py(raw, spec).encode()
            result.append({
                "mode": mode,
                "input": base64.b64encode(encoded).decode(),
                "output": base64.b64encode(raw).decode(),
            })
    return result


def run(*args, cwd):
    subprocess.run(args, cwd=cwd, check=True, timeout=180)


def main():
    clang = shutil.which("clang")
    blood = shutil.which("blood")
    wasm_opt = shutil.which("wasm-opt")
    if not all((clang, blood, wasm_opt)):
        raise SystemExit("stream_bench needs clang, blood and wasm-opt on PATH")
    with tempfile.TemporaryDirectory(prefix="blood-stream-") as tmp:
        work = Path(tmp)
        (work / "package.blood").write_text(PACKAGE, encoding="utf-8")
        shutil.copy(HERE / "streaming.blood", work / "stream.blood")
        shutil.copy(SCRIPTS / "uutf4.c", work / "baseline.c")
        run(clang, "--target=wasm32-unknown-unknown", "-Oz", "-mbulk-memory",
            "-flto", "-nostdlib", "-Wl,--strip-all,--no-entry,--export-memory",
            "-Wl,--export=u4_inbuf,--export=u4_init,--export=u4_feed,--export=u4_finish",
            "-o", "c-stream.wasm", "baseline.c", cwd=work)
        run(blood, "build", "stream", "--emit", "cdylib", "--target",
            "wasm32-unknown-unknown", "--release", "--opt", "z",
            "-o", "blood-stream.wasm", cwd=work)
        roots = [
            {"name": name, "export": name, "root": True}
            for name in ("memory", "blood_u4_init", "blood_u4_feed", "blood_u4_finish")
        ]
        (work / "roots-blood.json").write_text(json.dumps(roots), encoding="utf-8")
        run("wasm-metadce", "--all-features", "--graph-file=roots-blood.json",
            "blood-stream.wasm", "-o", "blood-trim.wasm", cwd=work)
        run(wasm_opt, "blood-trim.wasm", "--all-features", "-Oz", "--strip-debug",
            "--strip-producers", "--strip-target-features", "-o", "blood-opt.wasm", cwd=work)
        payload = {
            "cases": cases(),
            "modules": {
                "c": base64.b64encode((work / "c-stream.wasm").read_bytes()).decode(),
                "blood": base64.b64encode((work / "blood-opt.wasm").read_bytes()).decode(),
            },
        }
        node = shutil.which("node") or shutil.which("node.exe") or "/mnt/c/Users/PC/AppData/Local/nodejs/node.EXE"
        checker = str(HERE / "stream_check.mjs")
        if node.lower().endswith((".exe", ".com")):
            checker = subprocess.check_output(["wslpath", "-w", checker], text=True).strip()
        subprocess.run([node, checker], input=json.dumps(payload).encode(),
                       check=True, timeout=120)


if __name__ == "__main__":
    main()
