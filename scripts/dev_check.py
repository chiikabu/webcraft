#!/usr/bin/env python3
"""Run fast, offline repository checks with Python 3.12 and Node 24."""

from __future__ import annotations

import argparse
from collections import Counter
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from functools import partial
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from time import perf_counter
import traceback

ROOT = Path(__file__).resolve().parents[1]
MOD = "scripts/mod_engine"
DEFAULT_WORKERS = min(8, os.cpu_count() or 2)
DEFAULT_TIMEOUT = 300
Task = Callable[[], list[str] | None]

EXCLUDED_MOD_FIXTURES = {"run_packs": "Binds an HTTP server and writes build/."}
MOD_FIXTURES = """
access_widener animals area_tools armor atomic_fields attachments campaign canopy
check_table class_guard class_pack compare_terrain compat_120 compat_264 compatibility compiled_calls compressed_stack
computer crafting crops crosshair_compat cursor decay display engine_arrays engine_download engine_enum
engine_init engine_time entrypoints exhibit face_storage factories fancymenu_compat feature_checks
field_slots food frame_capture gallery game_data game_input generated_blocks gson_output habitat
handling harvest hidden_class_and_executor initializer_readers inspect_actions inspector_pipe jar_inflate key_options
key_trials ladder lambda_fast landscape litematica_schematic_render live_log loader_evidence market market_evidence
menus migrations mixin_arguments mixin_capture mixin_md_and_unsafe mod_compile_speed mod_reload_loop mod_ui_compat modpack_compile_perf movement open_dir openal_efx oneclient_full_pack oneconfig_compat orbs pairs pasture
pipeline_capture portable portal prewarm profile_cost recording recovery registry_check
registry_sync renderer_compat_and_url routes runtime_events runtime_proof scenario screen_probe server_start
settings_trial shader_pacing shaping shared_save signals slabs smithing spawn_control
spin_yield_and_map_perf spr_audio_burst starter station_activity station_evidence station_heat station_hotbar station_service
stations statue stonecutting storage storage_evidence superflat surface_frame
template_evidence terminal throwable_trace translation_scan translator_data
translator_text travel unsupported_mods uses vein virtual_paths workbench worker_boot worker_boot_diagnostics worker_entry
worker_threads workshop world_evidence worldedit
""".split()


def git_paths(command: str, *args: str, timeout: float = DEFAULT_TIMEOUT) -> list[str]:
    raw = subprocess.check_output(["git", command, "-z", *args], cwd=ROOT, timeout=timeout)
    return [os.fsdecode(path) for path in raw.split(b"\0") if path]


def tracked_files(timeout: float = DEFAULT_TIMEOUT) -> list[str]:
    return git_paths("ls-files", timeout=timeout)


def relevant_checks(paths: list[str], names: list[str]) -> set[str]:
    """Select groups conservatively. Unknown inputs or runner changes need the full gate."""
    selected = set()
    for path in paths:
        if path.startswith("docs/") or path in {"README.md", "LICENSE", "NOTICE"}:
            continue
        if path in {"scripts/dev_check.py", ".github/workflows/ci.yml"}:
            return set(names)
        if path.endswith(".py"):
            selected.add("py-compile")
        if path.endswith((".js", ".mjs")):
            selected.add("js-syntax")
        if path.startswith("patches/") or path in {"scripts/verify_patches_composition.py", "scripts/source_edits.py"}:
            selected.update(("patches-composition", "python-unit-tests", "translator-wiring", "webgpu-selfcheck"))
        elif path.startswith("scripts/mod_engine/"):
            selected.update(("mod-engine-node-tests", "python-unit-tests", "translator-wiring"))
        elif path.startswith("scripts/test_") and path.endswith(".py"):
            selected.add("relay-privacy" if path == "scripts/test_relay_privacy.py" else "python-unit-tests")
        elif path == "webcraft-version.json" or path == "scripts/java_es5_audit.py":
            selected.update(("java-es5-audit", "python-unit-tests"))
        elif path.startswith(("scripts/webgpu_", "scripts/gen_")):
            selected.update(("offline-selfchecks", "webgpu-selfcheck", "python-unit-tests"))
        elif path in {"scripts/chrome_smoke_gate.py", "scripts/offline_size_selfcheck.py"}:
            selected.add("python-unit-tests")
        elif path.startswith("scripts/") and path.endswith(".mjs"):
            selected.update(("node-selfchecks", "python-unit-tests"))
        elif path.startswith("target_teavm_263/"):
            selected.update(("java-es5-audit", "translator-wiring", "webgpu-selfcheck",
                             "node-selfchecks", "mod-engine-node-tests", "relay-privacy", "python-unit-tests"))
        else:
            return set(names)
    return selected


