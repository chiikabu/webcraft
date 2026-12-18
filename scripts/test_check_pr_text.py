"""Unit tests for scripts/check_pr_text.py."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

if __package__:
    from . import check_pr_text
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import check_pr_text


class CheckPrTextTest(unittest.TestCase):
    def test_clean_markdown_passes(self) -> None:
        body = "## Summary\r\n- Updated `beforeunload` and `f26-3/` overlays.\r\n\t- Verified `file://`.\n"
        self.assertEqual(check_pr_text.find_text_issues(body, "PR body"), [])

    def test_rejects_powershell_backtick_control_chars(self) -> None:
        # Simulates PowerShell expanding `b, `f, `v, `r, and `a (^G).
        for sample, token in [
            ("guard (\x08eforeunload)", "0x08"),
            ("overlay \x0c26-3/", "0x0C"),
            ("mod \x0bulkanmod", "0x0B"),
            ("under \resourcepacks/", "bare CR"),
            ("contracted ^G * b + c", "^G"),
            ("broken \uFFFD encoding", "U+FFFD"),
        ]:
            issues = check_pr_text.find_text_issues(sample, "PR body")
            self.assertTrue(issues, f"expected issue for {sample!r}")
            self.assertTrue(any(token in msg for msg in issues), f"expected {token} in {issues}")

    def test_allows_caret_g_inside_code_spans_and_fences(self) -> None:
        body = "Guard against literal `^G` artifacts:\n```\n^G\n```\n"
        self.assertEqual(check_pr_text.find_text_issues(body, "PR body"), [])

    def test_event_json_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ev = Path(tmp) / "event.json"
            ev.write_text(
                json.dumps({"pull_request": {"title": "Clean title", "body": "Bad \x08ody"}}),
                encoding="utf-8",
            )
            issues = check_pr_text.check_event_file(ev)
            self.assertEqual(len(issues), 1)
            self.assertIn("0x08", issues[0])


if __name__ == "__main__":
    unittest.main()
