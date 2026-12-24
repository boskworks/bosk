"""Tests for the PR-head guard in review/post-review.py."""
from __future__ import annotations

import contextlib
import importlib.util
import io
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "review" / "post-review.py"
SPEC = importlib.util.spec_from_file_location("post_review", SCRIPT)
post_review = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(post_review)

RESOLVED = "3c6d80f749ead590e6c6c99a023c5e7fcad0d0ee"
CURRENT = "8f4fa11cf234f26ab6489b119c25aa36ee0842e1"


def review(commit_id: str = RESOLVED) -> dict:
    return {"summary": "A finding.", "verdict": "COMMENT", "commit_id": commit_id, "comments": []}


class HeadGuardTest(unittest.TestCase):
    def lookup(self, actual: str):
        def fn(*_args):
            return actual + "\n"
        return fn

    def test_matching_head_passes(self):
        actual = post_review.check_head("o/r", 1, review(CURRENT), head_lookup=self.lookup(CURRENT))
        self.assertEqual(actual, CURRENT)

    def test_mismatch_refuses_and_reports_actual_head(self):
        with self.assertRaises(post_review.HeadMismatch) as ctx:
            post_review.check_head("o/r", 1, review(), head_lookup=self.lookup(CURRENT))
        message = str(ctx.exception)
        self.assertIn(CURRENT, message)
        self.assertIn(RESOLVED, message)
        self.assertIn("--expect-head " + CURRENT, message)

    def test_explicit_expected_head_allows_posting_an_older_commit(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            actual = post_review.check_head("o/r", 1, review(), expect_head=CURRENT,
                                            head_lookup=self.lookup(CURRENT))
        self.assertEqual(actual, CURRENT)
        self.assertIn("warning", err.getvalue())

    def test_explicit_expected_head_that_does_not_match_still_fails(self):
        with self.assertRaises(post_review.HeadMismatch):
            post_review.check_head("o/r", 1, review(), expect_head=RESOLVED,
                                   head_lookup=self.lookup(CURRENT))


if __name__ == "__main__":
    unittest.main()
