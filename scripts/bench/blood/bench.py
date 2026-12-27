#!/usr/bin/env python3
"""Compare one-shot Webcraft transport decoders. All build products stay temporary."""
import base64
import json
import random
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPTS = HERE.parents[1]
sys.path.insert(0, str(SCRIPTS))
import minecraft_xz as xz


def fixtures():
    rng = random.Random(263)
    samples = [b"", bytes(range(256)), bytes(range(255, -1, -1))]
    samples.extend(bytes([b]) * n for b in [0, 1, 127, 254, 255] for n in [1, 7, 128, 1024])
    samples.extend(rng.randbytes(n) for n in [1, 2, 15, 255, 256, 511, 4096, 65537])
    cases = []
    for mode, spec in enumerate([xz._UUTF4_SPEC, xz._XUTF3_SPEC]):
        for raw in samples:
            encoded = xz._uutf4_encode_py(raw, spec).encode("utf-8")
            cases.append([mode, base64.b64encode(encoded).decode(), base64.b64encode(raw).decode()])
    return cases


def main():
    with tempfile.TemporaryDirectory(prefix="transport-") as tmp:
        work = Path(tmp)
        for source in ("transport.blood", "package.blood", "baseline.c"):
            shutil.copy(HERE / source, work)
        shutil.copy(SCRIPTS / "uutf4.c", work)

        def run(*cmd):
            subprocess.run(cmd, cwd=work, check=True)

        run("clang", "--target=wasm32-unknown-unknown", "-Oz", "-mbulk-memory", "-flto",
            "-nostdlib", "-Wl,--strip-all,--no-entry,--export-memory,--export=decode",
            "-o", "c.wasm", "baseline.c")
        run("blood", "build", "transport", "--emit", "cdylib", "--target",
            "wasm32-unknown-unknown", "--release", "--opt", "z", "-o", "blood.wasm")

        # Both one-shot decoders accept host-provided buffers. No allocator exports needed.
        roots = [{"name": name, "export": name, "root": True} for name in ("memory", "decode")]
        (work / "roots.json").write_text(json.dumps(roots), encoding="utf-8")
        modules = {}
        for name in ("c", "blood"):
            raw, small = name + ".wasm", name + ".opt.wasm"
            run("wasm-metadce", "--all-features", "--graph-file=roots.json", raw, "-o", "trim.wasm")
            run("wasm-opt", "trim.wasm", "--all-features", "-Oz", "--strip-debug",
                "--strip-producers", "--strip-target-features", "-o", small)
            for file in (raw, small):
                modules[file] = base64.b64encode((work / file).read_bytes()).decode()

        payload = {"cases": fixtures(), "modules": modules}
        subprocess.run(["node", str(HERE / "check.mjs")], check=True,
                       input=json.dumps(payload).encode())


if __name__ == "__main__":
    main()
