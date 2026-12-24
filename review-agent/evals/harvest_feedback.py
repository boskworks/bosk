#!/usr/bin/env python3
"""Harvest maintainer feedback on [test review] rounds from GitHub.

Read-only: fetches each test review, its comments, the maintainer's reactions
and replies, and writes a frozen normalized JSON snapshot. Labels come from
reactions automatically (+1 accepted, -1 rejected) and from an explicit
overrides file for prose verdicts (unclear, accepted with a correction, etc.).
Never infers a label from free-text replies.
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
from collections import Counter
from pathlib import Path

EXPERT = "prdoyle"
DEFAULT_MARKER = "[test review]"
# Reactions created before this instant were given under the historical
# "verified" standard; later reactions are conditional ("wanted if true").
DEFAULT_VERIFIED_REACTIONS_BEFORE = "2026-12-23T22:11:13Z"


def gh_text(path: str) -> str:
    result = subprocess.run(["gh", "api", path, "--paginate"], capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"gh api {path} failed: {result.stderr.strip()}")
    return result.stdout


def parse_json_stream(text: str):
    """Parse JSON from gh --paginate output (a flat array or concatenated arrays)."""
    text = text.strip()
    if not text:
        return []
    try:
        value = json.loads(text)
        return value if isinstance(value, list) else [value]
    except json.JSONDecodeError:
        pass
    decoder = json.JSONDecoder()
    out = []
    i = 0
    while i < len(text):
        while i < len(text) and text[i] not in "[{":
            i += 1
        if i >= len(text):
            break
        value, end = decoder.raw_decode(text, i)
        out.extend(value if isinstance(value, list) else [value])
        i = end
    return out


def label_for(comment: dict, overrides: dict) -> tuple[str, str]:
    override = overrides.get(str(comment["comment_id"]))
    if override:
        return override.get("label", "unlabeled"), override.get("note", "")
    reactions = comment.get("maintainer_reactions", [])
    if "+1" in reactions:
        return "accepted", ""
    if "-1" in reactions:
        return "rejected", ""
    return "unlabeled", ""


def reaction_semantics_for(entry: dict, verified_before: str) -> str:
    """Which standard the reaction determining this entry's label was given under."""
    events = entry.get("maintainer_reaction_events", [])
    contents = {e["content"] for e in events}
    if "+1" in contents:
        relevant = [e for e in events if e["content"] == "+1"]
    elif "-1" in contents:
        relevant = [e for e in events if e["content"] == "-1"]
    else:
        return "none"
    return "verified" if all((e.get("created_at") or "") < verified_before for e in relevant) else "conditional"


def accuracy_from_replies(replies: list[dict]) -> str:
    """Read explicit factual-accuracy markers from maintainer replies.

    Only exact markers count (verified, wrong / false premise, unclear);
    free-text replies are not interpreted. The last marker wins.
    """
    accuracy = "unchecked"
    for reply in replies:
        token = " ".join((reply.get("body") or "").strip().lower().split()).rstrip(".!")
        if token == "verified":
            accuracy = "verified"
        elif token in ("wrong", "false premise"):
            accuracy = "wrong"
        elif token == "unclear":
            accuracy = "unclear"
    return accuracy


def strip_marker(body: str, marker: str) -> str:
    prefix = marker + " "
    return body[len(prefix):] if body.startswith(prefix) else body


