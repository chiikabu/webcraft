#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Build the standalone XZ decoder from source using Zig's bundled C toolchain."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent

def _find_wasm_opt():
    exe = "wasm-opt.exe" if os.name == "nt" else "wasm-opt"
    for cand in (
        os.environ.get("WASM_OPT"),
        shutil.which("wasm-opt"),
        Path.home() / "emsdk" / "upstream" / "bin" / exe,
    ):
        if not cand:
            continue
        p = Path(shutil.which(str(cand)) or str(cand))
        if p.is_file():
            return str(p)
    return None

def cached(zig, cache_dir):
    from buildlib import artifacts

    library = ROOT / "target_teavm_263/xz-loader/c/xz"
    files = [__file__, ROOT / "scripts/xz_decoder.c", ROOT / "scripts/uutf4.c", ROOT / "scripts/ppmd7.c",
             *sorted(library.glob("*.c")), *sorted(library.glob("*.h"))]
    entry = artifacts.Entry(cache_dir, "xz-loader", [
        artifacts.sources(*files), artifacts.executable(zig), artifacts.executable(_find_wasm_opt()),
    ])

    def compile_decoder():
        data = build(zig)
        if not data.startswith(b"\x00asm"):
            raise ValueError("built xz_loader.wasm has invalid magic")
        return data

    return entry.blob(compile_decoder, report=True)


def build(zig="zig"):
    library = ROOT / "target_teavm_263/xz-loader/c/xz"
    sources = [ROOT / "scripts/xz_decoder.c", ROOT / "scripts/uutf4.c", ROOT / "scripts/ppmd7.c",
               *[library / name for name in
                 ("xz_dec_stream.c", "xz_dec_lzma2.c", "xz_crc32.c")]]
    with tempfile.TemporaryDirectory(prefix="xz-decoder-") as temporary:
        output = Path(temporary) / "decoder.wasm"
        subprocess.run([zig, "cc", "-target", "wasm32-wasi", "-mexec-model=reactor",
                        "-O3", "-flto", "-DXZ_DEC_SINGLE", "-I" + str(library), *map(str, sources),
                        "-Wl,--export=decode", "-Wl,--export=malloc", "-Wl,--export=free",
                        "-Wl,--export=u4_inbuf", "-Wl,--export=u4_init",
                        "-Wl,--export=u4_feed", "-Wl,--export=u4_finish",
                        "-Wl,--export=ppmd7_decode",
                        "-Wl,--max-memory=2147483648", "-Wl,--strip-all", "-o", str(output)],
                       check=True, timeout=120)
        wasm_opt = _find_wasm_opt()
        if wasm_opt:
            opt_out = Path(temporary) / "decoder.opt.wasm"
            r = subprocess.run(
                [wasm_opt, "-O3", "--enable-bulk-memory", "--enable-sign-ext",
                 "--strip-debug", "--strip-producers", "--strip-target-features",
                 str(output), "-o", str(opt_out)],
                capture_output=True, text=True, timeout=60,
            )
            if r.returncode == 0 and opt_out.is_file() and opt_out.stat().st_size > 0:
                return opt_out.read_bytes()
            raise ValueError("wasm-opt failed for the XZ decoder: " + r.stderr.strip())
        return output.read_bytes()

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="new decoder Wasm file")
    parser.add_argument("--zig", default="zig")
    args = parser.parse_args()
    try:
        if args.output.exists() or args.output.is_symlink():
            raise ValueError("Output must be a new file")
        data = build(args.zig)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open("xb") as stream:
            stream.write(data)
        print(f"XZ_DECODER_BUILT {len(data)} bytes SHA-256 {hashlib.sha256(data).hexdigest()}")
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(2, f"XZ decoder build failed: {error}\n")
