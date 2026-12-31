#!/usr/bin/env python3
"""Strict AGENTS.md & Java/JS safety auditor for .minecraft-web-pr.

Checks:
1. Every @JSBody annotation in target_teavm_263/src/main/java/**/*.java for strict ES5
   compliance (var/function only; rejects const, let, =>, Object.assign, template literals,
   .innerHTML, </script, <!--, ]]>), plus syntax check via Node.
2. HTML/XML safety (</script, <!--, ]]>) and .innerHTML audit across all wasm-gc/*.js,
   scripts/minecraft_xz_loader.js, scripts/minecraft_blobstore.js, and scripts/make_offline.py.
3. webcraft-version.json schema v1, semver, top release alignment, and changelog anti-slop rules.
4. Wiring sync across index.html, stage_site.py, and make_offline.py.
5. Optional --compile flag to run :target_teavm_263:compileJava via Gradle.
"""

from __future__ import annotations

import argparse
import ast
from datetime import date
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
JAVA_ROOT = REPO / "target_teavm_263" / "src" / "main" / "java"
WASM_GC_DIR = REPO / "target_teavm_263" / "wasm-gc"
SCRIPTS_DIR = REPO / "scripts"

_HOME = Path.home()
_EXE = ".exe" if os.name == "nt" else ""
NODE_CANDIDATES = [
    *([Path(shutil.which("node"))] if shutil.which("node") else []),
    _HOME / "AppData" / "Local" / "nodejs" / f"node{_EXE}",
    Path("node"),
]

SLOP_WORDS = [
    "seamlessly",
    "robust",
    "comprehensive",
    "cutting-edge",
    "elevate",
    "leverage",
    "streamlined experience",
    "delve",
    "holistic",
    "under-the-hood enhancements",
    "various improvements and bug fixes",
]


def find_node() -> str | None:
    for cand in NODE_CANDIDATES:
        if cand.is_file():
            return str(cand)
    return shutil.which("node")


