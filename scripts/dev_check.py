#!/usr/bin/env python3
"""Run fast, offline repository checks with Python 3.12 and Node 24."""

from __future__ import annotations

import argparse
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from functools import partial
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from time import perf_counter
import traceback

ROOT = Path(__file__).resolve().parents[1]
MOD = "scripts/mod_engine"
DEFAULT_WORKERS = min(4, os.cpu_count() or 2)
Task = Callable[[], None]

# Opt in only reviewed fixtures. run_packs binds an HTTP server and writes build/.
# game_input extracts an incomplete IIFE starting at a nested setTimeout in
# minecraft-web-shell.js, so its vm.Script fails before any tests can run.
MOD_FIXTURES = """
access_widener animals area_tools armor atomic_fields attachments campaign canopy
check_table class_pack compare_terrain compatibility compiled_calls compressed_stack
computer crafting crops decay display engine_arrays engine_download engine_enum
engine_init engine_time entrypoints exhibit face_storage factories feature_checks
field_slots food frame_capture gallery game_data generated_blocks gson_output habitat
handling harvest initializer_readers inspect_actions inspector_pipe key_options
key_trials ladder lambda_fast landscape live_log loader_evidence market market_evidence
menus migrations mixin_arguments mixin_capture movement orbs pairs pasture
pipeline_capture portable portal prewarm profile_cost recording recovery registry_check
registry_sync routes runtime_events runtime_proof scenario screen_probe server_start
settings_trial shader_pacing shaping shared_save signals slabs smithing spawn_control
starter station_activity station_evidence station_heat station_hotbar station_service
stations statue stonecutting storage storage_evidence superflat surface_frame
template_evidence terminal throwable_trace translation_scan translator_data
translator_text travel uses vein virtual_paths workbench worker_boot worker_entry
worker_threads workshop world_evidence
""".split()


def tracked_files() -> list[str]:
    raw = subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT)
    return [os.fsdecode(path) for path in raw.split(b"\0") if path]


def compile_python(files: list[str]) -> None:
    for path in files:
        if path.endswith(".py"):
            compile((ROOT / path).read_bytes(), path, "exec")


def run(*args: str, cwd: Path = ROOT, pythonpath: str | None = None) -> None:
    env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1", NO_COLOR="1")
    if pythonpath:
        env["PYTHONPATH"] = pythonpath
    result = subprocess.run(args, cwd=cwd, env=env, capture_output=True,
                            encoding="utf-8", errors="replace")
    if result.returncode:
        raise RuntimeError(f"{' '.join(args)} (exit {result.returncode})\n"
                           f"{result.stdout.rstrip()}\n{result.stderr.rstrip()}".rstrip())


def python_tests(files: list[str]) -> list[str]:
    # Pass explicit names to unittest so discovery never imports an untracked test.
    tests = []
    for path in files:
        directory, _, name = path.rpartition("/")
        if directory == "scripts" and name.startswith("test_") and name.endswith(".py"):
            tests.append(path)
        elif directory == f"{MOD}/probe" and name.endswith("_test.py"):
            tests.append(path)
    return tests + ["scripts.mod_engine.test_prepare", "scripts.mod_engine.test_offline"]


def mod_tests(ci: bool) -> list[str]:
    names = MOD_FIXTURES.copy()
    # campaign uses symlinks and compares path.join results to POSIX manifest keys.
    if os.name == "nt":
        names.remove("campaign")
        print("campaign.test.mjs SKIP (requires POSIX paths and symlinks)")
    # Both fixtures call python3 by name. It is mandatory on the Ubuntu CI runner.
    if (os.name == "nt" or not ci) and not shutil.which("python3"):
        for name in ("class_pack", "translation_scan"):
            names.remove(name)
            print(f"{name}.test.mjs SKIP (no python3)")
    return [f"{MOD}/{name}.test.mjs" for name in names]