def harvest(repo: str, prs: list[int], marker: str, overrides: dict,
            verified_before: str = DEFAULT_VERIFIED_REACTIONS_BEFORE) -> dict:
    rounds = []
    for pr in prs:
        reviews = parse_json_stream(gh_text(f"repos/{repo}/pulls/{pr}/reviews?per_page=100"))
        test_reviews = sorted(
            (r for r in reviews if (r.get("body") or "").startswith(marker)),
            key=lambda r: r["id"],
        )
        all_comments = parse_json_stream(gh_text(f"repos/{repo}/pulls/{pr}/comments?per_page=100"))
        all_by_id = {c["id"]: c for c in all_comments}
        for review in test_reviews:
            rid = review["id"]
            comments = parse_json_stream(gh_text(
                f"repos/{repo}/pulls/{pr}/reviews/{rid}/comments?per_page=100"))
            entries = []
            for listed in comments:
                # The review-comments listing can omit line numbers for reviews
                # anchored to an older commit; the PR comments listing has them.
                c = all_by_id.get(listed["id"], listed)
                reactions = parse_json_stream(gh_text(
                    f"repos/{repo}/pulls/comments/{c['id']}/reactions"))
                maintainer_reaction_events = sorted(
                    ({"content": r["content"], "created_at": r.get("created_at")}
                     for r in reactions
                     if (r.get("user") or {}).get("login") == EXPERT),
                    key=lambda e: e.get("created_at") or "",
                )
                maintainer_reactions = [e["content"] for e in maintainer_reaction_events]
                replies = sorted(
                    (x for x in all_comments
                     if x.get("in_reply_to_id") == c["id"]
                     and (x.get("user") or {}).get("login") == EXPERT),
                    key=lambda x: x.get("created_at", ""),
                )
                entry = {
                    "pr": pr,
                    "review_id": rid,
                    "review_commit_id": review.get("commit_id"),
                    "review_submitted_at": review.get("submitted_at"),
                    "review_body": review.get("body"),
                    "comment_id": c["id"],
                    "path": c.get("path"),
                    "start_line": c.get("start_line"),
                    "line": c.get("line"),
                    "original_start_line": c.get("original_start_line"),
                    "original_line": c.get("original_line"),
                    "body": strip_marker(c["body"], marker),
                    "maintainer_reactions": maintainer_reactions,
                    "maintainer_reaction_events": maintainer_reaction_events,
                    "maintainer_replies": [
                        {"body": r["body"], "created_at": r.get("created_at")}
                        for r in replies
                    ],
                }
                entry["label"], entry["note"] = label_for(entry, overrides)
                entry["accuracy"] = accuracy_from_replies(entry["maintainer_replies"])
                override = overrides.get(str(entry["comment_id"])) or {}
                if override.get("accuracy"):
                    entry["accuracy"] = override["accuracy"]
                entry["reaction_semantics"] = (
                    override.get("reaction_semantics")
                    or reaction_semantics_for(entry, verified_before)
                )
                entries.append(entry)
            rounds.append({
                "pr": pr,
                "review_id": rid,
                "commit_id": review.get("commit_id"),
                "submitted_at": review.get("submitted_at"),
                "comments": entries,
            })
    return {
        "repo": repo,
        "marker": marker,
        "verified_reactions_before": verified_before,
        "rounds": rounds,
    }


def summarize(doc: dict) -> dict:
    entries = [c for r in doc["rounds"] for c in r["comments"]]
    counts = Counter(c["label"] for c in entries)
    unlabeled = [c for c in entries if c["label"] == "unlabeled"]
    return {"total": len(entries), "counts": dict(counts), "unlabeled": unlabeled}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", default="boskworks/bosk")
    parser.add_argument("--prs", required=True, help="comma-separated PR numbers")
    parser.add_argument("--marker", default=DEFAULT_MARKER)
    parser.add_argument("--overrides", type=Path, help="JSON object keyed by comment id")
    parser.add_argument("--verified-reactions-before", default=DEFAULT_VERIFIED_REACTIONS_BEFORE,
                        help="reactions created before this UTC timestamp are verified-standard labels")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    prs = [int(p) for p in args.prs.split(",") if p.strip()]
    overrides = json.loads(args.overrides.read_text()) if args.overrides else {}
    doc = harvest(args.repo, prs, args.marker, overrides, args.verified_reactions_before)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(doc, indent=2) + "\n")
    summary = summarize(doc)
    print(f"{summary['total']} comments across {len(doc['rounds'])} rounds: {summary['counts']}")
    for c in summary["unlabeled"]:
        print(f"UNLABELED PR #{c['pr']} comment {c['comment_id']} {c['path']}:{c['line']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
