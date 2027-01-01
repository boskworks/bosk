# Bosk Project

## Overview

A Java library for state management in distributed systems.
Aims to reduce the behaviour gap between local development and production.

- **Build tool**: Gradle wrapper
- **Java version**: Latest for test code; latest LTS for published libraries
- **Published to**: Maven Central
- **Testing**: JUnit 5, Testcontainers, JMH, GitHub actions for CI
- **Logging**: SLF4J. Tests use Logback
- **Persistence and replication**: MongoDB (primary), SQL (experimental)

## Temp files (read this first)

Never write scratch files, logs, or downloads to `/tmp` or the workspace root. Create a
session-specific directory once at the start of every session and keep ALL scratch artifacts inside it:

- Base: `$TMPDIR/opencode`
- Per session: `$TMPDIR/opencode/ses-<shortid>/`

Do not write scratch files directly into the shared base dir or the workspace. If a long-running background
job must survive past the session, log it inside the session dir but point it at the real destination, and
record the PID + log path in your reply.

## Design grounding

Before writing or reviewing substantial code in a module, ground yourself in its design principles. Start
with the user's guide (`USERS.md`, in particular `docs/USERS.md`); it is the best overview of how the
library is meant to work. Then read what applies to the module in question: the relevant README sections,
its `DEVELOPERS.md` where present, the `package-info.java` javadocs of the core packages, and the
foundational types it builds on (Bosk, BoskDriver, ReadSession, Reference).

## Project Structure

Subprojects starting with `bosk-` are published libraries that contain their own `README.md` files briefly explaining what they are.
`boson` is also a published library.
`lib-testing` is not published.
`example-hello` is an example Spring Boot application referenced in documentation and javadocs.

## Common Commands

The usual Gradle commands, plus:

```bash
./gradlew spotlessApply  # Apply code formatting
```

- **Per-commit check command:** `./gradlew spotlessCheck test`. Every commit in a final
  series should pass it. If budget requires a narrower scope (for example, compiling and
  testing only the affected modules), report which scope you ran.
- **Testcontainers tests**: Requires Docker Desktop to be running (used by bosk-mongo, bosk-sql, etc.). Do not configure a remote Docker host. If Docker isn't running, the agent should ask the user to start it.
- Agents have trouble using PowerShell; use cmd instead.

## Architecture concepts

- **State Tree**: Immutable user-supplied in-memory tree structure composed mostly of records
- **ReadSession**: Coarse-grained snapshot-at-start semantics (e.g. one per HTTP request)
- **Drivers**: Pluggable layers for processing state updates; drivers form a _stack_, or chain, with updates passed along from one to the next until they reach the in-memory state tree
- **Hooks**: Callbacks for state change notifications
- **References**: Type-safe "pointers" into the state tree

## Key Classes/APIs

- `Bosk<R>` - Main class managing the state tree with root node of type R
- `BoskDriver` - Interface for state modifications
- `ReadSession` - Thread-local immutable snapshot of state
- `Reference<T>` - Type-safe accessor for a value of type T in the tree

## Coding patterns

### General
- We take warnings seriously. If a build issues a warning, it should be fixed at the earliest convenience.
- To the extent possible, we separate complex logic from side effects to facilitate unit testing.
- When something can't always work, we prefer it _never_ to work rather than _sometimes_ to work.
  - The overarching goal of Bosk is to reduce the behaviour gap between local development and production. If your code works, you probably did things right.
- We don't write defensive code for situations that can't happen. A fallback for an impossible
  condition tells the reader the condition is possible, so they question their understanding of the
  code and waste time working out how it could arise. Rely on the invariant instead, and if a reader
  might doubt it, say so in a comment or assert it.
- A value's runtime `Class` is erased, but its declared `Type` is not. When you need a value's type
  arguments, such as to deserialize JSON or reflect over its type, get them from the declared `Type`
  rather than `value.getClass()`. For a bosk node, that is its `Reference`'s `targetType()`.
  Runtime-class handling silently drops type arguments, and because it only misbehaves for generic
  types, the mistake is easy to miss.

