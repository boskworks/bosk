## Bosk-mongo developer's guide

This guide is intended for those interested in contributing to the development of the `bosk-mongo` module.
(The guide for developers _using_ the module is [USERS.md](../docs/USERS.md).)

### Introduction and Overview

`MongoDriver` is an implementation of the `BoskDriver` interface,
which permits users to submit updates to the bosk state.
As with any `BoskDriver`, the changes are applied asynchronously,
and some time later, the user can perform a read of the bosk and will see the updates.

Note, in particular, that `BoskDriver` is not concerned with read operations.
In bosk, all reads are served from the in-memory replica of the bosk state via `Reference.value()`,
and they never perform any database operations or other I/O.
Consequently, `MongoDriver` is concerned only with
(1) initializing the bosk's in-memory replica of the state from the database, and
(2) implementing state updates.

Like most drivers, `MongoDriver` acts as a stackable layer on top of another _downstream_ `BoskDriver`.
Drivers are expected to implement the `BoskDriver` semantics, describing the desired updates to the downstream driver.
From this description alone, a driver that simply forwarded all method calls to the downstream driver would be a valid implementation, but not an interesting one.
Real drivers aim to imbue a bosk with additional attributes it would not otherwise have.
In the case of `MongoDriver`, these additional attributes are:
- _replication_: multiple bosks can connect to the same MongoDB database, and any updates made by one bosk will be reflected in all of them; and
- _persistence_: `MongoDriver` allows an application to be shut down and restarted, and will find the bosk restored to the state it had at the time it shut down.

`MongoDriver` achieves these goals by implementing each update in two steps:
1. The bosk update is translated into a database update, and written to MongoDB. (It is _not_ forwarded to the downstream driver!)
2. Change stream events from MongoDB are translated back into bosk updates, and sent to the downstream driver.

Replication is achieved naturally by MongoDB when two or more `MongoDriver`s connect to the same database,
since the change stream will include all updates from all drivers; and
persistence is achieved by having
`MongoDriver` read the initial bosk state from the database during `Bosk` initialization (in the `initialRoot` method).

Note in particular that there must be no direct connection between the `MongoDriver` update methods and the downstream driver:
updates are always propagated downstream driven by change stream events.
(The `initialState` and `flush` methods are different: they're not update methods
and they are inherently synchronous.)

While conceptually simple, the real complexity lies in fault tolerance.
An important goal of `MongoDriver` is that if the database is somehow damaged and then repaired,
`MongoDriver` should recover and resume normal operation without any intervention.
This means `MongoDriver` must deal with a multitude of error cases and race conditions,
which add complexity to what would otherwise be a relatively straightforward interaction with MongoDB.
The MongoDB client library itself does an admirable job of fault tolerance
on its own for database reads, writes, and DDL operations;
but once the change stream is added to the mix, things get complicated,
because the change stream cannot operate in isolation:
change stream initialization and error handling must be coordinated with database reads
so that no change events are missed.

To manage this complexity,
a `MongoDriver` is actually composed of several objects with different responsibilities.
The format-specific database interactions are implemented by a `FormatDriver` object,
which rests on a kind of framework shell object called `MainDriver` that deals with
initialization, error handling, logging, database transactions, and coordination between threads.
Change stream connectivity and cursor maintenance are handled by a `ChangeReceiver` object,
which works with `MainDriver` through the `ChangeListener` interface.
`MainDriver` discards and replaces the current `FormatDriver` when the driver learns that
the database format or contents no longer match what the driver understands,
which allows `FormatDriver` to be largely ignorant of fault tolerance concerns:
`FormatDriver` can simply throw exceptions when errors occur, and let `MainDriver` handle the recovery operations.

### Operational resilience

Operationally, a bosk-mongo application should be no harder to run than a JPA application.
If the database goes away and comes back, the application recovers without an operator, a restart, or a special startup sequence:
the client reconnects, the receiver resumes the change stream or reloads the state and rebuilds the state tree,
and normal operation resumes.
That is a resilience property worth the effort.
Conversely, there is a limit we accept:
while the database is misbehaving, an individual write may fail,
and we do not spend effort making it succeed anyway.
The caller gets a retryable failure and decides when to try again.
Accepting that limit keeps the driver predictable and the implementation small.

We can state this as a set of properties that a running `MongoDriver` is expected to maintain:

- **Detection**: the driver notices when its understanding of the database is no longer valid,
  whether that arrives as a disruptive change stream event, an update or flush observing a format change,
  or a failed database operation.
- **Recovery**: after a connectivity failure, the driver resumes the change stream from its saved position
  without reloading state or replacing its format connection.
  When its understanding of the database is no longer valid, it reloads the state, re-detects the format,
  re-establishes the format connection and change stream,
  and resumes both change propagation and update submission, without operator or developer intervention.
- **Convergence without a flush ritual**: an application that never calls `BoskDriver.flush()` still converges;
  updates made elsewhere eventually appear, and repairs to a damaged database eventually take effect.
  `flush()` is a genuine synchronization tool for callers that need to wait for pending updates,
  but the driver itself must not quietly depend on anyone calling it.
  The corollary is the same one that motivates the rest of bosk:
  if the application appears to work, the developer wrote it correctly.
