"""Prepare the two class packs for a linked mod engine, using local build inputs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
from itertools import zip_longest
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
TARGET = REPO / "target_teavm_263"
sys.path.insert(0, str(HERE.parent))
from buildlib import artifacts
from mod_engine.engine_pack import SIZES

OPT_FLAGS = ("--no-traps-never-happen",)
MINECRAFT_INIT = "net/minecraft/client/Minecraft.<init>(Lnet/minecraft/client/main/GameConfig;)V"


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


def _method_code(data, owner, method):
    """Read just the constant pool and Code needed to check a woven method."""
    stream = io.BytesIO(data)

    def u2():
        return struct.unpack(">H", stream.read(2))[0]

    if stream.read(4) != b"\xca\xfe\xba\xbe":
        raise ValueError(f"Invalid class file for {owner}")
    stream.seek(8)
    pool = [None] * u2()
    index = 1
    while index < len(pool):
        tag = stream.read(1)[0]
        if tag == 1:
            pool[index] = stream.read(u2()).decode("utf-8", "replace")
        elif tag in (7, 8, 16, 19, 20):
            pool[index] = u2()
        elif tag in (9, 10, 11, 12):
            pool[index] = (u2(), u2())
        elif tag in (3, 4, 17, 18):
            stream.read(4)
        elif tag in (5, 6):
            stream.read(8)
            index += 1
        elif tag == 15:
            stream.read(3)
        else:
            raise ValueError(f"Bad constant pool tag {tag} in {owner}")
        index += 1
    stream.read(2)
    if pool[pool[u2()]] != owner:
        raise ValueError(f"Wrong class file for {owner}")
    stream.read(2)
    stream.read(2 * u2())
    for methods in (False, True):  # fields precede methods
        for _ in range(u2()):
            stream.read(2)
            key = pool[u2()] + pool[u2()]
            for _ in range(u2()):
                attr, size = struct.unpack(">HI", stream.read(6))
                if methods and key == method and pool[attr] == "Code":
                    _, _, length = struct.unpack(">HHI", stream.read(8))
                    return pool, stream.read(length)
                stream.seek(size, io.SEEK_CUR)
    raise ValueError(f"Missing code for {owner}.{method}")


def _instructions(code):
    """Yield instruction boundaries, including the variable-width JVM opcodes."""
    pos = 0
    while pos < len(code):
        op = code[pos]
        if op in (0xaa, 0xab):  # tableswitch / lookupswitch, aligned after the opcode
            start = (pos + 4) & ~3
            if op == 0xaa:
                low, high = struct.unpack_from(">ii", code, start + 4)
                size = start + 12 + 4 * (high - low + 1) - pos
            else:
                size = start + 8 + 8 * struct.unpack_from(">i", code, start + 4)[0] - pos
        elif op == 0xc4:
            size = 6 if code[pos + 1] == 0x84 else 4
        else:
            size = SIZES.get(op, 1)
        if size <= 0 or pos + size > len(code):
            raise ValueError(f"Invalid instruction at byte {pos}")
        yield pos, op, pos + size
        pos += size


def _method_sites(data, owner, method):
    """Match EngineWeaver.sites and the translator's before/store/after numbering."""
    pool, code = _method_code(data, owner, method)
    sites = []
    ready = not method.startswith("<init>(")
    pending = 0
    for pos, op, after in _instructions(code):
        if not 0xb2 <= op <= 0xbb or op == 0xba:  # invokedynamic has no site
            continue
        ref = pool[struct.unpack_from(">H", code, pos + 1)[0]]
        if op == 0xbb:
            if ready:
                sites.append("BN" + pool[ref])
            else:
                pending += 1
            continue
        cls, nt = ref
        name, desc = pool[nt]
        if not ready:
            # Nested allocations in arguments precede the actual super/this call.
            if op == 0xb7 and pool[name] == "<init>":
                pending -= 1
                ready = pending < 0
            continue
        member = pool[pool[cls]] + "." + pool[name]
        key = "F" + member + ":" + pool[desc] if op < 0xb6 else "M" + member + pool[desc]
        sites.append("B" + key)
        if op >= 0xb6 and after < len(code):
            if 0x36 <= code[after] <= 0x4e or code[after] == 0xc4 and 0x36 <= code[after + 1] <= 0x3a:
                sites.append("S" + key)
        sites.append("A" + key)
    return sites


