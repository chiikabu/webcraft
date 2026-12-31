#!/usr/bin/env python3
"""Snapshot Webcraft build outputs and compare ordered, uncompressed payloads."""

import argparse
import hashlib
import json
import mmap
from pathlib import Path
import struct
import sys
import zipfile
import zlib


sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from buildlib import paths

WEB = "target_teavm_263/build"
CLIENT_JAR = paths.CLIENT.as_posix()
ARCHIVES = (
    CLIENT_JAR,
    "game263/build/libs/game263-reconstructed-flipped.jar",
    f"{WEB}/patched-*/*.jar",
)
TREES = ("dfu-patch-source", "viaversion-patch-tool", "viaversion-assets", "compiler-*-source")
FINDER = "org/teavm/model/util/AsyncMethodFinder"
FINDER_SOURCE = f"{WEB}/compiler-async-source/{FINDER}.java"


def digest(stream):
    sha = hashlib.sha256()
    for block in iter(lambda: stream.read(1 << 20), b""):
        sha.update(block)
    return sha.hexdigest()


def class_literal(path):
    # CONSTANT_Utf8 encodes each UTF-16 unit separately, including surrogate
    # pairs in checkout names. Filesystem paths cannot contain NUL.
    units = struct.iter_unpack(">H", path.encode("utf-16-be"))
    encoded = "".join(chr(unit) for unit, in units).encode("utf-8", "surrogatepass")
    return b"\x01" + struct.pack(">H", len(encoded)) + encoded


def payload(stream, root, *, finder=False, compiled=False):
    if not finder:
        return {"sha256": digest(stream)}

    # Mirror only the two absolute literals injected by prepareAsyncFinderPatch.
    data = stream.read()
    result = {"sha256": hashlib.sha256(data).hexdigest()}
    for suffix in ("target_teavm_263/async-cut.txt", f"{WEB}/async-report.txt"):
        path = (root / suffix).as_posix()
        literal = class_literal(path) if compiled else f'"{path}"'.encode("utf-8")
        data = data.replace(literal, b"\0ROOT/" + suffix.encode() + b"\0")
    neutral = hashlib.sha256(data).hexdigest()
    if neutral != result["sha256"]:
        result["path_neutral_sha256"] = neutral
    return result


def without_timestamps(raw, jar):
    """Hash the exact ZIP bytes except the four DOS time/date bytes in each header."""
    # Local order can differ from central directory order. Walk central headers
    # by their encoded lengths so comments, extra fields and compressed data count.
    central = jar.start_dir
    offsets = []
    for info in jar.infolist():
        offsets.extend((info.header_offset + 10, central + 12))
        name, extra, comment = struct.unpack_from("<HHH", raw, central + 28)
        central += 46 + name + extra + comment
    sha = hashlib.sha256()
    start = 0
    for offset in sorted(offsets):
        sha.update(raw[start:offset])
        start = offset + 4
    sha.update(raw[start:])
    return sha.hexdigest()


def archive(path, root):
    entries = []
    with path.open("rb") as file, zipfile.ZipFile(file) as jar:
        with mmap.mmap(file.fileno(), 0, access=mmap.ACCESS_READ) as raw, memoryview(raw) as view:
            whole = hashlib.sha256(view).hexdigest()
            timeless = without_timestamps(view, jar)
        for info in jar.infolist():
            finder = path.parent.name == "patched-teavm-core" and info.filename == FINDER + ".class"
            # Opening by ZipInfo preserves duplicates even when their bytes differ.
            with jar.open(info) as entry:
                hashes = payload(entry, root, finder=finder, compiled=True)
            entries.append({
                "filename": info.orig_filename,
                "compress_type": info.compress_type,
                "compressed_size": info.compress_size,
                "crc": info.CRC,
                "timestamp": list(info.date_time),
                **hashes,
            })
    return {"sha256": whole, "without_timestamps_sha256": timeless, "entries": entries}


def snapshot(root):
    files = {}
    for pattern in ARCHIVES:
        for path in sorted(root.glob(pattern)):
            name = path.relative_to(root).as_posix()
            try:
                files[name] = archive(path, root)
            except (zipfile.BadZipFile, zlib.error, struct.error, EOFError) as error:
                raise ValueError(f"{name}: {error}") from error
    for tree in TREES:
        for path in sorted((root / WEB).glob(f"{tree}/**/*")):
            if path.is_file():
                name = path.relative_to(root).as_posix()
                with path.open("rb") as stream:
                    files[name] = payload(stream, root, finder=name == FINDER_SOURCE)
    return files


