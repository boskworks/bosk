#!/usr/bin/env python3
"""Verify the mechanical invariants of a commit series.

These are the checks a script can make exactly, so the shaping loop and the
commit-hygiene reviewer never have to guess about them:

- base is an ancestor of head, and the series is non-empty;
- no merge commits inside the series;
- every commit has a message following the repo's summary rules
  (multi-line summaries end with a period; single-line summaries do not);
- no empty commits;
- with --expect-tree, head's tree is identical to the expected tree (history
  was rearranged without changing the code);
- with --check, the given command succeeds at every commit, each run in a
  throwaway detached worktree so the user's working tree is untouched.

The JSON report (--json) is the machine-readable trace; the text output is for
a human or an agent. Exit status is 0 only when every check passed.
"""
from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

try:
    from series_dump import GitError, commit_header, git, list_commits, resolve
except ImportError:  # loaded via importlib with this directory not on sys.path
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from series_dump import GitError, commit_header, git, list_commits, resolve


def message_problem(message: str) -> tuple[str, str] | None:
    """Check the repo's summary-line convention (see CLAUDE.md, Commits)."""
    lines = message.splitlines()
    subject = lines[0] if lines else ""
    has_body = any(line.strip() for line in lines[1:])
    if not subject.strip():
        return "missing_subject", "commit message has no summary line"
    if has_body and not subject.endswith("."):
        return "summary_period", "multi-line commit summary must end with a period"
    if not has_body and subject.endswith("."):
        return "summary_period", "single-line commit summary must not end with a period"
    return None


def commit_problems(repo: Path, sha: str) -> tuple[list[dict], str, str]:
    """Problems with one commit, plus its subject and parents (one line each)."""
    problems: list[dict] = []
    parents, subject, message = commit_header(repo, sha)
    if len(parents) > 1:
        problems.append({"code": "merge_commit", "detail": "series contains a merge commit"})
    mp = message_problem(message)
    if mp:
        problems.append({"code": mp[0], "detail": mp[1]})
    if parents:
        parent = parents[0]
        if subprocess.run(["git", "diff", "--quiet", parent, sha], cwd=repo).returncode == 0:
            problems.append({"code": "empty_commit", "detail": "commit changes nothing"})
    return problems, subject, parents


class CheckWorktree:
    """A throwaway detached worktree reused across commits so build caches survive."""

    def __init__(self, repo: Path):
        self.repo = repo
        self.path: Path | None = None

    def __enter__(self) -> "CheckWorktree":
        # mkdtemp gives a unique path; git worktree add then needs it not to exist.
        self.path = Path(tempfile.mkdtemp(prefix="verify-series-"))
        shutil.rmtree(self.path)
        return self

    def checkout(self, sha: str) -> None:
        assert self.path is not None
        if not (self.path / ".git").exists():
            git(self.repo, "worktree", "add", "--quiet", "--detach", str(self.path), sha)
        else:
            git(self.path, "checkout", "--quiet", "--force", "--detach", sha)

    def __exit__(self, *exc) -> None:
        if self.path is None:
            return
        try:
            git(self.repo, "worktree", "remove", "--force", str(self.path))
        except GitError:
            shutil.rmtree(self.path, ignore_errors=True)
            try:
                git(self.repo, "worktree", "prune")
            except GitError:
                pass


def run_check(worktree: Path, command: str, timeout: float | None) -> dict:
    started = time.monotonic()
    try:
        result = subprocess.run(
            ["/bin/sh", "-c", command], cwd=worktree,
            capture_output=True, text=True, timeout=timeout,
        )
        duration = round(time.monotonic() - started, 2)
        output = (result.stdout + result.stderr)
        return {
            "status": "passed" if result.returncode == 0 else "failed",
            "exit_code": result.returncode,
            "duration_seconds": duration,
            "output_tail": output[-4000:] if result.returncode != 0 else "",
        }
    except subprocess.TimeoutExpired as e:
        duration = round(time.monotonic() - started, 2)
        output = f"{e.stdout or ''}{e.stderr or ''}"
        return {
            "status": "failed",
            "exit_code": None,
            "duration_seconds": duration,
            "output_tail": f"timed out after {timeout}s\n{output[-3500:]}",
        }