### Naming

- Underscores are used rarely:
  - Test methods, like `scenario_expectation`.
  - When the literal name of another identifier is used in our identifier, use underscores to delimit the quoted identifier;
    for example, `generate_someMethod` generates a method called `someMethod`.
  - Other situations where documented; for example, boson uses leading underscores to distinguish methods that
    _do_ something from methods that _emit code to do something_.

### Code ordering
- Generally, in a class, instance fields come first, followed by shared mutable state (i.e. static fields, even if the reference is final), then constructors, then methods in use-before-declaration order
- Internal constants (static final) and the logger go at the bottom

### Formatting

- Tabs for indentation, except in formats like Markdown and YAML where tabs and spaces are not equivalent.
- No wildcard imports.
- Prefer a static import, unless the name is meaningless without its class (like `Identifier.from`), in which case keep it qualified.
- Always use curly braces for conditionals and loops.
  - Conditional guarded statements should be on their own line to facilitate breakpoints
- Prefer if-then-else over early returns (to make subsequent refactoring easier) except in specific situations:
  - If there's an especially simple case, like errors or "already computed" one-liner cases, those can return early to avoid mixing with complex logic
- Documentation and comments should compose proper sentences with normal words and punctuation,
  rather than gluing together sentence fragments with em dashes.
- When wrapping text whose rendered form ignores newlines (Markdown, javadocs, raw HTML, and commit messages),
  prefer to break at phrase and sentence boundaries rather than at a fixed column,
  accepting somewhat shorter or longer lines to land on a boundary,
  so that editing or rearranging one part doesn't force a reflow of the rest
  and diffs stay small.
  Don't, though, produce inordinately short or long lines.

### Modules

We use the Java Platform Module System (JPMS) with `module-info.java` in published subprojects.
The module names follow the same conventions as package names.

### Exceptions

Consider `RuntimeException` to be abstract and throw the appropriate subtype:
often `IllegalStateException` but consider whether others are more appropriate.

Exception messages are not part of a component's contract,
so a refactoring commit may adjust their wording along with the API it describes.

We use checked exceptions to help avoid bugs, except where they'd place undue burden on the user.
Our internal exceptions are usually checked so the compiler can ensure we handle them.
Also, some methods (like `BoskDriver.initialState`) throw checked exceptions
because those methods are typically called in initialization code that is invoked by a dependency injection framework,
where `throws` clauses have no real downside.

We put exceptions for a module into a sub-package that ends with `.exceptions`
so they don't clutter up other packages.

When declaring `throws` on a method, use the specific exception type(s) when they are available,
not a broader superclass like `Exception`. If a called API itself declares `Exception`, propagating
that declaration (including in a test method) is fine.

When a method's checked exceptions are expressed as generic type parameters (e.g. `throws X, Y`),
javac won't allow a dedicated `catch` clause for a specific checked exception such as `InterruptedException`,
because it can't prove the type parameter could be that exception.
The workaround (catch a broader type and test with `instanceof`) is straightforward;
just be sure to add a brief comment explaining the situation.

Don't delete unused constructors of Exception subclasses.
We typically provide a suite of constructors so future maintainers won't need to wonder if they're
breaking some implicit design rule by adding a new exception that wasn't there before.

### Log messages

A log message, especially at warning or error level, should describe a single, specific failure mode.
Never mix two possibilities, as in "user name not specified or invalid":
work out which one actually happened and say so,
so the reader can tell what went wrong and what to look for.

An empty code block should contain a debug log rather than a comment explaining why it is empty,
or nothing at all.
The log records that the branch was taken, and its message can explain why,
so the reader learns both from the same place.

Log output at debug level and above is bounded:
don't log a collection, a document, or any other value whose size grows with the data.
Log a count instead.
Trace-level messages can be as verbose as you like.
It is fine to commit a trace call commented out if leaving it active would carry a measurable cost,
especially on a hot path;
keep the `isTraceEnabled()` guard inside the comment so re-enabling it does not evaluate the expensive arguments.

