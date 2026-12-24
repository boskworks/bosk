"""Structural checks for frozen design-feedback review cases."""
from __future__ import annotations

import json
import unittest
from pathlib import Path

CASES_DIR = Path(__file__).resolve().parent.parent / "evals" / "cases" / "review"


class ReviewCasesTest(unittest.TestCase):
    def test_every_case_has_a_frozen_snapshot_before_its_gold_cutoff(self):
        cases = sorted(CASES_DIR.glob("*.json"))
        self.assertTrue(cases)
        for path in cases:
            case = json.loads(path.read_text())
            snapshot_path = path.parent / case["snapshot"]
            self.assertTrue(snapshot_path.exists(), snapshot_path)
            snapshot = json.loads(snapshot_path.read_text())
            self.assertEqual(snapshot["review_head"], case["anchor"])
            self.assertEqual(snapshot["number"], case["pr"])
            self.assertTrue(case["gold"], path.name)
            for comment in snapshot.get("comments", []):
                self.assertLess(comment.get("created_at", ""), case["cutoff"])


if __name__ == "__main__":
    unittest.main()
