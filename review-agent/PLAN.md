# Plan: PR shaping, hygiene review, and review evaluation

## Goal

PRs should reach the maintainer with their design questions already raised,
their solution improved, and their commits arranged the way one would expect —
so review attention goes to judgement rather than repetition. Success is fewer
rounds, fewer top-level maintainer comments, and fewer "WTF" moments on real
PRs. Secondary goal: build the setup using eval-driven development so the
method is learned on a project where it pays for itself.

## How a PR flows

1. **Cook.** The coding agent works freely: tests first, code to pass them,
   messy history. No history constraints on this phase.
2. **Shape loop** (`pr-shape`): work on the finished branch, alternating

   ```
   { arrange history -> notice what it exposes -> improve the solution }*
   ```

   - *Arrange*: draft/re-draft a commit plan (existing-bug fixes first, then
     preparatory `Refactor:` commits, then the feature; tests with their code;
     no forward references), move hunks, squash fix-ups, peel off pure
     rearrangements. A pure arrange pass leaves the tree identical.
   - *Improve*: the arrangement exposes duplicated code, dead code, naming and
     design questions; make deliberate code changes, update the accepted tree,
     and report them.
   - Verify mechanically after each pass with `verify_series.py`: message rules,
     no empty/merge commits, optional tree equality, and a check command at
     every commit (run in a throwaway worktree).
3. **Hygiene review** (`commit-hygiene`): independent fresh-context review of
   the final series only — misplaced hunks, wrong boundaries, behavior outside
   a commit's label, cancelled churn, misleading messages. Findings go back to
   the shaper until clean.
4. **The maintainer reviews** the shaped PR. Force-push/posting only on the
   maintainer's approval. `pr-reviewer` / `pr-author-response` remain for the
   actual review cycle; `pr-reviewer`'s design-first pass is to be strengthened
   and evaluated next.

## Components

### Skills (`.agents/skills/`)
- Existing: `pr-reviewer`, `pr-author-response`, `pr-description`.
- New: `pr-shape`, `commit-hygiene`, `pr-design-review`.
- `review-agent/review/craft-reviewer.md`: the separate design/craft reviewer
  prompt used by `pr-design-review`.

### Deterministic toolbox (`review-agent/`)
- Existing: corpus fetch/classification (`corpus/`), packet + worktree builder,
  posting scripts and validators (`review/`), tests.
- New `history/series_dump.py`: canonical read-only `base..head` document
  (JSON or text) with per-commit message, files/stats, full patch.
- New `history/verify_series.py`: mechanical invariants plus optional
  per-commit check command in a throwaway detached worktree; JSON report.
- `corpus/fetch-prs.sh`: reactions fetch now paginates like the other lists; a
  test guards every collection fetch in the script.

### Evidence
- GitHub and git are the source of cases and the system of record. The eval
  keeps frozen, versioned cases and answers in the repository; bulky caches
  (`data/`, worktrees) are gitignored and rebuildable.
- The 55 local `backup/*` refs were pushed to the `agent` remote so they survive
  the laptop. They seed future real-history cases.
- `review-agent/evals/EXPERIMENTS.md` is the experiment log: date, change,
  case set, scores. An entry without its case set and prompt is not comparable.

### Evaluation (`review-agent/evals/`, Inspect)
- `fixtures.py`: deterministic synthetic git repositories (fixed dates, full
  file contents per commit; SHAs stable across machines).
- `cases/hygiene/*.json`: planted defects with acceptable anchor commits/paths
  and keywords, plus clean cases. Scorers: `hygiene_recall`,
  `hygiene_false_positives`.
- `cases/shape/*.json`: shaping cases. Scorers: `shape_verify` (mechanical
  verification, tree equality when required, clean worktree) and
  `shape_contract` (commit-count bounds, forbidden summary words).
- `cases/review/*.json`: frozen design-review states (anchor commit, snapshot
  before the earliest gold comment, maintainer's top-level comments as gold).
  `build_review_case.py` builds them; `review_eval.py` runs a prompt and scores
  semantic recall + comment count; `craft_review_eval.py` runs the craft prompt.
  Holdout cases are skipped unless `REVIEW_EVAL_HOLDOUT=1`.
- `hygiene_eval.py`, `shape_eval.py`: Inspect tasks. Solvers build a fixture,
  run the same skill through `opencode run` with GitHub credentials blanked
  out, and grade with code scorers. `agent_runner.py` centralizes the invocation.
- Setup: Python 3.12 venv outside the tree, `requirements.txt` pins
  `inspect_ai` and `openai`; see `evals/README.md`.
- Practices kept: dev/holdout split when the set is large enough, multiple
  epochs for variance, one prompt change per experiment, code scorers before
  any judge, judge calibration against human labels, no live-GitHub lookup
  during evaluation.

## Current status (2026-12-23)

- History toolbox, skills, and history eval tasks built; hermetic unit tests
  pass.
- Hygiene eval: 5 synthetic cases x 2 epochs, recall 1.0, false positives 0.0
  after fixing the anchor convention and adding fix-squash guidance; real
  pre-tidy probes exist with partial gold labels (PR #514, PR #568).
- Shape eval: 3 cases x 1 epoch, both scorers 1.0.
- Design/craft eval: 3 frozen dev cases (PR #435/#472/#497) and two PR #568
  holdout anchors. Main `reviewer.md` baseline recall 0.108 (9.67 comments);
  dedicated `craft-reviewer.md` v3 reached 0.592 on the original three dev
  cases (0.355 across five dev cases after adding PR #512/#510), with mixed
  holdout exact-match and substantively relevant comments.
  The main prompt stays unchanged; the craft prompt is a separate pass. Exact
  recall is a narrow metric here and needs a calibrated judge or human labels.
  Three further holdout anchors from the full interaction survey (PRs #458,
  #501, #440) scored mean recall 0.420 (PR #501 0.833, PR #440 0.375, PR #458
  0.053), so generalisation is real but uneven.
- Design-feedback loop: two `[test review]` rounds on three historical anchors
  produced 73 human-labeled comments (61 accepted, 4 accepted with correction,
  5 unclear, 3 unlabeled). `harvest_feedback.py` and `labels-overrides.json`
  capture them; `post-review.py --expect-head` refuses posts whose expected
  head differs from the PR's actual head.
- Design-feedback judge baseline (`design_judge_eval.py`): leave-one-review-out
  calibration reached 0.807 exact-label accuracy and only 39% needs-attention
  recall — not yet trustworthy; needs more labels or a better judge.
- Real checks: hygiene on `backup/pr605-pre-tidy4` found 2 valid issues;
  `pr-shape` on PR #543's pre-rebase branch produced a clean 2-commit series.
  Candidate prompt experiments (v1/v2) were rejected and logged.
- Verification cost: full `./gradlew spotlessCheck test` ~4 minutes per commit
  (#614: 250s and 230s); fast `spotlessCheck testClasses` much faster (54s cold,
  ~7s warm on #543).

## Next

1. Validate design-review comments with the maintainer: label a sample of
   generated craft comments (accepted / not wanted) and build a calibrated
   judge; exact-match recall alone is too brittle.
2. Use `pr-shape` / `commit-hygiene` / `pr-design-review` on real agent PRs and
   collect outcomes (accepted vs declined findings, rounds to settle, fixes
   after clean).
3. Grow real-history cases and finish the holdout split for the history evals;
   decide the fate of the old `eval/` and `calibrate/` tooling.
