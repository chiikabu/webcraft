# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Optimize the linked engine with Binaryen's wasm-opt, if it is installed.

    python scripts/optimize_engine.py IN.wasm OUT.wasm [--wasm-opt PATH] [--size]
        [--open-world] [--no-traps-never-happen] [--keep-js-bodies] [--sort-elem | --no-sort-elem]

IN is the engine after split_huge_wasm.py; OUT may be the same file. wasm-opt is looked up as
--wasm-opt, then $BINARYEN/bin, then PATH, then emsdk's upstream/bin. Without it, or when its output
fails a check, OUT is IN unchanged and the build goes on.

By default (Option C / T4v2), closed-world -O3 passes run (--closed-world --traps-never-happen
-O3 -fimfs 15 --type-merging --remove-unused-module-elements --vacuum --dce
--merge-similar-functions --duplicate-function-elimination --coalesce-locals-learning
--reorder-locals --reorder-types --strip-producers --strip-target-features
--skip-pass=dae-optimizing -imcbs 50000), followed by lossless Canon v2 index canonicalization
(`wsc03.canonicalize_wasm`: top-16 hot-call ftypes + Binaryen ascending ftype + skeleton
function clustering + top-64/first-use global renumbering). `-fimfs 15` keeps 100% of `-O3`
speed passes (cfp-reftest, precompute-propagate, merge-locals, optimize-casts, local-cse) and
all <=15-node hot inlines while trimming 3.8 MB of cold inline bloat. TeaVM hands some function
references to JavaScript (teavmJso.createClass, defineMethod,
defineStaticMethod, defineFunction, teavmAsync.offer), and JavaScript calls them. Because
--closed-world assumes outside code never calls an unexported function reference, every function
passed to an import taking a funcref is temporarily exported (cw$<index>) for the wasm-opt run
and those temporary exports are stripped afterwards. If root detection is incomplete, or if
closed-world wasm-opt fails or produces a module V8 rejects, the script automatically falls back
to open-world passes (-O3 / -Os without --closed-world).

--size (T5) switches to -Os plus --remove-unused-module-elements (omitting Binaryen's
--reorder-functions/--reorder-globals, which hurt XZ/Brotli locality; Canon(F+G) replaces them
with lossless similarity/first-use clustering that beats old -Oz on both size and speed).

After wasm-opt, the unused TeaVM custom section `teavm.jsBodies.v1` (~332 KB raw, unused by the
browser runtime; `teavm.runtimeImports` is always preserved) is stripped unless --keep-js-bodies
is passed. Declarative `elem` segments (flags=3, order-independent) are sorted ascending by
function index by default (pass --no-sort-elem to disable), and Canon(F+G) runs by default
(pass --no-canon to disable), remapping OUT.funcmap accordingly.

OUT is checked as a browser would load it: no function over Chrome's size limit (7,000,000 bytes),
and V8 must compile it (`node`, with the js-string builtins the page uses).

