"""Prepare the two class packs for a linked mod engine, using local build inputs."""
import argparse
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


def run(*args, **kwargs):
    subprocess.run([str(a) for a in args], cwd=REPO, check=True, **kwargs)


def _digest(path):
    with path.open("rb") as stream:
        h = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
        return h.hexdigest()


def _prepare_module(source, out, work, tool):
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
        flags = ("--no-traps-never-happen",)
        script = HERE.parent / "optimize_engine.py"
        deps = [source, Path(tool), script, HERE.parent / "wsc03.py", REPO / "port263/split_huge_wasm.py"]
        key = " ".join([*flags, *map(_digest, deps)])

        def record(module, funcmap):
            return (key + " " + _digest(module) + " " + _digest(funcmap)).encode("ascii")

        if stamp.is_file() and target.is_file() and symbols.is_file():
            if stamp.read_bytes() == record(target, symbols):
                print("mod engine: reused verified wasm-opt output", flush=True)
                return
        run(sys.executable, "-I", script, source, candidate, "--wasm-opt", tool, *flags)
        if (mapping.is_file() and mapping.stat().st_size
                and 0 < candidate.stat().st_size < source.stat().st_size):
            (work / stamp.name).write_bytes(record(candidate, mapping))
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
    sys.path.insert(0, str(HERE.parent))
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
    args.out.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(prefix="mod-packs-", dir=args.out.parent) as tmp:
        work = Path(tmp)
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
        _prepare_module(wasm, args.out, work, None if args.no_wasm_opt else _optimizer())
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