def run_mod_batch(paths: list[str], files: list[str]) -> None:
    missing = sorted(set(paths).difference(files))
    if missing:
        raise RuntimeError(f"Missing tracked mod-engine fixtures: {', '.join(missing)}")
    # campaign creates build/ relative to cwd. class_pack invokes python3 -I,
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
        run("node", "--test", "--test-concurrency=1", *tests, cwd=scratch)


def checks(files: list[str]) -> dict[str, list[Task]]:
    python = partial(run, sys.executable)
    # Match unittest discovery's sibling imports without walking either directory.
    pythonpath = os.pathsep.join(("scripts", f"{MOD}/probe"))
    return {
        "py-compile": [partial(compile_python, files)],
        "js-syntax": [partial(run, "node", "--check", path)
                      for path in files if path.endswith((".js", ".mjs"))],
        "patches-composition": [partial(python, "scripts/verify_patches_composition.py")],
        "java-es5-audit": [partial(python, "scripts/java_es5_audit.py", "--tracked")],
        "webgpu-selfcheck": [partial(python, "scripts/webgpu_selfcheck.py")],
        "translator-wiring": [partial(python, "scripts/jvm_translator_selfcheck.py", "--wiring-only")],
        "relay-privacy": [partial(python, "scripts/test_relay_privacy.py")],
        "python-unit-tests": [partial(python, "-m", "unittest", *python_tests(files), pythonpath=pythonpath)],
        "node-selfchecks": [
            partial(run, "node", "scripts/auth_redteam_selfcheck.mjs", "--strict", "--pass2"),
            partial(run, "node", "scripts/modrinth_selfcheck.mjs", "--strict", "--offline"),
            partial(run, "node", "scripts/modrinth_deps_selfcheck.mjs"),
            partial(run, "node", "--test", "scripts/jdk_parity/results.test.mjs"),
        ],
        "mod-engine-node-tests": [],
    }


def timed(task: Task) -> tuple[float, float, str]:
    start = perf_counter()
    try:
        task()
        error = ""
    except (OSError, RuntimeError) as exc:
        error = str(exc) or type(exc).__name__
    except Exception:
        error = traceback.format_exc()
    return start, perf_counter(), error


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ci", action="store_true", help="Require python3 for Linux fixture tests")
    parser.add_argument("--workers", type=int, default=DEFAULT_WORKERS)
    parser.add_argument("--list", action="store_true", help="List check names and exit")
    names = list(checks([]))
    parser.add_argument("--only", nargs="+", choices=names)
    args = parser.parse_args(argv)
    if args.workers < 1:
        parser.error("--workers must be positive")
    if args.list:
        print(*names, sep="\n")
        return 0

    start = perf_counter()
    files = tracked_files()
    jobs = {name: tasks for name, tasks in checks(files).items()
            if not args.only or name in args.only}
    if "mod-engine-node-tests" in jobs:
        paths = mod_tests(args.ci)
        print(f"Running {len(paths)} mod-engine fixture files")
        jobs["mod-engine-node-tests"] = [partial(run_mod_batch, paths[i::args.workers], files)
                                        for i in range(min(args.workers, len(paths)))]

    # Share one worker budget across checks. Queue the small groups before
    # the hundreds of independent syntax checks, then report in registry order.
    failures = 0
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        pending = {name: [pool.submit(timed, task) for task in jobs[name]]
                   for name in sorted(jobs, key=lambda name: len(jobs[name]))}
        for name in jobs:
            results = [future.result() for future in pending[name]]
            errors = [error for _, _, error in results if error]
            if not results:
                errors.append("No tracked inputs")
            elapsed = (max(end for _, end, _ in results) - min(begin for begin, _, _ in results)
                       if results else 0)
            print(f"{'FAIL' if errors else 'PASS'}  {name:24} {elapsed:6.2f}s")
            if errors:
                failures += 1
                print(*errors, sep="\n")
    print(f"{len(jobs) - failures}/{len(jobs)} checks passed in {perf_counter() - start:.2f}s")
    return int(bool(failures))


if __name__ == "__main__":
    raise SystemExit(main())