The link's debug table (.teadbg) describes IN, not OUT. OUT.funcmap (wasm-opt --symbolmap) has one
line "<function index in OUT>:<name>" per function: a function of IN that survived is named by its
index among IN's defined functions, an import by fimport$<n>, a function wasm-opt made by anything
else. With it, profile frames of OUT can be named through IN's table.
"""
import argparse
import os
import shutil
import subprocess
import sys
import time

_SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _SCRIPTS_DIR)
sys.path.insert(0, os.path.join(_SCRIPTS_DIR, "..", "port263"))
from buildlib import tools
from buildlib.engine_cache import describe_output
from buildlib.io_utils import copy_file_atomic, write_stamp
from split_huge_wasm import uleb, sleb, encode_uleb, sections_of, oversized  # noqa: E402
from wsc03 import canonicalize_wasm, remap_funcmap  # noqa: E402

FEATURES = ["--enable-gc", "--enable-reference-types", "--enable-exception-handling",
            "--enable-bulk-memory", "--enable-bulk-memory-opt", "--enable-nontrapping-float-to-int",
            "--enable-sign-ext", "--enable-mutable-globals", "--enable-multivalue", "--enable-simd"]
COMMON_PASSES = ["--skip-pass=dae-optimizing", "-imcbs", "50000"]
# Lossless compression-friendly passes shared by default (-O3, T4) and --size (-Os, T5).
# Binaryen's --reorder-functions/--reorder-globals are intentionally omitted because they destroy
# locality (+38 KB XZ / +17 KB Br11); wsc03.canonicalize_wasm replaces them with Canon(F+G).
SIZE_PASSES = [
    "--vacuum",
    "--dce",
    "--merge-similar-functions",
    "--duplicate-function-elimination",
    "--coalesce-locals-learning",
    "--reorder-locals",
]
SIZE_STRIP_PASSES = [
    "--strip-producers",
    "--strip-target-features",
]
PREFIX = b"cw$"
STRIP_CUSTOM_SECTIONS = (b"teavm.jsBodies.v1", b"producers", b"target_features", b"name")
CHROME_FUNCTION_LIMIT = 7_000_000
V8_CHECK = ("const fs = require('fs'); WebAssembly.compile(fs.readFileSync(process.argv[1]), { builtins: ['js-string'] })"
            ".then(() => process.exit(0), (e) => { console.error(String(e).slice(0, 400)); process.exit(1); });")

# Instructions without immediates: unreachable nop else throw_ref end return catch_all drop select,
# the numeric operators, ref.is_null ref.eq ref.as_non_null.
BARE = {0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x19, 0x1A, 0x1B, 0xD1, 0xD3, 0xD4} | set(range(0x45, 0xC5))
ONE_INDEX = {0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
             0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0xD2, 0xD5, 0xD6}
GC_INDEXES = {0: 1, 1: 1, 2: 2, 3: 2, 4: 2, 5: 2, 6: 1, 7: 1, 8: 2, 9: 2, 10: 2, 11: 1, 12: 1, 13: 1, 14: 1,
              15: 0, 16: 1, 17: 2, 18: 2, 19: 2, 26: 0, 27: 0, 28: 0, 29: 0, 30: 0}
MISC_INDEXES = {0: 0, 1: 0, 2: 0, 3: 0, 4: 0, 5: 0, 6: 0, 7: 0, 8: 2, 9: 1, 10: 2, 11: 1, 12: 2, 13: 1, 14: 2,
                15: 1, 16: 1, 17: 1}
# What pushes exactly one value without consuming any: local.get global.get, the constants, ref.null ref.func.
PRODUCERS = {0x20, 0x23, 0x41, 0x42, 0x43, 0x44, 0xD0, 0xD2}


def find_wasm_opt(explicit):
    return tools.find_wasm_opt(explicit)


def name_at(data, i):
    n, i = uleb(data, i)
    return data[i:i + n], i + n


def skip_valtype(data, i):
    if data[i] in (0x63, 0x64):
        return sleb(data, i + 1)[1]
    return i + 1


def skip_limits(data, i):
    flags = data[i]
    i += 1
    _, i = uleb(data, i)
    if flags & 1:
        _, i = uleb(data, i)
    return i


def function_heap(data, i):
    """The heap type of the function-reference value type at i: a type index, -1 for any function,
    None if it is not a function reference."""
    b = data[i]
    if b in (0x70, 0x73):
        return -1
    if b in (0x63, 0x64):
        heap = sleb(data, i + 1)[0]
        if heap >= 0 or heap in (-16, -13):
            return max(heap, -1)
    return None


def function_types(data, start):
    """For every type: None, or (for a function type) its parameter count and the positions and
    heap types of its reference parameters that could be function references."""
    types = []
    groups, i = uleb(data, start)
    for _ in range(groups):
        count = 1
        if data[i] == 0x4E:
            count, i = uleb(data, i + 1)
        for _ in range(count):
            if data[i] in (0x50, 0x4F):
                n, i = uleb(data, i + 1)
                for _ in range(n):
                    _, i = uleb(data, i)
            kind = data[i]
            i += 1
            if kind == 0x60:
                refs = []
                params, i = uleb(data, i)
                for position in range(params):
                    heap = function_heap(data, i)
                    if heap is not None:
                        refs.append((position, heap))
                    i = skip_valtype(data, i)
                n, i = uleb(data, i)
                for _ in range(n):
                    i = skip_valtype(data, i)
                types.append((params, refs))
            else:
                fields = 1
                if kind == 0x5F:
                    fields, i = uleb(data, i)
                for _ in range(fields):
                    i = i + 1 if data[i] in (0x78, 0x77) else skip_valtype(data, i)
                    i += 1
                types.append(None)
    return types


def instructions(data, i, end):
    """(offset, opcode, first index immediate or None) of each instruction in data[i:end]."""
    while i < end:
        at = i
        op = data[i]
        i += 1
        value = None
        if op in BARE:
            pass
        elif op in ONE_INDEX:
            value, i = uleb(data, i)
        elif op in (0x02, 0x03, 0x04, 0x06):
            b = data[i]
            if b in (0x63, 0x64):
                i = skip_valtype(data, i)
            elif 0x40 <= b < 0x80:
                i += 1
            else:
                i = sleb(data, i)[1]
        elif op == 0x0E:
            n, i = uleb(data, i)
            for _ in range(n + 1):
                _, i = uleb(data, i)
        elif op in (0x11, 0x13):
            _, i = uleb(data, i)
            _, i = uleb(data, i)
        elif op == 0x1C:
            n, i = uleb(data, i)
            for _ in range(n):
                i = skip_valtype(data, i)
        elif op == 0x1F:
            # try_table: blocktype + vec(catch)
            b = data[i]
            if b in (0x63, 0x64):
                i = skip_valtype(data, i)
            elif 0x40 <= b < 0x80:
                i += 1
            else:
                i = sleb(data, i)[1]
            ncatch, i = uleb(data, i)
            for _ in range(ncatch):
                ckind = data[i]
                i += 1
                if ckind in (0x00, 0x01):
                    _, i = uleb(data, i)
                    _, i = uleb(data, i)
                elif ckind in (0x02, 0x03):
                    _, i = uleb(data, i)
                else:
                    raise ValueError("unknown try_table catch kind %#x at %d" % (ckind, at))
        elif 0x28 <= op <= 0x3E:
            flags, i = uleb(data, i)
            if flags & 0x40:
                _, i = uleb(data, i)
            _, i = uleb(data, i)
        elif op in (0x3F, 0x40):
            _, i = uleb(data, i)
        elif op in (0x41, 0x42, 0xD0):
            i = sleb(data, i)[1]
        elif op == 0x43:
            i += 4
        elif op == 0x44:
            i += 8
        elif op == 0xFB:
            sub, i = uleb(data, i)
            if sub in (20, 21, 22, 23):
                i = sleb(data, i)[1]
            elif sub in (24, 25):
                _, i = uleb(data, i + 1)
                i = sleb(data, i)[1]
                i = sleb(data, i)[1]
            elif sub in GC_INDEXES:
                for _ in range(GC_INDEXES[sub]):
                    _, i = uleb(data, i)
            else:
                raise ValueError("unknown instruction fb %d at %d" % (sub, at))
        elif op == 0xFC:
            sub, i = uleb(data, i)
            if sub not in MISC_INDEXES:
                raise ValueError("unknown instruction fc %d at %d" % (sub, at))
            for _ in range(MISC_INDEXES[sub]):
                _, i = uleb(data, i)
        elif op == 0xFD:
            sub, i = uleb(data, i)
            if sub <= 11 or sub in (92, 93):
                # v128 load/store/splat/zero memarg
                flags, i = uleb(data, i)
                if flags & 0x40:
                    _, i = uleb(data, i)
                _, i = uleb(data, i)
            elif 84 <= sub <= 91:
                # v128.load*_lane / v128.store*_lane: memarg + laneidx byte
                flags, i = uleb(data, i)
                if flags & 0x40:
                    _, i = uleb(data, i)
                _, i = uleb(data, i)
                i += 1
            elif sub in (12, 13):
                # v128.const / i8x16.shuffle: 16-byte immediate
                i += 16
            elif 21 <= sub <= 34:
                # extract_lane / replace_lane: 1-byte laneidx
                i += 1
        else:
            raise ValueError("unknown instruction %#x at %d" % (op, at))
        yield at, op, value


def body_code(data, start):
    """Where the instructions of the function body at start begin (after its locals)."""
    groups, i = uleb(data, start)
    for _ in range(groups):
        _, i = uleb(data, i)
        i = skip_valtype(data, i)
    return i


def js_callable(data):
    """Function indices JavaScript is handed and may call, and a list of reasons the answer is not
    known to be complete (empty when it is)."""
    secs = {}
    for sid, start, slen in sections_of(data):
        if sid != 0:
            secs[sid] = (start, start + slen)
    if 1 not in secs or 2 not in secs or 7 not in secs or 10 not in secs:
        return [], ["missing expected standard section"]
    types = function_types(data, secs[1][0])
    targets = {}
    picked, problems = set(), []
    i = secs[2][0]
    n, i = uleb(data, i)
    imported_funcs = 0
    imported_globals = 0
    for _ in range(n):
        _, i = name_at(data, i)
        name, i = name_at(data, i)
        kind = data[i]
        i += 1
        if kind == 0x00:
            ty, i = uleb(data, i)
            params, refs = types[ty]
            positions = [position for position, heap in refs if heap < 0 or types[heap] is not None]
            if positions:
                targets[imported_funcs] = (name.decode("utf-8", "replace"), params, positions)
            imported_funcs += 1
        elif kind == 0x01:
            problems.append("table import %s" % name.decode("utf-8", "replace"))
            i = skip_valtype(data, i)
            i = skip_limits(data, i)
        elif kind == 0x02:
            i = skip_limits(data, i)
        elif kind == 0x03:
            heap = function_heap(data, i)
            if heap is not None and (heap < 0 or types[heap] is not None):
                problems.append("global import %s holds a function reference" % name.decode("utf-8", "replace"))
            i = skip_valtype(data, i) + 1
            imported_globals += 1
        elif kind == 0x04:
            _, i = uleb(data, i)
        else:
            problems.append("unexpected import kind %#x" % kind)
            return [], problems
    # JavaScript could also reach a function through an exported table or function-typed global.
    exported_globals = set()
    n, i = uleb(data, secs[7][0])
    for _ in range(n):
        name, i = name_at(data, i)
        kind = data[i]
        index, i = uleb(data, i + 1)
        if kind == 1:
            problems.append("table export %s" % name.decode("utf-8", "replace"))
        elif kind == 3:
            exported_globals.add(index)
    if exported_globals and 6 in secs:
        n, i = uleb(data, secs[6][0])
        defined_exported = {idx - imported_globals for idx in exported_globals if idx >= imported_globals}
        if defined_exported:
            for index in range(min(n, max(defined_exported) + 1)):
                heap = function_heap(data, i)
                if index in defined_exported and heap is not None and (heap < 0 or types[heap] is not None):
                    problems.append("global export %d holds a function reference" % (index + imported_globals))
                i = skip_valtype(data, i) + 1
                for at, op, _value in instructions(data, i, secs[6][1]):
                    if op == 0x0B:
                        i = at + 1
                        break
    start, _end = secs[10]
    count, i = uleb(data, start)
    patterns = []
    for target in targets:
        enc = encode_uleb(target)
        patterns.append(b"\x10" + enc)
        patterns.append(b"\x12" + enc)
    for _ in range(count):
        size, i = uleb(data, i)
        body_end = i + size
        # Decode only the bodies that can contain such a call: its bytes must be there.
        if any(data.find(pattern, i, body_end) >= 0 for pattern in patterns):
            recent = []
            try:
                for at, op, value in instructions(data, body_code(data, i), body_end):
                    if op in (0x10, 0x12) and value in targets:
                        name, params, positions = targets[value]
                        # The arguments from the first function reference on must each be one instruction.
                        wanted = params - positions[0]
                        operands = recent[-wanted:] if wanted <= len(recent) else []
                        if len(operands) != wanted or any(o[1] not in PRODUCERS for o in operands):
                            problems.append("%s is called at %d with arguments this script cannot follow" % (name, at))
                        else:
                            for position in positions:
                                _, producer, operand = operands[position - positions[0]]
                                if producer == 0xD2:
                                    picked.add(operand)
                                elif producer != 0xD0:
                                    problems.append("%s is called at %d with a function reference that is not "
                                                    "taken there" % (name, at))
                    recent.append((at, op, value))
                    if len(recent) > 40:
                        del recent[:20]
            except ValueError as error:
                problems.append(str(error))
        i = body_end
    return sorted(picked), problems


def rewrite_exports(data, edit):
    out = bytearray(data[:8])
    for sid, start, slen in sections_of(data):
        payload = data[start:start + slen]
        if sid == 7:
            entries = []
            n, i = uleb(data, start)
            for _ in range(n):
                begin = i
                name, i = name_at(data, i)
                _, i = uleb(data, i + 1)
                entries.append((name, data[begin:i]))
            entries = edit(entries)
            payload = encode_uleb(len(entries)) + b"".join(raw for _, raw in entries)
        out.append(sid)
        out += encode_uleb(len(payload))
        out += payload
    return bytes(out)


def add_exports(data, functions):
    extra = []
    for f in functions:
        name = PREFIX + str(f).encode()
        raw = encode_uleb(len(name)) + name + b"\x00" + encode_uleb(f)
        extra.append((name, raw))
    return rewrite_exports(data, lambda entries: entries + extra)


def strip_exports(data):
    return rewrite_exports(data, lambda entries: [e for e in entries if not e[0].startswith(PREFIX)])


def strip_custom_sections(data, drop_names=STRIP_CUSTOM_SECTIONS):
    """Drop custom sections whose exact name is in drop_names; returns (new_bytes, dropped_list)."""
    out = bytearray(data[:8])
    dropped = []
    for sid, start, slen in sections_of(data):
        if sid == 0:
            cname, _ = name_at(data, start)
            if cname in drop_names:
                dropped.append((cname.decode("utf-8", "replace"), slen))
                continue
        out.append(sid)
        out += encode_uleb(slen)
        out += data[start:start + slen]
    return bytes(out), dropped


def sort_declarative_elem(data):
    """Sort declarative elem segments (flags=3, elemkind=0x00) ascending by funcidx.
    Leaves section 9 untouched if any segment uses another mode/elemkind."""
    out = bytearray(data[:8])
    sorted_segs = 0
    for sid, start, slen in sections_of(data):
        payload = data[start:start + slen]
        if sid == 9:
            i = start
            end = start + slen
            nseg, i = uleb(data, i)
            rebuilt = []
            ok = True
            for _ in range(nseg):
                flags, i = uleb(data, i)
                if flags != 3 or i >= end:
                    ok = False
                    break
                elemkind = data[i]
                i += 1
                if elemkind != 0x00:
                    ok = False
                    break
                cnt, i = uleb(data, i)
                idxs = []
                for _ in range(cnt):
                    v, i = uleb(data, i)
                    idxs.append(v)
                idxs = sorted(set(idxs))
                seg = bytearray()
                seg += encode_uleb(3)
                seg.append(0x00)
                seg += encode_uleb(len(idxs))
                for v in idxs:
                    seg += encode_uleb(v)
                rebuilt.append(bytes(seg))
            if ok and i == end:
                payload = encode_uleb(len(rebuilt)) + b"".join(rebuilt)
                sorted_segs = len(rebuilt)
        out.append(sid)
        out += encode_uleb(len(payload))
        out += payload
    return bytes(out), sorted_segs


def largest_function_bytes(data, secs):
    start, slen = secs[10]
    i = start
    end = start + slen
    count, i = uleb(data, i)
    largest = 0
    for _ in range(count):
        size, i = uleb(data, i)
        if size > largest:
            largest = size
        i += size
    if i != end:
        raise ValueError("code walk %d != %d" % (i, end))
    return count, largest


def build_passes(size_mode, closed_world, traps_never_happen):
    opt_level = "-Os" if size_mode else "-O3"
    passes = []
    if closed_world:
        passes.append("--closed-world")
    if traps_never_happen:
        passes.append("--traps-never-happen")
    passes.append(opt_level)
    if not size_mode:
        # Keep 100% of -O3 speed passes + all <=15-node hot inlines while trimming 3.8 MB cold inline bloat
        passes.extend(["-fimfs", "15"])
    if closed_world:
        passes.append("--type-merging")
    passes.append("--remove-unused-module-elements")
    passes.extend(SIZE_PASSES)
    if closed_world:
        passes.append("--reorder-types")
    passes.extend(SIZE_STRIP_PASSES)
    passes.extend(COMMON_PASSES)
    return passes


def verify_output(path, data, node):
    secs = {}
    for sid, start, slen in sections_of(data):
        if sid != 0:
            secs[sid] = (start, slen)
    if oversized(data, secs, CHROME_FUNCTION_LIMIT):
        return False, "wasm-opt produced a function over Chrome's size limit", (0, 0)
    count, largest = largest_function_bytes(data, secs)
    if node:
        check = subprocess.run([node, "-e", V8_CHECK, path], capture_output=True, text=True)
        if check.returncode != 0:
            return False, "V8 does not compile the optimized engine (%s)" % check.stderr.strip(), (count, largest)
    else:
        print("node not found: the optimized engine is not compile-checked", flush=True)
    return True, "", (count, largest)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("input")
    parser.add_argument("output")
    parser.add_argument("--wasm-opt")
    parser.add_argument("--result-json", help="write optimization outcome and output checksums")
    parser.add_argument("--size", action="store_true",
                        help="optimize for minimal size (-Os, T5) instead of full speed (-O3, T4)")
    parser.add_argument("--open-world", action="store_true",
                        help="skip closed-world root analysis and run open-world passes")
    parser.add_argument("--no-traps-never-happen", action="store_true",
                        help="omit --traps-never-happen from closed-world passes")
    parser.add_argument("--keep-js-bodies", action="store_true",
                        help="keep the unused teavm.jsBodies.v1 custom section")
    parser.add_argument("--sort-elem", action="store_true", default=None,
                        help="sort declarative elem segments (default on)")
    parser.add_argument("--no-sort-elem", dest="sort_elem", action="store_false",
                        help="do not sort declarative elem segments")
    parser.add_argument("--no-canon", action="store_true",
                        help="skip lossless Canon(F+G) function/global index canonicalization")
    args = parser.parse_args()
    sort_elem = True if args.sort_elem is None else args.sort_elem

    cw_input = args.output + ".cwin.part"
    optimized = args.output + ".opt.part"
    funcmap = args.output + ".funcmap.part"

    def cleanup_parts():
        for path in (cw_input, optimized, funcmap):
            if os.path.exists(path):
                os.remove(path)

    def record(optimized):
        if args.result_json:
            write_stamp(args.result_json, describe_output(args.output, optimized))

    def unchanged(reason):
        cleanup_parts()
        print(reason + ": engine left unoptimized", flush=True)
        if os.path.abspath(args.input) != os.path.abspath(args.output):
            copy_file_atomic(args.input, args.output)
        record(False)

    wasm_opt = find_wasm_opt(args.wasm_opt)
    if not wasm_opt:
        # Pure-Python lossless fallback: strip dead custom sections & optionally sort declarative elem.
        with open(args.input, "rb") as f:
            data = f.read()
        result = data
        notes = []
        if not args.keep_js_bodies:
            result, dropped = strip_custom_sections(result)
            if dropped:
                notes.append("stripped %s (%.1f KB)" % (
                    ",".join(n for n, _ in dropped), sum(sz for _, sz in dropped) / 1000.0))
        if sort_elem:
            before_sort = result
            result, nseg = sort_declarative_elem(before_sort)
            if nseg and result != before_sort:
                notes.append("sorted %d declarative elem" % nseg)
        if not args.no_canon:
            canon_res, _ = canonicalize_wasm(result, return_funcmap=True)
            if canon_res != result:
                result = canon_res
                notes.append("Canon(F+G)")
        if result != data:
            tmp_py = args.output + ".pyopt.part"
            try:
                with open(tmp_py, "wb") as f:
                    f.write(result)
                ok, reason, (nfuncs, largest) = verify_output(tmp_py, result, shutil.which("node"))
                if ok:
                    os.replace(tmp_py, args.output)
                    record(False)
                    print("pure-python wasm cleanup (%s): %.2f MB -> %.2f MB (%d funcs)" % (
                        ", ".join(notes), len(data) / 1e6, len(result) / 1e6, nfuncs), flush=True)
                    return
                print("pure-python wasm cleanup rejected (%s): falling back" % reason, flush=True)
            finally:
                if os.path.exists(tmp_py):
                    os.remove(tmp_py)
        return unchanged("wasm-opt not found (install Binaryen or pass --wasm-opt)")

    with open(args.input, "rb") as f:
        data = f.read()
    before = len(data)
    node = shutil.which("node")
    began = time.time()

    attempts = []
    if not args.open_world:
        roots, problems = js_callable(data)
        if problems:
            print("closed-world root detection incomplete (%s): falling back to open-world" % problems[0], flush=True)
        else:
            attempts.append(("closed-world", roots,
                             build_passes(args.size, closed_world=True,
                                          traps_never_happen=not args.no_traps_never_happen)))
    attempts.append(("open-world", None,
                     build_passes(args.size, closed_world=False, traps_never_happen=False)))

    last_reason = "no optimization passes ran"
    for idx, (mode_label, roots, passes) in enumerate(attempts):
        cleanup_parts()
        opt_in = args.input
        if roots is not None:
            with open(cw_input, "wb") as f:
                f.write(add_exports(data, roots))
            opt_in = cw_input
            print("+ wasm-opt %s [%s, %d JS-callable roots] (%s)"
                  % (" ".join(passes), mode_label, len(roots), wasm_opt), flush=True)
        else:
            print("+ wasm-opt %s [%s] (%s)" % (" ".join(passes), mode_label, wasm_opt), flush=True)

        try:
            code = subprocess.run([wasm_opt, opt_in, *FEATURES, *passes,
                                   "--symbolmap=" + funcmap, "-o", optimized]).returncode
        finally:
            if os.path.exists(cw_input):
                os.remove(cw_input)

        if code != 0:
            last_reason = "%s wasm-opt failed (exit %d)" % (mode_label, code)
            if idx + 1 < len(attempts):
                print(last_reason + ": falling back to %s" % attempts[idx + 1][0], flush=True)
            continue

        with open(optimized, "rb") as f:
            result = f.read()

        if roots is not None:
            result = strip_exports(result)
        dropped_note = ""
        if not args.keep_js_bodies:
            result, dropped = strip_custom_sections(result)
            if dropped:
                dropped_bytes = sum(sz for _, sz in dropped)
                dropped_note = ", stripped %s (%.1f KB)" % (
                    ",".join(n for n, _ in dropped), dropped_bytes / 1000.0)
        sorted_note = ""
        if sort_elem:
            result, nseg = sort_declarative_elem(result)
            if nseg:
                sorted_note = ", sorted %d declarative elem" % nseg
        canon_note = ""
        fmap = None
        if not args.no_canon:
            canon_res, cand_fmap = canonicalize_wasm(result, return_funcmap=True)
            with open(optimized, "wb") as f:
                f.write(canon_res)
            ok_c, reason_c, (nfuncs_c, largest_c) = verify_output(optimized, canon_res, node)
            if ok_c:
                result = canon_res
                fmap = cand_fmap
                canon_note = ", Canon(F+G)"
                ok, reason, (nfuncs, largest) = ok_c, reason_c, (nfuncs_c, largest_c)
            else:
                print("Canon(F+G) rejected (%s): keeping pre-canon output" % reason_c, flush=True)
                with open(optimized, "wb") as f:
                    f.write(result)
                ok, reason, (nfuncs, largest) = verify_output(optimized, result, node)
        else:
            with open(optimized, "wb") as f:
                f.write(result)
            ok, reason, (nfuncs, largest) = verify_output(optimized, result, node)

        if not ok:
            last_reason = "%s: %s" % (mode_label, reason)
            if idx + 1 < len(attempts):
                print(last_reason + ": falling back to %s" % attempts[idx + 1][0], flush=True)
            continue

        if fmap is not None and os.path.exists(funcmap):
            with open(funcmap, "r", encoding="utf-8") as f:
                fm_txt = f.read()
            with open(funcmap, "w", encoding="utf-8", newline="\n") as f:
                f.write(remap_funcmap(fm_txt, fmap))

        os.replace(optimized, args.output)
        os.replace(funcmap, args.output + ".funcmap")
        record(True)
        print("optimized engine (%s%s%s%s): %.2f MB -> %.2f MB (%d funcs, largest %.1f KB) in %.0f s" % (
            mode_label, dropped_note, sorted_note, canon_note,
            before / 1e6, len(result) / 1e6, nfuncs, largest / 1000.0, time.time() - began), flush=True)
        return

    return unchanged(last_reason)


if __name__ == "__main__":
    main()