- **No restart required**: recovery is a property of a running driver,
  not of constructing a new `Bosk`.

One subtlety is worth calling out because it is easy to get wrong:
a flush that cannot complete triggers a reconnect and reload.
That is a strong form of recovery, and it can mask a problem
that a driver whose application never flushes must still detect on its own,
by change stream processing or when the state is reloaded.

A consequence for tests:
the driver's behaviour when `flush()` is never called is the ordinary case, not an exotic one,
so it deserves explicit coverage.

### Major components

A `MongoDriver` instance comprises a small cluster of objects that cooperate to deliver the desired functionality.

The top-level coordination is implemented by `MainDriver`, which serves as a kind of harness for the rest of the objects.
`MainDriver` is concerned with initialization, error handling, and coordination between threads.

The actual core implementation of driver semantics is mostly contained in `FormatDriver` implementations,
which handle the translation from bosk updates to MongoDB updates
and from MongoDB changes back to bosk updates passed to the downstream driver.
A `FormatDriver` describes each update as an `UpdateOperation`; it does not execute the operation itself.
`MainDriver` manages the lifecycle of its `FormatDriver` object,
and has exactly one at any given moment.
When the database format or the correspondence between the database and the in-memory state is no longer valid,
`MainDriver` can respond by discarding the `FormatDriver` and creating a new one.

Update execution is handled by `UpdateDriver`, which `MainDriver` creates and replaces together with the
`FormatDriver`. `UpdateDriver` asks its `FormatDriver` for an `UpdateOperation`, runs it in the right kind of
session, and classifies database failures: failures before a write is dispatched are rethrown without
disconnecting, leaving transient failures for `MainDriver` to retry; after a write is dispatched, transient
failures become `RetryableUpdateException`, while other failures disconnect and are rethrown.
The split lets the format driver decide whether an operation touches one document or several,
while one place owns the session and transaction
lifecycle. Neither `MainDriver` nor `FormatDriver` needs to know how to commit a transaction for an update.

