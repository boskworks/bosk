# History evals (Inspect)

Evaluation layer for the history stages (`commit-hygiene`, and later the shaping
loop). Cases are deterministic synthetic git repositories built by
`fixtures.py`; answers are planted defect descriptions in
`cases/hygiene/*.json`. The solver runs the skill through the `opencode` CLI
and the scorers are plain code checks, so no judge model is needed for these
cases.

See `EXPERIMENTS.md` for the current baseline results and what changed to get
there.

## Setup

Use Python 3.10+ (developed on 3.12) in a venv outside the source tree:

```
/opt/homebrew/bin/python3.12 -m venv review-agent/data/evals/.venv
review-agent/data/evals/.venv/bin/pip install -r review-agent/evals/requirements.txt
export DEEPSEEK_API_KEY=...   # only if the opencode model needs it here
```

The agent under test is `opencode run --model $AGENT_EVAL_MODEL` (default
`deepseek/deepseek-flash`) in the fixture worktree.

## Run

From `review-agent/evals/`:

```
INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval hygiene_eval.py \
    --model mockllm/model --epochs 2
```

`--model mockllm/model` is deliberate: Inspect does not generate text in this
task; the solver shells out to `opencode` and code scorers grade the findings
JSON. `AGENT_EVAL_TIMEOUT` (default 900s) bounds each agent run.

Real-history cases marked `"probe": true` have partial gold labels (only the
defect proved by the maintainer's next backup is listed; other valid findings
are unlabelled). They are excluded from the default run so their unmatched
findings do not masquerade as false positives. Include them explicitly when
exploring real history:

```
HYGIENE_EVAL_PROBES=1 INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval hygiene_eval.py \
    --model mockllm/model --sample-id hygiene-real-pr514-before-cleanup
```

For the shaping skill:

```
INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval shape_eval.py \
    --model mockllm/model --epochs 1
```

Its solver builds a fixture, runs `pr-shape` headlessly, and scores the
resulting branch with code: `shape_verify` checks `verify_series.py` (mechanical
rules, per-commit check, and tree equality when the case requires it) and a
clean worktree; `shape_contract` checks commit-count bounds and forbidden
summary words. Cases live in `cases/shape/*.json`.

For design-feedback review cases:

```
INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval review_eval.py \
    --model mockllm/model --epochs 1
```

For the dedicated design/craft reviewer:

```
INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval craft_review_eval.py \
    --model mockllm/model --epochs 1
```

This uses the same frozen cases and scorers with
`review-agent/review/craft-reviewer.md`.

`cases/review/*.json` freeze a review state: `anchor` commit, frozen snapshot
file with all PR comments before the earliest gold comment, and `gold` (the
maintainer's top-level comments on that anchor). The solver runs the current
`review/reviewer.md` on that state; `review_recall` uses the semantic matcher
and `review_comment_count` tracks volume. Objects for the anchor commits must
exist in the local clone. Cases marked `"holdout": true` are skipped unless
`REVIEW_EVAL_HOLDOUT=1` is set; tune against the dev cases and check the
holdout only when choosing whether to keep a prompt change. Set
`REVIEW_EVAL_PROMPT=/path` to run a candidate prompt without replacing
`review/reviewer.md`.

For the design-feedback judge calibration (uses the Inspect model provider
directly, so export `DEEPSEEK_API_KEY`; leave-one-review-out examples come from
other test reviews):

```
DEEPSEEK_API_KEY=... INSPECT_LOG_DIR=../data/evals/logs \
../data/evals/.venv/bin/inspect eval design_judge_eval.py \
    --model mockllm/model --epochs 2 --max-samples 8
```

`DESIGN_JUDGE_MODEL` selects the judge (default `deepseek/deepseek-flash`) and
`DESIGN_JUDGE_RADIUS` sets the source context window (0 = whole file, the
current default).

## Feedback and labels

The labeling criteria and reply markers are defined in
`feedback/LABELING.md`: thumbs reactions are conditional "wanted if true"
judgments, while explicit `verified` / `wrong` / `unclear` replies record the
separate factual-accuracy axis.

`feedback/test-reviews-2026-12-23.json` is the harvested maintainer feedback
for the two `[test review]` rounds (73 comments across six reviews);
`harvest_feedback.py` rebuilds it from GitHub using `feedback/labels-overrides.json`
for prose verdicts. `feedback/legacy-interaction-notes.md` summarizes what the
wider survey of 105 PRs found (sparse reactions, rich top-level comments and
replies). `design_judge_eval.py` calibrates a judge against the labeled
comments, leaving one review out at a time; `old_review_judge_eval.py` does the
same for the conditional labels on old `[review]` comments
(`feedback/old-review-feedback-2026-12-23.json`) using the separate
`judges/wanted_if_true_judge.md` criterion (do not verify factual claims).

## Scorers

- `hygiene_recall` — fraction of planted defects matched by a finding (same
  commit, path, and one of the expected keywords in the finding body). Cases
  with no planted defects score 1.0; use `hygiene_false_positives` for them.
- `hygiene_false_positives` — number of findings that match no planted defect.

Keyword matching is deliberately simple for planted cases; it is a floor, not
a calibrated judge. Add cases (and eventually an open-ended judge) before
trusting these numbers beyond regression checks.

## Adding a case

1. Add a deterministic fixture to `fixtures.py` (`FIXTURES`), with commits in a
   fixed order and full file contents per commit, **or** use a real-history case
   with `git_base` / `git_head` full SHAs (the objects must exist in the local
   bosk clone; the backup refs are on the `agent` remote). Real-history cases
   are frozen by the immutable SHAs and are run with a detached worktree.
2. Add `cases/hygiene/<id>.json` with `fixture`, `base_index`, `head_index`
   (indices into that fixture's commit list; index 0 is the base) and
   `expected` entries: `kind`, `commit_indices` (one or more acceptable
   anchors), optional `path` (omit/null to accept any path), `body_any`
   (keywords), `description`.
3. Run `python3 -m unittest discover -s tests` from `review-agent/` (fixtures
   are checked for deterministic SHAs and mechanical validity).
