---
name: pr-shape
description: Shape a finished branch into the commit sequence the maintainer expects. Loop between arranging history (peeling off preparatory refactors) and improving the solution, verify every commit mechanically, then obtain an independent commit-hygiene review. Use before opening or updating a PR for review, or when asked to tidy, rebase, or finalize a branch.
---
Turn a branch where the work was done into a clean body of work. The coding
agent may have cooked freely (tests first, code to pass them, messy history);
your job is to leave a branch whose commits are each one logical change, in
dependency order, passing the checks, with the main changes made as simple as
arranging them exposes.

Arranging history is also a review technique: separating a preparatory
refactor from the change that needs it shows what the change really is and
often reveals a simpler solution. So improving the code and arranging the
commits form one loop, not two phases.

## Ground rules

- Work only in the dedicated worktree you were given. If it has uncommitted
  changes, stop and ask rather than discarding them.
- Never push, fetch, pull, or otherwise touch a remote.
- Before rewriting anything, create a backup ref at the current head:
  `git branch backup/<sanitized-branch>-pre-shape-<epoch> <head>` (sanitize `/`
  to `-`). Record the starting head and its tree:
  `git rev-parse <head>` and `git rev-parse <head>^{tree}` — that tree is the
  **accepted tree** until you deliberately improve the code.
- An **arrange** step only moves history and must leave the tree identical to
  the accepted tree. An **improve** step changes code deliberately and
  establishes a new accepted tree. Keep those two kinds of step distinct.
- The final series must be made of commits that each pass the checks. No WIP or
  red/green TDD commits in the final series.
- Read the Commits and Pull request descriptions sections of `CLAUDE.md` before
  deciding boundaries or messages; the repository's conventions govern.

## Inputs

You need the worktree, the branch head, and the base it will land on (usually
the merge base with the main branch, e.g. `git merge-base main HEAD`). Also
know what the PR is for: take it from the PR description or the request; if
neither exists, infer it from the branch's diff and say so in your report.

Useful commands (put working files under `review-agent/data/shaping/<branch>/`,
which is gitignored):

- Series dump: `python3 review-agent/history/series_dump.py -C <worktree> <base> <head> --format text -o <dump>`
- Mechanical verification:
  `python3 review-agent/history/verify_series.py -C <worktree> <base> <head> --expect-tree <accepted-tree> --check "<check command>" --json <report>`
  Run the repository's checks per commit. For bosk use
  `./gradlew spotlessCheck test` when the budget allows; if you used a narrower
  scope (for example compiling and testing only the affected modules), say so
  in the report. `--skip-build-checks` is for quick history-only inspection,
  never for the final verification.
- For history surgery use ordinary git (interactive rebase, `git reset --soft`,
  commit surgery). Leave no stray worktrees or temporary branches behind except
  the backup ref.

## The loop

1. **Survey.** Dump the current series and read the full diff base..head. Read
   `CLAUDE.md` and the relevant module docs. Name the logical changes the PR
   contains: existing-bug fixes, preparatory refactorings, the new behavior,
   docs and tests.
2. **Draft a commit plan** (a working file that will be redrawn): an ordered
   list of commits, each with its kind (`Fix:`, `Refactor:`, or feature),
   summary, purpose, and the files/hunks or intended change it contains. Order
   per `CLAUDE.md`: fixes for existing bugs first (with their tests), then
   refactorings that make the following work easier, then the new
   functionality. Tests travel with the code that motivated them. The feature
   commit includes at least one real use of what it adds (a general-purpose
   utility is the documented exception). No commit refers to anything that
   first appears in a later commit.
3. **Arrange.** Rebuild commits from the base to match the plan. Peel pure
   rearrangements into `Refactor:` commits (behavior must not change). Move
   hunks to the commit they belong to; squash a fix into the commit that
   introduced the bug; remove cancelled churn. Do not change the final code in
   this step.
4. **Verify.** Run `verify_series.py --expect-tree <accepted-tree> --check ...`
   after each arrange pass. Fix every problem it reports before moving on.
5. **Notice.** Read the arranged series as a reviewer would. With the prep
   refactors peeled away, is the main commit simpler than before? Is there
   duplicated code, an extraction that wants to exist, a name that now reads
   wrong, dead code from an abandoned approach, a stale doc, a test that sits
   at the wrong level? Ask the question the maintainer would ask.
6. **Improve.** Make the concrete improvements the previous step found. Decide
   where each belongs: a pure refactoring joins a preparatory `Refactor:`
   commit; a behavior change joins the feature or fix commit that owns it.
   Update the accepted tree, and note in your report the tree change and why.
7. **Repeat from step 2** until a full pass produces no further improvement and
   no further hunk movement. A pass that only moves history must end with the
   same accepted tree.
8. **Hygiene review.** Have the branch reviewed by the `commit-hygiene` skill
   in a fresh context (a new session or a subagent): give it only the worktree,
   base, head, and the dump path — not this plan or the conversation. It returns
   a findings JSON. Address every finding: adjust the series, re-run
   `verify_series.py`, and have it re-reviewed until the review is clean.
   Re-run the full verification after the last change.
9. **Report.** Summarize for the maintainer:
   - backup ref name, base/head SHAs, accepted tree SHA and whether it changed;
   - the final commit list (one line per commit: SHA and summary);
   - verification result, including the exact check command, its scope, and
     duration;
   - the hygiene review result (findings count, what was changed);
   - design questions or improvements you considered but left for the
     maintainer, if any;
   - confirmation that nothing was pushed and the worktree is clean.

## Don't

- Don't leave a commit that fails the checks, or mark the final series WIP.
- Don't hide a behavior change in a `Refactor:` commit, and don't leave a fix
  for a bug introduced earlier in the series in a later commit.
- Don't split changes so finely that a commit stops being a logical change.
- Don't lose the accepted tree's behavior: any code change in an improve step
  is deliberate, tested, and reported.
- Don't rewrite commits after the hygiene review without re-running verification
  and the hygiene review again.
