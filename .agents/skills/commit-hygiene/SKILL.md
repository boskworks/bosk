---
name: commit-hygiene
description: Review a branch's commit series with fresh eyes for misplaced hunks, wrong commit boundaries, and misleading commit messages. Use after a branch has been shaped and before it is pushed for review, or when asked to audit a commit series.
---
Review a commit series for whether each commit belongs where it is. This is an
independent check on the *series* as it stands: you did not write it and you do
not need to know the plan or conversation that produced it. You report
problems; the shaper fixes them.

## Inputs and ground rules

You are given a worktree, a base ref, and a head ref.

- Render the series first — read the whole thing before judging:
  `python3 review-agent/history/series_dump.py -C <worktree> <base> <head> --format text -o <dump>`
  The JSON form (`--format json`) is useful for exact SHAs and paths.
- Read the Commits section of `CLAUDE.md`; where the commit series touches a
  module whose `DEVELOPERS.md` states a design, read it too.
- The dump and the worktree are your whole input. Do not fetch, pull, check out
  anything from a remote, or read the PR's review thread. Do not run the build;
  `verify_series.py` checks mechanical rules (summary periods, empty commits,
  tree equality) — run it with `--skip-build-checks` if you want to see those,
  and do not repeat them as findings.
- Read enough of the files at the head commit to be sure a hunk is what you
  think it is. A finding must be about the code that is actually there.

## What to look for

A finding is a concrete misplacement or misdescription, not a matter of taste.
Check each commit as if it had to land on its own:

1. **Wrong commit.** Code that belongs elsewhere: a hunk used only by a later
   commit (forward reference); a fix for a bug introduced in an earlier commit
   of the series; a test in a different commit from the code it tests; an
   unrelated cleanup, rename, or drive-by fix; a change split across two
   commits when it is one logical change.
2. **Behavior outside its label.** A `Refactor:` commit that changes behavior
   (it must be a pure rearrangement); a bug fix or new behavior buried in a
   feature commit that deserves its own `Fix:` or feature commit; a feature
   commit that introduces an API without any real use in the same commit (a
   clearly general-purpose utility is the exception in `CLAUDE.md`).
   For every `Fix:` commit (or any commit fixing something), trace the bug
   back: did it exist before this series? If a commit in this series
   introduced it, the fix belongs squashed into that commit, not in a later
   one — even when the fix's summary reads like a legitimate `Fix:`.
3. **Wrong order or dependence.** A commit that depends on something introduced
   later (it would not build or make sense alone); a fix or prep refactor in the
   wrong position relative to the order the repo expects (existing-bug fixes
   first, then such refactors, then new functionality).
4. **Cancelled or churned code.** Lines introduced and then changed, removed, or
   reverted again later in the same series without the intermediate step being
   a meaningful part of the story — squash the correction into the commit that
   introduced it.
5. **Misleading message.** The summary or body does not describe what the
   commit actually does (including claiming a behavior change is a refactor);
   the summary names something different from the main change in the commit;
   the message describes other commits' work.
6. **Missing preparatory refactor.** Pure movement, extraction, or renaming is
   mixed into a commit with a behavior change so that the actual change is hard
   to see. Say exactly what to peel off and which commit should carry it.

## What not to report

- Mechanical rules already checked by `verify_series.py` (period conventions,
  empty commits, merge commits, tree equality, build/format status).
- Whether the code is good, whether a test is strong enough, naming taste, or
  whether the design is the right one — that is the PR reviewer's job.
- "This commit is big" or "could be split" without naming a specific misplaced
  piece and where it belongs.
- Praise, restatements of the diff, or padding. If the series is clean, say so
  by returning no findings.

## Output

Write a JSON document to the requested path:

```json
{
  "base": "<full base sha>",
  "head": "<full head sha>",
  "findings": [
    {
      "commit": "<full sha of the commit the finding is about>",
      "path": "relative/path/in/the/repo",
      "line": 42,
      "body": "One concrete finding, a few sentences at most: what is wrong, which commit/path it belongs with instead, and why it matters."
    }
  ]
}
```

- `path` and `line` are where the problematic code lives in that commit. For
  a finding about the commit as a whole (for example a misleading summary),
  use `path: null` and omit `line`.
- Anchor a finding to the commit whose code should change to resolve it (the
  commit that contains the misplaced or offending hunk), and name in the body
  the commit it belongs with instead. A hunk that sits in the wrong commit is
  reported against the commit where it sits now, not where it should go.
- One finding per distinct problem; do not repeat the same problem for every
  commit it touches.
- Return an empty `findings` array if there is nothing to report.

Then report the path you wrote and a one-line verdict (number of findings).