def _check_class_pack(pack, table):
    """Reject mismatched class packs before they silently lose in-method mixin hooks."""
    sites = json.loads(table.read_bytes()).get("sites", {})
    if not sites.get(MINECRAFT_INIT):
        raise ValueError(f"Missing {MINECRAFT_INIT} sites in {table.name}")
    with zipfile.ZipFile(pack) as archive:
        try:
            ported = json.loads(archive.read("port/classes.json"))
        except KeyError as exc:
            raise ValueError(f"Missing port/classes.json in {pack.name}") from exc
        for key, row in sites.items():
            owner, method = key.split(".", 1)
            path = ("port/" if owner in ported else "") + owner + ".class"
            try:
                actual = _method_sites(archive.read(path), owner, method)
            except (KeyError, IndexError, TypeError, struct.error) as exc:
                raise ValueError(f"Missing or malformed {path} in {pack.name}") from exc
            expected = row[1:]  # row[0] names the synthetic hook
            for index, (found, wanted) in enumerate(zip_longest(actual, expected, fillvalue="<end>")):
                if found != wanted:
                    raise ValueError(f"{pack.name} and {table.name} disagree on {key} at site {index}: "
                                     f"{found} vs {wanted}. Rebuild the port classes and relink the mod engine together.")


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
    _check_class_pack(Path(out) / "engine-classes.zip", Path(out) / "engine-table.json")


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


def _cached_files(cache, phase, recipe, outputs, produce, *, check=None):
    """Restore a complete phase into private work files. Validate before caching or publishing."""
    entry = artifacts.Entry(cache, phase, recipe)
    hit = entry.load()
    if hit is None:
        produce()
    else:
        for path in outputs:
            path.write_bytes(hit[path.name])
        print(f"mod engine: reused {phase}", flush=True)
    if check:
        check()
    if hit is None:
        entry.save({p.name: p.read_bytes() for p in outputs})
    return entry.key


def _compile(cache, dest, sources, javac, cp, toolchain):
    flags = ["--release", "21", "-proc:none"]
    entry = artifacts.Entry(cache, "javac-" + dest.name, [flags, toolchain, artifacts.sources(*sources)])
    hit = entry.load()
    if hit is None:
        run(javac, *flags, "-cp", cp, "-d", dest, *sources)
        entry.save({p.relative_to(dest).as_posix(): p.read_bytes() for p in sorted(dest.rglob("*.class"))})
    else:
        for name, data in hit.items():
            path = dest / name
            if path.suffix != ".class" or not path.resolve().is_relative_to(dest.resolve()):
                raise ValueError("invalid cached Java output")
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_bytes(data)
        print(f"mod engine: reused javac {dest.name}", flush=True)
    return entry.key


