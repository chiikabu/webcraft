"""Independent, content-addressed caches for splitting and optimizing the linked Wasm."""

import mmap
import shutil
import sys
import tempfile
from pathlib import Path

from . import tools
from .io_utils import (bytes_sha256, copy_file_atomic, file_sha256, json_bytes,
                       read_stamp, write_stamp)

WASM = "classes263.wasm"
RUNTIME = WASM + "-runtime.js"


def _symbols(wasm):
    return wasm.with_name(wasm.name + ".funcmap")


def describe_output(wasm, optimized):
    """Shared with optimize_engine.py. Only Binaryen success produces a symbol map."""
    wasm = Path(wasm)
    result = {"optimized": optimized, "funcmap": optimized, "size": wasm.stat().st_size,
              "sha256": file_sha256(wasm)}
    if optimized:
        symbols = _symbols(wasm)
        result.update(funcmap_size=symbols.stat().st_size, funcmap_sha256=file_sha256(symbols))
    return result


def _validate(wasm, optimized):
    from port263.split_huge_wasm import sections_of, oversized

    with wasm.open("rb") as handle, mmap.mmap(handle.fileno(), 0, access=mmap.ACCESS_READ) as data:
        if data[:8] != b"\0asm\1\0\0\0":
            raise ValueError("invalid Wasm header: %s" % wasm)
        for sid, start, size in sections_of(data):
            if sid == 10 and oversized(data, {10: (start, size)}, 7_000_000):
                raise ValueError("Wasm function exceeds 7,000,000 bytes: %s" % wasm)
    result = describe_output(wasm, optimized)
    if optimized and not result["funcmap_size"]:
        raise ValueError("empty symbol map for %s" % wasm)
    return result


def _cached_stage(cache, stage, inputs, work, force, produce):
    key = bytes_sha256(json_bytes(inputs))
    entry = cache / (stage + "-" + key)
    stamp = entry / "stamp.json"
    cached = entry / WASM
    if not force:
        previous = read_stamp(stamp)
        if previous.get("key") == key:
            try:
                actual = _validate(cached, stage == "optimize")
                if actual == previous.get("output"):
                    print("engine %s up to date" % stage)
                    return cached, actual
            except (OSError, ValueError, IndexError):
                pass

    candidate = work / (stage + ".wasm")
    outcome = produce(candidate)
    optimized = stage == "optimize" and outcome.get("optimized") is True
    actual = _validate(candidate, optimized)
    if stage == "optimize":
        if outcome != actual:
            raise ValueError("optimizer result does not match its output")
        if not optimized:
            # An exit-zero fallback is usable for this build only. Retry next time.
            stamp.unlink(missing_ok=True)
            return candidate, actual

    copy_file_atomic(candidate, cached)
    if optimized:
        copy_file_atomic(_symbols(candidate), _symbols(cached))
    write_stamp(stamp, {"key": key, "output": actual})
    return candidate, actual


def process_engine(root, build, linked, run, *, wasm_opt=True, size=False, force=False, require_speed=False):
    root, build, linked = Path(root), Path(build), Path(linked)
    cache = build / "engine-cache"
    cache.mkdir(parents=True, exist_ok=True)
    splitter = root / "port263" / "split_huge_wasm.py"
    optimizer = root / "scripts" / "optimize_engine.py"
    source = linked / WASM
    if require_speed and (size or not wasm_opt or not tools.find_wasm_opt() or not shutil.which("node")):
        raise ValueError("packaging requires Binaryen -O3 and Node validation")

    with tempfile.TemporaryDirectory(dir=cache) as tmp:
        work = Path(tmp)
        # Snapshot linked inputs into the private workspace before hashing or
        # splitting so a concurrent link cannot poison the cache key or pair
        # a runtime JS file with a different Wasm module.
        source_snap = work / ("linked-" + WASM)
        runtime_snap = work / ("linked-" + RUNTIME)
        shutil.copyfile(source, source_snap)
        shutil.copyfile(linked / RUNTIME, runtime_snap)

        def split(output):
            run([sys.executable, str(splitter), str(source_snap), str(output)])

        splitter_sha = file_sha256(splitter)
        split_key = [file_sha256(source_snap), splitter_sha]
        module, info = _cached_stage(cache, "split", split_key, work, force, split)
        if wasm_opt:
            tool = tools.find_wasm_opt()
            # optimize_engine.py imports Wasm parsing/encoding helpers from split_huge_wasm.py.
            opt_key = [info["sha256"], file_sha256(optimizer), splitter_sha,
                       file_sha256(root / "scripts" / "wsc03.py"),
                       "size" if size else "speed", tools.tool_fingerprint(tool),
                       tools.tool_fingerprint(shutil.which("node"))]

            def optimize(output):
                report = work / "result.json"
                cmd = [sys.executable, str(optimizer), str(module), str(output), "--result-json", str(report)]
                if tool:
                    cmd.extend(["--wasm-opt", str(tool)])
                if size:
                    cmd.append("--size")
                run(cmd)
                return read_stamp(report)

            module, info = _cached_stage(cache, "optimize", opt_key, work, force, optimize)

        if require_speed and not info["optimized"]:
            raise ValueError("Binaryen did not produce a verified -O3 engine")

        target = build / "engine" / WASM
        _symbols(target).unlink(missing_ok=True)
        copy_file_atomic(module, target)
        if info["funcmap"]:
            copy_file_atomic(_symbols(module), _symbols(target))
        copy_file_atomic(runtime_snap, target.parent / RUNTIME)
