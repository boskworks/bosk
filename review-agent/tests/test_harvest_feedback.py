"""Tests for the feedback harvester's pure helpers (evals/harvest_feedback.py)."""
from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "evals" / "harvest_feedback.py"
SPEC = importlib.util.spec_from_file_location("harvest_feedback", SCRIPT)
harvest = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(harvest)


class ParseJsonStreamTest(unittest.TestCase):
    def test_flat_array(self):
        self.assertEqual(harvest.parse_json_stream('[{"id": 1}, {"id": 2}]'),
                         [{"id": 1}, {"id": 2}])

    def test_concatenated_page_arrays(self):
        text = '[{"id": 1}]\n[{"id": 2}, {"id": 3}]\n'
        self.assertEqual(harvest.parse_json_stream(text),
                         [{"id": 1}, {"id": 2}, {"id": 3}])

    def test_empty(self):
        self.assertEqual(harvest.parse_json_stream("  \n"), [])


class LabelAndSummaryTest(unittest.TestCase):
    def test_reaction_labels(self):
        self.assertEqual(harvest.label_for({"comment_id": 1, "maintainer_reactions": ["+1"]}, {}),
                         ("accepted", ""))
        self.assertEqual(harvest.label_for({"comment_id": 2, "maintainer_reactions": ["-1"]}, {}),
                         ("rejected", ""))
        self.assertEqual(harvest.label_for({"comment_id": 3, "maintainer_reactions": []}, {}),
                         ("unlabeled", ""))

    def test_override_wins_over_reactions(self):
        overrides = {"1": {"label": "accepted_with_correction", "note": "fix this bit"}}
        comment = {"comment_id": 1, "maintainer_reactions": ["-1"]}
        self.assertEqual(harvest.label_for(comment, overrides),
                         ("accepted_with_correction", "fix this bit"))

    def test_accuracy_markers_are_explicit_and_last_wins(self):
        self.assertEqual(harvest.accuracy_from_replies([]), "unchecked")
        self.assertEqual(harvest.accuracy_from_replies([{"body": "verified"}]), "verified")
        self.assertEqual(harvest.accuracy_from_replies([{"body": " False premise. "}]), "wrong")
        self.assertEqual(harvest.accuracy_from_replies([{"body": "unclear"}]), "unclear")
        self.assertEqual(harvest.accuracy_from_replies([{"body": "I verified this in the code"}]), "unchecked")
        self.assertEqual(harvest.accuracy_from_replies(
            [{"body": "verified"}, {"body": "wrong"}]), "wrong")

    def test_reaction_semantics_depends_on_reaction_timestamp(self):
        cutoff = "2026-12-23T22:11:13Z"
        old = {"maintainer_reaction_events": [
            {"content": "+1", "created_at": "2026-12-23T16:00:00Z"}]}
        new = {"maintainer_reaction_events": [
            {"content": "+1", "created_at": "2026-12-24T01:00:00Z"}]}
        none = {"maintainer_reaction_events": []}
        self.assertEqual(harvest.reaction_semantics_for(old, cutoff), "verified")
        self.assertEqual(harvest.reaction_semantics_for(new, cutoff), "conditional")
        self.assertEqual(harvest.reaction_semantics_for(none, cutoff), "none")

    def test_strip_marker(self):
        self.assertEqual(harvest.strip_marker("[test review] A finding.", "[test review]"),
                         "A finding.")
        self.assertEqual(harvest.strip_marker("A finding.", "[test review]"), "A finding.")

    def test_summarize_counts_and_unlabeled(self):
        doc = {"rounds": [{"comments": [
            {"comment_id": 1, "label": "accepted", "path": "A", "line": 1, "pr": 1},
            {"comment_id": 2, "label": "unlabeled", "path": "B", "line": 2, "pr": 1},
        ]}]}
        summary = harvest.summarize(doc)
        self.assertEqual(summary["total"], 2)
        self.assertEqual(summary["counts"], {"accepted": 1, "unlabeled": 1})
        self.assertEqual(len(summary["unlabeled"]), 1)


if __name__ == "__main__":
    unittest.main()