### Comments

A comment should describe the code it is attached to.
It can refer to other code's contract,
but not to its implementation details,
which can change without the comment being updated.

### Javadocs

We use javadocs extensively, including in `module-info.java` and `package-info.java` files.
Avoid documenting words using themselves, like `@param settings  the settings`;
instead, consider someone who has seen the name but still has a question,
and try to answer that question in the javadocs.

Javadocs contain most of the info.
They focus on conveying design principles, navigating concepts in a hierarchical manner (module, package, class, method),
and giving practical usage advice and best practices.
They are concise but complete; do not assume the reader has access to the README.md file.
Put less formal things, like references to the `example-hello` project, in the README.md file instead.

### Lombok

We use Lombok sparingly. Most of its features are disabled in lombok.config.

### Wrangler interfaces

Wrangler interfaces (e.g. `OneMemberWrangler`, `MemberWrangler`, `Gatherer`) must have **more than one abstract method**. Single-method (SAM) wranglers would allow lambda usage, but lambdas don't preserve generic type parameters at runtime, breaking the reflection-based `DataType.of(wrangler.getClass())` type extraction used in factory methods. Always make wranglers multi-method to force anonymous-class instantiation.

### Commits

These are the repository's commit conventions for shaping and tidying a branch.

- Commits in a PR should ideally be rebased and massaged to follow these guidelines prior to committing, to give a clean history:

- A PR is just a request to merge a body of work; it doesn't need a single theme, and work done at the same time can go in one PR. What matters is that each commit is a small, self-contained logical change.

- **While a human is actively reviewing the PR:** respond to review comments with new commits, one per logical change, and leave the existing commits alone. Don't squash review fixes into the commits that introduced the bugs, and don't rebase the branch, until the maintainer says it's time to tidy up the history.
- **When the maintainer has asked for a clean commit sequence, or the review is being run by an automated PR review loop:** fixes may be amended, reordered, or rebased into the logical commits they belong to and force-pushed with lease instead. Reply to each thread with the new head or commit and what changed.

- Each **logical change** gets its own commit: one commit per bug fix (fix + test), one per refactoring, one per feature.
- Preparatory refactoring commits should start their summary with `Refactor: `, which is reserved for pure code rearrangements: a refactoring must never change behaviour. If a commit changes behaviour, even as a step toward the goal, it is a feature or a bug fix, not a refactor.
- Fixes for pre-existing bugs can start their summary with `Fix: `.
- Commits that only change comments, javadocs, or documentation should start their summary with `Docs: `.
- Tests belong in the same commit as the code that motivated them (not in a separate "Tests" commit).
- The commit that introduces a new feature should also introduce at least one real use of it, so the commit is self-contained and testable. Don't land an API in one commit and its first caller in another. The exception to this rule is a facility that is clearly generally useful on its own, such as a general-purpose utility, which needs no motivating caller.
- Commits should be in this overall order:
  1. Fixes for existing bugs (including new tests for those bugs)
  2. Refactoring to make subsequent work easier
  3. The newly added functionality
- **Arrange commits in dependency order**: no commit references anything that appears in a future commit.
- If a commit introduces a bug and a later commit fixes it, squash the fix into the commit that introduced the bug, so the history reads as if the code was correct from the start.
- Mechanical refactorings (eg. using an IDE) should be in their own commit describing what they do in enough detail that they could be repeated if necessary.
- Each commit should have correct spotless formatting.
- Each commit should pass all tests unless it's marked as WIP or is explicitly doing test-driven development.
- A single-line summary is enough when it already says what changed and why; don't add a body just to restate it. Use the body for motivation, scope, or consequences that the summary cannot fit.
- For multi-line commit messages, the first line (the summary) should end with a period.
- Single-line commit messages should not end with a period.

### Pull request descriptions

These are the repository's PR description conventions.