def path_only(before, after, allow):
    return (allow and "path_neutral_sha256" in after
            and after["path_neutral_sha256"] == before.get("path_neutral_sha256"))


def compare_archive(name, before, after, allow):
    old, new = before["entries"], after["entries"]
    if len(old) != len(new):
        print(f"FAIL {name}: entry count {len(old)} -> {len(new)}")
        return False

    changed = []
    timestamps = 0
    compression = paths = False
    for index, (a, b) in enumerate(zip(old, new)):
        if a["filename"] != b["filename"]:
            print(f"FAIL {name}: entry #{index} {a['filename']!r} -> {b['filename']!r}")
            return False
        if a["sha256"] != b["sha256"]:
            if path_only(a, b, allow):
                paths = True
            else:
                changed.append(f"#{index} {a['filename']}")
        elif a["compressed_size"] != b["compressed_size"]:
            compression = True
        if a["compress_type"] != b["compress_type"]:
            compression = True
        if a["timestamp"] != b["timestamp"]:
            timestamps += 1

    if changed:
        print(f"FAIL {name}: {len(changed)} changed payload(s): {', '.join(changed[:5])}")
        return False
    if before["sha256"] == after["sha256"]:
        print(f"MATCH {name}: SHA-256 identical ({len(new)} entries)")
    elif before["without_timestamps_sha256"] == after["without_timestamps_sha256"]:
        expected = name == CLIENT_JAR or Path(name).match("viaversion-common-*-patched.jar")
        label = "INFO" if expected else "WARN"
        print(f"{label} {name}: timestamp-only differences ({timestamps} entry timestamps)")
    else:
        reasons = []
        if paths:
            reasons.append("allowed AsyncMethodFinder.class path difference")
        if timestamps:
            reasons.append(f"{timestamps} changed timestamps")
        if compression:
            reasons.append("compression changed")
        if not paths and not compression:
            reasons.append("other ZIP metadata or compressed bytes changed")
        print(f"INFO {name}: whole-file SHA-256 differs ({', '.join(reasons)})")
    return True


def compare(baseline, current, allow):
    failures = 0
    for name in sorted(baseline.keys() | current.keys()):
        if name not in current:
            print(f"FAIL missing: {name}")
        elif name not in baseline:
            print(f"FAIL extra: {name}")
        elif "entries" in current[name]:
            if compare_archive(name, baseline[name], current[name], allow):
                continue
        elif baseline[name]["sha256"] == current[name]["sha256"]:
            continue
        elif path_only(baseline[name], current[name], allow):
            print(f"INFO {name}: allowed AsyncMethodFinder.java path difference")
            continue
        else:
            print(f"FAIL changed: {name}")
        failures += 1
    if failures:
        print(f"{failures} file(s) failed comparison")
        return 1
    print(f"Payloads equivalent across {len(current)} files")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd(), help="checkout root (default: cwd)")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", type=Path, metavar="OUT.json", help="record all present build outputs")
    mode.add_argument("--compare", type=Path, metavar="BASELINE.json", help="fail on any payload drift")
    parser.add_argument("--allow-path-diff", action="store_true",
                        help="allow only the two AsyncMethodFinder checkout paths to differ")
    args = parser.parse_args()
    if args.allow_path_diff and not args.compare:
        parser.error("--allow-path-diff requires --compare")
    try:
        root = args.root.resolve(strict=True)
        if not root.is_dir():
            parser.error(f"not a directory: {root}")
        current = snapshot(root)
        if args.write:
            if not current:
                parser.error(f"no build outputs found under {root}")
            with args.write.open("w", encoding="utf-8", newline="\n") as out:
                json.dump({"version": 1, "files": current}, out, indent=2)
                out.write("\n")
            jars = sum("entries" in item for item in current.values())
            print(f"Wrote {len(current)} files ({jars} JARs) to {args.write}")
            return 0
        baseline = json.loads(args.compare.read_text(encoding="utf-8"))
        if (not isinstance(baseline, dict) or baseline.get("version") != 1
                or not isinstance(baseline.get("files"), dict) or not baseline["files"]):
            parser.error("expected a nonempty version 1 build snapshot")
        return compare(baseline["files"], current, args.allow_path_diff)
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        print(f"build_snapshot: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
