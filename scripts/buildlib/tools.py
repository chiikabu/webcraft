"""Tool discovery and cache identities for the Python build entry points."""

import os
import shutil
import subprocess
import sys

from .io_utils import file_sha256


def default_minecraft_dir():
    override = os.environ.get("WEBCRAFT_MINECRAFT_DIR")
    if override:
        return os.path.abspath(os.path.expanduser(override))
    home = os.path.expanduser("~")
    if os.name == "nt":
        return os.path.join(os.environ.get("APPDATA", home), ".minecraft")
    if sys.platform == "darwin":
        return os.path.join(home, "Library", "Application Support", "minecraft")
    return os.path.join(home, ".minecraft")


def _first_executable(candidates):
    for candidate in candidates:
        if candidate:
            resolved = shutil.which(str(candidate)) or candidate
            if os.path.isfile(resolved):
                return os.path.abspath(resolved)
    return None


def find_tool(env_var, name, extra_candidates=()):
    return _first_executable([os.environ.get(env_var), shutil.which(name), *extra_candidates])


def find_naga(explicit=None):
    home = os.path.expanduser("~")
    exe = "naga.exe" if os.name == "nt" else "naga"
    cargo_home = os.environ.get("CARGO_HOME")
    return _first_executable([
        explicit,
        os.environ.get("NAGA"),
        shutil.which("naga"),
        os.path.join(cargo_home, "bin", exe) if cargo_home else None,
        os.path.join(home, "Tools", "cargo", "bin", exe),
        os.path.join(home, ".cargo", "bin", exe),
        os.path.join(home, ".cargo", "bin", "naga"),
    ])


def find_wasm_opt(explicit=None):
    # The engine uses Binaryen's installation root, unlike the translator's WASM_OPT.
    exe = "wasm-opt" + (".exe" if os.name == "nt" else "")
    candidates = [explicit]
    if os.environ.get("BINARYEN"):
        candidates.append(os.path.join(os.environ["BINARYEN"], "bin", exe))
    candidates.append(shutil.which("wasm-opt"))
    for root in (os.environ.get("EMSDK"), os.path.join(os.path.expanduser("~"), "emsdk")):
        if root:
            candidates.append(os.path.join(root, "upstream", "bin", exe))
    return next((c for c in candidates if c and os.path.isfile(c)), None)


def resolve_java_tool(home=None, tool="java", *, explicit=None):
    """Build requires a specific JDK. Standalone staging uses --java, JAVA_HOME or PATH."""
    if home is not None:
        path = os.path.join(home, "bin", tool + (".exe" if os.name == "nt" else ""))
        return path if os.path.isfile(path) else None
    default = os.environ.get("JAVA_HOME")
    return shutil.which(explicit or (os.path.join(default, "bin", tool) if default else tool))


def tool_fingerprint(path, version_flag="--version"):
    if not path:
        return None
    identity = {"sha256": file_sha256(path)}
    try:
        proc = subprocess.run([path, version_flag], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, errors="replace", timeout=10)
        if proc.returncode == 0:
            identity["version"] = proc.stdout.strip()
    except (OSError, subprocess.SubprocessError):
        pass
    return identity


def library_fingerprints(paths):
    # Order matters when multiple libraries define the same class.
    return [[str(path), file_sha256(path)] for path in paths]
