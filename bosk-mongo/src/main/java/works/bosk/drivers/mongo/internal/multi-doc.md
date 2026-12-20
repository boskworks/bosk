
## Design principles

### _Sequoia_ and _Pando_ formats

The existing format is called _Sequoia_, and stores the entire state tree in one big document.
Aside from `refurbish`, it doesn't need multi-document transactions.

The multi-document format is called _Pando_, and stores the state tree using one "root" document,
plus a number of separate documents corresponding to nodes that are entries in particular
`Catalog` or `SideTable` nodes configured to be stored separately.

### Manifest is the system of record for layout

A `MongoDriver` will accept a configuration describing the desired database layout.
However, if the database already exists, this is ignored, and the layout from the `manifest` document is used instead.
(In this way, the layout acts like the `initialState`.)

Any change to the `manifest` document probably triggers the bosk to be reloaded
the same way as for `initialState`.

### Scattering and gathering are done by mutating Bson objects

A single bosk update can correspond to multiple database writes,
and conversely, multiple change events can correspond to a single bosk update.
We refer to these as "scattering" and "gathering", respectively.

Scattering is done in these steps:
1. Serialize the bosk state into Bson as usual
2. Mutate the Bson to separate it into multiple Bsons based on the database layout
3. Write the objects in bottom-up order

Gathering is done in these steps:
1. Receive all the change events and buffer them, bottom-up, ending with the top Bson object
2. Mutate the top object to include all the other objects
3. Deserialize the Bson into bosk state as usual

### Limitations

There are some decisions we can make initially that will simplify the implementation.
We might find ways to overcome these limitations in the future.

#### Deleted nodes can be left behind

Suppose a Catalog is configured to use a separate collection, and it contains objects `A` and `B`.
Then an update arrives to replace that with `A` and `C`.
The driver is allowed to leave the `B` document intact.

Dangling documents can be cleared via `refurbish()` if desired.

An explicit `submitDeletion` shouldn't leave the target document behind,
but is allowed to, if it finds some other way to communicate the deletion via change streams.

## Database contents

A Pando-formatted database, like a Sequoia-formatted one, stores the bosk state in a single collection.
The collection is named `boskCollection` by default, and can be renamed with `MongoDriverSettings.collection()`.

#### Document `manifest`

Fields:
- `version`: a "major version" integer that is incremented whenever there are breaking changes to
the conventions for the manifest document itself
- `epoch`: a UUID that changes when the collection is initialized or refurbished into another format; every state document carries the same value
- Variants: only one of the following fields is permitted:
- `sequoia`: an empty document signifying that the database contents are stored in accordance with the Sequoia format
- `pando`: a document containing a `graftPoints` field which describes how the state tree is to be carved up into documents

#### Document `|`

This is the root document.

Fields:

- `_id`: always `|`
- `state`: the bosk state
- `epoch`: matches the manifest's
- Any graft points (Catalogs or SideTables) map IDs to the value `true` (rather than containing the actual tree node)
- `lockId`, `writeId`: markers; see below
- `diagnostics`: the diagnostic attributes from the most recent update for which this document was topmost

#### Sub-part documents

- `_id`: a pipe-delimited BSON path to the location of this document's state within the overall BSON structure
- `state`: the state of the particular node represented by this document
- `epoch`: matches the manifest's
- `writeId`: a fresh marker; see [Markers](#markers)

Often, the BSON path for a particular state tree node looks like its bosk path with slashes replaced by pipe characters.
They will differ for nodes under `SideTable` nodes,
because the BSON representation for those nodes adds an additional field `valuesById`.

Replacing a whole entry rewrites each of its sub-parts, whether or not the
sub-part's state changed, because the change events for those documents are
what let the receiver gather the new value. Each sub-part is written with a
single upserting replace, which produces an `INSERT` or a `REPLACE` carrying
the full document.

The server may report an update operation as a `REPLACE` when that
representation is more concise, so a pre-delete marked `pdel:` can arrive as
either an `UPDATE` or a `REPLACE`. The receiver identifies sub-parts by their
`part:` role, not by operation type, so a `REPLACE` pre-delete does not enter
the gather. Conversely, a replacement operation is currently reported as an
`INSERT` or `REPLACE`; a `part:` event arriving as an `UPDATE` is rejected,
because an update event has no full document for the receiver to gather.

#### Markers

Every state document carries the collection's `epoch`, and every write that
stores state gives it a fresh `writeId` (`last:`, `part:`, or `pdel:` plus an
ObjectId). A pre-delete update is marked `pdel:`. The transaction's last write is
marked `last:`; every other state write is marked `part:`. That includes each
sub-part write, even when its state is unchanged: an identical replacement
produces no change event, and the receiver needs the full document of every
sub-part to assemble the replaced state.
The **topmost** document changed by an update — the shallowest document whose
`state` field changes — also gets the current diagnostics.
The receiver recognizes the transaction's last write as the event carrying a
`last:` writeId, and treats it as the topmost document's write; the writer sends
the topmost document last. Sub-part writes carry `part:` and pre-deletes carry
`pdel:`; neither is the last write. A `DELETE` cannot carry a marker at all.
The identifier must merely be different each time: MongoDB reports only fields
whose value changed.

A transaction that reads a document to decide whether to write elsewhere sets
that document's `lockId` to a fresh ObjectId, making the transaction a writer of
the document so concurrent writers conflict. Its value is never interpreted.

Every transaction of the driver's own ends with a `last:` write, including
refurbish, whose state writes end with the root's last write. A hand-written
transaction that ends without one leaves only its earlier events queued. If
those are sub-document deletions, they do not affect the assembled state. If
they include a deletion of the root document, the receiver rejects it as soon
as it arrives and reloads, because only a format-changing refurbish deletes the
root.

Replacing a whole entry that a graft point stores separately is an update of the
entry's document: its `writeId` is refreshed and the container is not written,
so the entry's document is the topmost document of the transaction. If the
container has no stub for the entry, the entry is being created: its document is
replaced, and the container's stub is added as the transaction's topmost write.
Deleting an entry leaves its document behind but removes the container's stub
(see [Deleted nodes can be left behind](#deleted-nodes-can-be-left-behind)), so
the presence of the document alone does not mean the entry exists.

`flush()` does not scan the state documents. It reads the manifest and root with
local read concern to confirm that the collection has not been rewritten, then
waits for the change receiver to submit every state write at the target cluster
time, probing the change stream from the receiver's submitted frontier. The
frontier includes the `last:` `writeId`s submitted at that time, so writes from
different transactions that share a cluster time remain distinct. Grafted
updates therefore do not make a flush scan the whole collection.
