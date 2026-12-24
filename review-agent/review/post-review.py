#!/usr/bin/env python3
"""Post a structured review JSON as a GitHub pull-request review.

The review agent's output is a JSON document (see reviewer.md). This script
is the only path from that JSON to GitHub: it submits the review in one call
carrying the summary body, the verdict, and the inline comments. If a comment's
line anchor is rejected, it reports the offending comment; --per-comment then
posts each comment individually so one bad anchor does not lose the rest.

Each posted review becomes the current one at data/reviews/<PR>.json, where the
calibration tools look for it. Any earlier review at that path is moved to
data/reviews/archive/<PR>/<timestamp>.json first, so posting a new round never
destroys the previous one.
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path

sys.stdout.reconfigure(line_buffering=True)

VERDICTS = {"APPROVE", "REQUEST_CHANGES", "COMMENT"}
MARK = "[review]"
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")


class HeadMismatch(RuntimeError):
    pass


def gh(repo: str, *args: str) -> str:
    cmd = ["gh", "api", *args]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"gh failed ({result.returncode}): {result.stderr.strip()}")
    return result.stdout


def load_review(path: Path) -> dict:
    review = json.loads(path.read_text())
    if not isinstance(review.get("summary"), str):
        raise ValueError("review JSON must have a string 'summary' field")
    commit_id = review.get("commit_id")
    if not isinstance(commit_id, str) or not COMMIT_SHA.match(commit_id):
        raise ValueError(f"review JSON needs a full 40-character 'commit_id' (got {commit_id!r})")
    verdict = (review.get("verdict") or "COMMENT").upper()
    if verdict not in VERDICTS:
        raise ValueError(f"verdict must be one of {sorted(VERDICTS)}; got {review.get('verdict')!r}")
    comments = review.get("comments", [])
    if not isinstance(comments, list):
        raise ValueError("'comments' must be a list")
    for c in comments:
        if not isinstance(c.get("path"), str) or not isinstance(c.get("body"), str):
            raise ValueError(f"each comment needs 'path' and 'body'; got {c!r}")
        if c.get("subject_type") == "file":
            if c.get("start_line") is not None:
                raise ValueError(f"a file-level comment cannot have 'start_line'; got {c!r}")
            continue
        if not isinstance(c.get("line"), int):
            raise ValueError(f"each comment needs an integer 'line' (or subject_type 'file'); got {c!r}")
        start_line = c.get("start_line")
        if start_line is not None:
            if not isinstance(start_line, int) or start_line < 1 or start_line > c["line"]:
                raise ValueError(f"'start_line' must be an integer <= 'line'; got {c!r}")
    return {"summary": review["summary"], "verdict": verdict, "prompt": review.get("prompt"),
            "commit_id": commit_id, "comments": comments}


def check_head(repo: str, pr: int, review: dict, expect_head: str | None = None,
               head_lookup=gh) -> str:
    """Refuse to post unless the PR's actual head matches what we expect.

    expect_head defaults to the review's own commit_id. Passing the actual head
    explicitly is the deliberate override for posting a review of an older
    commit (for example a historical test review). Returns the actual head.
    """
    expected = expect_head or review["commit_id"]
    actual = head_lookup(repo, f"repos/{repo}/pulls/{pr}", "--jq", ".head.sha").strip()
    if actual != expected:
        raise HeadMismatch(
            f"expected PR #{pr}'s head to be {expected}, but GitHub reports {actual}. "
            "Nothing was posted. To review the current head, refresh the packet and re-review; "
            f"to post this review of an older commit anyway, rerun with --expect-head {actual}."
        )
    if expected != review["commit_id"]:
        print(f"warning: posting a review of commit {review['commit_id']} against PR head {actual}",
              file=sys.stderr)
    return actual


def marked(text: str, marker: str | None) -> str:
    if marker and not text.startswith(marker):
        return f"{marker} {text}"
    return text


def comment_payload(c: dict, marker: str | None) -> dict:
    body = marked(c["body"], marker)
    if c.get("subject_type") == "file":
        return {"path": c["path"], "subject_type": "file", "body": body}
    payload = {"path": c["path"], "line": c["line"], "side": "RIGHT", "body": body}
    if c.get("start_line") is not None:
        payload["start_line"] = c["start_line"]
        payload["start_side"] = "RIGHT"
    return payload


def review_payload(review: dict, marker: str | None) -> dict:
    return {
        "body": marked(review["summary"], marker),
        "event": review["verdict"],
        "commit_id": review["commit_id"],
        "comments": [comment_payload(c, marker) for c in review["comments"]],
    }


def post_review(repo: str, pr: int, review: dict, marker: str | None) -> None:
    payload = review_payload(review, marker)
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as f:
        json.dump(payload, f)
        tmp = Path(f.name)
    try:
        gh(repo, f"repos/{repo}/pulls/{pr}/reviews", "--method", "POST", "--input", str(tmp))
    finally:
        tmp.unlink(missing_ok=True)


def post_per_comment(repo: str, pr: int, review: dict, marker: str | None) -> None:
    posted = 0
    for c in review["comments"]:
        payload = comment_payload(c, marker)
        payload["commit_id"] = review["commit_id"]
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as f:
            json.dump(payload, f)
            tmp = Path(f.name)
        try:
            gh(repo, f"repos/{repo}/pulls/{pr}/comments", "--method", "POST", "--input", str(tmp))
            posted += 1
        except RuntimeError as e:
            print(f"WARN skipping unpostable comment {c.get('path')}:{c.get('line')}: {e}", file=sys.stderr)
        finally:
            tmp.unlink(missing_ok=True)
    print(f"posted {posted}/{len(review['comments'])} comments")
    post_review(repo, pr, {"summary": review["summary"], "verdict": review["verdict"],
                           "commit_id": review["commit_id"], "comments": []}, marker)


def archive_previous(reviews_dir: Path, pr: int, now: str | None = None) -> Path | None:
    """Move the current review for `pr` into the archive; return where it went.

    The archive is keyed by PR and stamped with the time the next review is
    posted. A numeric suffix keeps reviews posted within the same second from
    overwriting each other.
    """
    current = reviews_dir / f"{pr}.json"
    if not current.exists():
        return None
    archive_dir = reviews_dir / "archive" / str(pr)
    archive_dir.mkdir(parents=True, exist_ok=True)
    stamp = now or datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    target = archive_dir / f"{stamp}.json"
    suffix = 1
    while target.exists():
        target = archive_dir / f"{stamp}-{suffix}.json"
        suffix += 1
    current.rename(target)
    return target


def save_review(reviews_dir: Path, pr: int, review: dict, now: str | None = None) -> Path:
    """Save `review` as the current review for `pr`, preserving the previous one."""
    reviews_dir.mkdir(parents=True, exist_ok=True)
    archived = archive_previous(reviews_dir, pr, now)
    if archived is not None:
        print(f"archived previous review to {archived}")
    path = reviews_dir / f"{pr}.json"
    path.write_text(json.dumps(review, indent=2) + "\n")
    return path


def main():
    parser = argparse.ArgumentParser(description="Post a review JSON as a GitHub pull-request review.")
    parser.add_argument("pr", type=int, help="pull request number")
    parser.add_argument("review", type=Path, help="path to the review JSON")
    parser.add_argument("--repo", default="boskworks/bosk")
    parser.add_argument("--event", help="override the review's verdict")
    parser.add_argument("--per-comment", action="store_true",
                        help="post each comment individually, skipping ones with bad line anchors")
    parser.add_argument("--expect-head", metavar="SHA",
                        help="require the PR's current head to be SHA (default: the review's commit_id); "
                             "pass the actual head to post a review of an older commit intentionally")
    parser.add_argument("--marker", default=MARK,
                        help=f"marker prepended to the summary and comments (default: {MARK})")
    parser.add_argument("--no-mark", action="store_true",
                        help="don't prepend any marker to the summary or posted comments")
    args = parser.parse_args()

    try:
        review = load_review(args.review)
    except (ValueError, json.JSONDecodeError) as e:
        print(f"invalid review JSON: {e}", file=sys.stderr)
        return 1
    if args.event:
        review["verdict"] = args.event.upper()
    marker = None if args.no_mark else args.marker
    try:
        check_head(args.repo, args.pr, review, args.expect_head)
    except (HeadMismatch, RuntimeError) as e:
        print(str(e), file=sys.stderr)
        return 1
    try:
        if args.per_comment:
            post_per_comment(args.repo, args.pr, review, marker)
        else:
            post_review(args.repo, args.pr, review, marker)
    except RuntimeError as e:
        print(f"posting failed: {e}", file=sys.stderr)
        print("hint: a rejected line anchor is the usual cause; retry with --per-comment", file=sys.stderr)
        return 1
    reviews_dir = Path(__file__).resolve().parent.parent / "data" / "reviews"
    path = save_review(reviews_dir, args.pr, review)
    print(f"posted review {args.pr}; saved {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
