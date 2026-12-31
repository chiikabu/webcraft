#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Build the browser client from your own Minecraft installation.

    python build.py preflight [--minecraft-dir DIR]
    python build.py all --jdk17 PATH --jdk25 PATH [--minecraft-dir DIR]

Steps (run one by name, or `all`):

    sources    decompile the classes this port changes and apply patches/ to them
    preflight  validate port metadata and the launcher JAR/library set
    jar        compile the patched classes into a versioned build directory
    compiler   build the patched TeaVM compiler into the same directory
    link       link the game to WebAssembly (about 20 minutes, 12 GB of free RAM), then optimize
               it with Binaryen's wasm-opt if that is installed (3 more minutes; --no-wasm-opt
               skips it, for quicker development builds)
    wgsl-translator
               build tools/wgsl-translator into the versioned build directory
               (optional: runs automatically when staging site if Rust + wasm32 target are installed)
    site       assemble the playable folder in site-<version>/
    package    use existing TeaVM links for a JS-only rebuild, stage and pack both extreme HTMLs

Nothing here downloads Minecraft. The jar, its libraries and its assets are read from the
launcher's folder, so start the configured Minecraft version once in the official launcher first.
"""
import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = os.path.dirname(os.path.abspath(__file__))
BUILD = os.path.join(ROOT, "build")
PATCHES = os.path.join(ROOT, "patches")
PORT_VERSION = os.path.join(ROOT, "port_version.json")
sys.path.insert(0, os.path.join(ROOT, "scripts"))
from buildlib import engine_cache, io_utils, paths, sources as source_cache, tools
from buildlib.tools import default_minecraft_dir
from minecraft_xz import format_experiments_help, parse_experiments

def fail(message):
    sys.exit("build.py: " + message)

def sha(path, kind="sha256"):
    return io_utils.file_hash(path, kind)

def read_text(path):
    return io_utils.read_text(path)

def write_text(path, text):
    io_utils.write_text_atomic(path, text)

def run(args, **kwargs):
    print("+ " + " ".join(str(a) for a in args[:6]) + (" ..." if len(args) > 6 else ""), flush=True)
    subprocess.run([str(a) for a in args], check=True, **kwargs)


class BuildTopology:
    """Version-derived module and output names, kept separate from patch content."""

    def __init__(self, minecraft_version, override=None):
        self.minecraft_version = str(minecraft_version)
        self.minecraft_line, self.suffix = self._line(self.minecraft_version)
        if override:
            self.minecraft_line, self.suffix = self._line(str(override))
        self.set_module_suffix(self.suffix)
        # Keep the legacy cache location stable for the existing 26.3 build.
        self.build_root = os.path.join(ROOT, paths.build_dir(self.minecraft_version))

    def set_module_suffix(self, module_suffix):
        self.port_project = "port" + module_suffix
        self.game_project = "game" + module_suffix
        self.target_project = "target_teavm_" + module_suffix
        self.gradle_namespace = "web" + module_suffix
        self.classes_name = "classes" + module_suffix
        self.baked_name = "baked" + module_suffix + ".bin"
        self.port_java = os.path.join(ROOT, self.port_project, "java")
        self.target_java = os.path.join(ROOT, self.target_project, "src", "main", "java")
        self.target_dir = os.path.join(ROOT, self.target_project)

    @staticmethod
    def _line(value):
        raw = value.strip()
        if re.fullmatch(r"\d{3,}", raw):
            parts = (raw[:2], raw[2:])
        else:
            parts = tuple(re.findall(r"\d+", raw))
            if len(parts) < 2:
                raise ValueError("topology must contain a Minecraft major and minor version")
            parts = parts[:2]
        if not all(parts):
            raise ValueError("topology must contain numeric Minecraft major and minor parts")
        return ".".join(parts), "".join(parts)

    def expected_output_roots(self):
        return {
            self.port_project + "/java",
            self.target_project + "/src/main/java",
        }

def java_tool_options(*required):
    """Keep caller-selected JVM options while adding options required by the build."""
    existing = os.environ.get("JAVA_TOOL_OPTIONS", "").strip()
    return " ".join(value for value in (existing, *(str(item).strip() for item in required)) if value)

def java(home, tool="java"):
    path = tools.resolve_java_tool(home, tool)
    if not path:
        fail("no %s in %s" % (tool, home))
    return path

def find_naga(explicit=None):
    return tools.find_naga(explicit)

def find_tool(env_var, name, extra_candidates=()):
    return tools.find_tool(env_var, name, extra_candidates)

def _find_wgsl_wasm_opt():
    home = os.path.expanduser("~")
    wopt_exe = "wasm-opt.exe" if os.name == "nt" else "wasm-opt"
    return find_tool("WASM_OPT", "wasm-opt", [
        os.path.join(home, "emsdk", "upstream", "bin", wopt_exe),
    ])

def _rustc_version(crate_dir, cargo=None):
    # Use the same working directory as cargo so rustup honors toolchain overrides.
    exe = "rustc.exe" if os.name == "nt" else "rustc"
    rustc = find_tool("RUSTC", "rustc", [Path(cargo).with_name(exe)] if cargo else ())
    if rustc:
        try:
            return subprocess.check_output([rustc, "-V"], cwd=crate_dir, text=True,
                                           stderr=subprocess.DEVNULL, timeout=10).strip()
        except (OSError, subprocess.SubprocessError):
            pass
    return None


def _wgsl_translator_stamp(crate_dir, *, wasm_opt=True, wopt_identity=None, cargo=None):
    h = hashlib.sha256()
    watched = [
        os.path.join(crate_dir, "Cargo.toml"),
        os.path.join(crate_dir, "Cargo.lock"),
        os.path.join(crate_dir, "build.rs"),
        os.path.join(crate_dir, ".cargo", "config.toml"),
    ]
    src_dir = os.path.join(crate_dir, "src")
    if os.path.isdir(src_dir):
        for folder, _, names in os.walk(src_dir):
            for name in sorted(names):
                if name.endswith(".rs"):
                    watched.append(os.path.join(folder, name))
    for path in sorted(watched):
        if not os.path.isfile(path):
            continue
        rel = os.path.relpath(path, crate_dir).replace(os.sep, "/")
        h.update(rel.encode("utf-8"))
        h.update(b"\0")
        with open(path, "rb") as handle:
            h.update(handle.read())
        h.update(b"\0")
    h.update(b"mode\0")
    h.update(io_utils.json_bytes({"wasm_opt": bool(wasm_opt), "wopt": wopt_identity,
                                  "rustc": _rustc_version(crate_dir, cargo)}))
    return h.hexdigest()

def build_wgsl_translator(force=False, wasm_opt=True, optional=False, build_root=BUILD):
    crate_dir = os.path.join(ROOT, "tools", "wgsl-translator")
    manifest = os.path.join(crate_dir, "Cargo.toml")
    out_dir = os.path.join(build_root, "wgsl-translator")
    out_wasm = os.path.join(out_dir, "minecraft_web_wgsl.wasm")
    stamp_path = out_wasm + ".stamp"
    if not os.path.isfile(manifest):
        if optional:
            return out_wasm if os.path.isfile(out_wasm) else None
        fail("wgsl-translator crate not found at " + crate_dir)
    home = os.path.expanduser("~")
    cargo_exe = "cargo.exe" if os.name == "nt" else "cargo"
    cargo_home_env = os.environ.get("CARGO_HOME")
    cargo = find_tool("CARGO", "cargo", [
        os.path.join(cargo_home_env, "bin", cargo_exe) if cargo_home_env else None,
        os.path.join(home, ".cargo", "bin", cargo_exe),
        os.path.join(home, "Tools", "cargo", "bin", cargo_exe),
    ])
    if not cargo:
        if optional:
            if os.path.isfile(out_wasm):
                print("wgsl-translator: cargo not found, reusing prebuilt %s" % os.path.relpath(out_wasm, ROOT))
                return out_wasm
            print("wgsl-translator: cargo not found, skipping WebGPU shader pack translator build")
            return None
        fail("cargo not found (install Rust with target wasm32-unknown-unknown)")
    wopt = _find_wgsl_wasm_opt() if wasm_opt else None
    wopt_identity = tools.tool_fingerprint(wopt) if wopt else None
    stamp = _wgsl_translator_stamp(crate_dir, wasm_opt=wasm_opt, wopt_identity=wopt_identity, cargo=cargo)
    if (not force and os.path.isfile(out_wasm) and os.path.isfile(stamp_path)
            and read_text(stamp_path).strip() == stamp):
        print("wgsl-translator up to date (%s)" % os.path.relpath(out_wasm, ROOT))
        return out_wasm
    env = dict(os.environ)
    env["CARGO_TARGET_DIR"] = os.path.join(out_dir, "target")
    rustup_default = os.path.join(home, ".rustup")
    if not env.get("RUSTUP_HOME") and os.path.isdir(rustup_default):
        env["RUSTUP_HOME"] = rustup_default
    cmd = [cargo, "build", "--manifest-path", manifest, "--target", "wasm32-unknown-unknown", "--release", "--lib"]
    tools_cargo = os.path.join(home, "Tools", "cargo")
    default_cache = os.path.join(home, ".cargo", "registry", "cache")
    tools_cache = os.path.join(tools_cargo, "registry", "cache")
    # Cargo stores downloaded crates one level below cache, by registry.
    def has_naga(cache):
        return any(path.is_file() for path in Path(cache).glob("*/naga-30.0.1.crate"))

    if (not env.get("CARGO_HOME") and os.path.isdir(tools_cache)
            and not has_naga(default_cache) and has_naga(tools_cache)):
        env["CARGO_HOME"] = tools_cargo
        cmd.append("--offline")
    try:
        run(cmd, env=env, cwd=crate_dir)
    except subprocess.CalledProcessError:
        if optional:
            if os.path.isfile(out_wasm):
                print("wgsl-translator: cargo build failed, reusing prebuilt %s" % os.path.relpath(out_wasm, ROOT))
                return out_wasm
            print("wgsl-translator: cargo build failed (ensure 'rustup target add wasm32-unknown-unknown'); skipping")
            return None
        raise
    built = os.path.join(out_dir, "target", "wasm32-unknown-unknown", "release", "minecraft_web_wgsl.wasm")
    if not os.path.isfile(built):
        fail("expected built wasm at " + built)
    os.makedirs(out_dir, exist_ok=True)
    part = out_wasm + ".part"
    shutil.copyfile(built, part)
    opt_failed = False
    if wasm_opt and wopt:
        opt_part = out_wasm + ".opt.part"
        try:
            run([
                wopt, "-Oz",
                "--enable-bulk-memory",
                "--enable-bulk-memory-opt",
                "--enable-nontrapping-float-to-int",
                "--enable-sign-ext",
                "--enable-mutable-globals",
                "--enable-multivalue",
                "--enable-reference-types",
                "--strip-debug",
                "--strip-producers",
                "--strip-target-features",
                part, "-o", opt_part,
            ])
            os.replace(opt_part, part)
        except subprocess.CalledProcessError:
            opt_failed = True
            if os.path.exists(opt_part):
                os.unlink(opt_part)
    os.replace(part, out_wasm)
    if opt_failed:
        if os.path.exists(stamp_path):
            os.unlink(stamp_path)
    else:
        write_text(stamp_path, stamp + "\n")
    print("wrote %s (%.2f MB)" % (os.path.relpath(out_wasm, ROOT), os.path.getsize(out_wasm) / 1e6))
    return out_wasm

def step_wgsl_translator(inputs):
    build_wgsl_translator(force=getattr(inputs, "force", False), wasm_opt=getattr(inputs, "wasm_opt", True),
                          optional=False, build_root=inputs.build_root)

def _site_baked_sha256(site_dir, asset_name="baked263.bin"):
    meta_path = os.path.join(site_dir, "shard_meta.json")
    if os.path.isfile(meta_path):
        try:
            meta = json.loads(read_text(meta_path))
            if meta.get("bakedSha256"):
                return meta["bakedSha256"]
        except (OSError, json.JSONDecodeError):
            pass
    idx_path = os.path.join(site_dir, "assets_index.json.gz")
    bin_path = os.path.join(site_dir, "assets.bin.gz")
    if os.path.isfile(idx_path) and os.path.isfile(bin_path):
        try:
            with open(idx_path, "rb") as f:
                idx = json.loads(gzip.decompress(f.read()).decode("utf-8"))
            off = None
            length = None
            cur = 0
            for name, val in idx.items():
                if isinstance(val, list) and len(val) == 2:
                    o0, l0 = int(val[0]), int(val[1])
                else:
                    o0, l0 = cur, int(val)
                    cur += l0
                if name == "assets/minecraft/shaders/" + asset_name:
                    off, length = o0, l0
                    break
            if off is not None and length is not None:
                with open(bin_path, "rb") as f:
                    raw = gzip.decompress(f.read())
                return hashlib.sha256(raw[off:off + length]).hexdigest()
        except (OSError, EOFError, json.JSONDecodeError, ValueError, TypeError):
            pass
    return None

class Inputs:

    def __init__(self, args):
        with open(os.path.join(PATCHES, "manifest.json"), encoding="utf-8") as f:
            self.manifest = json.load(f)
        with open(PORT_VERSION, encoding="utf-8") as f:
            self.port_version = json.load(f)
        mc = self.manifest["minecraft"]
        try:
            manifest_topology = BuildTopology(mc["version"])
            self.topology = BuildTopology(mc["version"], args.topology)
        except (KeyError, ValueError) as error:
            fail("invalid Minecraft topology: %s" % error)
        if self.topology.suffix != manifest_topology.suffix:
            fail("--topology %s does not match the manifest target %s" %
                 (args.topology, manifest_topology.minecraft_line))
        self.minecraft_dir = os.path.abspath(args.minecraft_dir or default_minecraft_dir())
        self.jar = os.path.abspath(args.jar or os.path.join(
            self.minecraft_dir, "versions", mc["version"], mc["version"] + ".jar"))
        self.jdk17, self.jdk25 = args.jdk17, args.jdk25
        self.build_root = self.topology.build_root
        self.patched_jar = os.path.join(self.build_root, "client-%s-patched.jar" % mc["version"])
        self.maven = os.path.join(self.build_root, "teavm", "maven")
        self.site_dir = os.path.join(ROOT, paths.site_dir(mc["version"]))
        roots = set()
        for entry in self.manifest.get("classes", {}).values():
            for output in entry.get("outputs", ()):
                path = output.get("path", "").replace("\\", "/")
                if "/" in path:
                    roots.add(path.rsplit("/java/", 1)[0] + "/java" if "/java/" in path else path.split("/src/", 1)[0] + "/src/main/java")
        self.manifest_output_roots = roots
        # When a checkout keeps the shared port263/game263/target_teavm_263 Gradle
        # modules for a newer Minecraft line, bind module paths to them while keeping
        # build_root and site_dir isolated per Minecraft version.
        if (self.topology.suffix != "263"
                and not os.path.isdir(os.path.join(ROOT, "port" + self.topology.suffix))
                and os.path.isdir(os.path.join(ROOT, "port263"))
                and self.manifest_output_roots
                and self.manifest_output_roots <= {"port263/java", "target_teavm_263/src/main/java"}):
            self.topology.set_module_suffix("263")

    def check_jar(self):
        mc = self.manifest["minecraft"]
        if not os.path.isfile(self.jar):
            fail("no client jar at %s (install %s with the official launcher, or pass --jar)"
                 % (self.jar, mc["version"]))
        if os.path.getsize(self.jar) != mc["size"] or sha(self.jar, "sha1") != mc["sha1"]:
            fail("%s is not the official %s client jar (sha1 %s)" % (self.jar, mc["version"], mc["sha1"]))

    def libraries(self):
        base = os.path.join(self.minecraft_dir, "libraries")
        paths = [os.path.join(base, *rel.split("/")) for rel in self.manifest["libraries"]]
        missing = [p for p in paths if not os.path.isfile(p)]
        if missing:
            fail("%d game libraries are missing under %s (first: %s). Start %s once in the launcher."
                 % (len(missing), base, missing[0], self.manifest["minecraft"]["version"]))
        return paths

    def topology_mismatch(self):
        expected = self.topology.expected_output_roots()
        return sorted(self.manifest_output_roots - expected)

    def require_topology(self, step):
        mismatch = self.topology_mismatch()
        if mismatch:
            fail("%s is blocked: patches/manifest.json outputs still target %s; update the manifest paths before generating 26.4 sources" %
                 (step, ", ".join(mismatch)))
        missing = [path for path in (self.topology.port_java, self.topology.target_java)
                   if not os.path.isdir(path)]
        if missing:
            fail("%s topology %s is not materialized (missing %s); preflight does not claim a full port" %
                 (step, self.topology.minecraft_line, ", ".join(os.path.relpath(path, ROOT) for path in missing)))

    def need(self, name):
        home = getattr(self, name)
        if not home:
            fail("pass --%s (or set %s_HOME)" % (name, name.upper()))
        return home

def download(spec, folder):
    path = os.path.join(folder, spec["url"].rsplit("/", 1)[-1])
    if not (os.path.isfile(path) and sha(path) == spec["sha256"]):
        os.makedirs(folder, exist_ok=True)
        print("downloading " + spec["url"], flush=True)
        urllib.request.urlretrieve(spec["url"], path + ".part")
        if sha(path + ".part") != spec["sha256"]:
            fail("checksum mismatch for " + spec["url"])
        os.replace(path + ".part", path)
    return path

def decompile(inputs, out):
    vineflower = download(inputs.manifest["decompiler"], os.path.join(inputs.build_root, "tools"))
    return source_cache.reconstruct_raw(
        inputs.manifest, inputs.jar, inputs.libraries(), java(inputs.need("jdk25")),
        vineflower, out, run, workers=getattr(inputs, "source_workers", 2),
        force=getattr(inputs, "force", False))

def step_sources(inputs):
    inputs.require_topology("sources")
    inputs.check_jar()
    try:
        raw = decompile(inputs, os.path.join(inputs.build_root, "raw"))
        source_cache.apply_patches(
            inputs.manifest, raw, ROOT, PATCHES,
            os.path.join(inputs.build_root, "sources.json"),
            legacy_stamp=os.path.join(BUILD, "sources.json"),
            force=getattr(inputs, "force", False),
            managed_roots=inputs.topology.expected_output_roots())
    except ValueError as error:
        fail(str(error))

def step_jar(inputs):
    inputs.require_topology("jar")
    inputs.check_jar()
    sources_root = inputs.topology.port_java
    sources = []
    for folder, _, names in os.walk(sources_root):
        sources += [os.path.join(folder, name) for name in names if name.endswith(".java")]
    sources.sort()
    expected = inputs.manifest["jar_sources"]
    if len(sources) != expected:
        fail("%s has %d sources, expected %d: run the sources step first" %
             (os.path.relpath(sources_root, ROOT), len(sources), expected))
    javac = java(inputs.need("jdk25"), "javac")
    libraries = inputs.libraries()
    options = ["-g", "-nowarn", "-proc:none", "-encoding", "UTF-8"]
    signatures = (".RSA", ".SF", ".DSA", ".EC")
    compression, level = zipfile.ZIP_DEFLATED, 1
    recipe = {
        "client": inputs.manifest["minecraft"]["sha1"],
        "libraries": tools.library_fingerprints(libraries),
        "compile_only": inputs.manifest.get("compile_only", []),
        "javac": tools.tool_fingerprint(javac, "-version"),
        "options": options,
        "assembly": ["original-then-sorted-replacements-v1", signatures, compression, level],
        "sources": [[os.path.relpath(path, sources_root).replace(os.sep, "/"), sha(path)]
                    for path in sources],
    }
    jar_stamp = io_utils.bytes_sha256(io_utils.json_bytes(recipe))
    stamp_path = inputs.patched_jar + ".stamp"
    previous = io_utils.read_stamp(stamp_path)
    if (not getattr(inputs, "force", False) and previous.get("key") == jar_stamp
            and os.path.isfile(inputs.patched_jar)
            and sha(inputs.patched_jar) == previous.get("sha256")):
        print("patched jar up to date (%s)" % os.path.relpath(inputs.patched_jar, ROOT))
        return
    os.makedirs(inputs.build_root, exist_ok=True)
    extra = [download(spec, os.path.join(inputs.build_root, "tools")) for spec in inputs.manifest.get("compile_only", [])]
    classpath = os.pathsep.join([inputs.jar] + libraries + extra)
    with tempfile.TemporaryDirectory(prefix="patched-classes-", dir=inputs.build_root) as work:
        classes = os.path.join(work, "classes")
        os.makedirs(classes)
        argfile = os.path.join(work, "javac.args")
        with open(argfile, "w", encoding="utf-8") as f:
            f.write("\n".join(options) + "\n-d\n\"%s\"\n-cp\n\"%s\"\n"
                    % (classes.replace("\\", "/"), classpath.replace("\\", "/")))
            f.writelines('"%s"\n' % path.replace("\\", "/") for path in sources)
        run([javac, "@" + argfile])
        replaced = {}
        for folder, _, names in os.walk(classes):
            for name in names:
                path = os.path.join(folder, name)
                replaced[os.path.relpath(path, classes).replace(os.sep, "/")] = path
        with io_utils.atomic_path(inputs.patched_jar) as part:
            with zipfile.ZipFile(inputs.jar) as source, \
                    zipfile.ZipFile(part, "w", compression, compresslevel=level) as target:
                for info in source.infolist():
                    name = info.filename

                    if name in replaced or (name.startswith("META-INF/") and name.endswith(signatures)):
                        continue
                    target.writestr(info, source.read(name))
                for name in sorted(replaced):
                    target.write(replaced[name], name)
            built_sha = sha(part)
    io_utils.write_stamp(stamp_path, {"key": jar_stamp, "sha256": built_sha})
    print("wrote %s (%d classes replaced or added)" % (os.path.relpath(inputs.patched_jar, ROOT), len(replaced)))

def step_compiler(inputs):
    recipe = inputs.manifest["compiler"]
    build_root = getattr(inputs, "build_root", BUILD)
    version_jar = os.path.join(inputs.maven, "org", "teavm", "teavm-core", recipe["version"],
                               "teavm-core-%s.jar" % recipe["version"])
    stamp = os.path.join(build_root, "teavm", "built.txt")
    patch = os.path.join(PATCHES, "compiler.patch")
    if sha(patch) != recipe["patch_sha256"]:
        fail("patches/compiler.patch was altered (check out the repository without line-ending conversion)")
    expected_stamp = {
        "repository": recipe["repository"],
        "commit": recipe["commit"],
        "version": recipe["version"],
        "patch_sha256": recipe["patch_sha256"],
    }
    cached_stamp = io_utils.read_stamp(stamp)
    if os.path.isfile(version_jar):
        expected_stamp["jar_sha256"] = sha(version_jar)
    if (not getattr(inputs, "force", False) and os.path.isfile(version_jar)
            and cached_stamp == expected_stamp):
        print("compiler already built")
        return
    env = dict(os.environ, JAVA_HOME=inputs.need("jdk17"))
    # Keep the local Maven repository across compiler rebuilds. It contains
    # downloaded Gradle dependencies and can be several hundred megabytes.
    # Keep the pinned TeaVM checkout too, resetting it before each patch.
    teavm_root = os.path.join(build_root, "teavm")
    source = os.path.join(teavm_root, "source")
    git = ["git", "-C", source, "-c", "core.autocrlf=false", "-c", "core.longpaths=true"]
    # Keep the shallow checkout between compiler rebuilds. A patch change still
    # cleans the worktree before applying it, while a pinned commit avoids the
    # init/fetch/decompress work on every forced rebuild.
    reusable = os.path.isdir(os.path.join(source, ".git"))
    head = None
    if reusable:
        try:
            head = subprocess.check_output(git + ["rev-parse", "HEAD"], text=True,
                                           stderr=subprocess.DEVNULL).strip()
        except (OSError, subprocess.SubprocessError):
            reusable = False
    if reusable and head == recipe["commit"]:
        run(git + ["reset", "--hard", "-q", recipe["commit"]])
    else:
        if reusable:
            try:
                run(git + ["fetch", "-q", "--depth=1", recipe["repository"], recipe["commit"]])
                run(git + ["checkout", "-q", "--detach", recipe["commit"]])
            except subprocess.CalledProcessError:
                reusable = False
        if not reusable:
            shutil.rmtree(source, ignore_errors=True)
            os.makedirs(source)
            git = ["git", "-C", source, "-c", "core.autocrlf=false", "-c", "core.longpaths=true"]
            run(["git", "init", "-q", source])
            run(git + ["fetch", "-q", "--depth=1", recipe["repository"], recipe["commit"]])
            run(git + ["checkout", "-q", "--detach", "FETCH_HEAD"])
    run(git + ["clean", "-fdx", "-q"])
    run(git + ["apply", "--whitespace=nowarn", patch])
    wrapper = os.path.join(source, "gradlew.bat" if os.name == "nt" else "gradlew")
    run([wrapper, "-p", source, "--no-daemon", "--console=plain", "-Dmaven.repo.local=" + inputs.maven,
         "-Pteavm.project.version=" + recipe["version"], "-Pteavm.localNodeJS=true",
         "publishToMavenLocal", "-x", "javadoc"], env=env, cwd=source)
    expected_stamp["jar_sha256"] = sha(version_jar)
    io_utils.write_stamp(stamp, expected_stamp)

def step_link(inputs):
    inputs.require_topology("link")
    if not os.path.isfile(inputs.patched_jar):
        fail("run the jar step first")
    env = dict(os.environ, JAVA_HOME=inputs.need("jdk17"), JAVA_TOOL_OPTIONS=java_tool_options("-Xss32m"))
    wrapper = os.path.join(ROOT, "gradlew.bat" if os.name == "nt" else "gradlew")
    gradle_cmd = [
        wrapper, "--daemon" if getattr(inputs, "daemon", False) else "--no-daemon", "--console=plain",
        "-Dmaven.repo.local=" + inputs.maven,
        "-Porg.gradle.java.installations.paths=%s,%s" % (inputs.jdk17, inputs.need("jdk25")),
        "-P%s.reconstructedJar=%s" % (inputs.topology.game_project, inputs.patched_jar),
        "-P%s.linkMemoryMb=%d" % (inputs.topology.gradle_namespace, inputs.link_memory_mb),
    ]
    if getattr(inputs, "wasm_full", False):
        gradle_cmd.append("-P%s.wasmFull=true" % inputs.topology.gradle_namespace)
    if not getattr(inputs, "minimal_metadata", True):
        gradle_cmd.append("-P%s.minimalMetadata=false" % inputs.topology.gradle_namespace)
    gradle_cmd.append(":%s:buildWasmGC" % inputs.topology.target_project)
    run(gradle_cmd, env=env, cwd=ROOT)
    linked = os.path.join(inputs.topology.target_dir, "javascript-wasm-gc", "wasm-gc")
    engine = os.path.join(inputs.build_root, "engine")
    size = bool(getattr(inputs, "size", False) or getattr(inputs, "experiments", ()))
    engine_cache.process_engine(ROOT, inputs.build_root, linked, run, wasm_opt=inputs.wasm_opt,
                                size=size, force=getattr(inputs, "force", False))
    print("engine in " + os.path.relpath(engine, ROOT))

def _publish_site(staged, out):
    # Windows cannot replace a populated directory in one operation. Keep the
    # old tree outside the temporary directory until both renames succeed.
    if not out.exists():
        os.replace(staged, out)
        return
    if not out.is_dir() or out.is_symlink() or (hasattr(out, "is_junction") and out.is_junction()):
        fail("refusing to replace non-directory or linked site: %s" % out)
    previous = staged.with_name(staged.name + ".previous")
    os.replace(out, previous)
    try:
        os.replace(staged, out)
    except BaseException:
        try:
            os.replace(previous, out)
        except OSError as err:
            raise RuntimeError("site rollback failed, last working site retained at %s" % previous) from err
        raise
    try:
        shutil.rmtree(previous)
    except OSError as err:
        print("warning: could not remove previous site %s: %s" % (previous, err), file=sys.stderr)


def step_site(inputs):
    inputs.require_topology("site")
    inputs.check_jar()
    offline_only = getattr(inputs, "offline_only", False)
    mod_engine = getattr(inputs, "mod_engine", None)
    if mod_engine:
        from stage_site import MOD_ENGINE_WASM, MOD_ENGINE_PARTS
        for filename in [MOD_ENGINE_WASM, *(name for _, name in MOD_ENGINE_PARTS)]:
            if not os.path.isfile(os.path.join(mod_engine, filename)):
                fail("--mod-engine missing " + os.path.join(mod_engine, filename))
    wgsl_wasm = build_wgsl_translator(
        force=getattr(inputs, "force", False),
        wasm_opt=getattr(inputs, "wasm_opt", True),
        optional=True,
        build_root=inputs.build_root,
    )
    cmd = [sys.executable, os.path.join(ROOT, "scripts", "stage_site.py"), "--jar", inputs.jar,
           "--assets", os.path.join(inputs.minecraft_dir, "assets"),
            "--engine", os.path.join(inputs.build_root, "engine"),
           "--java", java(inputs.need("jdk25")), "--brotli-quality", str(inputs.brotli_quality)]
    naga = getattr(inputs, "naga", None) or find_naga()
    if naga:
        cmd += ["--naga", naga]
    if offline_only:
        cmd.append("--offline-only")
    if wgsl_wasm:
        cmd += ["--wgsl-translator-wasm", wgsl_wasm]
    if mod_engine:
        cmd += ["--mod-engine", mod_engine]
    if getattr(inputs, "force", False):
        cmd += ["--no-cache"]
    if getattr(inputs, "relays", None):
        cmd += ["--relays", inputs.relays]
    if getattr(inputs, "no_relays", False):
        cmd += ["--no-relays"]
    for exp_tag in getattr(inputs, "experiments", ()) or ():
        cmd += ["--experiment", exp_tag]
    out = Path(inputs.site_dir)
    with tempfile.TemporaryDirectory(prefix=".site-", dir=ROOT, ignore_cleanup_errors=True) as tmp:
        staged = Path(tmp)
        run([*cmd, "--out", tmp])
        for name in ("index.html", "shard_meta.json", "assets.bin.gz", "assets_index.json.gz",
                     "objects.bin.gz", "wasm-gc/%s.wasm" % inputs.topology.classes_name,
                     "wasm-gc/%s.wasm-runtime.js" % inputs.topology.classes_name):
            if not (staged / name).is_file() or not (staged / name).stat().st_size:
                fail("incomplete staged site: missing or empty " + name)
        json.loads(read_text(staged / "shard_meta.json"))
        feed = Path(ROOT) / "webcraft-version.json"
        if feed.is_file() and json.loads(read_text(staged / feed.name)) != json.loads(read_text(feed)):
            fail("release metadata changed during staging")

        warm = out / "shader-warm.json"
        if warm.is_file():
            old_baked_sha = _site_baked_sha256(out, inputs.topology.baked_name)
            if old_baked_sha and _site_baked_sha256(staged, inputs.topology.baked_name) == old_baked_sha:
                shutil.copyfile(warm, staged / warm.name)
                if not offline_only:
                    from serve_minecraft_web import precompress
                    precompress(staged, inputs.brotli_quality, only=[warm.name],
                                cache_dir=None if inputs.force else os.path.join(inputs.build_root, "stage-cache"))
                print("preserved site/shader-warm.json (baked shaders unchanged)")
        _publish_site(staged, out)
    print("done: python scripts/serve_minecraft_web.py --web " + os.path.relpath(out, ROOT))

def step_package(inputs):
    inputs.require_topology("package")
    """Reuse explicit link inputs. Never assume Gradle's Java inputs are unchanged for a link."""
    from serve_minecraft_web import compression_plan
    from stage_site import find_zig
    feed = json.loads(read_text(os.path.join(ROOT, "webcraft-version.json")))
    if (feed.get("schemaVersion") != 1 or not feed.get("releases")
            or feed["releases"][0]["version"] != feed["version"]
            or feed["minecraftVersion"] != inputs.manifest["minecraft"]["version"]):
        fail("release feed, newest entry and Minecraft target must agree before staging")
    if compression_plan(".br", 11)[0] is None:
        fail("package requires Python Brotli to produce the quality 11 site files")
    linked = os.path.join(inputs.topology.target_dir, "javascript-wasm-gc", "wasm-gc")
    try:
        if inputs.mod_engine:
            from mod_engine.prepare import check_prepared_module
            check_prepared_module(inputs.mod_engine)
        engine_cache.process_engine(ROOT, inputs.build_root, linked, run, require_speed=True, force=inputs.force)
    except (ValueError, OSError) as error:
        fail(str(error))
    step_site(inputs)
    site = inputs.site_dir
    if json.loads(read_text(os.path.join(site, "webcraft-version.json"))) != feed:
        fail("release metadata changed during staging")
    cmd = [sys.executable, os.path.join(ROOT, "scripts", "make_offline.py"),
           "--web", site, "--minecraft-dir", inputs.minecraft_dir, "--formats", "html", "--variants", "sound", "silent",
           "--profile", "extreme", "--xz-preset", "9", "--zig", find_zig(), "--no-relays"]
    if inputs.ota_out:
        cmd.extend(["--ota-out", inputs.ota_out])
    if inputs.ota_key:
        cmd.extend(["--ota-key", inputs.ota_key])
    if inputs.force:
        cmd.append("--no-cache")
    run(cmd)