def _prepare_packs(args, work, classes, game, table, libs, game_libs):
    cache = REPO / "build/mod-engine-cache"
    java, javac = args.jdk / "bin/java", args.jdk / "bin/javac"
    # The release file identifies the JDK build. Stubs and names also depend on
    # the actual runtime image, including vendor and locally patched modules.
    toolchain = [artifacts.sources(args.jdk / "release", args.jdk / "lib/modules", *libs),
                 artifacts.executable(shutil.which(str(java))), artifacts.executable(shutil.which(str(javac)))]
    cp = os.pathsep.join(map(str, libs))
    runner, tools = work / "runner", work / "tools"
    runner_key = _compile(cache, runner, sorted((HERE / "mixin").glob("*.java")), javac, cp, toolchain)
    tool_key = _compile(cache, tools, [HERE / name for name in
                        ("Ported.java", "PortPack.java", "JdkStubs.java", "JdkNames.java")], javac, cp, toolchain)
    launch = [java, "-cp", str(tools) + os.pathsep + cp]
    stubs, api, names = work / "jdkstubs.jar", work / "compiler-api.jar", work / "names.wcn"
    stub_key = _cached_files(cache, "jdk-stubs", tool_key, [stubs, api],
                             lambda: run(*launch, "JdkStubs", stubs, api))
    names_key = _cached_files(cache, "jdk-names", tool_key, [names], lambda: run(*launch, "JdkNames", names))
    mixin = work / "mixin-classes.zip"
    _cached_files(cache, "mixin-classes", [runner_key, stub_key, artifacts.sources(
        HERE / "mixin_pack.py", HERE / "mixins.txt")], [mixin],
        lambda: run(sys.executable, HERE / "mixin_pack.py", "--out", mixin,
                    "--stubs", stubs, "--api", api, "--classes", runner, *libs))

    # ranges.py checks every generated source against the manifest, even on hits.
    paths, changes, port = work / "ranges.txt", work / "changed.txt", work / "ported.zip"
    run(sys.executable, HERE / "ranges.py", REPO.as_posix(), paths)
    browser = [(p.relative_to(classes).as_posix(), _digest(p)) for p in sorted(classes.rglob("*.class"))]

    def build_port():
        with changes.open("wb") as output:
            run(*launch, "Ported", paths, classes, game, stdout=output)
        run(*launch, "PortPack", args.jar, changes, port, HERE / "engine.txt", classes, game)

    port_key = _cached_files(cache, "ported", [tool_key, browser, artifacts.sources(
        args.jar, game, HERE / "engine.txt", HERE / "ranges.py", paths, REPO / "patches/manifest.json")],
        [port], build_port)
    pack = work / "engine-classes.zip"
    recipe = [port_key, names_key, artifacts.sources(
        table, *game_libs, HERE / "engine_pack.py", HERE.parent / "mc_class_pack.py",
        HERE.parent / "mc_class_pack_fastutil.txt", HERE / "EngineWeaver.java", HERE / "HookIndex.java",
        HERE / "mixins.txt", HERE / "fastutil.txt", HERE / "jdk_functions.txt", HERE / "opened.txt")]
    _cached_files(cache, "engine-classes", recipe, [pack],
                  lambda: run(sys.executable, HERE / "engine_pack.py", "--jar", args.jar, "--table", table,
                              "--jdk-names", names, "--browser-classes", classes, "--ported", port, "--out", pack,
                              *(opt for path in game_libs for opt in ("--lib", path))),
                  check=lambda: _check_class_pack(pack, table))


def prepare(args):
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
    if (args.out / wasm.name).resolve() == wasm.resolve():
        raise ValueError("Choose a separate --out directory to keep the linked module intact")
    args.out.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(prefix="mod-packs-", dir=args.out.parent) as tmp:
        work = Path(tmp)
        # Pack classes in parallel with Binaryen. Keep outputs private until
        # both jobs succeed, even if javac or V8 rejects a candidate.
        module_out = work / "module"
        module_out.mkdir()
        packed_table = work / table.name
        shutil.copyfile(table, packed_table)
        tool = None if args.no_wasm_opt else _optimizer()
        if tool:
            try:
                check_prepared_module(args.out)
            except (OSError, ValueError, zipfile.BadZipFile):
                pass
            else:
                for suffix in ("", ".funcmap", ".sha256"):
                    name = wasm.name + suffix
                    shutil.copyfile(args.out / name, module_out / name)
        with ThreadPoolExecutor(max_workers=1) as pool:
            optimize = pool.submit(_prepare_module, wasm, module_out, work, tool, REPO / "build/engine-cache")
            _prepare_packs(args, work, classes, game, packed_table, libs, game_libs)
            optimize.result()
            if _digest(table) != _digest(packed_table):
                raise ValueError("mod engine table changed during preparation")
        for suffix in ("", ".funcmap", ".sha256"):
            name = wasm.name + suffix
            if (module_out / name).exists():
                os.replace(module_out / name, args.out / name)
            else:
                (args.out / name).unlink(missing_ok=True)
        for path in [packed_table, work / "engine-classes.zip", work / "mixin-classes.zip"]:
            os.replace(path, args.out / path.name)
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
