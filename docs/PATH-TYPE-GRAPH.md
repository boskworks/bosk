# Path type graph and read-path refactoring

This note tracks the read-path and path-compilation rework prompted by the read latency benchmarks.
The goal is to keep setup-time work out of binding and reading.
`PathCompiler` no longer requires `Path` instances to be identical,
so interning is no longer needed for path compilation.
It remains necessary only because `Path` currently uses identity-based equality;
once structural `Path.equals`/`hashCode` are available,
mandatory interning can be removed along with its weak-reference bookkeeping and shared synchronization.

## Current model

- `Path` is a sequence of segments. Constructing one from a URL-encoded string is `Path.from`
  (or `Path.fromParameterized` when parameters are permitted).
- A memoized type descriptor graph is the parser/type-checker for paths.
  - `PathCompiler` memoizes `ClassDescriptor` instances per raw class in a `ClassValue`,
    alongside its `typeDescriptors` map keyed by parameterized `Type`.
  - `TypeDescriptor` is a vertex in the type descriptor graph:
    a sealed hierarchy describing the legal outgoing edges for a parameterized `Type`.
    Descriptors are immutable, and edges store target `Type` values, not descriptor references,
    so recursive schemas do not require cyclic object graphs.
  - `PathEdge` is a shared, immutable, position-independent edge descriptor.
    It carries the target type and fully parameterized path segment.
  - A path step is an edge at a position in the ordered edge list:
    `PathInfo` stores a `List<PathEdge>`, and the list index is the segment number.
    Like the instructions of a small linear intermediate representation,
    the position supplies the occurrence-specific information,
    so the same `PathEdge` descriptor can appear at multiple positions without a separate per-position wrapper.
  - Container and tagged-union types have their own edges;
    `StateTreeNode` records expose their record components; other classes are leaves.
  - Walking a `Path` through the graph produces a `PathInfo`: an immutable value type holding
    the resolved edges, target type, and fully parameterized segments.
    The fully parameterized segments replace concrete parameter values with parameter segments
    and disambiguate duplicate parameter names.
    A `PathInfo` can report whether the path is deletable.
    `PathInfo` equality is based on the source type and fully parameterized segments.
- `PathCompiler` memoizes compiled `Dereferencer` instances by `PathInfo`
  and retains them for the life of the compiler.
  `PathCompilation` generates its bytecode from the `PathInfo`'s resolved edges by switching on edge type;
  only a miss generates bytecode.
- References hold a `PathInfo` and compile their `Dereferencer` lazily on first use.
  Compilation is deferred so references that are never read avoid bytecode generation and class loading;
  the first read for a new `PathInfo` pays that setup cost instead.
  Binding a parameterized reference reuses the template's `PathInfo`
  and finds the memoized `Dereferencer` without re-analyzing the path.
- `PathCompiler` and the type descriptor layer have no weak `Path` maps or eviction policies.
  Input-path analysis is deterministic and done on demand;
  setup-time references from `buildReferences` pay the analysis and reflection cost during setup,
  while dereferencer compilation stays lazy.
  Reflection is bounded and lazy: descriptors are built the first time a path visits a type.
- Constructing a `Reference` from an arbitrary `Path` performs path analysis each time;
  only dereferencer compilation is memoized.
  The compiled-dereferencer memo is keyed by `PathInfo` rather than `Path` identity.

## Path sharing

- `RootReference`'s `ReferenceBuilder` interns declared `@ReferencePath` paths and their prefixes per Bosk.
  Repeated `buildReferences` calls reuse the same `Path` objects;
  the retained path graph is bounded by the number of distinct declared prefixes,
  not by the number of calls or bound references.
- Sharing the template's `Path` nodes before the first bound parameter remains a follow-up:
  `Path.boundBy` currently rebuilds the path through `then`, so bound paths rely on mandatory interning for that sharing.
  Once mandatory interning is removed and `boundBy` reuses the template prefix,
  equal bound paths will differ only from the first bound parameter onward:
  comparing them costs O(s) for a suffix of length s, or O(1) when the bound parameter is the last segment.