def step_preflight(inputs):
    """Validate metadata and launcher dependencies without generating sources."""
    manifest = inputs.manifest
    mc = manifest.get("minecraft", {})
    configured = inputs.port_version.get("version")
    if configured != mc.get("version"):
        fail("port_version.json (%s) and patches/manifest.json (%s) disagree" %
             (configured, mc.get("version")))
    required = ("sha1", "size")
    missing = [name for name in required if name not in mc]
    if missing:
        fail("patches/manifest.json minecraft metadata is missing " + ", ".join(missing))
    libraries = manifest.get("libraries")
    if not isinstance(libraries, list) or not libraries:
        fail("patches/manifest.json must contain a non-empty libraries list")
    if len(set(libraries)) != len(libraries):
        fail("patches/manifest.json contains duplicate game libraries")
    asset_index = inputs.port_version.get("asset_index_id")
    if not isinstance(asset_index, str) or not asset_index.isdecimal():
        fail("port_version.json must name a numeric asset index")
    topology = inputs.topology
    mismatch = inputs.topology_mismatch()
    if mismatch:
        print("warning: manifest outputs still reference %s" % ", ".join(mismatch), file=sys.stderr)
        print("warning: source/jar/link/site steps remain blocked until 26.4 output paths are composed",
              file=sys.stderr)
    if getattr(inputs, "metadata_only", False):
        found = None
        print("metadata preflight OK: Minecraft %s, topology %s (%s)" %
              (mc["version"], topology.minecraft_line,
               os.path.relpath(topology.build_root, ROOT)))
    else:
        inputs.check_jar()
        found = inputs.libraries()
        index_path = Path(inputs.minecraft_dir) / "assets" / "indexes" / (asset_index + ".json")
        if not index_path.is_file():
            fail("no asset index at %s. Start %s once in the official launcher." % (index_path, configured))
        print("preflight OK: Minecraft %s, %d libraries, topology %s (%s)" %
              (mc["version"], len(found), topology.minecraft_line,
               os.path.relpath(topology.build_root, ROOT)))
    if mismatch:
        print("metadata is ready; this branch does not claim a full 26.4 source port")