The management of the change stream, by which `MongoDriver` learns of changes to the database,
is governed by `ChangeReceiver`, which houses the background thread responsible for
opening cursors, waiting for events, forwarding them to a `ChangeListener`,
and handling cursor and connectivity failures.
The `MainDriver` provides the `ChangeListener` implementation that coordinates the change stream
with the current format connection, deciding what each event means and how the stream should resume.
The concepts of format connection lifetime, cursor maintenance, and resumption are described in more detail
under [Format connections and cursors](#format-connections-and-cursors).

### The `MongoDriver` interface

The `MongoDriver` interface extends the `BoskDriver` interface with two additional public methods, described below.

#### `refurbish`

The `refurbish` rewrites the entire database contents in the preferred format.
This supports evolution of the format, as well as evolution of the schema (the bosk state tree layout).
Users of `MongoDriver` use `MongoDriverSettings` to configure their preferred format options,
but if the database already exists, its format must take precedence.
The intent of the `refurbish` method is to overwrite the database contents so they are freshly serialized using the preferred format.

Conceptually, calling `bosk.driver().refurbish()` is very much like
calling `bosk.driver().submitReplacement(bosk.rootReference(), bosk.rootReference().value())`,
thereby replacing the entire database contents with a freshly serialized version.
However, there are three major differences between `refurbish` and this read-then-write operation:

1. `refurbish` is atomic, while read-then-write is not, and could be subject to the _lost update problem_;
2. `refurbish` changes the database to the preferred format specified in the `MongoDriverSettings`, while read-then-write preserves the current format; and
3. `refurbish` updates and modernizes the internal metadata fields, while read-then-write does not.

The implementation of `refurbish` uses a multi-document transaction to read, deserialize, re-serialize, and write the database contents atomically.

A refurbish that changes the format deletes the old root,
so connected drivers reload into the new format.
A refurbish that keeps the same database format updates the root document in place.
It removes top-level fields the current code no longer recognizes, including `lockId`;
the receiver ignores those metadata removals.
Connected drivers therefore process the resulting writes without reconnecting.

The MongoDB client library retries the transaction on transient failures within its timeout budget, which scales with `timescaleMS`,
and retries commit attempts whose result is unknown.
A failed `refurbish` transaction is reported to the caller without disconnecting the current format connection.
If the transaction committed, the change stream tells the receiver about the rewritten documents;
if it did not commit, the existing format connection remains valid.
The caller can retry `refurbish` later.

 **Format-specific document IDs**: Races with a concurrent `refurbish` can cause a write from one format to be interpreted under another format's semantics, corrupting the database. To prevent this, formats should only write to document IDs whose meaning is the same in all formats (like `!Manifest`).

#### `close`

The `close` method shuts down a `MongoDriver` when the application is finished with it.
This is not often used in application, where usually a `Bosk` is a singleton
whose lifetime coincides with that of the application.
However, `close` is useful in unit tests,
to stop the operation of one driver so it doesn't unduly interfere with the next one.

`close` is done on a best-effort basis, and isn't guaranteed to cleanly shut down the driver in all cases.
In some cases, `close` can initiate an asynchronous shutdown that may not complete before `close` returns.

### The `FormatDriver` interface

The `FormatDriver` interface describes the objects that do all _format-specific_ logic.
By "format" here, we mean the exact way in which the bosk state is mapped to and from database contents.
It does not implement `BoskDriver`: the update methods instead return an `UpdateOperation`, which
`UpdateDriver` executes. That keeps the format-specific decision about which documents an update touches
separate from the session and transaction lifecycle.

The `MainDriver` creates the appropriate `FormatDriver` subclass
based on the database contents, as described in its manifest document.
By design, if anything goes wrong in any part of the `FormatDriver` code,
including unforeseen exceptions,
the `FormatDriver` can be discarded and a new one created,
re-establishing the correspondence between the database and the in-memory bosk state.

This approach simplifies the implementations of the `FormatDriver` (which are already complex enough!)
by freeing them from the need to handle myriad unexpected or rare situations;
instead, the `FormatDriver` can simply crash and be replaced.

There are three ways in which a `FormatDriver` builds on the functionality of other `MongoDriver` classes, described below.

#### `loadAllState` and `writeAllState`

The first feature that distinguishes a `FormatDriver` from a `MongoDriver`
is that two of the most challenging `MongoDriver` methods don't need to be implemented at all.

There are two `MongoDriver` methods that present special challenges to `FormatDriver`:
- `refurbish` requires cooperation between two potentially different formats, so it can't be implemented by any individual `FormatDriver`; and
- `initialRoot` requires cooperation between loading the database and opening a change stream cursor, and most of the complexity here is not format-specific.

For these reasons, `FormatDriver` does not implement these two methods,
but instead implements two simpler methods:
- `loadAllState` performs a database read of the entire bosk state, and returns it; and
- `writeAllState` performs a database write of the bosk state documents.

The manifest document, which declares the format of the collection contents, is written by
`MainDriver` rather than the `FormatDriver`: it's format metadata (and format detection is
already `MainDriver`'s job), while the state documents are format-specific content.

Given these two methods, `MainDriver` does the following:
- `refurbish` calls `loadAllState` on the detected `FormatDriver` and `writeAllState` on the desired `FormatDriver`, thereby translating the format from one to the other; and
- `initialRoot` calls `loadAllState` on the detected `FormatDriver` and, if the state does not exist, delegates `initialRoot` to the downstream driver, and passes the result to `writeAllState`.

When initializing the collection, `MainDriver` writes the state documents and the manifest
in a single transaction, so that a failure partway through initialization can't leave the
collection half-initialized (state documents with no manifest, or vice versa).

In this way, two complex bosk operations filled with error handling and inter-thread coordination
are reduced to simpler database operations easily implemented by the `FormatDriver`.

#### `submit*` and `UpdateOperation`

The `FormatDriver` update methods do not write to the database. They return an `UpdateOperation` describing
the database work for one Bosk update. This is not necessarily one MongoDB update command: executing it may
issue a mix of updates, replacements, inserts, deletes, and reads. There are two kinds:

- `AtomicUpdateOperation` attempts one logical document write in a retryable-write session. It reports what
  happened as an `AtomicUpdateOperation.Outcome`: `Done` if the attempt matched a document, `NothingChanged` if
  it matched nothing, or `NeedsTransaction` carrying one `TransactionalUpdateOperation`, which the driver runs
  once in a transaction on the same session. `UpdateDriver` checks the format whenever an update is
  `NothingChanged`, because a write that matched nothing may have missed because the collection was refurbished
  to another format. The check reads the manifest from the primary: a majority read from a lagging secondary
  is durable but can still name the old epoch, which would make the driver drop the update.
- `TransactionalUpdateOperation` runs inside a multi-document transaction and returns `COMMIT` or `ABORT`.
  It must derive its decisions from database contents on each attempt, because the client library may replay it
  after a transient transaction error.

The design goal is: **atomic iff the operation performs exactly one document write, and every precondition can
be expressed in that write's filter.** The update result (`matchedCount`) then tells us whether the write
matched a document. If the result has to drive further writes or a rollback decision, the operation is
transactional.

The format driver chooses the kind because only it knows how many documents the update touches and whether
its preconditions span documents. Pando currently uses atomic operations for field and root replacements that
do not scatter, field deletions, and conditional operations whose precondition is in the same document as the
write. Whole graft-point-entry operations, replacements that scatter into sub-documents, and cross-document
preconditions remain transactional. A graft-point container's stub set remains the authoritative membership
and ordering; operations that may add or remove a stub stay transactional.

`UpdateDriver` opens the session, runs the atomic attempt, runs an optional fallback transaction, applies
transaction outcomes, and classifies failures: before a write is dispatched, failures are rethrown without
disconnecting, leaving transient failures for `MainDriver` to retry; after a write is dispatched, transient
failures become `RetryableUpdateException` and other failures disconnect and are rethrown.
Operations must not create, commit, or abort sessions or transactions themselves;
they receive the live `SessionCollection`, which is bound to the current session.

#### State document fields

Every state document carries the `state` payload plus metadata that the driver needs:

| Field | Purpose |
| --- | --- |
| `_id` | The document's location in the conceptual state tree, so change stream events identify it |
| `epoch` | A per-document copy of the manifest's epoch, a UUID that changes when the collection is initialized or refurbished into another format. Writes include it in their filter, so a stale write matches nothing instead of corrupting a document whose format it does not understand. |
| `lockId` | Makes a transaction that read the document a writer of it, so a concurrent writer conflicts |
| `writeId` | A fresh identifier written by each write that stores state: the transaction's last write, every sub-part write within it, and pre-delete updates. It is prefixed `last:`, `part:`, or `pdel:` by role. Its presence makes the write visible in the change stream even when the state is unchanged, and the `last:` prefix marks the transaction's last write, which is also the topmost document's write. The Pando receiver decides by that prefix and never orders or compares identifiers |
| `diagnostics` | The `BoskContext` attributes of the write, for hooks |

The `lockId` field follows MongoDB's
[In-progress Transactions and Stale Reads](https://www.mongodb.com/docs/manual/core/transactions-production-consideration/#in-progress-transactions-and-stale-reads).
MongoDB transactions are snapshot-isolated and detect only write-write conflicts, so a value read from one
document can change before the transaction writes another. A conditional write whose precondition is in a
different document therefore checks and locks that document in one update: the filter tests the precondition,
and the update writes `lockId`. The transaction is now a writer of that document, so a concurrent writer waits
or forces a retry, and a match failure means the precondition does not hold. Commit or abort releases the
lock; there is no separate unlock. `onEvent` ignores lock-only updates, because they do not change the state.

Conditional creation needs no lock: its condition is about the stub or field it is creating, and the write
re-checks that itself. The ancestor-chain check for a nested graft point is not re-checked, so a concurrent
deletion of an ancestor can leave an orphan document behind, but the entry does not become visible in the
state.

The logical-existence check for a cross-document precondition's entry is also not locked. If it reports the
entry absent, the update does nothing, which is always safe; if it reports it present, a concurrent deletion
can be treated as happening after the update, so locking the ancestor chain would buy nothing.

#### `onEvent` and `markSubmitted`

The third feature that distinguishes a `FormatDriver` from a `MongoDriver`
is that `FormatDriver` is expected to respond to change stream events.

The `onEvent` method is called by `MainDriver.Listener` for each event it accepts.
The `FormatDriver` is expected to perform the appropriate operations in order to communicate the change to the downstream driver;
or else it can throw `UnprocessableEventException`, which causes the driver to reload the state
and replace the current `FormatDriver`.

If instead the collection has been rewritten, `onEvent` throws
`CollectionRewrittenException`: a manifest that describes a different format,
or a deleted root state document.
This is expected rather than exceptional;
it happens in particular when another bosk refurbishes the collection into a different format.
The driver replaces the format connection and reloads the state without treating it as a problem.

The `FormatDriver` keeps a `FlushBarrier` that records the frontier of the last
event whose changes have been submitted downstream.
A frontier is a cluster time plus the set of `last:` `writeId`s submitted at
that time. MongoDB can put events from different transactions at the same cluster
time, so the `writeId` distinguishes state writes that share a time; the barrier
never orders or compares the identifiers themselves.
The barrier has no frontier until the driver marks the initial state's frontier with
`markLoaded`: the snapshot's cluster time, or the commit that initialized the collection.
A loaded frontier includes every state write at its time.
Pando advances the frontier when it submits a transaction at its last
write, using that write's cluster time and `writeId`. A standalone state event
is submitted at itself, and an event that changes no state contributes no
frontier. Sequoia advances it for each root-document state event it processes.
`flush()` first reads the manifest and root with local read concern to confirm
the collection has not been rewritten, then captures the frontier and probes the
change stream for state writes at or after it, waiting for the receiver to
submit every `writeId` the probe finds at the target time.
The flush uses one deadline for its operations rather than a duration per
operation, so the timeout doesn't multiply with the number of operations.
The epoch reads are deliberately outside it: they are a fixed pair, and each is
bounded by the client's operation timeout.
Those reads make a flush fail and reload when it can no longer follow the
collection: another format has a different epoch, and a root deleted without
replacement is missing. A same-format refurbish keeps the epoch and updates the
root in place, so its root write is a state write that the flush waits for
normally.
The write a Pando flush waits for is a `last:` write; in Sequoia it is the
root document write.
An acknowledged write is already in the oplog when `flush()` begins, because
writes use `WriteConcern.MAJORITY` and change streams report only
majority-committed changes; the probe starts at the barrier frontier on the
first read, and later where the previous read finished, so it covers anything
the receiver has not submitted yet without reading the same updates twice.
A write made directly to the database is outside that guarantee: if it is invalid,
the receiver eventually rejects it and reloads, but a flush need not wait for that.

Flushes that call at the same time share one read of the change stream. A flush
that arrives while a read is in flight waits for
the next one, because that read began before the flush called, so its frontier
can be behind the flush's writes. Every flush waiting when a read begins shares
its frontier, and each then waits for that frontier on the barrier separately,
with its own deadline. The barrier chooses which read serves a flush and the
driver supplies the read, so the barrier stays independent of the format. An
idle bosk holds no probe cursor, because each read opens and closes its own.

Each read starts where the previous one finished, or at the receiver's frontier
if that is newer. A burst of flushes therefore reads each event once, rather
than each read starting over from a receiver that has not caught up yet. The
barrier remembers the last frontier a read reported for that purpose.

A flush that fails, for example because the primary stepped down, is tried once
more. A database failure does not disconnect the driver: MongoDB has already
retried the failed read once, and the receiver manages its own connection, so
the flush simply runs again, waiting for a new format driver if the receiver is
reloading. That includes a request error such as an authorization failure:
reloading cannot fix it, and it says nothing about the format connection.
A timeout is different: it means the receiver did not reach the
frontier the flush asked for within the budget, and reloading is the dependable
recovery. So is a flush that finds the database content no longer matches this
driver, because then the receiver must reload before the state can be trusted.
A step-down therefore usually reaches the caller as a slow flush rather than an
exception; only a second failure is reported, as `RetryableFlushException` when
the cause is retryable.

Updates take their own approach. Bosk enables MongoDB retryable writes, so the
client retries a failed single-document write itself with the same
retryable-write identity, and `withTransaction` retries transaction failures
and unknown commit results. Bosk still works if `retryWrites` is off, but then
more transient update failures reach the caller.

Bosk retries an update attempt itself only when the previous attempt definitely
did not apply: the driver was disconnected, no write was dispatched to the
MongoDB client during the attempt, or a format change made the write miss.
A failure before any write was dispatched cannot have changed the collection,
so a transient failure is retried by `MainDriver` and any other failure is
rethrown to the caller without disconnecting.
A failure after a write may have been dispatched is
not replayed with a new retryable-write identity, because that could apply the
update twice if another update re-establishes a conditional precondition. A
transient failure in that case reaches the caller as `RetryableUpdateException`,
which leaves the driver connected, and the update may already have been applied.
Any other failure after a dispatched write disconnects and is rethrown.
Write-conflict exhaustion is reported as `RetryableUpdateException` as well.

Flush's reads must come from the primary.
Every write reaches the primary before it's acknowledged, so the primary is the
only node guaranteed to reflect them all; a secondary can trail writes the client
has already seen acknowledged, and a flush that read from one could return before
those writes were applied.
So `SessionCollection.fromPrimary` sets the read preference explicitly instead of
inheriting the client's, and the epoch check and the probes both go through it.
The epoch check uses `findLatest`, a local read of the primary; the probes are
change streams, which report only majority-committed changes.
That's the strength a flush needs, because a write is acknowledged only once a
majority has it, while a local read could show changes that are later rolled back.
Read concern decides what's durable, not how current the answer is: a majority
read on a lagging secondary is still durable, and still behind.
Everything else, including the `ChangeReceiver`'s stream, follows the client's
configured read preference: a secondary there costs flush latency, because the
receiver falls behind, but not correctness.

Pando treats a deletion of the root state document as disruptive: `onEvent`
throws, and the receiver reconnects and reloads. Bosk deletes the root only when
refurbishing into another format, and a `DELETE` cannot carry a `writeId`, so a
root deletion means the collection has been rewritten by something else. A
format-changing refurbish deletes and rewrites the root in one transaction, so the
reload sees the new state. A transaction with no `last:` write—only deletes, or
only `part:` or `pdel:` writes—stays queued, and its changes never reach the
assembled state. A state write with no `writeId`, or an unrecognized one, is
rejected, and the driver reloads.

#### Division of responsibilities

Here is a summary of the responsibilities of `MainDriver`, `UpdateDriver`, and `FormatDriver`.

`MainDriver`:
- Determines when the database collection should be initialized
- Detects the format, instantiates the `FormatDriver` and its `UpdateDriver`, and publishes them with the load time and cursor start as the current format connection
- Ignores events on unrelated MongoDB databases and collections
- Implements `initialRoot` in terms of `loadAllState`
- Implements `refurbish` in terms of `loadAllState` and `writeAllState`
- Writes the manifest document when initializing the collection
- Runs enclosing polyfill initialization as separate retryable updates before submitting an update
- Replaces the current format connection when its understanding of the database format or contents is no longer valid
- Coordinates retries and reinitialization, replaying an update attempt only if no write was dispatched during it
- Debounces reinitialization requests

`UpdateDriver`:
- Executes the `UpdateOperation` produced by the current `FormatDriver`
- Owns update sessions and transactions: retryable writes for atomic operations, `withTransaction` for transactional ones and for an atomic operation's optional fallback
- Applies `COMMIT`/`ABORT` outcomes
- Tracks whether a write was dispatched in the session, so that a failure before dispatch can be retried safely while a failure after dispatch is never replayed
- Classifies session-creation failures by their cause
- Before a write is dispatched, rethrows failures without disconnecting, leaving transient failures for `MainDriver` to retry
- After a write is dispatched, reports transient failures as `RetryableUpdateException` and disconnects for other failures
- Does not handle reconnection, retries, polyfills, or state loading

`FormatDriver`:
- Implements `writeAllState` and `loadAllState`
- Describes updates as `AtomicUpdateOperation` or `TransactionalUpdateOperation`
- Interacts with the downstream driver, aside from `initialRoot`
- Implements `flush`
- Marks the cluster time through which it has submitted changes downstream
- Ignores events on unrelated documents within the bosk collection (like the manifest)
- Processes updates to the manifest itself
	- Throws `CollectionRewrittenException` if the manifest describes a different format than the one loaded
	- Can otherwise throw `UnprocessableEventException` at its discretion,
	  but must not do so for any changes from its own `writeAllState`
	  method (or the manifest written by `MainDriver` during initialization),
	  since this could lead to an endless loop of reinitialization.

#### `FormatDriver` implementation checklist

When your implementation is complete, you should be able to answer "yes" to the following questions:

- [ ] Do all the `MongoDriver` unit tests pass when they use your driver?
- [ ] Does your `onEvent` cope with any events generated by its own `writeAllState`?
- [ ] Do you use checked exceptions for all exceptions you want to handle internally?
- [ ] Do you have enough `LOGGER.debug` statements that a developer can tell which code ran?
- [ ] Does `loadAllState` throw `UninitializedCollectionException` when it detects that the collection has not yet been initialized?

### Format connections and cursors

A format connection represents the driver's understanding of the database.
It includes the database format and epoch, the snapshot from which the in-memory state was loaded,
the `FormatDriver` that interprets documents and events, the `UpdateDriver` that executes its updates,
and the position from which the change stream can resume.
It remains current until the driver observes that this understanding is no longer valid:
a change to the database format, a rewritten collection, an event the format cannot interpret,
lost change stream history, or an update or flush discovering that the format has changed.
Losing connectivity, or losing a cursor because of a step-down, timeout, or server restart,
does not invalidate the format connection or the in-memory state.
The driver opens another cursor and resumes from the saved position.

A cursor is just the transport for observing changes.
`ChangeReceiver` opens it, reads events from it, and closes it.
Cursor maintenance is orthogonal to the lifetime of the format connection:
a format connection can outlive many cursors, and the in-memory state tree remains available throughout.

#### Cursor start and resumption

The start of a cursor is represented by `CursorStart`:

- `Now` starts a cursor with no saved position.
  This is the state when there is no established format connection,
  so opening such a cursor is also the signal for the listener to load or initialize a format.
- `AtTime(loadTime)` starts a cursor from the cluster time of a loaded snapshot,
  before any change stream event has been consumed for that format connection.
- `AfterToken(resumeToken)` starts a cursor after an event that the listener has consumed.

When a format is loaded, the connection's start becomes `AtTime(loadTime)`.
The cursor is open before the state is loaded, so the events it delivers include some that the load already reflects.
`MainDriver.Listener` ignores events at or before `loadTime`;
replaying them would be at best wasted work, and at worst harmful,
because it would move the in-memory state backwards from the snapshot.
Those events are still consumed, though, and the saved start advances to `AfterToken`.
After any event is consumed, the connection's start is `AfterToken` for that event,
so a later cursor resumes after it.
An event that the listener rejects does not advance the start.

This is why the load is a snapshot read rather than a transaction.
A transaction is consistent too, but its operation time advances past the snapshot boundary,
so it gives nothing to compare events against.
A snapshot read reports the time of the snapshot itself, and that time is what `onEvent` filters on.

The resumption requirement belongs to the current format connection rather than to `ChangeReceiver`.
`MainDriver` stores it with the connection, so replacing the connection replaces its start requirement too.
This makes the lifetime of the saved position match the lifetime of the state it describes.
Consequently, `ChangeReceiver` does not need to be told when a format driver is discarded,
and a delayed event from an old connection cannot overwrite the start of a newer one.

#### `ChangeReceiver`

`ChangeReceiver` is the resilient stream substrate.
It owns the background thread, cursor opening and closing, reading events, reconnect timing,
and the classification of MongoDB cursor failures.
It knows about cursor mechanics, but not about format semantics, state loading, or what an event means to Bosk.
It gives the listener a stable environment in which it does not have to manage transient MongoDB failures or resume tokens.

Before opening a cursor, `ChangeReceiver` asks `ChangeListener.cursorStart()` how to start it.
The returned value is a snapshot for that attempt;
a concurrent replacement of the format connection installs a new start for later attempts
without changing a value already returned.
After opening the cursor, the receiver calls `ChangeListener.onCursorStarted(start)`
with the value it actually used, so the listener can decide what this cursor means to the current format connection.

The receiver also coordinates with `MainDriver.close()` around connection setup.
It holds a lock while `onCursorStarted` runs so that close waits for an in-flight setup to finish before interrupting the receiver,
avoiding interruption of a MongoDB command partway through a transaction.

#### `ChangeListener` and `MainDriver.Listener`

`ChangeListener` is the opinionated consumer at the boundary between stream mechanics and driver behavior.
`MainDriver.Listener` implements it for the current format connection.
The listener decides:

- which event kinds it is prepared to see, rejecting disruptive operation types and events without a cluster time;
- whether an event is to be applied, ignored, or rejected;
- whether a started cursor requires establishing a format or is continuing an existing one;
- where the format connection should resume the change stream.

When a cursor starts from `Now`, the listener loads or initializes the state and establishes the format connection.
When a cursor starts from `AtTime` or `AfterToken`, the listener leaves the existing format connection in place.
For each accepted event, the listener ignores it if it is at or before the loaded snapshot,
or forwards it to the current `FormatDriver`.
Returning normally from `onEvent` means the event has been consumed, including events deliberately ignored;
only then does the listener record its resume token as `AfterToken`.
Throwing means the event has not been consumed and the saved position does not advance.
The listener owns this position, so `ChangeReceiver` never needs to understand format state or resume tokens.

#### `MainDriver`

`MainDriver` is the coordinator and error-handling shell.
It owns the current format connection and replaces it atomically when necessary.
It also owns initialization, state publication, format detection, updates, flushes, and the startup failure modes.

Replacing the format connection is the one operation that invalidates a saved cursor position.
The replacement can start with evidence detected by the receiver,
or with an update or flush thread discovering that the format connection is stale.
Both paths converge on the same operation: close the old format connection,
install a disconnected one with a fresh `Now` start, and wake the receiver to establish a new connection.
`MainDriver` also protects the current connection from stale failures:
a failure from an old connection cannot tear down a newer one that has already recovered.

The disconnected driver represents the absence of an established format connection,
not a temporary loss of connectivity.
While a format connection is established, the in-memory state remains available,
and updates or flushes may fail retryably during an outage
without replacing the `FormatDriver` or rebuilding the state tree.

#### Failure handling

Recovery decisions depend on whether a failure is about connectivity
or whether it invalidates the driver's understanding of the format connection.

- A connectivity failure affects only the cursor.
  The format connection remains established, and the next cursor resumes from the saved start.
- A non-resumable change-stream error, such as an invalid resume token or lost change-stream history,
  means the saved position for an `AtTime` or `AfterToken` cursor is unusable.
  The receiver does not retry that position; it replaces the format connection and starts again from `Now`.
- A transient MongoDB failure, such as a step-down, timeout, or socket error, can clear
  and leaves the saved position worth retrying.
  So does a non-position failure such as an authorization error: it says nothing about the saved position,
  and retrying the same start resumes without reloading once the condition clears.
  The receiver waits and tries the same start again.
- A MongoDB request error in a flush read, or in an update before any write is dispatched,
  says nothing about the format connection: a transient failure is retried, and any other request error
  goes to the caller without disconnecting.
  A non-transient failure after an update write was dispatched disconnects conservatively,
  because the write's outcome may be unknown.
- Evidence that the format itself is invalid, such as an unprocessable event, a rewritten collection,
  or an update or flush observing a format change, replaces the format connection regardless of connectivity.
- Before a format connection is established, failures follow the `FAIL_FAST` or `DISCONNECT` initialization mode.

`ChangeReceiver` classifies cursor failures and passes their consequences through `ChangeListener`.
`MainDriver` handles the consequences that affect the format connection.
`FormatDriver` is unaware of all of this: it validates and interprets events for its format
and throws when it cannot, leaving cursor lifecycle, connectivity recovery, and resumption tokens to the components above it.

#### Concurrency and ownership

Cursor reads and event delivery happen on the `ChangeReceiver` thread.
Only `MainDriver.Listener` advances the saved position, and it does so only after an event has been consumed.
Driver replacement can happen from an update or flush thread;
it replaces the whole format connection, including its resumption requirement,
rather than mutating a shared position.
A `CursorStart` sampled by the receiver remains safe for the cursor attempt in progress
because the old connection is discarded rather than changed underneath it.

`MainDriver` and `ChangeReceiver` have a lifetime that coincides with that of the `Bosk`.
`FormatDriver`, `UpdateDriver`, and `FlushBarrier` have the lifetime of the format connection,
which can span many cursor replacement cycles.

### Miscellaneous development notes

Whenever possible, all error conditions handled internally are signaled by checked exceptions,
meaning the Java compiler can help us ensure that we have handled them all.
In general, we do not shy away from defining new types of exceptions,
erring on the side of adding a new exception for clarity rather than reusing an existing one.

Testing is performed by JUnit 5 tests using Testcontainers and Toxiproxy.
Testcontainers allows us to verify our database interactions against an actual MongoDB database,
while Toxiproxy allows us to induce various network errors and verify our response to them.
(Mocks are not generally suitable for testing error cases,
since the precise exceptions thrown by the client library are not well documented,
and since they are runtime exceptions, we get no help from the Java compiler.)
We have developed a few of our own JUnit 5 extensions to make this testing more convenient,
such as `@InjectedTest` and `@DisruptsMongoProxy`.

#### Test probes

Tests that need to coordinate with the driver's internals, usually to induce a race
condition deterministically, do so through `MainDriver.TEST_PROBES`, a
`ThreadLocal<TestProbes>` that `MainDriver` reads when it is constructed and captures
into a final field.
Because of this, a test must install its probes on the same thread that constructs the `Bosk`
(and hence the `MainDriver`); from then on the probes apply on every thread that later
does database work. All probes are no-ops by default; a test starts from `TestProbes.noop()`
and uses the `with` methods to set the ones it needs. The probes are:

- `clientFactory` controls creation of `MongoClient`s. Most notably, it lets tests reuse a
  single client across many test bosks, since tests create clients at a furious rate and
  can overwhelm the operating system's management of ephemeral ports.
- `listenerFactory` interposes on the `ChangeListener` so tests can observe, alter, or
  inject change stream events.
- `prePublicationWaitAction` runs before the driver acquires the lock to wait for
  publication of a new `FormatDriver`. It lets a test induce a race where the driver is
  published and the waiting thread misses it.
- `beforeRefurbishDelete` runs before the refurbish transaction deletes the collection
  contents. It lets a test induce a race between a refurbish and a concurrent write.
- `findInterceptor` sees every database read (the `filter`, the `ReadOptions`, and the
  `DocCursor`) and may return a wrapped cursor. This is how a test pauses a read
  mid-stream: `WriteRaceTest`, for example, wraps the load's cursor in a
  `PausingCursor` that signals a `BlockingGate` after the first document and blocks until
  the test lets it proceed.
- `commitInterceptor` runs after each transaction commit attempt and may throw to simulate
  a commit failure. This is how a test exercises the commit-retry logic: throwing a
  `MongoException` with the `UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL` label causes the
  commit to be retried. The interceptor runs after the real commit so that the driver's
  own transaction state machine (which clears `hasActiveTransaction()` even when a commit
  reports an unknown result) runs first.

The coordinating primitive is `BlockingGate` (in `lib-testing`): the background operation
calls `signal()` when it reaches the blocking point and blocks on `awaitRelease(...)`,
and the test waits for the signal, does whatever it needs to do while the operation is
paused, and then calls `release()`.
Tests use gates, latches, and listener callbacks rather than sleeping or polling; timeouts
on those waits are only hang guards. Tests should use `SHORT_TIMESCALE` when they exercise
a situation in which the time interval expires, and `LONG_TIMESCALE` when they expect
operations to proceed without timing out, though a few tests need a specific intermediate
value for their timing.

These probes cover the interleavings we care about without wrapping the `MongoClient`.
Fault injection is a separate concern. For errors that arise in our own code (such as
transient transaction errors, which the driver retries based on error labels), a probe
that throws is indistinguishable from a real failure. For network-level faults
(connection drops, partitions), we use Toxiproxy, as described above. Write conflicts
need no injection at all: the race tests induce them with two genuine concurrent
transactions.

#### Test deployments

Most tests use `SingleNodeMongoService`, a single-node replica set. A test that needs
several members, an election, or a receiver following a secondary uses
`MultiNodeMongoService` through `AbstractMultiNodeMongoDriverTest`: three
`mongod` processes in one container, two electable members and one delayed
replica. The container publishes each member on a host port chosen at startup,
so concurrent test runs and leftover containers do not collide. Those tests take
the `@MultiNodeMongo` resource lock, because an election or a changed member
affects every client of the deployment. Elections are forced with
`replSetStepUp`, so tests don't depend on MongoDB's election timers and the
replica set keeps its default heartbeat and election settings.

The delayed member is hidden, as MongoDB requires, so it is omitted from
`hello` and a replica-set client cannot select one by read preference. It is
reachable only by connecting directly to its port, and no test does that yet.

#### Logging guidelines

Log `warn` and `error` levels are likely to be logged by applications in production,
and so they will be visible to whatever team is operating the application that uses Bosk.
They should be written with a reader in mind who is not a Bosk expert, perhaps not even
knowing what bosk is, and should contain enough information to guide their troubleshooting efforts.

Logs at `info` levels can target knowledgeable Bosk users, and should aim to explain what
the library is doing in a way that helps them learn to use it more effectively.

Logs at the `debug` level target Bosk developers. They can use some Bosk jargon, though
they should also be helping new Bosk developers climb the learning curve. They should
allow developers to tell what code paths executed.

Logs at the `trace` level target expert Bosk developers troubleshooting very tricky bugs,
and can include information that would be too voluminous to emit under most circumstances.
Examples include stack traces for routine situations, or dumps of entire data structures,
neither of which should be done at the `debug` level. It can also include high-frequency messages
emitted many times for a single user action (again, not recommended at the `debug` level),
though this must be done cautiously, since even disabled log statements still have nonzero overhead.
