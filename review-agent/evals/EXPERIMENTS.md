# Experiment log

Keep one entry per meaningful change to a skill or eval, with the date, what
changed, and the scores on the current cases. The case set and prompt are part
of the experiment: a score without them is not comparable.

## 2026-12-23 — initial history-eval baseline

Setup: `hygiene_eval.py` cases `behavior-in-refactor-1`, `clean-1`, `clean-2`,
`planted-1`, `test-in-wrong-commit-1`; `shape_eval.py` cases `clean-1`,
`clean-2`, `planted-1`; agent `deepseek/deepseek-flash` through `opencode run`.

Changes and results, in order:

1. First `hygiene-planted-1` run: recall 0.6, false positives 1.0. The
   "false positive" was a valid finding anchored to the commit that added a
   late constant instead of the commit that used it early; a genuine miss was
   a `Fix:` commit repairing behavior introduced earlier in the series.
2. Clarified in `commit-hygiene/SKILL.md` that a finding anchors to the commit
   whose code should change, and added guidance to trace every `Fix:` commit
   back to whether the series introduced its bug. Re-run (2 epochs on the
   planted case): recall 1.0, false positives 0. Added clean-1 and the three
   targeted/clean cases.
3. Hygiene eval, 5 cases x 2 epochs: recall 1.0, false positives 0.0 on every
   sample.
4. Shape eval, 3 cases x 1 epoch: `shape_verify` 1.0, `shape_contract` 1.0.
   `shape-planted-1` ended with a pure rename `Refactor:` commit followed by the
   feature commit and the tree unchanged; both clean cases were left valid and
   no longer than before.

Real-history checks (not in the automated dataset):

- Hygiene review of `backup/pr605-pre-tidy4` (8 commits, base `040b358b8`,
  head `bff805985`): 2 findings — a fix for a regression introduced earlier in
  the series, and the trailing temporary rename commit. Both correspond to
  changes present in the final PR #605 series.
- `pr-shape` on PR #543's pre-rebase branch (`backup/deletable-references-pre-rebase`,
  3 commits): folded the standalone `Feature:` commit into the fix that first
  used it, removed dead/duplicated validation, simplified a test and docs, and
  produced a clean 2-commit series whose hygiene review returned 0 findings.
  Verification command `./gradlew spotlessCheck testClasses` took 54.3s for the
  initial arrangement and 6.9s after the changes; targeted tests passed.

## 2026-12-23 — real-history probes

Two real pre-tidy series whose next maintainer backup has the same final tree
(so the difference is pure history work) are included as `"probe": true` cases
with **partial gold** labels. They are excluded from the default run; unmatched
findings are observations, not scored false positives.

