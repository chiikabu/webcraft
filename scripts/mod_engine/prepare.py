"""Prepare the two class packs for a linked mod engine, using local build inputs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
TARGET = REPO / "target_teavm_263"
sys.path.insert(0, str(HERE.parent))
from buildlib import artifacts

OPT_FLAGS = ("--no-traps-never-happen",)


def run(*args, **kwargs):
    subprocess.run([str(a) for a in args], cwd=REPO, check=True, **kwargs)


def _digest(path):
    with path.open("rb") as stream:
        h = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
        return h.hexdigest()


def _module_key(source, tool):
    deps = [source, Path(tool), HERE.parent / "optimize_engine.py", HERE.parent / "wsc03.py",
            REPO / "port263/split_huge_wasm.py"]
    node = shutil.which("node")
    if node:
        deps.append(Path(node))
    return " ".join([*OPT_FLAGS, *map(_digest, deps)])


def _record(key, module, funcmap):
    return (key + " " + _digest(module) + " " + _digest(funcmap)).encode("ascii")


def check_prepared_module(out):
    tool = _optimizer()
    source = TARGET / "javascript-wasm-gc/wasm-gc/classes263m.wasm"
    target = Path(out) / source.name
    stamp = target.with_suffix(".wasm.sha256")
    symbols = target.with_suffix(".wasm.funcmap")
    if not tool or not stamp.is_file() or not symbols.is_file() or not symbols.stat().st_size:
        raise ValueError("missing verified -O3 mod engine, run scripts/mod_engine/prepare.py")
    key = _module_key(source, tool)
    if stamp.read_bytes() != _record(key, target, symbols):
        # Earlier stamps omitted Node. Require matching Binaryen, flags,
        # source, helpers and both outputs, then revalidate in this V8.
        if stamp.read_bytes() != _record(key.rsplit(" ", 1)[0], target, symbols):
            raise ValueError("stale mod engine or optimizer, rerun scripts/mod_engine/prepare.py")
        from optimize_engine import verify_output
        ok, reason, _ = verify_output(str(target), target.read_bytes(), shutil.which("node"))
        if not ok:
            raise ValueError(reason)
        from buildlib.io_utils import write_bytes_atomic
        write_bytes_atomic(stamp, _record(key, target, symbols))
    if _digest(TARGET / "build/mod-engine/engine-table.json") != _digest(Path(out) / "engine-table.json"):
        raise ValueError("stale mod engine table, rerun scripts/mod_engine/prepare.py")


def _prepare_module(source, out, work, tool, cache_dir=None):
    """Leave TeaVM's original intact. Only replace it with a smaller checked module."""
    target = out / source.name
    if target.resolve() == source.resolve():
        raise ValueError("Choose a separate --out directory to keep the linked module intact")
    symbols = target.with_suffix(".wasm.funcmap")
    stamp = target.with_suffix(".wasm.sha256")
    candidate = work / source.name
    mapping = candidate.with_suffix(".wasm.funcmap")
    if tool:
        # Same choice of passes on every platform: full -O3 speed passes like
        # the plain engine, while keeping trapping operations observable by
        # translated Java code. Include the canonicalizer in the key.
        script = HERE.parent / "optimize_engine.py"
        key = _module_key(source, tool)
        if stamp.is_file() and target.is_file() and symbols.is_file():
            if stamp.read_bytes() == _record(key, target, symbols):
                print("mod engine: reused verified wasm-opt output", flush=True)
                return
        entry = artifacts.Entry(cache_dir, "mod-opt", key)
        hit = entry.load()
        if hit is not None:
            candidate.write_bytes(hit["wasm"])
            mapping.write_bytes(hit["map"])
            print("mod engine: restored verified wasm-opt output", flush=True)
        else:
            run(sys.executable, "-I", script, source, candidate, "--wasm-opt", tool, *OPT_FLAGS)
        if (mapping.is_file() and mapping.stat().st_size
                and 0 < candidate.stat().st_size < source.stat().st_size):
            if _module_key(source, tool) != key:
                raise ValueError("mod link or toolchain changed during optimization")
            if cache_dir and hit is None:
                entry.save({"wasm": candidate.read_bytes(), "map": mapping.read_bytes()})
            (work / stamp.name).write_bytes(_record(key, candidate, mapping))
            os.replace(candidate, target)
            os.replace(mapping, symbols)
            os.replace(work / stamp.name, stamp)
            return
    shutil.copyfile(source, candidate)
    os.replace(candidate, target)
    stamp.unlink(missing_ok=True)
    symbols.unlink(missing_ok=True)


def _optimizer():
    # Use the same Binaryen discovery as the vanilla link. A mod build
    # requires the V8 compile check before adopting the optional output.
    if not shutil.which("node"):
        return None
    from optimize_engine import find_wasm_opt
    tool = find_wasm_opt(None)
    return str(Path(tool).resolve()) if tool and os.access(tool, os.X_OK) else None