STEPS = {
    "preflight": step_preflight,
    "sources": step_sources,
    "jar": step_jar,
    "compiler": step_compiler,
    "link": step_link,
    "wgsl-translator": step_wgsl_translator,
    "site": step_site,
    "package": step_package,
}
ALL_STEPS = ("preflight", "sources", "jar", "compiler", "link", "site")

def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("step", choices=[*STEPS, "all"])
    parser.add_argument("--topology", metavar="VERSION",
                        help="module topology to use, such as 26.4 or 264 (default: derive from manifest)")
    parser.add_argument("--jar", help="the official client jar (default: taken from --minecraft-dir)")
    parser.add_argument("--minecraft-dir", help="the launcher's game folder (default: the standard location)")
    parser.add_argument("--metadata-only", action="store_true",
                        help="preflight: validate JSON metadata without requiring the launcher JAR or libraries")
    parser.add_argument("--jdk17", default=os.environ.get("JDK17_HOME"), help="a JDK 17 home (or JDK17_HOME)")
    parser.add_argument("--jdk25", default=os.environ.get("JDK25_HOME"), help="a JDK 25 home (or JDK25_HOME)")
    parser.add_argument("--naga", default=None,
                        help="site: naga binary for WebGPU shaders (default: auto-detected from NAGA, PATH, or cargo bin)")
    parser.add_argument("--link-memory-mb", type=int, default=12288)
    parser.add_argument("--source-workers", type=int, default=2, metavar="N",
                        help="sources: isolated decompiler workers, each with a 4 GiB heap (default 2)")
    parser.add_argument("--daemon", action="store_true",
                        help="link: reuse the Gradle daemon (default --no-daemon)")
    parser.add_argument("--fast", action="store_true",
                        help="skip Binaryen and default to Brotli quality 4, keeping mandatory Wasm splitting")
    parser.add_argument("--no-wasm-opt", action="store_true",
                        help="link: skip Binaryen's wasm-opt after splitting oversized Wasm functions")
    parser.add_argument("--no-minimal-metadata", action="store_true",
                        help="link: disable TeaVM minimal reflection/generic metadata stripping (default: enabled)")
    parser.add_argument("--size", action="store_true",
                        help="link: optimize the linked wasm engine for minimal size (-Oz) instead of speed (-O3)")
    parser.add_argument("--wasm-full", action="store_true",
                        help="link: use TeaVM's aggressive WasmGC optimization profile (slower, smaller/faster output)")
    parser.add_argument("--force", action="store_true",
                        help="rebuild even when cached outputs match current inputs")
    parser.add_argument("--brotli-quality", type=int, choices=range(12), metavar="0-11",
                        help="site: Brotli quality of the .br files (default 11 with lgwin=24, SHA-256 cached; "
                             "pass 9 for faster uncached builds)")
    parser.add_argument("--relays", default=None,
                        help="site: bake obfuscated built-in relays from this file into staged site/")
    parser.add_argument("--no-relays", action="store_true",
                        help="site: exclude all built-in relay entries")
    parser.add_argument("--mod-engine", metavar="DIR",
                        help="site: include the linked Java mod engine and packs from scripts/mod_engine/prepare.py")
    parser.add_argument("--keep-site-br", action="store_true",
                        help="package: also generate hosted .br, .gz and .zst siblings")
    parser.add_argument("--ota-out", metavar="DIR", help="package: publish signed offline OTA artifacts here")
    parser.add_argument("--ota-key", metavar="PATH", help="package: signing key JSON (default WEBCRAFT_OTA_KEY)")
    parser.add_argument("--experiment", action="append", default=[], metavar="TAG[,TAG...]",
                        help="opt-in experimental lossy/altering optimizations (use --list-experiments)")
    parser.add_argument("--list-experiments", action="store_true",
                        help="print available --experiment tags and exit")
    if "--list-experiments" in sys.argv[1:]:
        print(format_experiments_help())
        return
    args = parser.parse_args()
    if args.source_workers < 1:
        parser.error("--source-workers must be at least 1")
    if args.brotli_quality is None:
        args.brotli_quality = 4 if args.fast else 11
    if args.step == "package":
        if args.ota_out and not (args.ota_key or os.environ.get("WEBCRAFT_OTA_KEY")):
            parser.error("--ota-out requires --ota-key or WEBCRAFT_OTA_KEY")
        if (args.fast or args.no_wasm_opt or args.size or args.wasm_full or args.experiment or args.brotli_quality != 11
                or args.relays):
            parser.error("package uses verified -O3 engines, Brotli 11, extreme defaults and no relays")
        args.no_relays = True
    try:
        experiments = parse_experiments(args.experiment)
    except ValueError as err:
        parser.error(str(err))
    inputs = Inputs(args)
    inputs.link_memory_mb = args.link_memory_mb
    inputs.source_workers = args.source_workers
    inputs.daemon = args.daemon
    inputs.wasm_opt = not (args.no_wasm_opt or args.fast)
    inputs.minimal_metadata = not args.no_minimal_metadata
    inputs.size = args.size
    inputs.wasm_full = args.wasm_full
    inputs.brotli_quality = args.brotli_quality
    inputs.naga = find_naga(args.naga)
    inputs.force = args.force
    inputs.relays = args.relays
    inputs.no_relays = args.no_relays
    inputs.offline_only = args.step == "package" and not args.keep_site_br
    inputs.ota_out = os.path.abspath(args.ota_out) if args.ota_out else None
    inputs.ota_key = os.path.abspath(args.ota_key) if args.ota_key else None
    inputs.mod_engine = os.path.abspath(args.mod_engine) if args.mod_engine else None
    inputs.experiments = experiments
    inputs.metadata_only = args.metadata_only
    for name in (ALL_STEPS if args.step == "all" else [args.step]):
        print("== " + name, flush=True)
        STEPS[name](inputs)

if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        fail("command failed with exit code %d" % error.returncode)
