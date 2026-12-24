---
name: pr-review-cycle
description: Run the full pre-merge cycle for a PR: settle the correctness/author-response review, loop between shaping commits and a design/craft review until both stop finding changes, then finish with a commit-hygiene gate before pushing. Use when asked to take a PR through review and cleanup to merge readiness.
---
Take a PR from "code is written" to "ready for the maintainer to merge." The other skills do the individual jobs; this one fixes the order, the loops, and the gates. Read it with the skills it names rather than instead of them.

## The shape of the cycle

```
settle the correctness review (append-only)
        ↓
┌──────────────────────────────┐
│  shape (pr-shape)  ⇄  craft review (pr-design-review)  │
└──────────────────────────────┘
        ↓ loop ends when both passes find nothing more
commit-hygiene gate (history only; tree already frozen)
        ↓
maintainer approval → push
```

The shape pass and the craft review are a loop, not a sequence. Peeling preparatory refactors out of the real change makes the code clearer, and the craft review then reads that clearer code and suggests more clarity and consistency changes. Those changes are another shape turn: verify them, arrange them, read them again. You stop when a full shape pass and a full craft pass both come back with nothing to change — not after a fixed number of stages.

## Phase 1 — settle the review (append-only)

Use `pr-reviewer` and `pr-author-response` in the normal review loop. While review comments are being addressed, fixes are **new commits**; do not rewrite the branch (see the exception in `CLAUDE.md`'s Commits section). Every thread gets answered or refuted with reasoning, and the reviewer verifies the response before resolving it. Stop when a fresh review at the head raises nothing new, or when the maintainer takes over. Do not start shaping while review comments are still being addressed.

## Phase 2 — shape ⇄ craft

Before any rewrite, create a backup ref at the current head and record the starting tree.

1. **Shape** with `pr-shape`: survey the branch, draft a commit plan, arrange the commits, peel off preparatory `Refactor:` commits, improve what the arrangement exposes, and run `verify_series.py` after every pass. An arrange-only pass must leave the tree unchanged; an improve pass changes the tree deliberately and says so.
2. **Craft review** with `pr-design-review` on the shaped result, in a fresh context. It reviews the code as it now reads, not the plan or the earlier discussion.
3. **Address findings**: code changes go back through the shape loop (`verify_series.py`, then arrange/improve again). Do not let a craft finding become an unreviewed drive-by edit.
4. **Repeat** until a complete shape pass and a complete craft pass both produce no changes.

## Phase 3 — the commit-hygiene gate

Run `commit-hygiene` in a fresh context on the **final** series, after the tree has stopped changing. Its findings are of two kinds:

- **History-only** (misplaced hunk, wrong boundary, misleading message): fix by rearranging commits; `verify_series.py` must still show the same tree. No code changed, so no craft re-review is needed.
- **Needs a code change**: the tree changed, so return to the Phase 2 loop (shape, verify, craft review), then run the hygiene gate again.

The gate stays closed until the hygiene review comes back clean. Nothing may change the tree after the last hygiene review.

## Invariants

- Tree changes happen only in review fixes or in deliberate shape/improve turns; a craft review may propose code changes, but they land through the shape loop.
- Every rewrite has a backup ref; every final commit passes the checks (`verify_series.py`).
- History-only hygiene fixes leave the tree byte-for-byte unchanged.
- The last hygiene review runs on the exact series that will be pushed.

## Delivery

Report the final series, the verification command and result, the craft and hygiene outcomes, and any open questions for the maintainer. Push (force-with-lease after a rewrite) and update the PR description only with the maintainer's approval; confirm the remote head matches the verified head.
