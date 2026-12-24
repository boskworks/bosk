---
name: pr-design-review
description: Review a pull request for design, readability and consistency the way the maintainer would — the separate craft pass that runs alongside the correctness review before the maintainer reads the PR. Use when asked for a design/clarity review or a craft review of a PR.
---
Review a pull request for the design, clarity and consistency notes the maintainer would leave while reading the code. This is a separate pass from `pr-reviewer`: the main reviewer covers correctness, tests and overall approach; this pass covers readable code, names, terminology, comments, documentation, defensive code and duplication. Running both before the maintainer sees the PR is the point.

## The review cycle

1. **Build the packet.** Use the same review packet as `pr-reviewer`:
   `review-agent/corpus/fetch-prs.sh --pr <PR>`, then
   `review-agent/corpus/build-packet.py <PR>`.
   The repository is checked out at the reviewed commit in
   `review-agent/data/packets/<PR>/worktree`; the PR information is in
   `review-agent/data/packets/<PR>/snapshot.json`. The packet builder moves a
   stale worktree to the reviewed head and refuses to discard uncommitted
   changes unless given `--cleanup`.
2. **Review.** Load `review-agent/review/craft-reviewer.md` and follow it
   exactly. Read the snapshot first (title, description, changed files, diffs,
   prior comments), then the code in the worktree — the whole method or class
   around each change, plus comments and documentation changed in the diff.
   Write the findings JSON to the requested path; never fetch, pull, or check
   out anything from a remote, and do not run the full build.
3. **Post or combine.** If the maintainer asked for the design review to be
   posted on its own, post it with `review-agent/review/post-review.py <PR>
   <path>` just like any other review JSON. If it is being combined with the
   main reviewer's findings, merge the comment lists into one review JSON
   first and post that once — don't post two separate reviews full of overlap.
4. **On a revised PR.** Treat it as a fresh review at the new head, using prior
   comments as context but not repeating points already made. Refresh the packet
   first so the snapshot and worktree are current.

## Output

The same review JSON shape as `pr-reviewer`: `{summary, verdict: "COMMENT",
prompt, commit_id, comments: [{path, line, body}]}`, where `commit_id` is the
full SHA of the reviewed commit (the snapshot's `review_head`) and a comment
may include optional `start_line` for a same-hunk range with `line` as its end
line. Each comment is anchored to the line it is about, addresses one thing,
and names a concrete alternative or question. A clean review is an empty
comment list with a short summary.

## Suggest improvements

When a pass finishes, say if you noticed a blind spot, a repeated miss, or a
finding you would not have made — the craft prompt and its eval cases improve
from real review rounds.