- Write PR descriptions in plain, informal language. Say what the change is and why, and which modules it touches; don't restate what's obvious from the diff. Use section headings when they help a reader navigate a long description, but don't include boilerplate sections that may not apply, like a "Test plan", just because PRs often have them.
- Don't list the commits in the description: readers can browse the commits themselves.
- For bug fixes, describe the motivating bug and its mechanism so reviewers can see the "why", not just the "what" in the diff.
- If you refer to other work (an issue, PR, commit, or earlier investigation), link to it instead of alluding to it by name.
- Avoid the noun "flake" when describing a test failure. Say what failed and why; the word suggests randomness and hides the real cause.

## Test Coding Patterns

- Don't try to test every combination of behaviours: any nontrivial system has a combinatorial
  explosion of them. Design components to be orthogonal, test each exhaustively in isolation, and
  test the composition on a small set of cases; the untested combinations are then covered by
  inference. This is only sound if the components really are orthogonal, which takes deliberate
  design, not accident.
- Tests use JUnit 5
- For parameterizing test methods, use the `@InjectedTest` annotation: `bosk-junit/src/main/java/works/bosk/junit/InjectedTest.java`
- Tests for subprojects that integrate with external technologies like databases use Testcontainers to run those technologies, not mocks
- Subclasses of `DriverConformanceTest` in `bosk-testing` verify driver implementations; all drivers ought to pass these tests
  - Use `SharedDriverConformanceTest` for drivers that do replication between bosks
- Aim for readability in test code.
  - A good test does not merely fail if something goes wrong: it also serves to document examples of intended usage.
    Write tests that *demonstrate* the intended usage, not just exercise code paths.
    - Names given to test artifacts (classes, fields, methods etc.) should guide the reader to the correct generalization, rather than suggesting real-world meaning.
      - Good: `String field1`, `int field2`: convey that this test is expected to work on any field
      - Good: Country/City: concept that is clearly from another domain, clearly conveys a whole/part relationship, if that's what the test is demonstrating
      - Bad: `String name`, `int version`: might be framework concepts or meaningful domain properties; generalization is unclear.
      - Good: bosk jargon used in the right context, like "reference", "driver", "path".
      - Bad: Bosk jargon used outside its Bosk meaning.
      - Good: names that convey the relationship between the artifacts (`Catalog<T> parts`, `TaggedUnion<X> value`).
    - Things that are the same should look the same; things that are different should look different.
      - Example: `field1`, `field2` suggests the test treats these fields the same way
      - Example: `date`, `name` suggests the test might treat dates and names differently
    - Test values should be transparently arbitrary. `Identifier.from("w1")` is better than `Identifier.from("alice")`
      because `w1` makes no claim about what it is beyond "widget ID 1".
  - With few exceptions, tests should use `assertEquals` rather than complex Hamcrest matchers; the latter is taken as an indication that the API being tested is too complicated
  - Mocks are avoided not because they're inherently bad, but because our components should be designed in a way that doesn't need them, since we favour immutable components and data structures
- Tests should be parallelizable, and they should be self-contained in that a failing test can be re-run on its own
- Tests should not emit logs unless something unexpected occurs,
  including logs the test deliberately provokes.
  When a test checks that an expected log occurs, suppress it for the duration of the test:
  - Use `BoskLogFilter` for expected logs that a bosk emits from its own threads.
  - Use `@SuppressLogs` for expected logs emitted by the thread running the test.
- "Meta-tests" verify that a test is working correctly, like `bosk-testing/src/test/java/works/bosk/testing/drivers/ConformanceMetaTest.java`
- Tests should be deterministic, and they should not rely on timing.
  - Use proper synchronization, such as latches, gates, listeners, or observable state changes, to wait for expected behavior.
    Timeouts on waits are hang guards, not the coordination mechanism.
  - Do not use sleeps, polling loops, or backoff delays to wait for an operation to finish or for a race window to pass.
    To assert that something did not happen, use an observable fence, such as a later event or operation, and assert the absence of the unexpected behavior before that fence.
  - Real-time waits are appropriate only when timeout behavior itself is under test, such as a socket read timeout.
  - Where components have timeout settings, use only very short or very long settings appropriate to the test: a short setting when the test exercises a situation in which the time interval expires, and a long setting when it expects operations to proceed without timing out.
  - Test probes may observe or pause operations and coordinate real behavior, but they should not replace the real component behavior the test is meant to verify; for a database driver, tests should exercise a real database.
