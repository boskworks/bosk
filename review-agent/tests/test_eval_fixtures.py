"""Tests for the deterministic history-eval fixture builder and its cases."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

EVALS_DIR = Path(__file__).resolve().parent.parent / "evals"
sys.path.insert(0, str(EVALS_DIR))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "history"))
import fixtures  # noqa: E402
import verify_series  # noqa: E402


class EvalFixturesTest(unittest.TestCase):
    def test_fixture_shas_are_deterministic_and_mechanically_valid(self):
        for name, commits in fixtures.FIXTURES.items():
            with self.subTest(fixture=name), tempfile.TemporaryDirectory() as d:
                first = Path(d) / "one"
                second = Path(d) / "two"
                shas1 = fixtures.build_fixture(name, first)
                shas2 = fixtures.build_fixture(name, second)
                self.assertEqual(shas1, shas2)
                self.assertEqual(len(shas1), len(commits))
                result = verify_series.verify_series(first, shas1[0], shas1[-1],
                                                     expect_tree=shas1[-1])
                self.assertTrue(result["ok"], result["problems"])

    def test_every_case_points_at_an_existing_fixture_and_commit(self):
        case_paths = list((EVALS_DIR / "cases" / "hygiene").glob("*.json"))
        self.assertTrue(case_paths)
        for path in case_paths:
            case = json.loads(path.read_text())
            if "fixture" in case:
                commits = fixtures.FIXTURES[case["fixture"]]
                for index in (case["base_index"], case["head_index"]):
                    self.assertGreaterEqual(index, 0)
                    self.assertLess(index, len(commits))
                for expected in case["expected"]:
                    for index in expected["commit_indices"]:
                        self.assertLess(index, len(commits))
            else:
                self.assertRegex(case["git_base"], r"^[0-9a-f]{40}$")
                self.assertRegex(case["git_head"], r"^[0-9a-f]{40}$")
                self.assertGreaterEqual(min(expected["commit_indices"][0]
                                            for expected in case["expected"]), 1)


if __name__ == "__main__":
    unittest.main()
