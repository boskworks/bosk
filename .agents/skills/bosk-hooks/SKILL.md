---
name: bosk-hooks
description: Conventions for writing Bosk hooks, References, and state-tree code.
---

# Writing Bosk hooks

## Registration

- Prefer the annotation-based registration mechanism: annotate hook methods with `@Hook("/path")` and
  call `bosk.registerHooks(this, MethodHandles.lookup())` during construction.
- Hook methods must not be `private` or `static`; package-private is fine.
- Hook registration runs the hook immediately for matching nodes that already exist. Treat that
  initial call as a normal event (for example, it is how a replica discovers what it owns at cold
  start).

## What a hook should do

- A hook should be small and non-blocking. enqueue an id, update a setpoint, or signal another
  thread; leave reconciliation, external I/O, sorting, or anything expensive to other threads.
- Hooks run one at a time, in order, on a hook thread. Do not add locks or synchronization to hook
  code: it cannot run concurrently with itself, and a lock hides that invariant.
- Do not do blocking network or database I/O in a hook; it blocks every hook on that replica.
- After enqueueing work, always re-check ownership and read the current state when the work runs,
  not when the hook fires.

## References

- Put references in a nested `Refs` interface, declared on one line each and sorted alphabetically.
- An unbound parameterized reference is not a concrete reference; name it with an `any` prefix
  (`anySetpoint`, `anyObservation`).
- A reference to a specific entity should take an `Identifier` parameter
  (`setpoint(Identifier id)`, `observation(Identifier id)`) rather than calling `then(id)` or
  `boundTo(id)` at every use.
- Prefer references built at construction time; do not parse paths on hot code paths.

## Collections and state

- `Catalog` is `Iterable` and has `stream()`, `idStream()`, and `ids()`. Avoid copying it with
  `asCollection()` or into a `List` just to iterate.
- Avoid `null` in state and APIs. Use `Optional` or a sealed interface with explicit subtypes.
- Put state-tree records in a `state` package, for example `works.bosk.example.control.state`.
- Prefer nouns for state concepts (`setpoints`, `observations`), not past-tense verbs
  (`desired`, `observed`).
- Write useful javadocs, including `{@link}` references. For a nontrivial component, document its
  contract (invariants, preconditions, postconditions) and enforce it with assertions.
