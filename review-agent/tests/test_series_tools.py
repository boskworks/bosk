"""Tests for the history toolbox: series_dump and verify_series.

Each test builds a throwaway git repository, so they are hermetic and need no
network. The convention checks mirror the Commits section of CLAUDE.md.
"""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "history"))
import series_dump  # noqa: E402
import verify_series  # noqa: E402


def git(*args: str, cwd: Path) -> str:
    return subprocess.run(["git", *args], cwd=cwd, check=True,
                          capture_output=True, text=True).stdout.strip()


class RepoTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name) / "repo"
        self.repo.mkdir()
        git("init", "--quiet", cwd=self.repo)
        git("config", "user.email", "test@example.com", cwd=self.repo)
        git("config", "user.name", "Test", cwd=self.repo)
        (self.repo / "base.txt").write_text("base\n")
        git("add", "base.txt", cwd=self.repo)
        git("commit", "--quiet", "-m", "Base", cwd=self.repo)
        self.base = git("rev-parse", "HEAD", cwd=self.repo)

    def tearDown(self):
        self.tmp.cleanup()

    def commit(self, files: dict[str, str], *message: str, allow_empty: bool = False) -> str:
        for name, content in files.items():
            (self.repo / name).write_text(content)
            git("add", name, cwd=self.repo)
        args = ["commit", "--quiet"]
        if allow_empty:
            args.append("--allow-empty")
        for part in message:
            args += ["-m", part]
        git(*args, cwd=self.repo)
        return git("rev-parse", "HEAD", cwd=self.repo)


class SeriesDumpTest(RepoTestCase):
    def test_dumps_commits_oldest_first_with_files_stats_and_patch(self):
        first = self.commit({"a.txt": "one\ntwo\n"}, "Add a.txt", "Body text.")
        second = self.commit({"b.txt": "three\n"}, "Add b.txt")
        doc = series_dump.dump_series(self.repo, self.base, "HEAD")
        self.assertEqual(doc["commit_count"], 2)
        self.assertEqual([c["sha"] for c in doc["commits"]], [first, second])
        c1 = doc["commits"][0]
        self.assertEqual(c1["subject"], "Add a.txt")
        self.assertEqual(c1["body"], "Body text.")
        self.assertEqual(c1["files"], [{
            "path": "a.txt", "status": "A", "additions": 2, "deletions": 0, "binary": False,
        }])
        self.assertIn("+one", c1["patch"])
        self.assertIn("+++ b/a.txt", c1["patch"])

    def test_render_text_has_headings_messages_and_patches(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt")
        text = series_dump.render_text(series_dump.dump_series(self.repo, self.base, "HEAD"))
        self.assertIn("# Commit series", text)
        self.assertIn("## 1.", text)
        self.assertIn("Add a.txt", text)
        self.assertIn("Files changed:", text)
        self.assertIn("+x", text)

    def test_resolves_branch_names_to_shas(self):
        head = self.commit({"a.txt": "x\n"}, "Add a.txt")
        doc = series_dump.dump_series(self.repo, self.base, "HEAD")
        self.assertEqual(doc["base"], self.base)
        self.assertEqual(doc["head"], head)


class VerifySeriesTest(RepoTestCase):
    def test_clean_series_passes_every_check(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt.", "A body line.")
        self.commit({"b.txt": "y\n"}, "Add b.txt")
        result = verify_series.verify_series(
            self.repo, self.base, "HEAD", expect_tree="HEAD", check="test -f a.txt && test -f base.txt")
        self.assertTrue(result["ok"], result["problems"])
        self.assertEqual(result["commit_count"], 2)
        self.assertEqual([c["check"]["status"] for c in result["commits"]], ["passed", "passed"])
        self.assertEqual(result["head_tree"], result["expect_tree"])

    def test_empty_series_is_a_problem(self):
        result = verify_series.verify_series(self.repo, self.base, self.base)
        self.assertFalse(result["ok"])
        self.assertIn("empty_series", [p["code"] for p in result["problems"]])

    def test_message_conventions_are_enforced(self):
        self.commit({"a.txt": "x\n"}, "Single line with a period.")
        self.commit({"b.txt": "y\n"}, "Multi-line without a period", "Body.")
        result = verify_series.verify_series(self.repo, self.base, "HEAD")
        codes = [p["code"] for p in result["problems"]]
        self.assertEqual(codes, ["summary_period", "summary_period"])

    def test_empty_commit_is_a_problem(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt")
        empty = self.commit({}, "Empty commit", allow_empty=True)
        result = verify_series.verify_series(self.repo, self.base, "HEAD")
        self.assertIn("empty_commit", [p["code"] for p in result["problems"]])
        bad = [p for p in result["problems"] if p["code"] == "empty_commit"]
        self.assertEqual(bad[0]["sha"], empty)

    def test_tree_mismatch_is_a_problem(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt")
        result = verify_series.verify_series(self.repo, self.base, "HEAD", expect_tree=self.base)
        self.assertFalse(result["ok"])
        self.assertIn("tree_mismatch", [p["code"] for p in result["problems"]])
        self.assertIn("a.txt", result["tree_diff_stat"])

    def test_failing_check_marks_the_commit_and_leaves_working_tree_alone(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt")
        self.commit({"ok.txt": "y\n"}, "Add ok.txt")
        head_before = git("rev-parse", "HEAD", cwd=self.repo)
        result = verify_series.verify_series(
            self.repo, self.base, "HEAD",
            check="test -f ok.txt || { echo missing-ok; exit 1; }")
        self.assertFalse(result["ok"])
        checks = [c["check"]["status"] for c in result["commits"]]
        self.assertEqual(checks, ["failed", "passed"])
        failed = [c for c in result["commits"] if c["check"]["status"] == "failed"][0]
        self.assertIn("missing-ok", failed["check"]["output_tail"])
        self.assertEqual(git("rev-parse", "HEAD", cwd=self.repo), head_before)
        worktrees = git("worktree", "list", "--porcelain", cwd=self.repo)
        self.assertEqual(worktrees.count("worktree "), 1)

    def test_report_renders_ok_and_failure(self):
        self.commit({"a.txt": "x\n"}, "Add a.txt")
        ok = verify_series.verify_series(self.repo, self.base, "HEAD")
        self.assertIn("OK: all checks passed", verify_series.render_report(ok))
        bad = verify_series.verify_series(self.repo, self.base, "HEAD", expect_tree=self.base)
        report = verify_series.render_report(bad)
        self.assertIn("tree_mismatch", report)
        self.assertIn("FAILED", report)


if __name__ == "__main__":
    unittest.main()
