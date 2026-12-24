# Notes from the public interaction survey (2026-12-23)

Scope: all 105 PRs in `boskworks/bosk` created since 2026-08-01 with a comment
from `prdoyle-agent` (cached from GitHub, not committed). Excludes the 73
`[test review]` comments from the December calibration rounds.

Counts: 3,570 comments; 933 maintainer top-level comments across 81 PRs; 446
`[review]`-marked old agent comments; 100 maintainer replies to those comments;
explicit maintainer reactions sparse — 90 👍, 1 👎, 27 PRs with any reaction or
reply. Reactions are skewed toward old reviewer findings, not craft comments.

Recurring preferences visible in the replies (representative, not exhaustive):

- **Defensive programming:** impossible-state fallbacks are disliked; replace
  with assertions or check whether the state can actually occur. A guard for
  an impossible condition misleads the reader into thinking it can happen.
- **Control flow:** prefer if/then/else over early-return guard style unless
  the guard makes the method markedly simpler; avoid double negatives; keep
  switches exhaustive over sealed types (no `default`).
- **Documentation and comments:** plain English and the established terms
  ("make it sound like something a person would write"); lead with the
  important information; do not define a term in terms of itself; no circular
  wording; no history lessons; don't repeat javadocs in comments; explain
  unusual nullability and conditions; `@see` links where useful; whole
  sentences, not fragments.
- **Naming and terminology:** consistent across code, docs and tests; names
  should say what they mean and carry their preconditions ("grow from what?");
  avoid load-bearing jargon; test naming convention `situation_outcome`.
- **Tests:** prefer `assertEquals` on the complete expected structure over
  per-property checks; match existing test style; don't assert on exception
  messages unless the message is the contract; don't duplicate library
  configuration in a test; test changes need an explanation in the PR.
- **Design restraint:** no speculative plumbing for scenarios with no users;
  prefer the simple thing; be careful adding public API; assertions are
  usually better than silent fallbacks, but don't assert on untrusted input.

These notes informed the round-2 craft-prompt changes (exhaustive switches,
assertions over removal, double negatives) and are a seed for further prompt
rules or few-shot examples; the raw PR comments remain the source of truth.

Holdout probes: three untouched anchors from the survey — PR #458 (19 gold
comments), #501 (12), #440 (8) — scored craft-v3 recall 0.053 / 0.833 / 0.375
(mean 0.420, 14 comments per review), with all generated ranges valid.
