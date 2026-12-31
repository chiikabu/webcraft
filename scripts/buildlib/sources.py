"""Reconstruct verified Java sources, caching Vineflower groups separately from edits."""

import json
import shutil
import subprocess
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from . import tools
from .io_utils import (atomic_path, bytes_sha256, file_sha256, json_bytes, read_stamp,
                       read_text, text_sha256, write_bytes_atomic, write_stamp, write_text_atomic)


def _groups(classes):
    # Vineflower's imports and nested names depend on every family in the subset.
    shared = sorted(name for name, entry in classes.items() if not entry.get("isolated"))
    if shared:
        yield "shared", shared
    for name in sorted(classes):
        if classes[name].get("isolated"):
            yield text_sha256(name), [name]


def _read_group(directory, families, classes):
    texts = {}
    for name in families:
        text = read_text(directory / (name + ".java"))
        if text_sha256(text) != classes[name]["raw"]:
            raise ValueError("decompiled %s differs from the text the patches were made against" % name)
        texts[name] = text
    return texts


def _run_groups(jar, jobs, classes, command, build, workers, run):
    """Only scan the client archive on misses. ZipFile supports concurrent reads."""
    with tempfile.TemporaryDirectory(dir=build) as tmp, zipfile.ZipFile(jar) as client:
        members = {name: [] for _, families, _ in jobs for name in families}
        for path in sorted(client.namelist()):
            if path.endswith(".class"):
                name = path[:-6].split("$", 1)[0]
                if name in members:
                    members[name].append(path)

        def invoke(index):
            _, families, _ = jobs[index]
            folder = Path(tmp) / str(index)
            subset, out = folder / "subset.jar", folder / "out"
            out.mkdir(parents=True)
            with zipfile.ZipFile(subset, "w", zipfile.ZIP_STORED) as target:
                for name in families:
                    for path in members[name]:
                        target.writestr(zipfile.ZipInfo(path), client.read(path))
            with (folder / "log").open("wb") as log:
                run([*command, str(subset), str(out)], stdout=log, stderr=subprocess.STDOUT)
            return _read_group(out, families, classes)

        results = {}
        try:
            start = 0
            if jobs[0][0] == "shared":
                results.update(invoke(0))
                start = 1
            # Each JVM has a 4 GiB heap. Never overlap the shared run with isolated jobs.
            with ThreadPoolExecutor(max_workers=workers) as pool:
                for texts in pool.map(invoke, range(start, len(jobs))):
                    results.update(texts)
        finally:
            # Keep diagnostics on failure, independent of completion order.
            with atomic_path(build / "decompile.log") as part, part.open("wb") as merged:
                for index in range(len(jobs)):
                    log = Path(tmp) / str(index) / "log"
                    if log.is_file():
                        with log.open("rb") as src:
                            shutil.copyfileobj(src, merged)
        return results


def reconstruct_raw(manifest, jar, libraries, java, vineflower, raw_dir, run, *, workers=2, force=False):
    """The caller must verify the client against manifest['minecraft'] first."""
    raw_dir = Path(raw_dir)
    classes = manifest["classes"]
    command = [java, "-Xmx4g", "-jar", vineflower, "-e=" + str(jar),
               *("-e=" + str(lib) for lib in libraries)]
    runtime = tools.tool_fingerprint(java, "-version")
    libs = tools.library_fingerprints(libraries)
    binary = file_sha256(vineflower)
    # Absolute checkout paths and tool mtimes are not Vineflower options. Keep
    # classpath order and *content*, including the client and the actual tool.
    common = bytes_sha256(json_bytes({
        "client": file_sha256(jar), "decompiler": manifest["decompiler"], "binary": binary,
        "java": {k: v for k, v in runtime.items() if k != "mtime"} if isinstance(runtime, dict) else runtime,
        "libraries": [digest for _, digest in libs], "options": command[1:3],
        "subset": "sorted-families-and-nested-classes-v1",
    }))
    # Migrate intact caches from the previous release without re-decompiling.
    legacy = bytes_sha256(json_bytes({
        "client": manifest["minecraft"]["sha1"], "decompiler": manifest["decompiler"],
        "binary": binary, "java": runtime, "libraries": libs, "command": list(map(str, command)),
    }))
    raw = {}
    jobs = []
    for group, families in _groups(classes):
        stamp = {"tools": common, "isolated": group != "shared",
                 "families": {name: classes[name]["raw"] for name in families}}
        path = raw_dir / ".stamps" / (group + ".json")
        previous = read_stamp(path)
        if not force and previous in (stamp, dict(stamp, tools=legacy)):
            try:
                raw.update(_read_group(raw_dir, families, classes))
            except (OSError, ValueError):
                reason = "missing or damaged raw output"
            else:
                if previous != stamp:
                    write_stamp(path, stamp)
                continue
        elif force:
            reason = "forced"
        elif not previous:
            reason = "missing or invalid stamp"
        elif previous.get("tools") != common:
            reason = "client, classpath or toolchain changed"
        else:
            reason = "family membership or expected raw hashes changed"
        print("Vineflower %s: %s" % (group if group == "shared" else families[0], reason))
        jobs.append((group, families, stamp))

    if jobs:
        raw_dir.mkdir(parents=True, exist_ok=True)
        raw.update(_run_groups(jar, jobs, classes, command, raw_dir.parent, workers, run))
        # Publish only after *all* invocations and normalized checksums succeeded.
        for group, families, stamp in jobs:
            for name in families:
                write_text_atomic(raw_dir / (name + ".java"), raw[name])
            write_stamp(raw_dir / ".stamps" / (group + ".json"), stamp)
    return raw