def compile_python(files: list[str]) -> None:
    for path in files:
        if path.endswith(".py"):
            compile((ROOT / path).read_bytes(), path, "exec")


def skip_reasons(output: str) -> list[str]:
    reasons = []
    for line in output.splitlines():
        # unittest -v, Node TAP directives and fixture diagnostics.
        match = re.search(r"""\.\.\. skipped ['"](.*)['"]$""", line)
        if match:
            reasons.append(match[1])
        elif re.match(r"^\s*(?:ok \d+ .*)?# SKIP\b", line):
            reasons.append(line.partition("# SKIP")[2].strip() or line.strip())
    return reasons


def run(*args: str, cwd: Path = ROOT, pythonpath: str | None = None,
        timeout: float = DEFAULT_TIMEOUT, stdin: str | None = None) -> list[str]:
    env = dict(os.environ, PYTHON=sys.executable, PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1", NO_COLOR="1")
    if pythonpath:
        env["PYTHONPATH"] = pythonpath
    try:
        result = subprocess.run(args, cwd=cwd, env=env, capture_output=True, input=stdin,
                                timeout=timeout, encoding="utf-8", errors="replace")
    except subprocess.TimeoutExpired as exc:
        raise RuntimeError(f"Timed out after {timeout:g}s: {' '.join(args)[:250]}") from exc
    if result.returncode:
        command = "node (batch syntax check)" if args[:2] == ("node", "--experimental-vm-modules") else " ".join(args)
        raise RuntimeError(f"{command} (exit {result.returncode})\n"
                           f"{result.stdout.rstrip()}\n{result.stderr.rstrip()}".rstrip())
    return skip_reasons(result.stdout + "\n" + result.stderr)


# Pass the list on stdin to avoid Windows command length limits. Never link,
# evaluate or resolve imports. Node's CLI also accepts CommonJS top-level
# return and auto-detected ESM in .js, so confirm Script rejections with it.
JS_PARSER = r"""
const fs = require("node:fs"), vm = require("node:vm");
const {spawnSync} = require("node:child_process");
for (const filename of JSON.parse(fs.readFileSync(0, "utf8"))) {
    const moduleFile = filename.endsWith(".mjs");
    try {
        const source = fs.readFileSync(filename, "utf8");
        if (moduleFile) new vm.SourceTextModule(source, {identifier: filename});
        else new vm.Script(source, {filename});
    } catch (err) {
        if ((!moduleFile && err instanceof SyntaxError) || !vm.SourceTextModule) {
            const check = spawnSync(process.execPath, ["--check", filename], {encoding: "utf8"});
            if (check.status === 0) continue;
            console.error(filename, check.stderr || check.error || err.message);
        } else {
            console.error(filename + ": " + err);
        }
        process.exitCode = 1;
    }
}
"""


def check_js_syntax(paths: list[str], timeout: float = DEFAULT_TIMEOUT, cwd: Path = ROOT) -> None:
    if not paths:
        raise RuntimeError("No tracked inputs")
    try:
        run("node", "--experimental-vm-modules", "-e", JS_PARSER,
            stdin=json.dumps(paths), cwd=cwd, timeout=timeout)
    except RuntimeError as exc:
        if "bad option: --experimental-vm-modules" not in str(exc):
            raise
        errors = []
        for path in paths:
            try:
                run("node", "--check", path, cwd=cwd, timeout=timeout)
            except RuntimeError as error:
                errors.append(str(error))
        if errors:
            raise RuntimeError("\n".join(errors)) from exc


def python_tests(files: list[str]) -> list[str]:
    # Pass explicit names to unittest so discovery never imports an untracked test.
    tests = []
    for path in files:
        directory, _, name = path.rpartition("/")
        if path == "scripts/test_relay_privacy.py":
            continue  # Dedicated relay-privacy group.
        if directory == "scripts" and name.startswith("test_") and name.endswith(".py"):
            tests.append(path)
        elif directory == f"{MOD}/probe" and name.endswith("_test.py"):
            tests.append(path)
    return tests + ["scripts.mod_engine.test_prepare", "scripts.mod_engine.test_offline"]


def python_batches(files: list[str], workers: int) -> list[list[str]]:
    # Start the slower compiler, build and JVM suites on separate workers.
    slow = ["scripts/test_limg_codec.py", "scripts/test_build_pipeline.py",
            "scripts/test_flip_class_versions.py", "scripts/test_mod_jar_inspector.py",
            "scripts/test_render_nether_lod_audio.py", "scripts.mod_engine.test_prepare",
            "scripts/test_webvia.py", "scripts/test_harness_invariants.py"]
    targets = sorted(python_tests(files), key=lambda p: slow.index(p) if p in slow else len(slow))
    return [targets[i::workers] for i in range(min(workers, len(targets)))]


def mod_tests() -> list[str]:
    return [f"{MOD}/{name}.test.mjs" for name in MOD_FIXTURES]


def run_mod_batch(paths: list[str], files: list[str], timeout: float = DEFAULT_TIMEOUT) -> list[str]:
    missing = sorted(set(paths).difference(files))
    if missing:
        raise RuntimeError(f"Missing tracked mod-engine fixtures: {', '.join(missing)}")
    # campaign creates build/ relative to cwd. class_pack invokes Python -I,
    # which ignores PYTHONDONTWRITEBYTECODE when importing class_pack.py.
    with tempfile.TemporaryDirectory() as tmp:
        scratch = Path(tmp)
        tests = []
        for path in paths:
            if path == f"{MOD}/class_pack.test.mjs":
                for src in (path, f"{MOD}/check_class_pack.mjs", f"{MOD}/class_pack.py",
                            "target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js"):
                    (scratch / src).parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(ROOT / src, scratch / src)
                tests.append(str(scratch / path))
            else:
                tests.append(str(ROOT / path))
        return run("node", "--test", "--test-reporter=tap", "--test-concurrency=1",
                   *tests, cwd=scratch, timeout=timeout)


def checks(files: list[str], workers: int = DEFAULT_WORKERS, timeout: float = DEFAULT_TIMEOUT,
           base: str = "HEAD", *, syntax_in_gate: bool = True) -> dict[str, list[Task]]:
    python = partial(run, sys.executable, timeout=timeout)
    node = partial(run, "node", timeout=timeout)
    javascript = [path for path in files if path.endswith((".js", ".mjs"))]
    audit_options = ["--skip-js-syntax"] if syntax_in_gate else []
    # Start the fixtures that spawn subprocesses early. Smaller batches let
    # other workers pick up the remaining files while those tests finish.
    heavy = {"translation_scan", "class_pack", "hidden_class_and_executor"}
    fixtures = sorted(mod_tests(), key=lambda p: Path(p).name.removesuffix(".test.mjs") not in heavy)
    batches = min(len(fixtures), workers * 2)
    # Match unittest discovery's sibling imports without walking either directory.
    pythonpath = os.pathsep.join(("scripts", f"{MOD}/probe"))
    return {
        "py-compile": [partial(compile_python, files)],
        "js-syntax": [partial(check_js_syntax, javascript, timeout)],
        "patches-composition": [partial(python, "scripts/verify_patches_composition.py", "--base", base)],
        "java-es5-audit": [partial(python, "scripts/java_es5_audit.py", "--tracked", *audit_options)],
        "webgpu-selfcheck": [partial(python, "scripts/webgpu_selfcheck.py")],
        "translator-wiring": [partial(python, "scripts/jvm_translator_selfcheck.py", "--wiring-only", "--check-sources")],
        "relay-privacy": [partial(python, "scripts/test_relay_privacy.py", "-v")],
        "python-unit-tests": [partial(python, "-m", "unittest", "-v", *batch, pythonpath=pythonpath)
                              for batch in python_batches(files, workers)],
        "offline-selfchecks": [
            partial(python, f"scripts/{name}.py", "--selfcheck")
            for name in ("gen_asset_index", "gen_lang_index", "gen_sound_index", "webgpu_generate_wgsl", "ota_sign")
        ] + [partial(python, "scripts/webgpu_shader_audit.py", "--selftest")],
        "node-selfchecks": [
            partial(node, "scripts/auth_redteam_selfcheck.mjs", "--strict", "--pass2"),
            partial(node, "scripts/modrinth_selfcheck.mjs", "--strict", "--offline"),
            partial(node, "scripts/modrinth_deps_selfcheck.mjs"),
            partial(node, "scripts/test_target_version.mjs"),
            partial(node, "--test", "--test-reporter=tap", "scripts/jdk_parity/results.test.mjs"),
            partial(node, "--test", "--test-reporter=tap", "scripts/test_runtime_js_fixes.mjs"),
            partial(node, "--test", "--test-reporter=tap", "scripts/test_mesh_transport.mjs"),
        ],
        "mod-engine-node-tests": [partial(run_mod_batch, fixtures[i::batches], files, timeout)
                                  for i in range(batches)],
    }


def timed(task: Task) -> tuple[float, float, str, list[str]]:
    start = perf_counter()
    skipped = []
    try:
        skipped = task() or []
        error = ""
    except (OSError, RuntimeError) as exc:
        error = str(exc) or type(exc).__name__
    except Exception:
        error = traceback.format_exc()
    return start, perf_counter(), error, skipped


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ci", action="store_true", help="Always run the full suite")
    parser.add_argument("--changed", nargs="?", const="HEAD", metavar="REF",
                        help="Select groups for tracked changes since REF (default HEAD)")
    parser.add_argument("--base", help="Base revision for patch composition (default --changed or HEAD)")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT, help="Seconds per subprocess")
    parser.add_argument("--workers", type=int, default=DEFAULT_WORKERS)
    parser.add_argument("--list", action="store_true", help="List check names and exit")
    names = list(checks([]))
    parser.add_argument("--only", nargs="+", choices=names)
    args = parser.parse_args(argv)
    if args.workers < 1:
        parser.error("--workers must be positive")
    if not math.isfinite(args.timeout) or args.timeout <= 0:
        parser.error("--timeout must be positive and finite")
    if args.list:
        print(*names, sep="\n")
        return 0

    start = perf_counter()
    files = tracked_files(args.timeout)
    selected = set(names)
    if args.ci:
        if args.only or args.changed:
            print("--ci requires all groups; ignoring selection filters")
    else:
        if args.only:
            selected.intersection_update(args.only)
        if args.changed:
            paths = git_paths("diff", "--name-only", "--no-renames", "--end-of-options",
                              args.changed, "--", timeout=args.timeout)
            selected.intersection_update(relevant_checks(paths, names))
            if not selected:
                print(f"No relevant checks for {len(paths)} tracked changes since {args.changed}")
                return 0
    base = args.base or args.changed or "HEAD"
    jobs = checks(files, args.workers, args.timeout, base, syntax_in_gate="js-syntax" in selected)
    jobs = {name: tasks for name, tasks in jobs.items() if name in selected}
    if "mod-engine-node-tests" in jobs:
        print(f"Running {len(MOD_FIXTURES)} mod-engine fixture files")

    # Start expensive batches first but report in registry order.
    failures = 0
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        pending = {name: [pool.submit(timed, task) for task in jobs[name]]
                   for name in sorted(jobs, key=lambda name: name not in ("python-unit-tests", "mod-engine-node-tests"))}
        for name in jobs:
            results = [future.result() for future in pending[name]]
            errors = [error for _, _, error, _ in results if error]
            skipped = Counter(reason for _, _, _, reasons in results for reason in reasons)
            if not results:
                errors.append("No tracked inputs")
            elapsed = (max(row[1] for row in results) - min(row[0] for row in results)
                       if results else 0)
            print(f"{'FAIL' if errors else 'PASS'}  {name:24} {elapsed:6.2f}s")
            for reason, count in skipped.items():
                print(f"      SKIP {count} x {reason}")
            if errors:
                failures += 1
                print(*errors, sep="\n")
    print(f"{len(jobs) - failures}/{len(jobs)} checks passed in {perf_counter() - start:.2f}s")
    return int(bool(failures))


if __name__ == "__main__":
    raise SystemExit(main())