def unescape_java_string(raw: str) -> str:
    out = []
    i = 0
    n = len(raw)
    while i < n:
        ch = raw[i]
        if ch == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            if nxt == "n":
                out.append("\n")
                i += 2
            elif nxt == "r":
                out.append("\r")
                i += 2
            elif nxt == "t":
                out.append("\t")
                i += 2
            elif nxt == '"':
                out.append('"')
                i += 2
            elif nxt == "'":
                out.append("'")
                i += 2
            elif nxt == "\\":
                out.append("\\")
                i += 2
            elif nxt == "u" and i + 5 < n:
                hex_part = raw[i + 2 : i + 6]
                try:
                    out.append(chr(int(hex_part, 16)))
                    i += 6
                except ValueError:
                    out.append(ch)
                    i += 1
            else:
                out.append(nxt)
                i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def extract_jsbody_blocks(java_src: str) -> list[dict]:
    """Extract all @JSBody(params = {...}, script = ...) blocks from a Java source file."""
    blocks = []
    n = len(java_src)
    idx = 0
    while True:
        pos = java_src.find("@JSBody", idx)
        if pos < 0:
            break
        # Ignore if inside a comment on the same line
        line_start = java_src.rfind("\n", 0, pos) + 1
        line_prefix = java_src[line_start:pos]
        if "//" in line_prefix or line_prefix.lstrip().startswith("*"):
            idx = pos + 7
            continue
        lparen = java_src.find("(", pos + 7)
        if lparen < 0:
            break
        # Find matching ')' respecting strings and comments
        depth = 0
        i = lparen
        in_str = None
        in_line_comment = False
        in_block_comment = False
        while i < n:
            c = java_src[i]
            nxt = java_src[i + 1] if i + 1 < n else ""
            if in_line_comment:
                if c == "\n":
                    in_line_comment = False
                i += 1
                continue
            if in_block_comment:
                if c == "*" and nxt == "/":
                    in_block_comment = False
                    i += 2
                    continue
                i += 1
                continue
            if in_str:
                if c == "\\" and i + 1 < n:
                    i += 2
                    continue
                if c == in_str:
                    in_str = None
                i += 1
                continue
            if c == "/" and nxt == "/":
                in_line_comment = True
                i += 2
                continue
            if c == "/" and nxt == "*":
                in_block_comment = True
                i += 2
                continue
            if c in ('"', "'"):
                in_str = c
                i += 1
                continue
            if c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        ann_body = java_src[lparen + 1 : i]
        line_no = java_src.count("\n", 0, pos) + 1

        # Parse params and script expression
        params: list[str] = []
        m_params = re.search(r'\bparams\s*=\s*(\{[^}]*\}|"[^"]*")', ann_body, re.S)
        if m_params:
            params = re.findall(r'"([^"]+)"', m_params.group(1))

        # Find script = ...
        m_script = re.search(r"\bscript\s*=\s*", ann_body)
        if m_script:
            expr = ann_body[m_script.end() :]
            # Concatenate Java string literals in expr until top-level comma or end
            parts = []
            j = 0
            en = len(expr)
            dynamic = False
            while j < en:
                ch = expr[j]
                if ch.isspace() or ch == "+":
                    j += 1
                    continue
                if ch == "/" and j + 1 < en and expr[j + 1] == "/":
                    nl = expr.find("\n", j)
                    j = en if nl < 0 else nl + 1
                    continue
                if ch == "/" and j + 1 < en and expr[j + 1] == "*":
                    endc = expr.find("*/", j + 2)
                    j = en if endc < 0 else endc + 2
                    continue
                if ch == ",":
                    break
                if ch == '"':
                    # Check text block """
                    if expr[j : j + 3] == '"""':
                        endq = expr.find('"""', j + 3)
                        if endq < 0:
                            break
                        parts.append(expr[j + 3 : endq])
                        j = endq + 3
                    else:
                        j += 1
                        start = j
                        while j < en:
                            if expr[j] == "\\" and j + 1 < en:
                                j += 2
                                continue
                            if expr[j] == '"':
                                break
                            j += 1
                        parts.append(unescape_java_string(expr[start:j]))
                        j += 1
                else:
                    # Constant identifier concatenated with script
                    dynamic = True
                    m_id = re.match(r"[A-Za-z0-9_$.]+", expr[j:])
                    if m_id:
                        j += len(m_id.group(0))
                    else:
                        j += 1
            blocks.append(
                {
                    "line": line_no,
                    "params": params,
                    "script": "".join(parts),
                    "dynamic": dynamic,
                }
            )
        idx = i + 1
    return blocks