def apply_patches(manifest, raw, root, patches, stamp_path, *, force=False, managed_roots=None,
                  legacy_stamp=None):
    import source_edits

    root, patches = Path(root), Path(patches)
    old = read_stamp(stamp_path)
    previous = old.get("outputs")
    # The first versioned build shares Java output directories with 26.3. Use its
    # records for ownership checks, but never reuse its patcher or overwrite its stamp.
    if not old and legacy_stamp and Path(legacy_stamp) != Path(stamp_path):
        previous = read_stamp(legacy_stamp).get("outputs")
    if not isinstance(previous, dict):
        previous = {}
    # The whole manifest identifies the build. Individual records let us reuse
    # unrelated outputs when just one manifest entry or edit file changes.
    stamp = {"manifest": file_sha256(patches / "manifest.json"),
             "patcher": file_sha256(source_edits.__file__), "outputs": {}}
    replay_all = force or old.get("patcher") != stamp["patcher"]
    pending = []
    for family, entry in sorted(manifest["classes"].items()):
        for output in entry["outputs"]:
            name = output["path"]
            path = root / name
            edits = (patches / output["edits"]).read_bytes()
            record = dict(output, family=family, raw=entry["raw"], edit_sha256=bytes_sha256(edits))
            stamp["outputs"][name] = record
            prior = previous.get(name)
            actual = file_sha256(path) if path.is_file() else None
            matches = actual == output["sha256"]
            if not replay_all and matches and prior == record:
                continue
            # Hash the exact bytes that will be published, including any literal
            # line endings inserted by the edit file.
            result = source_edits.apply_edits(raw[family], json.loads(edits)).encode("utf-8")
            if bytes_sha256(result) != output["sha256"]:
                raise ValueError("patch for %s did not produce the expected source" % name)
            if not matches:
                modified = actual and (not isinstance(prior, dict) or actual != prior.get("sha256"))
                pending.append((path, result, modified))

    for path, result, modified in pending:
        if modified:
            print("replacing locally modified generated file: %s" % path.relative_to(root))
        write_bytes_atomic(path, result)
    # A stale stamp must never authorize deleting arbitrary paths or local edits.
    retired = previous.keys() - stamp["outputs"].keys()
    if retired:
        # Keep cleanup scoped to the active generated-source topology.  The
        # caller supplies relative roots such as ``port264/java`` and
        # ``target_teavm_264/src/main/java``.  Falling back to the historical
        # 26.3 roots preserves the standalone helper's previous behavior.
        if managed_roots is None:
            managed_roots = ("port263/java", "target_teavm_263/src/main/java")
        prefixes = tuple(path.replace("\\", "/").rstrip("/") + "/"
                         for path in managed_roots)
        active = {root / name for name in stamp["outputs"]}
        for name in sorted(retired):
            record = previous[name]
            path = root / name
            if (not isinstance(record, dict) or record.get("path") != name
                    or not name.replace("\\", "/").startswith(prefixes)
                    or path.suffix != ".java" or ".." in Path(name).parts or path in active
                    or path.is_symlink() or not path.is_file() or path.resolve() != root.resolve() / name):
                continue
            if file_sha256(path) == record.get("sha256"):
                path.unlink()
            else:
                print("keeping locally modified retired source: %s" % name)
    if force or old != stamp or pending:
        write_stamp(stamp_path, stamp)
        print("patched %d sources from %d decompiled classes" % (len(pending), len(raw)))
    else:
        print("sources up to date (%d outputs verified)" % len(stamp["outputs"]))
