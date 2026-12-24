"""Schema and payload tests for review JSON validation (review/post-review.py)."""
from __future__ import annotations

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "review" / "post-review.py"
SPEC = importlib.util.spec_from_file_location("post_review", SCRIPT)
post_review = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(post_review)

COMMIT = "3c6d80f749ead590e6c6c99a023c5e7fcad0d0ee"


class LoadReviewTest(unittest.TestCase):
    def load(self, doc: dict) -> dict:
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "review.json"
            path.write_text(json.dumps(doc))
            return post_review.load_review(path)

    def valid(self, **overrides) -> dict:
        doc = {"summary": "A finding.", "verdict": "COMMENT", "commit_id": COMMIT,
               "comments": [{"path": "A.java", "line": 4, "body": "Check this."}]}
        doc.update(overrides)
        return doc

    def test_valid_review_keeps_commit_id_and_range(self):
        doc = self.valid(comments=[
            {"path": "A.java", "start_line": 2, "line": 4, "body": "Check this."}
        ])
        loaded = self.load(doc)
        self.assertEqual(loaded["commit_id"], COMMIT)
        self.assertEqual(loaded["comments"][0]["start_line"], 2)

    def test_missing_or_invalid_commit_id_is_rejected(self):
        for bad in (None, "", "abc123", "Z" * 40):
            doc = self.valid()
            if bad is None:
                del doc["commit_id"]
            else:
                doc["commit_id"] = bad
            with self.subTest(commit_id=bad), self.assertRaises(ValueError):
                self.load(doc)

    def test_start_line_must_be_an_integer_not_after_line(self):
        bad_comments = [
            {"path": "A.java", "start_line": 5, "line": 4, "body": "x"},
            {"path": "A.java", "start_line": "2", "line": 4, "body": "x"},
            {"path": "A.java", "start_line": 0, "line": 4, "body": "x"},
        ]
        for comment in bad_comments:
            with self.subTest(comment=comment), self.assertRaises(ValueError):
                self.load(self.valid(comments=[comment]))

    def test_file_level_comment_cannot_have_start_line(self):
        doc = self.valid(comments=[
            {"path": "A.java", "subject_type": "file", "start_line": 1, "body": "x"}
        ])
        with self.assertRaises(ValueError):
            self.load(doc)


if __name__ == "__main__":
    unittest.main()
