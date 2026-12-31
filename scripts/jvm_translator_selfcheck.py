#!/usr/bin/env python3
"""End-to-end verification suite for the client-side JVM -> JS mod translator & Fabric/MC bridge.

Checks performed:
  1. File presence, optional sync with target_teavm_263/javascript-wasm-gc/ when staged,
     inline HTML/XML safety (no </script, <!--, or ]]>), and full JS lexical/delimiter
     balance plus minecraft-web.css and WebMods.java @JSBody ES5 checks.
  2. Packaging & staging integration across index.html, scripts/make_offline.py,
     and scripts/stage_site.py — including a live in-memory dry-run of
     make_offline.render() across html, xhtml, xml, and svg plus expat XML check.
  3. Pure-Python Java 21 (classfile major 65) bytecode assembler generating a
     spec-compliant DEFLATE-compressed synthetic Fabric .jar in memory with:
       - fabric.mod.json (ClientModInitializer entrypoint + mixin config)
       - selfcheck.mixins.json
       - Real binary .class files exercising loops, BigInt 64-bit longs, try/catch,
         invokedynamic StringConcatFactory, invokedynamic LambdaMetafactory,
         Gson (JsonParser + POJO toJson/fromJson), Minecraft.getInstance(),
         LocalPlayer, KeyBindingHelper, ClientTickEvents, HudRenderCallback, and
         @Mixin / @ModifyReturnValue / @Inject RuntimeVisibleAnnotations.
     Plus an independent JVMS binary parser verifying every emitted .class file.
  4. Live JavaScript execution via any native Linux JS engine (qjs, node, bun, deno,
     d8, gjs, jsc — strictly avoiding Windows /mnt/*.exe interop), executing
     minecraft-web-jvm-translator.js + minecraft-web-jvm-bridge.js directly against the
     compiled binary Fabric .jar to prove live end-to-end JVM -> JS execution!
"""

import argparse
import base64
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import xml.parsers.expat
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
WASM_GC_DIR = REPO / "target_teavm_263" / "wasm-gc"
JS_WASM_GC_DIR = REPO / "target_teavm_263" / "javascript-wasm-gc"
MODS_JAVA_DIR = REPO / "target_teavm_263" / "src" / "main" / "java" / "net" / "minecraft" / "client" / "web" / "mods"
SCRIPTS_DIR = REPO / "scripts"

TRANSLATOR_FILE = "minecraft-web-jvm-translator.js"
BRIDGE_FILE = "minecraft-web-jvm-bridge.js"
SHELL_FILE = "minecraft-web-shell.js"
CSS_FILE = "minecraft-web.css"

# Keywords after which `/` introduces a regex literal rather than division.
REGEX_PRECEDING_KEYWORDS = frozenset({
    "return", "case", "throw", "in", "instanceof", "typeof", "void",
    "delete", "new", "do", "else", "yield", "await", "of",
})
CONTROL_PAREN_KEYWORDS = frozenset({"if", "while", "for", "with"})

def check_js_syntax_and_safety(source: str, filename: str) -> dict:
    """Scan JS source for HTML-inline hazards and balanced strings/comments/delimiters."""
    issues = []

    m_script = re.search(r"</script", source, re.I)
    if m_script:
        line = source.count("\n", 0, m_script.start()) + 1
        issues.append(f"{filename}:{line}: contains forbidden '</script' sequence (breaks offline HTML inlining)")
    m_html_comment = re.search(r"<!--", source)
    if m_html_comment:
        line = source.count("\n", 0, m_html_comment.start()) + 1
        issues.append(f"{filename}:{line}: contains forbidden '<!--' sequence (breaks offline HTML inlining)")
    m_cdata_end = re.search(r"\]\]>", source)
    if m_cdata_end:
        line = source.count("\n", 0, m_cdata_end.start()) + 1
        issues.append(f"{filename}:{line}: contains forbidden ']]>' sequence (breaks offline XML/XHTML/SVG CDATA)")

    n = len(source)
    i = 0
    line = 1
    col = 1

    stack = []
    prev_kind = "start"
    prev_word = ""
    in_template = False

    def advance(ch: str):
        nonlocal line, col
        if ch == "\n":
            line += 1
            col = 1
        else:
            col += 1

    def can_start_regex() -> bool:
        if prev_kind in ("start", "punct", "close_control", "close_brace"):
            return True
        if prev_kind == "keyword" and prev_word in REGEX_PRECEDING_KEYWORDS:
            return True
        return False

    pairs = {"(": ")", "[": "]", "{": "}"}
    closers = {")": "(", "]": "[", "}": "{"}

    while i < n:
        ch = source[i]

        if in_template:
            if ch == "\\":
                advance(ch)
                i += 1
                if i < n:
                    advance(source[i])
                    i += 1
                continue
            if ch == "`":
                in_template = False
                prev_kind = "close_expr"
                prev_word = ""
                advance(ch)
                i += 1
                continue
            if ch == "$" and i + 1 < n and source[i + 1] == "{":
                stack.append(("{", line, col, "template_expr"))
                in_template = False
                prev_kind = "punct"
                prev_word = ""
                advance(ch)
                advance("{")
                i += 2
                continue
            advance(ch)
            i += 1
            continue

        if ch in " \t\r\n\f\v":
            advance(ch)
            i += 1
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            i += 2
            col += 2
            while i < n and source[i] != "\n":
                i += 1
                col += 1
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            start_line, start_col = line, col
            i += 2
            col += 2
            closed = False
            while i + 1 < n:
                if source[i] == "*" and source[i + 1] == "/":
                    i += 2
                    col += 2
                    closed = True
                    break
                advance(source[i])
                i += 1
            if not closed:
                issues.append(f"{filename}:{start_line}:{start_col}: unclosed block comment")
                break
            continue

        if ch in ("'", '"'):
            quote = ch
            start_line, start_col = line, col
            advance(ch)
            i += 1
            closed = False
            while i < n:
                c = source[i]
                if c == "\\":
                    advance(c)
                    i += 1
                    if i < n:
                        advance(source[i])
                        i += 1
                    continue
                if c == "\n":
                    issues.append(f"{filename}:{start_line}:{start_col}: unescaped newline in {quote} string")
                    break
                if c == quote:
                    advance(c)
                    i += 1
                    closed = True
                    break
                advance(c)
                i += 1
            if not closed and not issues:
                issues.append(f"{filename}:{start_line}:{start_col}: unclosed {quote} string")
            prev_kind = "close_expr"
            prev_word = ""
            continue

        if ch == "`":
            in_template = True
            advance(ch)
            i += 1
            continue

        if ch == "/" and can_start_regex():
            start_line, start_col = line, col
            advance(ch)
            i += 1
            in_class = False
            closed = False
            while i < n:
                c = source[i]
                if c == "\\":
                    advance(c)
                    i += 1
                    if i < n:
                        advance(source[i])
                        i += 1
                    continue
                if c == "\n":
                    issues.append(f"{filename}:{start_line}:{start_col}: unclosed regex literal")
                    break
                if c == "[":
                    in_class = True
                elif c == "]" and in_class:
                    in_class = False
                elif c == "/" and not in_class:
                    advance(c)
                    i += 1
                    while i < n and source[i].isalpha():
                        advance(source[i])
                        i += 1
                    closed = True
                    break
                advance(c)
                i += 1
            if not closed and not issues:
                issues.append(f"{filename}:{start_line}:{start_col}: unclosed regex literal")
            prev_kind = "close_expr"
            prev_word = ""
            continue

        if ch in pairs:
            meta = ""
            if ch == "(" and prev_kind == "keyword" and prev_word in CONTROL_PAREN_KEYWORDS:
                meta = "control_paren"
            stack.append((ch, line, col, meta))
            prev_kind = "punct"
            prev_word = ""
            advance(ch)
            i += 1
            continue

        if ch in closers:
            if not stack:
                issues.append(f"{filename}:{line}:{col}: unexpected closing '{ch}'")
                break
            open_ch, open_line, open_col, meta = stack.pop()
            if open_ch != closers[ch]:
                issues.append(
                    f"{filename}:{line}:{col}: mismatched '{ch}' closing '{open_ch}' opened at {open_line}:{open_col}"
                )
                break
            advance(ch)
            i += 1
            if meta == "template_expr":
                in_template = True
                prev_kind = "punct"
                prev_word = ""
            elif meta == "control_paren":
                prev_kind = "close_control"
                prev_word = ""
            elif ch == "}":
                prev_kind = "close_brace"
                prev_word = ""
            else:
                prev_kind = "close_expr"
                prev_word = ""
            continue

        if ch.isalpha() or ch in ("_", "$"):
            start = i
            while i < n and (source[i].isalnum() or source[i] in ("_", "$")):
                advance(source[i])
                i += 1
            word = source[start:i]
            if word in REGEX_PRECEDING_KEYWORDS or word in CONTROL_PAREN_KEYWORDS:
                prev_kind = "keyword"
            else:
                prev_kind = "ident"
            prev_word = word
            continue

        if ch.isdigit():
            while i < n and (source[i].isalnum() or source[i] in (".", "_")):
                advance(source[i])
                i += 1
            prev_kind = "number"
            prev_word = ""
            continue

        if ch in ("+", "-") and i + 1 < n and source[i + 1] == ch:
            advance(ch)
            advance(ch)
            i += 2
            prev_kind = "close_expr" if prev_kind in ("ident", "close_expr") else "punct"
            prev_word = ""
            continue

        prev_kind = "punct"
        prev_word = ch
        advance(ch)
        i += 1

    if in_template:
        issues.append(f"{filename}: unclosed template literal at EOF")
    for open_ch, open_line, open_col, _ in stack:
        issues.append(f"{filename}:{open_line}:{open_col}: unclosed '{open_ch}' at EOF")

    return {
        "file": filename,
        "bytes": len(source.encode("utf-8")),
        "lines": source.count("\n") + 1,
        "issues": issues,
    }

class CodeBuilder:
    """Minimal JVMS bytecode assembler with label patching and exception table."""

    def __init__(self, cb: "JvmClassBuilder"):
        self.cb = cb
        self.buf = bytearray()
        self.labels = {}
        self.fixups = []
        self.exc_table = []

    def pc(self) -> int:
        return len(self.buf)

    def label(self, name: str):
        self.labels[name] = len(self.buf)

    def emit(self, *ops: int):
        self.buf.extend(ops)

    def u1(self, v: int):
        self.buf.append(v & 0xFF)

    def s1(self, v: int):
        self.buf.extend(struct.pack(">b", v))

    def u2(self, v: int):
        self.buf.extend(struct.pack(">H", v))

    def s2(self, v: int):
        self.buf.extend(struct.pack(">h", v))

    def branch(self, opcode: int, target_label: str):
        op_pc = len(self.buf)
        self.buf.append(opcode)
        patch_pos = len(self.buf)
        self.buf.extend(b"\x00\x00")
        self.fixups.append((patch_pos, op_pc, target_label))

    def ldc(self, cp_idx: int):
        if cp_idx <= 255:
            self.emit(0x12, cp_idx)
        else:
            self.emit(0x13)
            self.u2(cp_idx)

    def ldc2_w(self, cp_idx: int):
        self.emit(0x14)
        self.u2(cp_idx)

    def getstatic(self, owner: str, name: str, desc: str):
        self.emit(0xB2)
        self.u2(self.cb.cp_fieldref(owner, name, desc))

    def putstatic(self, owner: str, name: str, desc: str):
        self.emit(0xB3)
        self.u2(self.cb.cp_fieldref(owner, name, desc))

    def getfield(self, owner: str, name: str, desc: str):
        self.emit(0xB4)
        self.u2(self.cb.cp_fieldref(owner, name, desc))

    def putfield(self, owner: str, name: str, desc: str):
        self.emit(0xB5)
        self.u2(self.cb.cp_fieldref(owner, name, desc))

    def invokevirtual(self, owner: str, name: str, desc: str):
        self.emit(0xB6)
        self.u2(self.cb.cp_methodref(owner, name, desc))

    def invokespecial(self, owner: str, name: str, desc: str):
        self.emit(0xB7)
        self.u2(self.cb.cp_methodref(owner, name, desc))

    def invokestatic(self, owner: str, name: str, desc: str):
        self.emit(0xB8)
        self.u2(self.cb.cp_methodref(owner, name, desc))

    def invokeinterface(self, owner: str, name: str, desc: str, arg_slots: int):
        self.emit(0xB9)
        self.u2(self.cb.cp_iface_methodref(owner, name, desc))
        self.u1(arg_slots)
        self.u1(0)

    def invokedynamic(self, bsm_idx: int, name: str, desc: str):
        self.emit(0xBA)
        self.u2(self.cb.cp_invokedynamic(bsm_idx, name, desc))
        self.u1(0)
        self.u1(0)

    def new_obj(self, cls: str):
        self.emit(0xBB)
        self.u2(self.cb.cp_class(cls))

    def checkcast(self, cls: str):
        self.emit(0xC0)
        self.u2(self.cb.cp_class(cls))

    def anewarray(self, cls: str):
        self.emit(0xBD)
        self.u2(self.cb.cp_class(cls))

    def catch(self, start_lbl: str, end_lbl: str, handler_lbl: str, catch_cls: str = None):
        self.exc_table.append((start_lbl, end_lbl, handler_lbl, catch_cls))

    def build_attribute(self, max_stack: int, max_locals: int) -> bytes:
        code = bytearray(self.buf)
        for patch_pos, op_pc, lbl in self.fixups:
            if lbl not in self.labels:
                raise KeyError(f"Unresolved branch label: {lbl}")
            rel = self.labels[lbl] - op_pc
            struct.pack_into(">h", code, patch_pos, rel)
        out = bytearray()
        out.extend(struct.pack(">HHI", max_stack, max_locals, len(code)))
        out.extend(code)
        out.extend(struct.pack(">H", len(self.exc_table)))
        for s_lbl, e_lbl, h_lbl, catch_cls in self.exc_table:
            c_idx = self.cb.cp_class(catch_cls) if catch_cls else 0
            out.extend(struct.pack(">HHHH", self.labels[s_lbl], self.labels[e_lbl], self.labels[h_lbl], c_idx))
        out.extend(struct.pack(">H", 0))
        return bytes(out)

class JvmClassBuilder:
    """Emit a spec-compliant Java 21 (major 65) binary .class file."""

    ACC_PUBLIC = 0x0001
    ACC_PRIVATE = 0x0002
    ACC_STATIC = 0x0008
    ACC_FINAL = 0x0010
    ACC_SUPER = 0x0020
    ACC_INTERFACE = 0x0200
    ACC_ABSTRACT = 0x0400
    ACC_SYNTHETIC = 0x1000
    ACC_ENUM = 0x4000

    REF_getField = 1
    REF_invokeVirtual = 5
    REF_invokeStatic = 6
    REF_invokeSpecial = 7
    REF_newInvokeSpecial = 8
    REF_invokeInterface = 9

    def __init__(self, this_class: str, super_class: str = "java/lang/Object",
                 interfaces=None, access_flags: int = 0x0021, major: int = 65):
        self.major = major
        self.access_flags = access_flags
        self._cp = []
        self._cp_map = {}
        self.this_idx = self.cp_class(this_class)
        self.super_idx = self.cp_class(super_class) if super_class else 0
        self.iface_idxs = [self.cp_class(i) for i in (interfaces or [])]
        self.fields = []
        self.methods = []
        self.bootstrap_methods = []
        self.class_annotations = []
        self.extra_class_attrs = []

    def _add_cp(self, key, raw: bytes, wide: bool = False) -> int:
        if key in self._cp_map:
            return self._cp_map[key]
        idx = len(self._cp) + 1
        self._cp.append(raw)
        if wide:
            self._cp.append(None)  # JVMS 4.4.5: Long and Double consume 2 slots
        self._cp_map[key] = idx
        return idx

    def cp_utf8(self, s: str) -> int:
        b = s.encode("utf-8")
        return self._add_cp(("utf8", s), struct.pack(">BH", 1, len(b)) + b)

    def cp_int(self, v: int) -> int:
        return self._add_cp(("int", v), struct.pack(">Bi", 3, v))

    def cp_float(self, v: float) -> int:
        return self._add_cp(("float", v), struct.pack(">Bf", 4, v))

    def cp_long(self, v: int) -> int:
        return self._add_cp(("long", v), struct.pack(">Bq", 5, v), wide=True)

    def cp_double(self, v: float) -> int:
        return self._add_cp(("double", v), struct.pack(">Bd", 6, v), wide=True)

    def cp_class(self, internal_name: str) -> int:
        ni = self.cp_utf8(internal_name)
        return self._add_cp(("class", internal_name), struct.pack(">BH", 7, ni))

    def cp_string(self, s: str) -> int:
        ui = self.cp_utf8(s)
        return self._add_cp(("string", s), struct.pack(">BH", 8, ui))

    def cp_nat(self, name: str, desc: str) -> int:
        ni = self.cp_utf8(name)
        di = self.cp_utf8(desc)
        return self._add_cp(("nat", name, desc), struct.pack(">BHH", 12, ni, di))

    def cp_fieldref(self, owner: str, name: str, desc: str) -> int:
        ci = self.cp_class(owner)
        nti = self.cp_nat(name, desc)
        return self._add_cp(("field", owner, name, desc), struct.pack(">BHH", 9, ci, nti))

    def cp_methodref(self, owner: str, name: str, desc: str) -> int:
        ci = self.cp_class(owner)
        nti = self.cp_nat(name, desc)
        return self._add_cp(("method", owner, name, desc), struct.pack(">BHH", 10, ci, nti))

    def cp_iface_methodref(self, owner: str, name: str, desc: str) -> int:
        ci = self.cp_class(owner)
        nti = self.cp_nat(name, desc)
        return self._add_cp(("imethod", owner, name, desc), struct.pack(">BHH", 11, ci, nti))

    def cp_method_handle(self, ref_kind: int, ref_idx: int) -> int:
        return self._add_cp(("mh", ref_kind, ref_idx), struct.pack(">BBH", 15, ref_kind, ref_idx))

    def cp_method_type(self, desc: str) -> int:
        di = self.cp_utf8(desc)
        return self._add_cp(("mt", desc), struct.pack(">BH", 16, di))

    def cp_dynamic(self, bsm_idx: int, name: str, desc: str) -> int:
        nti = self.cp_nat(name, desc)
        return self._add_cp(("condy", bsm_idx, name, desc), struct.pack(">BHH", 17, bsm_idx, nti))

    def cp_invokedynamic(self, bsm_idx: int, name: str, desc: str) -> int:
        nti = self.cp_nat(name, desc)
        return self._add_cp(("indy", bsm_idx, name, desc), struct.pack(">BHH", 18, bsm_idx, nti))

    def add_bootstrap_method(self, bsm_handle_idx: int, arg_idxs: list) -> int:
        idx = len(self.bootstrap_methods)
        self.bootstrap_methods.append((bsm_handle_idx, list(arg_idxs)))
        return idx

    def _encode_elem_value(self, ev) -> bytes:
        tag, val = ev
        if tag == "s":
            return b"s" + struct.pack(">H", self.cp_utf8(val))
        if tag == "c":
            return b"c" + struct.pack(">H", self.cp_utf8(val))
        if tag == "I":
            return b"I" + struct.pack(">H", self.cp_int(val))
        if tag == "Z":
            return b"Z" + struct.pack(">H", self.cp_int(1 if val else 0))
        if tag == "F":
            return b"F" + struct.pack(">H", self.cp_float(val))
        if tag == "e":
            return b"e" + struct.pack(">HH", self.cp_utf8(val[0]), self.cp_utf8(val[1]))
        if tag == "[":
            out = bytearray(b"[" + struct.pack(">H", len(val)))
            for item in val:
                out.extend(self._encode_elem_value(item))
            return bytes(out)
        if tag == "@":
            return b"@" + self._encode_annotation(val[0], val[1])
        raise ValueError(f"Unsupported annotation element tag: {tag}")

    def _encode_annotation(self, desc: str, pairs: list) -> bytes:
        out = bytearray(struct.pack(">HH", self.cp_utf8(desc), len(pairs)))
        for k, ev in pairs:
            out.extend(struct.pack(">H", self.cp_utf8(k)))
            out.extend(self._encode_elem_value(ev))
        return bytes(out)

    def _encode_rva(self, anns: list) -> tuple:
        name_idx = self.cp_utf8("RuntimeVisibleAnnotations")
        body = bytearray(struct.pack(">H", len(anns)))
        for desc, pairs in anns:
            body.extend(self._encode_annotation(desc, pairs))
        return (name_idx, bytes(body))

    def add_class_annotation(self, desc: str, pairs: list):
        self.class_annotations.append((desc, pairs))

    def add_class_attr(self, attr_name: str, body: bytes):
        self.extra_class_attrs.append((self.cp_utf8(attr_name), body))

    def set_signature(self, sig: str):
        self.add_class_attr("Signature", struct.pack(">H", self.cp_utf8(sig)))

    def add_field(self, access: int, name: str, desc: str, signature: str = None):
        attrs = []
        if signature:
            attrs.append((self.cp_utf8("Signature"), struct.pack(">H", self.cp_utf8(signature))))
        self.fields.append((access, self.cp_utf8(name), self.cp_utf8(desc), attrs))

    def add_method(self, access: int, name: str, desc: str, code_builder: CodeBuilder,
                   max_stack: int = 12, max_locals: int = 12, annotations=None, signature: str = None):
        attrs = []
        if code_builder is not None:
            attrs.append((self.cp_utf8("Code"), code_builder.build_attribute(max_stack, max_locals)))
        if annotations:
            attrs.append(self._encode_rva(annotations))
        if signature:
            attrs.append((self.cp_utf8("Signature"), struct.pack(">H", self.cp_utf8(signature))))
        self.methods.append((access, self.cp_utf8(name), self.cp_utf8(desc), attrs))

    def add_default_init(self, super_class: str = "java/lang/Object"):
        c = CodeBuilder(self)
        c.emit(0x2A)  # aload_0
        c.invokespecial(super_class, "<init>", "()V")
        c.emit(0xB1)  # return
        self.add_method(self.ACC_PUBLIC, "<init>", "()V", c, max_stack=2, max_locals=1)

    def to_bytes(self) -> bytes:
        class_attrs = list(self.extra_class_attrs)
        if self.bootstrap_methods:
            bm_name = self.cp_utf8("BootstrapMethods")
            bm_body = bytearray(struct.pack(">H", len(self.bootstrap_methods)))
            for mh_idx, args in self.bootstrap_methods:
                bm_body.extend(struct.pack(">HH", mh_idx, len(args)))
                for a in args:
                    bm_body.extend(struct.pack(">H", a))
            class_attrs.append((bm_name, bytes(bm_body)))
        if self.class_annotations:
            class_attrs.append(self._encode_rva(self.class_annotations))

        out = bytearray()
        out.extend(struct.pack(">IHH", 0xCAFEBABE, 0, self.major))
        out.extend(struct.pack(">H", len(self._cp) + 1))
        for entry in self._cp:
            if entry is not None:
                out.extend(entry)
        out.extend(struct.pack(">HHH", self.access_flags, self.this_idx, self.super_idx))
        out.extend(struct.pack(">H", len(self.iface_idxs)))
        for ii in self.iface_idxs:
            out.extend(struct.pack(">H", ii))

        out.extend(struct.pack(">H", len(self.fields)))
        for acc, ni, di, attrs in self.fields:
            out.extend(struct.pack(">HHHH", acc, ni, di, len(attrs)))
            for an, ab in attrs:
                out.extend(struct.pack(">HI", an, len(ab)))
                out.extend(ab)

        out.extend(struct.pack(">H", len(self.methods)))
        for acc, ni, di, attrs in self.methods:
            out.extend(struct.pack(">HHHH", acc, ni, di, len(attrs)))
            for an, ab in attrs:
                out.extend(struct.pack(">HI", an, len(ab)))
                out.extend(ab)

        out.extend(struct.pack(">H", len(class_attrs)))
        for an, ab in class_attrs:
            out.extend(struct.pack(">HI", an, len(ab)))
            out.extend(ab)

        return bytes(out)

def verify_classfile_binary(data: bytes, expected_name: str) -> dict:
    """Independent JVMS binary classfile parser validating structural integrity."""
    pos = 0

    def u1():
        nonlocal pos
        v = data[pos]
        pos += 1
        return v

    def u2():
        nonlocal pos
        v = struct.unpack_from(">H", data, pos)[0]
        pos += 2
        return v

    def u4():
        nonlocal pos
        v = struct.unpack_from(">I", data, pos)[0]
        pos += 4
        return v

    magic = u4()
    assert magic == 0xCAFEBABE, f"Bad magic: {hex(magic)}"
    minor = u2()
    major = u2()
    assert major in (65, 69), f"Expected Java 21/25 (major 65 or 69), got {major}"
    cp_count = u2()
    cp = [None] * cp_count
    idx = 1
    while idx < cp_count:
        tag = u1()
        if tag == 1:
            ln = u2()
            cp[idx] = ("Utf8", data[pos:pos + ln].decode("utf-8"))
            pos += ln
        elif tag in (3, 4):
            pos += 4
            cp[idx] = ("Num4",)
        elif tag in (5, 6):
            pos += 8
            cp[idx] = ("Num8",)
            idx += 1
        elif tag in (7, 8, 16):
            cp[idx] = (tag, u2())
        elif tag in (9, 10, 11, 12, 17, 18):
            cp[idx] = (tag, u2(), u2())
        elif tag == 15:
            cp[idx] = (15, u1(), u2())
        else:
            raise AssertionError(f"Unexpected CP tag {tag} at slot {idx}")
        idx += 1

    u2()
    this_cls = u2()
    u2()
    this_name = cp[cp[this_cls][1]][1]
    assert this_name == expected_name, f"Class name mismatch: {this_name} != {expected_name}"
    ifaces_count = u2()
    for _ in range(ifaces_count):
        u2()

    def skip_attrs():
        nonlocal pos
        ac = u2()
        names = []
        for _ in range(ac):
            an = cp[u2()][1]
            al = u4()
            pos_end = pos + al
            assert pos_end <= len(data), f"Truncated attribute {an}"
            names.append(an)
            pos = pos_end
        return names

    fc = u2()
    for _ in range(fc):
        u2(); u2(); u2()
        skip_attrs()
    mc = u2()
    method_names = []
    for _ in range(mc):
        u2()
        mn = cp[u2()][1]
        u2()
        skip_attrs()
        method_names.append(mn)
    cls_attrs = skip_attrs()
    assert pos == len(data), f"Trailing bytes in {expected_name}: {len(data) - pos}"
    return {
        "class": this_name,
        "major": major,
        "minor": minor,
        "cp_count": cp_count,
        "fields": fc,
        "methods": method_names,
        "class_attrs": cls_attrs,
        "bytes": len(data),
    }

def build_synthetic_fabric_jar() -> tuple:
    """Build a real synthetic Java 21 Fabric mod JAR exercising every JVM + Fabric feature."""
    classes = {}

    # --- 1. Simple POJO for Gson test: com/example/selfcheck/ModConfig ---
    cfg = JvmClassBuilder("com/example/selfcheck/ModConfig")
    cfg.add_field(cfg.ACC_PUBLIC, "label", "Ljava/lang/String;")
    cfg.add_field(cfg.ACC_PUBLIC, "zoomFactor", "F")
    cfg.add_default_init()
    classes["com/example/selfcheck/ModConfig.class"] = cfg.to_bytes()

    # --- 2. Main ClientModInitializer: com/example/selfcheck/SelfCheckClientMod ---
    mod_cls = "com/example/selfcheck/SelfCheckClientMod"
    m = JvmClassBuilder(mod_cls, interfaces=["net/fabricmc/api/ClientModInitializer"])
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "initialized", "Z")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "loopSum", "I")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "longResult", "J")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "catchResult", "I")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "concatResult", "Ljava/lang/String;")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "gsonJson", "Ljava/lang/String;")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "gsonParserLabel", "Ljava/lang/String;")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "gsonPojoLabel", "Ljava/lang/String;")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "tickCount", "I")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "hudCount", "I")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "keyPressedCount", "I")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "lastPlayerX", "D")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "lastPlayerHealth", "F")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "lastHudText", "Ljava/lang/String;")
    m.add_field(m.ACC_PUBLIC | m.ACC_STATIC, "zoomKey", "Lnet/minecraft/client/KeyMapping;")
    m.add_default_init()

    # Bootstrap Method 0: StringConcatFactory.makeConcatWithConstants("Mod=\x01 sum=\x01")
    scf_ref = m.cp_methodref(
        "java/lang/invoke/StringConcatFactory",
        "makeConcatWithConstants",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
    )
    scf_mh = m.cp_method_handle(m.REF_invokeStatic, scf_ref)
    bsm_concat = m.add_bootstrap_method(scf_mh, [m.cp_string("Mod=\x01 sum=\x01")])

    # Bootstrap Method 1: LambdaMetafactory for ClientTickEvents$EndTick
    lmf_ref = m.cp_methodref(
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
        "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
        "Ljava/lang/invoke/CallSite;",
    )
    lmf_mh = m.cp_method_handle(m.REF_invokeStatic, lmf_ref)
    tick_target_ref = m.cp_methodref(mod_cls, "onClientTick", "(Lnet/minecraft/client/Minecraft;)V")
    tick_target_mh = m.cp_method_handle(m.REF_invokeStatic, tick_target_ref)
    tick_mt = m.cp_method_type("(Lnet/minecraft/client/Minecraft;)V")
    bsm_tick_lambda = m.add_bootstrap_method(lmf_mh, [tick_mt, tick_target_mh, tick_mt])

    # Bootstrap Method 2: LambdaMetafactory for HudRenderCallback
    hud_desc = "(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/client/DeltaTracker;)V"
    hud_target_ref = m.cp_methodref(mod_cls, "onHudRender", hud_desc)
    hud_target_mh = m.cp_method_handle(m.REF_invokeStatic, hud_target_ref)
    hud_mt = m.cp_method_type(hud_desc)
    bsm_hud_lambda = m.add_bootstrap_method(lmf_mh, [hud_mt, hud_target_mh, hud_mt])

    # Helper method: public static int testTryCatch() -> 42
    tc_c = CodeBuilder(m)
    tc_c.label("try_start")
    tc_c.new_obj("java/lang/RuntimeException")
    tc_c.emit(0x59)
    tc_c.ldc(m.cp_string("selfcheck-trap"))
    tc_c.invokespecial("java/lang/RuntimeException", "<init>", "(Ljava/lang/String;)V")
    tc_c.emit(0xBF)  # athrow
    tc_c.label("try_end")
    tc_c.label("catch_handler")
    tc_c.emit(0x57)
    tc_c.emit(0x10, 42)
    tc_c.emit(0xAC)  # ireturn
    tc_c.catch("try_start", "try_end", "catch_handler", "java/lang/RuntimeException")
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "testTryCatch", "()I", tc_c, max_stack=4, max_locals=2)

    # Helper method: public static void testTryCatchExitSafety()
    # Catches first RuntimeException, then throws a second one AFTER the try block.
    # Verifies epc is updated/cleared after exiting the try range (must NOT infinite-loop!).
    tce_c = CodeBuilder(m)
    tce_c.label("t1_start")
    tce_c.new_obj("java/lang/RuntimeException")
    tce_c.emit(0x59)
    tce_c.ldc(m.cp_string("first"))
    tce_c.invokespecial("java/lang/RuntimeException", "<init>", "(Ljava/lang/String;)V")
    tce_c.emit(0xBF)
    tce_c.label("t1_end")
    tce_c.label("t1_catch")
    tce_c.emit(0x57)
    tce_c.new_obj("java/lang/IllegalStateException")
    tce_c.emit(0x59)
    tce_c.ldc(m.cp_string("escaped-after-catch"))
    tce_c.invokespecial("java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V")
    tce_c.emit(0xBF)
    tce_c.catch("t1_start", "t1_end", "t1_catch", "java/lang/RuntimeException")
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "testTryCatchExitSafety", "()V", tce_c, max_stack=4, max_locals=2)

    # Helper methods for the loop watchdog:
    #   public static int spinSum(int n) { int s = 0; for (int i = 0; i < n; i++) s += i; return s; }
    #   public static int runawayLoop(int n) { int acc = 0; while (true) { acc += spinSum(n); if (n < 0) break; } return acc; }
    sp_c = CodeBuilder(m)
    sp_c.emit(0x03, 0x3C)        # iconst_0; istore_1
    sp_c.emit(0x03, 0x3D)        # iconst_0; istore_2
    sp_c.label("sp_loop")
    sp_c.emit(0x1C, 0x1A)        # iload_2; iload_0
    sp_c.branch(0xA2, "sp_end")  # if_icmpge
    sp_c.emit(0x1B, 0x1C, 0x60, 0x3C)  # iload_1; iload_2; iadd; istore_1
    sp_c.emit(0x84, 2, 1)        # iinc 2 1
    sp_c.branch(0xA7, "sp_loop") # goto
    sp_c.label("sp_end")
    sp_c.emit(0x1B, 0xAC)        # iload_1; ireturn
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "spinSum", "(I)I", sp_c, max_stack=2, max_locals=3)
    rl_c = CodeBuilder(m)
    rl_c.emit(0x03, 0x3C)        # iconst_0; istore_1
    rl_c.label("rl_loop")
    rl_c.emit(0x1B, 0x1A)        # iload_1; iload_0
    rl_c.invokestatic(mod_cls, "spinSum", "(I)I")
    rl_c.emit(0x60, 0x3C)        # iadd; istore_1
    rl_c.emit(0x1A)              # iload_0
    rl_c.branch(0x9B, "rl_end")  # iflt
    rl_c.branch(0xA7, "rl_loop") # goto
    rl_c.label("rl_end")
    rl_c.emit(0x1B, 0xAC)        # iload_1; ireturn
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "runawayLoop", "(I)I", rl_c, max_stack=2, max_locals=2)

    # Helper method: public static String testGsonPojo(String json)
    gp_c = CodeBuilder(m)
    gp_c.new_obj("com/google/gson/Gson")
    gp_c.emit(0x59)
    gp_c.invokespecial("com/google/gson/Gson", "<init>", "()V")
    gp_c.emit(0x2A)  # aload_0 (json)
    gp_c.ldc(m.cp_class("com/example/selfcheck/ModConfig"))
    gp_c.invokevirtual("com/google/gson/Gson", "fromJson", "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;")
    gp_c.checkcast("com/example/selfcheck/ModConfig")
    gp_c.getfield("com/example/selfcheck/ModConfig", "label", "Ljava/lang/String;")
    gp_c.emit(0xB0)  # areturn
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "testGsonPojo", "(Ljava/lang/String;)Ljava/lang/String;",
                 gp_c, max_stack=6, max_locals=2)

    # Benchmark helper 1: public static int benchMix(int a, int b) -> ((a * 31) ^ (b + 17)) + (a >>> 3)
    bm_c = CodeBuilder(m)
    bm_c.emit(0x1A)          # iload_0 (a)
    bm_c.emit(0x10, 31)      # bipush 31
    bm_c.emit(0x68)          # imul
    bm_c.emit(0x1B)          # iload_1 (b)
    bm_c.emit(0x10, 17)      # bipush 17
    bm_c.emit(0x60)          # iadd
    bm_c.emit(0x82)          # ixor
    bm_c.emit(0x1A)          # iload_0 (a)
    bm_c.emit(0x06)          # iconst_3
    bm_c.emit(0x7C)          # iushr
    bm_c.emit(0x60)          # iadd
    bm_c.emit(0xAC)          # ireturn
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "benchMix", "(II)I", bm_c, max_stack=4, max_locals=2)

    # Benchmark helper 2: public static int benchHotLoop(int n)
    #   int acc = 1; for (int i = 0; i < n; i++) acc = benchMix(acc, i); return acc;
    bl_c = CodeBuilder(m)
    bl_c.emit(0x04, 0x3C)    # iconst_1; istore_1 (acc = 1)
    bl_c.emit(0x03, 0x3D)    # iconst_0; istore_2 (i = 0)
    bl_c.label("bench_head")
    bl_c.emit(0x1C, 0x1A)    # iload_2 (i); iload_0 (n)
    bl_c.branch(0xA2, "bench_end")  # if_icmpge bench_end
    bl_c.emit(0x1B, 0x1C)    # iload_1 (acc); iload_2 (i)
    bl_c.invokestatic(mod_cls, "benchMix", "(II)I")
    bl_c.emit(0x3C)          # istore_1 (acc)
    bl_c.emit(0x84, 2, 1)    # iinc 2, 1
    bl_c.branch(0xA7, "bench_head")
    bl_c.label("bench_end")
    bl_c.emit(0x1B, 0xAC)    # iload_1; ireturn
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "benchHotLoop", "(I)I", bl_c, max_stack=4, max_locals=3)

    # Method: onInitializeClient()V
    init_c = CodeBuilder(m)
    init_c.emit(0x04)
    init_c.putstatic(mod_cls, "initialized", "Z")

    # Loop: sum 1..10 = 55
    init_c.emit(0x03, 0x3C)
    init_c.emit(0x04, 0x3D)
    init_c.label("loop_head")
    init_c.emit(0x1C, 0x10, 10)
    init_c.branch(0xA3, "loop_end")
    init_c.emit(0x1B, 0x1C, 0x60, 0x3C)
    init_c.emit(0x84, 2, 1)
    init_c.branch(0xA7, "loop_head")
    init_c.label("loop_end")
    init_c.emit(0x1B)
    init_c.putstatic(mod_cls, "loopSum", "I")

    # 64-bit BigInt long math: (1_000_000_000_000L + 234_567_890_123L) * 2L - 100L = 2_469_135_780_146L
    init_c.ldc2_w(m.cp_long(1_000_000_000_000))
    init_c.ldc2_w(m.cp_long(234_567_890_123))
    init_c.emit(0x61)
    init_c.ldc2_w(m.cp_long(2))
    init_c.emit(0x69)
    init_c.ldc2_w(m.cp_long(100))
    init_c.emit(0x65)
    init_c.putstatic(mod_cls, "longResult", "J")

    # try/catch helper
    init_c.invokestatic(mod_cls, "testTryCatch", "()I")
    init_c.putstatic(mod_cls, "catchResult", "I")

    # invokedynamic StringConcatFactory
    init_c.ldc(m.cp_string("selfcheck_mod"))
    init_c.getstatic(mod_cls, "loopSum", "I")
    init_c.invokedynamic(bsm_concat, "makeConcatWithConstants", "(Ljava/lang/String;I)Ljava/lang/String;")
    init_c.putstatic(mod_cls, "concatResult", "Ljava/lang/String;")

    # Gson: toJson(ModConfig) + JsonParser.parseString(json).getAsJsonObject().get("label").getAsString()
    init_c.new_obj("com/google/gson/Gson")
    init_c.emit(0x59)
    init_c.invokespecial("com/google/gson/Gson", "<init>", "()V")
    init_c.emit(0x4E)  # astore_3

    init_c.new_obj("com/example/selfcheck/ModConfig")
    init_c.emit(0x59)
    init_c.invokespecial("com/example/selfcheck/ModConfig", "<init>", "()V")
    init_c.emit(0x59)
    init_c.ldc(m.cp_string("turbo-zoom"))
    init_c.putfield("com/example/selfcheck/ModConfig", "label", "Ljava/lang/String;")
    init_c.emit(0x59)
    init_c.ldc(m.cp_float(0.25))
    init_c.putfield("com/example/selfcheck/ModConfig", "zoomFactor", "F")
    init_c.emit(0x3A, 4)

    init_c.emit(0x2D)
    init_c.emit(0x19, 4)
    init_c.invokevirtual("com/google/gson/Gson", "toJson", "(Ljava/lang/Object;)Ljava/lang/String;")
    init_c.emit(0x59)
    init_c.putstatic(mod_cls, "gsonJson", "Ljava/lang/String;")
    init_c.invokestatic("com/google/gson/JsonParser", "parseString", "(Ljava/lang/String;)Lcom/google/gson/JsonElement;")
    init_c.invokevirtual("com/google/gson/JsonElement", "getAsJsonObject", "()Lcom/google/gson/JsonObject;")
    init_c.ldc(m.cp_string("label"))
    init_c.invokevirtual("com/google/gson/JsonObject", "get", "(Ljava/lang/String;)Lcom/google/gson/JsonElement;")
    init_c.invokevirtual("com/google/gson/JsonElement", "getAsString", "()Ljava/lang/String;")
    init_c.putstatic(mod_cls, "gsonParserLabel", "Ljava/lang/String;")

    # KeyBindingHelper.registerKeyBinding(new KeyMapping("key.selfcheck.zoom", 67, "category.selfcheck"))
    init_c.new_obj("net/minecraft/client/KeyMapping")
    init_c.emit(0x59)
    init_c.ldc(m.cp_string("key.selfcheck.zoom"))
    init_c.emit(0x10, 67)
    init_c.ldc(m.cp_string("category.selfcheck"))
    init_c.invokespecial("net/minecraft/client/KeyMapping", "<init>", "(Ljava/lang/String;ILjava/lang/String;)V")
    init_c.invokestatic(
        "net/fabricmc/fabric/api/client/keybinding/v1/KeyBindingHelper",
        "registerKeyBinding",
        "(Lnet/minecraft/client/KeyMapping;)Lnet/minecraft/client/KeyMapping;",
    )
    init_c.putstatic(mod_cls, "zoomKey", "Lnet/minecraft/client/KeyMapping;")

    # ClientTickEvents.END_CLIENT_TICK.register(SelfCheckClientMod::onClientTick)
    init_c.getstatic(
        "net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientTickEvents",
        "END_CLIENT_TICK",
        "Lnet/fabricmc/fabric/api/event/Event;",
    )
    init_c.invokedynamic(
        bsm_tick_lambda,
        "onEndTick",
        "()Lnet/fabricmc/fabric/api/client/event/lifecycle/v1/ClientTickEvents$EndTick;",
    )
    init_c.invokevirtual("net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V")

    # HudRenderCallback.EVENT.register(SelfCheckClientMod::onHudRender)
    init_c.getstatic(
        "net/fabricmc/fabric/api/client/rendering/v1/HudRenderCallback",
        "EVENT",
        "Lnet/fabricmc/fabric/api/event/Event;",
    )
    init_c.invokedynamic(
        bsm_hud_lambda,
        "onHudRender",
        "()Lnet/fabricmc/fabric/api/client/rendering/v1/HudRenderCallback;",
    )
    init_c.invokevirtual("net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V")
    init_c.emit(0xB1)
    m.add_method(m.ACC_PUBLIC, "onInitializeClient", "()V", init_c, max_stack=10, max_locals=8)

    # Method: public static void onClientTick(Minecraft client)
    tick_c = CodeBuilder(m)
    tick_c.getstatic(mod_cls, "tickCount", "I")
    tick_c.emit(0x04, 0x60)
    tick_c.putstatic(mod_cls, "tickCount", "I")

    tick_c.invokestatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;")
    tick_c.emit(0x4C)
    tick_c.emit(0x2B)
    tick_c.branch(0xC6, "no_player")
    tick_c.emit(0x2B)
    tick_c.getfield("net/minecraft/client/Minecraft", "player", "Lnet/minecraft/client/player/LocalPlayer;")
    tick_c.emit(0x4D)
    tick_c.emit(0x2C)
    tick_c.branch(0xC6, "no_player")
    tick_c.emit(0x2C)
    tick_c.invokevirtual("net/minecraft/client/player/LocalPlayer", "getX", "()D")
    tick_c.putstatic(mod_cls, "lastPlayerX", "D")
    tick_c.emit(0x2C)
    tick_c.invokevirtual("net/minecraft/client/player/LocalPlayer", "getHealth", "()F")
    tick_c.putstatic(mod_cls, "lastPlayerHealth", "F")
    tick_c.label("no_player")

    tick_c.getstatic(mod_cls, "zoomKey", "Lnet/minecraft/client/KeyMapping;")
    tick_c.branch(0xC6, "tick_done")
    tick_c.getstatic(mod_cls, "zoomKey", "Lnet/minecraft/client/KeyMapping;")
    tick_c.invokevirtual("net/minecraft/client/KeyMapping", "isDown", "()Z")
    tick_c.branch(0x99, "tick_done")
    tick_c.getstatic(mod_cls, "keyPressedCount", "I")
    tick_c.emit(0x04, 0x60)
    tick_c.putstatic(mod_cls, "keyPressedCount", "I")
    tick_c.label("tick_done")
    tick_c.emit(0xB1)
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "onClientTick", "(Lnet/minecraft/client/Minecraft;)V",
                 tick_c, max_stack=6, max_locals=4)

    # Method: public static void onHudRender(GuiGraphics g, DeltaTracker deltaTracker)
    hud_c = CodeBuilder(m)
    hud_c.getstatic(mod_cls, "hudCount", "I")
    hud_c.emit(0x04, 0x60)
    hud_c.putstatic(mod_cls, "hudCount", "I")

    hud_c.ldc(m.cp_string("HUD"))
    hud_c.getstatic(mod_cls, "tickCount", "I")
    hud_c.invokedynamic(bsm_concat, "makeConcatWithConstants", "(Ljava/lang/String;I)Ljava/lang/String;")
    hud_c.emit(0x59)
    hud_c.putstatic(mod_cls, "lastHudText", "Ljava/lang/String;")
    hud_c.emit(0x4D)

    hud_c.emit(0x2A)
    hud_c.branch(0xC6, "hud_done")
    hud_c.emit(0x2A)
    hud_c.emit(0x01)
    hud_c.emit(0x2C)
    hud_c.emit(0x10, 8)
    hud_c.emit(0x10, 8)
    hud_c.ldc(m.cp_int(0xFFFFFF))
    hud_c.invokevirtual(
        "net/minecraft/client/gui/GuiGraphics",
        "drawString",
        "(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)I",
    )
    hud_c.emit(0x57)
    hud_c.label("hud_done")
    hud_c.emit(0xB1)
    m.add_method(m.ACC_PUBLIC | m.ACC_STATIC, "onHudRender", hud_desc, hud_c, max_stack=8, max_locals=4)

    classes[f"{mod_cls}.class"] = m.to_bytes()

    # --- 3. @Mixin with @ModifyReturnValue (GameRenderer.getFov -> fovModifier) ---
    fov_cls = "com/example/selfcheck/mixin/FovModifierMixin"
    fm = JvmClassBuilder(fov_cls)
    fm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/renderer/GameRenderer;")]))],
    )
    fm.add_default_init()
    fov_c = CodeBuilder(fm)
    fov_c.emit(0x23)  # fload_1 (original)
    fov_c.ldc(fm.cp_float(0.5))
    fov_c.emit(0x6A)  # fmul
    fov_c.emit(0xAE)  # freturn
    fm.add_method(
        fm.ACC_PUBLIC,
        "modifyFov",
        "(F)F",
        fov_c,
        max_stack=4,
        max_locals=3,
        annotations=[(
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
            [
                ("method", ("[", [("s", "getFov")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "RETURN"))]))])),
            ],
        )],
    )
    classes[f"{fov_cls}.class"] = fm.to_bytes()

    # --- 4. @Mixin with @Inject (Minecraft.tick @ TAIL -> tickEnd) ---
    inj_cls = "com/example/selfcheck/mixin/MinecraftTickInjectMixin"
    im = JvmClassBuilder(inj_cls)
    im.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("targets", ("[", [("s", "net.minecraft.client.Minecraft")]))],
    )
    im.add_field(im.ACC_PUBLIC | im.ACC_STATIC, "injectHits", "I")
    im.add_default_init()
    inj_c = CodeBuilder(im)
    inj_c.getstatic(inj_cls, "injectHits", "I")
    inj_c.emit(0x04, 0x60)
    inj_c.putstatic(inj_cls, "injectHits", "I")
    inj_c.emit(0xB1)
    im.add_method(
        im.ACC_PUBLIC,
        "onMinecraftTick",
        "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
        inj_c,
        max_stack=4,
        max_locals=3,
        annotations=[(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            [
                ("method", ("[", [("s", "tick")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "TAIL"))]))])),
            ],
        )],
    )
    classes[f"{inj_cls}.class"] = im.to_bytes()

    # 5. Duck interface + @Mixin(FoodData) with concrete duck method
    duck_iface = "com/example/selfcheck/FoodDuck"
    di = JvmClassBuilder(duck_iface, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT)
    di.add_method(di.ACC_PUBLIC | di.ACC_ABSTRACT, "getDuckTag", "()I", None)
    classes[f"{duck_iface}.class"] = di.to_bytes()

    duck_mixin = "com/example/selfcheck/mixin/FoodDuckMixin"
    dm = JvmClassBuilder(duck_mixin, interfaces=[duck_iface])
    dm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/world/food/FoodData;")]))],
    )
    dm.add_default_init()
    dm_c = CodeBuilder(dm)
    dm_c.emit(0x10, 77)  # bipush 77
    dm_c.emit(0xAC)      # ireturn
    dm.add_method(dm.ACC_PUBLIC, "getDuckTag", "()I", dm_c, max_stack=2, max_locals=1)
    classes[f"{duck_mixin}.class"] = dm.to_bytes()

    # 6. Boolean @Accessor on KeyMapping (wrapJvmBoolFn regression) + static @Invoker on DebugScreenEntries
    acc_mixin = "com/example/selfcheck/mixin/KeyBoolAccessorMixin"
    am = JvmClassBuilder(acc_mixin, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT)
    am.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/KeyMapping;")]))],
    )
    am.add_method(
        am.ACC_PUBLIC | am.ACC_ABSTRACT,
        "getSelfCheckDown",
        "()Z",
        None,
        annotations=[("Lorg/spongepowered/asm/mixin/gen/Accessor;", [("value", ("s", "_down"))])],
    )
    classes[f"{acc_mixin}.class"] = am.to_bytes()

    inv_mixin = "com/example/selfcheck/mixin/DebugEntriesInvokerMixin"
    ivm = JvmClassBuilder(inv_mixin, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT)
    ivm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/gui/components/debug/DebugScreenEntries;")]))],
    )
    ivm_c = CodeBuilder(ivm)
    ivm_c.new_obj("java/lang/AssertionError")
    ivm_c.emit(0x59)
    ivm_c.invokespecial("java/lang/AssertionError", "<init>", "()V")
    ivm_c.emit(0xBF)
    ivm.add_method(
        ivm.ACC_PUBLIC | ivm.ACC_STATIC,
        "invokeRegister",
        "(Lnet/minecraft/resources/Identifier;Lnet/minecraft/client/gui/components/debug/DebugScreenEntry;)Lnet/minecraft/resources/Identifier;",
        ivm_c,
        max_stack=4,
        max_locals=2,
        annotations=[("Lorg/spongepowered/asm/mixin/gen/Invoker;", [("value", ("s", "register"))])],
    )
    classes[f"{inv_mixin}.class"] = ivm.to_bytes()

    # 7. @Mixin(LightmapRenderStateExtractor) @ModifyReturnValue(method="extract") -> gammaModifier (+1.0f)
    lm_mixin = "com/example/selfcheck/mixin/Lightmap263Mixin"
    lmm = JvmClassBuilder(lm_mixin)
    lmm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/renderer/state/LightmapRenderStateExtractor;")]))],
    )
    lmm.add_default_init()
    lm_c = CodeBuilder(lmm)
    lm_c.emit(0x23)  # fload_1 (original)
    lm_c.ldc(lmm.cp_float(1.0))
    lm_c.emit(0x62)  # fadd
    lm_c.emit(0xAE)  # freturn
    lmm.add_method(
        lmm.ACC_PUBLIC, "boostGamma", "(F)F", lm_c, max_stack=4, max_locals=3,
        annotations=[(
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
            [
                ("method", ("[", [("s", "extract")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "RETURN"))]))])),
            ],
        )],
    )
    classes[f"{lm_mixin}.class"] = lmm.to_bytes()

    # 8. @Mixin(DebugScreenOverlay) @Inject(method="extractRenderState") -> debugHudRender + GuiGraphicsExtractor.text
    dbg_mixin = "com/example/selfcheck/mixin/DebugHud263Mixin"
    dbm = JvmClassBuilder(dbg_mixin)
    dbm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/gui/components/DebugScreenOverlay;")]))],
    )
    dbm.add_field(dbm.ACC_PUBLIC | dbm.ACC_STATIC, "debugHits", "I")
    dbm.add_default_init()
    dbg_c = CodeBuilder(dbm)
    dbg_c.getstatic(dbg_mixin, "debugHits", "I")
    dbg_c.emit(0x04, 0x60)
    dbg_c.putstatic(dbg_mixin, "debugHits", "I")
    dbg_c.emit(0x2B)
    dbg_c.branch(0xC6, "dbg_done")
    dbg_c.emit(0x2B)
    dbg_c.emit(0x01)
    dbg_c.ldc(dbm.cp_string("F3-26.3"))
    dbg_c.emit(0x10, 4)
    dbg_c.emit(0x10, 18)
    dbg_c.ldc(dbm.cp_int(0xFFFFFF))
    dbg_c.invokevirtual(
        "net/minecraft/client/gui/GuiGraphicsExtractor",
        "text",
        "(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)V",
    )
    dbg_c.label("dbg_done")
    dbg_c.emit(0xB1)
    dbm.add_method(
        dbm.ACC_PUBLIC,
        "onExtractDebug",
        "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
        dbg_c, max_stack=8, max_locals=4,
        annotations=[(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            [
                ("method", ("[", [("s", "extractRenderState")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "TAIL"))]))])),
            ],
        )],
    )
    classes[f"{dbg_mixin}.class"] = dbm.to_bytes()

    # 9. @Mixin(Minecraft) @Inject(method="disconnect*") -> worldLeave (wildcard target)
    disc_mixin = "com/example/selfcheck/mixin/DisconnectWildcardMixin"
    dcm = JvmClassBuilder(disc_mixin)
    dcm.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/Minecraft;")]))],
    )
    dcm.add_field(dcm.ACC_PUBLIC | dcm.ACC_STATIC, "disconnectHits", "I")
    dcm.add_default_init()
    dc_c = CodeBuilder(dcm)
    dc_c.getstatic(disc_mixin, "disconnectHits", "I")
    dc_c.emit(0x04, 0x60)
    dc_c.putstatic(disc_mixin, "disconnectHits", "I")
    dc_c.emit(0xB1)
    dcm.add_method(
        dcm.ACC_PUBLIC, "onDisconnect", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
        dc_c, max_stack=4, max_locals=3,
        annotations=[(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            [
                ("method", ("[", [("s", "disconnect*")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))])),
            ],
        )],
    )
    classes[f"{disc_mixin}.class"] = dcm.to_bytes()

    # 10. @Mixin(Options) @Inject(method="save") -> optionsSave
    opt_mixin = "com/example/selfcheck/mixin/OptionsSaveMixin"
    om = JvmClassBuilder(opt_mixin)
    om.add_class_annotation(
        "Lorg/spongepowered/asm/mixin/Mixin;",
        [("value", ("[", [("c", "Lnet/minecraft/client/Options;")]))],
    )
    om.add_field(om.ACC_PUBLIC | om.ACC_STATIC, "saveHits", "I")
    om.add_default_init()
    om_c = CodeBuilder(om)
    om_c.getstatic(opt_mixin, "saveHits", "I")
    om_c.emit(0x04, 0x60)
    om_c.putstatic(opt_mixin, "saveHits", "I")
    om_c.emit(0xB1)
    om.add_method(
        om.ACC_PUBLIC, "onSaveOptions", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
        om_c, max_stack=4, max_locals=3,
        annotations=[(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            [
                ("method", ("[", [("s", "save")])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "TAIL"))]))])),
            ],
        )],
    )
    classes[f"{opt_mixin}.class"] = om.to_bytes()

    parsed = []
    for path, raw in classes.items():
        parsed.append(verify_classfile_binary(raw, path[:-6]))

    fabric_mod_json = {
        "schemaVersion": 1,
        "id": "selfcheck_mod",
        "version": "1.0.0",
        "name": "SelfCheck Mod",
        "description": "Synthetic Java 21 Fabric mod built by jvm_translator_selfcheck.py",
        "environment": "client",
        "entrypoints": {
            "client": ["com.example.selfcheck.SelfCheckClientMod"],
        },
        "mixins": ["selfcheck.mixins.json"],
    }
    mixins_json = {
        "required": True,
        "package": "com.example.selfcheck.mixin",
        "compatibilityLevel": "JAVA_21",
        "client": [
            "FovModifierMixin",
            "MinecraftTickInjectMixin",
            "FoodDuckMixin",
            "KeyBoolAccessorMixin",
            "DebugEntriesInvokerMixin",
            "Lightmap263Mixin",
            "DebugHud263Mixin",
            "DisconnectWildcardMixin",
            "OptionsSaveMixin",
        ],
        "injectors": {"defaultRequire": 1},
    }

    jar_buf = io.BytesIO()
    with zipfile.ZipFile(jar_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fabric_mod_json, indent=2))
        zf.writestr("selfcheck.mixins.json", json.dumps(mixins_json, indent=2))
        zf.writestr("assets/selfcheck_mod/lang/en_us.json", '{"selfcheck.title":"SelfCheck"}')
        for path, raw in classes.items():
            zf.writestr(path, raw)
    return jar_buf.getvalue(), parsed


def build_java25_regression_jar() -> tuple:
    """Build a Java 25 (classfile major 69) Multi-Release Fabric JAR exercising modern bytecode & reflection."""
    classes = {}

    # 1. ColorEnum (Java 25 enum)
    ce_cls = "com/example/j25/ColorEnum"
    ce = JvmClassBuilder(ce_cls, super_class="java/lang/Enum",
                         access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_FINAL | JvmClassBuilder.ACC_SUPER | JvmClassBuilder.ACC_ENUM,
                         major=69)
    ce.add_field(ce.ACC_PUBLIC | ce.ACC_STATIC | ce.ACC_FINAL | ce.ACC_ENUM, "RED", f"L{ce_cls};")
    ce.add_field(ce.ACC_PUBLIC | ce.ACC_STATIC | ce.ACC_FINAL | ce.ACC_ENUM, "BLUE", f"L{ce_cls};")
    ce.add_field(ce.ACC_PRIVATE | ce.ACC_STATIC | ce.ACC_FINAL | ce.ACC_SYNTHETIC, "$VALUES", f"[L{ce_cls};")
    ce_init = CodeBuilder(ce)
    ce_init.emit(0x2A, 0x2B, 0x1C)  # aload_0, aload_1, iload_2
    ce_init.invokespecial("java/lang/Enum", "<init>", "(Ljava/lang/String;I)V")
    ce_init.emit(0xB1)
    ce.add_method(ce.ACC_PRIVATE, "<init>", "(Ljava/lang/String;I)V", ce_init, max_stack=4, max_locals=3)
    ce_clinit = CodeBuilder(ce)
    ce_clinit.new_obj(ce_cls); ce_clinit.emit(0x59); ce_clinit.ldc(ce.cp_string("RED")); ce_clinit.emit(0x03)
    ce_clinit.invokespecial(ce_cls, "<init>", "(Ljava/lang/String;I)V")
    ce_clinit.putstatic(ce_cls, "RED", f"L{ce_cls};")
    ce_clinit.new_obj(ce_cls); ce_clinit.emit(0x59); ce_clinit.ldc(ce.cp_string("BLUE")); ce_clinit.emit(0x04)
    ce_clinit.invokespecial(ce_cls, "<init>", "(Ljava/lang/String;I)V")
    ce_clinit.putstatic(ce_cls, "BLUE", f"L{ce_cls};")
    ce_clinit.emit(0x05, 0xBD); ce_clinit.u2(ce.cp_class(ce_cls))  # iconst_2; anewarray ColorEnum
    ce_clinit.emit(0x59, 0x03); ce_clinit.getstatic(ce_cls, "RED", f"L{ce_cls};"); ce_clinit.emit(0x53)
    ce_clinit.emit(0x59, 0x04); ce_clinit.getstatic(ce_cls, "BLUE", f"L{ce_cls};"); ce_clinit.emit(0x53)
    ce_clinit.putstatic(ce_cls, "$VALUES", f"[L{ce_cls};")
    ce_clinit.emit(0xB1)
    ce.add_method(ce.ACC_STATIC, "<clinit>", "()V", ce_clinit, max_stack=5, max_locals=1)
    ce_vals = CodeBuilder(ce)
    ce_vals.getstatic(ce_cls, "$VALUES", f"[L{ce_cls};")
    ce_vals.invokevirtual(f"[L{ce_cls};", "clone", "()Ljava/lang/Object;")
    ce_vals.checkcast(f"[L{ce_cls};")
    ce_vals.emit(0xB0)
    ce.add_method(ce.ACC_PUBLIC | ce.ACC_STATIC, "values", f"()[L{ce_cls};", ce_vals, max_stack=2, max_locals=0)
    classes[ce_cls + ".class"] = ce.to_bytes()

    # 2. Java25Record (Record + NestHost + ObjectMethods.bootstrap equals/hashCode/toString)
    rec_cls = "com/example/j25/Java25Record"
    rc = JvmClassBuilder(rec_cls, super_class="java/lang/Record",
                         access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_FINAL | JvmClassBuilder.ACC_SUPER,
                         major=69)
    rc.add_field(rc.ACC_PRIVATE | rc.ACC_FINAL, "flag", "Z")
    rc.add_field(rc.ACC_PRIVATE | rc.ACC_FINAL, "score", "D")
    rc.add_field(rc.ACC_PRIVATE | rc.ACC_FINAL, "tag", "Ljava/lang/String;")
    rec_body = bytearray(struct.pack(">H", 3))
    for cname, cdesc in (("flag", "Z"), ("score", "D"), ("tag", "Ljava/lang/String;")):
        rec_body.extend(struct.pack(">HHH", rc.cp_utf8(cname), rc.cp_utf8(cdesc), 0))
    rc.add_class_attr("Record", bytes(rec_body))
    rc.add_class_attr("NestHost", struct.pack(">H", rc.cp_class("com/example/j25/Switch25Helper")))
    rc_init = CodeBuilder(rc)
    rc_init.emit(0x2A); rc_init.invokespecial("java/lang/Record", "<init>", "()V")
    rc_init.emit(0x2A, 0x1B); rc_init.putfield(rec_cls, "flag", "Z")
    rc_init.emit(0x2A, 0x28); rc_init.putfield(rec_cls, "score", "D")
    rc_init.emit(0x2A, 0x19, 0x04); rc_init.putfield(rec_cls, "tag", "Ljava/lang/String;")
    rc_init.emit(0xB1)
    rc.add_method(rc.ACC_PUBLIC, "<init>", "(ZDLjava/lang/String;)V", rc_init, max_stack=4, max_locals=5)
    om_bsm_ref = rc.cp_methodref(
        "java/lang/runtime/ObjectMethods", "bootstrap",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/TypeDescriptor;"
        "Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;"
    )
    om_bsm = rc.add_bootstrap_method(
        rc.cp_method_handle(rc.REF_invokeStatic, om_bsm_ref),
        [
            rc.cp_class(rec_cls),
            rc.cp_string("flag;score;tag"),
            rc.cp_method_handle(rc.REF_getField, rc.cp_fieldref(rec_cls, "flag", "Z")),
            rc.cp_method_handle(rc.REF_getField, rc.cp_fieldref(rec_cls, "score", "D")),
            rc.cp_method_handle(rc.REF_getField, rc.cp_fieldref(rec_cls, "tag", "Ljava/lang/String;")),
        ]
    )
    rc_eq = CodeBuilder(rc)
    rc_eq.emit(0x2A, 0x2B)
    rc_eq.invokedynamic(om_bsm, "equals", f"(L{rec_cls};Ljava/lang/Object;)Z")
    rc_eq.emit(0xAC)
    rc.add_method(rc.ACC_PUBLIC, "equals", "(Ljava/lang/Object;)Z", rc_eq, max_stack=2, max_locals=2)
    rc_hc = CodeBuilder(rc)
    rc_hc.emit(0x2A)
    rc_hc.invokedynamic(om_bsm, "hashCode", f"(L{rec_cls};)I")
    rc_hc.emit(0xAC)
    rc.add_method(rc.ACC_PUBLIC, "hashCode", "()I", rc_hc, max_stack=2, max_locals=1)
    rc_ts = CodeBuilder(rc)
    rc_ts.emit(0x2A)
    rc_ts.invokedynamic(om_bsm, "toString", f"(L{rec_cls};)Ljava/lang/String;")
    rc_ts.emit(0xB0)
    rc.add_method(rc.ACC_PUBLIC, "toString", "()Ljava/lang/String;", rc_ts, max_stack=2, max_locals=1)
    classes[rec_cls + ".class"] = rc.to_bytes()

    # 3. SealedShape (PermittedSubclasses + default interface method) + AbstractShape + SealedCircle + SealedSquare
    sh_cls = "com/example/j25/SealedShape"
    ab_cls = "com/example/j25/AbstractShape"
    ci_cls = "com/example/j25/SealedCircle"
    sq_cls = "com/example/j25/SealedSquare"
    sh = JvmClassBuilder(sh_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT, major=69)
    sh.add_class_attr("PermittedSubclasses", struct.pack(">HHH", 2, sh.cp_class(ci_cls), sh.cp_class(sq_cls)))
    sh_def = CodeBuilder(sh)
    sh_def.emit(0x10, 42, 0xAC)  # bipush 42; ireturn
    sh.add_method(sh.ACC_PUBLIC, "defaultArea", "()I", sh_def, max_stack=1, max_locals=1)
    classes[sh_cls + ".class"] = sh.to_bytes()

    ab = JvmClassBuilder(ab_cls, interfaces=[sh_cls], access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_ABSTRACT | JvmClassBuilder.ACC_SUPER, major=69)
    ab.add_default_init()
    classes[ab_cls + ".class"] = ab.to_bytes()

    ci = JvmClassBuilder(ci_cls, super_class=ab_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_FINAL | JvmClassBuilder.ACC_SUPER, major=69)
    ci.add_default_init(ab_cls)
    ci_sup = CodeBuilder(ci)
    ci_sup.emit(0x2A)
    ci_sup.invokespecial(ab_cls, "defaultArea", "()I")  # JVMS 6.5 default interface method via superclass invokespecial
    ci_sup.emit(0xAC)
    ci.add_method(ci.ACC_PUBLIC, "superDefaultArea", "()I", ci_sup, max_stack=2, max_locals=1)
    classes[ci_cls + ".class"] = ci.to_bytes()

    sq = JvmClassBuilder(sq_cls, super_class=ab_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_FINAL | JvmClassBuilder.ACC_SUPER, major=69)
    sq.add_default_init(ab_cls)
    classes[sq_cls + ".class"] = sq.to_bytes()

    # 4. GenericPacket<T extends GenericPacket<T>> & SyncPacket implements GenericPacket<SyncPacket> + lambda reflection + checkcast stub
    gp_cls = "com/example/j25/GenericPacket"
    sp_cls = "com/example/j25/SyncPacket"
    gp = JvmClassBuilder(gp_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT, major=69)
    gp.set_signature(f"<T:L{gp_cls}<TT;>;>Ljava/lang/Object;")
    classes[gp_cls + ".class"] = gp.to_bytes()

    sp = JvmClassBuilder(sp_cls, interfaces=[gp_cls], major=69)
    sp.set_signature(f"Ljava/lang/Object;L{gp_cls}<L{sp_cls};>;")
    sp.add_field(sp.ACC_PUBLIC, "names", "Ljava/util/List;", signature="Ljava/util/List<Ljava/lang/String;>;")
    sp.add_default_init()
    sp_h = CodeBuilder(sp); sp_h.emit(0xB1)
    sp.add_method(sp.ACC_PUBLIC | sp.ACC_STATIC, "handlePacket", f"(L{sp_cls};)V", sp_h, max_stack=1, max_locals=1)
    lmf_ref = sp.cp_methodref(
        "java/lang/invoke/LambdaMetafactory", "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
        "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;"
    )
    sp_lbm = sp.add_bootstrap_method(
        sp.cp_method_handle(sp.REF_invokeStatic, lmf_ref),
        [
            sp.cp_method_type("(Ljava/lang/Object;)V"),
            sp.cp_method_handle(sp.REF_invokeStatic, sp.cp_methodref(sp_cls, "handlePacket", f"(L{sp_cls};)V")),
            sp.cp_method_type(f"(L{sp_cls};)V"),
        ]
    )
    sp_ml = CodeBuilder(sp)
    sp_ml.invokedynamic(sp_lbm, "accept", "()Ljava/util/function/Consumer;")
    sp_ml.emit(0xB0)
    sp.add_method(sp.ACC_PUBLIC | sp.ACC_STATIC, "makeListener", "()Ljava/util/function/Consumer;", sp_ml, max_stack=2, max_locals=0)
    sp_csq = CodeBuilder(sp); sp_csq.emit(0x2A); sp_csq.checkcast(sq_cls); sp_csq.emit(0xB0)
    sp.add_method(sp.ACC_PUBLIC | sp.ACC_STATIC, "castToSquare", f"(Ljava/lang/Object;)L{sq_cls};", sp_csq, max_stack=1, max_locals=1)
    sp_cst = CodeBuilder(sp); sp_cst.emit(0x2A); sp_cst.checkcast("com/example/j25/MissingStubIface"); sp_cst.emit(0xB0)
    sp.add_method(sp.ACC_PUBLIC | sp.ACC_STATIC, "castToStubIface", "(Ljava/lang/Object;)Lcom/example/j25/MissingStubIface;", sp_cst, max_stack=1, max_locals=1)
    classes[sp_cls + ".class"] = sp.to_bytes()

    sub_stub_cls = "com/example/j25/SubOfUnknownStub"
    ss = JvmClassBuilder(sub_stub_cls, super_class="com/example/j25/MissingStubBase", major=69)
    ss.add_default_init("com/example/j25/MissingStubBase")
    classes[sub_stub_cls + ".class"] = ss.to_bytes()

    # 5. Switch25Helper (SwitchBootstraps.typeSwitch w/ String, Integer, Class, CONSTANT_Dynamic EnumDesc + enumSwitch + NestMembers + IC test)
    sw_cls = "com/example/j25/Switch25Helper"
    sw = JvmClassBuilder(sw_cls, major=69)
    sw.add_class_attr("NestMembers", struct.pack(">HH", 1, sw.cp_class(rec_cls)))
    sw.add_default_init()
    cb_invoke_ref = sw.cp_methodref(
        "java/lang/invoke/ConstantBootstraps", "invoke",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;[Ljava/lang/Object;)Ljava/lang/Object;"
    )
    cb_invoke_mh = sw.cp_method_handle(sw.REF_invokeStatic, cb_invoke_ref)
    cd_of_ref = sw.cp_iface_methodref("java/lang/constant/ClassDesc", "ofDescriptor", "(Ljava/lang/String;)Ljava/lang/constant/ClassDesc;")
    cd_bsm = sw.add_bootstrap_method(cb_invoke_mh, [sw.cp_method_handle(sw.REF_invokeStatic, cd_of_ref), sw.cp_string(f"L{ce_cls};")])
    cd_condy = sw.cp_dynamic(cd_bsm, "_", "Ljava/lang/constant/ClassDesc;")
    ed_of_ref = sw.cp_methodref("java/lang/Enum$EnumDesc", "of", "(Ljava/lang/constant/ClassDesc;Ljava/lang/String;)Ljava/lang/Enum$EnumDesc;")
    ed_bsm = sw.add_bootstrap_method(cb_invoke_mh, [sw.cp_method_handle(sw.REF_invokeStatic, ed_of_ref), cd_condy, sw.cp_string("RED")])
    ed_condy = sw.cp_dynamic(ed_bsm, "_", "Ljava/lang/Enum$EnumDesc;")
    ts_ref = sw.cp_methodref(
        "java/lang/runtime/SwitchBootstraps", "typeSwitch",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;"
    )
    ts_bsm = sw.add_bootstrap_method(
        sw.cp_method_handle(sw.REF_invokeStatic, ts_ref),
        [sw.cp_string("alpha"), sw.cp_int(42), sw.cp_class(ci_cls), sw.cp_class(sq_cls), ed_condy]
    )
    sw_cl = CodeBuilder(sw)
    sw_cl.emit(0x2A, 0x03)  # aload_0, iconst_0
    sw_cl.invokedynamic(ts_bsm, "typeSwitch", "(Ljava/lang/Object;I)I")
    sw_cl.emit(0xAC)
    sw.add_method(sw.ACC_PUBLIC | sw.ACC_STATIC, "classify", "(Ljava/lang/Object;)I", sw_cl, max_stack=2, max_locals=1)

    es_ref = sw.cp_methodref(
        "java/lang/runtime/SwitchBootstraps", "enumSwitch",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;"
    )
    es_bsm = sw.add_bootstrap_method(
        sw.cp_method_handle(sw.REF_invokeStatic, es_ref),
        [sw.cp_string("RED"), sw.cp_string("BLUE")]
    )
    sw_en = CodeBuilder(sw)
    sw_en.emit(0x2A, 0x03)
    sw_en.invokedynamic(es_bsm, "enumSwitch", f"(L{ce_cls};I)I")
    sw_en.emit(0xAC)
    sw.add_method(sw.ACC_PUBLIC | sw.ACC_STATIC, "switchEnum", f"(L{ce_cls};)I", sw_en, max_stack=2, max_locals=1)

    sw_add = CodeBuilder(sw); sw_add.emit(0x1A, 0x1B, 0x60, 0xAC)  # iload_0; iload_1; iadd; ireturn
    sw.add_method(sw.ACC_PUBLIC | sw.ACC_STATIC, "addTwo", "(II)I", sw_add, max_stack=2, max_locals=2)
    sw_call = CodeBuilder(sw); sw_call.emit(0x1A, 0x1B); sw_call.invokestatic(sw_cls, "addTwo", "(II)I"); sw_call.emit(0xAC)
    sw.add_method(sw.ACC_PUBLIC | sw.ACC_STATIC, "callAddTwo", "(II)I", sw_call, max_stack=2, max_locals=2)
    classes[sw_cls + ".class"] = sw.to_bytes()

    # 6. Multi-Release JAR class (base returns 8, META-INF/versions/21 returns 21)
    mr_cls = "com/example/j25/MrVersion"
    mr8 = JvmClassBuilder(mr_cls, major=65)
    mr8_m = CodeBuilder(mr8); mr8_m.emit(0x10, 8, 0xAC)
    mr8.add_method(mr8.ACC_PUBLIC | mr8.ACC_STATIC, "getVersion", "()I", mr8_m, max_stack=1, max_locals=0)
    mr21 = JvmClassBuilder(mr_cls, major=69)
    mr21_m = CodeBuilder(mr21); mr21_m.emit(0x10, 21, 0xAC)
    mr21.add_method(mr21.ACC_PUBLIC | mr21.ACC_STATIC, "getVersion", "()I", mr21_m, max_stack=1, max_locals=0)
    mr8_bytes = mr8.to_bytes()
    mr21_bytes = mr21.to_bytes()

    parsed = []
    for path, raw in classes.items():
        parsed.append(verify_classfile_binary(raw, path[:-6]))
    parsed.append(verify_classfile_binary(mr8_bytes, mr_cls))
    parsed.append(verify_classfile_binary(mr21_bytes, mr_cls))

    fmj = {
        "schemaVersion": 1,
        "id": "java25_reg",
        "version": "1.0.0",
        "name": "Java 25 Translator Regression Fixture",
    }
    jar_buf = io.BytesIO()
    with zipfile.ZipFile(jar_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fmj))
        zf.writestr("assets/java25_reg/lang/en_us.json", '{"java25_reg.ok":"yes"}')
        zf.writestr("assets/java25_reg/textures/icon.png", b"\x89PNG\r\n\x1a\n" + b"\x00" * 32)
        for path, raw in classes.items():
            zf.writestr(path, raw)
        zf.writestr(mr_cls + ".class", mr8_bytes)
        zf.writestr("META-INF/versions/21/" + mr_cls + ".class", mr21_bytes)
    return jar_buf.getvalue(), parsed

def build_mixin_087_extras_jar() -> tuple:
    """Build a synthetic Java 21 Fabric JAR exercising Mixin 0.8.7 + MixinExtras 0.5.0 end-to-end."""
    classes = {}

    # 1. Target class: com/example/mx/CalcTarget
    tgt_cls = "com/example/mx/CalcTarget"
    tgt = JvmClassBuilder(tgt_cls)
    tgt.add_field(tgt.ACC_PUBLIC | tgt.ACC_STATIC, "sideEffectHits", "I")
    tgt.add_default_init()
    # int helper(int v) { return v * 2; }
    c_h = CodeBuilder(tgt)
    c_h.emit(0x1B, 0x05, 0x68, 0xAC)  # iload_1; iconst_2; imul; ireturn
    tgt.add_method(tgt.ACC_PUBLIC, "helper", "(I)I", c_h, max_stack=2, max_locals=2)
    # void sideEffect(int v) { sideEffectHits += v; }
    c_se = CodeBuilder(tgt)
    c_se.getstatic(tgt_cls, "sideEffectHits", "I")
    c_se.emit(0x1B, 0x60)  # iload_1; iadd
    c_se.putstatic(tgt_cls, "sideEffectHits", "I")
    c_se.emit(0xB1)
    tgt.add_method(tgt.ACC_PUBLIC, "sideEffect", "(I)V", c_se, max_stack=2, max_locals=2)
    # int compute(int x) { return this.helper(x) + 10; }
    c_cmp = CodeBuilder(tgt)
    c_cmp.emit(0x2A, 0x1B)  # aload_0; iload_1
    c_cmp.invokevirtual(tgt_cls, "helper", "(I)I")
    c_cmp.emit(0x10, 10, 0x60, 0xAC)  # bipush 10; iadd; ireturn
    tgt.add_method(tgt.ACC_PUBLIC, "compute", "(I)I", c_cmp, max_stack=3, max_locals=2)
    # int gated(int x) { this.sideEffect(x); return x; }
    c_gt = CodeBuilder(tgt)
    c_gt.emit(0x2A, 0x1B)
    c_gt.invokevirtual(tgt_cls, "sideEffect", "(I)V")
    c_gt.emit(0x1B, 0xAC)
    tgt.add_method(tgt.ACC_PUBLIC, "gated", "(I)I", c_gt, max_stack=2, max_locals=2)
    # int constantMath(int x) { return x + 7; }
    c_cm = CodeBuilder(tgt)
    c_cm.emit(0x1B, 0x10, 7, 0x60, 0xAC)  # iload_1; bipush 7; iadd; ireturn
    tgt.add_method(tgt.ACC_PUBLIC, "constantMath", "(I)I", c_cm, max_stack=2, max_locals=2)
    classes[tgt_cls + ".class"] = tgt.to_bytes()

    # 2. Interface to attach via @Implements: com/example/mx/TaggedApi
    api_cls = "com/example/mx/TaggedApi"
    api = JvmClassBuilder(api_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT)
    api.add_method(api.ACC_PUBLIC | api.ACC_ABSTRACT, "getTag", "()I", None)
    classes[api_cls + ".class"] = api.to_bytes()

    # 3. IMixinConfigPlugin: com/example/mx/TestPlugin
    plg_cls = "com/example/mx/TestPlugin"
    plg = JvmClassBuilder(plg_cls, interfaces=["org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin"])
    plg.add_field(plg.ACC_PUBLIC | plg.ACC_STATIC, "onLoadPkg", "Ljava/lang/String;")
    plg.add_default_init()
    c_ol = CodeBuilder(plg)
    c_ol.emit(0x2B)  # aload_1
    c_ol.putstatic(plg_cls, "onLoadPkg", "Ljava/lang/String;")
    c_ol.emit(0xB1)
    plg.add_method(plg.ACC_PUBLIC, "onLoad", "(Ljava/lang/String;)V", c_ol, max_stack=2, max_locals=2)
    # boolean shouldApplyMixin(String target, String mixin) { return !mixin.endsWith("BlockedMixin"); }
    c_sa = CodeBuilder(plg)
    c_sa.emit(0x2C)  # aload_2
    c_sa.ldc(plg.cp_string("BlockedMixin"))
    c_sa.invokevirtual("java/lang/String", "endsWith", "(Ljava/lang/String;)Z")
    c_sa.branch(0x99, "allow_mx")  # ifeq allow_mx
    c_sa.emit(0x03, 0xAC)  # iconst_0; ireturn
    c_sa.label("allow_mx")
    c_sa.emit(0x04, 0xAC)  # iconst_1; ireturn
    plg.add_method(plg.ACC_PUBLIC, "shouldApplyMixin", "(Ljava/lang/String;Ljava/lang/String;)Z", c_sa, max_stack=3, max_locals=3)
    classes[plg_cls + ".class"] = plg.to_bytes()

    # 4. Main Mixin class: com/example/mx/mixin/CalcMixin
    mx_cls = "com/example/mx/mixin/CalcMixin"
    mx = JvmClassBuilder(mx_cls)
    mx.add_field(mx.ACC_PUBLIC | mx.ACC_STATIC, "headHits", "I")
    mx.add_default_init()
    mx.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
        ("value", ("[", [("c", f"L{tgt_cls};")]))
    ])
    mx.add_class_annotation("Lorg/spongepowered/asm/mixin/Implements;", [
        ("value", ("[", [("@", ("Lorg/spongepowered/asm/mixin/Interface;", [
            ("iface", ("c", f"L{api_cls};")),
            ("prefix", ("s", "mx$"))
        ]))]))
    ])
    # @Inject(method = "compute", at = @At("HEAD"))
    c_inj = CodeBuilder(mx)
    c_inj.getstatic(mx_cls, "headHits", "I")
    c_inj.emit(0x04, 0x60)
    c_inj.putstatic(mx_cls, "headHits", "I")
    c_inj.emit(0xB1)
    mx.add_method(mx.ACC_PRIVATE, "onComputeHead", "(ILorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", c_inj,
                  max_stack=2, max_locals=3, annotations=[
        ("Lorg/spongepowered/asm/mixin/injection/Inject;", [
            ("method", ("[", [("s", "compute")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
        ])
    ])
    # @WrapOperation(method = "compute", at = @At(value = "INVOKE", target = "Lcom/example/mx/CalcTarget;helper(I)I"))
    # int wrapHelper(CalcTarget instance, int v, Operation<Integer> orig) { return orig.call(new Object[]{instance, Integer.valueOf(v)}).intValue() + 1; }
    c_wo = CodeBuilder(mx)
    c_wo.emit(0x2D)  # aload_3 (Operation)
    c_wo.emit(0x05)  # iconst_2
    c_wo.anewarray("java/lang/Object")
    c_wo.emit(0x59, 0x03, 0x2B, 0x53)  # dup; iconst_0; aload_1; aastore
    c_wo.emit(0x59, 0x04, 0x1C)        # dup; iconst_1; iload_2
    c_wo.invokestatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
    c_wo.emit(0x53)                    # aastore
    c_wo.invokeinterface("com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call", "([Ljava/lang/Object;)Ljava/lang/Object;", 2)
    c_wo.checkcast("java/lang/Integer")
    c_wo.invokevirtual("java/lang/Integer", "intValue", "()I")
    c_wo.emit(0x04, 0x60, 0xAC)  # iconst_1; iadd; ireturn
    mx.add_method(mx.ACC_PRIVATE, "wrapHelper", f"(L{tgt_cls};ILcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)I", c_wo,
                  max_stack=6, max_locals=4, annotations=[
        ("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", [
            ("method", ("[", [("s", "compute")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [
                ("value", ("s", "INVOKE")),
                ("target", ("s", f"L{tgt_cls};helper(I)I"))
            ]))]))
        ])
    ])
    # @ModifyReturnValue(method = "compute", at = @At("RETURN")) -> original * 3
    c_mrv = CodeBuilder(mx)
    c_mrv.emit(0x1B, 0x06, 0x68, 0xAC)  # iload_1; iconst_3; imul; ireturn
    mx.add_method(mx.ACC_PRIVATE, "tripleCompute", "(I)I", c_mrv, max_stack=2, max_locals=2, annotations=[
        ("Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;", [
            ("method", ("[", [("s", "compute")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "RETURN"))]))]))
        ])
    ])
    # @ModifyConstant(method = "constantMath", constant = @Constant(intValue = 7)) -> 100
    c_mc = CodeBuilder(mx)
    c_mc.emit(0x10, 100, 0xAC)  # bipush 100; ireturn
    mx.add_method(mx.ACC_PRIVATE, "replaceConst", "(I)I", c_mc, max_stack=2, max_locals=2, annotations=[
        ("Lorg/spongepowered/asm/mixin/injection/ModifyConstant;", [
            ("method", ("[", [("s", "constantMath")])),
            ("constant", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/Constant;", [("intValue", ("I", 7))]))]))
        ])
    ])
    # @WrapWithCondition(method = "gated", at = @At(value = "INVOKE", target = "Lcom/example/mx/CalcTarget;sideEffect(I)V")) -> false
    c_wwc = CodeBuilder(mx)
    c_wwc.emit(0x03, 0xAC)  # iconst_0; ireturn
    mx.add_method(mx.ACC_PRIVATE, "blockSideEffect", f"(L{tgt_cls};I)Z", c_wwc, max_stack=2, max_locals=3, annotations=[
        ("Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;", [
            ("method", ("[", [("s", "gated")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [
                ("value", ("s", "INVOKE")),
                ("target", ("s", f"L{tgt_cls};sideEffect(I)V"))
            ]))]))
        ])
    ])
    # @Implements prefixed method: public int mx$getTag() { return 777; }
    c_tag = CodeBuilder(mx)
    c_tag.ldc(mx.cp_int(777))
    c_tag.emit(0xAC)
    mx.add_method(mx.ACC_PUBLIC, "mx$getTag", "()I", c_tag, max_stack=2, max_locals=1)
    classes[mx_cls + ".class"] = mx.to_bytes()

    # 5. BlockedMixin (rejected by TestPlugin.shouldApplyMixin)
    blk_cls = "com/example/mx/mixin/BlockedMixin"
    blk = JvmClassBuilder(blk_cls)
    blk.add_field(blk.ACC_PUBLIC | blk.ACC_STATIC, "blockedHits", "I")
    blk.add_default_init()
    blk.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
        ("value", ("[", [("c", f"L{tgt_cls};")]))
    ])
    c_bh = CodeBuilder(blk)
    c_bh.getstatic(blk_cls, "blockedHits", "I")
    c_bh.emit(0x04, 0x60)
    c_bh.putstatic(blk_cls, "blockedHits", "I")
    c_bh.emit(0xB1)
    blk.add_method(blk.ACC_PRIVATE, "neverRun", "(ILorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", c_bh,
                   max_stack=2, max_locals=3, annotations=[
        ("Lorg/spongepowered/asm/mixin/injection/Inject;", [
            ("method", ("[", [("s", "compute")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
        ])
    ])
    classes[blk_cls + ".class"] = blk.to_bytes()

    # 6. PseudoMixin (@Pseudo targeting non-existent mod class — must skip with 0 unsupported)
    ps_cls = "com/example/mx/mixin/PseudoMissingMixin"
    ps = JvmClassBuilder(ps_cls)
    ps.add_default_init()
    ps.add_class_annotation("Lorg/spongepowered/asm/mixin/Pseudo;", [])
    ps.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
        ("targets", ("[", [("s", "com.nonexistent.AbsentOptionalMod")]))
    ])
    c_ps = CodeBuilder(ps); c_ps.emit(0xB1)
    ps.add_method(ps.ACC_PRIVATE, "onAbsent", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", c_ps,
                  max_stack=1, max_locals=2, annotations=[
        ("Lorg/spongepowered/asm/mixin/injection/Inject;", [
            ("method", ("[", [("s", "run")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
        ])
    ])
    classes[ps_cls + ".class"] = ps.to_bytes()

    # 7. RestrictedMixin (@Restriction requiring absent mod — must skip with 0 unsupported)
    rs_cls = "com/example/mx/mixin/RestrictedMixin"
    rs = JvmClassBuilder(rs_cls)
    rs.add_default_init()
    rs.add_class_annotation("Lme/fallenbreath/conditionalmixin/api/annotation/Restriction;", [
        ("require", ("[", [("@", ("Lme/fallenbreath/conditionalmixin/api/annotation/Condition;", [
            ("value", ("s", "definitely_absent_mod_xyz"))
        ]))]))
    ])
    rs.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
        ("value", ("[", [("c", f"L{tgt_cls};")]))
    ])
    c_rs = CodeBuilder(rs); c_rs.emit(0xB1)
    rs.add_method(rs.ACC_PRIVATE, "onRestricted", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", c_rs,
                  max_stack=1, max_locals=2, annotations=[
        ("Lorg/spongepowered/asm/mixin/injection/Inject;", [
            ("method", ("[", [("s", "compute")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
        ])
    ])
    classes[rs_cls + ".class"] = rs.to_bytes()

    parsed = [verify_classfile_binary(raw, path[:-6]) for path, raw in classes.items()]
    fmj = {
        "schemaVersion": 1,
        "id": "mixin_full_test",
        "version": "1.0.0",
        "name": "Mixin 0.8.7 & MixinExtras 0.5.0 Test Fixture",
        "mixins": ["mixin_full.mixins.json"],
    }
    mcfg = {
        "required": True,
        "package": "com.example.mx.mixin",
        "plugin": "com.example.mx.TestPlugin",
        "mixins": ["CalcMixin", "BlockedMixin", "PseudoMissingMixin", "RestrictedMixin"],
    }
    jar_buf = io.BytesIO()
    with zipfile.ZipFile(jar_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fmj))
        zf.writestr("mixin_full.mixins.json", json.dumps(mcfg))
        for path, raw in classes.items():
            zf.writestr(path, raw)
    return jar_buf.getvalue(), parsed

def build_mixin_collision_jar() -> bytes:
    """Build a minimal 2-mixin JAR reproducing unrelated subclass handler name collision (Player.tick vs LocalPlayer.respawn both named onTickStart)."""
    cb_desc = "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"
    classes = {}
    for cls_name, target_cls, target_method, counter_name in (
        ("com/example/sc8/SupMixin", "Lnet/minecraft/world/entity/player/Player;", "tick", "supHits"),
        ("com/example/sc8/SubMixin", "Lnet/minecraft/client/player/LocalPlayer;", "respawn", "subHits"),
    ):
        b = JvmClassBuilder(cls_name)
        b.add_field(b.ACC_PUBLIC | b.ACC_STATIC, counter_name, "I")
        b.add_default_init()
        b.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
            ("value", ("[", [("c", target_cls)]))
        ])
        c = CodeBuilder(b)
        c.getstatic(cls_name, counter_name, "I")
        c.emit(0x04, 0x60)  # iconst_1; iadd
        c.putstatic(cls_name, counter_name, "I")
        c.emit(0xB1)
        b.add_method(
            b.ACC_PUBLIC, "onTickStart", cb_desc, c, max_stack=2, max_locals=2,
            annotations=[("Lorg/spongepowered/asm/mixin/injection/Inject;", [
                ("method", ("[", [("s", target_method)])),
                ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
            ])]
        )
        classes[cls_name + ".class"] = b.to_bytes()
    fmj = {"schemaVersion": 1, "id": "sc8_coll", "version": "1.0.0", "name": "SC8 Collision", "mixins": ["sc8_coll.mixins.json"]}
    mcfg = {"required": True, "package": "com.example.sc8", "client": ["SupMixin", "SubMixin"]}
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fmj))
        zf.writestr("sc8_coll.mixins.json", json.dumps(mcfg))
        for p, raw in classes.items():
            zf.writestr(p, raw)
    return buf.getvalue()

def build_native3d_shader_jar() -> bytes:
    """Build a minimal synthetic native-3D-shader Fabric JAR (2 GLSL shaders + @Mixin(LevelRenderer) + throwing entrypoint) to verify early pre-entrypoint unsupported_3d short-circuit."""
    classes = {}
    ep_cls = "com/example/sc9/BoomClientMod"
    ep = JvmClassBuilder(ep_cls, interfaces=["net/fabricmc/api/ClientModInitializer"])
    ep.add_default_init()
    c_ep = CodeBuilder(ep)
    c_ep.new_obj("java/lang/RuntimeException")
    c_ep.emit(0x59)
    c_ep.ldc(ep.cp_string("SHOULD_NOT_RUN_3D_ENTRYPOINT"))
    c_ep.invokespecial("java/lang/RuntimeException", "<init>", "(Ljava/lang/String;)V")
    c_ep.emit(0xBF)  # athrow
    ep.add_method(ep.ACC_PUBLIC, "onInitializeClient", "()V", c_ep, max_stack=3, max_locals=1)
    classes[ep_cls + ".class"] = ep.to_bytes()

    mx_cls = "com/example/sc9/mixin/FakeLevelRendererMixin"
    mx = JvmClassBuilder(mx_cls)
    mx.add_default_init()
    mx.add_class_annotation("Lorg/spongepowered/asm/mixin/Mixin;", [
        ("value", ("[", [("c", "Lnet/minecraft/client/renderer/LevelRenderer;")]))
    ])
    c_mx = CodeBuilder(mx)
    c_mx.emit(0xB1)
    mx.add_method(
        mx.ACC_PUBLIC, "onRenderLevel", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
        c_mx, max_stack=1, max_locals=2,
        annotations=[("Lorg/spongepowered/asm/mixin/injection/Inject;", [
            ("method", ("[", [("s", "renderLevel")])),
            ("at", ("[", [("@", ("Lorg/spongepowered/asm/mixin/injection/At;", [("value", ("s", "HEAD"))]))]))
        ])]
    )
    classes[mx_cls + ".class"] = mx.to_bytes()

    fmj = {
        "schemaVersion": 1, "id": "sc9_native3d", "version": "1.0.0", "name": "SC9 Native 3D Shader Test",
        "entrypoints": {"client": ["com.example.sc9.BoomClientMod"]},
        "mixins": ["sc9_native3d.mixins.json"],
    }
    mcfg = {"required": True, "package": "com.example.sc9.mixin", "client": ["FakeLevelRendererMixin"]}
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fmj))
        zf.writestr("sc9_native3d.mixins.json", json.dumps(mcfg))
        zf.writestr("assets/sc9_native3d/shaders/lod.vert", "#version 330 core\nvoid main(){gl_Position=vec4(0.0);}\n")
        zf.writestr("assets/sc9_native3d/shaders/lod.frag", "#version 330 core\nout vec4 c;void main(){c=vec4(1.0);}\n")
        for p, raw in classes.items():
            zf.writestr(p, raw)
    return buf.getvalue()

def build_shared_jij_pair() -> tuple:
    """Build two outer Fabric JARs bundling the same nested JiJ library (shared_lib) to verify cross-mod JiJ entrypoint deduplication and ref-counted unload cleanup."""
    lib_cls = "com/example/sc9/SharedLibInit"
    lb = JvmClassBuilder(lib_cls, interfaces=["net/fabricmc/api/ClientModInitializer"])
    lb.add_field(lb.ACC_PUBLIC | lb.ACC_STATIC, "initCount", "I")
    lb.add_default_init()
    lc = CodeBuilder(lb)
    lc.getstatic(lib_cls, "initCount", "I")
    lc.emit(0x04, 0x60)
    lc.putstatic(lib_cls, "initCount", "I")
    lc.emit(0xB1)
    lb.add_method(lb.ACC_PUBLIC, "onInitializeClient", "()V", lc, max_stack=2, max_locals=1)
    lib_fmj = {
        "schemaVersion": 1, "id": "sc9_shared_lib", "version": "1.0.0", "name": "SC9 Shared Lib",
        "entrypoints": {"client": ["com.example.sc9.SharedLibInit"]},
    }
    lib_buf = io.BytesIO()
    with zipfile.ZipFile(lib_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(lib_fmj))
        zf.writestr(lib_cls + ".class", lb.to_bytes())
    lib_bytes = lib_buf.getvalue()

    outs = []
    for suffix in ("a", "b"):
        outer_fmj = {
            "schemaVersion": 1, "id": f"sc9_outer_{suffix}", "version": "1.0.0", "name": f"SC9 Outer {suffix.upper()}",
            "jars": [{"file": "META-INF/jars/sc9_shared_lib-1.0.0.jar"}],
        }
        obuf = io.BytesIO()
        with zipfile.ZipFile(obuf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("fabric.mod.json", json.dumps(outer_fmj))
            zf.writestr("META-INF/jars/sc9_shared_lib-1.0.0.jar", lib_bytes)
        outs.append(obuf.getvalue())
    return outs[0], outs[1]

def build_phase5_fidelity_jar() -> bytes:
    """Build a compact synthetic Java 21 JAR verifying Phase-5 cooperative BG threads, MethodHandle.invokeExact unboxing, aastore ArrayStoreException, and fallbackOnly override."""
    w_cls = "com/example/sc12/Phase5Probe"
    wb = JvmClassBuilder(w_cls, interfaces=["java/lang/Runnable"])
    wb.add_field(wb.ACC_PUBLIC | wb.ACC_STATIC, "steps", "I")
    wb.add_default_init()
    # public void run() { while (steps < 5) { steps++; Thread.sleep(10L); } }
    rc = CodeBuilder(wb)
    rc.label("loop")
    rc.getstatic(w_cls, "steps", "I")
    rc.emit(0x08)  # iconst_5
    rc.branch(0xA2, "done")  # if_icmpge done
    rc.getstatic(w_cls, "steps", "I")
    rc.emit(0x04, 0x60)  # iconst_1; iadd
    rc.putstatic(w_cls, "steps", "I")
    sleep_idx = wb.cp_long(10)
    rc.emit(0x14, (sleep_idx >> 8) & 0xFF, sleep_idx & 0xFF)  # ldc2_w 10L
    rc.invokestatic("java/lang/Thread", "sleep", "(J)V")
    rc.branch(0xA7, "loop")  # goto loop
    rc.label("done")
    rc.emit(0xB1)  # return
    wb.add_method(wb.ACC_PUBLIC, "run", "()V", rc, max_stack=4, max_locals=1)

    # public static void storeElem(Object[] arr, Object val) { arr[0] = val; }
    sc = CodeBuilder(wb)
    sc.emit(0x2A, 0x03, 0x2B, 0x53, 0xB1)  # aload_0; iconst_0; aload_1; aastore; return
    wb.add_method(wb.ACC_PUBLIC | wb.ACC_STATIC, "storeElem", "([Ljava/lang/Object;Ljava/lang/Object;)V", sc, max_stack=3, max_locals=2)

    # public static int callExactSum(MethodHandle mh, int a, int b) throws Throwable { return (int) mh.invokeExact(a, b); }
    mc = CodeBuilder(wb)
    mc.emit(0x2A, 0x1B, 0x1C)  # aload_0; iload_1; iload_2
    mc.invokevirtual("java/lang/invoke/MethodHandle", "invokeExact", "(II)I")
    mc.emit(0xAC)  # ireturn
    wb.add_method(wb.ACC_PUBLIC | wb.ACC_STATIC, "callExactSum", "(Ljava/lang/invoke/MethodHandle;II)I", mc, max_stack=3, max_locals=3)

    # Override fallbackOnly stub com/terraformersmc/modmenu/api/UpdateChecker with real bytecode
    fb_cls = "com/terraformersmc/modmenu/api/UpdateChecker"
    fb = JvmClassBuilder(fb_cls, access_flags=JvmClassBuilder.ACC_PUBLIC | JvmClassBuilder.ACC_INTERFACE | JvmClassBuilder.ACC_ABSTRACT)
    fm = CodeBuilder(fb)
    fm.emit(0x11, (555 >> 8) & 0xFF, 555 & 0xFF)  # sipush 555
    fm.emit(0xAC)  # ireturn
    fb.add_method(fb.ACC_PUBLIC | fb.ACC_STATIC, "probeMarker", "()I", fm, max_stack=1, max_locals=0)

    # Phase 6 low-end BG op-cap probe: public class SpinWorker implements Runnable { public static int spinCount; public void run() { while (spinCount < 100000) spinCount++; } }
    sw_cls = "com/example/sc12/SpinWorker"
    sw = JvmClassBuilder(sw_cls, interfaces=["java/lang/Runnable"])
    sw.add_field(sw.ACC_PUBLIC | sw.ACC_STATIC, "spinCount", "I")
    sw.add_default_init()
    swc = CodeBuilder(sw)
    swc.label("loop")
    swc.getstatic(sw_cls, "spinCount", "I")
    swc.ldc(sw.cp_int(100000))
    swc.branch(0xA2, "done")  # if_icmpge done
    swc.getstatic(sw_cls, "spinCount", "I")
    swc.emit(0x04, 0x60)  # iconst_1; iadd
    swc.putstatic(sw_cls, "spinCount", "I")
    swc.branch(0xA7, "loop")  # goto loop
    swc.label("done")
    swc.emit(0xB1)  # return
    sw.add_method(sw.ACC_PUBLIC, "run", "()V", swc, max_stack=3, max_locals=1)

    fmj = {"schemaVersion": 1, "id": "sc12_phase5", "version": "1.0.0", "name": "SC12 Phase 5 Fidelity"}
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("fabric.mod.json", json.dumps(fmj))
        zf.writestr(w_cls + ".class", wb.to_bytes())
        zf.writestr(fb_cls + ".class", fb.to_bytes())
        zf.writestr(sw_cls + ".class", sw.to_bytes())
    return buf.getvalue()

def check_wiring_and_packaging() -> list:
    report = []

    idx_a = (WASM_GC_DIR / "index.html").read_bytes()
    idx_b_path = JS_WASM_GC_DIR / "index.html"
    if idx_b_path.is_file():
        idx_b = idx_b_path.read_bytes()
        assert idx_a == idx_b, "target_teavm_263/wasm-gc/index.html and javascript-wasm-gc/index.html differ!"
        sync_note = "synced"
    else:
        sync_note = "template"
    idx_text = idx_a.decode("utf-8")

    t_tag = f'<script src="{TRANSLATOR_FILE}"></script>'
    b_tag = f'<script src="{BRIDGE_FILE}"></script>'
    t_pos = idx_text.find(t_tag)
    b_pos = idx_text.find(b_tag)
    if t_pos < 0:
        t_pos = idx_text.find(f'"{TRANSLATOR_FILE}"')
    if b_pos < 0:
        b_pos = idx_text.find(f'"{BRIDGE_FILE}"')
    assert t_pos >= 0, f"index.html missing {TRANSLATOR_FILE}"
    assert b_pos >= 0, f"index.html missing {BRIDGE_FILE}"
    assert t_pos < b_pos, (
        f"index.html must load {TRANSLATOR_FILE} before {BRIDGE_FILE}"
    )
    assert idx_text.index(f'<script src="{SHELL_FILE}"></script>') < t_pos, (
        f"index.html should load {SHELL_FILE} before {TRANSLATOR_FILE}"
    )
    report.append(f"index.html {sync_note} ({len(idx_a)} bytes) with ordered translator+bridge loading")

    sys.path.insert(0, str(SCRIPTS_DIR))
    import stage_site  # noqa: E402
    assert TRANSLATOR_FILE in stage_site.PAGE_FILES, "stage_site.PAGE_FILES missing translator"
    assert BRIDGE_FILE in stage_site.PAGE_FILES, "stage_site.PAGE_FILES missing bridge"
    staged_names = set(stage_site.PAGE_FILES) | {
        "minecraft_blobstore.js", "boot-logo.png", "favicon.png",
        "wasm-gc/classes263.wasm-runtime.js", "asset_pack.js",
    }
    for ref in re.findall(r'(?:src|href)="([^":?#]+)"', idx_text):
        assert ref in staged_names, f"index.html references '{ref}' which stage_site.py does not stage"
    for needle in ('id="boot"', "__minecraftInstallWebStore"):
        assert needle in idx_text, f"stage_site.py needle missing from index.html: {needle}"
    report.append("stage_site.py PAGE_FILES + all index.html src/href references verified")

    import make_offline  # noqa: E402
    offline_scripts = list(make_offline.PAGE_SCRIPTS) + [fname for _, fname in getattr(make_offline, "PACKED_SCRIPTS", ())]
    assert TRANSLATOR_FILE in offline_scripts, "make_offline scripts missing translator"
    assert BRIDGE_FILE in offline_scripts, "make_offline scripts missing bridge"
    assert offline_scripts.index(TRANSLATOR_FILE) < offline_scripts.index(BRIDGE_FILE), (
        "make_offline scripts must order translator before bridge"
    )
    for needle in ("floatfloat(", "_frag_output_00", "classes263.wasm-runtime.js", "minecraft-web-mesh.js",
                   TRANSLATOR_FILE, BRIDGE_FILE):
        assert needle in idx_text, f"make_offline.py needle missing from index.html: {needle}"
    report.append(
        f"make_offline.py PAGE_SCRIPTS ({len(make_offline.PAGE_SCRIPTS)} inline) + "
        f"PACKED_SCRIPTS ({len(getattr(make_offline, 'PACKED_SCRIPTS', ()))} compressed) + index needles verified"
    )

    return report

def check_singleplayer_startup():
    """Exercise the reconstructed registries and model futures when the game has been built."""
    from buildlib.tools import default_minecraft_dir

    manifest = json.loads((REPO / "patches" / "manifest.json").read_text(encoding="utf-8"))
    jar = REPO / "build" / f"client-{manifest['minecraft']['version']}-patched.jar"
    home = os.environ.get("JDK25_HOME")
    libs = Path(default_minecraft_dir()) / "libraries"
    classpath = [jar, *(libs / path for path in manifest["libraries"])]
    if not home or not all(p.is_file() for p in classpath):
        print("  [SKIP] Singleplayer JVM regression requires JDK25_HOME, the patched JAR and game libraries")
        return
    java = Path(home) / "bin" / ("java.exe" if os.name == "nt" else "java")
    source = r"""
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.server.packs.resources.PreparableReloadListener.SharedState;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import com.mojang.serialization.Lifecycle;
class Verify {
    static void registries() throws Exception {
        // Reproduce Fabric's createContents-only bootstrap in this isolated JVM.
        net.minecraft.SharedConstants.CHECK_DATA_FIXER_SCHEMA = false;
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot = Bootstrap.class.getDeclaredField("isBootstrapped");
        boot.setAccessible(true);
        boot.setBoolean(null, true);
        var create = BuiltInRegistries.class.getDeclaredMethod("createContents");
        create.setAccessible(true);
        create.invoke(null);
        var root = (MappedRegistry<?>) BuiltInRegistries.REGISTRY;
        var entities = (MappedRegistry<?>) BuiltInRegistries.ENTITY_TYPE;
        assert !root.webIsFrozen() && !entities.webIsFrozen();
        MappedRegistry.webCompleteBuiltInRegistries();
        assert root.webIsFrozen();
        for (var child : BuiltInRegistries.REGISTRY) assert ((MappedRegistry<?>) child).webIsFrozen();
        MappedRegistry.webCompleteBuiltInRegistries();
        ResourceKey<Registry<Object>> key = ResourceKey.createRegistryKey(Identifier.withDefaultNamespace("check"));
        var registry = new MappedRegistry<>(key, Lifecycle.stable());
        var lookup = registry.createRegistrationLookup();
        var kept = TagKey.create(key, Identifier.withDefaultNamespace("kept"));
        var holder = registry.register(ResourceKey.create(key, kept.location()), new Object(), net.minecraft.core.RegistrationInfo.BUILT_IN);
        registry.bindTags(Map.of(kept, List.of(holder)));
        var tags = entities.getTags().map(t -> t.key().location().getPath()).toList();
        assert tags.containsAll(List.of("can_equip_harness", "can_equip_saddle", "can_wear_horse_armor", "can_wear_nautilus_armor"));
        var empty = lookup.getOrThrow(TagKey.create(key, Identifier.withDefaultNamespace("empty")));
        assert !empty.isBound();
        assert registry.webCompleteBootstrapFreezeIfNeeded();
        assert empty.isBound() && empty.size() == 0;
        assert registry.get(kept).orElseThrow().get(0) == holder;
        assert registry.webIsFrozen() && !registry.webCompleteBootstrapFreezeIfNeeded();

        // A failed mod can abandon constructed values before Registry.register.
        var intrusive = new MappedRegistry<>(key, Lifecycle.stable(), true);
        var registered = new Object();
        var registeredHolder = intrusive.createIntrusiveHolder(registered);
        var registeredKey = ResourceKey.create(key, kept.location());
        intrusive.register(registeredKey, registered, net.minecraft.core.RegistrationInfo.BUILT_IN);
        var orphan = intrusive.createIntrusiveHolder(new Object());
        intrusive.createIntrusiveHolder(new Object());
        assert intrusive.webCompleteBootstrapFreezeIfNeeded();
        assert !orphan.isBound() && intrusive.size() == 1;
        assert intrusive.get(registeredKey).orElseThrow() == registeredHolder;
        intrusive.webSetFrozen(false);
        var secondOrphan = intrusive.createIntrusiveHolder(new Object());
        intrusive.webSetFrozen(true);
        assert intrusive.webIsFrozen() && !secondOrphan.isBound() && registeredHolder.isBound();
        assert intrusive.byId(0) == registered;

        var invalid = new MappedRegistry<>(key, Lifecycle.stable());
        invalid.createRegistrationLookup().getOrThrow(ResourceKey.create(key, kept.location()));
        try {
            invalid.webCompleteBootstrapFreezeIfNeeded();
            throw new AssertionError("Unbound values must still fail validation");
        } catch (IllegalStateException expected) {
            assert expected.getMessage().contains("Unbound values");
        }
    }

    // Keep the real reload, start and await code. Substitute a controlled bake
    // for the GPU-dependent work and publish its model set on completion.
    static void set(ModelManager manager, String field, Object value) {
        try {
            var f = ModelManager.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(manager, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static CompletableFuture<Void> reload(ModelManager model, Executor apply) {
        return model.reload(new SharedState(null), task -> { throw new AssertionError("Unexpected eager bake"); },
            CompletableFuture::completedFuture, apply);
    }

    static void expectFailure(Runnable get, Throwable cause) {
        try {
            get.run();
            throw new AssertionError("Missing model failure");
        } catch (CompletionException expected) {
            assert expected.getCause() == cause : expected;
        }
    }

    public static void main(String... args) throws Exception {
        System.setProperty("web263.lazyModels", "true");
        registries();
        var model = new ModelManager(null, null, null);
        reload(model, Runnable::run).join();
        assert model.web263Waiting();
        model.web263CancelOrAwait();
        assert model.web263Waiting();
        reload(model, Runnable::run).join();
        var started = new CountDownLatch(1);
        var applied = new CompletableFuture<Void>();
        var models = new BlockStateModelSet(Map.of(), null);
        set(model, "web263Deferred", (Supplier<CompletableFuture<Void>>) () -> {
            assert model.web263Waiting();
            try {
                model.getBlockStateModelSet();
                throw new AssertionError("Recursive getter returned before apply");
            } catch (IllegalStateException expected) {
                assert expected.getMessage().contains("Recursive");
            }
            started.countDown();
            return applied.thenRun(() -> set(model, "blockStateModelSet", models));
        });
        var getter = CompletableFuture.supplyAsync(model::getBlockStateModelSet);
        assert started.await(3, TimeUnit.SECONDS) && !getter.isDone();
        applied.complete(null);
        assert getter.get(3, TimeUnit.SECONDS) == models && !model.web263Waiting();

        var failure = new IllegalArgumentException("broken pack");
        var queued = new ArrayDeque<Runnable>();
        var request = new CountDownLatch(1);
        var replacing = new ModelManager(null, null, null) {
            @Override public void web263Start() { super.web263Start(); request.countDown(); }
        };
        reload(replacing, Runnable::run).join();
        replacing.web263CancelOrAwait();
        replacing.reload(new SharedState(null), task -> { throw failure; },
            CompletableFuture::completedFuture, queued::add);
        var waiting = CompletableFuture.runAsync(() -> expectFailure(replacing::getBlockModelSet, failure));
        assert request.await(3, TimeUnit.SECONDS) && !waiting.isDone();
        queued.remove().run();
        waiting.get(3, TimeUnit.SECONDS);

        for (boolean synchronous : new boolean[]{true, false}) {
            var failed = new ModelManager(null, null, null);
            reload(failed, Runnable::run).join();
            set(failed, "web263Deferred", (Supplier<CompletableFuture<Void>>) () -> {
                if (synchronous) throw failure;
                return CompletableFuture.failedFuture(failure);
            });
            expectFailure(failed::getBlockStateModelSet, failure);
            failed.web263CancelOrAwait();
            expectFailure(failed::getFluidStateModelSet, failure);
            expectFailure(() -> failed.getItemModel(null), failure);
            var retry = new IllegalArgumentException("retry");
            var next = failed.reload(new SharedState(null), task -> { throw retry; },
                CompletableFuture::completedFuture, Runnable::run);
            expectFailure(next::join, retry);
        }

        // Fail another listener before setup, then ignore its stale queued callback.
        var recovering = new ModelManager(null, null, null);
        var queue = new ArrayDeque<Runnable>();
        reload(recovering, queue::add);
        recovering.web263WatchReload(CompletableFuture.failedFuture(failure));
        recovering.web263CancelOrAwait();
        reload(recovering, Runnable::run).join();
        set(recovering, "web263Deferred", (Supplier<CompletableFuture<Void>>) () -> {
            set(recovering, "blockStateModelSet", models);
            return CompletableFuture.completedFuture(null);
        });
        queue.remove().run();
        assert recovering.getBlockStateModelSet() == models;
    }
}
"""
    with tempfile.TemporaryDirectory() as temp:
        fixture = Path(temp) / "Verify.java"
        fixture.write_text(source, encoding="utf-8")
        run = subprocess.run([java, "-ea", "-cp", os.pathsep.join(map(str, classpath)), fixture],
                             cwd=temp, capture_output=True, text=True, timeout=60)
        assert run.returncode == 0, run.stdout + run.stderr
    print("  [PASS] Deferred built-in registry freeze, lazy model replacement, recursion and failure recovery")

def check_css_and_java_mod_sources() -> list:
    report = []

    css_path = WASM_GC_DIR / CSS_FILE
    assert css_path.is_file(), f"Missing {css_path}"
    css_src = css_path.read_text(encoding="utf-8")
    assert "</style" not in css_src.lower(), f"{CSS_FILE} contains forbidden '</style'"
    assert "]]>" not in css_src, f"{CSS_FILE} contains forbidden ']]>'"
    for selector in ("#eagler-drop-overlay", "#eagler-mod-build-toast", "#eagler-mod-hud-canvas"):
        assert selector in css_src, f"{CSS_FILE} missing Minecraft mod UI selector: {selector}"
    report.append(f"{CSS_FILE}: offline-safe with drop overlay, build toast, and HUD canvas rules")

    for jname in ("ModJarInspector.java", "WebMods.java", "WebModsWorldBridge.java", "WebMods3DBridge.java", "ModsScreen.java"):
        jp = MODS_JAVA_DIR / jname
        assert jp.is_file(), f"Missing {jp}"

    lod_java_dir = MODS_JAVA_DIR.parent / "lod"
    lod_files = ("WebLodEngine.java", "WebLodChunkData.java", "WebLodStorage.java", "WebLodMesher.java", "WebLodRenderer.java", "WebLodMaterials.java")
    lod_srcs = {}
    for lname in lod_files:
        lp = lod_java_dir / lname
        assert lp.is_file(), f"Missing LOD engine source {lp}"
        lsrc = lp.read_text(encoding="utf-8")
        assert not re.search(r"</script", lsrc, re.I), f"{lname} contains forbidden '</script'"
        assert "<!--" not in lsrc, f"{lname} contains forbidden '<!--'"
        assert "]]>" not in lsrc, f"{lname} contains forbidden ']]>'"
        lod_srcs[lname] = lsrc
    for lod_sym in ("isEnabled(", "setEnabled(", "getLodDistanceChunks(", "setLodDistanceChunks(", "prepareFrame(", "render(", "renderOpaque(", "renderWater(", "onWorldJoin(", "onWorldLeave(", "onChunkLoad(", "adjustVanillaFog(", "isLowEndDevice(", "DISK_IO_STARVATION_FRAMES", "LevelLoadingScreen", "ProceduralRequestHook", "setProceduralRequestHook(", "acceptProceduralChunk(", "acceptProceduralBilinear3x3(", "acceptProceduralBilinear5x5(", "onChunkUnloadBeforeDrop(", "currentWorldId()", "MAX_LOD_DISTANCE_CHUNKS = 256", "isProceduralGenEnabled(", "setProceduralGenEnabled(", "resetConfigToDefaults(", "syncFromVanillaRenderDistance(", "maxRealChunksForVanilla(", "isSolidTerrainBlock(", "resolveIceBlockRgb(", "atlasRegionsDrawn", "web263GlobalMeshSeq()", "refreshNearVanillaMasks(", "dormantRegionKeys", "dormantMacroKeys", "farBuildScratch"):
        assert lod_sym in lod_srcs["WebLodEngine.java"], f"WebLodEngine.java missing {lod_sym}"
    for mat_sym in ("classifyBlockState(", "atlasTintFor(", "grainWaterTintFor(", "AtlasUvCache", "MAT_GRASS", "MAT_SAND", "MAT_RED_MUSHROOM", "MAT_SNOWY_GRASS", "MAT_SNOWY_LEAVES", "MAT_SNOWY_STONE", "MAT_BLUE_ICE", "isLeafMaterial(", "trunkMatForLeaf(", "usesStoneOnSteepCliff(", "water_still"):
        assert mat_sym in lod_srcs["WebLodMaterials.java"], f"WebLodMaterials.java missing Phase-11/11b/MultiSpan symbol: {mat_sym}"
    assert "ensureMipLevel(" in lod_srcs["WebLodChunkData.java"] and "isProcedural" in lod_srcs["WebLodChunkData.java"] and "fillFromCoarseGrid(" in lod_srcs["WebLodChunkData.java"] and "fillFromBilinear3x3(" in lod_srcs["WebLodChunkData.java"] and "fillFromBilinear5x5(" in lod_srcs["WebLodChunkData.java"] and "l4SolidY" in lod_srcs["WebLodChunkData.java"] and "l4WaterY" in lod_srcs["WebLodChunkData.java"] and "l4SubSolidBottomY" in lod_srcs["WebLodChunkData.java"] and "merge4SolidMedian(" in lod_srcs["WebLodChunkData.java"] and "solidMat" in lod_srcs["WebLodChunkData.java"] and "mip1SolidMat" in lod_srcs["WebLodChunkData.java"] and "l4SolidMat" in lod_srcs["WebLodChunkData.java"] and "MipSpans" in lod_srcs["WebLodChunkData.java"] and "compactToL4IfProcedural(" in lod_srcs["WebLodChunkData.java"] and "runMultiSpanSweep4(" in lod_srcs["WebLodChunkData.java"], "WebLodChunkData.java missing Multi-Span / lazy ensureMipLevel / bilinear / L4 fields"
    assert "maxSY * 3" not in lod_srcs["WebLodChunkData.java"], "WebLodChunkData.java must use median mip downsampling (not maxSY * 3 tower amplification)"
    assert "hasPendingDiskWork(" in lod_srcs["WebLodStorage.java"] and "isProcedural" in lod_srcs["WebLodStorage.java"] and "FORMAT_VERSION = 7" in lod_srcs["WebLodStorage.java"] and "writeByteRle" in lod_srcs["WebLodStorage.java"] and "readByteRle" in lod_srcs["WebLodStorage.java"], "WebLodStorage.java missing hasPendingDiskWork / isProcedural skip / FORMAT_VERSION = 7 / byte-RLE"
    mesher = re.sub(r"\s+", "", lod_srcs["WebLodMesher.java"])
    for chunk, water, solid in (("chunk", "waterMask|=bit", "vanillaMask|=bit"),
                                ("vChunk", "skipWater=true", "skipSolid=true")):
        mask = (f"if({chunk}!=null&&({chunk}.isEmpty()||distSq<=2||"
                f"isVanillaChunkCompiled(level,viewArea,cx,cz,{chunk}))){{")
        body = mesher.partition(mask)[2].partition("}")[0]
        assert water in body and "if(distSq<skipRadiusSq||distSq<=2){" + solid in body, (
            f"WebLodMesher.java: invalid vanilla overlap mask for {chunk}"
        )
    assert "GRAIN_UV_SCALE" in lod_srcs["WebLodMesher.java"] and "ATLAS_RING_EXTRA_DESKTOP" in lod_srcs["WebLodMesher.java"] and "MAX_ATLAS_CLIFF_TILES" in lod_srcs["WebLodMesher.java"] and "isVanillaChunkCompiled(" in lod_srcs["WebLodMesher.java"] and "CompiledSectionMesh.UNCOMPILED" in lod_srcs["WebLodMesher.java"] and "EDGE_SKIRT_DEPTH_DRY = 3" in lod_srcs["WebLodMesher.java"] and "VANILLA_BORDER_SKIRT_DEPTH_WATER = 4" in lod_srcs["WebLodMesher.java"] and "VANILLA_BORDER_SKIRT_DEPTH_DRY = 8" in lod_srcs["WebLodMesher.java"] and "rebuildMacroRegion" in lod_srcs["WebLodMesher.java"] and "emitAtlasFaceWithTrunkSplit(" in lod_srcs["WebLodMesher.java"] and "copyCellL4Overhang(" in lod_srcs["WebLodMesher.java"], "WebLodMesher.java missing Phase-11b/11c/MultiSpan/Macro-L4/#379 symbols"
    assert "lastSkippedByShaders" in lod_srcs["WebLodRenderer.java"] and "AddressMode.REPEAT" in lod_srcs["WebLodRenderer.java"] and "AtlasIds.BLOCKS" in lod_srcs["WebLodRenderer.java"], "WebLodRenderer.java missing lastSkippedByShaders / AddressMode.REPEAT / AtlasIds.BLOCKS"

    web_root_dir = MODS_JAVA_DIR.parent
    w_lifecycle_src = (web_root_dir / "WebWorkerLifecycle.java").read_text(encoding="utf-8")
    w_lod_bridge_src = (web_root_dir / "WebWorkerLodBridge.java").read_text(encoding="utf-8")
    w_lod_sampler_src = (web_root_dir / "WebWorkerLodSampler.java").read_text(encoding="utf-8")
    w_net_src = (web_root_dir / "WebWorkerNet.java").read_text(encoding="utf-8")
    w_srv_main_src = (web_root_dir / "WebServerMain.java").read_text(encoding="utf-8")
    assert "currentWorldId()" in w_lifecycle_src, "WebWorkerLifecycle.java missing currentWorldId()"
    assert "CH_LOD" in w_lod_bridge_src and "acceptProceduralChunk" in w_lod_bridge_src and "acceptProceduralBilinear3x3(" in w_lod_bridge_src and "acceptProceduralBilinear5x5(" in w_lod_bridge_src and "FLAG_HAS_MATERIALS" in w_lod_bridge_src and "FLAG_BILINEAR_3X3" in w_lod_bridge_src and "FLAG_BILINEAR_5X5" in w_lod_bridge_src and "SCRATCH_CORNER_Y_9" in w_lod_bridge_src and "SCRATCH_CORNER_Y_25" in w_lod_bridge_src and "drainPendingBatches(" in w_lod_bridge_src and "clearPendingBatches(" in w_lod_bridge_src, "WebWorkerLodBridge.java missing CH_LOD / acceptProceduralBilinear / drainPendingBatches / clearPendingBatches"
    assert "tickIdle(" in w_lod_sampler_src and "getBaseHeight(" in w_lod_sampler_src and "MAX_RADIUS_CHUNKS = 256" in w_lod_sampler_src and "WORLD_SURFACE_WG" in w_lod_sampler_src and "blendRgb256" in w_lod_sampler_src and "FLAG_HAS_MATERIALS" in w_lod_sampler_src and "FLAG_BILINEAR_3X3" in w_lod_sampler_src and "FLAG_BILINEAR_5X5" in w_lod_sampler_src and "sampleChunkBilinear3x3(" in w_lod_sampler_src and "appendBilinear3x3ToPacket(" in w_lod_sampler_src and "sampleChunkBilinear5x5(" in w_lod_sampler_src and "computeStartRing(" in w_lod_sampler_src and "computeInnerSkipRadius(" in w_lod_sampler_src and "computeDetailRing(" in w_lod_sampler_src and "isSurfaceWaterBiome(" in w_lod_sampler_src and "WebLodMaterials" in w_lod_sampler_src, "WebWorkerLodSampler.java missing Phase-8/9/10/11/11b/11c/11d symbols"
    assert "CH_LOD" in w_net_src, "WebWorkerNet.java missing CH_LOD channel"
    assert "WebWorkerLodSampler.tickIdle" in w_srv_main_src, "WebServerMain.java missing idle WebWorkerLodSampler.tickIdle"

    mji_src = (MODS_JAVA_DIR / "ModJarInspector.java").read_text(encoding="utf-8")
    assert "topoSortIndices(" in mji_src and "resolveTransitiveRequiredDepIndices" in mji_src and "canonicalDepAlias" in mji_src, "ModJarInspector.java missing topoSortIndices / resolveTransitiveRequiredDepIndices / canonicalDepAlias"
    assert not (MODS_JAVA_DIR / "LodConfigScreen.java").exists(), "Phase 10: custom LodConfigScreen.java must stay deleted (normal vanilla Render Distance slider drives LOD)"

    wm_src = (MODS_JAVA_DIR / "WebMods.java").read_text(encoding="utf-8")
    wb_src = (MODS_JAVA_DIR / "WebModsWorldBridge.java").read_text(encoding="utf-8")
    w3_src = (MODS_JAVA_DIR / "WebMods3DBridge.java").read_text(encoding="utf-8")
    ms_src = (MODS_JAVA_DIR / "ModsScreen.java").read_text(encoding="utf-8")
    assert "WebModsWorldBridge.install();" in wm_src, "WebMods.java must install WebModsWorldBridge"
    assert "WebMods3DBridge.install();" in wm_src, "WebMods.java must install WebMods3DBridge"
    for wb_sym in (
        "api.isChunkLoaded", "api.getHeight", "api.getLightAt", "api.getBlockAt",
        "api.readChunkSurface", "api.getChunkSectionBlockIds", "api.getChunkSectionMapColors",
        "api.getBlockStateMeta", "api.getChunkHeightmap", "api.getChunkLightSection",
        "api.getBiomeAt", "api.getChunkBiomes", "api.getChunkSectionBiomes",
        "api.getNearbyEntities", "api.getWorldMeta", "api.readResourceBytes",
        "api.getHitResult", "api.getActiveEffects", "api.getInventorySlots", "api.getBlockEntityInfo",
        "api.playSound", "api.spawnParticle", "api.getPlayerList", "api.getScoreboard",
        "web263ReadOnlyBytes", "web263SingleBiome", "buildTooltipMeta(",
    ):
        assert wb_sym in wb_src, f"WebModsWorldBridge.java missing {wb_sym}"
    for w3_sym in ("api.get3DCameraMatrices", "api.submit3DQuads", "api.submit3DLines", "enable3DHooksLazily("):
        assert w3_sym in w3_src, f"WebMods3DBridge.java missing {w3_sym}"
    for wm_sym in (
        "windowFocused", "isWindowActive()", "api.setCameraOverride", "api.setVirtualScreenOpen", "api.lod",
        "webGammaOverride", "hasRegisteredKeyMappings", "WebModsWorldBridge.buildTooltipMeta",
        "WebLodEngine.adjustVanillaFog", "ModJarInspector.topoSortIndices",
        "hasModConfigScreen(", "openModConfigScreen(",
        "dispatchChunkLoad", "dispatchChunkUnload", "batchDeferredJvmMods",
        "dispatchMidWorldCatchUpIfNeeded", "webGetToolHighlightTimer",
        "jsPushLiveState(", "lastSyncTickCounter", "applyEnabledChanges(", "isNativeLodMod(",
        "isNativeLodInfo(", "webChunkPreDropHook", "setAutoEnabled", "WebWorkerLodBridge.install()",
        "getInstalledRequiredDepKeys(", "setGenEnabled", "isGenEnabled",
        "web263RenderDistanceChangedHook", "web263SyncLodRenderDistance",
    ):
        assert wm_sym in wm_src, f"WebMods.java missing Phase-3/4/5/6/7/8/9/10 symbol: {wm_sym}"
    for ms_sym in (
        "WebMods.refreshJvmDiagnostics()", "HeaderAndFooterLayout", "MenuTabBar",
        "WebMods.hasModConfigScreen", "WebMods.openModConfigScreen", "WebMods.applyEnabledChanges",
        "getInstalledRequiredDepKeys",
    ):
        assert ms_sym in ms_src, f"ModsScreen.java missing vanilla UI / batch-apply / config / Phase-9/10 symbol: {ms_sym}"
    assert "WebLodConfigScreen" in ms_src and "!isLodBacked(" not in ms_src, "ModsScreen.java must open WebLodConfigScreen for native LOD mods (Distant Horizons / Bobby)"

    # Phase 5 vanilla UI & shadow pack runtime source checks
    shader_java_dir = MODS_JAVA_DIR.parent / "shaderpack"
    mps_src = (MODS_JAVA_DIR / "ModrinthProjectScreen.java").read_text(encoding="utf-8")
    mrc_src = (MODS_JAVA_DIR / "ModrinthClient.java").read_text(encoding="utf-8")
    sps_src = (shader_java_dir / "ShaderPackScreen.java").read_text(encoding="utf-8")
    sos_src = (shader_java_dir / "ShaderOptionsScreen.java").read_text(encoding="utf-8")
    sp_src = (shader_java_dir / "ShaderPacks.java").read_text(encoding="utf-8")
    su_src = (shader_java_dir / "ShaderUniforms.java").read_text(encoding="utf-8")
    pp_src = (shader_java_dir / "PackPrograms.java").read_text(encoding="utf-8")
    gt_src = (shader_java_dir / "GlslTranslator.java").read_text(encoding="utf-8")
    assert "HeaderAndFooterLayout" in mps_src and "repositionElements()" in mps_src, "ModrinthProjectScreen missing vanilla layout"
    assert "HeaderAndFooterLayout" in sps_src and "MenuTabBar" in sps_src and "icon/checkmark" in sps_src, "ShaderPackScreen missing vanilla layout/sprites"
    assert "repositionElements()" in sos_src, "ShaderOptionsScreen missing repositionElements()"
    for sp_sym in (
        "hasShadowPass(", "willRenderShadowThisFrame(", "shadowResolution(", "shadowCullDistance(",
        "shadowFrustumVersion(", "shadowFrustumSectionBounds(", "isSectionInShadowFrustum(", "mw-sp-v10",
        "isLowEndGpu(", "shadowBackgroundCompileBudget(", "notifyShadowGeometryChanged(",
        "onTagsUpdated(", "0.75F",
    ):
        assert sp_sym in sp_src, f"ShaderPacks.java missing Phase-5/6/9 shadow API: {sp_sym}"
    assert "isSectionInShadowFrustum(" in su_src and "shadowDistanceRenderMul" in su_src and "computeAdaptiveShadowInterval(" in su_src, "ShaderUniforms missing Phase-5/6 SAT/adaptive shadow frustum"
    assert "shadowCulling" in pp_src and "maxShadowDistance" in pp_src, "PackPrograms missing shadowCulling/maxShadowDistance support"
    assert "shadow2DGrad" in gt_src and "iris_midTexCoord" in gt_src and "iris_midBlock" in gt_src, "GlslTranslator missing shadow2DGrad / iris_midTexCoord / iris_midBlock"
    sbids_src = (shader_java_dir / "ShaderBlockIds.java").read_text(encoding="utf-8")
    assert "pendingTagKeys" in sbids_src and "short_grass" in sbids_src, "ShaderBlockIds.java missing Phase-9 legacy aliases / pendingTagKeys rebuild"

    # Phase 6, 7, 8 & 9 TitleScreen, Chromebook defaults, Shader/WebGPU depth & scissor, Image 4/5 & Touch fixes
    def _read_twin_or_patch(java_rel: str, patch_rel: str) -> str:
        p = REPO / java_rel
        return (p if p.is_file() else REPO / patch_rel).read_text(encoding="utf-8")

    ts_twin = _read_twin_or_patch(
        "target_teavm_263/src/main/java/net/minecraft/client/gui/screens/TitleScreen.java",
        "patches/twins/net/minecraft/client/gui/screens/TitleScreen.json",
    )
    assert "/ webcraft " not in ts_twin, "TitleScreen.java must NOT display repo version suffix '/ webcraft '"
    for cs_sym in ("CreditsScreen.authorButton", "CreditsScreen.guard", "CreditsScreen.line"):
        assert cs_sym in ts_twin, f"TitleScreen.java must preserve {cs_sym}"
    webmain_src = (MODS_JAVA_DIR.parent / "WebMain.java").read_text(encoding="utf-8")
    for entry in ("WebMain", "WebServerMain", "WebGenWorker"):
        src = (MODS_JAVA_DIR.parent / (entry + ".java")).read_text(encoding="utf-8")
        boundary = "new Minecraft(gameConfig(canvas));" if entry == "WebMain" else "Bootstrap.bootStrap();"
        assert src.split(boundary, 1)[1].lstrip().startswith("MappedRegistry.webCompleteBuiltInRegistries();"), entry
    mc = REPO / "port263/java/net/minecraft/client/Minecraft.java"
    if mc.is_file():
        level = mc.read_text(encoding="utf-8").split("public void setLevel(final ClientLevel level)", 1)[1]
        assert level.index("onWorldLoad.run()") < level.index("this.modelManager.web263Await()") < level.index("this.updateLevelInEngines(level)")
    report.append("Client and worker bootstrap guards and world model readiness")
    for wmain_sym in ("lowEndDevice()", "gpu.inFlightCount < 3", 'queryInt("maxticks", 4)', "tickDeferredWorldEvict", "animationUploadInterval"):
        assert wmain_sym in webmain_src, f"WebMain.java missing Phase-6/7/9 symbol: {wmain_sym}"
    wcbq_src = (MODS_JAVA_DIR.parent / "WebChunkBuildQueue.java").read_text(encoding="utf-8")
    assert "MAX_BUDGET_MS = 12" in wcbq_src, "WebChunkBuildQueue.java missing restored MAX_BUDGET_MS = 12"
    cl_twin = _read_twin_or_patch(
        "target_teavm_263/src/main/java/net/minecraft/client/resources/language/ClientLanguage.java",
        "patches/twins/net/minecraft/client/resources/language/ClientLanguage.json",
    )
    assert "web263DefaultDeprecated" in cl_twin and ".renamed()" in cl_twin, "ClientLanguage.java missing guarded deprecated.renamed() handling (selectWorld.allowCommands)"
    cm_twin = _read_twin_or_patch(
        "target_teavm_263/src/main/java/net/minecraft/client/renderer/texture/CubeMapTexture.java",
        "patches/twins/net/minecraft/client/renderer/texture/CubeMapTexture.json",
    )
    assert "pendingEvictForWorld" in cm_twin and "tickDeferredWorldEvict" in cm_twin, "CubeMapTexture.java missing deferred world panorama eviction"
    llt_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "multiplayer" / "LevelLoadTracker.json").read_text(encoding="utf-8")
    assert "hasExplicitFocus" in llt_patch, "LevelLoadTracker.json missing explicit chunk-cache center guard"
    srd_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "renderer" / "chunk" / "SectionRenderDispatcher.json").read_text(encoding="utf-8")
    assert "web263ResetSeq" in srd_patch, "SectionRenderDispatcher.json missing web263ResetSeq()"
    erd_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "renderer" / "entity" / "EntityRenderDispatcher.json").read_text(encoding="utf-8")
    assert "web263SkipBlobShadows" in erd_patch, "EntityRenderDispatcher.json missing web263SkipBlobShadows"
    glce_patch = (REPO / "patches" / "twins" / "com" / "mojang" / "renderpearl" / "backend" / "opengl" / "GlCommandEncoder.json").read_text(encoding="utf-8")
    assert "singleColorScratch" in glce_patch and "drawBufScratch" in glce_patch, "GlCommandEncoder.json missing zero-alloc scratch list/buffers"
    opt_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "Options.json").read_text(encoding="utf-8")
    for opt_sym in ("DynamicRenderDistanceRange", "web263SyncLodRenderDistance", "web263RenderDistanceChangedHook", "getEffectiveClientRenderDistance"):
        assert opt_sym in opt_patch, f"Options.json missing Phase-10 dynamic vanilla Render Distance slider symbol: {opt_sym}"
    isrv_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "server" / "IntegratedServer.json").read_text(encoding="utf-8")
    assert "getEffectiveClientRenderDistance" in isrv_patch, "IntegratedServer.json missing getEffectiveClientRenderDistance real-chunk cap"
    wgb_src = (REPO / "target_teavm_263" / "src" / "main" / "java" / "com" / "mojang" / "blaze3d" / "webgpu" / "WebGpuPackBridge.java").read_text(encoding="utf-8")
    for wgb_sym in ("setActivePassScissor(", "clearActivePassScissor(", "pipelineDepthWrite(", "pipelineDepthCompare(", "pipelineDepthBias(", "pipelineDepthSlope("):
        assert wgb_sym in wgb_src, f"WebGpuPackBridge.java missing Phase-7/9 bridge method: {wgb_sym}"
    wge_src = (REPO / "target_teavm_263" / "src" / "main" / "java" / "com" / "mojang" / "blaze3d" / "webgpu" / "WebGpuCommandEncoder.java").read_text(encoding="utf-8")
    assert "hasOverrideScissor" in wge_src, "WebGpuCommandEncoder.java missing hasOverrideScissor"
    wgs_src = (shader_java_dir / "WebGpuShaderPackRuntime.java").read_text(encoding="utf-8")
    for wgs_sym in ("WebGpuPackBridge.setActivePassScissor", "pipelineDepthWrite", "needsDepth1", "defaultBlend"):
        assert wgs_sym in wgs_src, f"WebGpuShaderPackRuntime.java missing Phase-7/9 symbol: {wgs_sym}"
    gp_src = (shader_java_dir / "GlslPreprocessor.java").read_text(encoding="utf-8")
    assert "withMaxShadowDistance(" in gp_src and "evalPureConstNumber(" in gp_src, "GlslPreprocessor.java missing post-macro shadow distance capping"
    idx_html_src = (WASM_GC_DIR / "index.html").read_text(encoding="utf-8")
    assert "WEAK_GPU_PIXEL_BUDGET" in idx_html_src and "__minecraftWebWeakGpuReady" in idx_html_src, "index.html missing WEAK_GPU_PIXEL_BUDGET or __minecraftWebWeakGpuReady"
    mo_src = (SCRIPTS_DIR / "make_offline.py").read_text(encoding="utf-8")
    assert "makeLazyJsSlot" in mo_src and "evalLazyJsSlot" in mo_src, "make_offline.py missing lazy JS slot loader"
    touch_src = (WASM_GC_DIR / "minecraft-web-touch.js").read_text(encoding="utf-8")
    assert not re.search(r"</script", touch_src, re.I) and "<!--" not in touch_src and "]]>" not in touch_src, "minecraft-web-touch.js contains HTML/XML hazard"
    assert 'e.pointerType !== "touch"' in touch_src and 'e.pointerType === "mouse"' in touch_src, "minecraft-web-touch.js missing touch pointerType guard / mouse auto-hide"
    # Regression guard: WebMods.onClientTick must sync live state on every new tick (never gated by frameCounter)
    tick_m = re.search(r"public static void onClientTick\(\)\s*\{(.*?)\n\t\}", wm_src, re.S)
    assert tick_m and "syncLiveState(mc);" in tick_m.group(1) and "lastSyncFrameCounter != frameCounter" not in tick_m.group(1), (
        "WebMods.onClientTick() must call syncLiveState(mc) per tick (not gated by frameCounter)"
    )
    if "Camera.webFovModifier" in wm_src:
        cam_patch = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "Camera.json").read_text(encoding="utf-8")
        assert "webFovModifier" in cam_patch, "WebMods.java references Camera.webFovModifier without Camera.json patch"
    for patch_rel, hooks in (
        ("net/minecraft/client/Minecraft.json", ("webClientTickHook",)),
        ("net/minecraft/client/KeyboardHandler.json", ("webKeyHook",)),
        ("net/minecraft/client/MouseHandler.json", ("webMouseButtonHook", "webMouseScrollHook", "webTurnSensitivityHook", "webMouseGrabHook", "webMouseReleaseHook", "webMouseMovementHook", "webTurnPlayerHook", "webVirtualScreenOpen")),
        ("net/minecraft/client/Options.json", ("webOptionsSaveHook", "webOptionsLoadHook")),
        ("net/minecraft/client/Camera.json", ("webFovModifier", "webCameraUpdateHook", "webCameraAlignHook", "webCameraOverrideHook", "webDepthFarHook")),
        ("net/minecraft/client/gui/Gui.json", ("webScreenChangeHook",)),
        ("net/minecraft/client/renderer/GameRenderer.json", ("webFrameStartHook", "webFrameEndHook", "webWorldRenderStartHook", "webWorldRenderEndHook")),
        ("net/minecraft/client/renderer/LevelRenderer.json", ("webLodPrepareHook", "webLodRenderHook")),
        ("net/minecraft/client/renderer/extract/LevelExtractor.json", ("webLevelExtractHook",)),
        ("net/minecraft/client/multiplayer/ClientPacketListener.json", ("webChatSendHook", "webCommandSendHook", "webChatReceiveHook", "webGameEventHook", "webChunkLoadHook", "webChunkUnloadHook", "webChunkPreDropHook")),
        ("net/minecraft/client/multiplayer/MultiPlayerGameMode.json", ("webBlockUseHook", "webBlockBreakHook", "webEntityInteractHook", "webItemUseHook")),
        ("net/minecraft/client/gui/GuiGraphicsExtractor.json", ("webTooltipHook",)),
    ):
        p_txt = (REPO / "patches" / "port263" / patch_rel).read_text(encoding="utf-8")
        for hk in hooks:
            assert hk in wm_src and hk in p_txt, f"Missing {hk} in WebMods.java or patches/port263/{patch_rel}"
    twin_lr_txt = (REPO / "patches" / "twins" / "net" / "minecraft" / "client" / "renderer" / "LevelRenderer.json").read_text(encoding="utf-8")
    for hk in ("webLodPrepareHook", "webLodRenderHook", "prepareShadowChunkRenders"):
        assert hk in twin_lr_txt, f"Missing {hk} in patches/twins/net/minecraft/client/renderer/LevelRenderer.json"
    twin_cs_txt = (REPO / "patches" / "twins" / "net" / "minecraft" / "client" / "renderer" / "chunk" / "ChunkSectionsToRender.json").read_text(encoding="utf-8")
    assert "setShadowSections" in twin_cs_txt and "isSectionInShadowFrustum" in twin_cs_txt, "Missing shadow frustum hooks in twins/ChunkSectionsToRender.json"
    assert "enableScissor" not in twin_cs_txt, "twins/ChunkSectionsToRender.json must NOT call FrontendRenderPass.enableScissor (causes WebGPU/WebGL2 shader crash)"
    twin_le_txt = (REPO / "patches" / "twins" / "net" / "minecraft" / "client" / "renderer" / "extract" / "LevelExtractor.json").read_text(encoding="utf-8")
    assert "isSectionInShadowFrustum" in twin_le_txt, "Missing shadow caster compile hook in twins/LevelExtractor.json"
    hud_p_txt = (REPO / "patches" / "port263" / "net" / "minecraft" / "client" / "gui" / "Hud.json").read_text(encoding="utf-8")
    assert "webGetToolHighlightTimer" in hud_p_txt, "Missing webGetToolHighlightTimer in port263/Hud.json"
    for sub_patch in (
        "patches/port263/net/minecraft/client/gui/components/SubtitleOverlay.json",
        "patches/port263/net/minecraft/client/sounds/SoundEngine.json",
        "patches/port263/net/minecraft/client/sounds/SoundManager.json",
    ):
        assert (REPO / sub_patch).is_file(), f"Missing subtitle/sound patch {sub_patch}"
    assert "WebLifecycleMsg.safePackName" not in wm_src, "WebMods.java must not call package-private WebLifecycleMsg.safePackName"
    for jname, jsrc in (
        ("WebMods.java", wm_src), ("WebModsWorldBridge.java", wb_src), ("WebMods3DBridge.java", w3_src),
        ("ModsScreen.java", ms_src), ("ModrinthProjectScreen.java", mps_src), ("ModrinthClient.java", mrc_src),
        ("ShaderPackScreen.java", sps_src), ("ShaderOptionsScreen.java", sos_src),
        ("ShaderPacks.java", sp_src), ("ShaderUniforms.java", su_src),
        ("WebWorkerLodBridge.java", w_lod_bridge_src), ("WebWorkerLodSampler.java", w_lod_sampler_src),
    ):
        assert not re.search(r"</script", jsrc, re.I), f"{jname} contains forbidden '</script'"
        assert "<!--" not in jsrc, f"{jname} contains forbidden '<!--'"
        assert "]]>" not in jsrc, f"{jname} contains forbidden ']]>'"

    # Extract every @JSBody script string from mod/modrinth/shader UI/LOD/worker Java files and check ES5 + <=31 params + zero statement-position IIFEs + XHTML safety
    from java_es5_audit import extract_jsbody_blocks
    jsbody_blocks = []
    for jname, jsrc in (
        ("WebMods.java", wm_src), ("WebModsWorldBridge.java", wb_src), ("WebMods3DBridge.java", w3_src),
        ("ModrinthClient.java", mrc_src), ("ShaderPackScreen.java", sps_src), ("ShaderPacks.java", sp_src),
        ("WebLodEngine.java", lod_srcs["WebLodEngine.java"]),
        ("WebWorkerLodBridge.java", w_lod_bridge_src), ("WebWorkerNet.java", w_net_src),
    ):
        blocks = extract_jsbody_blocks(jsrc)
        assert len(blocks) == len(re.findall(r"^\s*@JSBody\s*\(", jsrc, re.M)), f"Malformed @JSBody in {jname}"
        for block in blocks:
            pcount = len(block["params"])
            assert pcount <= 31, (
                f"@JSBody in {jname}:{block['line']} has {pcount} params; TeaVM WasmGCJSFunctions hard limit is 31"
            )
            decoded = block["script"]
            jsbody_blocks.append(decoded)
            assert not re.search(r"(?:^|[;{}])\s*\(\s*function\s*\(", decoded), (
                f"Statement-position IIFE in {jname} @JSBody: {decoded[:120]}"
            )
            assert not re.search(r"\b(?:const|let)\s+[A-Za-z_$]", decoded), (
                f"Non-ES5 const/let in {jname} @JSBody: {decoded[:120]}"
            )
            assert "Object.assign(" not in decoded, f"Non-ES5 Object.assign in {jname} @JSBody: {decoded[:120]}"
            assert ".innerHTML" not in decoded, f"XHTML-unsafe .innerHTML in {jname} @JSBody: {decoded[:120]}"
            assert "=>" not in decoded, f"Non-ES5 arrow function in {jname} @JSBody: {decoded[:120]}"
            assert "`" not in decoded, f"Non-ES5 template literal in {jname} @JSBody: {decoded[:120]}"
    assert len(jsbody_blocks) >= 126, f"Expected >=126 @JSBody methods across WebMods + WebModsWorldBridge + WebMods3DBridge, got {len(jsbody_blocks)}"

    modrinth_js = WASM_GC_DIR / "minecraft-web-modrinth.js"
    assert modrinth_js.is_file(), f"Missing {modrinth_js}"
    mr_src = modrinth_js.read_text(encoding="utf-8")
    assert not re.search(r"</script", mr_src, re.I), "minecraft-web-modrinth.js contains forbidden '</script'"
    assert "<!--" not in mr_src and "]]>" not in mr_src and ".innerHTML" not in mr_src, "minecraft-web-modrinth.js contains HTML/XHTML hazard"
    for mr_sym in ("EaglerModrinth", "inspectJarMetadata", "sortModsTopologically", "resolveInstallPlan", "resolveMissingJarDependencies"):
        assert mr_sym in mr_src, f"minecraft-web-modrinth.js missing Phase-4 dep symbol: {mr_sym}"

    engine = find_native_js_engine()
    if engine is not None:
        kind, bin_path = engine
        check_js = (
            "var bodies = " + json.dumps(jsbody_blocks) + ";\n"
            "for (var i = 0; i < bodies.length; i++) { new Function(bodies[i]); }\n"
            "console.log('JSBODY_ES5_OK:' + bodies.length);\n"
        )
        with tempfile.NamedTemporaryFile("w", suffix=".js", encoding="utf-8", delete=False) as tf:
            tf.write(check_js)
            tf_path = tf.name
        try:
            cmd = [bin_path, "--std", tf_path] if kind == "qjs" else (
                [bin_path, "run", tf_path] if kind == "deno" else [bin_path, tf_path]
            )
            proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=15)
            assert proc.returncode == 0 and f"JSBODY_ES5_OK:{len(jsbody_blocks)}" in proc.stdout, (
                f"WebMods/WebModsWorldBridge @JSBody syntax check failed:\n{proc.stdout}"
            )
        finally:
            try:
                os.unlink(tf_path)
            except OSError:
                pass
    report.append(
        f"Java mod + LOD sources verified (ModJarInspector, WebMods + WebModsWorldBridge + WebMods3DBridge with {len(jsbody_blocks)} ES5 @JSBody blocks, 5 WebLodEngine classes, ModsScreen diagnostics)"
    )
    return report

def check_js_files_and_offline_dry_run(skip_sync_check: bool = False) -> list:
    report = []
    for fname in (TRANSLATOR_FILE, BRIDGE_FILE):
        p_a = WASM_GC_DIR / fname
        p_b = JS_WASM_GC_DIR / fname
        assert p_a.is_file(), f"Missing {p_a}"
        ba = p_a.read_bytes()
        if not skip_sync_check and p_b.is_file():
            bb = p_b.read_bytes()
            assert ba == bb, f"{fname} differs between wasm-gc/ and javascript-wasm-gc/"
            sync_label = "synced"
        else:
            sync_label = "template"
        src = ba.decode("utf-8")
        res = check_js_syntax_and_safety(src, fname)
        assert not res["issues"], "JS issues:\n  " + "\n  ".join(res["issues"])
        report.append(
            f"{fname}: {sync_label} ({res['bytes']} bytes, {res['lines']} lines), HTML/XML-safe, delimiters balanced"
        )

    t_src = (WASM_GC_DIR / TRANSLATOR_FILE).read_text(encoding="utf-8")
    b_src = (WASM_GC_DIR / BRIDGE_FILE).read_text(encoding="utf-8")
    for sym in ("EaglerJvmTranslator", "MinecraftWebJvmTranslator", "unzipJar", "parseClass",
                "createRuntime", "getSharedRuntime", "loadJar", "unloadMod", "getModReport",
                "listTranslatedMods", "dispatchHook", "hasHook"):
        assert sym in t_src, f"{TRANSLATOR_FILE} missing locked API symbol: {sym}"
    for sym in ("EaglerJvmBridge", "MinecraftWebJvmBridge", "install", "attachMixins", "renderHudOverlay"):
        assert sym in b_src, f"{BRIDGE_FILE} missing locked API symbol: {sym}"

    sys.path.insert(0, str(SCRIPTS_DIR))
    import make_offline  # noqa: E402
    import minecraft_xz  # noqa: E402
    packed_map = dict(getattr(make_offline, "PACKED_SCRIPTS", ()))
    assert packed_map.get("js_translator") == TRANSLATOR_FILE, "make_offline.PACKED_SCRIPTS missing translator"
    assert packed_map.get("js_bridge") == BRIDGE_FILE, "make_offline.PACKED_SCRIPTS missing bridge"
    if (JS_WASM_GC_DIR / "boot-logo.png").is_file():
        parts = make_offline.page_parts()
    else:
        mesh_src = (WASM_GC_DIR / "minecraft-web-mesh.js").read_text(encoding="utf-8")
        mesh_src = mesh_src.replace(
            make_offline.MESH_WORKER_SPAWN,
            'new Worker(window.__minecraftWebMeshWorkerUrl || new URL("minecraft-web-mesh-worker.js", location.href))',
        )
        scripts = [
            ("minecraft_xz_loader.js", (SCRIPTS_DIR / "minecraft_xz_loader.js").read_text(encoding="utf-8")),
            ("minecraft_blobstore.js", (SCRIPTS_DIR / "minecraft_blobstore.js").read_text(encoding="utf-8")),
            ("minecraft-web-net.js", (WASM_GC_DIR / "minecraft-web-net.js").read_text(encoding="utf-8")),
            ("minecraft-web-shell.js", (WASM_GC_DIR / "minecraft-web-shell.js").read_text(encoding="utf-8")),
            ("minecraft-web-touch.js", (WASM_GC_DIR / "minecraft-web-touch.js").read_text(encoding="utf-8")),
            ("minecraft-web-mesh.js", mesh_src),
        ]
        parts = {
            "css": (WASM_GC_DIR / CSS_FILE).read_text(encoding="utf-8"),
            "scripts": scripts,
            "logo": "data:image/png;base64,iVBORw0KGgo=",
            "icon": "data:image/png;base64,iVBORw0KGgo=",
        }

    dummy_wasm_packed, _, _ = minecraft_xz.container({"wasm": b"\x00asm\x01\x00\x00\x00"}, preset=0, extreme=False)
    dummy_rest_packed, _, _ = minecraft_xz.container({
        "js_translator": t_src.encode("utf-8"),
        "js_bridge": b_src.encode("utf-8"),
        "js_mesh_worker": (WASM_GC_DIR / "minecraft-web-mesh-worker.js").read_text(encoding="utf-8").encode("utf-8"),
        "js_simd_kernels": (WASM_GC_DIR / "minecraft-web-simd-kernels.js").read_text(encoding="utf-8").encode("utf-8"),
    }, preset=0, extreme=False)
    dummy_archive = {
        "version": "26.3-selfcheck",
        "meta": {"wasmSha256": "0" * 64},
        "wasm_packed": dummy_wasm_packed,
        "rest_packed": dummy_rest_packed,
        "loader": "QUFB",
    }
    for fmt in make_offline.FORMATS:
        doc = make_offline.render(fmt, parts, dummy_archive, "silent")
        allowed_encs = ("uutf4", "uutf", "b122", "win1252") if fmt == "html" else ("xutf3", "xutf2", "xutf")
        rest_body, rest_enc = make_offline._extract_script_payload_with_enc(doc, "p-rest")
        assert rest_enc in allowed_encs, f"Offline {fmt} unexpected p-rest encoding {rest_enc!r} (expected one of {allowed_encs})"
        assert f'id="p-wasm" data-enc="{rest_enc}"' in doc, f"Offline {fmt} missing p-wasm ({rest_enc})"
        assert f'id="p-rest" data-enc="{rest_enc}"' in doc, f"Offline {fmt} missing p-rest ({rest_enc})"
        boot_combined = doc + "\n" + getattr(make_offline, "BOOT_MAIN", "")
        assert "js_translator" in boot_combined and "js_bridge" in boot_combined, f"Offline {fmt} BOOT missing packed script eval"
        unpacked_rest = minecraft_xz.unpack_container(make_offline._decode_payload_text(rest_body, rest_enc))
        assert b"EaglerJvmTranslator" in unpacked_rest["js_translator"] and b"EaglerJvmBridge" in unpacked_rest["js_bridge"], (
            f"Offline {fmt} packed rest archive missing translator/bridge code"
        )
        css_check_blob = doc
        p_boot_body, _ = make_offline._extract_script_payload_with_enc(doc, "p-boot")
        if p_boot_body is not None and hasattr(make_offline, "_unpack_p_boot"):
            boot_slots = make_offline._unpack_p_boot(p_boot_body)
            if len(boot_slots) >= 2:
                css_check_blob = boot_slots[1].decode("utf-8", "replace")
        assert "#eagler-drop-overlay" in css_check_blob and "#eagler-mod-build-toast" in css_check_blob and "#eagler-mod-hud-canvas" in css_check_blob, (
            f"Offline {fmt} output missing Minecraft mod UI CSS rules"
        )
        if fmt != "html":
            parser = xml.parsers.expat.ParserCreate()
            parser.Parse(doc.encode("utf-8"), True)
    report.append("make_offline.py dry-run passed across all 4 formats (html/uutf4|uutf|b122, xhtml/xml/svg/xutf3|xutf2|xutf + packed scripts + expat XML check)")
    return report

def is_native_linux_binary(path: str) -> bool:
    """Strictly reject Windows /mnt/* paths and .exe binaries on Linux/WSL."""
    if not path:
        return False
    low = path.lower()
    if low.endswith(".exe") or low.endswith(".cmd") or low.endswith(".bat"):
        return False
    real = os.path.realpath(path)
    if real.startswith("/mnt/") or path.startswith("/mnt/"):
        return False
    if not os.path.isfile(real) or not os.access(real, os.X_OK):
        return False
    try:
        with open(real, "rb") as f:
            hdr = f.read(4)
        return hdr == b"\x7fELF" or hdr[:2] == b"#!"
    except OSError:
        return False

def find_native_js_engine():
    """Return (kind, path) for an available native JS runtime on the current OS, or None."""
    candidates = [
        ("node", "node"),
        ("node", "nodejs"),
        ("bun", "bun"),
        ("deno", "deno"),
        ("qjs", "qjs"),
        ("d8", "d8"),
        ("gjs", "gjs"),
        ("jsc", "jsc"),
    ]
    if sys.platform == "win32":
        for kind, name in candidates:
            found = shutil.which(name)
            if found and os.path.isfile(found):
                return (kind, found)
        return None
    linux_path = os.pathsep.join(
        p for p in os.environ.get("PATH", "").split(os.pathsep)
        if p and not p.startswith("/mnt/")
    )
    for kind, name in candidates:
        found = shutil.which(name, path=linux_path)
        if found and is_native_linux_binary(found):
            return (kind, found)
    for extra in ("/usr/bin/qjs", "/usr/local/bin/qjs", "/root/brel/qjs"):
        if is_native_linux_binary(extra):
            return ("qjs", extra)
    return None

def build_live_js_harness(translator_path: Path, bridge_path: Path, jar_bytes: bytes, engine_kind: str,
                          j25_jar_bytes: bytes = None) -> str:
    """Build a self-contained JS test harness runnable under qjs, node, bun, deno, d8, etc."""
    jar_b64 = base64.b64encode(jar_bytes).decode("ascii")
    if j25_jar_bytes is None:
        j25_jar_bytes, _ = build_java25_regression_jar()
    j25_b64 = base64.b64encode(j25_jar_bytes).decode("ascii")
    mx_jar_bytes, _ = build_mixin_087_extras_jar()
    mx_b64 = base64.b64encode(mx_jar_bytes).decode("ascii")
    coll_b64 = base64.b64encode(build_mixin_collision_jar()).decode("ascii")
    n3d_b64 = base64.b64encode(build_native3d_shader_jar()).decode("ascii")
    jij_a_bytes, jij_b_bytes = build_shared_jij_pair()
    jij_a_b64 = base64.b64encode(jij_a_bytes).decode("ascii")
    jij_b_b64 = base64.b64encode(jij_b_bytes).decode("ascii")
    p5_b64 = base64.b64encode(build_phase5_fidelity_jar()).decode("ascii")
    t_path_js = json.dumps(str(translator_path))
    b_path_js = json.dumps(str(bridge_path))
    m_path_js = json.dumps(str(WASM_GC_DIR / "minecraft-web-modrinth.js"))
    return f"""
// Auto-generated live verification harness for minecraft-web-jvm-translator.js + minecraft-web-jvm-bridge.js
(function () {{
  "use strict";
  var g = typeof globalThis !== "undefined" ? globalThis : this;
  if (typeof g.window === "undefined") g.window = g;
  if (typeof g.self === "undefined") g.self = g;
  if (typeof g.console === "undefined") {{
    g.console = {{
      log: function () {{ if (typeof print === "function") print(Array.prototype.join.call(arguments, " ")); }},
      info: function () {{ if (typeof print === "function") print(Array.prototype.join.call(arguments, " ")); }},
      warn: function () {{ if (typeof print === "function") print("WARN: " + Array.prototype.join.call(arguments, " ")); }},
      error: function () {{ if (typeof print === "function") print("ERROR: " + Array.prototype.join.call(arguments, " ")); }},
      debug: function () {{}}
    }};
  }}
  if (typeof g.performance === "undefined") {{
    var t0 = Date.now();
    g.performance = {{ now: function () {{ return Date.now() - t0; }} }};
  }}
  if (typeof g.TextDecoder === "undefined") {{
    g.TextDecoder = function () {{}};
    g.TextDecoder.prototype.decode = function (bytes) {{
      if (!bytes) return "";
      var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes.buffer || bytes, bytes.byteOffset || 0, bytes.byteLength || bytes.length || 0);
      var out = "", i = 0, n = u8.length;
      while (i < n) {{
        var b0 = u8[i++];
        if (b0 < 0x80) {{ out += String.fromCharCode(b0); }}
        else if ((b0 & 0xE0) === 0xC0 && i < n) {{
          out += String.fromCharCode(((b0 & 0x1F) << 6) | (u8[i++] & 0x3F));
        }} else if ((b0 & 0xF0) === 0xE0 && i + 1 < n) {{
          out += String.fromCharCode(((b0 & 0x0F) << 12) | ((u8[i++] & 0x3F) << 6) | (u8[i++] & 0x3F));
        }} else if ((b0 & 0xF8) === 0xF0 && i + 2 < n) {{
          var cp = (((b0 & 0x07) << 18) | ((u8[i++] & 0x3F) << 12) | ((u8[i++] & 0x3F) << 6) | (u8[i++] & 0x3F)) - 0x10000;
          out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
        }}
      }}
      return out;
    }};
  }}
  if (typeof g.TextEncoder === "undefined") {{
    g.TextEncoder = function () {{}};
    g.TextEncoder.prototype.encode = function (str) {{
      var arr = [];
      for (var i = 0; i < str.length; i++) {{
        var c = str.charCodeAt(i);
        if (c < 0x80) arr.push(c);
        else if (c < 0x800) arr.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
        else arr.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
      }}
      return new Uint8Array(arr);
    }};
  }}
  if (typeof g.atob === "undefined") {{
    var B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    g.atob = function (s) {{
      s = String(s).replace(/=+$/, "");
      var out = "";
      for (var i = 0; i < s.length; i += 4) {{
        var a = B64.indexOf(s[i]), b = B64.indexOf(s[i+1]);
        var c = i + 2 < s.length ? B64.indexOf(s[i+2]) : -1;
        var d = i + 3 < s.length ? B64.indexOf(s[i+3]) : -1;
        out += String.fromCharCode((a << 2) | (b >> 4));
        if (c >= 0) out += String.fromCharCode(((b & 15) << 4) | (c >> 2));
        if (d >= 0) out += String.fromCharCode(((c & 3) << 6) | d);
      }}
      return out;
    }};
  }}

  var winListeners = {{}};
  g.addEventListener = function (type, fn) {{
    if (!winListeners[type]) winListeners[type] = [];
    winListeners[type].push(fn);
  }};
  g.removeEventListener = function () {{}};
  function fireWinEvent(type, ev) {{
    var list = winListeners[type] || [];
    for (var i = 0; i < list.length; i++) list[i](ev);
  }}

  var drawnTexts = [];
  var hudBlitCalls = 0;
  var hudNonZeroBlits = 0;
  var lastHudClearRect = null;
  var lastHudSetTransform = null;
  function countNonZeroPx(buf) {{
    if (!buf || !buf.length) return 0;
    var n = 0;
    for (var i = 0; i + 3 < buf.length; i += 4) {{
      if (buf[i] || buf[i + 1] || buf[i + 2] || buf[i + 3]) n++;
    }}
    return n;
  }}
  if (typeof g.ImageData === "undefined") {{
    g.ImageData = function ImageData(dataOrW, wOrH, maybeH) {{
      if (dataOrW && ArrayBuffer.isView(dataOrW)) {{
        this.data = dataOrW;
        this.width = wOrH | 0;
        this.height = (maybeH | 0) || Math.floor(dataOrW.length / (4 * Math.max(1, this.width)));
      }} else {{
        this.width = dataOrW | 0;
        this.height = wOrH | 0;
        this.data = new Uint8ClampedArray(Math.max(1, this.width * this.height * 4));
      }}
    }};
  }}
  var enableMockC2dFast = false;
  function makeMockCanvas(id) {{
    var cListeners = {{}};
    var self = {{
      id: id || "",
      width: 854, height: 480, clientWidth: 854, clientHeight: 480, style: {{}},
      _nonZeroPx: 0,
      getBoundingClientRect: function () {{ return {{ left: 0, top: 0, width: self.clientWidth || 854, height: self.clientHeight || 480 }}; }},
      addEventListener: function (type, fn) {{ if (!cListeners[type]) cListeners[type] = []; cListeners[type].push(fn); }},
      removeEventListener: function () {{}},
      _fire: function (type, ev) {{ var list = cListeners[type] || []; for (var i = 0; i < list.length; i++) list[i](ev); }}
    }};
    var ctx2d = {{
      canvas: self,
      fillStyle: "#ffffff",
      strokeStyle: "#ffffff",
      globalAlpha: 1.0,
      font: "10px monospace",
      textBaseline: "top",
      imageSmoothingEnabled: false,
      save: function () {{}},
      restore: function () {{}},
      scale: function () {{}},
      translate: function () {{}},
      rotate: function () {{}},
      transform: function () {{}},
      setTransform: function (a, b, c, d, e, f) {{
        if (self.id === "eagler-mod-hud-canvas") {{
          lastHudSetTransform = [Number(a) || 0, Number(b) || 0, Number(c) || 0, Number(d) || 0, Number(e) || 0, Number(f) || 0];
        }}
      }},
      beginPath: function () {{}},
      closePath: function () {{}},
      moveTo: function () {{}},
      lineTo: function () {{}},
      rect: function () {{}},
      clip: function () {{}},
      fill: function () {{}},
      stroke: function () {{}},
      clearRect: function (x, y, w, h) {{
        self._nonZeroPx = 0;
        if (self.id === "eagler-mod-hud-canvas") {{
          lastHudClearRect = {{ x: Number(x) || 0, y: Number(y) || 0, w: Number(w) || 0, h: Number(h) || 0 }};
        }}
      }},
      fillRect: function () {{}},
      strokeRect: function () {{}},
      fillText: function (txt, x, y) {{ drawnTexts.push({{ text: String(txt), x: x, y: y }}); }},
      measureText: function (txt) {{ return {{ width: String(txt).length * 6 }}; }},
      createLinearGradient: function () {{ return {{ addColorStop: function () {{}} }}; }},
      createImageData: function (w, h) {{ return {{ width: w | 0, height: h | 0, data: new Uint8ClampedArray(Math.max(1, (w | 0) * (h | 0) * 4)) }}; }},
      putImageData: function (img) {{
        var nz = img && img.data ? countNonZeroPx(img.data) : 0;
        if (nz > 0) self._nonZeroPx += nz;
        if (self.id === "eagler-mod-hud-canvas") {{ hudBlitCalls++; if (nz > 0) hudNonZeroBlits += nz; }}
      }},
      drawImage: function (src) {{
        var nz = (src && src._nonZeroPx) ? src._nonZeroPx : ((src && src.data) ? countNonZeroPx(src.data) : 0);
        if (nz > 0) self._nonZeroPx += nz;
        if (self.id === "eagler-mod-hud-canvas") {{ hudBlitCalls++; if (nz > 0) hudNonZeroBlits += nz; }}
      }}
    }};
    if (enableMockC2dFast) {{
      ctx2d.getImageData = function (x, y, w, h) {{ return {{ width: w | 0, height: h | 0, data: new Uint8ClampedArray(Math.max(1, (w | 0) * (h | 0) * 4)) }}; }};
    }}
    self.getContext = function () {{ return ctx2d; }};
    return self;
  }}

  var domById = {{ game_frame: makeMockCanvas("game_frame") }};
  g.devicePixelRatio = 1;
  g.innerWidth = 854;
  g.innerHeight = 480;
  g.document = {{
    body: {{
      appendChild: function (el) {{ if (el && el.id) domById[el.id] = el; return el; }},
      removeChild: function (el) {{ if (el && el.id && domById[el.id] === el) delete domById[el.id]; }},
      contains: function (el) {{ return !!(el && el.id && domById[el.id] === el); }}
    }},
    getElementById: function (id) {{ return domById[id] || null; }},
    createElement: function () {{ return makeMockCanvas(""); }},
    addEventListener: function () {{}}
  }};

  var tickHandlers = [];
  var frameHandlers = [];
  var currentFov = 70;
  var currentGamma = 0.5;
  var mockState = {{
    frameSeq: 1, inWorld: true, windowFocused: true, tick: 1, fov: 70, gamma: 0.5, renderDistance: 8, fps: 60,
    player: {{
      name: "SelfCheckPlayer", x: 123.5, y: 64.0, z: -42.25,
      vx: 0, vy: 0, vz: 0, yaw: 90.0, pitch: 0.0,
      health: 18.5, maxHealth: 20.0, food: 20, armor: 0,
      onGround: true, sprinting: false, crouching: false
    }},
    world: {{
      dimension: "minecraft:overworld", gameTime: 1200, clockTime: 6000,
      raining: false, thundering: false
    }}
  }};
  var scChunkQueries = 0;
  var scLightAtCalls = 0;
  var scLightSecCalls = 0;
  var scChunkLoadedCalls = 0;
  var scBiomeAtCalls = 0;
  var scBiomeBatchCalls = 0;
  var scBlockMeta = [
    {{ stateId: 0, id: "minecraft:air", blockId: "minecraft:air", mapColor: 0, mapColorId: 0, air: true, isAir: true, fluid: false, isLiquid: false, water: false, isWater: false, isLava: false, isIce: false, solid: false, isSolid: false, opaque: false, canOcclude: false, lightDampening: 0, lightEmission: 0, grass: false, isGrass: false, foliage: false, isFoliage: false, fluidEmpty: true, renderShape: "INVISIBLE" }},
    {{ stateId: 2, id: "minecraft:grass_block", blockId: "minecraft:grass_block", mapColor: 0x7FB238, mapColorId: 1, air: false, isAir: false, fluid: false, isLiquid: false, water: false, isWater: false, isLava: false, isIce: false, solid: true, isSolid: true, opaque: true, canOcclude: true, lightDampening: 15, lightEmission: 0, grass: true, isGrass: true, foliage: false, isFoliage: false, fluidEmpty: true, renderShape: "MODEL" }}
  ];
  var sc3dQuads = 0, sc3dLines = 0, scCamOverrides = 0, scSounds = 0, scParticles = 0;
  var scVirtScreenOpen = false, scLodEnabled = false, scLodDist = 64;
  var scViewRot3d = new Float32Array([1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]);
  var scProj3d = new Float32Array([1.4,0,0,0, 0,2.4,0,0, 0,0,0,-1, 0,0,0.05,0]);
  g.EaglerMods = {{
    _liveState: mockState,
    getState: function () {{ return mockState; }},
    getFov: function () {{ return currentFov; }},
    setFov: function (v) {{ currentFov = v; mockState.fov = v; }},
    getGamma: function () {{ return currentGamma; }},
    setGamma: function (v) {{ currentGamma = v; mockState.gamma = v; }},
    onTick: function (fn) {{ tickHandlers.push(fn); }},
    onFrame: function (fn) {{ frameHandlers.push(fn); }},
    onScreenChange: function () {{}},
    onWorldJoin: function () {{}},
    onWorldLeave: function () {{}},
    onChunkLoad: function () {{}},
    onChunkUnload: function () {{}},
    chat: function () {{}},
    actionBar: function () {{}},
    sendChat: function () {{}},
    isChunkLoaded: function (cx, cz) {{ scChunkQueries++; scChunkLoadedCalls++; return cx === 0 && cz === 0; }},
    getHeight: function (x, z, hm) {{ scChunkQueries++; return 66; }},
    getLightAt: function (x, y, z) {{ scLightAtCalls++; return (15 << 4) | 7; }},
    getBlockAt: function (x, y, z) {{
      if (y === 65) return {{ id: "minecraft:grass_block", blockId: "minecraft:grass_block", stateId: 2, mapColor: 0x7FB238, mapColorId: 1, air: false, isAir: false, fluid: false, isLiquid: false, water: false, isWater: false, solid: true, isSolid: true, lightBlock: 7, lightSky: 15, lightDampening: 15, lightEmission: 0, topY: 65 }};
      return {{ id: "minecraft:air", blockId: "minecraft:air", stateId: 0, mapColor: 0, mapColorId: 0, air: true, isAir: true, fluid: false, isLiquid: false, water: false, isWater: false, solid: false, isSolid: false, lightBlock: 0, lightSky: 15, lightDampening: 0, lightEmission: 0, topY: 65 }};
    }},
    readChunkSurface: function (cx, cz) {{
      scChunkQueries++;
      if (cx !== 0 || cz !== 0) return null;
      var arr = new Int32Array(256 * 3);
      for (var i = 0; i < 256; i++) {{ arr[i * 3] = 65; arr[i * 3 + 1] = 0x7FB238; arr[i * 3 + 2] = 7 | (15 << 4) | (1 << 8) | (1 << 26); }}
      return arr;
    }},
    getChunkSectionBlockIds: function (cx, sy, cz) {{
      scChunkQueries++;
      if (cx !== 0 || cz !== 0 || sy !== 4) return null;
      var arr = new Int32Array(4096);
      arr[(1 << 8) | (3 << 4) | 2] = 2; // (lx=2, ly=1 -> y=65, lz=3) = grass_block
      return arr;
    }},
    getChunkSectionMapColors: function (cx, sy, cz) {{
      scChunkQueries++;
      if (cx !== 0 || cz !== 0 || sy !== 4) return null;
      var arr = new Int32Array(4096);
      arr[(1 << 8) | (3 << 4) | 2] = (1 << 24) | 0x7FB238;
      return arr;
    }},
    getBlockStateMeta: function (sid) {{ return sid === 2 ? scBlockMeta[1] : scBlockMeta[0]; }},
    getChunkHeightmap: function (cx, cz, tp) {{
      scChunkQueries++;
      if (cx !== 0 || cz !== 0) return null;
      var arr = new Int32Array(256);
      arr.fill(66);
      return arr;
    }},
    getChunkLightSection: function (cx, sy, cz, isSky) {{
      scLightSecCalls++;
      if (cx !== 0 || cz !== 0 || sy < 0) return null; // null == uniform 0 or unloaded (#39)
      var arr = new Uint8Array(2048);
      arr.fill(isSky ? 0xFF : 0x77);
      return arr;
    }},
    getBiomeAt: function (x, y, z) {{
      scBiomeAtCalls++;
      return {{ id: "minecraft:plains", grassColor: 0x91BD59, foliageColor: 0x77AB2F, dryFoliageColor: 0x7B8249, waterColor: 0x3F76E4, temperature: 0.8, downfall: 0.4 }};
    }},
    getChunkBiomes: function (cx, cz) {{
      scBiomeBatchCalls++;
      if (cx !== 0 || cz !== 0) return null;
      return {{ single: true, palette: ["minecraft:plains"], colors: new Int32Array([0x91BD59, 0x77AB2F, 0x3F76E4, 0x7B8249]), climate: new Int32Array([800, 400]), indices: new Uint8Array(16) }};
    }},
    getChunkSectionBiomes: function (cx, sy, cz) {{
      scBiomeBatchCalls++;
      if (cx !== 0 || cz !== 0) return null;
      return {{ single: true, palette: ["minecraft:plains"], colors: new Int32Array([0x91BD59, 0x77AB2F, 0x3F76E4, 0x7B8249]), climate: new Int32Array([800, 400]), indices: null }};
    }},
    getHitResult: function () {{
      return {{ type: "BLOCK", x: 2.5, y: 65.0, z: 2.5, blockX: 2, blockY: 64, blockZ: 2, face: "UP", inside: false, blockId: "minecraft:grass_block", stateId: 2, entityId: -1, entityType: "", entityName: "", entityHealth: 0, entityMaxHealth: 0 }};
    }},
    getActiveEffects: function () {{
      return [{{ id: "minecraft:speed", name: "Speed", descriptionId: "effect.minecraft.speed", amplifier: 0, duration: 600, infinite: false, ambient: false, showParticles: true, showIcon: true, color: 0x33EBFF, category: "BENEFICIAL", beneficial: true, harmful: false }}];
    }},
    getInventorySlots: function () {{
      return {{
        selectedSlot: 0, carried: null, menuSlots: [],
        items: [
          {{ slot: 0, id: "minecraft:cooked_beef", count: 16, maxStack: 64, damage: 0, maxDamage: 0, name: "Steak", enchanted: false, food: true, canAlwaysEat: false, nutrition: 8, saturation: 0.8, containerItems: null, enchantments: null, lore: ["Restores 8 hunger"] }},
          {{ slot: 1, id: "minecraft:shulker_box", count: 1, maxStack: 1, damage: 0, maxDamage: 0, name: "Shulker Box", enchanted: false, food: false, canAlwaysEat: false, nutrition: 0, saturation: 0, containerItems: [{{ slot: 0, id: "minecraft:diamond", count: 12 }}], enchantments: null, lore: null }}
        ]
      }};
    }},
    getBlockEntityInfo: function (x, y, z) {{
      if ((x | 0) === 3 && (y | 0) === 65 && (z | 0) === 3) {{
        return {{ type: "minecraft:chest", x: 3, y: 65, z: 3, customName: "Loot Chest", containerSize: 27, items: [{{ slot: 0, id: "minecraft:iron_ingot", count: 32 }}], frontText: null, backText: null }};
      }}
      return null;
    }},
    getNearbyEntities: function () {{
      return [{{ id: 777, uuid: "00000000-0000-0000-0000-000000000777", type: "minecraft:zombie", name: "TestZombie", category: "monster", x: 10.5, y: 65.0, z: 6.5, oldX: 10.0, oldY: 65.0, oldZ: 6.5, vx: 0, vy: 0, vz: 0, yaw: 45, pitch: 0, health: 20, maxHealth: 20, teamColor: 0xFFFFFF, isPlayer: false, isLocalPlayer: false, isLiving: true, isHostile: true, isItem: false, isInvisible: false, isAlive: true, isCrouching: false, isGlowing: false }}];
    }},
    getWorldMeta: function () {{
      return {{ inWorld: true, isSingleplayer: true, levelName: "SelfCheckWorld", serverIp: "", serverName: "SelfCheckWorld", dimension: "minecraft:overworld", minY: -64, height: 384, maxY: 319, seaLevel: 63, spawnX: 0, spawnY: 65, spawnZ: 0, minSectionY: -4, sectionsCount: 24, hasSkyLight: true, hasCeiling: false, coordinateScale: 1.0, ambientLight: 0.0, skyDarken: 0, dayTime: 6000, gameTime: 1200, isFlat: false }};
    }},
    readResourceBytes: function (ns, p) {{
      if (ns === "selfcheck" && p === "test.txt") return new Uint8Array([79, 75, 33]); // "OK!"
      return null;
    }},
    get3DCameraMatrices: function () {{
      return {{ x: mockState.player.x, y: mockState.player.y + 1.62, z: mockState.player.z, yaw: mockState.player.yaw, pitch: mockState.player.pitch, partialTicks: 0.5, depthFar: scLodEnabled ? scLodDist * 24 : 512, viewRotMat: scViewRot3d, projMat: scProj3d, viewportW: 854, viewportH: 480 }};
    }},
    submit3DQuads: function (buf, vc, flg) {{ if (buf && (vc | 0) > 0) {{ sc3dQuads += (vc | 0); return true; }} return false; }},
    submit3DLines: function (buf, vc, flg) {{ if (buf && (vc | 0) > 0) {{ sc3dLines += (vc | 0); return true; }} return false; }},
    setCameraOverride: function (act, x, y, z, yaw, pitch, roll, det) {{ scCamOverrides++; }},
    getCameraOverride: function () {{ return {{ active: scCamOverrides > 0, x: 42, y: 80, z: -15, yaw: 0, pitch: 0, roll: 0, detached: true }}; }},
    setVirtualScreenOpen: function (open, grabs) {{ scVirtScreenOpen = !!open; }},
    isVirtualScreenOpen: function () {{ return scVirtScreenOpen; }},
    playSound: function (id, vol, pitch, x, y, z) {{ scSounds++; return true; }},
    spawnParticle: function (id, x, y, z, vx, vy, vz) {{ scParticles++; return true; }},
    getPlayerList: function () {{
      return [
        {{ uuid: "00000000-0000-0000-0000-000000000001", name: "SelfCheckPlayer", displayName: "SelfCheckPlayer", latency: 10, gameMode: "survival", team: "", listed: true }},
        {{ uuid: "00000000-0000-0000-0000-000000000103", name: "Alex", displayName: "Alex", latency: 22, gameMode: "survival", team: "green", listed: true }}
      ];
    }},
    getScoreboard: function () {{
      return {{ objective: "sc_obj", title: "Webcraft", scores: [{{ owner: "SelfCheckPlayer", displayName: "SelfCheckPlayer", value: 100 }}] }};
    }},
    lod: {{
      setEnabled: function (b) {{ scLodEnabled = !!b; }},
      isEnabled: function () {{ return scLodEnabled; }},
      setDistance: function (d) {{ scLodDist = Math.max(16, Math.min(128, d | 0)); }},
      getDistance: function () {{ return scLodDist; }},
      getStats: function () {{ return {{ enabled: scLodEnabled, distanceChunks: scLodDist }}; }}
    }}
  }};

  function readFileUtf8(p) {{
    if (typeof std !== "undefined" && typeof std.loadFile === "function") return std.loadFile(p);
    if (typeof require === "function") return require("fs").readFileSync(p, "utf8");
    if (typeof Deno !== "undefined") return Deno.readTextFileSync(p);
    if (typeof read === "function") return read(p);
    throw new Error("No file reader available in JS host");
  }}

  (0, eval)(readFileUtf8({t_path_js}));
  (0, eval)(readFileUtf8({b_path_js}));

  var passed = [];
  var failed = [];
  function check(name, cond, detail) {{
    if (cond) {{
      passed.push(name);
      console.log("  [PASS] " + name + (detail ? " (" + detail + ")" : ""));
    }} else {{
      failed.push(name + ": " + detail);
      console.log("  [FAIL] " + name + ": " + detail);
    }}
  }}

  var T = g.EaglerJvmTranslator;
  var B = g.EaglerJvmBridge;
  check("globals_present",
    !!(T && typeof T.loadJar === "function" && B && typeof B.install === "function" &&
       typeof B.attachMixins === "function" && typeof B.renderHudOverlay === "function" &&
       g.MinecraftWebJvmTranslator === T && g.MinecraftWebJvmBridge === B),
    "EaglerJvmTranslator/MinecraftWebJvmTranslator + EaglerJvmBridge/MinecraftWebJvmBridge");

  var binStr = g.atob({json.dumps(jar_b64)});
  var jarBytes = new Uint8Array(binStr.length);
  for (var i = 0; i < binStr.length; i++) jarBytes[i] = binStr.charCodeAt(i);

  var report = T.loadJar("selfcheck_mod.jar", jarBytes);
  check("deflate_jar_load",
    !!(report && report.ok && report.classesLoaded === 12 && report.entrypointsRun.length === 1 && report.errors.length === 0),
    "classes=" + (report && report.classesLoaded) + " eps=" + JSON.stringify(report && report.entrypointsRun) + " errs=" + JSON.stringify(report && report.errors));

  var rt = T.getSharedRuntime();
  var modCls = "com/example/selfcheck/SelfCheckClientMod";

  check("onInitializeClient_loop",
    Boolean(rt.getStatic(modCls, "initialized")) === true && rt.getStatic(modCls, "loopSum") === 55,
    "loopSum=" + rt.getStatic(modCls, "loopSum"));

  var longVal = rt.getStatic(modCls, "longResult");
  check("bigint_64bit_longs",
    longVal === 2469135780146n || String(longVal) === "2469135780146",
    "longResult=" + typeof longVal + ":" + String(longVal));

  check("try_catch_basic",
    rt.getStatic(modCls, "catchResult") === 42,
    "catchResult=" + rt.getStatic(modCls, "catchResult"));

  check("invokedynamic_string_concat",
    String(rt.getStatic(modCls, "concatResult")) === "Mod=selfcheck_mod sum=55",
    "concatResult=" + JSON.stringify(rt.getStatic(modCls, "concatResult")));

  var gsonJson = rt.getStatic(modCls, "gsonJson");
  check("gson_toJson_and_JsonParser",
    typeof gsonJson === "string" && gsonJson.indexOf("turbo-zoom") >= 0 &&
    String(rt.getStatic(modCls, "gsonParserLabel")) === "turbo-zoom",
    "gsonJson=" + gsonJson + " parsed=" + rt.getStatic(modCls, "gsonParserLabel"));

  // Test Gson.fromJson(json, ModConfig.class) POJO deserialization
  var pojoOk = false, pojoDetail = "";
  try {{
    var lbl = rt.invokeStatic(modCls, "testGsonPojo", "(Ljava/lang/String;)Ljava/lang/String;", [gsonJson]);
    pojoOk = String(lbl) === "turbo-zoom";
    pojoDetail = "label=" + JSON.stringify(lbl);
  }} catch (e) {{
    pojoDetail = (e && (e.__cls || e.message)) ? ((e.__cls || "") + " " + (e.detailMessage || e.message || "")) : String(e);
  }}
  check("gson_pojo_fromJson", pojoOk, pojoDetail);

  // Test try/catch exit safety (exception thrown AFTER a try/catch must NOT re-enter catch handler)
  var exitSafeOk = false, exitSafeDetail = "";
  var origWrap = rt.wrapException;
  var wrapHits = 0;
  rt.wrapException = function (ex) {{
    if (++wrapHits > 10) {{
      var loopErr = new Error("Stale epc catch-handler infinite loop detected (>10 catches)");
      loopErr.__jvmStepLimit = true;
      throw loopErr;
    }}
    return origWrap.call(this, ex);
  }};
  try {{
    rt.invokeStatic(modCls, "testTryCatchExitSafety", "()V", []);
    exitSafeDetail = "did not throw IllegalStateException";
  }} catch (e) {{
    var isStepLimit = !!(e && e.__jvmStepLimit);
    var clsName = (e && (e.__cls || e.__class)) || "";
    exitSafeOk = !isStepLimit && clsName === "java/lang/IllegalStateException";
    exitSafeDetail = isStepLimit ? "stale epc after try/catch caused infinite catch re-entry (" + wrapHits + " catches)" : (clsName || String(e));
  }} finally {{
    rt.wrapException = origWrap;
  }}
  check("try_catch_exit_safety", exitSafeOk, exitSafeDetail);

  // Loop watchdog: a loop with a heavy body (each iteration runs its own 20k-step loop) never
  // reaches the 20M back-edge cap in reasonable time; the per-invocation clock has to stop it.
  // Later runs of the same method are capped hard, and ordinary long loops are left alone.
  var wdOk = false, wdDetail = "";
  var prevBudget = rt.loopBudgetMs, prevStepLimit = rt.stepLimit;
  rt.loopBudgetMs = 400;
  try {{
    var spinOk = rt.invokeStatic(modCls, "spinSum", "(I)I", [5000000]) === ((5000000 * 4999999 / 2) | 0);
    var t0 = Date.now(), firstErr = null, secondErr = null, t1 = 0, t2 = 0;
    try {{ rt.invokeStatic(modCls, "runawayLoop", "(I)I", [20000]); }} catch (e1) {{ firstErr = e1; }}
    t1 = Date.now() - t0;
    var t3 = Date.now();
    try {{ rt.invokeStatic(modCls, "runawayLoop", "(I)I", [20000]); }} catch (e2) {{ secondErr = e2; }}
    t2 = Date.now() - t3;
    // The repeat budget must also cap very fast loops. Place the general hard
    // limit one edge beyond that cap so a skipped check is distinguishable.
    rt.stepLimit = 65537;
    var fastErr = null;
    try {{ rt.invokeStatic(modCls, "runawayLoop", "(I)I", [0]); }} catch (e3) {{ fastErr = e3; }}
    rt.stepLimit = prevStepLimit;
    check("repeat_loop_step_cap", !!(fastErr && fastErr.__jvmLoopBudget && fastErr.__jvmStepLimit),
      "fast=" + (fastErr && fastErr.message));
    var spinAfter = rt.invokeStatic(modCls, "spinSum", "(I)I", [5000000]) === ((5000000 * 4999999 / 2) | 0);
    var trips = rt._loopBudgetTrips || [];
    wdOk = spinOk && spinAfter && !!(firstErr && firstErr.__jvmLoopBudget && firstErr.__jvmStepLimit) &&
      t1 >= 350 && t1 < 5000 && !!(secondErr && secondErr.__jvmLoopBudget) && t2 < 400 &&
      trips.some(function (tr) {{ return /runawayLoop/.test(tr.method); }});
    wdDetail = "spin=" + spinOk + "/" + spinAfter + " first=" + (firstErr && firstErr.message) + " in " + t1 + "ms second=" +
      (secondErr && secondErr.message) + " in " + t2 + "ms trips=" + JSON.stringify(trips.slice(0, 2));
  }} catch (eWd) {{
    wdDetail = "threw " + String(eWd && (eWd.message || eWd));
  }} finally {{
    rt.loopBudgetMs = prevBudget;
    rt.stepLimit = prevStepLimit;
  }}
  check("loop_watchdog_time_budget", wdOk, wdDetail);

  var zk = rt.getStatic(modCls, "zoomKey");
  check("keybinding_helper_register", !!(zk && zk._keyCode === 67), "keyCode=" + (zk && zk._keyCode));

  // Fire KeyC keydown + live EaglerMods tick + HUD frame
  fireWinEvent("keydown", {{ code: "KeyC", key: "c", keyCode: 67, repeat: false }});
  for (var ti = 0; ti < tickHandlers.length; ti++) tickHandlers[ti](mockState, 1);

  check("client_tick_lambda",
    rt.getStatic(modCls, "tickCount") === 1,
    "tickCount=" + rt.getStatic(modCls, "tickCount"));
  check("minecraft_and_localplayer",
    rt.getStatic(modCls, "lastPlayerX") === 123.5 && Math.abs(rt.getStatic(modCls, "lastPlayerHealth") - 18.5) < 0.01,
    "x=" + rt.getStatic(modCls, "lastPlayerX") + " health=" + rt.getStatic(modCls, "lastPlayerHealth"));
  check("keymapping_isDown",
    rt.getStatic(modCls, "keyPressedCount") === 1 && B.isKeyDown(67) === true,
    "keyPressedCount=" + rt.getStatic(modCls, "keyPressedCount"));

  if (frameHandlers.length > 0) {{
    for (var fi = 0; fi < frameHandlers.length; fi++) frameHandlers[fi]({{ frame: 1 }});
  }} else {{
    B.renderHudOverlay({{ rt: rt, tickDelta: 0.5 }});
  }}
  var hudDrawn = drawnTexts.some(function (d) {{ return d.text.indexOf("Mod=HUD sum=1") >= 0; }});
  check("hud_render_lambda_and_drawString",
    rt.getStatic(modCls, "hudCount") >= 1 && hudDrawn,
    "hudCount=" + rt.getStatic(modCls, "hudCount") + " texts=" + JSON.stringify(drawnTexts.map(function (d) {{ return d.text; }})));

  // Check @Mixin @ModifyReturnValue FOV modifier (70 * 0.5 = 35)
  check("mixin_report_count",
    report.mixinsAttached >= 2,
    "report.mixinsAttached=" + report.mixinsAttached);
  check("mixin_fov_modifier",
    currentFov === 35,
    "currentFov=" + currentFov + " (expected 35)");
  var injHits = rt.getStatic("com/example/selfcheck/mixin/MinecraftTickInjectMixin", "injectHits");
  check("mixin_minecraft_tick_inject",
    injHits >= 1,
    "injectHits=" + injHits);

  // Regression: Object.clone() preserves JS arrays (Enum.values() / switch(enum))
  var srcArr = ["A", "B", "C"];
  srcArr.__cls = "[Ljava/lang/String;";
  srcArr.__elemType = "java/lang/String";
  var clonedArr = rt.invokeVirtual(srcArr, "clone", "()Ljava/lang/Object;", []);
  check("array_clone_preserves_length_and_cls",
    Array.isArray(clonedArr) && clonedArr.length === 3 && clonedArr[1] === "B" && clonedArr.__cls === "[Ljava/lang/String;" && clonedArr !== srcArr,
    "len=" + (clonedArr && clonedArr.length) + " cls=" + (clonedArr && clonedArr.__cls));

  // Regression: List.toArray(T[]) preserves runtime component type
  var lst = rt.newInstance("java/util/ArrayList");
  rt.invokeVirtual(lst, "add", "(Ljava/lang/Object;)Z", ["x"]);
  rt.invokeVirtual(lst, "add", "(Ljava/lang/Object;)Z", ["y"]);
  var tmplArr = rt._newObjectArray("java/lang/String", 0);
  var outArr = rt.invokeInterface(lst, "java/util/List", "toArray", "([Ljava/lang/Object;)[Ljava/lang/Object;", [tmplArr]);
  check("list_toArray_preserves_component_type",
    Array.isArray(outArr) && outArr.length === 2 && outArr.__cls === "[Ljava/lang/String;" && outArr[0] === "x",
    "cls=" + (outArr && outArr.__cls) + " len=" + (outArr && outArr.length));

  // Regression: java.util.regex.Pattern / Matcher / asPredicate + ConcurrentHashMap.newKeySet + PriorityQueue + Stream.iterator
  var pat = rt.invokeStatic("java/util/regex/Pattern", "compile", "(Ljava/lang/String;)Ljava/util/regex/Pattern;", ["^[a-z]+_[0-9]+$"]);
  var pred = rt.invokeVirtual(pat, "asPredicate", "()Ljava/util/function/Predicate;", []);
  var pMatch = rt.invokeInterface(pred, "java/util/function/Predicate", "test", "(Ljava/lang/Object;)Z", ["abc_42"]);
  var pMiss = rt.invokeInterface(pred, "java/util/function/Predicate", "test", "(Ljava/lang/Object;)Z", ["NOPE"]);
  check("regex_pattern_asPredicate", !!pMatch && !pMiss, "match=" + pMatch + " miss=" + pMiss);

  var keySet = rt.invokeStatic("java/util/concurrent/ConcurrentHashMap", "newKeySet", "()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;", []);
  rt.invokeInterface(keySet, "java/util/Set", "add", "(Ljava/lang/Object;)Z", ["k1"]);
  var pq = rt.newInstance("java/util/PriorityQueue");
  rt.invokeVirtual(pq, "add", "(Ljava/lang/Object;)Z", [3]);
  rt.invokeVirtual(pq, "add", "(Ljava/lang/Object;)Z", [1]);
  var pqPoll = rt.invokeVirtual(pq, "poll", "()Ljava/lang/Object;", []);
  var stObj = rt.invokeInterface(lst, "java/util/List", "stream", "()Ljava/util/stream/Stream;", []);
  var stIter = rt.invokeInterface(stObj, "java/util/stream/Stream", "iterator", "()Ljava/util/Iterator;", []);
  var stFirst = rt.invokeInterface(stIter, "java/util/Iterator", "next", "()Ljava/lang/Object;", []);
  check("stdlib_keyset_pq_stream_iterator",
    rt.invokeInterface(keySet, "java/util/Set", "contains", "(Ljava/lang/Object;)Z", ["k1"]) && pqPoll === 1 && stFirst === "x",
    "pqPoll=" + pqPoll + " stFirst=" + stFirst);

  // Regression: Guava Sets + DFU Pair + Codec/RecordBuilder + PackType + Minecraft.gameDirectory + BooleanUtils
  var gSet = rt.invokeStatic("com/google/common/collect/Sets", "newHashSet", "(Ljava/lang/Iterable;)Ljava/util/HashSet;", [lst]);
  var pair = rt.invokeStatic("com/mojang/datafixers/util/Pair", "of", "(Ljava/lang/Object;Ljava/lang/Object;)Lcom/mojang/datafixers/util/Pair;", ["left", "right"]);
  var idCodec = rt.getStatic("net/minecraft/resources/Identifier", "CODEC", "Lcom/mojang/serialization/Codec;");
  var jsonOps = rt.getStatic("com/mojang/serialization/JsonOps", "INSTANCE", "Lcom/mojang/serialization/JsonOps;");
  var rb = rt.invokeInterface(jsonOps, "com/mojang/serialization/DynamicOps", "mapBuilder", "()Lcom/mojang/serialization/RecordBuilder;", []);
  var built = rt.invokeInterface(rb, "com/mojang/serialization/RecordBuilder", "build", "(Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;", [null]);
  var builtOpt = rt.invokeInterface(built, "com/mojang/serialization/DataResult", "result", "()Ljava/util/Optional;", []);
  var mcInst = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
  var mcDir = rt.getField(mcInst, "net/minecraft/client/Minecraft", "gameDirectory", "Ljava/io/File;");
  var packRes = rt.getStatic("net/minecraft/server/packs/PackType", "CLIENT_RESOURCES", "Lnet/minecraft/server/packs/PackType;");
  var boolNullFalse = rt.invokeStatic("org/apache/commons/lang3/BooleanUtils", "isTrue", "(Ljava/lang/Boolean;)Z", [null]);
  check("guava_dfu_mc263_stdlib",
    rt.invokeInterface(gSet, "java/util/Set", "size", "()I", []) === 2 &&
    rt.invokeVirtual(pair, "getFirst", "()Ljava/lang/Object;", []) === "left" &&
    !!idCodec && !!rt.invokeVirtual(builtOpt, "isPresent", "()Z", []) &&
    !!mcDir && !!packRes && !boolNullFalse,
    "ok");

  // Regression: 26.3 Fabric API (KeyMappingHelper, ClientCommands, PayloadTypeRegistry, auto-synthesized Event fields)
  var ptrS2C = rt.invokeStatic("net/fabricmc/fabric/api/networking/v1/PayloadTypeRegistry", "clientboundPlay", "()Lnet/fabricmc/fabric/api/networking/v1/PayloadTypeRegistry;", []);
  var commonTagsEv = rt.getStatic("net/fabricmc/fabric/api/event/lifecycle/v1/CommonLifecycleEvents", "TAGS_LOADED", "Lnet/fabricmc/fabric/api/event/Event;");
  var synthEv = rt.getStatic("net/fabricmc/fabric/api/event/player/BlockEvents", "USE_ITEM_ON", "Lnet/fabricmc/fabric/api/event/Event;");
  check("fabric_263_api_and_synth_events",
    !!ptrS2C && !!commonTagsEv && !!synthEv,
    "ptr=" + !!ptrS2C + " tags=" + !!commonTagsEv + " synth=" + !!synthEv);

  // Regression: Boolean @Accessor (wrapJvmBoolFn), static @Invoker, and @Mixin duck-interface concrete method forwarding
  var downVal = rt.invokeInterface(zk, "com/example/selfcheck/mixin/KeyBoolAccessorMixin", "getSelfCheckDown", "()Z", []);
  var testId = rt.invokeStatic("net/minecraft/resources/Identifier", "fromNamespaceAndPath", "(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["selfcheck", "debug_line"]);
  var invRes = rt.invokeStatic("com/example/selfcheck/mixin/DebugEntriesInvokerMixin", "invokeRegister",
    "(Lnet/minecraft/resources/Identifier;Lnet/minecraft/client/gui/components/debug/DebugScreenEntry;)Lnet/minecraft/resources/Identifier;", [testId, null]);
  var playerObj = rt.getField(mcInst, "net/minecraft/client/Minecraft", "player", "Lnet/minecraft/client/player/LocalPlayer;");
  var foodObj = rt.invokeVirtual(playerObj, "getFoodData", "()Lnet/minecraft/world/food/FoodData;", []);
  var duckCastOk = rt.isInstanceOf(foodObj, "com/example/selfcheck/FoodDuck");
  var duckTag = rt.invokeInterface(foodObj, "com/example/selfcheck/FoodDuck", "getDuckTag", "()I", []);
  check("mixin_bool_accessor_static_invoker_duck_iface",
    downVal === 1 && invRes === testId && !!duckCastOk && duckTag === 77,
    "down=" + downVal + " invOk=" + (invRes === testId) + " duck=" + duckCastOk + " tag=" + duckTag);

  // Regression: MC 26.3 LightmapRenderStateExtractor.extract -> gammaModifier (+1.0f) & Camera.calculateFov target
  var gammaCtx = {{ value: 0.5, returnValue: undefined, cancelled: false }};
  T.dispatchHook("gammaModifier", gammaCtx);
  var gammaOut = typeof gammaCtx.returnValue === "number" ? gammaCtx.returnValue : gammaCtx.value;
  var camRes = B.attachMixins(rt, {{ id: "__cam263_test__", hooks: [], mixinsAttached: 0, mixinsUnsupported: 0 }}, [
    {{ package: "com.example.cam263", client: ["CamFovMixin"] }}
  ], new Map([["com/example/cam263/CamFovMixin", {{
    thisClass: "com/example/cam263/CamFovMixin",
    annotations: [{{ type: "Lorg/spongepowered/asm/mixin/Mixin;", values: {{ value: ["Lnet/minecraft/client/Camera;"] }} }}],
    methods: [{{
      name: "onCalcFov", desc: "(F)F", accessFlags: 1,
      annotations: [{{ type: "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;", values: {{ method: ["calculateFov"] }} }}]
    }}]
  }}]]));
  rt.unregisterMod("__cam263_test__");
  check("mc263_gamma_and_camera_calculateFov",
    Math.abs(gammaOut - 1.5) < 0.01 && camRes && camRes.mixinsAttached === 1 && camRes.mixinsUnsupported === 0,
    "gamma=" + gammaOut + " cam263=" + JSON.stringify(camRes));

  // Regression: DebugScreenOverlay.extractRenderState -> debugHudRender (gated by state.debugOverlay) + GuiGraphicsExtractor.text/centeredText/outline
  var dbgCls = "com/example/selfcheck/mixin/DebugHud263Mixin";
  var dbgHitsOff = rt.getStatic(dbgCls, "debugHits") | 0;
  mockState.debugOverlay = true;
  mockState.frameSeq++;
  B.renderHudOverlay({{ rt: rt, state: mockState, tickDelta: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true }});
  var dbgHitsOn = rt.getStatic(dbgCls, "debugHits") | 0;
  var dbgTextDrawn = drawnTexts.some(function (d) {{ return d.text === "F3-26.3"; }});
  mockState.debugOverlay = false;
  var ggLive = rt.__bridgeCtx ? rt.__bridgeCtx.guiGraphicsSingleton : null;
  if (ggLive) {{
    rt.invokeVirtual(ggLive, "centeredText", "(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)V", [null, "CENTER-26.3", 100, 20, 0xFFFFFF]);
    rt.invokeVirtual(ggLive, "outline", "(IIIII)V", [0, 0, 20, 10, 0xFFFFFFFF]);
  }}
  check("mc263_debug_hud_gating_and_guigraphicsextractor",
    dbgHitsOff === 0 && dbgHitsOn >= 1 && dbgTextDrawn && !!ggLive,
    "off=" + dbgHitsOff + " on=" + dbgHitsOn + " text=" + dbgTextDrawn);

  // Regression: Minecraft.disconnect* wildcard -> worldLeave & Options.save -> optionsSave
  T.dispatchHook("worldLeave", {{}});
  T.dispatchHook("optionsSave", {{}});
  var discHits = rt.getStatic("com/example/selfcheck/mixin/DisconnectWildcardMixin", "disconnectHits") | 0;
  var saveHits = rt.getStatic("com/example/selfcheck/mixin/OptionsSaveMixin", "saveHits") | 0;
  check("mc263_wildcard_disconnect_and_options_save",
    discHits === 1 && saveHits === 1,
    "disconnectHits=" + discHits + " saveHits=" + saveHits);

  // Regression: ClientLifecycleEvents.CLIENT_STARTED drain + Bridge.dispatchChatSend/Receive/MouseButton/MouseScroll/MouseTurn/Tooltip
  var startedCount = 0;
  var clEv = rt.getStatic("net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientLifecycleEvents", "CLIENT_STARTED", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(clEv, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function () {{ startedCount++; }}]);
  B.drainClientStarted();
  B.drainClientStarted();
  var allowChatEv = rt.getStatic("net/fabricmc/fabric/api/client/message/v1/ClientSendMessageEvents", "ALLOW_CHAT", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(allowChatEv, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function (msg) {{ return String(msg) !== "blocked"; }}]);
  var allowRcvEv = rt.getStatic("net/fabricmc/fabric/api/client/message/v1/ClientReceiveMessageEvents", "ALLOW_GAME", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(allowRcvEv, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function (comp) {{ return String(comp && comp._text != null ? comp._text : comp) !== "spam"; }}]);
  var preAtkEv = rt.getStatic("net/fabricmc/fabric/api/event/client/player/ClientPreAttackCallback", "EVENT", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(preAtkEv, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function () {{ return true; }}]);
  var tipEv = rt.getStatic("net/fabricmc/fabric/api/client/item/v1/ItemTooltipCallback", "EVENT", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(tipEv, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function (stack, ctx, type, list) {{
    var lit = rt.invokeStatic("net/minecraft/network/chat/Component", "literal", "(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", ["Extra 26.3 line"]);
    rt.invokeInterface(list, "java/util/List", "add", "(Ljava/lang/Object;)Z", [lit]);
  }}]);
  rt.registerHook("__disp_test__", "scroll", function (ev) {{ if (ev) ev.cancelled = true; }});
  rt.registerHook("__disp_test__", "mouseTurn", function (ev) {{ if (ev) ev.returnValue = ev.value * 0.25; }});
  var chatBlocked = B.dispatchChatSend("blocked") === true && B.dispatchChatSend("ok") === false;
  var rcvBlocked = B.dispatchChatReceive("spam") === true && B.dispatchChatReceive("hi") === false;
  var leftCancel = B.dispatchMouseButton(0, 1, 0) === true;
  var scrollCancel = B.dispatchMouseScroll(0, 1) === true;
  var turnScaled = Math.abs(B.dispatchMouseTurn(1.0) - 0.25) < 0.001;
  var tipOut = B.dispatchTooltip("minecraft:diamond_sword", 1, ["Diamond Sword"], 10, 20);
  var tipOk = Array.isArray(tipOut) && tipOut.length === 2 && tipOut[0] === "Diamond Sword" && tipOut[1] === "Extra 26.3 line";
  rt.unregisterMod("__disp_test__");
  check("mc263_client_started_and_bridge_dispatchers",
    startedCount === 1 && chatBlocked && rcvBlocked && leftCancel && scrollCancel && turnScaled && tipOk,
    "started=" + startedCount + " chat=" + chatBlocked + " rcv=" + rcvBlocked + " left=" + leftCancel + " scroll=" + scrollCancel + " turn=" + turnScaled + " tip=" + JSON.stringify(tipOut));

  // Check unloadMod & full memory/state cleanup (classes, resources, hooks, keybindings)
  var hadResBefore = !!rt._openResourceStream("assets/selfcheck_mod/lang/en_us.json");
  var hadClsBefore = rt.definedClasses.has(modCls);
  var unloaded = T.unloadMod("selfcheck_mod") === true && T.listTranslatedMods().length === 0;
  var resGone = !rt._openResourceStream("assets/selfcheck_mod/lang/en_us.json");
  var cleanupOk = hadResBefore && hadClsBefore &&
    resGone &&
    !rt.definedClasses.has(modCls) &&
    !rt.mods.has("selfcheck_mod") &&
    !T.hasHook("fovModifier");
  check("mod_unload_and_cleanup", unloaded && cleanupOk,
    "remaining=" + T.listTranslatedMods().length + " resGone=" + resGone + " clsGone=" + !rt.definedClasses.has(modCls));

  // Regression: lenient fabric.mod.json parsing (comments, trailing commas, raw newline in string)
  var lenientJson = '{{\\n  // comment\\n  "schemaVersion": 1,\\n  "id": "lenient_test",\\n  "version": "1.0",\\n  "description": "line1\\nline2",\\n}}';
  var lenientEnc = new TextEncoder().encode(lenientJson);
  // Build minimal STORED ZIP containing fabric.mod.json
  function makeStoredZip(nameStr, dataU8) {{
    var nameU8 = new TextEncoder().encode(nameStr);
    var lfh = new Uint8Array(30 + nameU8.length + dataU8.length);
    var dv = new DataView(lfh.buffer);
    dv.setUint32(0, 0x04034b50, true); dv.setUint16(4, 20, true);
    dv.setUint32(18, dataU8.length, true); dv.setUint32(22, dataU8.length, true);
    dv.setUint16(26, nameU8.length, true);
    lfh.set(nameU8, 30); lfh.set(dataU8, 30 + nameU8.length);
    var cdh = new Uint8Array(46 + nameU8.length);
    var cdv = new DataView(cdh.buffer);
    cdv.setUint32(0, 0x02014b50, true); cdv.setUint16(4, 20, true); cdv.setUint16(6, 20, true);
    cdv.setUint32(20, dataU8.length, true); cdv.setUint32(24, dataU8.length, true);
    cdv.setUint16(28, nameU8.length, true);
    cdh.set(nameU8, 46);
    var eocd = new Uint8Array(22);
    var edv = new DataView(eocd.buffer);
    edv.setUint32(0, 0x06054b50, true); edv.setUint16(8, 1, true); edv.setUint16(10, 1, true);
    edv.setUint32(12, cdh.length, true); edv.setUint32(16, lfh.length, true);
    var full = new Uint8Array(lfh.length + cdh.length + eocd.length);
    full.set(lfh, 0); full.set(cdh, lfh.length); full.set(eocd, lfh.length + cdh.length);
    return full;
  }}
  var lenientRep = T.loadJar("lenient.jar", makeStoredZip("fabric.mod.json", lenientEnc));
  var lenientOk = !!(lenientRep && lenientRep.ok && lenientRep.id === "lenient_test" && (!lenientRep.errors || lenientRep.errors.length === 0));
  T.unloadMod("lenient_test");
  check("lenient_fabric_mod_json", lenientOk, "id=" + (lenientRep && lenientRep.id) + " errs=" + JSON.stringify(lenientRep && lenientRep.errors));

  // === Java 21-25 & MC 26.3 Translator Regression Suite (classfile major 69) ===
  var j25Str = g.atob({json.dumps(j25_b64)});
  var j25Bytes = new Uint8Array(j25Str.length);
  for (var ji = 0; ji < j25Str.length; ji++) j25Bytes[ji] = j25Str.charCodeAt(ji);
  var j25Rep = T.loadJar("java25_reg.jar", j25Bytes);
  check("java25_mr_jar_load_and_media_skip",
    !!(j25Rep && j25Rep.ok && j25Rep.classesLoaded === 11 && j25Rep.errors.length === 0 &&
       !!rt._openResourceStream("assets/java25_reg/lang/en_us.json") &&
       !rt._openResourceStream("assets/java25_reg/textures/icon.png")),
    "cls=" + (j25Rep && j25Rep.classesLoaded) + " errs=" + JSON.stringify(j25Rep && j25Rep.errors));

  // Multi-Release JAR META-INF/versions/21/ override
  var mrVer = rt.invokeStatic("com/example/j25/MrVersion", "getVersion", "()I", []);
  check("java25_multi_release_jar_override", mrVer === 21, "MrVersion.getVersion()=" + mrVer);

  // Java 16-25 Record + NestHost/NestMembers + ObjectMethods.bootstrap (Boolean/Double NaN & -0.0)
  var recClsName = "com/example/j25/Java25Record";
  var recClsObj = rt.getClassObject(recClsName);
  var recComps = rt.invokeVirtual(recClsObj, "getRecordComponents", "()[Ljava/lang/reflect/RecordComponent;", []);
  var recIsRec = rt.invokeVirtual(recClsObj, "isRecord", "()Z", []);
  var nestHost = rt.invokeVirtual(recClsObj, "getNestHost", "()Ljava/lang/Class;", []);
  var nestMembers = rt.invokeVirtual(rt.getClassObject("com/example/j25/Switch25Helper"), "getNestMembers", "()[Ljava/lang/Class;", []);
  function makeRec(fl, sc, tg) {{
    var r = rt.newInstance(recClsName);
    rt.invokeSpecial(r, recClsName, "<init>", "(ZDLjava/lang/String;)V", [fl ? 1 : 0, sc, tg]);
    return r;
  }}
  var r1 = makeRec(true, 2.5, "ok");
  var r2 = makeRec(true, 2.5, "ok");
  var rDiff = makeRec(false, 2.5, "ok");
  var rNaN1 = makeRec(true, NaN, "n");
  var rNaN2 = makeRec(true, NaN, "n");
  var rPos0 = makeRec(false, 0.0, "z");
  var rNeg0 = makeRec(false, -0.0, "z");
  var recEqSame = rt.invokeVirtual(r1, "equals", "(Ljava/lang/Object;)Z", [r2]);
  var recEqDiff = rt.invokeVirtual(r1, "equals", "(Ljava/lang/Object;)Z", [rDiff]);
  var recEqNaN = rt.invokeVirtual(rNaN1, "equals", "(Ljava/lang/Object;)Z", [rNaN2]);
  var recEqZero = rt.invokeVirtual(rPos0, "equals", "(Ljava/lang/Object;)Z", [rNeg0]);
  var recHc1 = rt.invokeVirtual(r1, "hashCode", "()I", []);
  var recHc2 = rt.invokeVirtual(r2, "hashCode", "()I", []);
  var recStr = rt.invokeVirtual(r1, "toString", "()Ljava/lang/String;", []);
  check("java25_record_objectmethods_and_nest",
    recIsRec === 1 && recComps && recComps.length === 3 &&
    rt.invokeVirtual(recComps[0], "getName", "()Ljava/lang/String;", []) === "flag" &&
    nestHost && nestHost._internalName === "com/example/j25/Switch25Helper" &&
    nestMembers && nestMembers.length === 2 &&
    recEqSame === 1 && recEqDiff === 0 && recEqNaN === 1 && recEqZero === 0 &&
    recHc1 === recHc2 && recStr === "Java25Record[flag=true, score=2.5, tag=ok]",
    "eq=" + [recEqSame, recEqDiff, recEqNaN, recEqZero].join(",") + " hc=" + recHc1 + "/" + recHc2 + " str=" + recStr);

  // Java 17+ PermittedSubclasses (isSealed / getPermittedSubclasses) + JVMS 6.5 invokespecial default interface method
  var shapeClsObj = rt.getClassObject("com/example/j25/SealedShape");
  var isSealed = rt.invokeVirtual(shapeClsObj, "isSealed", "()Z", []);
  var permSubs = rt.invokeVirtual(shapeClsObj, "getPermittedSubclasses", "()[Ljava/lang/Class;", []);
  var circObj = rt.newInstance("com/example/j25/SealedCircle");
  rt.invokeSpecial(circObj, "com/example/j25/SealedCircle", "<init>", "()V", []);
  var supDefArea = rt.invokeVirtual(circObj, "superDefaultArea", "()I", []);
  check("java25_sealed_and_invokespecial_default_iface",
    isSealed === 1 && permSubs && permSubs.length === 2 && supDefArea === 42,
    "sealed=" + isSealed + " subs=" + (permSubs && permSubs.length) + " superDefaultArea=" + supDefArea);

  // JVMS 4.7.9.1 Signature generic reflection + synthetic LambdaMetafactory ParameterizedType (typetools/GlitchCore)
  var gpClsObj = rt.getClassObject("com/example/j25/GenericPacket");
  var spClsObj = rt.getClassObject("com/example/j25/SyncPacket");
  var gpTps = rt.invokeVirtual(gpClsObj, "getTypeParameters", "()[Ljava/lang/reflect/TypeVariable;", []);
  var spGIfaces = rt.invokeVirtual(spClsObj, "getGenericInterfaces", "()[Ljava/lang/reflect/Type;", []);
  var spIface0 = spGIfaces && spGIfaces[0];
  var spRaw = spIface0 && rt.isInstanceOf(spIface0, "java/lang/reflect/ParameterizedType")
    ? rt.invokeInterface(spIface0, "java/lang/reflect/ParameterizedType", "getRawType", "()Ljava/lang/reflect/Type;", []) : null;
  var spArgs = spIface0 && rt.isInstanceOf(spIface0, "java/lang/reflect/ParameterizedType")
    ? rt.invokeInterface(spIface0, "java/lang/reflect/ParameterizedType", "getActualTypeArguments", "()[Ljava/lang/reflect/Type;", []) : null;
  var namesField = rt.invokeVirtual(spClsObj, "getDeclaredField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;", ["names"]);
  var namesGType = rt.invokeVirtual(namesField, "getGenericType", "()Ljava/lang/reflect/Type;", []);
  var namesGArgs = namesGType && rt.isInstanceOf(namesGType, "java/lang/reflect/ParameterizedType")
    ? rt.invokeInterface(namesGType, "java/lang/reflect/ParameterizedType", "getActualTypeArguments", "()[Ljava/lang/reflect/Type;", []) : null;
  var lamObj = rt.invokeStatic("com/example/j25/SyncPacket", "makeListener", "()Ljava/util/function/Consumer;", []);
  var lamCls = rt.invokeVirtual(lamObj, "getClass", "()Ljava/lang/Class;", []);
  var lamSynth = rt.invokeVirtual(lamCls, "isSynthetic", "()Z", []);
  var lamGIfaces = rt.invokeVirtual(lamCls, "getGenericInterfaces", "()[Ljava/lang/reflect/Type;", []);
  var lamPt = lamGIfaces && lamGIfaces[0];
  var lamArgs = lamPt && rt.isInstanceOf(lamPt, "java/lang/reflect/ParameterizedType")
    ? rt.invokeInterface(lamPt, "java/lang/reflect/ParameterizedType", "getActualTypeArguments", "()[Ljava/lang/reflect/Type;", []) : null;
  check("java25_generic_signature_and_lambda_reflection",
    gpTps && gpTps.length === 1 && rt.invokeInterface(gpTps[0], "java/lang/reflect/TypeVariable", "getName", "()Ljava/lang/String;", []) === "T" &&
    spRaw === gpClsObj && spArgs && spArgs.length === 1 && spArgs[0] === spClsObj &&
    namesGArgs && namesGArgs.length === 1 && namesGArgs[0]._internalName === "java/lang/String" &&
    lamSynth === 1 && lamArgs && lamArgs.length === 1 && lamArgs[0] === spClsObj,
    "spArg=" + (spArgs && spArgs[0] && spArgs[0]._internalName) + " fieldArg=" + (namesGArgs && namesGArgs[0] && namesGArgs[0]._internalName) + " lamArg=" + (lamArgs && lamArgs[0] && lamArgs[0]._internalName));

  // Java 21-25 SwitchBootstraps.typeSwitch (String, Integer/Short, Class, CONSTANT_Dynamic EnumDesc) + enumSwitch
  var swCls = "com/example/j25/Switch25Helper";
  var sqObj = rt.newInstance("com/example/j25/SealedSquare");
  rt.invokeSpecial(sqObj, "com/example/j25/SealedSquare", "<init>", "()V", []);
  var colorRed = rt.getStatic("com/example/j25/ColorEnum", "RED", "Lcom/example/j25/ColorEnum;");
  var colorBlue = rt.getStatic("com/example/j25/ColorEnum", "BLUE", "Lcom/example/j25/ColorEnum;");
  var tsNull = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [null]);
  var tsStr = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", ["alpha"]);
  var tsInt = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [{{ __cls: "java/lang/Integer", value: 42 }}]);
  var tsShort = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [{{ __cls: "java/lang/Short", value: 42 }}]);
  var tsCirc = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [circObj]);
  var tsSq = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [sqObj]);
  var tsEnum = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", [colorRed]);
  var tsMiss = rt.invokeStatic(swCls, "classify", "(Ljava/lang/Object;)I", ["other"]);
  var esRed = rt.invokeStatic(swCls, "switchEnum", "(Lcom/example/j25/ColorEnum;)I", [colorRed]);
  var esBlue = rt.invokeStatic(swCls, "switchEnum", "(Lcom/example/j25/ColorEnum;)I", [colorBlue]);
  var esNull = rt.invokeStatic(swCls, "switchEnum", "(Lcom/example/j25/ColorEnum;)I", [null]);
  check("java25_switchbootstraps_and_condy_enumdesc",
    tsNull === -1 && tsStr === 0 && tsInt === 1 && tsShort === 1 &&
    tsCirc === 2 && tsSq === 3 && tsEnum === 4 && tsMiss === 5 &&
    esRed === 0 && esBlue === 1 && esNull === -1,
    "typeSwitch=" + [tsNull, tsStr, tsInt, tsShort, tsCirc, tsSq, tsEnum, tsMiss].join(",") + " enumSwitch=" + [esRed, esBlue, esNull].join(","));

  // checkcast stub-ancestor tolerance (allows cast on soft-stubbed hierarchy, still rejects real mismatch!)
  var subStub = rt.newInstance("com/example/j25/SubOfUnknownStub");
  rt.invokeSpecial(subStub, "com/example/j25/SubOfUnknownStub", "<init>", "()V", []);
  var castStubOk = rt.invokeStatic("com/example/j25/SyncPacket", "castToStubIface", "(Ljava/lang/Object;)Lcom/example/j25/MissingStubIface;", [subStub]) === subStub;
  var castRealThrows = false;
  try {{
    rt.invokeStatic("com/example/j25/SyncPacket", "castToSquare", "(Ljava/lang/Object;)Lcom/example/j25/SealedSquare;", [circObj]);
  }} catch (ce) {{
    castRealThrows = !!(ce && ce.__cls === "java/lang/ClassCastException");
  }}
  check("checkcast_stub_ancestor_and_strict_known",
    castStubOk && castRealThrows,
    "castStubOk=" + castStubOk + " castRealThrows=" + castRealThrows);

  // overwriteMethod + compiled wrapper without __direct (makeStaticInvoker packing) + IC invalidation
  var addBefore = rt.invokeStatic(swCls, "callAddTwo", "(II)I", [3, 4]);
  var wrappedAdd = function (selfObj, argsArr) {{ return ((argsArr[0] | 0) * (argsArr[1] | 0)) | 0; }};
  wrappedAdd.__isCompiled = true;
  rt.overwriteMethod(swCls, "addTwo", "(II)I", wrappedAdd);
  var addAfter = rt.invokeStatic(swCls, "callAddTwo", "(II)I", [3, 4]);
  check("overwriteMethod_compiled_wrapper_and_ic_invalidation",
    addBefore === 7 && addAfter === 12,
    "before=" + addBefore + " after=" + addAfter);

  // New JDK / Fastutil / Commons IO / Codec stdlib coverage
  var eSet = rt.invokeStatic("java/util/EnumSet", "allOf", "(Ljava/lang/Class;)Ljava/util/EnumSet;", [rt.getClassObject("com/example/j25/ColorEnum")]);
  var eSetSize = rt.invokeInterface(eSet, "java/util/Set", "size", "()I", []);
  var eSetIt = rt.invokeInterface(eSet, "java/lang/Iterable", "iterator", "()Ljava/util/Iterator;", []);
  var eSetHasNext = rt.invokeInterface(eSetIt, "java/util/Iterator", "hasNext", "()Z", []);
  var intSum = rt.invokeInterface(
    rt.invokeStatic("java/util/stream/IntStream", "range", "(II)Ljava/util/stream/IntStream;", [1, 6]),
    "java/util/stream/IntStream", "sum", "()I", []
  );
  var wr = rt.newInstance("java/lang/ref/WeakReference");
  rt.invokeSpecial(wr, "java/lang/ref/WeakReference", "<init>", "(Ljava/lang/Object;)V", ["weak-val"]);
  var wrGet = rt.invokeVirtual(wr, "get", "()Ljava/lang/Object;", []);
  var privAct = {{
    __cls: "java/security/PrivilegedAction",
    __interfaces: ["java/security/PrivilegedAction"],
    __samMethodMap: {{ "run()Ljava/lang/Object;": function () {{ return "priv-ok"; }} }}
  }};
  var privOut = rt.invokeStatic("java/security/AccessController", "doPrivileged", "(Ljava/security/PrivilegedAction;)Ljava/lang/Object;", [privAct]);
  var i2o = rt.newInstance("it/unimi/dsi/fastutil/ints/Int2ObjectOpenHashMap");
  rt.invokeSpecial(i2o, "it/unimi/dsi/fastutil/ints/Int2ObjectOpenHashMap", "<init>", "()V", []);
  rt.invokeVirtual(i2o, "put", "(ILjava/lang/Object;)Ljava/lang/Object;", [7, "seven"]);
  var i2oVal = rt.invokeVirtual(i2o, "get", "(I)Ljava/lang/Object;", [7]);
  var customOps = {{
    __cls: "com/mojang/serialization/DynamicOps",
    __interfaces: ["com/mojang/serialization/DynamicOps"],
    __samMethodMap: {{ "emptyMap()Ljava/lang/Object;": function () {{ return "custom-empty-map"; }} }}
  }};
  var encRes = rt.invokeInterface(idCodec, "com/mojang/serialization/Codec", "encodeStart", "(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;", [customOps, {{ __cls: "DummyPojo" }}]);
  var encVal = rt.invokeVirtual(rt.invokeInterface(encRes, "com/mojang/serialization/DataResult", "result", "()Ljava/util/Optional;", []), "orElse", "(Ljava/lang/Object;)Ljava/lang/Object;", [null]);
  var supEx = rt.makeException("java/lang/RuntimeException", "outer");
  var supInner = rt.makeException("java/lang/IllegalStateException", "inner");
  rt.invokeVirtual(supEx, "addSuppressed", "(Ljava/lang/Throwable;)V", [supInner]);
  var supArr = rt.invokeVirtual(supEx, "getSuppressed", "()[Ljava/lang/Throwable;", []);
  var tmpFile = rt.newInstance("java/io/File");
  rt.invokeSpecial(tmpFile, "java/io/File", "<init>", "(Ljava/lang/String;)V", ["/config/selfcheck_fu.txt"]);
  rt.invokeStatic("org/apache/commons/io/FileUtils", "write", "(Ljava/io/File;Ljava/lang/CharSequence;)V", [tmpFile, "hello-bop"]);
  var fuRead = rt.invokeStatic("org/apache/commons/io/FileUtils", "readFileToString", "(Ljava/io/File;)Ljava/lang/String;", [tmpFile]);
  check("stdlib_enumset_intstream_ref_access_fastutil_fileutils_codec",
    eSetSize === 2 && !!eSetHasNext && intSum === 15 && wrGet === "weak-val" &&
    privOut === "priv-ok" && i2oVal === "seven" && encVal === "custom-empty-map" &&
    supArr && supArr.length === 1 && supArr[0] === supInner && fuRead === "hello-bop",
    "eSet=" + eSetSize + " intSum=" + intSum + " wr=" + wrGet + " priv=" + privOut + " i2o=" + i2oVal + " enc=" + encVal + " fu=" + fuRead);

  T.unloadMod("java25_reg");

  // --- Suite 3: Mixin 0.8.7 + MixinExtras 0.5.0 bytecode weaving, IMixinConfigPlugin, @Implements, @Pseudo, @Restriction & rollback ---
  var mxStr = g.atob({json.dumps(mx_b64)});
  var mxBytes = new Uint8Array(mxStr.length);
  for (var mxi = 0; mxi < mxStr.length; mxi++) mxBytes[mxi] = mxStr.charCodeAt(mxi) & 0xFF;
  var mxRep = T.loadJar("mixin_full_test", mxBytes, {{ id: "mixin_full_test", name: "MixinFull", version: "1.0.0" }});
  check("mixin_087_extras_zero_unsupported_and_plugin",
    mxRep && mxRep.ok && mxRep.mixinsAttached >= 5 && mxRep.mixinsUnsupported === 0 &&
    rt.getStatic("com/example/mx/TestPlugin", "onLoadPkg") === "com.example.mx.mixin",
    "attached=" + (mxRep && mxRep.mixinsAttached) + " unsup=" + (mxRep && mxRep.mixinsUnsupported) + " onLoadPkg=" + rt.getStatic("com/example/mx/TestPlugin", "onLoadPkg"));

  var calcInst = rt.newInstance("com/example/mx/CalcTarget");
  rt.invokeSpecial(calcInst, "com/example/mx/CalcTarget", "<init>", "()V", []);
  var compVal = rt.invokeVirtual(calcInst, "compute", "(I)I", [5]);
  var constVal = rt.invokeVirtual(calcInst, "constantMath", "(I)I", [5]);
  var gatedVal = rt.invokeVirtual(calcInst, "gated", "(I)I", [9]);
  var seHits = rt.getStatic("com/example/mx/CalcTarget", "sideEffectHits");
  var headHits = rt.getStatic("com/example/mx/mixin/CalcMixin", "headHits");
  var blockedHits = rt.getStatic("com/example/mx/mixin/BlockedMixin", "blockedHits");
  var implTag = rt.invokeInterface(calcInst, "com/example/mx/TaggedApi", "getTag", "()I", []);
  check("mixin_087_extras_bytecode_weaving_semantics",
    compVal === 63 && constVal === 105 && gatedVal === 9 && seHits === 0 && headHits === 1 && blockedHits === 0 && implTag === 777,
    "compute(5)=" + compVal + " constantMath(5)=" + constVal + " gated(9)=" + gatedVal + " seHits=" + seHits + " headHits=" + headHits + " blockedHits=" + blockedHits + " implTag=" + implTag);

  // Verify unloading rolls back bytecode weaves cleanly (cross-mod weave & unload on a live class)
  T.unloadMod("mixin_full_test");
  var crossTargetUnloaded = !rt.classDefs || !rt.classDefs["com/example/mx/CalcTarget"];
  // Reload CalcTarget via mod_base (no mixins) and apply a runtime weave owned by mod_overlay, then unload mod_overlay
  var ovlRes = T.loadJar("mixin_full_test", mxBytes, {{ id: "mixin_full_test", name: "MixinFull", version: "1.0.0" }});
  var calcBeforeRb = rt.newInstance("com/example/mx/CalcTarget");
  rt.invokeSpecial(calcBeforeRb, "com/example/mx/CalcTarget", "<init>", "()V", []);
  var beforeRb = rt.invokeVirtual(calcBeforeRb, "constantMath", "(I)I", [5]);
  rt.addMethodWeave("com/example/mx/CalcTarget", "constantMath", "(I)I", {{
    modId: "__rb_overlay__", kind: "ModifyReturnValue", priority: 2000,
    run: function (mCtx, rv) {{ return rv + 1000; }}
  }});
  var withOvl = rt.invokeVirtual(calcBeforeRb, "constantMath", "(I)I", [5]);
  rt.unregisterMod("__rb_overlay__");
  var afterRb = rt.invokeVirtual(calcBeforeRb, "constantMath", "(I)I", [5]);
  T.unloadMod("mixin_full_test");
  check("mixin_unload_rollback_restores_original_bytecode",
    crossTargetUnloaded && ovlRes && ovlRes.ok && beforeRb === 105 && withOvl === 1105 && afterRb === 105,
    "unloaded=" + crossTargetUnloaded + " before=" + beforeRb + " withOvl=" + withOvl + " after=" + afterRb);

  // --- Suite 4: Bridge 64-bit hook bitmask, epoch, dispatchChatSendEx, 6-field FogData, durability tooltip, key/block/simple events ---
  var ep0 = B.getHookEpoch();
  var fogSeen = null;
  var keySeen = null;
  var blockSeen = null;
  var tipDamageSeen = -1;
  var ctxRef = rt.__bridgeCtx;
  rt.registerHook("__sc_bit__", "chatSend", function (ev) {{
    if (ev.message === "cancel_me") {{ ev.cancelled = true; }}
    else {{ ev.message = "[rewritten] " + ev.message; }}
  }});
  rt.registerHook("__sc_bit__", "fogSetup", function (ev) {{
    ev.fogData.skyEnd = 512;
    ev.fogData.cloudEnd = 768;
    fogSeen = ev.fogData;
  }});
  rt.registerHook("__sc_bit__", "key", function (ev) {{ keySeen = ev.key; ev.cancelled = (ev.key === 75); }});
  rt.registerHook("__sc_bit__", "blockUse", function (ev) {{ blockSeen = ev.pos && ev.pos.x + "," + ev.pos.y + "," + ev.pos.z; ev.cancelled = true; }});
  rt.registerHook("__sc_bit__", "tooltipRender", function (ev) {{
    tipDamageSeen = rt.invokeVirtual(ev.itemStack, "getDamageValue", "()I", []);
    rt.invokeInterface(ev.list, "java/util/List", "add", "(Ljava/lang/Object;)Z", ["Extra Durability Line"]);
  }});
  if (ctxRef) {{ ctxRef._hookEpoch = (ctxRef._hookEpoch + 1) | 0; }}
  var ep1 = B.getHookEpoch();
  var maskLo = B.getHookBitmaskLo();
  var maskHi = B.getHookBitmaskHi();
  var hasReal = B.hasAnyRealHooks();
  var rwMsg = B.dispatchChatSendEx("hello");
  var cnMsg = B.dispatchChatSendEx("cancel_me");
  var fogOut = B.dispatchFogSetup(10, 100, 128, 20, 110, 200, 300);
  var keyCancel = B.dispatchKey(75, 0, 1, 0);
  var blkCancel = B.dispatchBlockAction("blockUse", 10, 64, -5);
  var tipOut = B.dispatchTooltip("minecraft:diamond_pickaxe", 1, ["Diamond Pickaxe"], 10, 20, 42, 1561);
  rt.unregisterMod("__sc_bit__");
  var maskHiAfter = B.getHookBitmaskHi();
  var ep2 = B.getHookEpoch();
  check("bridge_bitmask_epoch_and_new_mc263_dispatchers",
    ep1 > ep0 && ep2 > ep1 && hasReal &&
    ((maskLo & (1 << 23)) !== 0) && ((maskLo & (1 << 30)) !== 0) &&
    ((maskHi & (1 << 0)) !== 0) && ((maskHi & (1 << 5)) !== 0) && ((maskHi & (1 << 17)) !== 0) &&
    ((maskHiAfter & ((1 << 0) | (1 << 5) | (1 << 17))) === 0) &&
    rwMsg === "[rewritten] hello" && cnMsg === null &&
    fogOut && fogOut.skyEnd === 512 && fogOut.cloudEnd === 768 &&
    keyCancel === true && keySeen === 75 &&
    blkCancel === true && blockSeen === "10,64,-5" &&
    tipDamageSeen === 42 && Array.isArray(tipOut) && tipOut.length >= 2,
    "ep=" + ep0 + "->" + ep1 + "->" + ep2 + " real=" + hasReal + " lo=" + maskLo + " hi=" + maskHi + "->" + maskHiAfter + " rw=" + rwMsg + " cn=" + cnMsg + " fogSky=" + (fogOut && fogOut.skyEnd) + " key=" + keySeen + " blk=" + blockSeen + " tipDmg=" + tipDamageSeen);

  // --- Suite 5: New JDK bitwise/UnicodeBlock/String.chars + MC 26.3 enums, DebugScreenEntries, ID_MAPPER, BrushableBlock & Registry.entrySet ---
  var lnlz = rt.invokeStatic("java/lang/Long", "numberOfLeadingZeros", "(J)I", [BigInt(1)]);
  var ibc = rt.invokeStatic("java/lang/Integer", "bitCount", "(I)I", [0xF0F]);
  var ubLat = rt.invokeStatic("java/lang/Character$UnicodeBlock", "of", "(I)Ljava/lang/Character$UnicodeBlock;", [65]);
  var ubCjk = rt.invokeStatic("java/lang/Character$UnicodeBlock", "of", "(I)Ljava/lang/Character$UnicodeBlock;", [0x4E00]);
  var strCharsSum = rt.invokeInterface(rt.invokeVirtual("ABC", "chars", "()Ljava/util/stream/IntStream;", []), "java/util/stream/IntStream", "sum", "()I", []);
  var planeH = rt.getStatic("net/minecraft/core/Direction$Plane", "HORIZONTAL");
  var planeLen = rt.invokeVirtual(planeH, "length", "()I", []);
  var sndSrc = rt.getStatic("net/minecraft/sounds/SoundSource", "MASTER");
  var dbgMap = rt.getStatic("net/minecraft/client/gui/components/debug/DebugScreenEntries", "ENTRIES_BY_ID");
  rt.invokeInterface(dbgMap, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", ["k1", "v1"]);
  var dbgGot = rt.invokeInterface(dbgMap, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", ["k1"]);
  var susSand = rt.getStatic("net/minecraft/world/level/block/Blocks", "SUSPICIOUS_SAND");
  var susIsBrush = !!(susSand && susSand.__cls === "net/minecraft/world/level/block/BrushableBlock");
  var selMapper = rt.getStatic("net/minecraft/client/renderer/item/properties/select/SelectItemModelProperties", "ID_MAPPER");
  var blkReg = rt.getStatic("net/minecraft/core/registries/BuiltInRegistries", "BLOCK");
  var stoneId = rt.invokeStatic("net/minecraft/resources/Identifier", "parse", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["minecraft:suspicious_sand"]);
  rt.invokeStatic("net/minecraft/core/Registry", "register", "(Lnet/minecraft/core/Registry;Lnet/minecraft/resources/Identifier;Ljava/lang/Object;)Ljava/lang/Object;", [blkReg, stoneId, susSand]);
  var regEntries = rt.invokeInterface(blkReg, "net/minecraft/core/Registry", "entrySet", "()Ljava/util/Set;", []);
  var regIt = rt.invokeInterface(regEntries, "java/lang/Iterable", "iterator", "()Ljava/util/Iterator;", []);
  var regFirstKeyCls = "";
  if (rt.invokeInterface(regIt, "java/util/Iterator", "hasNext", "()Z", [])) {{
    var e0 = rt.invokeInterface(regIt, "java/util/Iterator", "next", "()Ljava/lang/Object;", []);
    var k0 = rt.invokeInterface(e0, "java/util/Map$Entry", "getKey", "()Ljava/lang/Object;", []);
    regFirstKeyCls = k0 && k0.__cls ? k0.__cls : "";
  }}
  check("stdlib_pass2_and_mc263_enums_and_registries",
    lnlz === 63 && ibc === 8 && ubLat && ubCjk && ubLat !== ubCjk && strCharsSum === 198 &&
    planeLen === 4 && sndSrc && sndSrc.__cls === "net/minecraft/sounds/SoundSource" &&
    dbgGot === "v1" && susIsBrush === true && !!selMapper && regFirstKeyCls === "net/minecraft/resources/ResourceKey",
    "lnlz=" + lnlz + " ibc=" + ibc + " chars=" + strCharsSum + " planeLen=" + planeLen + " dbg=" + dbgGot + " brush=" + susIsBrush + " regKeyCls=" + regFirstKeyCls);

  // --- Suite 6: Systemic Fabric API, Brigadier CommandSyntaxException, SDL3 InputConstants, JOML, SmoothDouble, GameRules & Camera/Mouse Hooks ---
  // 6a. Brigadier CommandDispatcher throws CommandSyntaxException (BUILT_IN_EXCEPTIONS.dispatcherUnknownCommand) on unknown commands
  //     and chatSend/commandSend remain cleanly separated when client commands are registered.
  var disp = rt.newInstance("com/mojang/brigadier/CommandDispatcher");
  rt.invokeSpecial(disp, "com/mojang/brigadier/CommandDispatcher", "<init>", "()V", []);
  var brigThrew = false, brigMatchesUnknown = false;
  try {{
    rt.invokeVirtual(disp, "execute", "(Ljava/lang/String;Ljava/lang/Object;)I", ["nonexistent_vanilla_cmd", null]);
  }} catch (eBrig) {{
    brigThrew = !!(eBrig && (eBrig.__cls === "com/mojang/brigadier/exceptions/CommandSyntaxException" || (eBrig.javaException && eBrig.javaException.__cls === "com/mojang/brigadier/exceptions/CommandSyntaxException")));
    var jBrig = (eBrig && eBrig.javaException) ? eBrig.javaException : eBrig;
    var exType = jBrig ? rt.invokeVirtual(jBrig, "getType", "()Lcom/mojang/brigadier/exceptions/CommandExceptionType;", []) : null;
    var builtIns = rt.getStatic("com/mojang/brigadier/exceptions/CommandSyntaxException", "BUILT_IN_EXCEPTIONS");
    var unkType = builtIns ? rt.invokeInterface(builtIns, "com/mojang/brigadier/exceptions/BuiltInExceptionProvider", "dispatcherUnknownCommand", "()Lcom/mojang/brigadier/exceptions/SimpleCommandExceptionType;", []) : null;
    brigMatchesUnknown = !!(exType && unkType && exType === unkType);
  }}
  var cmdExecHits = 0;
  var cmdEvt = rt.getStatic("net/fabricmc/fabric/api/client/command/v2/ClientCommandRegistrationCallback", "EVENT");
  var scCmdCb = {{
    __cls: "net/fabricmc/fabric/api/client/command/v2/ClientCommandRegistrationCallback",
    __interfaces: ["net/fabricmc/fabric/api/client/command/v2/ClientCommandRegistrationCallback"],
    register: function (d) {{
      var lit = rt.invokeStatic("net/fabricmc/fabric/api/client/command/v2/ClientCommandManager", "literal", "(Ljava/lang/String;)Lcom/mojang/brigadier/builder/LiteralArgumentBuilder;", ["sc_ping"]);
      rt.invokeVirtual(lit, "executes", "(Lcom/mojang/brigadier/Command;)Lcom/mojang/brigadier/builder/ArgumentBuilder;", [{{
        __cls: "com/mojang/brigadier/Command",
        __interfaces: ["com/mojang/brigadier/Command"],
        run: function () {{ cmdExecHits++; return 1; }}
      }}]);
      rt.invokeVirtual(d, "register", "(Lcom/mojang/brigadier/builder/LiteralArgumentBuilder;)Lcom/mojang/brigadier/tree/LiteralCommandNode;", [lit]);
    }}
  }};
  rt.invokeInterface(cmdEvt, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [scCmdCb]);
  var scChatPass = B.dispatchChatSendEx("hello world");
  var scVanillaCmdPass = B.dispatchCommandSendEx("gamemode creative");
  var scClientCmdCancel = B.dispatchCommandSendEx("sc_ping");
  check("brigadier_exception_and_chat_command_separation",
    brigThrew && brigMatchesUnknown && scChatPass === "hello world" && scVanillaCmdPass === "gamemode creative" && scClientCmdCancel === null && cmdExecHits === 1,
    "threw=" + brigThrew + " unk=" + brigMatchesUnknown + " chat=" + scChatPass + " vanilla=" + scVanillaCmdPass + " client=" + scClientCmdCancel + " hits=" + cmdExecHits);

  // 6b. EventFactory.createArrayBacked passes a typed listener array and attachMixins skips official Fabric API internal mixin packages
  var seenArrCls = "";
  var runnableClsObj = rt.getClassObject("java/lang/Runnable");
  var efEvt = rt.invokeStatic("net/fabricmc/fabric/api/event/EventFactory", "createArrayBacked",
    "(Ljava/lang/Class;Ljava/util/function/Function;)Lnet/fabricmc/fabric/api/event/Event;",
    [runnableClsObj, {{
      __cls: "java/util/function/Function",
      __interfaces: ["java/util/function/Function"],
      __samMethodMap: {{
        "apply(Ljava/lang/Object;)Ljava/lang/Object;": function (arr) {{
          seenArrCls = (arr && arr.__cls) ? arr.__cls : "";
          return {{ __cls: "java/lang/Runnable", __interfaces: ["java/lang/Runnable"], __samMethodMap: {{ "run()V": function () {{}} }} }};
        }}
      }}
    }}]);
  var efInv = rt.invokeVirtual(efEvt, "invoker", "()Ljava/lang/Object;", []);
  var fapiSkipRep = B.attachMixins(rt, {{ id: "fabric-command-api-v2" }}, [{{ package: "net.fabricmc.fabric.mixin.command.client", client: ["ClientPacketListenerMixin"] }}], {{}});
  check("eventfactory_typed_array_and_fabric_internal_mixin_skip",
    seenArrCls === "[Ljava/lang/Runnable;" && !!efInv && fapiSkipRep && fapiSkipRep.attached.length === 0 && fapiSkipRep.skipped.length >= 1,
    "arrCls=" + seenArrCls + " inv=" + !!efInv + " skipped=" + (fapiSkipRep && fapiSkipRep.skipped.length));

  // 6c. MC 26.3 SDL3 InputConstants/KeyMapping, JOML math, SmoothDouble, ReferenceArrayList, ComponentContents, OptionInstance.caption, GameRules, DebugScreenEntryList
  var sdlKeyI = rt.getStatic("com/mojang/blaze3d/platform/InputConstants", "KEY_I");
  var sdlTypeKb = rt.getStatic("com/mojang/blaze3d/platform/InputConstants$Type", "KEYBOARD");
  var kmCat = rt.getStatic("net/minecraft/client/KeyMapping$Category", "MISC");
  var sdlKm = rt.newInstance("net/minecraft/client/KeyMapping");
  rt.invokeSpecial(sdlKm, "net/minecraft/client/KeyMapping", "<init>", "(Ljava/lang/String;ILnet/minecraft/client/KeyMapping$Category;)V", ["key.selfcheck.sdl", sdlKeyI, kmCat]);
  B.dispatchKey(12, 0, 1, 0);
  var sdlDown = !!rt.invokeVirtual(sdlKm, "isDown", "()Z", []);
  var sdlClick = !!rt.invokeVirtual(sdlKm, "consumeClick", "()Z", []);
  B.dispatchKey(12, 0, 0, 0);
  var sdlUp = !rt.invokeVirtual(sdlKm, "isDown", "()Z", []);

  var v3a = rt.newInstance("org/joml/Vector3d");
  rt.invokeSpecial(v3a, "org/joml/Vector3d", "<init>", "(DDD)V", [1, 0, 0]);
  rt.invokeVirtual(v3a, "rotateY", "(D)Lorg/joml/Vector3d;", [Math.PI / 2]);
  var v3z = rt.invokeVirtual(v3a, "z", "()D", []);
  var qf = rt.newInstance("org/joml/Quaternionf");
  rt.invokeSpecial(qf, "org/joml/Quaternionf", "<init>", "()V", []);
  rt.invokeVirtual(qf, "rotationYXZ", "(FFF)Lorg/joml/Quaternionf;", [0, 0, Math.PI / 2]);
  var sd = rt.newInstance("net/minecraft/util/SmoothDouble");
  rt.invokeSpecial(sd, "net/minecraft/util/SmoothDouble", "<init>", "()V", []);
  var sdOut = rt.invokeVirtual(sd, "getNewDeltaValue", "(DD)D", [10.0, 0.5]);
  var ral = rt.newInstance("it/unimi/dsi/fastutil/objects/ReferenceArrayList");
  rt.invokeSpecial(ral, "it/unimi/dsi/fastutil/objects/ReferenceArrayList", "<init>", "()V", []);
  rt.invokeVirtual(ral, "add", "(Ljava/lang/Object;)Z", ["refItem"]);
  var ralSz = rt.invokeVirtual(ral, "size", "()I", []);
  var mcInst6 = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
  var opts6 = rt.getField(mcInst6, "net/minecraft/client/Minecraft", "options", "Lnet/minecraft/client/Options;");
  var gammaOpt6 = rt.invokeVirtual(opts6, "gamma", "()Lnet/minecraft/client/OptionInstance;", []);
  var gammaCap = rt.getField(gammaOpt6, "net/minecraft/client/OptionInstance", "caption", "Lnet/minecraft/network/chat/Component;");
  var gammaCont = rt.invokeInterface(gammaCap, "net/minecraft/network/chat/Component", "getContents", "()Lnet/minecraft/network/chat/ComponentContents;", []);
  var gammaKey = rt.invokeVirtual(gammaCont, "getKey", "()Ljava/lang/String;", []);
  var lvl6 = rt.getField(mcInst6, "net/minecraft/client/Minecraft", "level", "Lnet/minecraft/client/multiplayer/ClientLevel;");
  var gr6 = rt.invokeVirtual(lvl6, "getGameRules", "()Lnet/minecraft/world/level/gamerules/GameRules;", []);
  var natRegenRule = rt.getStatic("net/minecraft/world/level/gamerules/GameRules", "NATURAL_HEALTH_REGENERATION");
  var natRegenBoxed = rt.invokeVirtual(gr6, "get", "(Lnet/minecraft/world/level/gamerules/GameRule;)Ljava/lang/Object;", [natRegenRule]);
  var natRegenBool = !!rt.invokeVirtual(natRegenBoxed, "booleanValue", "()Z", []);
  var dbgEntries6 = rt.getField(mcInst6, "net/minecraft/client/Minecraft", "debugEntries", "Lnet/minecraft/client/gui/components/debug/DebugScreenEntryList;");
  var dbgVis = rt.invokeVirtual(dbgEntries6, "isOverlayVisible", "()Z", []);
  check("mc263_sdl3_joml_smoothdouble_option_caption_gamerules_debugentries",
    sdlKeyI === 12 && !!sdlTypeKb && sdlDown && sdlClick && sdlUp &&
    Math.abs(v3z + 1.0) < 1e-6 && Math.abs(qf.z - Math.SQRT1_2) < 1e-5 &&
    sdOut > 0 && ralSz === 1 && gammaKey === "options.gamma" && natRegenBool === true && dbgVis === 0,
    "sdlI=" + sdlKeyI + " d/c/u=" + sdlDown + "/" + sdlClick + "/" + sdlUp + " v3z=" + v3z + " qz=" + qf.z + " sd=" + sdOut + " ral=" + ralSz + " gKey=" + gammaKey + " natReg=" + natRegenBool + " dbgVis=" + dbgVis);

  // 6d. New WasmGC hook bits (22..25: commandSend, mouseMovement, mouseTurnPlayer, cameraAlign) and dispatchers
  var mvSeen = 0, tpSeen = 0, rollSet = 0.75;
  rt.registerHook("__sc_dabr__", "mouseMovement", function (ev) {{ mvSeen = ev.timeDelta; }});
  rt.registerHook("__sc_dabr__", "mouseTurnPlayer", function (ev) {{ tpSeen = ev.dx - ev.dy; ev.cancelled = true; }});
  rt.registerHook("__sc_dabr__", "cameraSetRoll", function (ev) {{ ev.value = rollSet; ev.returnValue = rollSet; }});
  if (ctxRef) {{ ctxRef._hookEpoch = (ctxRef._hookEpoch + 1) | 0; }}
  var hiDabr = B.getHookBitmaskHi();
  B.dispatchMouseMovement(0.025);
  var tpCancelled = B.dispatchMouseTurnPlayer(12.0, -4.0, 0.025);
  var camRollOut = B.dispatchCameraAlign(0.5, 45.0, -10.0, false, false, false);
  rt.unregisterMod("__sc_dabr__");
  check("camera_align_and_mouse_turn_player_hooks_bits_22_25",
    ((hiDabr & (1 << 23)) !== 0) && ((hiDabr & (1 << 24)) !== 0) && ((hiDabr & (1 << 25)) !== 0) &&
    Math.abs(mvSeen - 0.025) < 1e-6 && tpSeen === 16.0 && tpCancelled === true && Math.abs(camRollOut - 0.75) < 1e-6,
    "hi=0x" + hiDabr.toString(16) + " mv=" + mvSeen + " tp=" + tpSeen + " cancel=" + tpCancelled + " roll=" + camRollOut);

  // --- Suite 7: World/Chunk/Biome/Light/Entity/Resource Bridge, RenderPearl 2D Texture/Canvas Pipeline, Systemic Fixes & Honest Mod Diagnostics ---
  // 7a. World / Chunk / Block / MapColor / Biome / Light / Entity / Resource / chunkUnload bit 26
  var mc7 = rt.invokeStatic("net/minecraft/client/Minecraft", "getInstance", "()Lnet/minecraft/client/Minecraft;", []);
  var lvl7 = rt.getField(mc7, "net/minecraft/client/Minecraft", "level", "Lnet/minecraft/client/multiplayer/ClientLevel;");
  var minY7 = rt.invokeVirtual(lvl7, "getMinY", "()I", []);
  var height7 = rt.invokeVirtual(lvl7, "getHeight", "()I", []);
  var sea7 = rt.invokeVirtual(lvl7, "getSeaLevel", "()I", []);
  var chSrc7 = rt.invokeVirtual(lvl7, "getChunkSource", "()Lnet/minecraft/client/multiplayer/ClientChunkCache;", []);
  var chunk7 = rt.invokeVirtual(chSrc7, "getChunkNow", "(II)Lnet/minecraft/world/level/chunk/LevelChunk;", [0, 0]);
  var bp7 = rt.newInstance("net/minecraft/core/BlockPos");
  rt.invokeSpecial(bp7, "net/minecraft/core/BlockPos", "<init>", "(III)V", [2, 65, 3]);
  var bs7 = chunk7 ? rt.invokeVirtual(chunk7, "getBlockState", "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;", [bp7]) : null;
  var mcCol7 = bs7 ? rt.invokeVirtual(bs7, "getMapColor", "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/MapColor;", [lvl7, bp7]) : null;
  var mapRgb7 = mcCol7 ? rt.getField(mcCol7, "net/minecraft/world/level/material/MapColor", "col", "I") : 0;
  var skyLayer7 = rt.getStatic("net/minecraft/world/level/LightLayer", "SKY", "Lnet/minecraft/world/level/LightLayer;");
  var blkLayer7 = rt.getStatic("net/minecraft/world/level/LightLayer", "BLOCK", "Lnet/minecraft/world/level/LightLayer;");
  var skyB7 = rt.invokeVirtual(lvl7, "getBrightness", "(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", [skyLayer7, bp7]);
  var blkB7 = rt.invokeVirtual(lvl7, "getBrightness", "(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", [blkLayer7, bp7]);
  var bioHolder7 = rt.invokeVirtual(lvl7, "getBiome", "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;", [bp7]);
  var bioObj7 = bioHolder7 ? rt.invokeInterface(bioHolder7, "net/minecraft/core/Holder", "value", "()Ljava/lang/Object;", []) : null;
  var bioWater7 = bioObj7 ? rt.invokeVirtual(bioObj7, "getWaterColor", "()I", []) : 0;
  var entsIt7 = rt.invokeInterface(rt.invokeVirtual(lvl7, "entitiesForRendering", "()Ljava/lang/Iterable;", []), "java/lang/Iterable", "iterator", "()Ljava/util/Iterator;", []);
  var sawZombie7 = false;
  while (rt.invokeInterface(entsIt7, "java/util/Iterator", "hasNext", "()Z", [])) {{
    var e7 = rt.invokeInterface(entsIt7, "java/util/Iterator", "next", "()Ljava/lang/Object;", []);
    if (e7 && rt.invokeVirtual(e7, "getId", "()I", []) === 777) {{ sawZombie7 = true; }}
  }}
  var rm7 = rt.invokeVirtual(mc7, "getResourceManager", "()Lnet/minecraft/server/packs/resources/ResourceManager;", []);
  var resId7 = rt.invokeStatic("net/minecraft/resources/Identifier", "fromNamespaceAndPath", "(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["selfcheck", "test.txt"]);
  var resOpt7 = rt.invokeInterface(rm7, "net/minecraft/server/packs/resources/ResourceManager", "getResource", "(Lnet/minecraft/resources/Identifier;)Ljava/util/Optional;", [resId7]);
  var resPresent7 = !!(resOpt7 && rt.invokeVirtual(resOpt7, "isPresent", "()Z", []));
  var resFirstByte7 = -1;
  if (resPresent7) {{
    var resObj7 = rt.invokeVirtual(resOpt7, "get", "()Ljava/lang/Object;", []);
    var resStream7 = rt.invokeVirtual(resObj7, "open", "()Ljava/io/InputStream;", []);
    resFirstByte7 = rt.invokeVirtual(resStream7, "read", "()I", []);
  }}
  rt.registerHook("__sc_chunk__", "chunkUnload", function () {{}});
  if (ctxRef) {{ ctxRef._hookEpoch = (ctxRef._hookEpoch + 1) | 0; }}
  var hiChunk7 = B.getHookBitmaskHi();
  B.invalidateChunk(0, 0);
  rt.unregisterMod("__sc_chunk__");
  check("world_chunk_biome_light_entity_resource_bridge",
    minY7 === -64 && height7 === 384 && sea7 === 63 && !!chunk7 && mapRgb7 === 0x7FB238 &&
    skyB7 === 15 && blkB7 === 7 && bioWater7 === 0x3F76E4 && sawZombie7 &&
    resPresent7 && resFirstByte7 === 79 && ((hiChunk7 & (1 << 26)) !== 0) && scChunkQueries > 0,
    "minY=" + minY7 + " h=" + height7 + " rgb=0x" + mapRgb7.toString(16) + " light=" + skyB7 + "/" + blkB7 + " water=0x" + bioWater7.toString(16) + " zombie=" + sawZombie7 + " resB=" + resFirstByte7 + " hi26=" + ((hiChunk7 & (1 << 26)) !== 0));

  // 7b. NIO ByteBuffer, JOML Matrix4f, NativeImage, RenderPearl GpuDevice/GpuTexture/CommandEncoder -> Canvas2D blit
  var bb7 = rt.invokeStatic("java/nio/ByteBuffer", "allocateDirect", "(I)Ljava/nio/ByteBuffer;", [16]);
  var le7 = rt.getStatic("java/nio/ByteOrder", "LITTLE_ENDIAN", "Ljava/nio/ByteOrder;");
  rt.invokeVirtual(bb7, "order", "(Ljava/nio/ByteOrder;)Ljava/nio/ByteBuffer;", [le7]);
  rt.invokeVirtual(bb7, "putInt", "(I)Ljava/nio/ByteBuffer;", [0xFF38B27F | 0]);
  rt.invokeVirtual(bb7, "putInt", "(I)Ljava/nio/ByteBuffer;", [0xFFFF4040 | 0]);
  rt.invokeVirtual(bb7, "putInt", "(I)Ljava/nio/ByteBuffer;", [0xFF707070 | 0]);
  rt.invokeVirtual(bb7, "putInt", "(I)Ljava/nio/ByteBuffer;", [0xFF007C00 | 0]);
  rt.invokeVirtual(bb7, "rewind", "()Ljava/nio/Buffer;", []);
  var bbRead0 = rt.invokeVirtual(bb7, "getInt", "(I)I", [0]);
  var m47 = rt.newInstance("org/joml/Matrix4f");
  rt.invokeSpecial(m47, "org/joml/Matrix4f", "<init>", "()V", []);
  rt.invokeVirtual(m47, "translate", "(FFF)Lorg/joml/Matrix4f;", [10.0, 20.0, 0.0]);
  var v47 = rt.newInstance("org/joml/Vector4f");
  rt.invokeSpecial(v47, "org/joml/Vector4f", "<init>", "(FFFF)V", [1.0, 2.0, 0.0, 1.0]);
  rt.invokeVirtual(m47, "transform", "(Lorg/joml/Vector4f;)Lorg/joml/Vector4f;", [v47]);
  var ni7 = rt.newInstance("com/mojang/blaze3d/platform/NativeImage");
  rt.invokeSpecial(ni7, "com/mojang/blaze3d/platform/NativeImage", "<init>", "(IIZ)V", [2, 2, 1]);
  rt.invokeVirtual(ni7, "setPixel", "(III)V", [0, 0, 0xFF00FF00 | 0]);
  var niPx7 = rt.invokeVirtual(ni7, "getPixel", "(II)I", [0, 0]);
  var gpuDev7 = rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "getDevice", "()Lcom/mojang/renderpearl/api/device/GpuDevice;", []);
  var gpuFmt7 = rt.getStatic("com/mojang/renderpearl/api/textures/TextureFormat", "RGBA8", "Lcom/mojang/renderpearl/api/textures/TextureFormat;");
  var gpuTex7 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTexture", "(Ljava/lang/String;ILcom/mojang/renderpearl/api/textures/TextureFormat;IIII)Lcom/mojang/renderpearl/api/textures/GpuTexture;", ["sc_tex", 15, gpuFmt7, 2, 2, 1, 1]);
  var gpuView7 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTextureView", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;)Lcom/mojang/renderpearl/api/textures/GpuTextureView;", [gpuTex7]);
  var cmdEnc7 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createCommandEncoder", "()Lcom/mojang/renderpearl/api/commands/CommandEncoder;", []);
  rt.invokeInterface(cmdEnc7, "com/mojang/renderpearl/api/commands/CommandEncoder", "writeToTexture", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;Ljava/nio/ByteBuffer;IIIIII)V", [gpuTex7, bb7, 0, 0, 0, 0, 2, 2]);
  var blitsBefore7 = hudBlitCalls;
  var nzBefore7 = hudNonZeroBlits;
  rt.registerHook("__sc_blit__", "hudRender", function (ev) {{
    var gg = ev && ev.guiGraphics;
    if (gg) {{
      rt.invokeVirtual(gg, "innerBlit", "(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;IIIIFFFFI)V",
        [null, gpuView7, null, 4, 4, 36, 36, 0.0, 1.0, 0.0, 1.0, -1]);
    }}
  }});
  mockState.frameSeq++;
  B.renderHudOverlay({{ rt: rt, state: mockState, tickDelta: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true }});
  rt.unregisterMod("__sc_blit__");
  check("nio_joml_nativeimage_renderpearl_canvas2d_blit",
    bbRead0 === (0xFF38B27F | 0) && Math.abs(v47.x - 11.0) < 1e-4 && Math.abs(v47.y - 22.0) < 1e-4 &&
    niPx7 === (0xFF00FF00 | 0) && hudBlitCalls > blitsBefore7 && hudNonZeroBlits > nzBefore7,
    "bb0=0x" + (bbRead0 >>> 0).toString(16) + " v4=(" + v47.x + "," + v47.y + ") niPx=0x" + (niPx7 >>> 0).toString(16) + " blits=" + (hudBlitCalls - blitsBefore7) + " nzPx=" + (hudNonZeroBlits - nzBefore7));

  // 7c. Systemic fixes: CommonComponents, ModOrigin$Kind, relative Path.getFileName(), Method.invoke(null), isUnderWater vs inWater, ScreenExtensions, PlayerSprite/Component.object, CameraRenderState
  var ccDone7 = rt.getStatic("net/minecraft/network/chat/CommonComponents", "GUI_DONE", "Lnet/minecraft/network/chat/Component;");
  var moKindPath7 = rt.getStatic("net/fabricmc/loader/api/metadata/ModOrigin$Kind", "PATH", "Lnet/fabricmc/loader/api/metadata/ModOrigin$Kind;");
  var p7 = rt.invokeStatic("java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", ["/saves/MyWorld", []]);
  var pName7 = String(rt.invokeVirtual(rt.invokeInterface(p7, "java/nio/file/Path", "getFileName", "()Ljava/nio/file/Path;", []), "toString", "()Ljava/lang/String;", []));
  var intClsObj7 = rt.getClassObject("java/lang/Integer");
  var strClsObj7 = rt.getClassObject("java/lang/String");
  var parseIntM7 = rt.invokeVirtual(intClsObj7, "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", ["parseInt", [strClsObj7]]);
  var staticRefl7 = rt.invokeVirtual(parseIntM7, "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", [null, ["1234"]]);
  var staticReflVal7 = staticRefl7 ? rt.invokeVirtual(staticRefl7, "intValue", "()I", []) : -1;
  mockState.player.inWater = true; mockState.player.underWater = false; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var pl7 = rt.getField(mc7, "net/minecraft/client/Minecraft", "player", "Lnet/minecraft/client/player/LocalPlayer;");
  var uwSkim7 = !!rt.invokeVirtual(pl7, "isUnderWater", "()Z", []);
  mockState.player.underWater = true; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var uwSub7 = !!rt.invokeVirtual(pl7, "isUnderWater", "()Z", []);
  mockState.player.inWater = false; mockState.player.underWater = false; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var scr7 = B.makeScreenObj("TitleScreen", "Minecraft");
  var scrExt7 = rt.invokeStatic("net/fabricmc/fabric/impl/client/screen/ScreenExtensions", "getExtensions", "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/fabricmc/fabric/impl/client/screen/ScreenExtensions;", [scr7]);
  var scrBtns7 = scrExt7 ? rt.invokeInterface(scrExt7, "net/fabricmc/fabric/impl/client/screen/ScreenExtensions", "fabric_getButtons", "()Ljava/util/List;", []) : null;
  var gp7 = rt.newInstance("com/mojang/authlib/GameProfile");
  rt.invokeSpecial(gp7, "com/mojang/authlib/GameProfile", "<init>", "(Ljava/util/UUID;Ljava/lang/String;)V", [null, "Alex"]);
  var rp7 = rt.invokeStatic("net/minecraft/world/item/component/ResolvableProfile", "createResolved", "(Lcom/mojang/authlib/GameProfile;)Lnet/minecraft/world/item/component/ResolvableProfile;", [gp7]);
  var ps7 = rt.newInstance("net/minecraft/network/chat/contents/objects/PlayerSprite");
  rt.invokeSpecial(ps7, "net/minecraft/network/chat/contents/objects/PlayerSprite", "<init>", "(Lnet/minecraft/world/item/component/ResolvableProfile;Z)V", [rp7, 1]);
  var objComp7 = rt.invokeStatic("net/minecraft/network/chat/Component", "object", "(Lnet/minecraft/network/chat/contents/objects/ObjectInfo;)Lnet/minecraft/network/chat/MutableComponent;", [ps7]);
  var crs7 = rt.newInstance("net/minecraft/client/renderer/state/level/CameraRenderState");
  var crsMat7 = rt.getField(crs7, "net/minecraft/client/renderer/state/level/CameraRenderState", "viewRotationMatrix", "Lorg/joml/Matrix4f;");
  check("systemic_xaero_dabr_chatheads_modmenu_fixes",
    !!ccDone7 && !!moKindPath7 && pName7 === "MyWorld" && staticReflVal7 === 1234 &&
    uwSkim7 === false && uwSub7 === true && !!scrBtns7 && !!objComp7 && !!crsMat7,
    "pName=" + pName7 + " refl=" + staticReflVal7 + " uw=" + uwSkim7 + "/" + uwSub7 + " scrBtns=" + !!scrBtns7 + " objComp=" + !!objComp7 + " crsMat=" + !!crsMat7);

  // 7d. Honest getModReport(key) health diagnostics (active vs unsupported_3d)
  T.loadJar("diag_check.jar", j25Bytes);
  var repSelf7 = T.getModReport("java25_reg");
  var diagFieldsOk = !!(repSelf7 && typeof repSelf7.runtimeStatus === "string" && typeof repSelf7.runtimeReason === "string" &&
    typeof repSelf7.needsNative3DRenderer === "boolean" && typeof repSelf7.missingGpuRenderer === "boolean" &&
    typeof repSelf7.softStubCount === "number" && typeof repSelf7.hookSkips === "number" && typeof repSelf7.hudDraws === "number");
  var origUnsup7 = repSelf7 && repSelf7.unsupportedTargets ? repSelf7.unsupportedTargets.slice() : [];
  if (repSelf7) {{ repSelf7.unsupportedTargets = ["net/minecraft/client/renderer/chunk/ChunkSectionsToRender"]; }}
  var rep3d7 = T.getModReport("java25_reg");
  var is3dFlagged = !!(rep3d7 && rep3d7.needsNative3DRenderer === true && rep3d7.missingGpuRenderer === true && rep3d7.runtimeStatus === "unsupported_3d" && rep3d7.runtimeReason.length > 0);
  if (repSelf7) {{ repSelf7.unsupportedTargets = origUnsup7; }}
  var repClean7 = T.getModReport("java25_reg");
  var isRestored = !!(repClean7 && repClean7.needsNative3DRenderer === false && repClean7.runtimeStatus === "active");
  T.unloadMod("java25_reg");
  check("honest_mod_report_diagnostics_and_3d_detection",
    diagFieldsOk && is3dFlagged && isRestored,
    "fields=" + diagFieldsOk + " 3d=" + is3dFlagged + " restored=" + isRestored + " status=" + (repClean7 && repClean7.runtimeStatus));

  // --- Suite 8: RenderPearl Visual Fixes (#26/#27) — Mod en_us.json Localization, Mixin Handler Isolation, WRITE_NONE/Depth/Scissor/Single-Pass Quad, and Block/Liquid/Ice/Air Hierarchy ---
  // 8a. Mod JAR assets/*/lang/en_us.json auto-loading into Component.translatable / Language / I18n / Font.width + cleanup on unload
  T.loadJar("lang_check.jar", j25Bytes);
  var trComp8 = rt.invokeStatic("net/minecraft/network/chat/Component", "translatable", "(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", ["java25_reg.ok"]);
  var trStr8 = trComp8 ? String(rt.invokeInterface(trComp8, "net/minecraft/network/chat/Component", "getString", "()Ljava/lang/String;", [])) : "";
  var langInst8 = rt.invokeStatic("net/minecraft/locale/Language", "getInstance", "()Lnet/minecraft/locale/Language;", []);
  var langVal8 = langInst8 ? String(rt.invokeVirtual(langInst8, "getOrDefault", "(Ljava/lang/String;)Ljava/lang/String;", ["java25_reg.ok"])) : "";
  var i18nVal8 = String(rt.invokeStatic("net/minecraft/client/resources/language/I18n", "get", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;", ["java25_reg.ok", []]));
  var font8 = rt.getField(mc7, "net/minecraft/client/Minecraft", "font", "Lnet/minecraft/client/gui/Font;");
  var wTrans8 = rt.invokeVirtual(font8, "width", "(Lnet/minecraft/network/chat/FormattedText;)I", [trComp8]);
  var wRawKey8 = rt.invokeVirtual(font8, "width", "(Ljava/lang/String;)I", ["java25_reg.ok"]);
  T.unloadMod("java25_reg");
  var langAfterUnload8 = langInst8 ? String(rt.invokeVirtual(langInst8, "getOrDefault", "(Ljava/lang/String;)Ljava/lang/String;", ["java25_reg.ok"])) : "";
  check("mod_lang_en_us_json_translation_and_font_width",
    trStr8 === "yes" && langVal8 === "yes" && i18nVal8 === "yes" && wTrans8 < wRawKey8 && langAfterUnload8 === "java25_reg.ok",
    "tr=" + trStr8 + " lang=" + langVal8 + " i18n=" + i18nVal8 + " w=" + wTrans8 + "<" + wRawKey8 + " afterUnload=" + langAfterUnload8);

  // 8b. RenderPearl ColorTargetState.WRITE_NONE (_mask===0), single-pass quad (zero shared-diagonal double-blend seam), depth write, and RenderPass.enableScissor clipping
  var ctsDefault8 = rt.getStatic("com/mojang/renderpearl/api/pipeline/ColorTargetState", "DEFAULT", "Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;");
  var ctsWriteNone8 = rt.getStatic("com/mojang/renderpearl/api/pipeline/ColorTargetState", "WRITE_NONE", "Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;");
  var tex8 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTexture", "(Ljava/lang/String;ILcom/mojang/renderpearl/api/textures/TextureFormat;IIII)Lcom/mojang/renderpearl/api/textures/GpuTexture;", ["sc_rp8", 15, gpuFmt7, 16, 16, 1, 1]);
  var view8 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTextureView", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;)Lcom/mojang/renderpearl/api/textures/GpuTextureView;", [tex8]);
  var dTex8 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTexture", "(Ljava/lang/String;ILcom/mojang/renderpearl/api/textures/TextureFormat;IIII)Lcom/mojang/renderpearl/api/textures/GpuTexture;", ["sc_rp8_d", 15, rt.getStatic("com/mojang/renderpearl/api/textures/TextureFormat", "DEPTH32", "Lcom/mojang/renderpearl/api/textures/TextureFormat;"), 16, 16, 1, 1]);
  var dView8 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTextureView", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;)Lcom/mojang/renderpearl/api/textures/GpuTextureView;", [dTex8]);
  var vbuf8 = {{
    __cls: "com/mojang/renderpearl/api/buffers/GpuBuffer",
    _verts: [
      {{ x: 0, y: 0, z: 0.5, u: 0, v: 0, color: 0x804080FF | 0 }},
      {{ x: 0, y: 16, z: 0.5, u: 0, v: 1, color: 0x804080FF | 0 }},
      {{ x: 16, y: 16, z: 0.5, u: 1, v: 1, color: 0x804080FF | 0 }},
      {{ x: 16, y: 0, z: 0.5, u: 1, v: 0, color: 0x804080FF | 0 }}
    ],
    _topoName: "QUADS"
  }};
  var proj8 = rt.newInstance("org/joml/Matrix4f");
  rt.invokeSpecial(proj8, "org/joml/Matrix4f", "<init>", "()V", []);
  rt.invokeVirtual(proj8, "setOrtho", "(FFFFFF)Lorg/joml/Matrix4f;", [0, 16, 16, 0, -1, 1]);
  var prevProj8 = rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "getProjectionMatrix", "()Lorg/joml/Matrix4f;", []);
  rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "setProjectionMatrix", "(Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/ProjectionType;)V", [proj8, null]);
  // Pass 1: WRITE_NONE must write depth/not paint any RGBA pixel
  var pBuilderNone8 = rt.invokeStatic("com/mojang/renderpearl/api/pipeline/RenderPipeline", "builder", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", []);
  rt.invokeVirtual(pBuilderNone8, "withColorTargetState", "(Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", [ctsWriteNone8]);
  var pipeNone8 = rt.invokeVirtual(pBuilderNone8, "build", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;", []);
  var rpNone8 = rt.invokeInterface(cmdEnc7, "com/mojang/renderpearl/api/commands/CommandEncoder", "createRenderPass", "(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalInt;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;", [null, view8, null, dView8, null]);
  rt.invokeInterface(rpNone8, "com/mojang/renderpearl/api/commands/RenderPass", "setPipeline", "(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V", [pipeNone8]);
  rt.invokeInterface(rpNone8, "com/mojang/renderpearl/api/commands/RenderPass", "setVertexBuffer", "(ILcom/mojang/renderpearl/api/buffers/GpuBuffer;)V", [0, vbuf8]);
  rt.invokeInterface(rpNone8, "com/mojang/renderpearl/api/commands/RenderPass", "drawIndexed", "(IIIII)V", [6, 1, 0, 0, 0]);
  var writeNoneAlpha8 = tex8._rgba ? tex8._rgba[(8 * 16 + 8) * 4 + 3] : -1;
  // Pass 2: Translucent quad with scissor (x=2, y=2, w=12, h=12) -> interior + diagonal pixel have IDENTICAL alpha (no double-blend seam!) and outside scissor stays 0
  var pBuilderTrans8 = rt.invokeStatic("com/mojang/renderpearl/api/pipeline/RenderPipeline", "builder", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", []);
  var ctsTrans8 = rt.getStatic("com/mojang/renderpearl/api/pipeline/ColorTargetState", "TRANSLUCENT", "Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;");
  rt.invokeVirtual(pBuilderTrans8, "withColorTargetState", "(Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", [ctsTrans8]);
  var pipeTrans8 = rt.invokeVirtual(pBuilderTrans8, "build", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;", []);
  var rpTrans8 = rt.invokeInterface(cmdEnc7, "com/mojang/renderpearl/api/commands/CommandEncoder", "createRenderPass", "(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalInt;)Lcom/mojang/renderpearl/api/commands/RenderPass;", [null, view8, null]);
  rt.invokeInterface(rpTrans8, "com/mojang/renderpearl/api/commands/RenderPass", "setPipeline", "(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V", [pipeTrans8]);
  rt.invokeInterface(rpTrans8, "com/mojang/renderpearl/api/commands/RenderPass", "enableScissor", "(IIII)V", [2, 2, 12, 12]);
  rt.invokeInterface(rpTrans8, "com/mojang/renderpearl/api/commands/RenderPass", "setVertexBuffer", "(ILcom/mojang/renderpearl/api/buffers/GpuBuffer;)V", [0, vbuf8]);
  rt.invokeInterface(rpTrans8, "com/mojang/renderpearl/api/commands/RenderPass", "drawIndexed", "(IIIII)V", [6, 1, 0, 0, 0]);
  rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "setProjectionMatrix", "(Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/ProjectionType;)V", [prevProj8, null]);
  var aDiag8 = tex8._rgba ? tex8._rgba[(8 * 16 + 8) * 4 + 3] : -1;
  var aOffDiag8 = tex8._rgba ? tex8._rgba[(5 * 16 + 10) * 4 + 3] : -1;
  var aOutsideScissor8 = tex8._rgba ? tex8._rgba[(0 * 16 + 0) * 4 + 3] : -1;
  check("renderpearl_write_none_scissor_and_singlepass_quad",
    ctsDefault8 && ctsWriteNone8 && ctsDefault8 !== ctsWriteNone8 && ctsWriteNone8._mask === 0 &&
    writeNoneAlpha8 === 0 && aDiag8 > 0 && aDiag8 === aOffDiag8 && aOutsideScissor8 === 0,
    "mask=" + (ctsWriteNone8 && ctsWriteNone8._mask) + " writeNoneA=" + writeNoneAlpha8 + " diagA=" + aDiag8 + " offDiagA=" + aOffDiag8 + " outScissorA=" + aOutsideScissor8);

  // 8c. Blocks.WATER / LAVA / ICE / AIR hierarchy (LiquidBlock / IceBlock / AirBlock) & BlockState.getBlock() identity
  var bWater8 = rt.getStatic("net/minecraft/world/level/block/Blocks", "WATER", "Lnet/minecraft/world/level/block/Block;");
  var bLava8 = rt.getStatic("net/minecraft/world/level/block/Blocks", "LAVA", "Lnet/minecraft/world/level/block/Block;");
  var bIce8 = rt.getStatic("net/minecraft/world/level/block/Blocks", "ICE", "Lnet/minecraft/world/level/block/Block;");
  var bAir8 = rt.getStatic("net/minecraft/world/level/block/Blocks", "AIR", "Lnet/minecraft/world/level/block/Block;");
  var airPos8 = rt.newInstance("net/minecraft/core/BlockPos");
  rt.invokeSpecial(airPos8, "net/minecraft/core/BlockPos", "<init>", "(III)V", [2, 80, 3]);
  var airState8 = rt.invokeVirtual(lvl7, "getBlockState", "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;", [airPos8]);
  var airBlkFromState8 = rt.invokeVirtual(airState8, "getBlock", "()Lnet/minecraft/world/level/block/Block;", []);
  check("blocks_liquid_ice_air_hierarchy_and_identity",
    !!rt.isInstanceOf(bWater8, "net/minecraft/world/level/block/LiquidBlock") &&
    !!rt.isInstanceOf(bLava8, "net/minecraft/world/level/block/LiquidBlock") &&
    !!rt.isInstanceOf(bIce8, "net/minecraft/world/level/block/IceBlock") &&
    !!rt.isInstanceOf(bAir8, "net/minecraft/world/level/block/AirBlock") &&
    airBlkFromState8 === bAir8,
    "water=" + (bWater8 && bWater8.__cls) + " ice=" + (bIce8 && bIce8.__cls) + " air=" + (bAir8 && bAir8.__cls) + " airEq=" + (airBlkFromState8 === bAir8));

  // 8d. Mixin handler isolation: unrelated subclass mixin with colliding method name must NOT hijack superclass mixin hook
  var collBin8 = g.atob({json.dumps(coll_b64)});
  var collBytes8 = new Uint8Array(collBin8.length);
  for (var ci8 = 0; ci8 < collBin8.length; ci8++) collBytes8[ci8] = collBin8.charCodeAt(ci8);
  var collRep8 = T.loadJar("sc8_coll.jar", collBytes8);
  T.dispatchHook("playerTick", {{ tick: 99, hasPlayer: true, state: mockState, cancelled: false }});
  var supHits8 = rt.getStatic("com/example/sc8/SupMixin", "supHits") | 0;
  var subHits8 = rt.getStatic("com/example/sc8/SubMixin", "subHits") | 0;
  T.unloadMod("sc8_coll");
  check("mixin_handler_isolation_no_unrelated_subclass_collision",
    collRep8 && collRep8.ok && collRep8.mixinsAttached >= 1 && supHits8 === 1 && subHits8 === 0,
    "attached=" + (collRep8 && collRep8.mixinsAttached) + " supHits=" + supHits8 + " subHits=" + subHits8);

  // --- Suite 9: Phase-3 Perf Caching, Wave-2 WasmGC APIs (#39), Systemic Wave-2 Fixes (#38/#43/#45), Early 3D Short-Circuit, and RenderPearl Canvas2D Fast Path ---
  // 9a. WasmGC crossing caches: getChunkLightSection (zero getLightAt), isChunkLoaded + invalidateChunk, batch getChunkSectionBiomes/getChunkBiomes
  B.invalidateChunk(0, 0);
  scLightAtCalls = 0; scLightSecCalls = 0; scChunkLoadedCalls = 0; scBiomeAtCalls = 0; scBiomeBatchCalls = 0;
  var llSky9 = rt.getStatic("net/minecraft/world/level/LightLayer", "SKY", "Lnet/minecraft/world/level/LightLayer;");
  var skyLightOk9 = true;
  for (var li9 = 0; li9 < 16; li9++) {{
    var lpos9 = rt.newInstance("net/minecraft/core/BlockPos");
    rt.invokeSpecial(lpos9, "net/minecraft/core/BlockPos", "<init>", "(III)V", [li9, 65, 2]);
    if (rt.invokeVirtual(lvl7, "getBrightness", "(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", [llSky9, lpos9]) !== 15) skyLightOk9 = false;
  }}
  var negPos9 = rt.newInstance("net/minecraft/core/BlockPos");
  rt.invokeSpecial(negPos9, "net/minecraft/core/BlockPos", "<init>", "(III)V", [2, -8, 2]);
  var negSky9 = rt.invokeVirtual(lvl7, "getBrightness", "(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", [llSky9, negPos9]);
  var lightSecAfterLoop9 = scLightSecCalls;
  var lightAtAfterLoop9 = scLightAtCalls;
  // isChunkLoaded caching + invalidation
  scChunkLoadedCalls = 0;
  var hasC9 = true;
  for (var ci9 = 0; ci9 < 20; ci9++) {{
    if (!rt.invokeVirtual(lvl7, "hasChunk", "(II)Z", [0, 0])) hasC9 = false;
  }}
  var chunkLoadedCached9 = scChunkLoadedCalls;
  B.invalidateChunk(0, 0);
  rt.invokeVirtual(lvl7, "hasChunk", "(II)Z", [0, 0]);
  var chunkLoadedAfterInv9 = scChunkLoadedCalls;
  // Batch biome caching
  scBiomeAtCalls = 0; scBiomeBatchCalls = 0;
  var bPos9 = rt.newInstance("net/minecraft/core/BlockPos");
  rt.invokeSpecial(bPos9, "net/minecraft/core/BlockPos", "<init>", "(III)V", [4, 65, 4]);
  for (var bi9 = 0; bi9 < 10; bi9++) {{
    rt.invokeVirtual(lvl7, "getBiome", "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;", [bPos9]);
  }}
  check("wasm_cache_light_section_biome_batch_and_chunk_loaded",
    skyLightOk9 && negSky9 === 0 && lightAtAfterLoop9 === 0 && lightSecAfterLoop9 <= 2 &&
    hasC9 && chunkLoadedCached9 <= 2 && chunkLoadedAfterInv9 > chunkLoadedCached9 &&
    scBiomeAtCalls === 0 && scBiomeBatchCalls <= 2,
    "skyOk=" + skyLightOk9 + " negSky=" + negSky9 + " lightAt=" + lightAtAfterLoop9 + " lightSec=" + lightSecAfterLoop9 +
    " loaded=" + chunkLoadedCached9 + "->" + chunkLoadedAfterInv9 + " biomeAt=" + scBiomeAtCalls + " biomeBatch=" + scBiomeBatchCalls);

  // 9b. Wave-2 #39 WasmGC APIs: getHitResult -> Minecraft.hitResult, getActiveEffects -> LocalPlayer, getInventorySlots -> Inventory/DataComponents, getBlockEntityInfo -> Level.getBlockEntity, windowFocused -> isWindowActive
  mockState.windowFocused = true; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var winActTrue9 = !!rt.invokeVirtual(mc7, "isWindowActive", "()Z", []);
  mockState.windowFocused = false; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var winActFalse9 = !!rt.invokeVirtual(mc7, "isWindowActive", "()Z", []);
  mockState.windowFocused = true; mockState.frameSeq++;
  B.refreshStateCache(mockState, mockState.frameSeq);
  var hit9 = rt.getField(mc7, "net/minecraft/client/Minecraft", "hitResult", "Lnet/minecraft/world/phys/HitResult;");
  var hitPos9 = hit9 ? rt.invokeVirtual(hit9, "getBlockPos", "()Lnet/minecraft/core/BlockPos;", []) : null;
  var hitX9 = hitPos9 ? rt.invokeVirtual(hitPos9, "getX", "()I", []) : -999;
  var effs9 = rt.invokeVirtual(pl7, "getActiveEffects", "()Ljava/util/Collection;", []);
  var effSz9 = effs9 ? rt.invokeInterface(effs9, "java/util/Collection", "size", "()I", []) : 0;
  var inv9 = rt.invokeVirtual(pl7, "getInventory", "()Lnet/minecraft/world/entity/player/Inventory;", []);
  var slot0Item9 = inv9 ? rt.invokeVirtual(inv9, "getItem", "(I)Lnet/minecraft/world/item/ItemStack;", [0]) : null;
  var comps0_9 = slot0Item9 ? rt.invokeVirtual(slot0Item9, "getComponents", "()Lnet/minecraft/core/component/DataComponentMap;", []) : null;
  var bePos9 = rt.newInstance("net/minecraft/core/BlockPos");
  rt.invokeSpecial(bePos9, "net/minecraft/core/BlockPos", "<init>", "(III)V", [3, 65, 3]);
  var be9 = rt.invokeVirtual(lvl7, "getBlockEntity", "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;", [bePos9]);
  check("wave2_hitresult_effects_inventory_blockentity_focus",
    winActTrue9 === true && winActFalse9 === false && hitX9 === 2 && effSz9 >= 1 && !!comps0_9 && !!be9,
    "winAct=" + winActTrue9 + "/" + winActFalse9 + " hitX=" + hitX9 + " effs=" + effSz9 + " comps=" + !!comps0_9 + " be=" + (be9 && be9.__cls));

  // 9c. Wave-2 systemic stdlib/compat: sun/misc/Unsafe, EntrypointContainer.getDefinition, LanguageManager, Stream.mapToInt/IntStream, Log4j core.Logger
  var unsafe9 = rt.getStatic("sun/misc/Unsafe", "theUnsafe", "Lsun/misc/Unsafe;");
  var bbClean9 = rt.invokeStatic("java/nio/ByteBuffer", "allocateDirect", "(I)Ljava/nio/ByteBuffer;", [16]);
  rt.invokeVirtual(unsafe9, "invokeCleaner", "(Ljava/nio/ByteBuffer;)V", [bbClean9]);
  T.loadJar("ep_check9.jar", jarBytes);
  var flLoader9 = rt.invokeStatic("net/fabricmc/loader/api/FabricLoader", "getInstance", "()Lnet/fabricmc/loader/api/FabricLoader;", []);
  var epList9 = rt.invokeInterface(flLoader9, "net/fabricmc/loader/api/FabricLoader", "getEntrypointContainers", "(Ljava/lang/String;Ljava/lang/Class;)Ljava/util/List;", ["client", rt.getClassObject("net/fabricmc/api/ClientModInitializer")]);
  var ep0_9 = (epList9 && rt.invokeInterface(epList9, "java/util/List", "size", "()I", []) > 0) ? rt.invokeInterface(epList9, "java/util/List", "get", "(I)Ljava/lang/Object;", [0]) : null;
  var epDef9 = ep0_9 ? String(rt.invokeInterface(ep0_9, "net/fabricmc/loader/api/entrypoint/EntrypointContainer", "getDefinition", "()Ljava/lang/String;", [])) : "";
  T.unloadMod("selfcheck_mod");
  var lm9 = rt.invokeVirtual(mc7, "getLanguageManager", "()Lnet/minecraft/client/resources/language/LanguageManager;", []);
  var langSel9 = lm9 ? String(rt.invokeVirtual(lm9, "getSelected", "()Ljava/lang/String;", [])) : "";
  var stream9 = rt.invokeStatic("java/util/stream/Stream", "of", "([Ljava/lang/Object;)Ljava/util/stream/Stream;", [[10, 20, 30]]);
  var toIntFn9 = {{ applyAsInt: function (x) {{ return Number(x) | 0; }}, "applyAsInt(Ljava/lang/Object;)I": function (x) {{ return Number(x) | 0; }} }};
  var intStr9 = rt.invokeInterface(stream9, "java/util/stream/Stream", "mapToInt", "(Ljava/util/function/ToIntFunction;)Ljava/util/stream/IntStream;", [toIntFn9]);
  var intSum9 = rt.invokeInterface(intStr9, "java/util/stream/IntStream", "sum", "()I", []);
  var log4j9 = rt.invokeStatic("org/apache/logging/log4j/LogManager", "getLogger", "(Ljava/lang/String;)Lorg/apache/logging/log4j/Logger;", ["sc9"]);
  var log4jCore9 = !!rt.isInstanceOf(log4j9, "org/apache/logging/log4j/core/Logger");
  check("wave2_systemic_unsafe_entrypoint_lang_stream_log4j",
    !!unsafe9 && epDef9.indexOf("SelfCheckClientMod") >= 0 && langSel9 === "en_us" && intSum9 === 60 && log4jCore9,
    "unsafe=" + !!unsafe9 + " epDef=" + epDef9 + " lang=" + langSel9 + " sum=" + intSum9 + " log4jCore=" + log4jCore9);

  // 9d. Early pre-entrypoint unsupported_3d short-circuit (2 GLSL shaders + @Mixin(LevelRenderer) skips throwing entrypoint cleanly)
  var n3dBin9 = g.atob({json.dumps(n3d_b64)});
  var n3dBytes9 = new Uint8Array(n3dBin9.length);
  for (var ni9 = 0; ni9 < n3dBin9.length; ni9++) n3dBytes9[ni9] = n3dBin9.charCodeAt(ni9);
  var n3dRep9 = T.loadJar("sc9_native3d.jar", n3dBytes9);
  var n3dLive9 = T.getModReport("sc9_native3d") || n3dRep9;
  var chatOk9 = B.dispatchChatSendEx("hello sc9") === "hello sc9";
  T.unloadMod("sc9_native3d");
  check("early_unsupported_3d_pre_entrypoint_shortcircuit",
    !!n3dLive9 && n3dLive9.needsNative3DRenderer === true && n3dLive9.missingGpuRenderer === true &&
    n3dLive9.runtimeStatus === "unsupported_3d" && n3dLive9.errors.length === 0 && n3dLive9.hookSkips === 0 && chatOk9,
    "status=" + (n3dLive9 && n3dLive9.runtimeStatus) + " errs=" + (n3dLive9 && n3dLive9.errors && n3dLive9.errors.length) + " skips=" + (n3dLive9 && n3dLive9.hookSkips) + " chatOk=" + chatOk9);

  // 9e. RenderPearl Canvas2D fast-path speed & dual-backing coherence (200 no-depth textured quads < 150ms)
  enableMockC2dFast = true;
  var srcTex9 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTexture", "(Ljava/lang/String;ILcom/mojang/renderpearl/api/textures/TextureFormat;IIII)Lcom/mojang/renderpearl/api/textures/GpuTexture;", ["sc9_src", 15, gpuFmt7, 16, 16, 1, 1]);
  var srcView9 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTextureView", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;)Lcom/mojang/renderpearl/api/textures/GpuTextureView;", [srcTex9]);
  var dstTex9 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTexture", "(Ljava/lang/String;ILcom/mojang/renderpearl/api/textures/TextureFormat;IIII)Lcom/mojang/renderpearl/api/textures/GpuTexture;", ["sc9_dst", 15, gpuFmt7, 16, 16, 1, 1]);
  var dstView9 = rt.invokeInterface(gpuDev7, "com/mojang/renderpearl/api/device/GpuDevice", "createTextureView", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;)Lcom/mojang/renderpearl/api/textures/GpuTextureView;", [dstTex9]);
  var niSrc9 = rt.newInstance("com/mojang/blaze3d/platform/NativeImage");
  rt.invokeSpecial(niSrc9, "com/mojang/blaze3d/platform/NativeImage", "<init>", "(IIZ)V", [16, 16, 0]);
  rt.invokeVirtual(niSrc9, "fillRect", "(IIIII)V", [0, 0, 16, 16, 0xFF3CC828 | 0]);
  rt.invokeInterface(cmdEnc7, "com/mojang/renderpearl/api/commands/CommandEncoder", "writeToTexture", "(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/blaze3d/platform/NativeImage;)V", [srcTex9, niSrc9]);
  var vbuf9 = {{
    __cls: "com/mojang/renderpearl/api/buffers/GpuBuffer",
    _verts: [
      {{ x: 0, y: 0, z: 0, u: 0, v: 0, color: 0xFFFFFFFF | 0 }},
      {{ x: 0, y: 16, z: 0, u: 0, v: 1, color: 0xFFFFFFFF | 0 }},
      {{ x: 16, y: 16, z: 0, u: 1, v: 1, color: 0xFFFFFFFF | 0 }},
      {{ x: 16, y: 0, z: 0, u: 1, v: 0, color: 0xFFFFFFFF | 0 }}
    ],
    _topoName: "QUADS"
  }};
  var pb9 = rt.invokeStatic("com/mojang/renderpearl/api/pipeline/RenderPipeline", "builder", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", []);
  rt.invokeVirtual(pb9, "withColorTargetState", "(Lcom/mojang/renderpearl/api/pipeline/ColorTargetState;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;", [ctsDefault8]);
  var pipe9 = rt.invokeVirtual(pb9, "build", "()Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;", []);
  rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "setProjectionMatrix", "(Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/ProjectionType;)V", [proj8, null]);
  var tFast0_9 = g.performance.now();
  for (var fp9 = 0; fp9 < 200; fp9++) {{
    var rp9 = rt.invokeInterface(cmdEnc7, "com/mojang/renderpearl/api/commands/CommandEncoder", "createRenderPass", "(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalInt;)Lcom/mojang/renderpearl/api/commands/RenderPass;", [null, dstView9, null]);
    rt.invokeInterface(rp9, "com/mojang/renderpearl/api/commands/RenderPass", "setPipeline", "(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V", [pipe9]);
    rt.invokeInterface(rp9, "com/mojang/renderpearl/api/commands/RenderPass", "bindTexture", "(Ljava/lang/String;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V", ["Sampler0", srcView9, null]);
    rt.invokeInterface(rp9, "com/mojang/renderpearl/api/commands/RenderPass", "setVertexBuffer", "(ILcom/mojang/renderpearl/api/buffers/GpuBuffer;)V", [0, vbuf9]);
    rt.invokeInterface(rp9, "com/mojang/renderpearl/api/commands/RenderPass", "drawIndexed", "(IIIII)V", [6, 1, 0, 0, 0]);
  }}
  var fastMs9 = g.performance.now() - tFast0_9;
  enableMockC2dFast = false;
  rt.invokeStatic("com/mojang/blaze3d/systems/RenderSystem", "setProjectionMatrix", "(Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/ProjectionType;)V", [prevProj8, null]);
  var fastCanvasUsed9 = !!(dstTex9 && dstTex9._canvas && dstTex9._canvas._nonZeroPx > 0 && dstTex9._rgbaDirty === true);
  check("renderpearl_canvas2d_fastpath_and_perf_guard",
    fastCanvasUsed9 && fastMs9 < 150,
    "200x16x16_draws=" + fastMs9.toFixed(2) + "ms canvasNonZeroPx=" + (dstTex9 && dstTex9._canvas ? dstTex9._canvas._nonZeroPx : 0) + " rgbaDirty=" + !!(dstTex9 && dstTex9._rgbaDirty));

  // 9f. Cross-mod shared nested JiJ entrypoint deduplication + real DFU RecordCodecBuilder empty-map & JSON decoding (#47)
  var jijABin9 = g.atob({json.dumps(jij_a_b64)});
  var jijABytes9 = new Uint8Array(jijABin9.length);
  for (var ja9 = 0; ja9 < jijABin9.length; ja9++) jijABytes9[ja9] = jijABin9.charCodeAt(ja9);
  var jijBBin9 = g.atob({json.dumps(jij_b_b64)});
  var jijBBytes9 = new Uint8Array(jijBBin9.length);
  for (var jb9 = 0; jb9 < jijBBin9.length; jb9++) jijBBytes9[jb9] = jijBBin9.charCodeAt(jb9);
  var repA1_9 = T.loadJar("sc9_outer_a.jar", jijABytes9);
  var jijCnt1 = rt.getStatic("com/example/sc9/SharedLibInit", "initCount") | 0;
  var repB_9 = T.loadJar("sc9_outer_b.jar", jijBBytes9);
  var jijCnt2 = rt.getStatic("com/example/sc9/SharedLibInit", "initCount") | 0;
  T.unloadMod("sc9_outer_a");
  T.unloadMod("sc9_outer_b");
  var repA2_9 = T.loadJar("sc9_outer_a.jar", jijABytes9);
  var jijCnt3 = rt.getStatic("com/example/sc9/SharedLibInit", "initCount") | 0;
  T.unloadMod("sc9_outer_a");
  // RecordCodecBuilder: empty-map default decode + populated JsonObject decode via JsonOps.INSTANCE
  var intCodec9 = rt.getStatic("com/mojang/serialization/Codec", "INT", "Lcom/mojang/serialization/codecs/PrimitiveCodec;");
  var strCodec9 = rt.getStatic("com/mojang/serialization/Codec", "STRING", "Lcom/mojang/serialization/codecs/PrimitiveCodec;");
  var box42_9 = rt.invokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", [42]);
  var rcbCodec9 = rt.invokeStatic("com/mojang/serialization/codecs/RecordCodecBuilder", "create", "(Ljava/util/function/Function;)Lcom/mojang/serialization/Codec;", [{{
    apply: function (inst) {{
      var f1 = rt.invokeInterface(intCodec9, "com/mojang/serialization/Codec", "optionalFieldOf", "(Ljava/lang/String;Ljava/lang/Object;)Lcom/mojang/serialization/MapCodec;", ["x", box42_9]);
      var f2 = rt.invokeInterface(strCodec9, "com/mojang/serialization/Codec", "optionalFieldOf", "(Ljava/lang/String;Ljava/lang/Object;)Lcom/mojang/serialization/MapCodec;", ["name", "ok"]);
      var g1 = rt.invokeVirtual(f1, "forGetter", "(Ljava/util/function/Function;)Lcom/mojang/serialization/codecs/RecordCodecBuilder;", [{{ apply: function (o) {{ return o.x; }} }}]);
      var g2 = rt.invokeVirtual(f2, "forGetter", "(Ljava/util/function/Function;)Lcom/mojang/serialization/codecs/RecordCodecBuilder;", [{{ apply: function (o) {{ return o.name; }} }}]);
      var grp = rt.invokeVirtual(inst, "group", "(Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;)Lcom/mojang/datafixers/Products$P2;", [g1, g2]);
      return rt.invokeVirtual(grp, "apply", "(Lcom/mojang/datafixers/kinds/Applicative;Ljava/util/function/BiFunction;)Lcom/mojang/datafixers/kinds/App;", [inst, {{
        apply: function (xv, nv) {{ return {{ x: xv, name: String(nv) }}; }}
      }}]);
    }}
  }}]);
  var jsonOps9 = rt.getStatic("com/mojang/serialization/JsonOps", "INSTANCE", "Lcom/mojang/serialization/JsonOps;");
  var emptyJo9 = rt.newInstance("com/google/gson/JsonObject");
  rt.invokeSpecial(emptyJo9, "com/google/gson/JsonObject", "<init>", "()V", []);
  var resEmpty9 = rt.invokeInterface(rcbCodec9, "com/mojang/serialization/Decoder", "parse", "(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;", [jsonOps9, emptyJo9]);
  var valEmpty9 = rt.invokeInterface(resEmpty9, "com/mojang/serialization/DataResult", "getOrThrow", "()Ljava/lang/Object;", []);
  var fullJo9 = rt.newInstance("com/google/gson/JsonObject");
  rt.invokeSpecial(fullJo9, "com/google/gson/JsonObject", "<init>", "()V", []);
  rt.invokeVirtual(fullJo9, "addProperty", "(Ljava/lang/String;Ljava/lang/Number;)V", ["x", rt.invokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", [99])]);
  rt.invokeVirtual(fullJo9, "addProperty", "(Ljava/lang/String;Ljava/lang/String;)V", ["name", "jade"]);
  var resFull9 = rt.invokeInterface(rcbCodec9, "com/mojang/serialization/Decoder", "parse", "(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;", [jsonOps9, fullJo9]);
  var valFull9 = rt.invokeInterface(resFull9, "com/mojang/serialization/DataResult", "getOrThrow", "()Ljava/lang/Object;", []);
  var emptyX9 = valEmpty9 && valEmpty9.x && typeof valEmpty9.x.intValue === "function" ? valEmpty9.x.intValue() : Number(valEmpty9 && valEmpty9.x);
  var fullX9 = valFull9 && valFull9.x && typeof valFull9.x.intValue === "function" ? valFull9.x.intValue() : Number(valFull9 && valFull9.x);
  check("jij_entrypoint_dedup_and_record_codec_builder",
    jijCnt1 === 1 && jijCnt2 === 1 && jijCnt3 === 1 &&
    repA1_9 && repA1_9.entrypointsRun.length === 1 && repB_9 && repB_9.entrypointsRun.length === 0 && repA2_9 && repA2_9.entrypointsRun.length === 1 &&
    emptyX9 === 42 && valEmpty9 && valEmpty9.name === "ok" &&
    fullX9 === 99 && valFull9 && valFull9.name === "jade",
    "jij=" + jijCnt1 + "/" + jijCnt2 + "/" + jijCnt3 + " eps=" + (repA1_9 && repA1_9.entrypointsRun.length) + "/" + (repB_9 && repB_9.entrypointsRun.length) + "/" + (repA2_9 && repA2_9.entrypointsRun.length) + " empty=(" + emptyX9 + "," + (valEmpty9 && valEmpty9.name) + ") full=(" + fullX9 + "," + (valFull9 && valFull9.name) + ")");

  // --- Suite 10: Phase-3 Live 3D GPU Forwarding, Interactive Mod Screens, Camera/Sound/Particle/Tab/Scoreboard/LOD, Universal JDK Stdlib (Base64/GZIP/PNG ImageIO/Concurrent), and MC 26.3 Avatar Hierarchy ---
  // 10a. Live 3D World-Pass GPU Forwarding (WorldRenderEvents.LAST -> MultiBufferSource -> submit3DLines)
  sc3dQuads = 0; sc3dLines = 0;
  var w3dFired10 = false;
  var wreCls10 = rt.loadClass("net/fabricmc/fabric/api/client/rendering/v1/WorldRenderEvents");
  var lastEv10 = wreCls10 && wreCls10.staticFields && wreCls10.staticFields.LAST;
  if (lastEv10) {{
    rt.invokeVirtual(lastEv10, "register", "(Ljava/lang/Object;)V", [{{
      onEnd: function (wctx) {{
        w3dFired10 = true;
        var mbs10 = rt.invokeInterface(wctx, "net/fabricmc/fabric/api/client/rendering/v1/WorldRenderContext", "consumers", "()Lnet/minecraft/client/renderer/MultiBufferSource;", []);
        var rtLines10 = rt.invokeStatic("net/minecraft/client/renderer/RenderType", "lines", "()Lnet/minecraft/client/renderer/RenderType;", []);
        var vc10 = rt.invokeInterface(mbs10, "net/minecraft/client/renderer/MultiBufferSource", "getBuffer", "(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [rtLines10]);
        rt.invokeInterface(vc10, "com/mojang/blaze3d/vertex/VertexConsumer", "addVertex", "(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [0, 65, 0]);
        rt.invokeInterface(vc10, "com/mojang/blaze3d/vertex/VertexConsumer", "setColor", "(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [255, 40, 40, 255]);
        rt.invokeInterface(vc10, "com/mojang/blaze3d/vertex/VertexConsumer", "addVertex", "(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [2, 67, 2]);
        rt.invokeInterface(vc10, "com/mojang/blaze3d/vertex/VertexConsumer", "setColor", "(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [255, 40, 40, 255]);
      }},
      "onEnd(Lnet/fabricmc/fabric/api/client/rendering/v1/WorldRenderContext;)V": function (wctx) {{ this.onEnd(wctx); }}
    }}]);
  }}
  B.dispatchSimpleEvent("worldRenderStart");
  B.dispatchSimpleEvent("worldRenderEnd");
  check("phase3_3d_world_pass_gpu_forwarding",
    w3dFired10 && (sc3dLines + sc3dQuads) >= 2,
    "fired=" + w3dFired10 + " lines=" + sc3dLines + " quads=" + sc3dQuads);

  // 10b. Interactive Mod Screen lifecycle (setScreen -> setVirtualScreenOpen(true) -> render -> mousedown -> ESC close)
  var scrInit10 = false, scrRend10 = false, scrClick10 = false, scrClose10 = false;
  var modScr10 = {{
    __cls: "net/minecraft/client/gui/screens/Screen",
    width: 427, height: 240,
    init: function (m, w, h) {{ scrInit10 = true; this.width = w; this.height = h; }},
    "init(Lnet/minecraft/client/Minecraft;II)V": function (m, w, h) {{ this.init(m, w, h); }},
    render: function (gg, mx, my, dt) {{ scrRend10 = true; }},
    "render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V": function (gg, mx, my, dt) {{ this.render(gg, mx, my, dt); }},
    "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V": function (gg, mx, my, dt) {{ this.render(gg, mx, my, dt); }},
    mouseClicked: function (mx, my, btn) {{ scrClick10 = true; return true; }},
    "mouseClicked(DDI)Z": function (mx, my, btn) {{ return this.mouseClicked(mx, my, btn); }},
    onClose: function () {{ scrClose10 = true; rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [null]); }},
    "onClose()V": function () {{ this.onClose(); }}
  }};
  rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [modScr10]);
  var open10 = scVirtScreenOpen;
  mockState.frameSeq++;
  B.renderHudOverlay({{ rt: rt, state: mockState, tickDelta: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true }});
  var hudEl10 = domById["eagler-mod-hud-canvas"];
  var ptrAuto10 = !!(hudEl10 && hudEl10.style && hudEl10.style.pointerEvents === "auto");
  fireWinEvent("mousedown", {{ clientX: 120, clientY: 90, button: 0, preventDefault: function () {{}} }});
  fireWinEvent("keydown", {{ key: "Escape", code: "Escape", keyCode: 27, preventDefault: function () {{}} }});
  var closed10 = !scVirtScreenOpen;
  check("phase3_interactive_mod_screen_lifecycle",
    open10 && scrInit10 && scrRend10 && ptrAuto10 && scrClick10 && scrClose10 && closed10,
    "open=" + open10 + " init=" + scrInit10 + " rend=" + scrRend10 + " ptr=" + ptrAuto10 + " click=" + scrClick10 + " close=" + scrClose10 + " closed=" + closed10);

  // 10c. Camera override, SoundManager.play, ClientLevel.addParticle, PlayerList, Scoreboard, and LOD API
  scCamOverrides = 0; scSounds = 0; scParticles = 0;
  var gr10 = rt.getField(mc7, "net/minecraft/client/Minecraft", "gameRenderer", "Lnet/minecraft/client/renderer/GameRenderer;");
  var cam10 = gr10 ? rt.getField(gr10, "net/minecraft/client/renderer/GameRenderer", "mainCamera", "Lnet/minecraft/client/Camera;") : null;
  if (cam10) rt.invokeVirtual(cam10, "setPosition", "(DDD)V", [42.0, 80.0, -15.0]);
  var sm10 = rt.invokeVirtual(mc7, "getSoundManager", "()Lnet/minecraft/client/sounds/SoundManager;", []);
  var sndEv10 = rt.getStatic("net/minecraft/sounds/SoundEvents", "UI_BUTTON_CLICK", "Lnet/minecraft/core/Holder$Reference;");
  var ssi10 = rt.invokeStatic("net/minecraft/client/resources/sounds/SimpleSoundInstance", "forUI", "(Lnet/minecraft/core/Holder;F)Lnet/minecraft/client/resources/sounds/SimpleSoundInstance;", [sndEv10, 1.0]);
  if (sm10 && ssi10) rt.invokeVirtual(sm10, "play", "(Lnet/minecraft/client/resources/sounds/SoundInstance;)V", [ssi10]);
  var flamePt10 = rt.getStatic("net/minecraft/core/particles/ParticleTypes", "FLAME", "Lnet/minecraft/core/particles/SimpleParticleType;");
  if (flamePt10) rt.invokeVirtual(lvl7, "addParticle", "(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)V", [flamePt10, 1.0, 66.0, 1.0, 0.0, 0.1, 0.0]);
  var conn10 = rt.invokeVirtual(mc7, "getConnection", "()Lnet/minecraft/client/multiplayer/ClientPacketListener;", []);
  var plist10 = conn10 ? rt.invokeVirtual(conn10, "getOnlinePlayers", "()Ljava/util/Collection;", []) : null;
  var pcnt10 = plist10 ? rt.invokeInterface(plist10, "java/util/Collection", "size", "()I", []) : 0;
  var sb10 = rt.invokeVirtual(lvl7, "getScoreboard", "()Lnet/minecraft/world/scores/Scoreboard;", []);
  g.EaglerMods.lod.setEnabled(true);
  g.EaglerMods.lod.setDistance(96);
  check("phase3_camera_sound_particle_playerlist_scoreboard_lod",
    scCamOverrides >= 1 && scSounds >= 1 && scParticles >= 1 && pcnt10 >= 2 && !!sb10 && scLodEnabled === true && scLodDist === 96,
    "cam=" + scCamOverrides + " snd=" + scSounds + " pt=" + scParticles + " players=" + pcnt10 + " sb=" + !!sb10 + " lod=" + scLodEnabled + "/" + scLodDist);

  // 10d. Universal JDK 21/25 stdlib: Base64, CRC32/GZIP round-trip, ImageIO PNG encode/decode, ConcurrentLinkedQueue/LongAdder/ZoneId
  var b64Enc10 = rt.invokeStatic("java/util/Base64", "getEncoder", "()Ljava/util/Base64$Encoder;", []);
  var b64Dec10 = rt.invokeStatic("java/util/Base64", "getDecoder", "()Ljava/util/Base64$Decoder;", []);
  var rawB10 = new Int8Array([87, 101, 98, 99, 114, 97, 102, 116]); // "Webcraft"
  rawB10.__cls = "[B";
  var b64Str10 = String(rt.invokeVirtual(b64Enc10, "encodeToString", "([B)Ljava/lang/String;", [rawB10]));
  var b64Back10 = rt.invokeVirtual(b64Dec10, "decode", "(Ljava/lang/String;)[B", [b64Str10]);
  var gzOutBaos10 = rt.newInstance("java/io/ByteArrayOutputStream");
  rt.invokeSpecial(gzOutBaos10, "java/io/ByteArrayOutputStream", "<init>", "()V", []);
  var gzOut10 = rt.newInstance("java/util/zip/GZIPOutputStream");
  rt.invokeSpecial(gzOut10, "java/util/zip/GZIPOutputStream", "<init>", "(Ljava/io/OutputStream;)V", [gzOutBaos10]);
  rt.invokeVirtual(gzOut10, "write", "([B)V", [rawB10]);
  rt.invokeVirtual(gzOut10, "close", "()V", []);
  var gzBytes10 = rt.invokeVirtual(gzOutBaos10, "toByteArray", "()[B", []);
  var gzInBais10 = rt.newInstance("java/io/ByteArrayInputStream");
  rt.invokeSpecial(gzInBais10, "java/io/ByteArrayInputStream", "<init>", "([B)V", [gzBytes10]);
  var gzIn10 = rt.newInstance("java/util/zip/GZIPInputStream");
  rt.invokeSpecial(gzIn10, "java/util/zip/GZIPInputStream", "<init>", "(Ljava/io/InputStream;)V", [gzInBais10]);
  var gzBack10 = rt.invokeVirtual(gzIn10, "readAllBytes", "()[B", []);
  var bi10 = rt.newInstance("java/awt/image/BufferedImage");
  rt.invokeSpecial(bi10, "java/awt/image/BufferedImage", "<init>", "(III)V", [4, 4, 2]);
  rt.invokeVirtual(bi10, "setRGB", "(III)V", [1, 2, 0xFF33AA55 | 0]);
  var pngBaos10 = rt.newInstance("java/io/ByteArrayOutputStream");
  rt.invokeSpecial(pngBaos10, "java/io/ByteArrayOutputStream", "<init>", "()V", []);
  rt.invokeStatic("javax/imageio/ImageIO", "write", "(Ljava/awt/image/RenderedImage;Ljava/lang/String;Ljava/io/OutputStream;)Z", [bi10, "png", pngBaos10]);
  var pngBytes10 = rt.invokeVirtual(pngBaos10, "toByteArray", "()[B", []);
  var pngBais10 = rt.newInstance("java/io/ByteArrayInputStream");
  rt.invokeSpecial(pngBais10, "java/io/ByteArrayInputStream", "<init>", "([B)V", [pngBytes10]);
  var biRead10 = rt.invokeStatic("javax/imageio/ImageIO", "read", "(Ljava/io/InputStream;)Ljava/awt/image/BufferedImage;", [pngBais10]);
  var pngPx10 = biRead10 ? rt.invokeVirtual(biRead10, "getRGB", "(II)I", [1, 2]) : 0;
  var clq10 = rt.newInstance("java/util/concurrent/ConcurrentLinkedQueue");
  rt.invokeSpecial(clq10, "java/util/concurrent/ConcurrentLinkedQueue", "<init>", "()V", []);
  rt.invokeVirtual(clq10, "offer", "(Ljava/lang/Object;)Z", ["item1"]);
  var clqPoll10 = String(rt.invokeVirtual(clq10, "poll", "()Ljava/lang/Object;", []));
  var la10 = rt.newInstance("java/util/concurrent/atomic/LongAdder");
  rt.invokeSpecial(la10, "java/util/concurrent/atomic/LongAdder", "<init>", "()V", []);
  rt.invokeVirtual(la10, "add", "(J)V", [7n]);
  var laSum10 = Number(rt.invokeVirtual(la10, "sum", "()J", []));
  check("phase3_universal_jdk_stdlib_base64_gzip_imageio_concurrent",
    b64Str10 === "V2ViY3JhZnQ=" && b64Back10 && b64Back10.length === 8 &&
    gzBack10 && gzBack10.length === 8 && gzBack10[0] === 87 &&
    pngPx10 === (0xFF33AA55 | 0) && clqPoll10 === "item1" && laSum10 === 7,
    "b64=" + b64Str10 + " gzLen=" + (gzBack10 && gzBack10.length) + " pngPx=0x" + (pngPx10 >>> 0).toString(16) + " clq=" + clqPoll10 + " la=" + laSum10);

  // 10e. MC 26.3 Avatar hierarchy (LocalPlayer -> AbstractClientPlayer -> Player -> Avatar -> LivingEntity + ClientAvatarEntity) & ProfileKeyPairManager
  var isAvatar10 = !!rt.isInstanceOf(pl7, "net/minecraft/world/entity/Avatar");
  var isClientAv10 = !!rt.isInstanceOf(pl7, "net/minecraft/client/entity/ClientAvatarEntity");
  var isPlayer10 = !!rt.isInstanceOf(pl7, "net/minecraft/world/entity/player/Player");
  var pkpm10 = rt.invokeVirtual(mc7, "getProfileKeyPairManager", "()Lnet/minecraft/client/multiplayer/ProfileKeyPairManager;", []);
  check("phase3_mc263_avatar_hierarchy_and_profile_keypair",
    isAvatar10 && isClientAv10 && isPlayer10 && !!pkpm10,
    "avatar=" + isAvatar10 + " clientAvatar=" + isClientAv10 + " player=" + isPlayer10 + " pkpm=" + !!pkpm10);

  // --- Suite 11: Phase-4 Transitive Modrinth Dependencies, Translator Primitives, SDL Input, Unclamped Gamma, Item/Sprite Render, Tooltip Meta & Config Screen API ---
  // 11a. Modrinth JS (minecraft-web-modrinth.js): exports, JAR metadata inspection, JiJ dedup, topological sort (diamond + cycle safety)
  (0, eval)(readFileUtf8({m_path_js}));
  var M11 = g.EaglerModrinth;
  var modrinthExportsOk11 = !!(M11 && M11 === g.MinecraftWebModrinth &&
    typeof M11.inspectJarMetadata === "function" &&
    typeof M11.sortModsTopologically === "function" &&
    typeof M11.resolveInstallPlan === "function" &&
    typeof M11.resolveMissingJarDependencies === "function");
  var meta11 = modrinthExportsOk11 ? M11.inspectJarMetadata(jarBytes, "selfcheck_mod.jar") : null;
  var diam11 = modrinthExportsOk11 ? M11.sortModsTopologically([
    {{ id: "app_mod", key: "app_mod", depends: ["lib_a", "lib_b"] }},
    {{ id: "lib_a", key: "lib_a", depends: ["core_lib"] }},
    {{ id: "lib_b", key: "lib_b", depends: ["core_lib"] }},
    {{ id: "core_lib", key: "core_lib", depends: [] }}
  ]) : null;
  var dKeys11 = (diam11 && diam11.keys) || [];
  var diamOrderOk11 = dKeys11.length === 4 &&
    dKeys11.indexOf("core_lib") < dKeys11.indexOf("lib_a") &&
    dKeys11.indexOf("core_lib") < dKeys11.indexOf("lib_b") &&
    dKeys11.indexOf("lib_a") < dKeys11.indexOf("app_mod") &&
    dKeys11.indexOf("lib_b") < dKeys11.indexOf("app_mod") &&
    diam11.cycles.length === 0;
  var cyc11 = modrinthExportsOk11 ? M11.sortModsTopologically([
    {{ id: "cyc_a", key: "cyc_a", depends: ["cyc_b"] }},
    {{ id: "cyc_b", key: "cyc_b", depends: ["cyc_a"] }}
  ]) : null;
  var cycSafeOk11 = !!(cyc11 && cyc11.keys && cyc11.keys.length === 2 && cyc11.cycles && cyc11.cycles.length > 0);
  check("phase4_modrinth_inspect_toposort_and_cycle_safety",
    modrinthExportsOk11 && meta11 && meta11.ok && meta11.modId === "selfcheck_mod" && diamOrderOk11 && cycSafeOk11,
    "exports=" + modrinthExportsOk11 + " modId=" + (meta11 && meta11.modId) + " diam=" + JSON.stringify(dKeys11) + " cycLen=" + (cyc11 && cyc11.cycles && cyc11.cycles.length));

  // 11b. Phase-4 Translator primitives: StackWalker, ServiceLoader, Gson newJsonReader/fromJson/JsonWriter, fastutil LinkedOpenHashMap, Thread.ofVirtual
  var sw11 = rt.invokeStatic("java/lang/StackWalker", "getInstance", "()Ljava/lang/StackWalker;", []);
  var swOk11 = !!sw11;
  var svcCls11 = rt.getClassObject("java/lang/Runnable");
  var sl11 = rt.invokeStatic("java/util/ServiceLoader", "load", "(Ljava/lang/Class;)Ljava/util/ServiceLoader;", [svcCls11]);
  var slIt11 = sl11 ? rt.invokeVirtual(sl11, "iterator", "()Ljava/util/Iterator;", []) : null;
  var gson11 = rt.newInstance("com/google/gson/Gson");
  rt.invokeSpecial(gson11, "com/google/gson/Gson", "<init>", "()V", []);
  var sr11 = rt.newInstance("java/io/StringReader");
  rt.invokeSpecial(sr11, "java/io/StringReader", "<init>", "(Ljava/lang/String;)V", ['{{"v":42,"ok":true}}']);
  var jr11 = rt.invokeVirtual(gson11, "newJsonReader", "(Ljava/io/Reader;)Lcom/google/gson/stream/JsonReader;", [sr11]);
  var joCls11 = rt.getClassObject("com/google/gson/JsonObject");
  var jo11 = rt.invokeVirtual(gson11, "fromJson", "(Lcom/google/gson/stream/JsonReader;Ljava/lang/reflect/Type;)Ljava/lang/Object;", [jr11, joCls11]);
  var vEl11 = jo11 ? rt.invokeVirtual(jo11, "get", "(Ljava/lang/String;)Lcom/google/gson/JsonElement;", ["v"]) : null;
  var vInt11 = vEl11 ? (rt.invokeVirtual(vEl11, "getAsInt", "()I", []) | 0) : 0;
  var swOut11 = rt.newInstance("java/io/StringWriter");
  rt.invokeSpecial(swOut11, "java/io/StringWriter", "<init>", "()V", []);
  var jw11 = rt.invokeVirtual(gson11, "newJsonWriter", "(Ljava/io/Writer;)Lcom/google/gson/stream/JsonWriter;", [swOut11]);
  var jwFluent11 = jw11 && rt.invokeVirtual(jw11, "beginObject", "()Lcom/google/gson/stream/JsonWriter;", []) === jw11;
  var o2i11 = rt.newInstance("it/unimi/dsi/fastutil/objects/Object2IntLinkedOpenHashMap");
  rt.invokeSpecial(o2i11, "it/unimi/dsi/fastutil/objects/Object2IntLinkedOpenHashMap", "<init>", "()V", []);
  rt.invokeVirtual(o2i11, "put", "(Ljava/lang/Object;I)I", ["alpha", 11]);
  rt.invokeVirtual(o2i11, "put", "(Ljava/lang/Object;I)I", ["beta", 22]);
  var o2iVal11 = rt.invokeVirtual(o2i11, "getInt", "(Ljava/lang/Object;)I", ["beta"]) | 0;
  var vtb11 = rt.invokeStatic("java/lang/Thread", "ofVirtual", "()Ljava/lang/Thread$Builder$OfVirtual;", []);
  check("phase4_translator_stackwalker_serviceloader_gson_fastutil_vthread",
    swOk11 && !!slIt11 && vInt11 === 42 && jwFluent11 && o2iVal11 === 22 && !!vtb11,
    "sw=" + swOk11 + " sl=" + !!slIt11 + " gsonV=" + vInt11 + " jwFluent=" + jwFluent11 + " o2i=" + o2iVal11 + " vtb=" + !!vtb11);

  // 11c. Phase-4 Bridge SDL InputConstants.isKeyDown (SDL3 Window+int & GLFW long+int), getHookBitmaskHi bit 27, and unclamped gamma > 1.0
  var km11 = rt.newInstance("net/minecraft/client/KeyMapping");
  rt.invokeSpecial(km11, "net/minecraft/client/KeyMapping", "<init>", "(Ljava/lang/String;ILjava/lang/String;)V", ["key.selfcheck.p4", 71, "key.categories.misc"]);
  rt.invokeStatic("net/fabricmc/fabric/api/client/keybinding/v1/KeyBindingHelper", "registerKeyBinding", "(Lnet/minecraft/client/KeyMapping;)Lnet/minecraft/client/KeyMapping;", [km11]);
  var hiMask11 = typeof B.getHookBitmaskHi === "function" ? (B.getHookBitmaskHi() >>> 0) : 0;
  var bit27Set11 = (hiMask11 & (1 << 27)) !== 0;
  var win11 = rt.invokeVirtual(mc7, "getWindow", "()Lcom/mojang/blaze3d/platform/Window;", []);
  B.dispatchKey(10, 0, 1, 0); // SDL 10 = G -> GLFW 71
  var downSdl11 = !!rt.invokeStatic("com/mojang/blaze3d/platform/InputConstants", "isKeyDown", "(Lcom/mojang/blaze3d/platform/Window;I)Z", [win11, 10]);
  var downGlfw11 = !!rt.invokeStatic("com/mojang/blaze3d/platform/InputConstants", "isKeyDown", "(JI)Z", [0n, 71]);
  B.dispatchKey(10, 0, 0, 0);
  var upSdl11 = !rt.invokeStatic("com/mojang/blaze3d/platform/InputConstants", "isKeyDown", "(Lcom/mojang/blaze3d/platform/Window;I)Z", [win11, 10]);
  g.EaglerMods.setGamma(15.0);
  var gammaUnclamped11 = currentGamma === 15.0 && mockState.gamma === 15.0;
  g.EaglerMods.setGamma(0.5);
  check("phase4_sdl_isKeyDown_bit27_and_unclamped_gamma",
    bit27Set11 && downSdl11 && downGlfw11 && upSdl11 && gammaUnclamped11,
    "bit27=" + bit27Set11 + " downSdl=" + downSdl11 + " downGlfw=" + downGlfw11 + " up=" + upSdl11 + " gammaOk=" + gammaUnclamped11);

  // 11d. Phase-4 Bridge GuiGraphicsExtractor.renderItem/blitSprite, rich dispatchTooltip 8th arg meta (containerItems), and Config Screen API
  var blitsBefore11 = hudBlitCalls;
  var hudC11 = domById["eagler-mod-hud-canvas"] || makeMockCanvas("eagler-mod-hud-canvas");
  var gg11 = rt.newInstance("net/minecraft/client/gui/GuiGraphicsExtractor");
  gg11._ctx2d = hudC11.getContext("2d");
  gg11._guiWidth = 427; gg11._guiHeight = 240; gg11._guiScale = 2;
  var itemObj11 = rt.invokeStatic("net/minecraft/world/item/Item", "byId", "(I)Lnet/minecraft/world/item/Item;", [1]);
  var stack11 = rt.newInstance("net/minecraft/world/item/ItemStack");
  rt.invokeSpecial(stack11, "net/minecraft/world/item/ItemStack", "<init>", "(Lnet/minecraft/world/level/ItemLike;I)V", [itemObj11, 1]);
  stack11._id = "minecraft:diamond_pickaxe";
  stack11._count = 1;
  rt.invokeVirtual(gg11, "renderItem", "(Lnet/minecraft/world/item/ItemStack;II)V", [stack11, 12, 12]);
  var blitsAfterItem11 = hudBlitCalls - blitsBefore11;
  var spriteId11 = rt.invokeStatic("net/minecraft/resources/Identifier", "parse", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["minecraft:hud/food_full"]);
  rt.invokeVirtual(gg11, "blitSprite", "(Lnet/minecraft/resources/Identifier;IIII)V", [spriteId11, 32, 12, 9, 9]);
  var blitsDelta11 = hudBlitCalls - blitsBefore11;
  var sawContainer11 = false;
  var tipEv11 = rt.getStatic("net/fabricmc/fabric/api/client/item/v1/ItemTooltipCallback", "EVENT", "Lnet/fabricmc/fabric/api/event/Event;");
  rt.invokeInterface(tipEv11, "net/fabricmc/fabric/api/event/Event", "register", "(Ljava/lang/Object;)V", [function (st) {{
    var compType = rt.getStatic("net/minecraft/core/component/DataComponents", "CONTAINER", "Lnet/minecraft/core/component/DataComponentType;");
    var cc = st && compType ? rt.invokeVirtual(st, "get", "(Lnet/minecraft/core/component/DataComponentType;)Ljava/lang/Object;", [compType]) : null;
    if (cc) sawContainer11 = true;
  }}]);
  var tipMetaOut11 = B.dispatchTooltip("minecraft:shulker_box", 1, ["Shulker Box"], 10, 10, 0, 0, {{
    containerItems: [{{ slot: 0, id: "minecraft:diamond", count: 8, name: "Diamond" }}]
  }});
  var cfgApiOk11 = typeof B.hasModConfigScreen === "function" &&
    typeof B.openModConfigScreen === "function" &&
    B.hasModConfigScreen("__nonexistent_mod__") === false &&
    B.openModConfigScreen("__nonexistent_mod__") === false;
  check("phase4_renderItem_blitSprite_tooltip_meta_and_config_api",
    blitsAfterItem11 >= 1 && blitsDelta11 >= 2 && sawContainer11 && Array.isArray(tipMetaOut11) && tipMetaOut11.length >= 1 && cfgApiOk11,
    "itemBlits=" + blitsAfterItem11 + " totalBlits=" + blitsDelta11 + " container=" + sawContainer11 + " tipLen=" + (tipMetaOut11 && tipMetaOut11.length) + " cfgApi=" + cfgApiOk11);

  // 11e. Phase-4 Visual Screen & Jade regression guards: TooltipRenderUtil sprites, LinearLayout/AbstractLayout positioning, Button.<init>, Screen.extractRenderState
  var darkId11 = rt.invokeStatic("net/minecraft/resources/Identifier", "parse", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["jade:dark"]);
  var bgSp11 = rt.invokeStatic("net/minecraft/client/gui/screens/inventory/tooltip/TooltipRenderUtil", "getBackgroundSprite", "(Lnet/minecraft/resources/Identifier;)Lnet/minecraft/resources/Identifier;", [darkId11]);
  var frSp11 = rt.invokeStatic("net/minecraft/client/gui/screens/inventory/tooltip/TooltipRenderUtil", "getFrameSprite", "(Lnet/minecraft/resources/Identifier;)Lnet/minecraft/resources/Identifier;", [darkId11]);
  var bgSpStr11 = bgSp11 ? (bgSp11._ns + ":" + bgSp11._path) : "";
  var frSpStr11 = frSp11 ? (frSp11._ns + ":" + frSp11._path) : "";
  var vLay11 = rt.invokeStatic("net/minecraft/client/gui/layouts/LinearLayout", "vertical", "()Lnet/minecraft/client/gui/layouts/LinearLayout;", []);
  var btn11a = rt.newInstance("net/minecraft/client/gui/components/Button");
  rt.invokeSpecial(btn11a, "net/minecraft/client/gui/components/Button", "<init>", "(IIIILnet/minecraft/network/chat/Component;Lnet/minecraft/client/gui/components/Button$OnPress;Lnet/minecraft/client/gui/components/Button$CreateNarration;)V",
    [10, 20, 120, 18, rt.invokeStatic("net/minecraft/network/chat/Component", "literal", "(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", ["RowA"]), null, null]);
  var btn11b = rt.newInstance("net/minecraft/client/gui/components/Button");
  rt.invokeSpecial(btn11b, "net/minecraft/client/gui/components/Button", "<init>", "(IIIILnet/minecraft/network/chat/Component;Lnet/minecraft/client/gui/components/Button$OnPress;Lnet/minecraft/client/gui/components/Button$CreateNarration;)V",
    [10, 20, 120, 18, rt.invokeStatic("net/minecraft/network/chat/Component", "literal", "(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", ["RowB"]), null, null]);
  var btnInitOk11 = (rt.invokeVirtual(btn11a, "getX", "()I", []) | 0) === 10 &&
    (rt.invokeVirtual(btn11a, "getY", "()I", []) | 0) === 20 &&
    (rt.invokeVirtual(btn11a, "getWidth", "()I", []) | 0) === 120 &&
    (rt.invokeVirtual(btn11a, "getHeight", "()I", []) | 0) === 18;
  rt.invokeVirtual(vLay11, "spacing", "(I)Lnet/minecraft/client/gui/layouts/LinearLayout;", [4]);
  rt.invokeVirtual(vLay11, "addChild", "(Lnet/minecraft/client/gui/layouts/LayoutElement;)Lnet/minecraft/client/gui/layouts/LayoutElement;", [btn11a]);
  rt.invokeVirtual(vLay11, "addChild", "(Lnet/minecraft/client/gui/layouts/LayoutElement;)Lnet/minecraft/client/gui/layouts/LayoutElement;", [btn11b]);
  rt.invokeVirtual(vLay11, "arrangeElements", "()V", []);
  var yA11 = rt.invokeVirtual(btn11a, "getY", "()I", []) | 0;
  var yB11 = rt.invokeVirtual(btn11b, "getY", "()I", []) | 0;
  check("phase4_tooltip_render_util_linear_layout_and_button_init",
    bgSpStr11 === "jade:tooltip/dark_background" && frSpStr11 === "jade:tooltip/dark_frame" && btnInitOk11 && yB11 >= yA11 + 18,
    "bg=" + bgSpStr11 + " fr=" + frSpStr11 + " btnInit=" + btnInitOk11 + " yA=" + yA11 + " yB=" + yB11);

  // --- Suite 12: Phase-5 Cooperative BG Threads, Bytecode Fidelity (MethodHandle.invokeExact, aastore, primitives), fallbackOnly Override, Stdlib, and Live-Browser Bridge Contract ---
  var p5Bin12 = g.atob({json.dumps(p5_b64)});
  var p5Bytes12 = new Uint8Array(p5Bin12.length);
  for (var p5i = 0; p5i < p5Bin12.length; p5i++) p5Bytes12[p5i] = p5Bin12.charCodeAt(p5i);
  var fbBefore12 = !!(rt.nativeClasses.get("com/terraformersmc/modmenu/api/UpdateChecker") && rt.nativeClasses.get("com/terraformersmc/modmenu/api/UpdateChecker").fallbackOnly);
  var p5Rep12 = T.loadJar("sc12_phase5.jar", p5Bytes12);

  // 12a. Cooperative frame-stack background thread stepper (Thread.start -> sleep yield -> stepBackgroundThreads -> completion)
  var p5Run12 = rt.newInstance("com/example/sc12/Phase5Probe");
  rt.invokeSpecial(p5Run12, "com/example/sc12/Phase5Probe", "<init>", "()V", []);
  var bgThr12 = rt.newInstance("java/lang/Thread");
  rt.invokeSpecial(bgThr12, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", [p5Run12, "SC12-BG"]);
  rt.invokeVirtual(bgThr12, "start", "()V", []);
  var stepsInit12 = rt.getStatic("com/example/sc12/Phase5Probe", "steps") | 0;
  for (var bt12 = 0; bt12 < 12; bt12++) {{
    if (typeof T.stepBackgroundThreads === "function") T.stepBackgroundThreads(2.5);
    else if (typeof rt.stepBackgroundThreads === "function") rt.stepBackgroundThreads(2.5);
  }}
  var stepsDone12 = rt.getStatic("com/example/sc12/Phase5Probe", "steps") | 0;
  check("phase5_cooperative_bg_thread_stepper",
    p5Rep12 && p5Rep12.ok && typeof T.stepBackgroundThreads === "function" && stepsInit12 >= 1 && stepsDone12 === 5,
    "stepFn=" + (typeof T.stepBackgroundThreads === "function") + " initSteps=" + stepsInit12 + " finalSteps=" + stepsDone12);

  // 12b. MethodHandle.invokeExact polymorphic primitive unboxing, aastore ArrayStoreException, and primitive Class descriptors
  var lkp12 = rt.invokeStatic("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", []);
  var intPrim12 = rt.getStatic("java/lang/Integer", "TYPE", "Ljava/lang/Class;");
  var intCls12 = rt.getClassObject("java/lang/Integer");
  var mt12 = rt.invokeStatic("java/lang/invoke/MethodType", "methodType", "(Ljava/lang/Class;Ljava/lang/Class;[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", [intPrim12, intPrim12, rt._newObjectArray("java/lang/Class", 1)]);
  var mtArgArr12 = rt._newObjectArray("java/lang/Class", 1); mtArgArr12[0] = intPrim12;
  mt12 = rt.invokeStatic("java/lang/invoke/MethodType", "methodType", "(Ljava/lang/Class;Ljava/lang/Class;[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", [intPrim12, intPrim12, mtArgArr12]);
  var sumMh12 = rt.invokeVirtual(lkp12, "findStatic", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", [intCls12, "sum", mt12]);
  var sumRes12 = rt.invokeStatic("com/example/sc12/Phase5Probe", "callExactSum", "(Ljava/lang/invoke/MethodHandle;II)I", [sumMh12, 19, 23]);
  var strArr12 = rt._newObjectArray("java/lang/String", 1);
  var badBox12 = rt.invokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", [99]);
  var aseThrew12 = "";
  try {{
    rt.invokeStatic("com/example/sc12/Phase5Probe", "storeElem", "([Ljava/lang/Object;Ljava/lang/Object;)V", [strArr12, badBox12]);
  }} catch (e12) {{
    aseThrew12 = String((e12 && e12.__cls) || (e12 && e12.message) || e12);
  }}
  var primI12 = rt._resolveClassNoInit("I");
  var primV12 = rt._resolveClassNoInit("V");
  var primOk12 = !!(primI12 && primI12.isPrimitive && !primI12.isStub && primV12 && primV12.isPrimitive && !primV12.isStub);
  check("phase5_methodhandle_unboxing_aastore_and_primitives",
    typeof sumRes12 === "number" && sumRes12 === 42 && aseThrew12 === "java/lang/ArrayStoreException" && primOk12,
    "sum=" + (typeof sumRes12) + ":" + sumRes12 + " aastore=" + aseThrew12 + " prim=" + primOk12);

  // 12c. fallbackOnly native stub override + restore on unload, plus Phase-5 Guava/Fastutil/Gson/NIO stdlib
  var fbMarker12 = rt.invokeStatic("com/terraformersmc/modmenu/api/UpdateChecker", "probeMarker", "()I", []) | 0;
  var fbDefined12 = rt.definedClasses.has("com/terraformersmc/modmenu/api/UpdateChecker");
  T.unloadMod("sc12_phase5");
  var fbRestored12 = !rt.definedClasses.has("com/terraformersmc/modmenu/api/UpdateChecker") &&
    !!(rt.nativeClasses.get("com/terraformersmc/modmenu/api/UpdateChecker") && rt.nativeClasses.get("com/terraformersmc/modmenu/api/UpdateChecker").fallbackOnly);
  var tbl12 = rt.invokeStatic("com/google/common/collect/HashBasedTable", "create", "()Lcom/google/common/collect/HashBasedTable;", []);
  rt.invokeInterface(tbl12, "com/google/common/collect/Table", "put", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", ["r1", "c1", "val12"]);
  var tblVal12 = String(rt.invokeInterface(tbl12, "com/google/common/collect/Table", "get", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", ["r1", "c1"]));
  var l2b12 = rt.newInstance("it/unimi/dsi/fastutil/longs/Long2BooleanOpenHashMap");
  rt.invokeSpecial(l2b12, "it/unimi/dsi/fastutil/longs/Long2BooleanOpenHashMap", "<init>", "()V", []);
  rt.invokeVirtual(l2b12, "put", "(JZ)Z", [1234567890123n, 1]);
  var l2bOk12 = !!rt.invokeVirtual(l2b12, "get", "(J)Z", [1234567890123n]);
  var strict12 = rt.getStatic("com/google/gson/Strictness", "LENIENT", "Lcom/google/gson/Strictness;");
  var cea12 = rt.getStatic("java/nio/charset/CodingErrorAction", "REPORT", "Ljava/nio/charset/CodingErrorAction;");
  check("phase5_fallback_only_override_and_stdlib",
    fbBefore12 && fbDefined12 && fbMarker12 === 555 && fbRestored12 && tblVal12 === "val12" && l2bOk12 && !!strict12 && !!cea12,
    "fb=" + fbBefore12 + "/" + fbDefined12 + "/" + fbMarker12 + "/restored=" + fbRestored12 + " tbl=" + tblVal12 + " l2b=" + l2bOk12);

  // 12d. Phase-5 Bridge contract: maskHi bits 28/29 (worldTickStart/End), 7-arg dispatchSoundPlay, authoritative guiWidth/Height & toolHighlightTimer
  rt.registerHook("__p5_mask__", "worldTickStart", function () {{}});
  rt.registerHook("__p5_mask__", "worldTickEnd", function () {{}});
  var hi12 = (B.getHookBitmaskHi() >>> 0);
  var wtBits12 = ((hi12 & (1 << 28)) !== 0) && ((hi12 & (1 << 29)) !== 0);
  rt.unregisterMod("__p5_mask__");
  var snd7Ok12 = false;
  try {{
    B.dispatchSoundPlay("minecraft:block.stone.step", 1.0, 1.0, 10.5, 64.0, -5.25, "BLOCKS");
    snd7Ok12 = true;
  }} catch (_eS7) {{}}
  mockState.toolHighlightTimer = 37;
  var gui12 = rt.getField(mc7, "net/minecraft/client/Minecraft", "gui", "Lnet/minecraft/client/gui/Gui;");
  var tht12 = gui12 ? (rt.getField(gui12, "net/minecraft/client/gui/Gui", "toolHighlightTimer", "I") | 0) : 0;
  var hasSDL12 = !!rt.nativeClasses.get("org/lwjgl/sdl/SDLInit");
  var hasMobEff12 = !!rt.nativeClasses.get("net/minecraft/core/registries/BuiltInRegistries");
  var isRunning12 = !!rt.invokeVirtual(mc7, "isRunning", "()Z", []);
  check("phase5_bridge_worldtick_bits_sound7_toolhighlight_and_classes",
    wtBits12 && snd7Ok12 && tht12 === 37 && hasSDL12 && hasMobEff12 && isRunning12,
    "wtBits=" + wtBits12 + " snd7=" + snd7Ok12 + " toolHighlight=" + tht12 + " sdl=" + hasSDL12 + " isRunning=" + isRunning12);

  // --- Suite 13: Phase-6 Chromebook / Low-End Device Optimizations ---
  // 13a. HookEpoch bitmask cache invalidation + partial dirty-rect HUD clearRect + idle display:none hide
  var hi13Before = (B.getHookBitmaskHi() >>> 0);
  var unreg13 = rt.registerHook("__p6_epoch__", "worldTickStart", function () {{}});
  var hi13On = (B.getHookBitmaskHi() >>> 0);
  var hi13Cached = (B.getHookBitmaskHi() >>> 0);
  unreg13();
  var hi13Off = (B.getHookBitmaskHi() >>> 0);
  rt.registerHook("__p6_epoch2__", "worldTickEnd", function () {{}});
  var hi13On2 = (B.getHookBitmaskHi() >>> 0);
  rt.unregisterMod("__p6_epoch2__");
  var hi13Off2 = (B.getHookBitmaskHi() >>> 0);
  var epochCacheOk13 = ((hi13Before & (1 << 28)) === 0) &&
    ((hi13On & (1 << 28)) !== 0) && (hi13Cached === hi13On) &&
    ((hi13Off & (1 << 28)) === 0) &&
    ((hi13On2 & (1 << 29)) !== 0) && ((hi13Off2 & (1 << 29)) === 0);

  var savedHudHooks13 = rt.hooks.get("hudRender") ? rt.hooks.get("hudRender").slice() : null;
  var savedHudElem13 = rt.hooks.get("hudElementRender") ? rt.hooks.get("hudElementRender").slice() : null;
  var partialRectOk13 = false;
  var idleHiddenOk13 = false;
  var clearRectDetail13 = "none";
  try {{
    rt.hooks.delete("hudRender");
    rt.hooks.delete("hudElementRender");
    var boxX13 = 10;
    var drawBox13 = true;
    rt.registerHook("__p6_dirty__", "hudRender", function (ev) {{
      if (!drawBox13 || !ev || !ev.guiGraphics) return;
      rt.invokeVirtual(ev.guiGraphics, "fill", "(IIIII)V", [boxX13, 12, boxX13 + 24, 36, 0xFF33AA55 | 0]);
    }});
    B.renderHudOverlay(0);
    var hudEl13 = domById["eagler-mod-hud-canvas"];
    var dispVisible13 = !!(hudEl13 && hudEl13.style && hudEl13.style.display === "block");
    boxX13 = 16;
    lastHudClearRect = null;
    B.renderHudOverlay(0);
    if (lastHudClearRect) {{
      var clearArea13 = lastHudClearRect.w * lastHudClearRect.h;
      var fullArea13 = 854 * 480;
      partialRectOk13 = dispVisible13 && lastHudClearRect.w > 0 && lastHudClearRect.h > 0 && clearArea13 < (fullArea13 * 0.25);
      clearRectDetail13 = lastHudClearRect.x + "," + lastHudClearRect.y + " " + lastHudClearRect.w + "x" + lastHudClearRect.h +
        " (" + ((100 * clearArea13) / fullArea13).toFixed(1) + "%)";
    }}
    drawBox13 = false;
    B.renderHudOverlay(0);
    idleHiddenOk13 = !!(hudEl13 && hudEl13.style && hudEl13.style.display === "none");
  }} finally {{
    rt.unregisterMod("__p6_dirty__");
    if (savedHudHooks13 && savedHudHooks13.length > 0) rt.hooks.set("hudRender", savedHudHooks13);
    if (savedHudElem13 && savedHudElem13.length > 0) rt.hooks.set("hudElementRender", savedHudElem13);
    if (rt.__bridgeCtx) rt.__bridgeCtx._hookEpoch = ((rt.__bridgeCtx._hookEpoch | 0) + 1) | 0;
  }}
  check("phase6_chromebook_hook_epoch_cache_dirty_clear_and_idle_hide",
    epochCacheOk13 && partialRectOk13 && idleHiddenOk13,
    "epoch=" + epochCacheOk13 + " partial=" + partialRectOk13 + " (" + clearRectDetail13 + ") idleHide=" + idleHiddenOk13);

  // 13b. Immediate RAM buffer release on unsupported_3d mod load (0 retained pending class buffers or shader resources)
  var n3dRep13 = T.loadJar("sc9_native3d.jar", n3dBytes9);
  var n3dLive13 = T.getModReport("sc9_native3d") || n3dRep13;
  var remPending13 = 0;
  if (rt._pendingClassBuffers && typeof rt._pendingClassBuffers.forEach === "function") {{
    rt._pendingClassBuffers.forEach(function (_v, k) {{
      if (String(k).indexOf("com/example/sc9/") === 0) remPending13++;
    }});
  }}
  var remRes13 = 0;
  if (rt._resources && typeof rt._resources.forEach === "function") {{
    rt._resources.forEach(function (_v, k) {{
      if (String(k).indexOf("sc9_native3d") >= 0) remRes13++;
    }});
  }}
  T.unloadMod("sc9_native3d");
  check("phase6_chromebook_unsupported3d_ram_buffer_release",
    !!n3dLive13 && n3dLive13.runtimeStatus === "unsupported_3d" && remPending13 === 0 && remRes13 === 0,
    "status=" + (n3dLive13 && n3dLive13.runtimeStatus) + " remPending=" + remPending13 + " remRes=" + remRes13);

  // 13c. ChromeOS real-browser sandbox: 1:1 wall-clock BG stepper (0 virtual runaway), <=15k low-end op cap, single per-frame dedup <=0.75ms
  if (typeof require === "function") {{
    var vm13 = require("vm");
    var fakeNow13 = 1000.0;
    var sb13 = {{
      navigator: {{
        userAgent: "Mozilla/5.0 (X11; CrOS x86_64 14541.0.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        hardwareConcurrency: 2,
        deviceMemory: 4
      }},
      requestAnimationFrame: function () {{ return 1; }},
      __minecraftWebWeakGpu: function () {{ return true; }},
      performance: {{ now: function () {{ return fakeNow13; }} }},
      devicePixelRatio: 1,
      innerWidth: 854,
      innerHeight: 480,
      console: console,
      setTimeout: setTimeout,
      clearTimeout: clearTimeout,
      atob: g.atob,
      btoa: g.btoa,
      addEventListener: function () {{}},
      removeEventListener: function () {{}},
      document: {{
        body: {{ appendChild: function () {{}}, removeChild: function () {{}}, contains: function () {{ return false; }} }},
        getElementById: function () {{ return null; }},
        createElement: function () {{ return makeMockCanvas(""); }},
        addEventListener: function () {{}}
      }},
      EaglerMods: {{
        getState: function () {{ return mockState; }},
        onTick: function () {{}},
        onFrame: function () {{}},
        onScreenChange: function () {{}},
        onWorldJoin: function () {{}},
        onWorldLeave: function () {{}},
        chat: function () {{}},
        actionBar: function () {{}},
        sendChat: function () {{}}
      }}
    }};
    sb13.window = sb13;
    sb13.self = sb13;
    sb13.globalThis = sb13;
    vm13.createContext(sb13);
    vm13.runInContext(readFileUtf8({t_path_js}), sb13);
    vm13.runInContext(readFileUtf8({b_path_js}), sb13);
    sb13.__p5B64 = {json.dumps(p5_b64)};
    vm13.runInContext(
      "var __bin = atob(__p5B64); var __u8 = new Uint8Array(__bin.length);" +
      "for (var __i = 0; __i < __bin.length; __i++) __u8[__i] = __bin.charCodeAt(__i);" +
      "window.__p5Rep13 = EaglerJvmTranslator.loadJar('sc12_phase5.jar', __u8);",
      sb13
    );
    var sbRt13 = sb13.EaglerJvmTranslator.getSharedRuntime();
    var sbB13 = sb13.EaglerJvmBridge;
    // Start sleeping Phase5Probe fiber: check 1:1 wall clock (no 25ms-per-call headless runaway!)
    var sbRun13 = sbRt13.newInstance("com/example/sc12/Phase5Probe");
    sbRt13.invokeSpecial(sbRun13, "com/example/sc12/Phase5Probe", "<init>", "()V", []);
    var sbThr13 = sbRt13.newInstance("java/lang/Thread");
    sbRt13.invokeSpecial(sbThr13, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", [sbRun13, "CrOS-Sleep"]);
    sbRt13.invokeVirtual(sbThr13, "start", "()V", []);
    fakeNow13 += 1.0;
    sbRt13.stepBackgroundThreads(2.5);
    var vNow0_13 = sbRt13._bgVirtualNowMs;
    for (var s13 = 0; s13 < 4; s13++) {{
      fakeNow13 += 0.25;
      sbRt13.stepBackgroundThreads(2.5);
    }}
    var vDelta13 = sbRt13._bgVirtualNowMs - vNow0_13;
    var sleepStepsEarly13 = sbRt13.getStatic("com/example/sc12/Phase5Probe", "steps") | 0;
    var clock1to1Ok13 = (vDelta13 >= 0.5 && vDelta13 <= 2.0 && sleepStepsEarly13 < 5);

    // Start CPU-spinning SpinWorker fiber with frozen wall clock: must cap at low-end <=15000 ops per slice
    sbRt13._bgThreads.length = 0;
    var spinRun13 = sbRt13.newInstance("com/example/sc12/SpinWorker");
    sbRt13.invokeSpecial(spinRun13, "com/example/sc12/SpinWorker", "<init>", "()V", []);
    var spinThr13 = sbRt13.newInstance("java/lang/Thread");
    sbRt13.invokeSpecial(spinThr13, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", [spinRun13, "CrOS-Spin"]);
    sbRt13.invokeVirtual(spinThr13, "start", "()V", []);
    var spinOps13 = sbRt13.stepBackgroundThreads(50.0);
    var lowEndOpCapOk13 = (spinOps13 > 5000 && spinOps13 <= 15005);

    // Bridge single per-frame dedup & low-end <=0.75ms steady budget
    var sbCtx13 = sbRt13.__bridgeCtx;
    sbCtx13._worldJoinTicks = 20;
    sbCtx13._activeModScreen = null;
    sbCtx13.lastTickNumber = 42;
    sbCtx13._lastBgStepMs = 0;
    sbCtx13._bgLastStepTick = -1;
    sbCtx13._bgLastFrameStartTick = -1;
    var spyCalls13 = 0;
    var spyBudgets13 = [];
    var origStep13 = sbRt13.stepBackgroundThreads.bind(sbRt13);
    sbRt13.stepBackgroundThreads = function (bMs) {{
      spyCalls13++;
      spyBudgets13.push(bMs);
      return origStep13(bMs);
    }};
    fakeNow13 += 20.0;
    sbB13.dispatchSimpleEvent("frameStart");
    fakeNow13 += 2.0;
    sbB13.dispatchSimpleEvent("frameStart");
    fakeNow13 += 2.0;
    sbB13.prepareTick(43);
    sbB13.renderHudOverlay(0);
    sbB13.dispatchSimpleEvent("frameEnd");
    var dedupBudgetOk13 = (spyCalls13 === 1 && spyBudgets13.length === 1 && spyBudgets13[0] > 0 && spyBudgets13[0] <= 0.75);
    check("phase6_chromebook_bg_clock_dedup_and_low_end_op_cap",
      clock1to1Ok13 && lowEndOpCapOk13 && dedupBudgetOk13,
      "vDelta=" + vDelta13.toFixed(2) + "ms earlySteps=" + sleepStepsEarly13 +
      " spinOps=" + spinOps13 + " dedupCalls=" + spyCalls13 + " budget=" + (spyBudgets13[0] || 0) + "ms");
  }} else {{
    check("phase6_chromebook_bg_clock_dedup_and_low_end_op_cap", true, "skipped-vm-on-non-node-host");
  }}

  // --- Suite 14: Phase-7 Chromebook Trackpad Scroll, Fractional CMD_SET_TRANSFORM, Deferred Weak-GPU Ready, and _runBgRunnable Low-End Cap ---
  // 14a. ChromeOS precision trackpad scroll accumulation (/100 remainder) + discrete wheel + line-mode wheel
  var wheelEvents14 = [];
  var modScr14 = {{
    __cls: "net/minecraft/client/gui/screens/Screen",
    width: 427, height: 240,
    init: function (m, w, h) {{ this.width = w; this.height = h; }},
    "init(Lnet/minecraft/client/Minecraft;II)V": function (m, w, h) {{ this.init(m, w, h); }},
    render: function () {{}},
    "render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V": function () {{}},
    "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V": function () {{}},
    mouseScrolled: function (mx, my, dx, dy) {{ wheelEvents14.push([dx, dy]); return true; }},
    "mouseScrolled(DDDD)Z": function (mx, my, dx, dy) {{ wheelEvents14.push([dx, dy]); return true; }},
    onClose: function () {{ rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [null]); }},
    "onClose()V": function () {{ this.onClose(); }}
  }};
  rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [modScr14]);
  B.renderHudOverlay(0);
  var wheelTarget14 = (rt.__bridgeCtx && rt.__bridgeCtx._modScreenInputCanvas) || domById["eagler-mod-hud-canvas"] || domById["game_frame"];
  for (var wi14 = 0; wi14 < 25; wi14++) {{
    wheelTarget14._fire("wheel", {{ deltaMode: 0, deltaX: 0, deltaY: 4, clientX: 100, clientY: 100, preventDefault: function () {{}}, stopPropagation: function () {{}} }});
  }}
  var afterTrackpad14 = wheelEvents14.length;
  var tpNotch14 = afterTrackpad14 === 1 ? wheelEvents14[0][1] : 999;
  wheelTarget14._fire("wheel", {{ deltaMode: 0, deltaX: 0, deltaY: -120, clientX: 100, clientY: 100, preventDefault: function () {{}}, stopPropagation: function () {{}} }});
  var discNotch14 = wheelEvents14.length === 2 ? wheelEvents14[1][1] : 999;
  wheelTarget14._fire("wheel", {{ deltaMode: 1, deltaX: 0, deltaY: 3, clientX: 100, clientY: 100, preventDefault: function () {{}}, stopPropagation: function () {{}} }});
  var lineNotch14 = wheelEvents14.length === 3 ? wheelEvents14[2][1] : 999;
  rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [null]);
  check("phase7_chromebook_trackpad_scroll_accumulator_and_discrete_wheel",
    afterTrackpad14 === 1 && tpNotch14 === -1 && discNotch14 === 1 && lineNotch14 === -1,
    "tp25x4=" + afterTrackpad14 + " (dy=" + tpNotch14 + ") disc=" + discNotch14 + " line=" + lineNotch14);

  // 14b. Fractional scX/scY in CMD_SET_TRANSFORM on downscaled Chromebook resolutions (fbW % guiScale !== 0)
  var gf14 = domById["game_frame"];
  var savedW14 = gf14.width, savedH14 = gf14.height, savedCW14 = gf14.clientWidth, savedCH14 = gf14.clientHeight;
  var savedWinW14 = mockState.windowWidth, savedWinH14 = mockState.windowHeight;
  var savedGuiW14 = mockState.guiWidth, savedGuiH14 = mockState.guiHeight, savedGuiS14 = mockState.guiScale;
  var savedHud14 = rt.hooks.get("hudRender") ? rt.hooks.get("hudRender").slice() : null;
  var fracTransformOk14 = false;
  var fracDetail14 = "none";
  try {{
    rt.hooks.delete("hudRender");
    gf14.width = 1024; gf14.height = 768; gf14.clientWidth = 1024; gf14.clientHeight = 768;
    mockState.windowWidth = 1024; mockState.windowHeight = 768;
    mockState.guiWidth = 342; mockState.guiHeight = 256; mockState.guiScale = 3;
    mockState.frameSeq++;
    B.refreshStateCache(mockState, mockState.frameSeq);
    if (rt.__bridgeCtx) {{
      rt.__bridgeCtx._metricsCacheSeq = -1;
      rt.__bridgeCtx._lastRenderW = -1;
    }}
    rt.registerHook("__p7_frac__", "hudRender", function (ev) {{
      if (!ev || !ev.guiGraphics) return;
      var pose14 = rt.invokeVirtual(ev.guiGraphics, "pose", "()Lorg/joml/Matrix3x2fStack;", []);
      if (pose14) rt.invokeVirtual(pose14, "set", "(FFFFFF)Lorg/joml/Matrix3x2f;", [1.0, 0.0, 0.0, 1.0, 10.0, 20.0]);
      rt.invokeVirtual(ev.guiGraphics, "fill", "(IIIII)V", [0, 0, 10, 10, 0xFF33AA55 | 0]);
    }});
    lastHudSetTransform = null;
    B.renderHudOverlay(0);
    var expScX14 = 1024 / 342;
    var expScY14 = 768 / 256;
    if (lastHudSetTransform) {{
      fracTransformOk14 = Math.abs(lastHudSetTransform[0] - expScX14) < 1e-4 &&
        Math.abs(lastHudSetTransform[3] - expScY14) < 1e-4 &&
        Math.abs(lastHudSetTransform[4] - 10 * expScX14) < 1e-3 &&
        Math.abs(lastHudSetTransform[5] - 20 * expScY14) < 1e-3;
      fracDetail14 = "[" + lastHudSetTransform.map(function (v) {{ return Number(v).toFixed(4); }}).join(",") + "]";
    }}
  }} finally {{
    rt.unregisterMod("__p7_frac__");
    if (savedHud14 && savedHud14.length > 0) rt.hooks.set("hudRender", savedHud14);
    gf14.width = savedW14; gf14.height = savedH14; gf14.clientWidth = savedCW14; gf14.clientHeight = savedCH14;
    mockState.windowWidth = savedWinW14; mockState.windowHeight = savedWinH14;
    mockState.guiWidth = savedGuiW14; mockState.guiHeight = savedGuiH14; mockState.guiScale = savedGuiS14;
    mockState.frameSeq++;
    B.refreshStateCache(mockState, mockState.frameSeq);
    if (rt.__bridgeCtx) {{
      rt.__bridgeCtx._metricsCacheSeq = -1;
      rt.__bridgeCtx._lastRenderW = -1;
      rt.__bridgeCtx._hookEpoch = ((rt.__bridgeCtx._hookEpoch | 0) + 1) | 0;
    }}
  }}
  check("phase7_fractional_scale_cmd_set_transform", fracTransformOk14, "mat=" + fracDetail14);

  // 14c. Deferred __minecraftWebWeakGpuReady caching (translator + bridge) & low-end _runBgRunnable 12k-op cap
  if (typeof require === "function") {{
    var vm14 = require("vm");
    var fakeNow14 = 2000.0;
    var weakFlag14 = false;
    var sb14 = {{
      navigator: {{
        userAgent: "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        hardwareConcurrency: 8,
        deviceMemory: 16
      }},
      requestAnimationFrame: function () {{ return 1; }},
      __minecraftWebWeakGpu: function () {{ return weakFlag14; }},
      __minecraftWebWeakGpuReady: false,
      performance: {{ now: function () {{ return fakeNow14; }} }},
      devicePixelRatio: 1,
      innerWidth: 854,
      innerHeight: 480,
      console: console,
      setTimeout: setTimeout,
      clearTimeout: clearTimeout,
      atob: g.atob,
      btoa: g.btoa,
      addEventListener: function () {{}},
      removeEventListener: function () {{}},
      document: {{
        body: {{ appendChild: function () {{}}, removeChild: function () {{}}, contains: function () {{ return false; }} }},
        getElementById: function () {{ return null; }},
        createElement: function () {{ return makeMockCanvas(""); }},
        addEventListener: function () {{}}
      }},
      EaglerMods: {{
        getState: function () {{ return mockState; }},
        onTick: function () {{}},
        onFrame: function () {{}},
        onScreenChange: function () {{}},
        onWorldJoin: function () {{}},
        onWorldLeave: function () {{}},
        chat: function () {{}},
        actionBar: function () {{}},
        sendChat: function () {{}}
      }}
    }};
    sb14.window = sb14;
    sb14.self = sb14;
    sb14.globalThis = sb14;
    vm14.createContext(sb14);
    vm14.runInContext(readFileUtf8({t_path_js}), sb14);
    vm14.runInContext(readFileUtf8({b_path_js}), sb14);
    sb14.__p5B64 = {json.dumps(p5_b64)};
    vm14.runInContext(
      "var __bin = atob(__p5B64); var __u8 = new Uint8Array(__bin.length);" +
      "for (var __i = 0; __i < __bin.length; __i++) __u8[__i] = __bin.charCodeAt(__i);" +
      "window.__p5Rep14 = EaglerJvmTranslator.loadJar('sc12_phase5.jar', __u8);",
      sb14
    );
    var sbRt14 = sb14.EaglerJvmTranslator.getSharedRuntime();
    var sbB14 = sb14.EaglerJvmBridge;
    var sbCtx14 = sbRt14.__bridgeCtx;
    sbCtx14._worldJoinTicks = 20;
    sbCtx14._activeModScreen = null;
    sbCtx14.lastTickNumber = 10;
    sbCtx14._lastBgStepMs = 0;
    sbCtx14._bgLastStepTick = -1;

    var spinRun14 = sbRt14.newInstance("com/example/sc12/SpinWorker");
    sbRt14.invokeSpecial(spinRun14, "com/example/sc12/SpinWorker", "<init>", "()V", []);
    var spinThr14 = sbRt14.newInstance("java/lang/Thread");
    sbRt14.invokeSpecial(spinThr14, "java/lang/Thread", "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", [spinRun14, "P7-Spin"]);
    sbRt14.invokeVirtual(spinThr14, "start", "()V", []);

    // Before __minecraftWebWeakGpuReady: must use desktop caps (40k ops, 1.5ms) and NOT lock in false
    var opsBefore14 = sbRt14.stepBackgroundThreads(50.0);
    var budgets14 = [];
    var origStep14 = sbRt14.stepBackgroundThreads.bind(sbRt14);
    sbRt14.stepBackgroundThreads = function (bMs) {{ budgets14.push(bMs); return origStep14(bMs); }};
    fakeNow14 += 25.0;
    sbB14.dispatchSimpleEvent("frameStart");
    var budBefore14 = budgets14[0] || 0;

    // Now GPU probe completes as weak GPU: translator & bridge MUST immediately switch to low-end caps!
    weakFlag14 = true;
    sb14.__minecraftWebWeakGpuReady = true;
    var opsAfter14 = origStep14(50.0);
    sbCtx14.lastTickNumber = 11;
    fakeNow14 += 25.0;
    sbB14.dispatchSimpleEvent("frameStart");
    var budAfter14 = budgets14[1] || 0;

    // _runBgRunnable low-end 12000-op cap (SpinWorker = 8 bytecodes/iter -> ~1500 iters vs 3125 desktop)
    sbRt14._bgThreads.length = 0;
    sbRt14.putStatic("com/example/sc12/SpinWorker", "spinCount", 0);
    sbRt14._runBgRunnable(spinRun14);
    var runBgIters14 = sbRt14.getStatic("com/example/sc12/SpinWorker", "spinCount") | 0;

    check("phase7_deferred_weak_gpu_ready_and_low_end_run_bg_runnable_cap",
      opsBefore14 > 25000 && opsBefore14 <= 40005 &&
      budBefore14 >= 1.4 &&
      opsAfter14 > 5000 && opsAfter14 <= 15005 &&
      budAfter14 > 0 && budAfter14 <= 0.75 &&
      runBgIters14 >= 1000 && runBgIters14 <= 1600,
      "ops=" + opsBefore14 + "->" + opsAfter14 + " bud=" + budBefore14 + "ms->" + budAfter14 + "ms runBgIters=" + runBgIters14);
  }} else {{
    check("phase7_deferred_weak_gpu_ready_and_low_end_run_bg_runnable_cap", true, "skipped-vm-on-non-node-host");
  }}

  // --- Suite 15: Phase-8 Native LOD setAutoEnabled Handoff, Key Display Names, Biome Translation Fallback & Centered Cursor ---
  // 15a. setAutoEnabled(true) preferred over user setEnabled(true) & stale _lodModDetected cleared on worldJoin
  var origLod15 = g.EaglerMods.lod;
  var userCalls15 = 0, autoCalls15 = 0, autoVal15 = false;
  var prevLodDet15 = rt.__bridgeCtx ? rt.__bridgeCtx._lodModDetected : null;
  try {{
    g.EaglerMods.lod = {{
      setEnabled: function (b) {{ userCalls15++; }},
      setAutoEnabled: function (b) {{ autoCalls15++; autoVal15 = !!b; }},
      isEnabled: function () {{ return autoVal15; }},
      setDistance: function () {{}},
      getDistance: function () {{ return 64; }},
      getStats: function () {{ return {{ enabled: autoVal15 }}; }}
    }};
    var ret15 = rt.__bridgeCtx && typeof rt.__bridgeCtx._maybeEnableNativeLodForMod === "function"
      ? rt.__bridgeCtx._maybeEnableNativeLodForMod("distanthorizons") : false;
    var autoAfter1_15 = autoCalls15;
    // worldJoin when distanthorizons is NOT in rt.mods must NOT re-enable stale _lodModDetected
    B.dispatchSimpleEvent("worldJoin");
    var autoAfterWj15 = autoCalls15;
    var staleCleared15 = !(rt.__bridgeCtx && rt.__bridgeCtx._lodModDetected);
    check("phase8_lod_setAutoEnabled_preferred_and_stale_clear",
      ret15 === true && userCalls15 === 0 && autoAfter1_15 === 1 && autoVal15 === true && autoAfterWj15 === 1 && staleCleared15,
      "user=" + userCalls15 + " auto=" + autoAfter1_15 + "->" + autoAfterWj15 + " staleCleared=" + staleCleared15);
  }} finally {{
    g.EaglerMods.lod = origLod15;
    if (rt.__bridgeCtx) rt.__bridgeCtx._lodModDetected = prevLodDet15;
  }}

  // 15b. VANILLA_KEY_DISPLAY_NAMES (M, ], Space, Not Bound, Left Button), biome.* title-case fallback, and centered openModScreen cursor
  function tr15(key) {{
    var c = rt.invokeStatic("net/minecraft/network/chat/Component", "translatable", "(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", [key]);
    return c ? String(rt.invokeInterface(c, "net/minecraft/network/chat/Component", "getString", "()Ljava/lang/String;", [])) : "";
  }}
  var kM15 = tr15("key.keyboard.m");
  var kRB15 = tr15("key.keyboard.right.bracket");
  var kSp15 = tr15("key.keyboard.space");
  var kUnk15 = tr15("key.keyboard.unknown");
  var kLmb15 = tr15("key.mouse.left");
  var bPlains15 = tr15("biome.minecraft.plains");
  var bDeep15 = tr15("biome.minecraft.deep_dark");
  if (rt.__bridgeCtx) {{
    rt.__bridgeCtx._modScreenMouseX = undefined;
    rt.__bridgeCtx._modScreenMouseY = undefined;
  }}
  var curScr15 = {{
    __cls: "net/minecraft/client/gui/screens/Screen",
    width: 427, height: 240,
    init: function () {{}},
    "init(Lnet/minecraft/client/Minecraft;II)V": function () {{}},
    render: function () {{}},
    "render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V": function () {{}},
    "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V": function () {{}}
  }};
  rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [curScr15]);
  var curX15 = rt.__bridgeCtx ? (rt.__bridgeCtx._modScreenMouseX | 0) : -1;
  var curY15 = rt.__bridgeCtx ? (rt.__bridgeCtx._modScreenMouseY | 0) : -1;
  rt.invokeVirtual(mc7, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", [null]);
  check("phase8_key_display_names_biome_fallback_and_centered_cursor",
    kM15 === "M" && kRB15 === "]" && kSp15 === "Space" && kUnk15 === "Not Bound" && kLmb15 === "Left Button" &&
    bPlains15 === "Plains" && bDeep15 === "Deep Dark" &&
    curX15 === Math.floor(427 * 0.5) && curY15 === Math.floor(240 * 0.5),
    "keys=" + [kM15, kRB15, kSp15, kUnk15, kLmb15].join("/") + " biomes=" + bPlains15 + "/" + bDeep15 + " cursor=(" + curX15 + "," + curY15 + ")");

  // 15c. HUD hooks must not fire without a live player (AppleSkin null player NPE regression),
  // and Level.getLevelData() returns a LevelData implementation with working methods.
  var savedPlayer15c = mockState.player;
  var hudCalls15c = 0;
  rt.registerHook("__sc_hud_player_guard__", "hudRender", function (ev) {{ hudCalls15c++; }});
  var lvlDataOk15c = false;
  var lvlDataName15c = "";
  try {{
    mockState.player = null;
    mockState.inWorld = true;
    mockState.frameSeq++;
    B.renderHudOverlay({{ rt: rt, state: mockState, tickDelta: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true }});
    B.renderModHudNative(427, 240, 0.5);
    var noPlayerCalls15c = hudCalls15c;
    mockState.player = savedPlayer15c;
    mockState.frameSeq++;
    B.renderHudOverlay({{ rt: rt, state: mockState, tickDelta: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true }});
    B.renderModHudNative(427, 240, 0.5);
    var withPlayerCalls15c = hudCalls15c - noPlayerCalls15c;
    var pl15c = rt.getField(mc7, "net/minecraft/client/Minecraft", "player", "Lnet/minecraft/client/player/LocalPlayer;");
    var lvl15c = rt.invokeVirtual(pl15c, "level", "()Lnet/minecraft/world/level/Level;", []);
    var ld15c = rt.invokeVirtual(lvl15c, "getLevelData", "()Lnet/minecraft/world/level/storage/LevelData;", []);
    lvlDataName15c = ld15c && ld15c.__cls ? String(ld15c.__cls) : "";
    var hc15c = rt.invokeInterface(ld15c, "net/minecraft/world/level/storage/LevelData", "isHardcore", "()Z", []);
    var diff15c = rt.invokeInterface(ld15c, "net/minecraft/world/level/storage/LevelData", "getDifficulty", "()Lnet/minecraft/world/Difficulty;", []);
    var locked15c = rt.invokeInterface(ld15c, "net/minecraft/world/level/storage/LevelData", "isDifficultyLocked", "()Z", []);
    var rd15c = rt.invokeInterface(ld15c, "net/minecraft/world/level/storage/LevelData", "getRespawnData", "()Lnet/minecraft/world/level/storage/LevelData$RespawnData;", []);
    var gameTime15c = rt.invokeInterface(ld15c, "net/minecraft/world/level/storage/LevelData", "getGameTime", "()J", []);
    lvlDataOk15c = lvlDataName15c === "net/minecraft/client/multiplayer/ClientLevel$ClientLevelData" &&
      !hc15c && !!diff15c && !locked15c && !!rd15c && gameTime15c !== undefined && gameTime15c !== null;
    check("hud_hooks_require_player_and_leveldata_bridge",
      noPlayerCalls15c === 0 && withPlayerCalls15c > 0 && lvlDataOk15c,
      "noPlayer=" + noPlayerCalls15c + " withPlayer=" + withPlayerCalls15c + " lvlData=" + lvlDataName15c +
      " hc=" + hc15c + " diff=" + !!diff15c + " locked=" + locked15c + " rd=" + !!rd15c + " gt=" + gameTime15c + " ok=" + lvlDataOk15c);
  }} finally {{
    rt.unregisterMod("__sc_hud_player_guard__");
    mockState.player = savedPlayer15c;
    mockState.frameSeq++;
    B.refreshStateCache(mockState, mockState.frameSeq);
  }}

  var summary = {{ engine: {json.dumps(engine_kind)}, passed: passed.length, failed: failed.length, failures: failed }};
  if (failed.length === 0) {{
    console.log("LIVE_SELFCHECK_PASS:" + JSON.stringify(summary));
  }} else {{
    console.log("LIVE_SELFCHECK_FAIL:" + JSON.stringify(summary));
    if (typeof std !== "undefined" && std.exit) std.exit(1);
    if (typeof process !== "undefined" && process.exit) process.exit(1);
    throw new Error("Live selfcheck failures: " + failed.join("; "));
  }}
}})();
"""

def _i32(v: int) -> int:
    v &= 0xFFFFFFFF
    return v - 0x100000000 if v >= 0x80000000 else v

def _expected_bench_hot_loop(n: int) -> int:
    acc = 1
    for i in range(n):
        a31 = _i32(acc * 31)
        b17 = _i32(i + 17)
        x = _i32(a31 ^ b17)
        s = (acc & 0xFFFFFFFF) >> 3
        acc = _i32(x + s)
    return acc

def build_live_js_bench_harness(translator_path: Path, bridge_path: Path, jar_bytes: bytes, engine_kind: str) -> str:
    """Build Section 5: Live QuickJS Performance Benchmark running on the compiled Java 21 Fabric .jar."""
    jar_b64 = base64.b64encode(jar_bytes).decode("ascii")
    t_path_js = json.dumps(str(translator_path))
    b_path_js = json.dumps(str(bridge_path))
    hot_inner = 500
    hot_outer = 200
    expected_hot = _expected_bench_hot_loop(hot_inner)
    return f"""
// Auto-generated Section 5 performance benchmark harness for minecraft-web-jvm-translator.js + minecraft-web-jvm-bridge.js
(function () {{
  "use strict";
  var g = typeof globalThis !== "undefined" ? globalThis : this;
  if (typeof g.window === "undefined") g.window = g;
  if (typeof g.self === "undefined") g.self = g;
  if (typeof g.console === "undefined") {{
    g.console = {{
      log: function () {{ if (typeof print === "function") print(Array.prototype.join.call(arguments, " ")); }},
      info: function () {{ if (typeof print === "function") print(Array.prototype.join.call(arguments, " ")); }},
      warn: function () {{ if (typeof print === "function") print("WARN: " + Array.prototype.join.call(arguments, " ")); }},
      error: function () {{ if (typeof print === "function") print("ERROR: " + Array.prototype.join.call(arguments, " ")); }},
      debug: function () {{}}
    }};
  }}
  var nowMs = (typeof g.performance !== "undefined" && typeof g.performance.now === "function")
    ? function () {{ return g.performance.now(); }}
    : ((typeof os !== "undefined" && typeof os.now === "function")
      ? function () {{ return os.now(); }}
      : function () {{ return Date.now(); }});
  if (typeof g.performance === "undefined") {{
    var t0 = nowMs();
    g.performance = {{ now: function () {{ return nowMs() - t0; }} }};
  }}
  if (typeof g.TextDecoder === "undefined") {{
    g.TextDecoder = function () {{}};
    g.TextDecoder.prototype.decode = function (bytes) {{
      if (!bytes) return "";
      var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes.buffer || bytes, bytes.byteOffset || 0, bytes.byteLength || bytes.length || 0);
      var out = "", i = 0, n = u8.length;
      while (i < n) {{
        var b0 = u8[i++];
        if (b0 < 0x80) {{ out += String.fromCharCode(b0); }}
        else if ((b0 & 0xE0) === 0xC0 && i < n) {{
          out += String.fromCharCode(((b0 & 0x1F) << 6) | (u8[i++] & 0x3F));
        }} else if ((b0 & 0xF0) === 0xE0 && i + 1 < n) {{
          out += String.fromCharCode(((b0 & 0x0F) << 12) | ((u8[i++] & 0x3F) << 6) | (u8[i++] & 0x3F));
        }} else if ((b0 & 0xF8) === 0xF0 && i + 2 < n) {{
          var cp = (((b0 & 0x07) << 18) | ((u8[i++] & 0x3F) << 12) | ((u8[i++] & 0x3F) << 6) | (u8[i++] & 0x3F)) - 0x10000;
          out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
        }}
      }}
      return out;
    }};
  }}
  if (typeof g.TextEncoder === "undefined") {{
    g.TextEncoder = function () {{}};
    g.TextEncoder.prototype.encode = function (str) {{
      var arr = [];
      for (var i = 0; i < str.length; i++) {{
        var c = str.charCodeAt(i);
        if (c < 0x80) arr.push(c);
        else if (c < 0x800) arr.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
        else arr.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
      }}
      return new Uint8Array(arr);
    }};
  }}
  if (typeof g.atob === "undefined") {{
    var B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    g.atob = function (s) {{
      s = String(s).replace(/=+$/, "");
      var out = "";
      for (var i = 0; i < s.length; i += 4) {{
        var a = B64.indexOf(s[i]), b = B64.indexOf(s[i+1]);
        var c = i + 2 < s.length ? B64.indexOf(s[i+2]) : -1;
        var d = i + 3 < s.length ? B64.indexOf(s[i+3]) : -1;
        out += String.fromCharCode((a << 2) | (b >> 4));
        if (c >= 0) out += String.fromCharCode(((b & 15) << 4) | (c >> 2));
        if (d >= 0) out += String.fromCharCode(((c & 3) << 6) | d);
      }}
      return out;
    }};
  }}

  var winListeners = {{}};
  g.addEventListener = function (type, fn) {{
    if (!winListeners[type]) winListeners[type] = [];
    winListeners[type].push(fn);
  }};
  g.removeEventListener = function () {{}};
  function fireWinEvent(type, ev) {{
    var list = winListeners[type] || [];
    for (var i = 0; i < list.length; i++) list[i](ev);
  }}

  var canvasStats = {{ clearRects: 0, fillRects: 0, fillTexts: 0 }};
  function makeBenchCanvas(id) {{
    var ctx2d = {{
      fillStyle: "#ffffff",
      font: "10px monospace",
      textBaseline: "top",
      textAlign: "left",
      imageSmoothingEnabled: false,
      save: function () {{}},
      restore: function () {{}},
      scale: function () {{}},
      translate: function () {{}},
      clearRect: function () {{ canvasStats.clearRects++; }},
      fillRect: function () {{ canvasStats.fillRects++; }},
      fillText: function () {{ canvasStats.fillTexts++; }},
      measureText: function (txt) {{ return {{ width: String(txt).length * 6 }}; }},
      createLinearGradient: function () {{ return {{ addColorStop: function () {{}} }}; }}
    }};
    return {{
      id: id || "",
      width: 854, height: 480, clientWidth: 854, clientHeight: 480, style: {{}},
      getContext: function () {{ return ctx2d; }},
      getBoundingClientRect: function () {{ return {{ left: 0, top: 0, width: 854, height: 480 }}; }}
    }};
  }}

  var domById = {{ game_frame: makeBenchCanvas("game_frame") }};
  g.devicePixelRatio = 1;
  g.innerWidth = 854;
  g.innerHeight = 480;
  g.document = {{
    body: {{
      appendChild: function (el) {{ if (el && el.id) domById[el.id] = el; return el; }},
      removeChild: function (el) {{ if (el && el.id && domById[el.id] === el) delete domById[el.id]; }},
      contains: function (el) {{ return !!(el && el.id && domById[el.id] === el); }}
    }},
    getElementById: function (id) {{ return domById[id] || null; }},
    createElement: function () {{ return makeBenchCanvas(""); }},
    addEventListener: function () {{}}
  }};

  var currentFov = 70;
  var currentGamma = 0.5;
  var liveState = {{
    frameSeq: 1, inWorld: true, paused: false, tick: 1, frame: 1,
    fov: 70, gamma: 0.5, renderDistance: 8, fps: 60,
    guiScale: 2, guiWidth: 427, guiHeight: 240, windowWidth: 854, windowHeight: 480,
    screen: null, screenName: "", screenTitle: "", username: "BenchPlayer", profile: "vanilla",
    player: {{
      name: "BenchPlayer", x: 123.5, y: 64.0, z: -42.25,
      vx: 0, vy: 0, vz: 0, yaw: 90.0, pitch: 0.0,
      health: 18.5, maxHealth: 20.0, absorption: 0.0,
      food: 20, saturation: 5.0, exhaustion: 0.0, armor: 0,
      xpLevel: 12, xpProgress: 0.5,
      onGround: true, sprinting: false, sneaking: false, crouching: false,
      inWater: false, underWater: false, fallFlying: false, inVehicle: false,
      gameMode: "survival",
      mainHand: "minecraft:air", mainHandCount: 0, mainHandDamage: 0, mainHandMaxDamage: 0,
      offHand: "minecraft:air", offHandCount: 0, offHandDamage: 0, offHandMaxDamage: 0
    }},
    world: {{
      dimension: "minecraft:overworld", gameTime: 1200, dayTime: 6000, clockTime: 6000,
      raining: false, thundering: false
    }}
  }};
  g.EaglerMods = {{
    _liveState: liveState,
    _livePlayer: liveState.player,
    _liveWorld: liveState.world,
    getState: function () {{ return liveState; }},
    getFov: function () {{ return currentFov; }},
    setFov: function (v) {{ currentFov = v; liveState.fov = v; }},
    getGamma: function () {{ return currentGamma; }},
    setGamma: function (v) {{ currentGamma = v; liveState.gamma = v; }},
    onTick: function () {{}},
    onFrame: function () {{}},
    onScreenChange: function () {{}},
    onWorldJoin: function () {{}},
    onWorldLeave: function () {{}},
    chat: function () {{}},
    actionBar: function () {{}},
    sendChat: function () {{}}
  }};

  function readFileUtf8(p) {{
    if (typeof std !== "undefined" && typeof std.loadFile === "function") return std.loadFile(p);
    if (typeof require === "function") return require("fs").readFileSync(p, "utf8");
    if (typeof Deno !== "undefined") return Deno.readTextFileSync(p);
    if (typeof read === "function") return read(p);
    throw new Error("No file reader available in JS host");
  }}

  (0, eval)(readFileUtf8({t_path_js}));
  (0, eval)(readFileUtf8({b_path_js}));

  var T = g.EaglerJvmTranslator;
  var B = g.EaglerJvmBridge;
  var binStr = g.atob({json.dumps(jar_b64)});
  var jarBytes = new Uint8Array(binStr.length);
  for (var i = 0; i < binStr.length; i++) jarBytes[i] = binStr.charCodeAt(i);

  var tLoad0 = nowMs();
  var report = T.loadJar("selfcheck_mod.jar", jarBytes);
  var loadMs = nowMs() - tLoad0;
  if (!report || !report.ok) {{
    throw new Error("Benchmark JAR load failed: " + JSON.stringify(report));
  }}

  var rt = T.getSharedRuntime();
  var modCls = "com/example/selfcheck/SelfCheckClientMod";
  var injCls = "com/example/selfcheck/mixin/MinecraftTickInjectMixin";
  fireWinEvent("keydown", {{ code: "KeyC", key: "c", keyCode: 67, repeat: false }});

  var passed = [];
  var failed = [];
  var metrics = {{ jarLoadMs: Number(loadMs.toFixed(2)), hasHookApi: typeof T.hasHook === "function" }};
  function fmt(n, d) {{ return Number(n).toFixed(d); }}
  function benchCheck(name, ok, detail) {{
    if (ok) {{
      passed.push(name);
      console.log("  [BENCH PASS] " + name + ": " + detail);
    }} else {{
      failed.push(name + ": " + detail);
      console.log("  [BENCH FAIL] " + name + ": " + detail);
    }}
  }}

  // 1. Hot arithmetic / loop throughput (compiled JVM for-loop + static method calls)
  var HOT_OUTER = {hot_outer};
  var HOT_INNER = {hot_inner};
  var EXPECTED_HOT = {expected_hot};
  var hotArg = [HOT_INNER];
  // Warmup
  for (var w1 = 0; w1 < 5; w1++) rt.invokeStatic(modCls, "benchHotLoop", "(I)I", hotArg);
  var hotRes = 0;
  var tHot0 = nowMs();
  for (var h = 0; h < HOT_OUTER; h++) {{
    hotRes = rt.invokeStatic(modCls, "benchHotLoop", "(I)I", hotArg);
  }}
  var hotMs = nowMs() - tHot0;
  var totalInnerCalls = HOT_OUTER * HOT_INNER;
  var hotCallsPerSec = hotMs > 0 ? Math.round(totalInnerCalls / (hotMs / 1000)) : totalInnerCalls;
  var hotUsPerCall = (hotMs * 1000) / totalInnerCalls;
  metrics.hotLoop = {{
    outerCalls: HOT_OUTER, innerIters: HOT_INNER, totalCalls: totalInnerCalls,
    ms: Number(hotMs.toFixed(2)), usPerCall: Number(hotUsPerCall.toFixed(3)), callsPerSec: hotCallsPerSec
  }};
  benchCheck("hot_arithmetic_loop",
    hotRes === EXPECTED_HOT,
    fmt(hotMs, 2) + " ms total for " + totalInnerCalls + " JVM calls (" + fmt(hotUsPerCall, 3) + " us/call, " + hotCallsPerSec + " calls/sec, checksum=" + hotRes + ")");

  // 2. 10,000 simulated Minecraft ticks (tickStart + tickEnd + @Mixin @Inject + ClientTickEvents + LocalPlayer + KeyMapping)
  var TICKS = 10000;
  var tickCtx = {{ tick: 0, hasPlayer: true, state: liveState, cancelled: false }};
  // Warmup
  for (var wt = 0; wt < 20; wt++) {{
    tickCtx.tick = wt;
    T.dispatchHook("tickStart", tickCtx);
    T.dispatchHook("tickEnd", tickCtx);
  }}
  var ticksBefore = rt.getStatic(modCls, "tickCount");
  var injBefore = rt.getStatic(injCls, "injectHits");
  var keysBefore = rt.getStatic(modCls, "keyPressedCount");
  var tTick0 = nowMs();
  for (var tk = 1; tk <= TICKS; tk++) {{
    liveState.tick = tk;
    liveState.frameSeq++;
    liveState.player.x = 123.5 + (tk & 15);
    tickCtx.tick = tk;
    T.dispatchHook("tickStart", tickCtx);
    T.dispatchHook("tickEnd", tickCtx);
  }}
  var tickMs = nowMs() - tTick0;
  var tickDelta = rt.getStatic(modCls, "tickCount") - ticksBefore;
  var injDelta = rt.getStatic(injCls, "injectHits") - injBefore;
  var keysDelta = rt.getStatic(modCls, "keyPressedCount") - keysBefore;
  var usPerTick = (tickMs * 1000) / TICKS;
  var tickBudgetPct = ((tickMs / TICKS) / 50.0) * 100.0;
  metrics.ticks10k = {{
    count: TICKS, ms: Number(tickMs.toFixed(2)), usPerTick: Number(usPerTick.toFixed(2)),
    budgetPct: Number(tickBudgetPct.toFixed(3)), tickDelta: tickDelta, injDelta: injDelta, keysDelta: keysDelta
  }};
  benchCheck("ticks_10k_throughput",
    tickDelta === TICKS && injDelta === TICKS && keysDelta === TICKS && tickMs < 500,
    fmt(tickMs, 2) + " ms / 10,000 ticks (" + fmt(usPerTick, 2) + " us/tick, " + fmt(tickBudgetPct, 3) + "% of 50ms budget; limit <500ms; hits=" + tickDelta + "/" + injDelta + "/" + keysDelta + ")");

  // 3. 1,000 simulated HUD frames (hudRender + HudRenderCallback + GuiGraphics.drawString + dirty-skip check)
  var HUD_FRAMES = 1000;
  var hudCtx = {{ rt: rt, tickDelta: 0.5, partialTick: 0.5, guiWidth: 427, guiHeight: 240, guiScale: 2, inWorld: true, screenOpen: false, paused: false }};
  // Initial render (must draw once)
  canvasStats.clearRects = 0; canvasStats.fillRects = 0; canvasStats.fillTexts = 0;
  B.renderHudOverlay(hudCtx);
  var initDraws = canvasStats.fillTexts;
  // Reset counters and run 1,000 identical steady frames (text unchanged -> canvas redraws should be skipped!)
  canvasStats.clearRects = 0; canvasStats.fillRects = 0; canvasStats.fillTexts = 0;
  var hudBefore = rt.getStatic(modCls, "hudCount");
  var tHud0 = nowMs();
  for (var hf = 0; hf < HUD_FRAMES; hf++) {{
    B.renderHudOverlay(hudCtx);
  }}
  var hudMs = nowMs() - tHud0;
  var hudDelta = rt.getStatic(modCls, "hudCount") - hudBefore;
  var steadyClearRects = canvasStats.clearRects;
  var steadyFillTexts = canvasStats.fillTexts;
  // Mutate tickCount once and render 1 dirty frame to verify canvas DOES redraw on change
  rt.putStatic(modCls, "tickCount", rt.getStatic(modCls, "tickCount") + 1);
  canvasStats.clearRects = 0; canvasStats.fillTexts = 0;
  B.renderHudOverlay(hudCtx);
  var dirtyFillTexts = canvasStats.fillTexts;
  var usPerHud = (hudMs * 1000) / HUD_FRAMES;
  var steadySkipped = steadyClearRects === 0 && steadyFillTexts === 0;
  metrics.hud1k = {{
    frames: HUD_FRAMES, ms: Number(hudMs.toFixed(2)), usPerFrame: Number(usPerHud.toFixed(2)),
    hudDelta: hudDelta, initDraws: initDraws, steadyClearRects: steadyClearRects,
    steadyFillTexts: steadyFillTexts, dirtyFillTexts: dirtyFillTexts, steadySkipped: steadySkipped
  }};
  benchCheck("hud_1k_frames_and_dirty_skip",
    initDraws > 0 && hudDelta === HUD_FRAMES && dirtyFillTexts > 0 && steadySkipped && hudMs < 250,
    fmt(hudMs, 2) + " ms / 1,000 frames (" + fmt(usPerHud, 2) + " us/frame; limit <250ms; steadyClearRects=" + steadyClearRects + ", steadyFillTexts=" + steadyFillTexts + ", dirtyFillTexts=" + dirtyFillTexts + ")");

  // 4. 10,000 @Mixin @ModifyReturnValue FOV calls (fovModifier)
  var FOV_CALLS = 10000;
  var fovCtx = {{ value: 70.0, returnValue: undefined, cancelled: false }};
  // Warmup
  for (var wf = 0; wf < 20; wf++) {{
    fovCtx.value = 70.0; fovCtx.returnValue = undefined;
    T.dispatchHook("fovModifier", fovCtx);
  }}
  var lastFov = 0;
  var tFov0 = nowMs();
  for (var fc = 0; fc < FOV_CALLS; fc++) {{
    fovCtx.value = 70.0;
    fovCtx.returnValue = undefined;
    fovCtx.cancelled = false;
    var fovOut = T.dispatchHook("fovModifier", fovCtx);
    lastFov = (typeof fovCtx.returnValue === "number") ? fovCtx.returnValue : (typeof fovOut === "number" ? fovOut : fovCtx.value);
  }}
  var fovMs = nowMs() - tFov0;
  var usPerFov = (fovMs * 1000) / FOV_CALLS;
  metrics.fov10k = {{
    calls: FOV_CALLS, ms: Number(fovMs.toFixed(2)), usPerCall: Number(usPerFov.toFixed(2)), lastFov: lastFov
  }};
  benchCheck("mixin_fov_10k_calls",
    Math.abs(lastFov - 35.0) < 0.01 && fovMs < 200,
    fmt(fovMs, 2) + " ms / 10,000 calls (" + fmt(usPerFov, 2) + " us/call; limit <200ms; fov=" + lastFov + ")");

  T.unloadMod("selfcheck_mod");

  var summary = {{ engine: {json.dumps(engine_kind)}, passed: passed.length, failed: failed.length, metrics: metrics, failures: failed }};
  if (failed.length === 0) {{
    console.log("LIVE_BENCH_PASS:" + JSON.stringify(summary));
  }} else {{
    console.log("LIVE_BENCH_FAIL:" + JSON.stringify(summary));
    if (typeof std !== "undefined" && std.exit) std.exit(1);
    if (typeof process !== "undefined" && process.exit) process.exit(1);
    throw new Error("Live benchmark failures: " + failed.join("; "));
  }}
}})();
"""

def run_live_js_benchmarks(jar_bytes: bytes) -> tuple:
    engine = find_native_js_engine()
    if engine is None:
        return None, "No native Linux JS engine found (skipped live JS benchmarks)"
    kind, bin_path = engine
    harness = build_live_js_bench_harness(WASM_GC_DIR / TRANSLATOR_FILE, WASM_GC_DIR / BRIDGE_FILE, jar_bytes, kind)
    with tempfile.NamedTemporaryFile("w", suffix=".js", encoding="utf-8", delete=False) as tf:
        tf.write(harness)
        harness_path = tf.name
    try:
        if kind == "qjs":
            cmd = [bin_path, "--std", harness_path]
        elif kind == "deno":
            cmd = [bin_path, "run", "--allow-read", harness_path]
        else:
            cmd = [bin_path, harness_path]
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=30)
        return (kind, bin_path, proc.returncode, proc.stdout), None
    finally:
        try:
            os.unlink(harness_path)
        except OSError:
            pass

def run_live_js_tests(jar_bytes: bytes, j25_jar_bytes: bytes = None) -> tuple:
    engine = find_native_js_engine()
    if engine is None:
        return None, "No native Linux JS engine found (skipped live JS execution; run on host Node/browser)"
    kind, bin_path = engine
    harness = build_live_js_harness(WASM_GC_DIR / TRANSLATOR_FILE, WASM_GC_DIR / BRIDGE_FILE, jar_bytes, kind, j25_jar_bytes=j25_jar_bytes)
    with tempfile.NamedTemporaryFile("w", suffix=".js", encoding="utf-8", delete=False) as tf:
        tf.write(harness)
        harness_path = tf.name
    try:
        if kind == "qjs":
            cmd = [bin_path, "--std", harness_path]
        elif kind == "deno":
            cmd = [bin_path, "run", "--allow-read", harness_path]
        else:
            cmd = [bin_path, harness_path]
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=15)
        return (kind, bin_path, proc.returncode, proc.stdout), None
    finally:
        try:
            os.unlink(harness_path)
        except OSError:
            pass

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--wiring-only", action="store_true",
                        help="Only verify HTML/packager/staging wiring and synthetic JAR builder")
    parser.add_argument("--check-sources", action="store_true",
                        help="Include Java and CSS source checks in --wiring-only")
    parser.add_argument("--skip-wiring-check", action="store_true",
                        help="Skip index.html/stage_site.py/make_offline.py wiring assertions")
    parser.add_argument("--skip-sync-check", action="store_true",
                        help="Skip javascript-wasm-gc/ sync check")
    parser.add_argument("--emit-jar", type=Path,
                        help="Optional path to write the synthetic Java 21 Fabric .jar fixture")
    parser.add_argument("--emit-js-harness", type=Path,
                        help="Optional path to write the standalone JS verification harness")
    args = parser.parse_args()

    if not args.skip_wiring_check:
        print("=== 1. HTML / Packager / Staging Wiring Checks ===")
        for line in check_wiring_and_packaging():
            print("  [PASS]", line)
    else:
        print("=== 1. HTML / Packager / Staging Wiring Checks (SKIPPED via --skip-wiring-check) ===")

    print("=== 2. Synthetic Java 21 Binary Fabric .jar Fixture (DEFLATE) ===")
    jar_bytes, parsed_classes = build_synthetic_fabric_jar()
    for info in parsed_classes:
        print(
            f"  [PASS] {info['class']}.class (Java 21 major={info['major']}, "
            f"cp={info['cp_count']}, fields={info['fields']}, methods={len(info['methods'])}, "
            f"attrs={info['class_attrs']}, {info['bytes']} B)"
        )
    print(f"  [PASS] Synthetic Fabric JAR assembled in memory: {len(jar_bytes)} bytes, sha256={hashlib.sha256(jar_bytes).hexdigest()[:12]}")
    j25_jar_bytes, j25_parsed = build_java25_regression_jar()
    print(f"  [PASS] Synthetic Java 25 (major 69) Multi-Release regression JAR: {len(j25_parsed)} verified classes, {len(j25_jar_bytes)} bytes")
    if args.emit_jar:
        args.emit_jar.write_bytes(jar_bytes)
        print(f"  [INFO] Wrote fixture JAR to {args.emit_jar}")

    if args.wiring_only and args.check_sources:
        for line in check_css_and_java_mod_sources():
            print("  [PASS]", line)
    if args.wiring_only:
        print("JVM_TRANSLATOR_WIRING_PASS")
        return 0

    print("=== 3. Translator, Bridge, CSS, Java Sources & make_offline.py 4-Format Dry Run ===")
    check_singleplayer_startup()
    for line in check_css_and_java_mod_sources():
        print("  [PASS]", line)
    for line in check_js_files_and_offline_dry_run(skip_sync_check=args.skip_sync_check):
        print("  [PASS]", line)

    if args.emit_js_harness:
        harness = build_live_js_harness(WASM_GC_DIR / TRANSLATOR_FILE, WASM_GC_DIR / BRIDGE_FILE, jar_bytes, "host", j25_jar_bytes=j25_jar_bytes)
        args.emit_js_harness.write_text(harness, encoding="utf-8")
        print(f"  [INFO] Wrote standalone JS harness to {args.emit_js_harness}")

    print("=== 4. Live Native Linux JS Runtime Execution ===")
    result, skip_reason = run_live_js_tests(jar_bytes, j25_jar_bytes=j25_jar_bytes)
    if skip_reason:
        print("  [SKIP]", skip_reason)
    else:
        kind, bin_path, rc, out = result
        print(f"  [INFO] Engine: {kind} ({bin_path}), exit={rc}")
        for ln in out.splitlines():
            print("   ", ln)
        assert rc == 0, f"Live JS execution failed with exit code {rc}"
        assert "LIVE_SELFCHECK_PASS:" in out, "Live JS execution did not emit LIVE_SELFCHECK_PASS marker"
        print("  [PASS] Live end-to-end JVM -> JS execution succeeded")

    print("=== 5. Live QuickJS Performance Benchmark ===")
    bench_result, bench_skip = run_live_js_benchmarks(jar_bytes)
    if bench_skip:
        print("  [SKIP]", bench_skip)
    else:
        b_kind, b_path, b_rc, b_out = bench_result
        print(f"  [INFO] Engine: {b_kind} ({b_path}), exit={b_rc}")
        for ln in b_out.splitlines():
            print("   ", ln)
        assert b_rc == 0, f"Live JS performance benchmark failed with exit code {b_rc}"
        assert "LIVE_BENCH_PASS:" in b_out, "Live JS benchmark did not emit LIVE_BENCH_PASS marker"
        print("  [PASS] Live QuickJS performance benchmarks succeeded")

    print("JVM_TRANSLATOR_SELFCHECK_PASS")
    return 0

if __name__ == "__main__":
    sys.exit(main())
