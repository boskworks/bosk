# Labeling review comments

Meta-review labels answer two separate questions. Keep them separate; do not
merge values from different criteria into one score.

## Two reaction standards (do not pool them)

The boundary is recorded as `verified_reactions_before` in each harvested
snapshot (currently `2026-12-23T22:11:13Z`). `harvest_feedback.py` reads each
reaction's own `created_at` and sets the entry's `reaction_semantics` to
`verified` if the reaction predates the boundary and `conditional` otherwise;
curation overrides can set it explicitly for verdicts made from replies.

**Historical reactions (before that instant)** were given under the stricter
standard:

- **👍** means the maintainer verified the comment and agreed with it
  (accepted, verified true).
- **👎** means the maintainer rejected it — because they disagreed, because it
  was factually wrong, or both. A bare 👎 does **not** by itself establish
  which of those it was; do not record `accuracy: wrong` from it alone.

**Future reactions** default to the conditional standard below, with explicit
`verified` / `wrong` replies on top. Evaluate and report the two criteria
separately; an old PR may mix verified and conditional entries.

## 1. Wantedness (future reaction, conditional on the comment's claims)

This is the default meaning of a reaction on a review comment:

- **👍** — if the comment's factual claims about the code are true, I agree with
  its point and would want it raised.
- **👎** — even if the claims are true, I would not want it (wrong or
  unhelpful advice, wrong tone, noise, etc.).
- **silence** — not judged.

👍 does **not** claim the facts were checked. A good suggestion resting on a
false premise can still be 👍 under this criterion, and that is useful signal
about the comment's substance and style.

## 2. Factual accuracy (explicit reply markers)

Only exact markers are interpreted by `harvest_feedback.py`
(`accuracy_from_replies`); free-text replies are qualitative notes, not
machine labels.

- **`verified`** — I checked the code; the comment's factual claims hold.
  Combines with either reaction: 👍 + `verified` = good and true; 👎 +
  `verified` = accurate but still unwanted.
- **`wrong`** (or `false premise`) — I checked; the claims do not hold.
- **`unclear`** — I cannot tell what the comment means (even conditionally).
- no marker — accuracy not checked.

## Stored fields

Use separate fields, for example:

```json
{
  "label": "accepted | accepted_with_correction | rejected | unclear | unlabeled",
  "accuracy": "verified | wrong | unclear | unchecked",
  "reaction_semantics": "verified | conditional | none",
  "note": "human reply or curation note"
}
```

`label` is the wantedness verdict (conditional by default); `accuracy` is the
separate explicit-marker axis. Report metrics per criterion. If a judge is
calibrated on conditional labels, say so; compare its predictions to
`verified` labels as a separate, deliberately labelled check rather than
blending the two classes.