def strip_js_strings_and_comments(js: str) -> tuple[str, list[str]]:
    """Replace JS string literals and comments with spaces; also report template backticks."""
    out = []
    issues = []
    i = 0
    n = len(js)
    prev_sig = ""
    while i < n:
        c = js[i]
        nxt = js[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            nl = js.find("\n", i)
            end = n if nl < 0 else nl
            out.append(" " * (end - i))
            i = end
            continue
        if c == "/" and nxt == "*":
            endc = js.find("*/", i + 2)
            end = n if endc < 0 else endc + 2
            out.append(" " * (end - i))
            i = end
            continue
        if c in ('"', "'"):
            quote = c
            out.append(" ")
            i += 1
            while i < n:
                if js[i] == "\\" and i + 1 < n:
                    out.append("  ")
                    i += 2
                    continue
                if js[i] == quote:
                    out.append(" ")
                    i += 1
                    break
                out.append(" ")
                i += 1
            prev_sig = "STR"
            continue
        if c == "`":
            issues.append("ES6 template literal (`)")
            out.append(" ")
            i += 1
            continue
        # Basic regex literal heuristic to avoid mis-scanning '/' inside regex
        if c == "/" and prev_sig in ("", "(", "[", "{", ",", ";", "=", ":", "!", "?", "&", "|", "return"):
            out.append(" ")
            i += 1
            in_cc = False
            while i < n:
                if js[i] == "\\" and i + 1 < n:
                    out.append("  ")
                    i += 2
                    continue
                if js[i] == "[":
                    in_cc = True
                elif js[i] == "]":
                    in_cc = False
                elif js[i] == "/" and not in_cc:
                    out.append(" ")
                    i += 1
                    break
                elif js[i] == "\n":
                    break
                out.append(" ")
                i += 1
            prev_sig = "REG"
            continue
        out.append(c)
        if not c.isspace():
            prev_sig = c
        i += 1
    return "".join(out), issues


def check_es5_script(script: str) -> list[str]:
    issues = []
    # Raw forbidden substrings even inside comments/strings
    for bad in ("</script", "<!--", "]]>"):
        if bad in script.lower() if bad == "</script" else bad in script:
            issues.append(f"forbidden HTML/XML token {bad!r}")
    if ".innerHTML" in script:
        issues.append("forbidden .innerHTML")

    code, lex_issues = strip_js_strings_and_comments(script)
    issues.extend(lex_issues)

    # Check ES6+ tokens outside strings/comments
    if re.search(r"(?<![.$\w])const(?=\s|\{|\[)", code):
        issues.append("ES6 'const'")
    if re.search(r"(?<![.$\w])let(?=\s|\{|\[)", code):
        issues.append("ES6 'let'")
    if re.search(r"\?\.(?![0-9])", code):
        issues.append("optional chaining '?.'")
    if "=>" in code:
        issues.append("ES6 arrow function '=>'")
    if re.search(r"\bObject\s*\.\s*assign\b", code):
        issues.append("ES6 'Object.assign'")
    if re.search(r"(?<![.$\w])class\s+[A-Za-z_$]", code):
        issues.append("ES6 'class'")
    if re.search(r"\bfor\s*\([^;()]*\bof\b", code):
        issues.append("ES6 'for..of'")
    if "..." in code:
        issues.append("ES6 spread/rest '...'")
    return issues


def audit_java_jsbody(node_bin: str | None, scope_dirs: list[Path] | None = None) -> tuple[int, list[str]]:
    errors = []
    total_blocks = 0
    js_snippets_for_syntax = []

    search_roots = scope_dirs if scope_dirs is not None else [JAVA_ROOT]
    java_files = []
    for root in search_roots:
        if root.is_file():
            java_files.append(root)
        elif root.is_dir():
            java_files.extend(sorted(root.rglob("*.java")))

    jso_array_re = re.compile(r"\b(JSObject)\s*\[\s*\]")
    for jf in java_files:
        try:
            src = jf.read_text(encoding="utf-8")
        except Exception as e:
            errors.append(f"{jf.relative_to(REPO)}: read failed: {e}")
            continue
        rel = jf.relative_to(REPO).as_posix()
        # TeaVM WASM-GC rejects Java arrays of JSObject/JSO types (externref stored in Object[] fails array.set validation!)
        if "JSObject" in src or "org.teavm.jso" in src:
            stripped_java = re.sub(r"//[^\n]*", "", re.sub(r"/\*[\s\S]*?\*/", lambda m: "\n" * m.group(0).count("\n"), src))
            for m_arr in jso_array_re.finditer(stripped_java):
                ln = stripped_java[: m_arr.start()].count("\n") + 1
                errors.append(
                    f"{rel}:{ln} TeaVM WASM-GC hazard: Java array of JSO type '{m_arr.group(0)}' "
                    f"(use a tiny holder class with a {m_arr.group(1)} field instead!)"
                )
        if "@JSBody" not in src:
            continue
        for blk in extract_jsbody_blocks(src):
            total_blocks += 1
            issues = check_es5_script(blk["script"])
            if issues:
                errors.append(f"{rel}:{blk['line']} @JSBody ES5/safety violation: {', '.join(issues)}")
            if not blk["dynamic"]:
                params_str = ", ".join(blk["params"])
                js_snippets_for_syntax.append((rel, blk["line"], f"(function({params_str}) {{\n{blk['script']}\n}});"))

    if node_bin and js_snippets_for_syntax:
        # Batch-verify every snippet parses cleanly via Node vm.Script
        harness = [
            'const vm = require("vm");',
            "const items = " + json.dumps(js_snippets_for_syntax) + ";",
            "const bad = [];",
            "for (const [file, line, code] of items) {",
            "  try { new vm.Script(code, { filename: file + ':' + line }); }",
            "  catch (e) { bad.push(file + ':' + line + ' JS syntax error: ' + e.message); }",
            "}",
            "if (bad.length) { console.error(bad.join('\\n')); process.exit(1); }",
        ]
        with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
            tf.write("\n".join(harness))
            tf_path = tf.name
        try:
            proc = subprocess.run([node_bin, tf_path], capture_output=True, text=True, timeout=30)
            if proc.returncode != 0:
                for line in (proc.stderr or proc.stdout).strip().splitlines():
                    errors.append(line)
        finally:
            os.unlink(tf_path)

    return total_blocks, errors


def engine_destinations(loop: ast.For):
    """Yield output directories for copies of ENGINE_FILES, ignoring source reads."""
    if not isinstance(loop.target, ast.Name):
        return
    if not any(isinstance(n, ast.Name) and n.id == "ENGINE_FILES" for n in ast.walk(loop.iter)):
        return
    for call in ast.walk(loop):
        if not isinstance(call, ast.Call) or not isinstance(call.func, ast.Attribute):
            continue
        if call.func.attr in ("copy", "copyfile", "copy2") and len(call.args) >= 2:
            dst = call.args[1]
        elif call.func.attr == "write_bytes":
            dst = call.func.value
        else:
            continue
        if (isinstance(dst, ast.BinOp) and isinstance(dst.op, ast.Div)
                and isinstance(dst.right, ast.Name) and dst.right.id == loop.target.id):
            yield dst.left


def index_needles(tree: ast.Module) -> list[str]:
    """Read the offline packer's literal launcher contract, without importing it."""
    for fn in tree.body:
        if isinstance(fn, ast.FunctionDef) and fn.name == "_check_index_html":
            return [value for loop in ast.walk(fn) if isinstance(loop, ast.For)
                    and isinstance(loop.target, ast.Name) and loop.target.id == "needle"
                    for value in ast.literal_eval(loop.iter) if isinstance(value, str)]
    return []


def packer_script_paths(source: str | ast.Module, *, stage: bool | None = None) -> set[str]:
    """Resolve shipped filenames only, never comments, error messages or validation needles."""
    tree = ast.parse(source) if isinstance(source, str) else source
    paths = set()
    directories = {"SRC": "", "out": ""}
    engine_files = []
    for node in tree.body:
        if not isinstance(node, ast.Assign) or not isinstance(node.targets[0], ast.Name):
            continue
        name = node.targets[0].id
        if (name == "PAGE_FILES" and stage is not False) or (name == "PAGE_SCRIPTS" and stage is not True):
            paths.update(p for p in ast.literal_eval(node.value) if p.endswith(".js"))
        if name == "PACKED_SCRIPTS" and stage is not True:
            paths.update(p for _, p in ast.literal_eval(node.value) if p.endswith(".js"))

    def joined_path(expr: ast.expr) -> str | None:
        if isinstance(expr, ast.Name):
            return directories.get(expr.id)
        if isinstance(expr, ast.BinOp) and isinstance(expr.op, ast.Div):
            base, parts = expr.left, [expr.right]
        elif isinstance(expr, ast.Call) and ast.unparse(expr.func) == "os.path.join" and expr.args:
            base, *parts = expr.args
        else:
            return None
        prefix = joined_path(base)
        if prefix is None:
            return None
        if not all(isinstance(p, ast.Constant) and isinstance(p.value, str) for p in parts):
            return None
        return "/".join(filter(None, [prefix, *(p.value for p in parts)]))

    for node in ast.walk(tree):
        if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
            if name == "ENGINE_FILES" and isinstance(node.value, (ast.Tuple, ast.List)):
                engine_files = [p.value for p in node.value.elts if isinstance(p, ast.Constant)]
            directory = joined_path(node.value)
            if directory:
                directories[name] = directory
        elif (stage is not False and isinstance(node, ast.Call) and ast.unparse(node.func) == "sources.append"
              and node.args and isinstance(node.args[0], ast.Tuple) and len(node.args[0].elts) == 2):
            # stage_page adds the blobstore from scripts/ outside PAGE_FILES.
            destination = node.args[0].elts[1]
            if isinstance(destination, ast.Constant) and isinstance(destination.value, str):
                paths.add(destination.value)
        elif (stage is not True and isinstance(node, ast.Call)
              and ast.unparse(node.func) in ("read", "open") and node.args):
            # make_offline reads via wasm_dir = os.path.join(SRC, "wasm-gc").
            path = joined_path(node.args[0])
            if path and path.startswith("wasm-gc/"):
                paths.add(path)
        elif stage is not False and isinstance(node, ast.For):
            # stage_site copies ENGINE_FILES + ENGINE_DEBUG_FILES to engine / name.
            for dst in engine_destinations(node):
                directory = joined_path(dst)
                if directory:
                    paths.update(f"{directory}/{file}" for file in engine_files)
    return paths


def audit_js_and_packers(node_bin: str | None, wasm_scripts: list[Path] | None = None) -> tuple[int, list[str], list[str]]:
    errors = []
    warnings = []
    if wasm_scripts is None:
        wasm_scripts = sorted(WASM_GC_DIR.glob("*.js"))
    js_files = wasm_scripts + [
        SCRIPTS_DIR / "minecraft_xz_loader.js",
        SCRIPTS_DIR / "minecraft_blobstore.js",
    ]
    checked = 0
    for jf in js_files:
        if not jf.exists():
            continue
        checked += 1
        rel = jf.relative_to(REPO).as_posix()
        src = jf.read_text(encoding="utf-8")
        lower = src.lower()
        for bad, needle in (("</script", "</script"), ("<!--", "<!--"), ("]]>", "]]>")):
            hay = lower if bad == "</script" else src
            pos = hay.find(needle)
            if pos >= 0:
                line = src.count("\n", 0, pos) + 1
                errors.append(f"{rel}:{line} contains forbidden {bad!r}")
        for m in re.finditer(r"\.innerHTML\b", src):
            line = src.count("\n", 0, m.start()) + 1
            errors.append(f"{rel}:{line} contains forbidden '.innerHTML'")
        if node_bin:
            proc = subprocess.run([node_bin, "--check", str(jf)], capture_output=True, text=True, timeout=30)
            if proc.returncode != 0:
                errors.append(f"{rel}: node --check failed: {(proc.stderr or proc.stdout).strip()}")

    # Also check index.html / CSS / make_offline.py
    index_html = (WASM_GC_DIR / "index.html").read_text(encoding="utf-8")
    css_src = (WASM_GC_DIR / "minecraft-web.css").read_text(encoding="utf-8")
    for bad in ("<!--", "]]>"):
        if bad in css_src:
            errors.append(f"minecraft-web.css contains forbidden {bad!r}")
    if "</style" in css_src.lower():
        errors.append("minecraft-web.css contains forbidden '</style'")

    # Check index.html vs stage_site.py vs make_offline.py sync
    script_srcs = set(re.findall(r"""<script\b[^>]*\ssrc\s*=\s*["']([^"']+\.js)["']""", index_html, re.I))
    # Lazy-loaded scripts appear as literals in the launcher rather than script tags.
    script_srcs.update(re.findall(r"""["'](minecraft-web-[\w-]+\.js)["']""", index_html))
    for packer in ("make_offline.py", "stage_site.py"):
        try:
            tree = ast.parse((SCRIPTS_DIR / packer).read_text(encoding="utf-8"))
            paths = packer_script_paths(tree, stage=packer == "stage_site.py")
            if packer == "make_offline.py":
                for needle in index_needles(tree):
                    if needle not in index_html:
                        errors.append(f"{packer} _check_index_html() needle {needle!r} missing from index.html")
                    if needle.endswith(".js") and not any(p.endswith("/" + needle) for p in script_srcs):
                        script_srcs.add(needle)
        except (SyntaxError, ValueError, TypeError) as exc:
            errors.append(f"{packer}: {exc}")
            continue
        for src in sorted(script_srcs):
            if src not in paths:
                errors.append(f"index.html script {src!r} not referenced in {packer}")

    return checked, errors, warnings


def valid_date(value: object) -> bool:
    if not isinstance(value, str):
        return False
    try:
        return date.fromisoformat(value).isoformat() == value
    except ValueError:
        return False


def audit_webcraft_version() -> list[str]:
    vf = REPO / "webcraft-version.json"
    if not vf.exists():
        return ["webcraft-version.json missing"]
    try:
        data = json.loads(vf.read_text(encoding="utf-8"))
    except Exception as e:
        return [f"webcraft-version.json invalid JSON: {e}"]

    return validate_webcraft_version(data)


def release_key(version: object) -> tuple[int, ...] | None:
    if not isinstance(version, str):
        return None
    number = r"(0|[1-9][0-9]*)"
    match = re.fullmatch(rf"{number}\.{number}\.{number}(?:-(beta|rc)\.{number})?", version)
    if not match:
        return None
    major, minor, patch, stage, serial = match.groups()
    return int(major), int(minor), int(patch), ("beta", "rc", None).index(stage), int(serial or 0)


def validate_webcraft_version(data: object) -> list[str]:
    if not isinstance(data, dict):
        return ["webcraft-version.json must be an object"]
    errors = []
    if type(data.get("schemaVersion")) is not int or data["schemaVersion"] != 1:
        errors.append(f"webcraft-version.json schemaVersion must be 1, got {data.get('schemaVersion')!r}")
    for key in ("version", "minecraftVersion", "releaseDate", "feedUrl", "downloadUrl", "offlineHtmlUrl"):
        if not isinstance(data.get(key), str) or not data[key].strip():
            errors.append(f"webcraft-version.json {key} must be a non-empty string")
    if not valid_date(data.get("releaseDate")):
        errors.append("webcraft-version.json releaseDate must be a YYYY-MM-DD date")
    ver = data.get("version")
    if release_key(ver) is None:
        errors.append(f"webcraft-version.json invalid semver {ver!r}")
    releases = data.get("releases")
    if not isinstance(releases, list) or not releases:
        errors.append("webcraft-version.json releases must be a non-empty array")
    else:
        seen = set()
        previous = None
        for idx, rel in enumerate(releases):
            if not isinstance(rel, dict):
                errors.append(f"releases[{idx}] must be an object")
                continue
            version = rel.get("version")
            key = release_key(version)
            if key is None:
                errors.append(f"releases[{idx}].version invalid semver {version!r}")
            else:
                if key in seen:
                    errors.append(f"releases[{idx}] duplicate version {version}")
                elif previous is not None and key >= previous:
                    errors.append(f"releases[{idx}] versions must be strictly descending: {version}")
                seen.add(key)
                previous = key
            if idx == 0 and version != ver:
                errors.append(f"webcraft-version.json version ({ver}) != releases[0].version ({version})")
            if not valid_date(rel.get("date")):
                errors.append(f"releases[{idx}].date must be a YYYY-MM-DD date")
            changes = rel.get("changes")
            if not isinstance(changes, list) or not changes:
                errors.append(f"releases[{idx}].changes must be a non-empty array")
                continue
            for ci, ch in enumerate(changes):
                if not isinstance(ch, str) or not ch.strip():
                    errors.append(f"releases[{idx}].changes[{ci}] empty or non-string")
                    continue
                low = ch.lower()
                for slop in SLOP_WORDS:
                    if slop in low:
                        errors.append(f"releases[{idx}].changes[{ci}] contains AI-slop phrase {slop!r}")
                if "**" in ch or "`" in ch:
                    errors.append(f"releases[{idx}].changes[{ci}] contains markdown formatting")
    return errors


def run_gradle_compile() -> list[str]:
    if __package__:
        from .buildlib import paths
    else:
        from buildlib import paths
    env = dict(os.environ)
    jdk17 = Path(env.get("JDK17_HOME") or env.get("JAVA_HOME") or _HOME / "Tools" / "jdk-17")
    jdk25 = Path(env.get("JDK25_HOME") or _HOME / "Tools" / "jdk-25")
    if jdk17.is_dir():
        env["JAVA_HOME"] = str(jdk17)
    elif jdk25.is_dir():
        env["JAVA_HOME"] = str(jdk25)
    env["JAVA_TOOL_OPTIONS"] = "-Xss32m"
    wrapper = str(REPO / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    jdk_paths = [str(p) for p in (jdk17, jdk25) if p.is_dir()]
    cmd = [
        wrapper,
        "--no-daemon",
        "--console=plain",
        f"-Dmaven.repo.local={REPO / paths.MAVEN}",
        *([f"-Porg.gradle.java.installations.paths={','.join(jdk_paths)}"] if jdk_paths else []),
        f"-Pgame263.reconstructedJar={REPO / paths.CLIENT}",
        ":target_teavm_263:compileJava",
    ]
    proc = subprocess.run(cmd, cwd=str(REPO), env=env, capture_output=True, text=True, timeout=240)
    if proc.returncode != 0:
        tail = "\n".join((proc.stdout + "\n" + proc.stderr).splitlines()[-40:])
        return [f":target_teavm_263:compileJava FAILED (exit {proc.returncode}):\n{tail}"]
    return []


def main() -> int:
    ap = argparse.ArgumentParser(description="Audit @JSBody ES5, HTML/XML safety, version schema, and Java compile.")
    ap.add_argument("--compile", action="store_true", help="Also run :target_teavm_263:compileJava")
    ap.add_argument("--skip-js-syntax", action="store_true",
                    help="Skip separate JS file parsing when covered by dev_check (still parses @JSBody)")
    scan = ap.add_mutually_exclusive_group()
    scan.add_argument("--path", action="append", help="Restrict Java @JSBody scan to specific path(s)")
    scan.add_argument("--tracked", action="store_true", help="Only discover Java and JS files in the Git index")
    args = ap.parse_args()

    node_bin = find_node()
    scope = [Path(p) if Path(p).is_absolute() else (REPO / p) for p in args.path] if args.path else None
    wasm_scripts = None
    if args.tracked:
        raw = subprocess.check_output(["git", "ls-files", "-z", "--", "target_teavm_263"], cwd=REPO)
        tracked = [REPO / os.fsdecode(p) for p in raw.split(b"\0") if p]
        scope = [p for p in tracked if p.is_relative_to(JAVA_ROOT) and p.suffix == ".java"]
        wasm_scripts = [p for p in tracked if p.parent == WASM_GC_DIR and p.suffix == ".js"]

    all_errors = []
    jsbody_count, jsbody_errs = audit_java_jsbody(node_bin, scope)
    print(f"[audit] @JSBody blocks checked: {jsbody_count} (errors={len(jsbody_errs)})")
    all_errors.extend(jsbody_errs)

    js_count, js_errs, js_warns = audit_js_and_packers(None if args.skip_js_syntax else node_bin, wasm_scripts)
    print(f"[audit] JS/packer files checked: {js_count} (errors={len(js_errs)}, warnings={len(js_warns)})")
    for w in js_warns:
        print(f"  [WARN] {w}")
    all_errors.extend(js_errs)

    ver_errs = audit_webcraft_version()
    print(f"[audit] webcraft-version.json: errors={len(ver_errs)}")
    all_errors.extend(ver_errs)

    if args.compile:
        comp_errs = run_gradle_compile()
        print(f"[audit] Gradle :target_teavm_263:compileJava: errors={len(comp_errs)}")
        all_errors.extend(comp_errs)

    if all_errors:
        print("\n=== AUDIT FAILURES ===")
        for e in all_errors:
            print(f"  [FAIL] {e}")
        return 1

    print("JAVA_ES5_AUDIT_PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