def verify_series(
    repo: Path,
    base: str,
    head: str = "HEAD",
    *,
    expect_tree: str | None = None,
    check: str | None = None,
    timeout: float | None = None,
) -> dict:
    base_sha = resolve(repo, base)
    head_sha = resolve(repo, head)
    problems: list[dict] = []

    if subprocess.run(["git", "merge-base", "--is-ancestor", base_sha, head_sha],
                      cwd=repo).returncode != 0:
        problems.append({"scope": "series", "code": "base_not_ancestor",
                         "detail": f"{base} is not an ancestor of {head}"})

    shas = list_commits(repo, base_sha, head_sha)
    if not shas:
        problems.append({"scope": "series", "code": "empty_series",
                         "detail": "base..head contains no commits"})

    commits: list[dict] = []
    check_states = {sha: {"status": "skipped"} for sha in shas}
    if check is not None and shas:
        with CheckWorktree(repo) as wt:
            for sha in shas:
                wt.checkout(sha)
                assert wt.path is not None
                state = run_check(wt.path, check, timeout)
                check_states[sha] = state
                if state["status"] == "failed":
                    problems.append({"scope": "commit", "sha": sha, "code": "check_failed",
                                     "detail": f"check command failed: {check}"})

    for sha in shas:
        commit_problems_list, subject, parents = commit_problems(repo, sha)
        for p in commit_problems_list:
            problems.append({"scope": "commit", "sha": sha, **p})
        commits.append({
            "sha": sha,
            "short_sha": sha[:9],
            "subject": subject,
            "parents": parents,
            "check": check_states[sha],
        })

    tree_expected_sha = None
    tree_actual_sha = None
    tree_diff_stat = ""
    if expect_tree is not None:
        tree_expected_sha = git(repo, "rev-parse", "--verify", f"{expect_tree}^{{tree}}").strip()
        tree_actual_sha = git(repo, "rev-parse", "--verify", f"{head_sha}^{{tree}}").strip()
        if tree_expected_sha != tree_actual_sha:
            tree_diff_stat = git(repo, "diff", "--stat", expect_tree, head_sha)
            problems.append({"scope": "series", "code": "tree_mismatch",
                             "detail": f"head tree {tree_actual_sha[:12]} != expected {tree_expected_sha[:12]}"})

    return {
        "base": base_sha,
        "head": head_sha,
        "commit_count": len(shas),
        "expect_tree": tree_expected_sha,
        "head_tree": tree_actual_sha,
        "tree_diff_stat": tree_diff_stat,
        "commits": commits,
        "problems": problems,
        "ok": not problems,
    }


def render_report(result: dict) -> str:
    out: list[str] = []
    out.append(f"Series {result['base'][:9]}..{result['head'][:9]}: "
               f"{result['commit_count']} commit(s)")
    problems_by_sha: dict[str, list[dict]] = {}
    series_problems: list[dict] = []
    for p in result["problems"]:
        if p["scope"] == "commit":
            problems_by_sha.setdefault(p["sha"], []).append(p)
        else:
            series_problems.append(p)
    for index, c in enumerate(result["commits"], start=1):
        bad = problems_by_sha.get(c["sha"], [])
        check = c["check"]
        check_note = ""
        if check["status"] != "skipped":
            check_note = f" [check {check['status']}, {check['duration_seconds']}s]"
        out.append(f"{'FAIL' if bad else 'ok  '} {index}. {c['short_sha']} {c['subject']}{check_note}")
        for p in bad:
            out.append(f"       - {p['code']}: {p['detail']}")
            if p["code"] == "check_failed" and check.get("output_tail"):
                for line in check["output_tail"].splitlines()[-25:]:
                    out.append(f"         {line}")
    for p in series_problems:
        out.append(f"FAIL {p['code']}: {p['detail']}")
        if p["code"] == "tree_mismatch" and result.get("tree_diff_stat"):
            for line in result["tree_diff_stat"].splitlines():
                out.append(f"       {line}")
    if result["ok"]:
        out.append("OK: all checks passed")
    else:
        out.append(f"FAILED: {len(result['problems'])} problem(s)")
    return "\n".join(out)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Verify the mechanical invariants of a commit series.")
    parser.add_argument("base", help="base of the series")
    parser.add_argument("head", nargs="?", default="HEAD", help="head of the series (default: HEAD)")
    parser.add_argument("-C", "--repo", default=".", help="git repository or worktree (default: .)")
    parser.add_argument("--expect-tree", metavar="REF",
                        help="require head's tree to equal REF's tree")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--check", metavar="CMD",
                       help="command to run in a throwaway worktree at every commit")
    group.add_argument("--skip-build-checks", action="store_true",
                       help="explicitly skip the per-commit command")
    parser.add_argument("--timeout", type=float, metavar="SECONDS",
                        help="per-commit timeout for --check")
    parser.add_argument("--json", metavar="PATH", help="write the machine-readable report here")
    args = parser.parse_args(argv)

    check = None if args.skip_build_checks else args.check
    try:
        result = verify_series(Path(args.repo), args.base, args.head,
                               expect_tree=args.expect_tree, check=check, timeout=args.timeout)
    except GitError as e:
        print(f"verify-series: {e}", file=sys.stderr)
        return 2
    if args.json:
        Path(args.json).write_text(json.dumps(result, indent=2) + "\n")
    print(render_report(result))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
