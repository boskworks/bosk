#!/usr/bin/env python3
"""Build a frozen design-feedback review case from the corpus + local git.

A case pins a review to one anchor commit: the snapshot contains the PR
metadata, the diff fork..anchor, and only the comments present before the
earliest maintainer top-level comment on that anchor. Those maintainer comments
become the gold findings. The snapshot and case JSON are written under the
evals cases directory and are meant to be committed.
"""
from __future__ import annotations

import argparse
import json
import subprocess
from pathlib import Path

EXPERT = "prdoyle"
SNAPSHOT_COMMENT_FIELDS = (
    "id", "user", "path", "line", "original_line", "start_line",
    "original_start_line", "side", "original_side", "original_commit_id",
    "diff_hunk", "body", "in_reply_to_id", "created_at",
)


def git(repo: Path, *args: str) -> str:
    return subprocess.run(["git", *args], cwd=repo, capture_output=True,
                          text=True, check=True).stdout


def build_case(pr: int, anchor: str, case_id: str, corpus: Path, repo: Path,
               out_dir: Path) -> tuple[Path, Path]:
    pr_dir = corpus / str(pr)
    meta = json.loads((pr_dir / "pr.json").read_text())
    comments = json.loads((pr_dir / "comments.json").read_text())
    anchor_sha = git(repo, "rev-parse", anchor).strip()
    gold = [c for c in comments
            if (c.get("user") or {}).get("login") == EXPERT
            and not c.get("in_reply_to_id")
            and c.get("original_commit_id") == anchor_sha]
    if not gold:
        raise SystemExit(f"no top-level {EXPERT} comments on {pr} at {anchor_sha}")
    gold.sort(key=lambda c: c["created_at"])
    cutoff = gold[0]["created_at"]
    fork = git(repo, "merge-base", meta["base"]["sha"], anchor_sha).strip()
    diff = git(repo, "diff", fork, anchor_sha)
    files: list[str] = []
    for line in diff.splitlines():
        if line.startswith("diff --git "):
            path = line.split(" b/", 1)[-1]
            if path not in files:
                files.append(path)
    present = [c for c in comments if c["created_at"] < cutoff]
    snapshot_comments = []
    for c in present:
        item = {field: c.get(field) for field in SNAPSHOT_COMMENT_FIELDS}
        rfile = pr_dir / "reactions" / f"{c.get('id')}.json"
        if rfile.exists():
            item["reactions"] = json.loads(rfile.read_text())
        snapshot_comments.append(item)
    snapshot = {
        "number": meta["number"],
        "title": meta["title"],
        "description": meta.get("body"),
        "base": meta["base"],
        "head": meta["head"],
        "review_head": anchor_sha,
        "files": files,
        "diffs": [{"anchor": anchor_sha, "diff": diff}],
        "comments": snapshot_comments,
    }
    snapshots_dir = out_dir / "snapshots"
    snapshots_dir.mkdir(parents=True, exist_ok=True)
    snapshot_name = f"pr{pr}-{anchor_sha[:9]}.json"
    snapshot_path = snapshots_dir / snapshot_name
    snapshot_path.write_text(json.dumps(snapshot, indent=2) + "\n")
    case = {
        "id": case_id,
        "stage": "pr-review",
        "pr": pr,
        "anchor": anchor_sha,
        "snapshot": f"snapshots/{snapshot_name}",
        "cutoff": cutoff,
        "notes": (
            f"PR #{pr} at {anchor_sha[:9]}; snapshot frozen before the earliest gold "
            f"comment; gold findings are the maintainer's top-level comments on this anchor."
        ),
        "gold": [
            {
                "comment_id": c["id"],
                "path": c.get("path"),
                "line": c.get("original_line") or c.get("line"),
                "body": c["body"],
            }
            for c in gold
        ],
    }
    case_path = out_dir / f"{case_id}.json"
    case_path.write_text(json.dumps(case, indent=2) + "\n")
    return case_path, snapshot_path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pr", type=int)
    parser.add_argument("anchor", help="commit SHA (or short SHA) the gold comments are anchored to")
    parser.add_argument("--id", required=True, help="case id / file stem")
    parser.add_argument("--corpus", type=Path,
                        default=Path(__file__).resolve().parent.parent / "data" / "corpus")
    parser.add_argument("--repo-dir", type=Path, default=Path("."))
    parser.add_argument("--out-dir", type=Path,
                        default=Path(__file__).resolve().parent / "cases" / "review")
    args = parser.parse_args()
    case_path, snapshot_path = build_case(args.pr, args.anchor, args.id, args.corpus,
                                          args.repo_dir, args.out_dir)
    print(f"wrote {case_path} and {snapshot_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
