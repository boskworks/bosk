## User's Guide

Check out the Table of Contents to help you find what you're looking for.
In particular, check out the [Recommendations](#recommendations) section.

### The Bosk Object

The `Bosk` object is a container for your application state tree.
If it helps, you can picture it as an `AtomicReference<MyStateTreeRoot>` that your application can access,
though it actually does several more things:
- it acts as a factory for `Reference` objects, via `RootReference`, which provide efficient access to specific nodes of your state tree,
- it provides stable thread-local state snapshots, via `ReadSession`,
- it provides a `BoskDriver` interface, through which you can modify the immutable state tree,
- it propagates telemetry information, via `BoskContext`, and
- it can execute _hook_ callback functions when part of the tree changes.

The `Bosk` object is typically a singleton.

#### Initialization

Initialization of the `Bosk` object happens during its constructor.
Perhaps this seems self-evident, but it means a lot happens during the constructor, including running user-supplied code, in order to establish the initial bosk state invariants.

There are two primary things that need initializing:
- The `BoskDriver`
- The state tree

##### Driver initialization

First, the driver is initialized by calling the `DriverFactory` function passed in to the bosk constructor.
The driver factory is an important bosk extension point that allows functionality to be customized.
Every `Bosk` object has a _local driver_, which applies updates directly to the in-memory state tree;
the `DriverFactory` allows this to be extended with additional functionality by stacking "decorator" layers on top of the local driver.

The `DriverFactory` function is invoked in the `Bosk` constructor as follows:

``` java
this.driver = driverFactory.build(boskInfo, localDriver);
```

...where `boskInfo` provides access to information about the `Bosk` object.

The return value of this function is stored, and can be retrieved later via `Bosk.driver()`
(though the actual object returned by this method could have additional layers stacked on top).

##### State tree initialization

The state tree (described below) is initialized by calling `driver.initialState`.
Drivers are free to choose how the initial state is computed: they can supply the initial state themselves, or they can delegate to a downstream driver.
For example, `MongoDriver` will load the initial state from the database if it's available, and if not, it will delegate to the downstream driver.

If all drivers choose to delegate to their downstream drivers, ultimately the `initialState` method of the bosk's local driver will be called.
This method calls the `Bosk` constructor's `DefaultStateFunction` parameter to compute the initial state tree.
The overall effect of this setup is that the `DefaultStateFunction` parameter is only used if the bosk's driver does not supply the initial state.

### The State Tree

Your application state takes the form of a tree of immutable node objects that you design.
The `Bosk` object keeps track of the root node, and the other nodes can be reached by traversing the tree from the root.

#### Paths and References
A node is identified by the sequence of path segments required to reach that node from the root node.
A path segment names a record component of the node at that point in the path;
computed getters and other methods are not addressable.
The segment sequence can be represented as a slash-delimited _path_ string;
for example, the path `"/a/b"` represents the node reached by calling `root.a().b()`.
All paths start with a slash.

##### Path objects

A `Path` object is a sequence of decoded path segments.
They can be created in three ways:
1. The `Path.from` method accepts a slash-delimited path string. The segments of the path must be URL-encoded.
2. The `Path.of` method accepts a sequence of segment strings. The segments are not URL-encoded.
3. The `Path.then` method extends a path with additional trailing segments, also not URL-encoded.

For example, the following three `Path` objects are equal:
- `Path.from("/media/films/Star%20Wars")`
- `Path.of("media", "films", "Star Wars")`
- `Path.of("media", "films").then("Star Wars")`

Percent-encoding follows RFC 3986: a space is `%20`, and a `+` in a path segment is a literal plus sign.

Paths are validated upon creation to make sure they are properly formatted;
otherwise, a `MalformedPathException` is thrown.

##### Reference objects

A `Reference` is a pointer to a node in the state tree for a particular bosk, identified by its path.

`Reference` is one of the most important classes in Bosk. It is used in two primary ways:

1. A `Reference` can be created by the application (typically during initialization) to indicate a particular node to access, either to read its current value or to submit an update.
2. A `Reference` can be stored in the state tree itself to point to another node in the tree. (A `Reference` node cannot point to another `Reference` node.)

Unlike `Path`, `Reference` is type-checked upon creation to make sure it refers to an object that _could_ exist.
It is valid for a reference to refer to an object that _does not currently_ exist
(such as an `Optional.empty()` or a nonexistent `Catalog` entry),
but attempting to create a reference to an object that _cannot_ exist
(such as a nonexistent field of an object) results in an `InvalidTypeException`.

Two `Reference` objects are considered equal if they have the same path and the same root type.
In particular, references from two different bosks can be equal,
despite their `value()` methods returning different objects.

#### Node types

##### `StateTreeNode` and `Entity`

`StateTreeNode` is a marker interface you use to indicate that your class can be stored in a bosk.
It has no functionality.

`Entity` is a `StateTreeNode` that has a method `id()` returning an `Identifier`.
This allows them to be stored in a `Catalog` (see below).

State tree node classes must be `record` types.
A node is considered to _contain_ its fields, creating a whole/part parent/child relationship between them.
Removing a node removes all its descendant nodes.
Diamond relationships, where two nodes have the same child, are not _prevented_, but they are also not _preserved_:
Bosk will interpret these as two different nodes and will make no effort to preserve their shared object identity.

To create a reference relationship instead of a containment relationship, use `Reference` or `Listing`.

##### `Catalog`

A `Catalog` is an immutable ordered set of `Entity` objects of a particular type.
A `Catalog` field establishes a one-to-many parent/child containment relationship between nodes.
The identity of each entry is established by `Entity.id()`.

Outside of a state tree, `Catalog` also doubles as a handy immutable collection data structure.
Entities can be added or removed by calling the `with` and `without` methods, respectively.
The `with` operation is an "upsert" operation that replaces an entry if one already exists with a matching ID; otherwise, it adds the new entry to the end.
The `without` operation removes the entry with a given ID, leaving the remaining objects in the same order; if there is no such entry, the operation has no effect.
These operations take O(log n) time.

Because `Catalog` objects _contain_ their entries, the entries can be retrieved or iterated without a `ReadSession`.

##### `Listing`

A `Listing` is an ordered set of references to nodes in a particular `Catalog` referred to as the listing's _domain_.
A `Listing` establishes a one-to-many reference relationship between nodes.

The `Listing` object does not contain its entries; rather, it references entries contained in the domain `Catalog` in the bosk.
This means you need a `ReadSession` to access the referenced objects themselves.

The domain of a `Listing` plays a role similar to a datatype: it indicates the set of possible values to which a `Listing` may refer.

Just as a `Reference` points to a node that may or may not exist,
the entities pointed to by a `Listing` may or may not exist within the domain catalog;
that is, an entry can be added to a `Listing` even if the corresponding `Catalog` entry does not exist.
In fact, the `Catalog` itself need not exist either,
and it's not uncommon for the `domain` of a `Listing` to be a `Phantom` catalog,
in which case the `domain` is even more like a datatype, specifying a set of allowed values in an abstract manner.

Formally speaking, a listing entry carries no information besides its existence.
A `Reference` to a listing entry is of type `Reference<ListingEntry>` and, if the entry exists,
it always has the value `LISTING_ENTRY`. (`ListingEntry` is a unit type.)

##### `SideTable`

A `SideTable` is an ordered map from nodes in a particular `Catalog`, referred to as the `SideTable`'s _domain_,
to some specified type of _value_ node.
A `SideTable` allows you to associate additional information with entities without adding fields to those entities.

The domain of a `SideTable` plays a role similar to a datatype for the `SideTable`'s keys:
it indicates the set of possible values from which the `SideTable`'s keys may be taken.

The `SideTable` object does not contain its keys, but _does_ contain its values.
The keys are contained in the domain `Catalog` in the bosk.
This means you need a `ReadSession` to access the referenced key objects themselves.
Accessing the value objects, on the other hand, does not require a `ReadSession`.

Just as a `Reference` points to a node that may or may not exist,
the keys referenced by a `SideTable` may or may not exist within the `domain` catalog.

##### `Phantom`

A `Phantom` field is a field that does not exist.
It behaves just like an `Optional` field that is always empty.

Phantom fields are primarily useful as the domain for a sparse `Listing` or `SideTable` in situations where there is no useful information to be stored about the key entities.
If you don't already know what this means, you probably don't want to use `Phantom`.

##### Tagged unions

A _tagged union_ is a `StateTreeNode` that behaves like a _sum type_.
It's a way of adding polymorphism to the state tree.

To use this feature, declare an interface type that extends `TaggedUnionCase`
with one static final field of type `MapValue` that maps tag names
to specific subtypes of the interface.
The field is annotated with `@TaggedUnionCaseMap`.
Then implement the `tag()` method to return the tag associated with a given instance
of the interface; more about this below.

The union can be referenced just like any other node,
with a path like `/containingObject/exampleUnion`.
In addition, specific cases can be referenced by including the tag in the path,
like `/containingObject/exampleUnion/exampleTag`.
Such a reference is treated as nonexistent if the value carries a different tag.
In this way, a tagged union behaves like a `StateTreeNode` having `Optional` fields,
one for each case, whose name is the tag and whose type is provided by the `@TaggedUnionCaseMap`.

The active case is an ordinary `StateTreeNode` in every other respect:
fields and entries inside it can be replaced or deleted using the normal rules.
The case's tag does not change; to change which case is active, replace the
whole union. The case itself cannot be deleted, because a tagged union must
always have exactly one active case.

It is notable that the case map is not entirely determined by annotations,
but is specified by an object that is constructed at runtime.
The intent is that tagged unions offer a way to extend the allowed contents of the bosk at initialization time,
whereas all other bosk contents are determined at build time.

Some bosk components will make an effort to detect tag mismatches,
but to be sure you don't make this mistake,
it is good practice to check for mismatches in your subtype constructors
using code like this:

```java
public record ExampleSubtype() implements ExampleUnion {
	ExampleSubtype {
		assert ExampleUnion.CASES
			.get(tag())
			.isInstance(this);
	}
}
```

There are typically two ways to implement the `tag()` method.

First, and most straightforward, is to implement it as a `default` method in the interface class,
inspecting the type and possibly fields of `this` and returning the appropriate tag.
This _single method_ approach has the benefit of keeping the `tag()` implementation
near the `@TaggedUnionCaseMap` field, which it must match.

Second, if each subtype is associated with only one tag,
then the subtypes can implement `tag()` to return the corresponding tag.
This _polymorphic_ approach lends itself to adding more subtypes over time,
with each new subtype implementing `tag()` as appropriate.
The main case map field must still be updated to cover all subtypes,
which can still be a bit of a chore,
but applications could opt to automate this, using SPI or similar, to discover the subtypes.

If a subtype is associated with two or more tags,
the second approach can still be employed by making that subtype's implementation contain
additional logic to determine which tag is appropriate,
potentially by simply adding a `tag` field to the class and returning that.

##### Parameterized nodes

A `StateTreeNode` may declare type parameters, and a parameterized node may appear as the
root or as a field:

```java
public record GenericNode<T>(T value) implements StateTreeNode { }
```

Convenience APIs that infer the root type from a value, such as `Bosk.simple`, don't work
for a generic root, because a value's runtime class doesn't carry its type arguments. Use
the `Bosk(String, Type, ...)` constructor instead, passing the root type as a
`ParameterizedType` that carries its type arguments.

### Creating `Reference`s

The `Bosk.rootReference()` object acts as a factory for `Reference` objects.
You can call any of the `then*` methods to generate references as desired.
The methods are type-safe, in that they require the caller to pass type information that is checked against what is actually found in the state tree.

The `Bosk` object also offers a method called `buildReferences`
that can create a number of `Reference` objects all at once, in a declarative fashion.
This is usually the preferred way to create references.

To use it, first declare a public interface class with methods annotated with `@ReferencePath`
and returning references of the appropriate type.
A simple example:

```java
public interface Refs {
	@ReferencePath("/")
	Reference<TestRoot> root();

	@ReferencePath("/entities/-entity-")
	Reference<TestEntity> anyEntity();
}
```

The return type of each method must be one of
`Reference`, `CatalogReference`, `ListingReference`, or `SideTableReference`.
The path may be parameterized.

Then instantiate your interface as follows:

``` java
Refs refs = bosk.buildReferences(Refs.class);
```

For parameterized paths, the method may accept `Identifier`,
`Identifier[]`, or `BindingEnvironment` arguments.
Arguments are applied in signature order.
`Identifier` arguments bind by position,
and `BindingEnvironment` arguments bind by name;
these may be mixed in any order.
An `Identifier[]` or `Identifier...` argument may only be last.

```java
public interface Refs {
	// Fully parameterized
	@ReferencePath("/planets/-planet-/cities/-city-")
	Reference<City> anyCity();

	// Binds the -planet- parameter and leaves -city- unbound
	@ReferencePath("/planets/-planet-/cities/-city-")
	Reference<City> anyCity(Identifier planet);

	// A concrete reference to a specified city
	@ReferencePath("/planets/-planet-/cities/-city-")
	Reference<City> city(Identifier planet, Identifier city);

	// Varargs
	@ReferencePath("/planets/-planet-/cities/-city-")
	Reference<City> city(Identifier... ids);
}
```

Calling `buildReferences` is costly, requiring perhaps tens of milliseconds,
and performing reflection, class loading, and dynamic bytecode generation.
In contrast, using the resulting object is efficient.
The intent is for `buildReferences` to be called during initialization to build a singleton
for dependency injection.

### Reads

Bosk is designed to provide stable, deterministic, repeatable reads, using the `Reference` class.
`Reference` contains several related methods that provide access to the current state of the tree.

The core of bosk's approach to deterministic, repeatable behaviour is to avoid race conditions by using immutable data structures to represent program state.
To keep the state consistent over the course of an operation, bosk provides _snapshot-at-start_ behaviour:
the same state tree object is used throughout the operation, so that all reads are consistent with each other.

The most commonly used method is `Reference.value()`, which returns the current value of the reference's target node, or throws `NonexistentReferenceException` if the node does not exist.
A referenced node does not _exist_ if any of the reference's path segments don't exist;
for example, a reference to `/planets/tatooine/cities/anchorhead` doesn't exist if there is no planet `tatooine`.

There are a variety of similar methods with slight variations in behaviour.
For example, `Reference.valueIfExists()` is like `value()`, but returns `null` if the node does not exist.

#### Read Session

The `ReadSession` object defines the duration of a single "operation".
Opening a read session captures the bosk state at that moment,
and within that session, all calls to `Reference.value()` return data taken from that snapshot.

Without a `ReadSession`, a call to `Reference.value()` will throw `IllegalStateException`.
`ReadSession` is an `AutoCloseable` object that uses `ThreadLocal` to establish the state snapshot to be used for the duration of the operation:

``` java
try (var _ = bosk.readSession()) {
	exampleRef.value(); // Returns the value from the snapshot
}
exampleRef.value(); // Throws IllegalStateException
```

By convention, in the bosk library, methods that require an active read session have `value` in their name.

The intent is to create a read session at the start of an operation and hold it open for the duration, so that the state is fixed and unchanging.
For example, if you're using a servlet container, use one session for the entirety of a single HTTP endpoint method.
Creating many brief read sessions opens your application up to race conditions due to state changes from one session to the next,
and should be done with care.
(If you need to check whether some operation had an effect,
consider using `Bosk.supersedingReadSession()` instead of many small sessions.)

##### Creation

At any point in the code, a call to `bosk.readSession()` will establish a session on the calling thread.
If there is already an active session on the calling thread, the call to `readSession` has no effect.

##### Propagation

Sometimes a program will use multiple threads to perform a single operation, and it is wise to use the same state snapshot for all of them.
A snapshot from one thread can be used on another via `ReadSession.adopt`:

``` java
try (var _ = inheritedSession.adopt()) {
	exampleRef.value(); // Returns the same value as the thread that created inheritedSession
}
```

#### Parameters

A path can contain placeholders, called _parameters_, that can later be bound to `Identifier` values.
A reference whose path contains one or more parameters is referred to as a _parameterized reference_ (or sometimes an _indefinite_ reference);
a reference with no parameters is a _concrete_ (or sometimes _definite_) reference.
Parameters are delimited by a hyphen character `-`, chosen because it survives URL encoding, meaning parameterized paths retain their readability even when URL-encoded.

An example:

``` java
Reference<City> anyCity = bosk.reference(City.class, Path.fromParameterized(
	"/planets/-planet-/cities/-city-"));
```

Parameter values can be supplied either by position or by name.
To supply parameters by position, use `Reference.boundTo`:

``` java
Reference<City> anchorhead = anyCity.boundTo(
	Identifier.from("tatooine"),
	Identifier.from("anchorhead"));
// Concrete reference to /planets/tatooine/cities/anchorhead
```

To supply parameters by name, generate a `BindingEnvironment` and use `Reference.boundBy`. For example, this produces the same concrete reference as the previous `boundTo` example:

``` java
BindingEnvironment env = BindingEnvironment.builder()
	.bind("planet", Identifier.from("tatooine"))
	.bind("city",   Identifier.from("anchorhead"))
	.build();
Reference<City> anchorhead = anyCity.boundBy(env);
```

You can also extract a binding environment using a parameterized reference to do pattern-matching:

``` java
BindingEnvironment env = anyCity.parametersFrom(anchorhead.path()); // binds -planet- and -city-
```

### Updates

The state tree is modified by submitting updates to the bosk's _driver_.
The `BoskDriver` interface accepts updates and causes them to be applied asynchronously to the bosk state.

Because updates are applied asynchronously, it's possible that intervening updates could cause the update to become impossible to apply;
for example, changing a field of an object that has been deleted.
Updates that can't be applied due to the contents of the bosk state are silently ignored.

In contrast, updates that are impossible to apply regardless of the state tree contents will throw an exception at submission time;
examples include an attempt to modify a nonexistent field in an object,
or an attempt to submit an update when an error has left the driver temporarily unable to accept updates.

#### Replacement

The most common form of update is `submitReplacement`, which supplies a new value for a node.
Replacement is an "upsert": the node is left in the desired state whether or not it existed before the update occurred.

An attempt to replace a component of a nonexistent object will be silently ignored;
for example, a replacement operation on `/planets/tatooine/cities` will be ignored if `tatooine` does not exist.[^nonexistent]

[^nonexistent]: It may seem preferable to throw an exception at submission time in such cases.
However, driver implementations are explicitly allowed to queue updates and apply them later,
because queueing is often a key strategy to achieve robust, scalable distributed systems.
Requiring synchronous confirmation about the current state of the bosk rules out queueing.
By requiring these operations to be ignored, bosk ensures the behaviour is the same in local development and in production,
and so any confusion caused by this behaviour should be encountered early on in the application development process.

#### Deletion

Some nodes in the tree can be deleted.
Examples include:
- Fields of type `Optional`
- Entries in a `Catalog`, `Listing` or `SideTable`
- Fields of type `Phantom` (deleting one is a no-op)

The root object and a tagged-union case itself are not deletable, and neither
are ordinary record fields; a case's fields and entries follow the normal rule.
`Reference.isDeletable()` reports this structural property. A conditional
deletion of a non-deletable target is rejected regardless of whether its
precondition matches.

To delete such nodes, call `BoskDriver.submitDeletion`.
When applied, a deletion causes the node (and all its children) to become nonexistent.
The semantic nuances are similar to those of replacement.

#### Batching and transactions

`BoskDriver` deliberately has no way to submit several updates as a single batch or transaction.
Each update stands on its own, which keeps driver implementations simple:
they don't need to reason about atomicity or isolation across operations,
and applications can't create deadlocks by combining operations.
A batch primitive would also allow atomicity to vary from one backend to another,
reintroducing the behaviour gap between local development and production that Bosk is meant to eliminate.

Instead, atomicity is achieved by modelling the unit that must change atomically as a single state tree node,
which can then be published with one update.

#### Conditional updates

The replacement and deletion operations each have corresponding _conditional_ forms.
Conditional updates are silently ignored if a given `precondition` node does not have the specified `requiredValue` at the time the update is to be applied.
For example, `submitConditionalReplacement(target, newValue, precondition, requiredValue)` has the same effect as
`submitReplacement(target, newValue)`, unless the node referenced by `precondition` has a value other than `requiredValue` or does not exist.

`submitConditionalDeletion` is similar.

A third kind of conditional update, called `submitConditionalCreation`, is like `submitReplacement` except ignored if the target node already exists.

Conditional updates avoid the [lost update problem](https://www.w3.org/1999/04/Editing/) for read-modify-write decisions without transactions: they give compare-and-set semantics.
Read the relevant observation in a read session, compute the new value, and submit a conditional update guarded by a precondition on an `Identifier`-valued node that represents the observation (or its version).
If the observation changed in the meantime, the update is silently ignored rather than overwriting the other update with a decision based on stale data.

#### `flush()`

The `flush()` method ensures all prior updates to the bosk have been applied,
meaning they will be reflected in a subsequent read session.

Formally, the definition of "prior updates" is the _happens-before_ relationship from the Java specification.
Conceptually, `flush` behaves as though it performs a "nonce" update to the bosk and then waits for that update to be applied;
the actual implementation may, of course, operate differently.
Even in parallel distributed setups with queueing, bosk updates are totally-ordered
(like _synchronizing operations_ from the Java spec),
so waiting for the "nonce" update ensures all prior updates have also been applied.

The semantics are such that the following example works correctly.
A bosk-based application is deployed as a replica set, with multiple servers sharing a single bosk (eg. using `MongoDriver`).
A client makes a request to the first server to update the bosk,
and then makes a request to the second server to call `flush()` and then read from the bosk.
In this scenario, the second request is guaranteed to reflect the update applied by the first request,
even though they are executed by different servers.

The guarantee covers updates submitted through a Bosk driver.
Writes made directly to the database by other clients are outside the contract.

Calling `flush()` inside a read session will still apply the updates,
but those changes will not be reflected by any reads performed in the same session,
since the session continues using the state snapshot acquired when it began.

`Flush` does not guarantee that any hooks triggered by the applied updates will have been called yet.
To wait for a particular hook to run, the hook and application code must cooperate using a synchronization mechanism such as a semaphore.
(Be aware, though, that hooks can be called more than once, so make sure your semaphore code can cope with this case.)

#### Conformance rules

`BoskDriver` implementations typically take the form of a stackable layer that accepts update requests, performs some sort of processing, and forwards the (possibly modified) requests to the next driver in the chain (the _downstream_) driver.
This is a powerful technique to add functionality to a Bosk instance.

To retain compatibility with application code, however, driver implementations should obey the `BoskDriver` contract.
The low-level details of that contract are well documented in the `BoskDriver` javadocs, and are tested in the `DriverConformanceTest` class.
In addition, there are also important higher-level rules governing the allowed differences between the updates a driver receives and those it forwards to the downstream driver.
Breaking these rules might alter application behaviour in ways that the developers won't be expecting.

Broadly, the validity of a sequence of updates can be understood in terms of the implied _sequence of states_ that exist between updates.
The updates emitted downstream by a driver layer are allowed to differ from the operations it received,
provided that the emitted updates have the same effect on the bosk state.
For example, if the layer receives a conditional update whose precondition matches, it is allowed to submit an equivalent unconditional update downstream.
Another example: if the layer receives an update that has no effect on the state, it is allowed to ignore that update and decline to submit it downstream.
These rules are checked during the `DriverConformanceTest` suite via the `DriverStateVerifier` class.

Taking advantage of these state-based rules requires that the driver maintains an awareness of the current bosk state,
which _most drivers do not_,
and so most drivers are rarely able to exploit the flexibility provided
because they can't generally determine what effect an update will have.
However, even for drivers that do _not_ track the bosk state,
these rules can allow some flexibility that might otherwise make driver implementations tricky to write if they were required to emit the exact same sequence of updates they received;
for instance, it means a queue system does not require exactly-once message delivery because
a duplicated update, being idempotent, is fine as long as the messages arrive in order.

### Hooks

The `Bosk.registerHook` method indicates that a particular call-back should occur any time a specified part of the state tree (the hook's _scope_) is updated.

``` java
bosk.registerHook("Name update", bosk.nameRef, ref -> {
	System.out.println("Name is now: " + ref.value());
});
```

Hooks are also called at registration time for all matching nodes.

Hooks can also fire spontaneously; any application logic in a hook must be designed to accept additional calls even if the tree state didn't change.
In particular, updating a counter from a hook might lead to over-counting,
as could acquiring or releasing a semaphore.

A hook's scope can be a parameterized reference, in which case it will be called any time _any_ matching node is updated.
Suppose your bosk has a field declared as follows:

``` java
final Reference<ExampleWidget> anyWidget = reference(ExampleWidget.class, Path.fromParameterized(
	"/widgets/-widget-"));
```

You can then declare a hook as follows:

``` java
bosk.registerHook("Widget changed", bosk.anyWidget, ref -> {
	System.out.println("A widget changed: " + ref); // `ref` points to the particular widget that changed
});
```

In standard mode, the hook call-back occurs inside a read session containing a state snapshot taken immediately after the triggering update occurred.
If hook work falls behind, Bosk may enter [overload mode](#overload-mode), where a hook may see a later snapshot instead.
In either case, there are no race conditions between bosk reads in a hook versus other bosk updates happening in parallel.

Hooks never run concurrently with one another.
However many threads submit updates, at most one hook call is in progress at a time,
so a hook needs no protection against another hook running at the same moment.

Hooks run on separate threads from the one that submitted the triggering update,
and so they do not inherit that thread's MDC.
The `bosk.name` and `bosk.instanceID` MDC keys are nevertheless established during hook execution,
just as they are during every driver operation.
The `BoskContext` diagnostic attributes are propagated into hooks:
a hook triggered by an update sees the attributes of that update,
while a hook triggered by registration sees the attributes of the registering thread.
This is not a bug: diagnostic attributes tell you _how_ something happened, not merely _that_ it happened,
so the same hook can legitimately observe different attributes depending on what triggered it.
Hooks must therefore not depend on the presence or values of specific attributes.
If a hook needs information to be available on every invocation,
that information belongs in the bosk state tree, which the hook's read session makes accessible,
rather than in the diagnostic attributes.

In standard mode, if a single update triggers multiple hooks, the hooks run in the order they were registered.
Overload mode gives up that ordering guarantee because it compacts the work:
the order in which the resulting calls run is unspecified.

#### Breadth-first ordering

It is fairly common for hooks to perform bosk updates, and these could themselves trigger additional hooks.
In standard mode, triggered hooks are queued, and are run in the order they were queued.

For example, if one update triggers two hooks A and B, and then A performs an update that triggers hook C,
B will run before C. The hooks will reliably run in the order A, B, C.
When C runs, its read session will reflect the updates performed by A and C but not B, _even though B ran first_[^ordering].

See the `HooksTest` unit test for examples to illustrate the behaviour.

[^ordering]: It might at first appear strange that hook C would not observe the effects of hook B, if B runs before C.
However, recall that, though B's updates will be _submitted_ before C runs, there is no guarantee that they will be _applied_ before C runs.
Suppose, for example, that we've chosen to deploy our application as a cluster that uses a queueing system
(perhaps for scalability, or change data capture, or any number of other reasons that distributed systems might use a queue).
This would cause a delay between when B _submits_ the update and when the bosk _applies_ the update.
Rather than expose users to a race condition in some operating environments that is not present in others,
bosk heavily favours consistency, and employs a convention that can be implemented efficiently in many environments:
updates from B are never visible in C's read session.
Whatever confusion this might cause, that confusion will be encountered during initial application development,
rather than providing surprises when moving to a different environment for production.

#### Overload mode

If hook work falls behind updates, the local driver bounds its backlog by entering _overload mode_.
The limit is measured in queued hook notifications: one per update that matches at least one hook registration,
and one per hook registration.
It defaults to 1000 and can be changed with `BoskConfig.hookOverloadThreshold`.
A value of zero starts in overload mode, and a value of one enters it on the first queued notification,
so a hook always runs against the latest state.

In overload mode, the driver _compacts_ hook work as updates arrive.
Compaction compares each update's state before and after, and records one pending call
per hook registration and reference, without running the hooks yet.
Those calls are run in batches against the latest state, so:

- A hook may see a state from a later point instead of the state immediately after the change that triggered it.
- Hooks do not fire on every state change; intermediate states may be skipped.
- A hook may not fire at all if a reference in its scope is created and then deleted before it runs.
- Compacted calls do not carry update diagnostic attributes, because no single update originated them.

Compaction also bounds the memory:
each queued notification holds state snapshots, so once the limit is reached, later updates add only their pending calls,
which are bounded by the state tree rather than by the number of updates.

Once the backlog clears, the driver runs a bounded standard-mode _probation_
to check whether it has caught up.
During the probation, hook work is queued and run as it would be in standard mode.
If the probation spends its whole budget without reaching the limit again,
the driver runs one final compacted generation and returns to standard mode.
If the limit is reached first, it returns to overload mode.
An overflow soon after a successful probation means that probation was too short,
so the next one gets a larger budget; sustained standard-mode work brings the budget back down.

Most applications are not expected to reach the limit.

#### Exception handling

Any `Exception` thrown by a hook is caught, logged, and ignored.
This makes the hook execution loop robust against most bugs in hooks.

`Error`s are not ignored.
In particular, `AssertionError` is not ignored, which allows you to write unit tests that include assertions inside hooks.

### Drivers

`BoskDriver` defines the interface by which updates are sent to a bosk.

The interface's update semantics are described in the _Updates_ section above.
This section focuses on the configuration and implementation of drivers, rather than their usage,
and briefly describes the drivers that are built into the bosk library.

#### Local driver

Every bosk has a _local driver_, which applies changes directly to the in-memory state tree.
If you use `Bosk.simpleDriver()` as your driver factory when you initialize your `Bosk` object,
then the driver is _just_ the local driver.

The local driver performs the grafting operations that create a new state tree containing specified changes applied to the existing tree.
The local driver is also the component responsible for triggering and executing hooks.

Despite the `BoskDriver` interface's asynchronous design, the local driver actually operates synchronously, and does not use a background thread.
The calling thread is used to trigger hooks, and even to run them (unless a hook is already running on another thread).
This makes basic in-memory updates efficient and easily debuggable.

Parallel updates from multiple threads, or recursive updates from bosk hooks,
are handled using an algorithm we call "reactive breadth-first search"
that still performs all updates on one of the application threads,
coordinated using just `Semaphore`.
In this case, updates are still highly efficient,
though debuggability is a bit more challenging because updates from one thread may be applied by another.


#### DriverStack and DriverFactory

`BoskDriver` itself is designed to permit stackable layers (the _Decorator_ design pattern),
making drivers modular and composable.

The simplest `DriverFactory` is `Bosk.simpleDriver()`, which just uses the bosk's local driver, which directly updates the Bosk's in-memory state tree.
More sophisticated driver layers can provide their own factories, which typically create an instance of the driver layer object configured to forward update requests to the downstream driver, forming a forwarding chain that ultimately ends with the bosk's local driver.

For example, an application could create a `LoggingDriver` class to perform logging of update requests before forwarding them to a downstream driver that actually applies them to the bosk state.

The `DriverFactory` interface is used to instantiate a driver layer, given the downstream driver object:

``` java
public interface DriverFactory<R extends Entity> {
	BoskDriver<R> build(Bosk<R> bosk, BoskDriver<R> downstream);
}
```

The `DriverStack` class facilitates the composition of driver layers.
`DriverStack` extends `DriverFactory`; that is, a `DriverStack` is a kind of `DriverFactory` that invokes other factories to assemble a composite driver.

For example, a stack could be composed as follows:

``` java
DriverFactory<ExampleState> exampleDriverFactory() {
	return DriverStack.of(
		LoggingDriver.factory("Submitted to MongoDriver"),
		MongoDriver.factory(...)
	);
}
```

This creates a chain configured to process each update as follows:
1. The `LoggingDriver` will log the event, and forward it to the `MongoDriver`
2. The `MongoDriver` will send the update to MongoDB, and then receive a change event and forward it to the bosk's local driver
3. The local driver will update the in-memory state tree

(The local driver doesn't appear in a `DriverStack`. It is implicitly at the bottom of every stack.)

Later on, this could even be extended by sandwiching the `MongoDriver` between two `LoggingDriver` instances,
in order to log events submitted to and received from `MongoDriver`:

``` java
DriverFactory<ExampleState> exampleDriverFactory() {
	return DriverStack.of(
		LoggingDriver.factory("Submitted to MongoDriver"),
		MongoDriver.factory(...),
		LoggingDriver.factory("Received from MongoDriver") // NEW LAYER!
	);
}
```

The `DriverFactory` and `DriverStack` classes make this a one-line change.

All of this might appear a bit abstract, but the upshot is that your drivers can snap together like Lego.

#### Troubleshooting concerns

##### Logging

All bosk drivers set the `bosk.name` and `bosk.instanceID` keys in SLF4J's Mapped Diagnostic Context (MDC)
for the duration of every driver operation, so that log output can be traced back to the bosk performing the work.
The keys always reflect the bosk doing the logging, namely the _local_ bosk,
no matter which thread or process the work happens on.

For most drivers, this happens automatically, with no effort on the part of the driver:
the bosk's `IngressDriver` establishes the keys on the calling thread,
and a driver that performs its downstream calls synchronously on the calling thread simply inherits them.
A driver that performs some of its work on its own background threads, such as `MongoDriver` or `SQLDriver`,
must re-establish the keys on those threads.

The driver conformance tests verify that these keys are present during every incoming and outgoing driver operation.

You can include these keys in your logging configuration;
for example, using Logback, you can add `%X{bosk.name}` to your appender's encoder pattern.

MDC is intended for logging, not for propagating context between threads or hosts.

##### Diagnostic attributes

The `BoskContext` diagnostic attributes are for instrumentation and troubleshooting:
they describe _how_ something happened, and are not guaranteed to be present in every context
(for example, hooks triggered at registration time have no operation context).
Do not use them to carry application data that your code depends on, such as tenant or user IDs;
information that must be reliably available belongs in the bosk state tree.

For most drivers, the diagnostic attributes flow through without any special effort:
a driver that calls its downstream driver synchronously on the calling thread passes them along automatically.
A driver needs to make a special effort when it does not perform the update's work
on the calling thread at the time of submission.
This includes deferring the work until later, running it on another thread,
or sending it to another process or host.
Such a driver must capture the attributes when the update is submitted
and restore them when the work is performed.

#### Built-in drivers

Some handy drivers ship with the `bosk-core` module.
This can be useful in composing your own drivers, and in unit tests.

- `BufferingDriver` queues all updates, and applies them only when `flush()` is called.
- `ForwardingDriver` simply forwards updates to a downstream driver; subclasses can override the update methods to add additional functionality.
- `PartialDriver` throws `UnsupportedOperationException` from every method; subclasses can override the operations they implement, so unexpected calls to the rest fail loudly.
- `ReplicaSet` allows bosks to join a group of bosks such that updates to any of the bosks are replicated to all the others.
- `MongoDriver` enables persistence and replication, and is important enough that it deserves its own section.

#### `MongoDriver` and `bosk-mongo`

By adding the `bosk-mongo` dependency to your project and configuring `MongoDriver`,
you can turn your server into a replica set with relatively little difficulty.

`MongoDriver` uses MongoDB as a broadcast medium to deliver bosk updates to all the servers in your replica set.
Newly booted servers connect to the database, initialize their bosk from the current database contents, and follow the MongoDB change stream to receive updates.

##### Configuration and usage

Like most drivers, `MongoDriver` is not instantiated directly, but instead provides a `DriverFactory` to simplify composition with other driver components.
Create a `MongoDriverFactory` by calling `MongoDriver.factory`:

``` java
static <RR extends Entity> MongoDriverFactory<RR> factory(
	MongoClientSettings clientSettings,
	MongoDriverSettings driverSettings,
	BsonSerializer bsonSerializer
) { ... }
```

The arguments are as follows:

- `clientSettings` is how the MongoDB client library configures the database connection.
- `driverSettings` contains the bosk-specific settings, the most important of which is `database` (the name of the database in which the bosk state is to be stored). Bosks that use the same database and collection will share the same state; the collection name is configurable via `MongoDriverSettings.collection()` and defaults to `boskCollection`, so that a bosk can coexist in a database alongside the application's own collections.
- `bsonSerializer` controls the translation between BSON objects and the application's state tree node objects. For simple scenarios, the application won't need to worry about this object, and can simply instantiate one and pass it in.

Here is an example of a method that would return a fully configured `MongoDriverFactory`:

``` java
static DriverFactory<ExampleState> driverFactory() {
	MongoClientSettings clientSettings = MongoClientSettings.builder()
		.build();

	MongoDriverSettings driverSettings = MongoDriverSettings.builder()
		.database("ExampleBoskDB") // Bosks using the same name here will share state
		.build();

	// For advanced usage, you'll want to inject this object,
	// but for getting started, we can just create one here.
	BsonSerializer bsonSerializer = new BsonSerializer();

	return MongoDriver.factory(
		clientSettings,
		driverSettings,
		bsonSerializer);
}
```

##### Spring Boot auto-configuration

`bosk-spring-boot` integrates bosk with Spring Boot. Alongside the automatic read
session and maintenance endpoints it provides (see the `bosk-spring-boot` module
javadoc), when `bosk-mongo` is on the classpath it auto-configures the beans needed to
build a MongoDB-backed bosk: a `MongoDriverSettings`, a `BsonSerializer`, and a
`MongoDriverFactory`. Each backs off if the application defines its own.

The connection is composed the same way Spring's `MongoAutoConfiguration` composes its
own client: the application's `MongoClientSettings` bean (or Spring's, when the
application uses Spring Data) is taken as the base, and every
`MongoClientSettingsBuilderCustomizer` bean is applied on top. This honors both the
`spring.mongodb.uri` and the host/port/credentials/ssl property forms, so an application
that already connects to MongoDB via Spring Data picks up the same connection for bosk
with no additional configuration. To customize bosk's connection, define a
`MongoClientSettingsBuilderCustomizer` bean.

The database in which bosk stores its state is taken from `spring.mongodb.database`, or
from the database named in `spring.mongodb.uri`, and defaults to `bosk` when neither
specifies one. The `bosk` fallback keeps bosk's state in its own database rather than
silently sharing the application's default database (which Spring Data uses for its own
collections); to share the application's database exactly, set `spring.mongodb.database`
or use a connection string that names one.

The `bosk.mongodb.*` properties customize bosk-specific settings, all of which are
optional and default to bosk's own defaults:

- `bosk.mongodb.timescale-ms` — how promptly the driver reacts to unusual circumstances
  such as a database outage; a lower value recovers faster but gives up sooner. See
  `MongoDriverSettings`.
- `bosk.mongodb.collection` — the collection in which the bosk state is stored within
  the database; defaults to `boskCollection`.
- `bosk.mongodb.initial-database-unavailable-mode` — how to behave if the database state
  can't be loaded during initialization; `DISCONNECT` (the default) or `FAIL_FAST`.
  `FAIL_FAST` is recommended during development.

To construct your bosk with the auto-configured driver factory, inject it into your
`Bosk` subclass:

``` java
@Component
public class ExampleBosk extends Bosk<ExampleState> {
	@SuppressWarnings("unchecked") // The factory is generic-agnostic until build() is called
	public ExampleBosk(MongoDriverFactory<?> mongoDriverFactory) {
		super("Example", ExampleState.class, ExampleBosk::defaultState,
			BoskConfig.<ExampleState>builder()
				.driverFactory((DriverFactory<ExampleState>) mongoDriverFactory)
				.build());
	}
}
```

##### Database setup

To support change streams, MongoDB must be deployed as a replica set.
In production, this is a good practice anyway, so this requirement shouldn't cause any hardship:
the MongoDB documentation recommends against deploying a standalone server to production.

For local development, standalone MongoDB servers don't support change streams (for some reason).
To support `MongoDriver`, you must use a replica set, even if you are running just one server.
This can be achieved using the following `Dockerfile`:

``` dockerfile
FROM mongo
RUN echo "rs.initiate()" > /docker-entrypoint-initdb.d/rs-initiate.js
CMD [ "mongod", "--replSet", "rsLonesome", "--port", "27017", "--bind_ip_all" ]
```

##### Sharding

We do not offer first-class support for a sharded Bosk state collection,
because it disrupts the ordering guarantee MongoDB provides for an unsharded collection:
updates to different shards may be observed in a different order than they were submitted,
and `flush()` is no longer a reliable barrier,
since it may return before previously submitted updates have been applied.

If you need the write throughput and can live without those guarantees, sharding may still be usable,
but we make no correctness guarantee for it:
independent updates may be applied in the order the change stream chose rather than the order you submitted,
and a transaction's events need not arrive in the order the receiver's assembly assumes.
Operations that become cross-shard transactions are also slower and more conflict-prone.

In short: shard the state collection only if you need the write throughput and don't need `flush()`, or the write order, to be reliable.

##### Robustness and Serviceability

An important design principle of `MongoDriver` is that it should be able to recover from temporary outages without requiring an application reboot.
When faced with a situation it can't cope with, `MongoDriver` has just one fallback mode of operation: a _disconnected_ state that does not process changes from the database.
Once disconnected, `MongoDriver` will no longer send updates downstream, and so the in-memory state will stay frozen until the connection can be re-established.

Recovering from a disconnected state occurs automatically when conditions improve, and should not require any explicit action to be taken.
Also, no particular sequence of steps should be required to recover: any actions that an operator takes to restore the database state and connectivity should have the expected effect.

For example, suppose the bosk database were to be deleted.
`MongoDriver` would respond by suspending updates, and leaving the last known good state intact in memory.
Perhaps the operator takes the database offline entirely, then reboots it and restores the last known good state from a backup.
`MongoDriver` would respond by reconnecting to the database (possibly after some period of time) and reloading the database state to re-sync the in-memory state with the database.

##### Logging

Like the rest of bosk, the `bosk-mongo` module logs via the SLF4J framework.
The logs emitted assume that applications will use log level `WARN` for bosk.
Additional detail is available at higher logging levels:
`INFO` will contain details likely to be useful for bosk users, while
`DEBUG` is more likely to be useful for the maintainers of the bosk library.
(`TRACE` can produce a large amount of output and isn't generally recommended for production.)

The logs make use of the Mapped Diagnostic Context (MDC) feature of SLF4J.
The `bosk.name` and `bosk.instanceID` MDC keys are set automatically by all bosk drivers
for the duration of every driver operation (see _Drivers_ above),
so log output can be traced back to a particular bosk.

`MongoDriver` also provides two driver-specific MDC keys:
- `bosk.MongoDriver.event`: a unique string for each MongoDB change event the bosk receives.
- `bosk.MongoDriver.transaction`: a unique string for each MongoDB `ClientSession` the driver uses.

You can include these in your encoder pattern as well, for example `%X{bosk.MongoDriver.event}`.

##### Database format & layout

`MongoDriver` offers two database format options:
- The _Sequoia_ format (the default) stores the entire bosk state in a single document in a single collection.
- The _Pando_ format stores the state in multiple documents, divided by its graft points,
  to overcome both the MongoDB limit of 16MB for a single document
  and the throughput and latency limits of a single large document.

The _format_ is the contract that determines how the collection's contents are to be interpreted:
which format family is in use, and for Pando which graft points divide the state into documents.
A manifest document whose ID is `!Manifest` is the system of record for the format.
The _layout_ is where the state documents sit; a format change usually moves them.

Each state document records an `epoch` that matches the manifest's.
A refurbish that changes the format mints a new epoch, and one that leaves the format alone keeps the existing one.
The epoch lets an update that was planned against the old format recognise that the documents it meant to change
have been replaced, rather than applying to whatever documents are there now.

For Sequoia, the bosk state is stored in a single document within a single collection.
The collection is named `boskCollection` by default, and can be renamed with `MongoDriverSettings.collection()`.
The document has these fields:

- `_id`: always `boskDocument`
- `state`: the entire bosk state tree
- `epoch`: copied from the manifest when the document is written; a refurbish that changes the format rewrites it
- `writeId`: a fresh marker written by the update that stores the document; see [Metadata fields](#metadata-fields)
- `diagnostics`: diagnostic attributes from the most recent update

Sequoia's `_id` is deliberately different from Pando's document IDs,
so a write planned against one format cannot match a document belonging to the other.

The format of the `state` field is determined by `BsonSerializer` and `Formatter`.
The code will have the details, but some high-level points about the BSON format:

- It does not match the JSON format generated by `bosk-jackson`. This is a deliberate decision based on differing requirements.
- It strongly favours objects over arrays, because object members offer efficient idempotency and (ironically) stronger ordering guarantees.

For Pando, the situation is similar, except that instead of having a single document with an `_id` of `boskDocument`,
there are multiple documents with `_id` values that start with `|` (vertical bar)
and that describe where the document fits within the overall BSON structure.
Every one of those documents carries the collection's `epoch`.
Every write that stores state gives the written document a fresh `writeId`,
including each sub-part document, even when its state is unchanged:
an identical replacement produces no change event,
and the receiver needs the full document of every sub-part to assemble the replaced state.
The topmost document changed by an update is the shallowest document whose `state` changes.
The transaction's last write carries the `last:` marker and is the topmost write:
the writer sends the topmost document last, and the receiver relies on that.
Updates to different parts of the tree therefore write different documents and do not conflict
on a shared document.
A Pando format with no graft points is one big document, and has the same limits as Sequoia.

`MongoDriver` is designed to tolerate some amount of manual intervention in the database by an operator.
If something has gone wrong and you need to do an emergency repair,
`MongoDriver` will try to do something reasonable,
and once the state is repaired, connected instances will eventually recover.
See `RecoveryTest` for some of the scenarios we've envisaged and tested.
It cannot, though, accommodate invalid collection contents.
For example, a state document whose `epoch` disagrees with the manifest's makes the collection invalid,
because the document was written in a different epoch than the manifest declares.
`MongoDriver` reports the problem rather than loading the collection.

##### Size and scaling

Sequoia, and Pando with no graft points, store the whole state in one document.
That has two limits, and the size limit is not the one that arrives first.

The first is the 16MB MongoDB document limit: the state, plus its metadata, must fit in one document.

The second is write scaling. Every update writes to the same document, and MongoDB serializes writes
to a document, so additional writers queue at it instead of adding throughput.
The storage engine also has to write a region of the document in proportion to the document's size
rather than to the size of the change, so a small field update in a large document is expensive.
In practice a state of a few megabytes can already hit a throughput ceiling for a multi-writer
service, and the extra writers show up as tail latency: individual writes can take hundreds of
milliseconds or more, rather than merely lowering throughput.

Graft points address both limits. A graft point stores each entry of a catalog or side table in its
own document, so updates to different entries write different documents and do not contend.
Each document stays small, and the storage-engine work for an update is proportional to the changed
entry rather than to the whole state.

Graft points are configured with `PandoFormat.withGraftPoints`, for example
`preferredDatabaseFormat(PandoFormat.withGraftPoints("/catalog", "/sideTable"))` in the
`MongoDriverSettings` builder.
Add them for the large catalogs and side tables before the state reaches the few-megabyte range,
not at the 16MB limit.
A state that fits comfortably in one document can still be too large for a busy service with
multiple writers.

##### Metadata fields

State documents carry three markers that are easy to confuse:

- `epoch`: belongs to the whole collection.
  It is minted when the collection is initialized or refurbished into another format,
  and preserved by a refurbish that keeps the format.
  It detects when the collection has been re-created, or refurbished into another format.
  For updates, if an update didn't match any documents and the manifest's epoch has changed,
  the driver disconnects and retries the update against the new format.
- `lockId`: a write-intent token, used by Pando only.
  A transaction that reads a document to decide whether to write elsewhere sets a fresh ObjectId,
  so a concurrent writer either waits for the transaction or forces it to retry.
  Its value is never interpreted, and change events that change only this field are ignored.
  MongoDB recommends this approach for transactions that read a document before writing it;
  see [In-progress Transactions and Stale Reads](https://www.mongodb.com/docs/manual/core/transactions-production-consideration/#in-progress-transactions-and-stale-reads).
- `writeId`: a fresh identifier written whenever a state document is stored,
  including each sub-part document, so the write is visible in the change stream
  even when the stored state is unchanged.
  Its value is `last:`, `part:`, or `pdel:` followed by an ObjectId. Pando's
  receiver treats an event carrying `last:` as the transaction's last write;
  it never orders or compares the identifiers.
  It must be fresh every time because MongoDB reports only fields whose value changed,
  and a write that changes nothing produces no change event.

A flush uses `writeId` to identify the state writes it waits for.
It does not use `epoch` or `lockId` for that: it tracks the receiver's
submitted cluster time and the set of `last:` `writeId`s submitted at that
time, then probes the change stream at or after that frontier and waits for
every `writeId` it finds at the target time.
This matters because MongoDB can put events from different transactions at the
same cluster time, so the timestamp alone does not identify a complete set of
state writes. The barrier never orders or compares the `writeId`s; it only
checks whether each one has been submitted.
It also reads the manifest and root with local read concern to confirm that the
collection has not been rewritten.

##### Format evolution

`MongoDriver.refurbish()` atomically rewrites the database contents
into the preferred format specified in the `MongoDriverSettings`.
This can achieve all kinds of format evolution,
including migrating from Sequoia to or from Pando,
or migrating between different Pando formats.

##### Schema evolution: how to add a new field

In general, bosk does not support `null` field values.
If you add a new field to your state tree node classes, they become incompatible with the existing database contents (which do not have that field).
This means that new fields must, at least initially, support being absent.

The first step is to use the `@Polyfill` annotation to indicate a default value:

``` java
record ExampleNode(ExampleValue newField) {
	@Polyfill("newField")
	static final ExampleValue NEW_FIELD_DEFAULT = ExampleValue.DEFAULT_VALUE;
}
```

This will allow operations that deserialize `ExampleNode` objects (from JSON, from databases, etc.)
to tolerate the absence of `newField` temporarily by providing the given default value.
With the `@Polyfill` in place, any updates written to MongoDB will include the new field,
so the database state will be gradually upgraded to include the new field.
Because `MongoDriver` ignores any fields in the database it doesn't recognize,
this new version of the code can coexist with older versions that don't know about the new field.

The second step is to ensure that any older versions of the server are shut down.
This will prevent _new_ objects from being created without the new field.

The third step is to change external systems so they always supply the new field;
for `MongoDriver`, this is accomplished by calling `MongoDriver.refurbish()`.[^refurbish]
This method rewrites the entire bosk state in the new format, which has the effect of adding the new field to all existing objects.

Finally, you can remove the `@Polyfill` field,
secure in the knowledge that there are no objects in the database that don't have the new field.

Note that `@Polyfill` is not meant as a general way to supply default values for optional fields,
but rather to allow rollout of new required fields with no downtime.
For optional fields, just use `Optional`.

[^refurbish]: Refurbishing does not require the bosk to be quiescent. An update that was planned
against the old format is refused rather than silently applied or forgotten; the driver reconnects,
and the update is retried against the format that replaced it. This includes conditional updates
that would ordinarily apply nothing, which are otherwise indistinguishable from a failed precondition.

### Spring Boot integration

`bosk-spring-boot` integrates bosk with Spring Boot. It opens a read session automatically for
each HTTP request (see the `bosk-spring-boot` module javadoc), and provides the maintenance
endpoints described below.

Requests with `Cache-Control: no-cache` ask for a fresh read. If the flush fails with a
`RetryableFlushException` because the driver cannot currently confirm the state, the response is
`503 Service Unavailable` with a `Retry-After` header and a small JSON body such as
`{"error":"bosk_flush_failed","message":"...","retryAfterSeconds":100}`. The request does not reach
the rest of the filter chain. Other `IOException`s keep their normal error handling.

#### Maintenance endpoints

The maintenance endpoints give direct HTTP access to the state tree. Because they expose full read
and write access, they are disabled unless `bosk.web.maintenance.access` selects an access:

- `UNSECURED` requires no authorization of its own, and is only permitted when Spring Security is
  absent. It is intended for local development.
- `AUTHENTICATED` requires the application to authenticate requests to the maintenance path. It is
  only permitted when Spring Security is present, and the application fails to start if an
  unauthenticated request could reach the endpoints.

For example, with Spring Security:

``` java
@Bean
SecurityFilterChain maintenanceEndpoints(HttpSecurity http,
        @Value("${bosk.web.maintenance.path:/bosk/state}") String maintenancePath) throws Exception {
    http.authorizeHttpRequests(auth -> auth
        .requestMatchers(maintenancePath + "/**").hasAuthority("bosk:state"));
    return http.build();
}
```

The authority is the application's choice; `bosk:state` is just an example. The endpoints are served
under `bosk.web.maintenance.path` (default `/bosk/state`). See the `bosk-spring-boot` module
javadoc for the full description.

A `GET` of a node with a field named `revision` of type `Identifier` includes an `ETag` header.
The value is percent-encoded using the same scheme as path segments, so any revision string works;
treat it as opaque and send it back verbatim in `If-Match`. Nodes without a `revision` field, `404`
responses, and `202` write responses have no ETag. A precondition mismatch is still a `202` no-op,
because writes are asynchronous; this is how a client avoids the
[lost update problem](https://www.w3.org/1999/04/Editing/). `GET` the node again with
`Cache-Control: no-cache` to flush prior updates before checking whether the write applied. A
syntactically valid `If-Match` value that does not encode a revision is a `400`, as is using
`If-Match` on a node without a `revision` field.

A `GET` may also carry `If-None-Match`. If the value matches the node's current ETag — as a single
tag, as a weak tag, or as a member of a comma-separated list — the response is `304 Not Modified`
with no body. `If-None-Match: *` lists every possible ETag, so it matches exactly when the node has
a `revision` field. A node without one never has an ETag, so no `If-None-Match` value can match and
its `GET` always returns `200`. `If-Match` has no effect on `GET`; it conditions writes only.

A `GET` of `openapi.json` beneath the maintenance path returns an OpenAPI 3.1 document describing
the endpoints and the JSON representation of the state tree. It is available whenever the
maintenance endpoints are, and the application's authentication rule for the maintenance path
covers it too. See [bosk-spring-boot/OPENAPI.md](../bosk-spring-boot/OPENAPI.md) for the mapping
between Bosk types and the document.

### Serialization: `bosk-jackson`

The `bosk-jackson` module uses the Jackson library to support JSON serialization and deserialization.

#### Configuring Jackson

To configure an `ObjectMapper` that is compatible with a particular `Bosk` object, use the `JacksonSerializer.moduleFor` method.
Here is an example:

``` java
JacksonSerializer jacksonSerializer = new JacksonSerializer();
boskMapper = new ObjectMapper()
	.registerModule(jacksonSerializer.moduleFor(bosk))

	// You can add whatever configuration suits your application:
	.enable(INDENT_OUTPUT);
```

`JacksonSerializer` is compatible with many of the `ObjectMapper` configuration options, so you should be able to configure it as you want.

#### JSON format

Most nodes are serialized in the expected fashion, with one member per field,
and child objects nested inside parents.

The format of the various built-in types is shown below.

``` json5
"reference": "/a/b/c",      // References are strings
"catalog": [                // Catalogs are arrays of single-member objects
    {
        "entry1": {
            "id": "entry1", // The id field is included here (redundantly)
            "exampleField": "value"
        }
    }
],
"listing": {                // Listings are objects with two fields
    "ids": ["entry1", "entry2"],
    "domain": "/catalog"    // Reference to the containing Catalog
},
"sideTable": {              // SideTables are objects with two fields
    "valuesById": [
        { "entry1": { "exampleField": "value" } },
        { "entry2": { "exampleField": "value" } }
    ],
    "domain": "/catalog"    // Reference to the containing Catalog
},
"exampleUnion": {
    "exampleTag": {         // Indicates which case this object implements
        /*
        Fields for subtype associated with exampleTag go here.
        */
    }
}
```

A field of type `Optional<T>` is simply serialized as a `T`, unless the optional is empty, in which case the field does not appear at all.

A field of type `Phantom<T>` is not serialized (just like `Optional.empty()`).

When supplying JSON for deserialization,
the `id` field of a `Catalog` entry or a `SideTable` key may be omitted,
and will be inferred during deserialization if possible from context,
including any `@DeserializationPath` annotations.
This inference process takes some time, though,
so for best performance, it's better for the JSON input to include the `id` field,
just as it does when serialized.

#### DeserializationScope

Fields marked as `@Self` or `@Enclosing` are not serialized.
They are inferred automatically at deserialization time.

In order to infer the correct values of `@Self` and `@Enclosing` references,
the deserialization process must keep track of the current location in the state tree.
This is simple when deserializing the entire bosk state: the location starts in the root object,
and from there, the format is designed in such a way that the location can be tracked as JSON parsing proceeds.

However, when deserializing only part of the bosk state (which is by far the most common situation),
the deserialization must know the corresponding state tree location so it can compute `@Self` and `@Enclosing` references.

To deserialize just one node of the bosk state, use a try-with-resources statement to wrap the deserialization in a `DeserializationScope` object initialized with the path of the node being deserialized:

``` java
try (var _ = jacksonSerializer.newDeserializationScope(ref)) {
	newValue = objectMapper.readValue(exampleJson, ref.targetType());
}
```

For this to work, you will need access to the `JacksonSerializer` object,
typically from your dependency injection framework.

For an object whose _fields_ represent specific nodes of the bosk state,
use the `@DeserializationPath` annotation; see the javadocs for more info.

### Recommendations

#### Create a subclass of `Bosk` and create references at startup

References are designed to be created once and reused many times.
Occasionally, you can create references dynamically, but it will be slower, and usually there's no need.

A typical pattern is to create a `Bosk` subclass containing a long list of references your application needs.
Larger apps might want to break up this list and put references into separate classes,
but small apps can dump them all into the `Bosk` object itself.

As a naming convention, indefinite references (with parameters) start with `any`,
unless the method accepts enough arguments to bind all the parameters.

Example:

``` java
import works.bosk.Bosk;
import works.bosk.Identifier;
import works.bosk.Path;
import works.bosk.Reference;
import annotations.works.bosk.ReferencePath;
import exceptions.works.bosk.InvalidTypeException;

@Singleton // You can use your framework's dependency injection for this
public class ExampleBosk extends Bosk<ExampleState> {
	public final Refs refs;

	public ExampleBosk() throws InvalidTypeException {
		super(
			"ExampleBosk",
			ExampleState.class,
			new ExampleState(Identifier.from("example"), "world"),
			driverFactory());
		this.refs = buildReferences(Refs.class);
	}

	public interface Refs {
		@ReferencePath("/name") Reference<String> name();
		@ReferencePath("/widgets") CatalogReference<ExampleWidget> widgets();
		@ReferencePath("/widgets/-widget-") Reference<ExampleWidget> anyWidget();
		@ReferencePath("/widgets/-widget-") Reference<ExampleWidget> widget(Identifier widget);
	}

	// Start off simple
	private static DriverFactory<ExampleState> driverFactory() {
		return Bosk.simpleDriver();
	}
}
```

#### Services first

To reduce coupling between different parts of a large codebase sharing a single bosk,
the fields of the root node are typically different "services" owned by different development teams.
Within each service node, many of the important objects are stored in top-level catalogs,
rather than existing only deeper in the tree.[^top-level]

[^top-level]: "Top-level" is something of a misnomer here: we mean the "top" under the service object.

For example, a typical bosk path might look like `/exampleService/exampleWidgets/-widget-`.

#### Avoid recursive data structures

Having a node of some type contain a descendant node of the same type is usually a code smell in a Bosk state tree.
Recursive structures require the application to create an unlimited number of `Reference`s dynamically
(for example, `/root/child`, `/root/child/child`, `/root/child/child/child` and so on),
which is awkward and slow.
It also makes it difficult to evolve your design if you discover you need to handle a use case in which the relationship is not strictly a tree.

For example, if you are representing information about files and folders in your bosk,
one natural design would be to nest child folders inside parent folders,
and make the files children of the folder they are in.
**Don't do this.**

Instead, create two top-level `Catalog`s: one for `File`s and one for `Folder`s.
Represent their nesting relationships using `Reference`s.
This way, two parameterized references can access all your objects: `/files/-file-` and `/folders/-folder-`.
In addition, if you discover you need to handle hard links, where the same file is in multiple folders, this becomes a straightforward extension instead of an awkward redesign.

#### Arrange state by who modifies it

There is a tendency to place all state relevant to some object _inside that object_.
Bosk encourages you to separate state that is modified by different parts of the code,
employing `SideTable`s rather than putting all state in the same object.

For example, suppose your application distributes shards of data to worker nodes in a cluster.
You could imagine a `Worker` object like this:

``` java
// Not recommended

public record Worker (
	Identifier id,
	String baseURL,
	Status status,
	Catalog<Shard> assignedShards
) {}
```

 **Don't do this**. The trouble is, this puts state into the same object that is changed under three different circumstances:
- `baseURL` is set by static configuration or by service discovery. This is _configuration_: information supplied to your application to tell it how to behave.
- `status` is set either by a polling mechanism, or when worker communications result in an error. This is an _observation_: information your application draws from external systems.
- `assignedShards` is set by the data distribution algorithm. This is a _decision_: a choice made by your application, typically in response to _configuration_ and _observations_.

You want to separate configuration from observations from decisions.
The entity itself should contain only configuration; observations and decisions should be stored in `SideTable`s.

A better arrangement of this state might look like this:

``` java
// Recommended

public record Worker (
	Identifier id,
	String baseURL
) {}

public record Cluster (
	Catalog<Worker> workers,
	SideTable<Worker, Status> workerStatus,
	SideTable<Worker, Shard> workerAssignments
) {}
```

#### Use large read sessions

Using a succession of multiple `ReadSession`s for the same operation causes that operation to be exposed to race conditions from concurrent state updates.

For any one operation, use a single session around the whole operation.
The "operation" should be as coarse-grained as feasible.

Some examples:
- An HTTP endpoint method should be enclosed in a single session. Typically this is done by installing a servlet filter that acquires a session around any `GET`, `HEAD`, or `POST` request (assuming you use `POST` as "`GET` with a body". If you use RPC-style `POST` endpoints, you might not be able to have a single session around the entire endpoint.) Note that `PUT` and `DELETE` typically don't need a session at all.
- A scheduled action (eg. using the `@Scheduled` annotation in Spring Boot) should immediately acquire a session for its entire duration

In general, open one large session as early as possible in your application's call stack unless this is unworkable for some reason.

#### Closed-loop control hooks

Bosk is often used to control a server's _local state_.
For example, a caching application could use bosk to control what's in the cache in the server's memory,
so that all servers have the same cache contents and therefore provide reliable response times across the cluster.
The cache itself is _local state_ because it exists independently in each server instance.

To make your system declarative and idempotent,
write your hooks in a style that follows these steps:

1. From the current bosk state, compute the desired local state
2. Compare the desired state with the actual local state
3. If they differ, make changes to the local state to make it match the desired state

This style leads to more stable systems than imperative-style hooks that respond to bosk updates by issuing arbitrary imperative commands.

#### Services, tenants, catalogs

To reduce coupling between different parts of a large codebase sharing a single bosk,
the fields of the root node are typically different "services" owned by different development teams.
The next level would be a `Catalog` of tenants or users, depending on your application's tenancy pattern.
Finally, within a tenant node, many of the important objects are stored in top-level catalogs,
rather than existing only deeper in the tree.

For example, a typical bosk path might look like `/exampleService/tenants/-tenant-/exampleWidgets/-widget-`.

### Glossary

_Apply_: When an update has been _applied_ to the bosk, it (or a later update) will be reflected in a subsequent read session

_Call_: (of a hook) one invocation for one reference that changed. In overload mode, the driver may record a pending call instead of running the hook immediately.

_Compact_: (of hook work) to reduce pending calls into a smaller, lossy representation during overload mode. Compaction keeps at most one pending call per hook registration and reference, but not intermediate states, ordering, or diagnostic attributes.

_Driver_: An object that accepts and processes bosk updates

_Entity_: A state tree node with an `id` field, which can participate in certain bosk features.
Catalog entries must be entities, for example.

_Node_: An object in the state tree.

_Notification_: The record of an update, queued for the hooks that had been registered when it was applied. Expanding it produces the hook calls for that update.

_Path_: The sequence of path segments that reaches a particular state tree node starting from the tree's root node.

_Parameter_: A path segment that can be substituted for an `Identifier`.

_Polyfill_: A default value to use if a field is missing. Simplifies backward compatibility with older databases or serialized data, allowing application code to assume a field is present even if it's not.

_Reference_: A type-safe representation of a `Path` that can be used to access a node in a particular `Bosk` object.

_Root_: The topmost, or outermost, state object in a bosk.

_Scope_: (of a hook) a reference to the node (or nodes, if the scope is parameterized) being watched for changes. Any updates to that node will cause the hook to be triggered.

_Segment_: A portion of a path between slashes. The path `/a/b/c` has three segments: `a`, `b`, and `c`. In its string representation, the segments of a path are URL-encoded.

_Submit_: (of an update) to be sent to the driver for subsequent execution.

_Trigger_: to produce a _notification_ that an update has affected part of the state tree, and that corresponding hooks should run.