def prepare(args):
    java = args.jdk / "bin/java"
    javac = args.jdk / "bin/javac"
    classes = TARGET / "build/classes/java/main"
    game = REPO / "game263/build/libs/game263-reconstructed-flipped.jar"
    table = TARGET / "build/mod-engine/engine-table.json"
    wasm = TARGET / "javascript-wasm-gc/wasm-gc/classes263m.wasm"
    inputs = [classes, game, table, wasm, args.jar]
    for path in inputs:
        if not path.exists():
            raise FileNotFoundError(path)
    libs = sorted(args.mixin_libs.glob("*.jar"))
    libs = [p for p in libs if p.name.startswith(("asm-", "sponge-mixin-", "mixinextras-"))]
    game_libs = sorted(args.libraries.glob("*.jar"))
    for library in ("commons-compress", "jopt-simple"):
        if not any(p.name.startswith(library + "-") for p in game_libs):
            raise ValueError(f"Missing {library} in the local game library directory")
    cp = os.pathsep.join(map(str, libs))
    if (args.out / wasm.name).resolve() == wasm.resolve():
        raise ValueError("Choose a separate --out directory to keep the linked module intact")
    args.out.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(prefix="mod-packs-", dir=args.out.parent) as tmp:
        work = Path(tmp)
        # Pack classes in parallel with Binaryen. Keep outputs private until
        # both jobs succeed, even if javac or V8 rejects a candidate.
        module_out = work / "module"
        module_out.mkdir()
        tool = None if args.no_wasm_opt else _optimizer()
        if tool:
            try:
                check_prepared_module(args.out)
            except (OSError, ValueError):
                pass
            else:
                for suffix in ("", ".funcmap", ".sha256"):
                    name = wasm.name + suffix
                    shutil.copyfile(args.out / name, module_out / name)
        with ThreadPoolExecutor(max_workers=1) as pool:
            optimize = pool.submit(_prepare_module, wasm, module_out, work, tool, REPO / "build/engine-cache")
            runner = work / "runner"
            tools = work / "tools"
            paths = work / "ranges.txt"
            changes = work / "changed.txt"
            port = work / "ported.zip"
            stubs = work / "jdkstubs.jar"
            compiler_api = work / "compiler-api.jar"
            names = work / "names.wcn"
            compile_args = [javac, "--release", "21", "-proc:none", "-cp", cp, "-d"]
            run(*compile_args, runner, *sorted((HERE / "mixin").glob("*.java")))
            run(*compile_args, tools, HERE / "Ported.java", HERE / "PortPack.java", HERE / "JdkStubs.java",
                HERE / "JdkNames.java")
            launch = [java, "-cp", str(tools) + os.pathsep + cp]
            run(*launch, "JdkStubs", stubs, compiler_api)
            run(*launch, "JdkNames", names)
            run(sys.executable, HERE / "mixin_pack.py", "--out", work / "mixin-classes.zip",
                "--stubs", stubs, "--api", compiler_api, "--classes", runner, *libs)
            run(sys.executable, HERE / "ranges.py", REPO.as_posix(), paths)
            with changes.open("wb") as output:
                run(*launch, "Ported", paths, classes, game, stdout=output)
            run(*launch, "PortPack", args.jar, changes, port, HERE / "engine.txt", classes, game)
            run(sys.executable, HERE / "engine_pack.py", "--jar", args.jar, "--table", table,
                "--jdk-names", names,
                "--browser-classes", classes,
                "--ported", port, "--out", work / "engine-classes.zip",
                *(opt for path in game_libs for opt in ("--lib", path)))
            optimize.result()
        for suffix in ("", ".funcmap", ".sha256"):
            name = wasm.name + suffix
            if (module_out / name).exists():
                os.replace(module_out / name, args.out / name)
            else:
                (args.out / name).unlink(missing_ok=True)
        for path in [table, work / "engine-classes.zip", work / "mixin-classes.zip"]:
            shutil.copyfile(path, args.out / path.name)
        if args.fabric_api:
            shutil.copyfile(args.fabric_api, args.out / "fabric-api.jar")
        try:
            if str(HERE) not in sys.path:
                sys.path.insert(0, str(HERE))
            import intermediary_pack
            intermediary_pack.ensure_pack(args.out / "intermediary-121.pack", REPO / "build/cache/intermediary-121.pack")
        except Exception as exc:
            print(f"mod engine: skipped intermediary-121.pack ({exc})", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path, required=True, help="JDK 25 home")
    parser.add_argument("--jar", type=Path, required=True, help="Original client jar")
    parser.add_argument("--libraries", type=Path, required=True, help="Directory of game library jars")
    parser.add_argument("--mixin-libs", type=Path, required=True, help="Directory of ASM, Mixin and MixinExtras jars")
    parser.add_argument("--fabric-api", type=Path)
    parser.add_argument("--out", type=Path, required=True, help="Directory passed to stage_site.py --mod-engine")
    parser.add_argument("--no-wasm-opt", action="store_true",
                        help="Keep the raw mod engine even when Binaryen and Node are available")
    args = parser.parse_args()
    for name, value in vars(args).items():
        if isinstance(value, Path):
            setattr(args, name, value.resolve())
    prepare(args)
