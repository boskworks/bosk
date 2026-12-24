"""Tests for the reviewer marker on summaries and comments (review/post-review.py)."""
from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "review" / "post-review.py"
SPEC = importlib.util.spec_from_file_location("post_review", SCRIPT)
post_review = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(post_review)


COMMIT = "3c6d80f749ead590e6c6c99a023c5e7fcad0d0ee"


def review(summary: str = "No blocking findings", comments: list[dict] | None = None) -> dict:
    return {
        "summary": summary,
        "verdict": "COMMENT",
        "commit_id": COMMIT,
        "comments": comments or [],
    }


class MarkTest(unittest.TestCase):
    def test_summary_is_marked(self):
        payload = post_review.review_payload(review(), marker="[review]")
        self.assertEqual(payload["body"], "[review] No blocking findings")

    def test_summary_is_not_marked_when_disabled(self):
        payload = post_review.review_payload(review(), marker=None)
        self.assertEqual(payload["body"], "No blocking findings")

    def test_summary_is_not_double_marked(self):
        payload = post_review.review_payload(review("[review] No blocking findings"), marker="[review]")
        self.assertEqual(payload["body"], "[review] No blocking findings")

    def test_comments_are_marked(self):
        payload = post_review.review_payload(
            review(comments=[{"path": "A.java", "line": 1, "body": "Please double-check this."}]),
            marker="[review]",
        )
        self.assertEqual(payload["comments"][0]["body"], "[review] Please double-check this.")

    def test_comments_are_not_marked_when_disabled(self):
        payload = post_review.review_payload(
            review(comments=[{"path": "A.java", "line": 1, "body": "Please double-check this."}]),
            marker=None,
        )
        self.assertEqual(payload["comments"][0]["body"], "Please double-check this.")

    def test_custom_marker_is_used(self):
        payload = post_review.review_payload(
            review(comments=[{"path": "A.java", "line": 1, "body": "Note."}]),
            marker="[test review]",
        )
        self.assertEqual(payload["body"], "[test review] No blocking findings")
        self.assertEqual(payload["comments"][0]["body"], "[test review] Note.")

    def test_review_payload_targets_commit(self):
        payload = post_review.review_payload(review(), marker="[review]")
        self.assertEqual(payload["commit_id"], COMMIT)

    def test_comment_payload_supports_a_line_range(self):
        payload = post_review.comment_payload(
            {"path": "A.java", "start_line": 10, "line": 12, "body": "Note."}, None)
        self.assertEqual(payload["start_line"], 10)
        self.assertEqual(payload["start_side"], "RIGHT")
        self.assertEqual(payload["line"], 12)
        self.assertEqual(payload["side"], "RIGHT")

    def test_comment_payload_omits_range_when_absent(self):
        payload = post_review.comment_payload({"path": "A.java", "line": 12, "body": "Note."}, None)
        self.assertNotIn("start_line", payload)
        self.assertNotIn("start_side", payload)


if __name__ == "__main__":
    unittest.main()