- `hygiene-real-pr514-before-cleanup` (PR #514): findings 3; both labelled
  defects (the last commit mixes extraction refactor with churn/nits, and adds
  debug logging under a `Refactor:` label) were raised, plus one observation
  about a commit message whose summary overstates what the condition does.
  Keyword matching missed the logging finding on one run because the wording
  changed ("debug log" instead of "logging/observable") — a reminder that
  code-keyword grading is brittle for open-ended findings and real cases need
  human labels or a calibrated judge.
- `hygiene-real-flush-barrier-prefold` (PR #568, 7 commits): the labelled
  follow-up-fold defect was found, plus 6 additional findings that look
  plausible on inspection (fixes for regressions introduced earlier in the
  series, unrelated behavior buried in a feature commit, a message describing
  another commit's change, a build comment belonging to another commit). The
  pre-tidy series evidently had more history defects than the one proved by
  the next backup; these need maintainer confirmation before being labelled.

Caveats: the synthetic case set is small and was edited alongside the prompt;
these numbers are regression baselines, not independent validation. A separate
holdout and real labelled cases are needed before trusting the scores.

## 2026-12-23 — reviewer design-feedback baseline (PR #472)

Revived the old offline review eval for one PR to get a first design-feedback
number. PR #472 has 14 maintainer top-level review comments (from "why do we
need the type variables resolved now?" to "these boolean parameters are
heinous"); the eval classified them as gold findings (13 reachable after the
guard). A fresh review generated with the current `reviewer.md` produced 7
comments in 362s; the matcher matched **0 of 13**.

The generated comments were about correctness edge cases, duplicate code,
test coverage, and terminology; they did not raise the maintainer's recurring
design themes (defensive ternaries, unnecessary boolean parameters, naming and
javadoc questions). Caveat: the gold comments were made across many review
anchors on PR #472 while this run reviewed one stale packet state (the old
eval's packet was cleaned up after the run), so the exact 0/13 mixes a real
prompt gap with a round-matching confound. The next design-eval iteration must
freeze each case at the state its gold comments were written against, and
preferably port the task to Inspect.

Also fixed the stale `opencode run --dir` usage in the old eval and matcher so
they work with the current CLI (pass the worktree as `cwd`).

## 2026-12-23 — frozen design-feedback baseline (PRs #435, #472, #497)

Replaced the confounded single-packet run with per-anchor frozen cases
(`review_eval.py`, `build_review_case.py`): snapshot contains only comments
before the earliest gold comment on the anchor, and gold is the maintainer's
top-level comments on that anchor. Current `reviewer.md`, 1 epoch, agent
`deepseek/deepseek-flash`:

| case | gold | recall | comments |
|---|---:|---:|---:|
| PR #435 at 3c6d80f74 | 12 (later curated to 10) | 0.000 | 14 |
| PR #472 at e417a6799 | 5 | 0.200 (1 matched) | 9 |
| PR #497 at a06ec99ee | 9 | 0.111 (1 matched) | 6 |

Mean recall 0.104, mean comment count 9.67. The two matches were on design
naming/type confusion questions; the style/craft comments (switches, unused
variables, static imports, layout, defensive ternaries, redundant comments)
were not raised. Recalls use the old semantic matcher; it has not been
calibrated for design findings, so treat these as directional baselines.

Later curation dropped one praise comment and one context-only "Ditto." from
PR #435 (12 -> 10 gold) and one context-only "What happened to all this?" from
PR #497 (9 -> 8), which changes the baseline numbers to 0/10, 1/5, 1/8 (mean
0.108).

## 2026-12-23 — reviewer prompt candidates (rejected) and a dedicated craft pass

- **Candidate v1** (add clarity-and-craft priority with examples): dev recall
  ~0.108 (same as curated baseline) after removing a false match; comments
  9.67. No gain.
- **Candidate v2** (mandatory per-file craft pass; defensive code guilty until
  proven otherwise): dev recall 0.133 (PR #435 2/10, PR #472 1/5, PR #497 0/8)
  with comments 12.33 (up from 9.67). On the PR #568 holdout it scored 0/8 with
  9 comments, versus baseline 0/8 with 3 comments. It did not clear the holdout
  bar (no recall gain, more volume), so it was not promoted to `reviewer.md`.
- **Dedicated craft prompt** (`reviewer-craft.md`, separate pass focused only on
  clarity/craft, no correctness hunting): dev recall 0.150 (PR #435 2/10,
  PR #472 0/5, PR #497 2/8) with 8.67 comments. It produced concrete findings
  like instanceof-with-pattern-switch, static/qualified imports, terminology
  inconsistencies and test cleanliness. PR #472's defensive-ternaries comments
  were still missed. On the PR #568 holdout it scored 0/8 recall with 8
  comments: the comments were genuine craft findings (unreachable branch
  question, misleading comment, duplicated flush logic, redundant throws,
  stale javadoc) but none matched the maintainer's eight javadoc-jargon
  comments on the FlushBarrier header. The next craft-prompt revision adds
  documentation prose as a first-class review target and a second PR #568
  holdout anchor is frozen for checking it.

## 2026-12-23 — craft prompt v2 (documentation as prose)

The revised craft prompt adds documentation/comments in the diff as
first-class prose to review. Dev cases: mean recall **0.358** (PR #435 3/10,
PR #472 2/5, PR #497 3/8) with 10.67 comments — up from 0.150 / 8.67 for v1
and 0.108 / 9.67 for the baseline reviewer. Matches include the defensive
ternaries/fallback questions on PR #472, naming/terminology and redundant
comments on PR #497, and switches/static imports/duplicated rendering on PR
#435.

On the untouched PR #568 holdout-2 anchor it scored 0/8 recall with 11
comments. The generated comments were substantive craft findings (unreachable
delete arm, a comment contradicting the code, `@Nullable` parameter whose
null condition is unstated, duplicate validation, redundant `throws`, missing
full stop) but none matched the maintainer's eight wording/jargon comments,
which target the exact prose of `FlushBarrier`/`PandoFormatDriver` docs.

Decision: keep `reviewer.md` unchanged; promote the craft prompt as a separate
`review-agent/review/craft-reviewer.md` pass (`craft_review_eval.py`,
`pr-design-review` skill) because the output quality is what the craft pass is
for, but treat exact-comment recall as a narrow, noisy metric until a calibrated
design-feedback judge or human labels exist. The holdout makes clear we cannot
claim generalisation on recall yet.

## 2026-12-23 — maintainer meta-review of the first [test review] round

The three craft-v2 reviews (PRs #435, #472, #497; 32 comments) were posted as
`[test review]` reviews anchored to their reviewed commits. Maintainer labels
(reactions + replies), stored in
`feedback/test-reviews-2026-12-23.json`:

- **28 accepted**, **1 accepted_with_correction** (PR #472: right diagnosis,
  but the suggested example was vaguer instead of more concrete), **3 unclear**
  (PR #435: two bootstrap-method comments the maintainer could not follow,
  and one `LogCapture` comment whose facts seemed not to line up), **0 wrong**.
- Reusable maintainer guidance from replies: comments should stand alone in
  plain words; prefer "Perhaps…"/"Could we…" over prescriptive fixes; prefer
  an assertion over silently removing an impossible-state guard; enforce
  invariants in record constructors; avoid assuming the reviewer knows that
  docs are deliberately happy-path.

Revised `craft-reviewer.md` accordingly (stand-alone comment rule, voice/tone
section, assertion guidance). Craft eval v3 then ran on the three dev cases:

| case | gold | v3 recall | comments (ranges used) |
|---|---:|---:|---:|
| PR #435 | 10 | 0.400 (4/10) | 16 (7) |
| PR #472 | 5 | **1.000** (5/5) | 14 (8) |
| PR #497 | 8 | 0.375 (3/8) | 11 (3) |
| **mean** | | **0.592** | **13.67** |

All generated anchors, including the 18 multi-line ranges, fall inside a single
diff hunk in their snapshot; all three reviews generated `commit_id` from the
snapshot automatically. A second `[test review]` round with these v3 reviews
was posted on the same anchors (reviews 6483287723 / 6483288961 / 6483289969)
for optional UI review. Volume rose from 10.67 to 13.67 comments per review;
watch for noise as the prompt leans further toward raising small craft items.

## 2026-12-23 — round-2 meta-review and feedback harvest tooling

Round 2 was reviewed on GitHub: PR #435 12/16 👍 plus four substantive replies;
PR #472 11 accepted (10 👍 and one "Good") and three unlabeled because its
historical anchor (e417a6799) was behind the closed PR's head and the later
comments' cited lines no longer matched the UI; PR #497 10 accepted (8 👍 plus
two docs-caveat comments accepted by reply) and one conditional on whether an
external caller can really construct a misbehaving `HookRegistration`.

Across both rounds (73 comments in 6 test reviews): 61 accepted, 4
accepted_with_correction, 5 unclear, 3 unlabeled. `harvest_feedback.py` now
fetches test reviews, comments, reactions and replies from GitHub, merges
explicit `labels-overrides.json` curations, and writes the frozen snapshot
`feedback/test-reviews-2026-12-23.json`; it never infers labels from prose and
pulls line ranges from the PR-comments listing (the review-comments listing
omitted line numbers for comments anchored to an older commit).

Round-2 prompt lessons applied to `craft-reviewer.md`: prefer exhaustive
switches without a `default` branch, avoid double-negative conditionals, and
verify visibility/callers before claiming a public API allows misuse. Also
added the `--expect-head` guard to `post-review.py`: it defaults to the
review's `commit_id`, refuses with the actual head on mismatch, and requires
explicitly passing `--expect-head <actual>` to post a review of an older commit
intentionally.

## 2026-12-23 — design-feedback judge baseline (not yet calibrated)

`design_judge_eval.py` asks a judge model to predict the maintainer label
(`accepted`, `accepted_with_correction`, `unclear`, `rejected`) for each of the
70 labeled comments (3 unlabeled excluded). To avoid leakage, every comment is
judged with few-shot examples drawn only from the other five test reviews
(leave-one-review-out), with the full source file at the reviewed commit as
context. Two epochs, `deepseek/deepseek-flash`, 140 judgments:

- exact-label accuracy **0.807** (113/140), versus 0.871 for always predicting
  `accepted`;
- `accepted` vs `needs_attention` accuracy **0.807**;
- needs-attention recall **7/18 (39%)**, precision **7/23 (30%)**.

Label criterion note: the reactions in the snapshot are historical verified
reactions (👍 = checked and agreed; 👎 = rejected for disagreement, factual
error, or both), so the judge is being calibrated against verified acceptance.
Future reactions use the conditional `wanted_if_true` criterion and must be
evaluated separately.

## 2026-12-24 — conditional labels from old review comments

The maintainer meta-reviewed old `[review]` comments on 26 PRs, yielding 89
labels under the conditional standard: **70 accepted, 16 rejected, 2
accepted_with_correction, 1 unclear** (81 from post-cutoff reactions, 8
curated from explicit replies). Stored in
`feedback/old-review-feedback-2026-12-23.json`. The main pattern: old reviewer
comments that narrate verification, restate code, or offer pleasant
confirmation with no action for the author are rejected even when accurate.

`old_review_judge_eval.py` (leave-one-PR-out, 2 epochs) with the first 27
labels scored 0.648 accuracy before the actionability rule; after adding an
**actionability** rule to the judge prompt (no-action confirmation/narration/
praise -> `rejected`) it scored 0.722 accuracy with 92% needs-attention
recall. With 55 labels it scored 0.800 accuracy. With all 89 labels and the original
verified-criterion judge prompt it scored ~0.70 accuracy with precision
~0.43–0.44: the judge was trying to verify factual claims even though these
labels are *wanted-if-true*. A separate **conditional judge prompt**
(`judges/wanted_if_true_judge.md`) tells it not to verify claims and to judge
only actionability, clarity, advice and tone. With that prompt the 89-label
result is **0.792 accuracy**, needs-attention recall **30/38 (78.9%)**,
precision **30/48 (62.5%)** — much better, and the user's diagnosis was right.
The judge is useful triage but not a final authority; the actionability rule
was also added to `craft-reviewer.md`.

## 2026-12-24 — uncertainty triage scan

The judge prompt now also returns a `confidence` (`high|medium|low`). All 251
still-unjudged old review comments were judged twice: the runs disagreed on 27
comments and 3 were low-confidence; allowing any predicted
`accepted_with_correction`/`unclear` yields 37 candidates for closer human
review, shown in a separate "Worth a closer look" section of the local
labeling page. Model predictions are hidden there so they do not bias the
maintainer's labels.

Prompt/context iterations: short context + all non-accepted examples 0.786;
full file 0.743; rebalanced examples + base-rate note 0.800 (2 epochs); avoiding
invented objections 0.807; window 10 lines 0.793; window 30 lines 0.750. The
judge still over-flags accepted comments and cannot reliably predict the
maintainer's "unclear" reactions. **Not trusted as a gate yet** — it needs more
labeled rounds or a different judge/rubric before replacing human meta-review.

## 2026-12-23 — full public-interaction survey and three more holdouts

Scanned all PRs touched by `prdoyle-agent` since 2026-08-01 (105 PRs): 3,570
comments; 933 maintainer top-level comments across 81 PRs; 446 `[review]`-
marked agent comments; 100 maintainer replies (2 `Question:`-prefixed);
explicit reactions sparse — 90 👍 and 1 👎 on 91 comments, in 27 PRs. (Our own
73 `[test review]` comments and reactions are excluded from those numbers.)
So reactions alone are thin and mostly from the old reviewer prompt, but the
top-level comments and replies are a large source of design-feedback gold and
stated preferences.

Three untouched holdout anchors were frozen from high-comment PRs:
PR #458 (`d3c2ba649`, 19 gold), PR #501 (`8b109b98b`, 12), PR #440
(`f5980fa10`, 8). Craft prompt v3 on them:

| case | gold | recall | comments (ranges) |
|---|---:|---:|---:|
| PR #458 | 19 | 0.053 (1/19) | 16 (9) |
| PR #501 | 12 | **0.833 (10/12)** | 19 (12) |
| PR #440 | 8 | 0.375 (3/8) | 7 (1) |

Mean recall **0.420**, 14.0 comments per review; all generated ranges are within
single diff hunks. Together with the earlier holdouts this is mixed but real
generalisation on some PRs (PR #501 strongly), while some anchors (PR #458,
PR #568) remain far off. Comments are still somewhat over-produced (14–19);
monitor precision/noise.

Two more dev anchors were added from the survey: PR #512 (`2d5afd0d7`, 5 gold)
and PR #510 (`4b80073f6`, 7 raw comments curated to 4 actionable). Craft v3
scored **0/5** (11 comments) and **0/4** (7 comments) on them — the generated
comments looked substantively reasonable (e.g. misleading comments, unused
variable, repeated traversal, missing `apiNote`/exception explanation), but
did not match those anchors' specific gold points. Dev mean across the five
cases is now 0.355. This reinforces that exact-comment recall is a narrow
proxy for design feedback quality; the notes from the legacy replies are in
`feedback/legacy-interaction-notes.md`.

Re-running craft v3 on the two PR #568 holdout anchors still scored 0/8 on
both (9 comments each): the prompt's more accurate style/ranges do not make it
match those particular javadoc-jargon comments. Holdout view overall: strong
on PR #501 (0.833), modest on #440 (0.375), weak on #458 (0.053) and #568
(both 0).
- A craft-prompt run failed mid-flight with
  `provider.transport: ECONNRESET` after the laptop slept and caffeinate
  expired; rerunning with long-lived caffeinate succeeded. The harness surfaced
  the failure as a task error rather than a score.
