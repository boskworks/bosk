#!/usr/bin/env python3
"""Dump a commit series as one canonical, read-only document.

A "series" is the range base..head — the commits a PR would contribute on top
of its base. This is the input for the commit-hygiene reviewer (an agent reads
one document instead of re-deriving `git log`/`git show` output), for the
shaping loop, and for the evaluation harness.

Nothing here rewrites history or touches the working tree.
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path


class GitError(RuntimeError):
    pass


def git(repo: Path | None, *args: str) -> str:
    result = subprocess.run(
        ["git", *args], cwd=repo, capture_output=True, text=True
    )
    if result.returncode != 0:
        raise GitError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def resolve(repo: Path | None, rev: str) -> str:
    """Resolve a revision to a full commit SHA, failing loudly if it is not one."""
    return git(repo, "rev-parse", "--verify", f"{rev}^{{commit}}").strip()


def list_commits(repo: Path | None, base_sha: str, head_sha: str) -> list[str]:
    """Commits in base..head, oldest first."""
    out = git(repo, "rev-list", "--reverse", "--topo-order", f"{base_sha}..{head_sha}")
    return [line for line in out.splitlines() if line]


def commit_files(repo: Path | None, parent: str, sha: str) -> list[dict]:
    """Changed files with their status and line counts.

    Rename detection is deliberately off: a rename is shown as a delete plus an
    add, matching the patch text in this same document.
    """
    statuses: dict[str, str] = {}
    for line in git(repo, "diff", "--name-status", "--no-renames", parent, sha).splitlines():
        status, path = line.split("\t", 1)
        statuses[path] = status
    files: list[dict] = []
    for line in git(repo, "diff", "--numstat", "--no-renames", parent, sha).splitlines():
        added, deleted, path = line.split("\t", 2)
        binary = added == "-"
        files.append({
            "path": path,
            "status": statuses[path],
            "additions": None if binary else int(added),
            "deletions": None if binary else int(deleted),
            "binary": binary,
        })
    return files


def commit_header(repo: Path | None, sha: str) -> tuple[list[str], str, str]:
    """Return (parents, subject, message) for one commit."""
    parents = git(repo, "rev-list", "--parents", "-n", "1", sha).strip().split()[1:]
    message = git(repo, "show", "-s", "--format=%B", sha).rstrip("\n")
    subject = message.split("\n", 1)[0]
    return parents, subject, message


def dump_commit(repo: Path | None, sha: str) -> dict:
    parents, subject, message = commit_header(repo, sha)
    lines = message.split("\n", 1)
    body = lines[1].strip("\n") if len(lines) > 1 else ""
    if parents:
        parent = parents[0]
        files = commit_files(repo, parent, sha)
        patch = git(repo, "diff", "--patch", "--no-color", "--no-renames",
                    "--no-ext-diff", parent, sha)
    else:
        files = []
        patch = git(repo, "show", "--format=", "--patch", "--no-color", "--no-renames",
                    "--no-ext-diff", sha)
    return {
        "sha": sha,
        "short_sha": sha[:9],
        "parents": parents,
        "subject": subject,
        "body": body,
        "message": message,
        "files": files,
        "patch": patch,
    }


def dump_series(repo: Path | None, base: str, head: str = "HEAD") -> dict:
    base_sha = resolve(repo, base)
    head_sha = resolve(repo, head)
    commits = [dump_commit(repo, sha) for sha in list_commits(repo, base_sha, head_sha)]
    return {
        "base": base_sha,
        "head": head_sha,
        "commit_count": len(commits),
        "commits": commits,
    }


def render_text(doc: dict) -> str:
    """Render a series document as readable text for a human or an agent."""
    out: list[str] = []
    out.append(f"# Commit series {doc['base'][:9]}..{doc['head'][:9]} ({doc['commit_count']} commits)")
    out.append("")
    for index, commit in enumerate(doc["commits"], start=1):
        out.append(f"## {index}. {commit['short_sha']} {commit['subject']}")
        if commit["body"]:
            out.append("")
            out.append(commit["body"])
        if commit["files"]:
            out.append("")
            out.append("Files changed:")
            for f in commit["files"]:
                if f["binary"]:
                    counts = "binary"
                else:
                    counts = f"+{f['additions']} -{f['deletions']}"
                out.append(f"  {f['status']} {f['path']} ({counts})")
        if commit["patch"]:
            out.append("")
            out.append(commit["patch"].rstrip("\n"))
        out.append("")
    return "\n".join(out).rstrip("\n") + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Dump base..head as a canonical commit-series document.")
    parser.add_argument("base", help="base of the series (e.g. the merge base or main)")
    parser.add_argument("head", nargs="?", default="HEAD", help="head of the series (default: HEAD)")
    parser.add_argument("-C", "--repo", default=".", help="git repository or worktree (default: .)")
    parser.add_argument("--format", choices=("json", "text"), default="json",
                        help="output format (default: json)")
    parser.add_argument("-o", "--output", help="write to this file instead of stdout")
    args = parser.parse_args(argv)

    try:
        doc = dump_series(Path(args.repo), args.base, args.head)
    except GitError as e:
        print(f"series-dump: {e}", file=sys.stderr)
        return 2
    text = json.dumps(doc, indent=2) + "\n" if args.format == "json" else render_text(doc)
    if args.output:
        Path(args.output).write_text(text)
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