- Prefer building the entire expected data structure and using `assertEquals` over checking individual fields one-by-one. Tests with per-field assertions get stale when the object acquires new fields.
- Assertion message strings should state what was expected (e.g. `"Set must have the new item"`), not describe the error (e.g. `"Set does not contain the new item"`).

## Hints

### Testing

- Use gradle's `--fail-fast` option to save time
- When developing a bug fix, write the test first and verify it fails against the unfixed code. Then apply the fix and confirm the test passes. This ensures the test would actually catch the bug.
- Trust Gradle's up-to-date checks. Don't pass `--rerun` or `--rerun-tasks` by default; use `--rerun` only when chasing a failure that might be intermittent.
- Java assertions (-ea) are enabled for tests
- Do not dismiss test failures as "pre-existing". We must fix all failures. Pre-existing failures can be deferred until after the main work, but we must ultimately fix them.

### Miscellaneous

- Keep entries in `gradle/libs.versions.toml` alphabetized within each section.
- Alert the user to leftover branches that may be stale; it's valuable. But first fetch the relevant
  remote and confirm the branch isn't already merged into `upstream/main` (e.g. `git branch --no-merged upstream/main`).
  Feel free to `git fetch` any remote.

## Notes

- We use spotbugs for shipped code
- Published to Maven Central via GitHub actions, by creating a new release in GitHub
- We use GitHub Dependabot to keep dependencies up to date
- We separate setup from execution. Prefer designs where work is described once (at construction/configuration time) and executed many times efficiently.
  - `Reference` is an example: path parsing and validation happen once when the `Reference` is built, and then reads are fast.
    Apply this pattern when designing new abstractions — avoid doing expensive setup work inside hot paths.
- Each published subproject may have its own developer documentation (e.g. [bosk-mongo/DEVELOPERS.md](bosk-mongo/DEVELOPERS.md))
  - Changes to those subprojects should first consult that documentation for further guidance, and even update it if necessary
- Bosk treats reads and writes very differently
  - Some other projects perceive a symmetry between these two operations
  - The bosk philosophy is that they have nothing in common and are handled by entirely separate mechanisms. (This is almost a corollary of representing data with immutable structures.)
- Prefer failure modes that recover unattended. Bosk aims to be self-repairing over time: if a
  temporary problem resolves itself, Bosk should recover on its own, without an operator or a restart.
  When a design can either fail permanently or degrade and recover, prefer the latter.
  - Hook delivery degrades into overload mode and catches up rather than failing updates that
    would leave a server permanently behind its latest state.
  - `bosk-mongo` recovers when a database that was damaged is repaired.
- Jackson serialization and deserialization are not symmetric, and assuming otherwise causes bugs.
  Serialization is value-driven: Jackson derives each value's serializer from the value itself, so
  serialize values directly rather than setting a declared write type, which can resolve a type
  variable to `Object` and write a generic record as an empty object. Deserialization is
  type-driven: it is parsing, and the declared datatypes describe the grammar. Main code may not
  call `writerFor` or `ObjectWriter.forType`; the build forbids them.
- Even when the bosk state is persisted (say, in MongoDB), the in-memory state tree is a _replica_, not a cache, and is always available.
- Avoid caches. A cache makes performance depend on workload shape, reuse, and tuning:
  it can look good in a benchmark while hitting capacity limits or cascading failures when production load changes.
  Prefer designs whose steady-state cost is fast and bounded by construction,
  such as memoizing deterministic results of pure computations or precomputing values when immutable objects are built.
  Reserve the word "cache" for actual caches with this workload-dependent character.
- Prefer `if (x) { ... } else { ... }` over `if (!x) { ... } else { ... }` to avoid the double-negative `else` branch.
