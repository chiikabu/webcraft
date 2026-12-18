#!/usr/bin/env python3
"""Validate pull request title and body for garbled control characters.

Catches PowerShell double-quoted here-string backtick corruption (e.g. `` `b ``,
`` `f ``, `` `r ``, `` `v ``, `` `a `` -> BEL/``^G``) and broken encoding artifacts.
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import sys

_FENCED_CODE_RE = re.compile(r"(```[\s\S]*?```|~~~[\s\S]*?~~~)")
_INLINE_CODE_RE = re.compile(r"`[^`\n]+`")


def _strip_code_spans(text: str) -> str:
    without_fences = _FENCED_CODE_RE.sub("", text)
    return _INLINE_CODE_RE.sub("", without_fences)


def find_text_issues(text: str, label: str = "body") -> list[str]:
    """Return human-readable problems found in PR metadata text."""
    issues: list[str] = []
    if not text:
        return issues

    seen_ctrl: dict[str, int] = {}
    bare_cr = 0
    replacement = 0
    for idx, ch in enumerate(text):
        code = ord(ch)
        if ch == "\r":
            if idx + 1 >= len(text) or text[idx + 1] != "\n":
                bare_cr += 1
        elif ch == "\uFFFD":
            replacement += 1
        elif (code < 32 and ch not in ("\n", "\t")) or code == 127 or (0x80 <= code <= 0x9F):
            key = f"0x{code:02X}"
            seen_ctrl[key] = seen_ctrl.get(key, 0) + 1

    if seen_ctrl:
        summary = ", ".join(f"{k} (x{v})" for k, v in sorted(seen_ctrl.items()))
        issues.append(f"{label} contains raw control characters: {summary}")
    if bare_cr:
        issues.append(f"{label} contains {bare_cr} bare CR (\\r) character(s) not paired with LF")
    if replacement:
        issues.append(f"{label} contains {replacement} Unicode replacement character(s) (U+FFFD)")

    prose = _strip_code_spans(text)
    if "^G" in prose:
        issues.append(f"{label} contains literal '^G' (likely PowerShell backtick-a BEL corruption)")

    return issues


def check_event_file(event_path: Path) -> list[str]:
    data = json.loads(event_path.read_text(encoding="utf-8"))
    pr = data.get("pull_request")
    if not isinstance(pr, dict):
        return []
    issues: list[str] = []
    issues.extend(find_text_issues(str(pr.get("title") or ""), "PR title"))
    issues.extend(find_text_issues(str(pr.get("body") or ""), "PR body"))
    return issues


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check PR title/body for control characters.")
    parser.add_argument("--event", help="Path to GitHub Actions event JSON (defaults to $GITHUB_EVENT_PATH)")
    parser.add_argument("--title", default=None, help="Explicit PR title to validate")
    parser.add_argument("--body-file", default=None, help="Path to PR body markdown file to validate")
    args = parser.parse_args(argv)

    issues: list[str] = []
    if args.title is not None or args.body_file is not None:
        if args.title is not None:
            issues.extend(find_text_issues(args.title, "PR title"))
        if args.body_file is not None:
            body = Path(args.body_file).read_text(encoding="utf-8")
            issues.extend(find_text_issues(body, "PR body"))
    else:
        event_env = args.event or os.environ.get("GITHUB_EVENT_PATH", "")
        if not event_env:
            print("check_pr_text: no --event, --body-file, or GITHUB_EVENT_PATH provided", file=sys.stderr)
            return 2
        issues.extend(check_event_file(Path(event_env)))

    if issues:
        for item in issues:
            print(f"ERROR: {item}", file=sys.stderr)
        print(
            "Hint: On Windows PowerShell, use a single-quoted here-string (@' ... '@) piped to "
            "'gh pr create --body-file -' or 'gh pr edit <n> --body-file -' so backticks are not expanded.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
