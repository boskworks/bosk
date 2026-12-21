package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.UpdateDescription;
import com.mongodb.client.result.UpdateResult;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.BsonDocument;
import org.bson.BsonInvalidOperationException;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.bson.BsonValue;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.BoskContext;
import works.bosk.BoskDriver;
import works.bosk.Identifier;
import works.bosk.MapValue;
import works.bosk.Reference;
import works.bosk.RootReference;
import works.bosk.StateTreeNode;
import works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import works.bosk.drivers.mongo.status.BsonComparator;
import works.bosk.drivers.mongo.status.MongoStatus;
import works.bosk.drivers.mongo.status.StateStatus;
import works.bosk.exceptions.FlushFailureException;
import works.bosk.exceptions.InvalidTypeException;

import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.project;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Filters.regex;
import static com.mongodb.client.model.Projections.fields;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.changestream.OperationType.INSERT;
import static com.mongodb.client.model.changestream.OperationType.REPLACE;
import static java.util.Collections.newSetFromMap;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.bson.BsonBoolean.FALSE;
import static org.bson.BsonBoolean.TRUE;
import static works.bosk.ReferenceUtils.isTaggedUnionCase;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.DONE;
import static works.bosk.drivers.mongo.internal.BsonFormatter.dottedFieldNameOf;
import static works.bosk.drivers.mongo.internal.DocumentFieldTracker.TrackedField.DIAGNOSTICS;
import static works.bosk.drivers.mongo.internal.FlushBarrier.Frontier;
import static works.bosk.drivers.mongo.internal.MainDriver.MANIFEST_ID;
import static works.bosk.drivers.mongo.internal.MongoFailures.CHANGE_STREAM_HISTORY_LOST;

abstract non-sealed class AbstractFormatDriver<R extends StateTreeNode> implements FormatDriver<R> {
	final RootReference<R> rootRef;
	final BoskContext context;
	final Formatter formatter;
	final SessionCollection collection;
	final BoskDriver downstream;
	final Duration flushTimeout;
	final Identifier epoch;

	final FlushBarrier barrier;

	final DocumentFieldTracker fieldTracker = new DocumentFieldTracker();

	public AbstractFormatDriver(
		RootReference<R> rootRef,
		BoskContext context,
		Formatter formatter,
		SessionCollection collection,
		BoskDriver downstream,
		Duration flushTimeout,
		Identifier epoch
	) {
		this.rootRef = rootRef;
		this.context = context;
		this.formatter = formatter;
		this.collection = collection;
		this.downstream = downstream;
		this.flushTimeout = flushTimeout;
		this.epoch = epoch;
		this.barrier = new FlushBarrier();
	}

	@Override
	public Identifier epoch() {
		return epoch;
	}

	@Override
	public MongoStatus readStatus() {
		try {
			BsonDocument dbState = readBsonState();
			var inMemoryState = formatter.object2bsonValue(rootRef.valueIfExists(), rootRef.targetType());
			var stateStatus = new StateStatus(
				formatter.bsonValueBinarySize(dbState),
				new BsonComparator().difference(inMemoryState, dbState)
			);
			return new MongoStatus(
				null,
				null, // MainDriver should fill this in
				stateStatus
			);
		} catch (InvalidCollectionContentsException e) {
			return new MongoStatus(
				e.toString(),
				null,
				null
			);
		}
	}

	@Override
	public R loadAllState() throws IOException, InvalidCollectionContentsException {
		BsonDocument stateDocument = readBsonState();
		if (stateDocument == null) {
			throw new IOException("No existing state in document");
		}

		try {
			return formatter.document2object(stateDocument, rootRef);
		} catch (BsonInvalidOperationException e) {
			// Only this exception means the data is bad; the others mean the code is bad.
			throw new InvalidCollectionContentsException(format(), "State document could not be decoded", e);
		}
	}

	@Override
	public void markLoaded(BsonTimestamp loadTime) {
		barrier.markLoaded(loadTime);
	}

	@Override
	public void markSubmitted(BsonTimestamp frontier, BsonString writeId) {
		barrier.markSubmitted(frontier, writeId);
	}

	abstract BsonDocument readBsonState() throws InvalidCollectionContentsException;

	/**
	 * @return a filter selecting the state document corresponding to {@code documentRef}
	 */
	protected abstract BsonDocument documentFilter(Reference<?> documentRef);

	@Override
	public BsonDocument rootDocumentsFilter() {
		return documentFilter(rootRef);
	}

	/**
	 * Applies one database update.
	 *
	 * @return true if the update matched at least one document
	 */
	protected boolean doUpdate(BsonDocument updateDoc, BsonDocument rawFilter) {
		BsonDocument filter = withEpoch(rawFilter);
		LOGGER.trace("| Update: {}", updateDoc);
		LOGGER.debug("| Filter: {}", filter);
		UpdateResult result = collection.updateOne(filter, updateDoc);
		LOGGER.debug("| Update result: {}", result);
		// A no-match is normal when a precondition fails or the target path does not
		// exist. It can also happen if the database has been refurbished, in which
		// case it should not be a no-op, and our caller must take the appropriate action.
		requireAcknowledged(result, filter, updateDoc, "Update");
		return result.getMatchedCount() >= 1;
	}

	/**
	 * The change to the topmost document of a transaction: it writes a fresh
	 * {@link DocumentFields#writeId writeId} with the {@code last:} role and
	 * records the current diagnostic attributes.
	 * <p>
	 * The writer sends this last, so the last event is the topmost write; the
	 * receiver relies on that order.
	 */
	protected BsonDocument topmostWrite() {
		return new BsonDocument("$set", new BsonDocument()
			.append(DocumentFields.writeId.name(), WriteRole.LAST.newWriteId())
			.append(
				DocumentFields.diagnostics.name(),
				formatter.encodeDiagnostics(context.getAttributes())
			)
		);
	}

	/**
	 * @return the diagnostic attributes last seen for {@code documentId}, or an
	 * empty set if none are known
	 */
	protected MapValue<String> diagnosticAttributesFor(BsonString documentId) {
		BsonDocument attributes = fieldTracker.getFieldAsDocument(
			documentId, DIAGNOSTICS);
		return attributes == null
			? MapValue.empty()
			: formatter.decodeDiagnosticAttributes(attributes);
	}

	protected static BsonString documentIdOf(ChangeStreamDocument<BsonDocument> event) {
		return event.getDocumentKey().getString("_id");
	}

	/**
	 * @return the event's {@code writeId}, or null if it has none
	 */
	protected static @Nullable BsonString writeIdOf(ChangeStreamDocument<BsonDocument> event) {
		BsonDocument fullDocument = event.getFullDocument();
		if (fullDocument != null) {
			BsonValue value = fullDocument.get(DocumentFields.writeId.name());
			if (value instanceof BsonString writeId) {
				return writeId;
			}
		}
		UpdateDescription updateDescription = event.getUpdateDescription();
		if (updateDescription != null && updateDescription.getUpdatedFields() != null) {
			BsonValue value = updateDescription.getUpdatedFields().get(DocumentFields.writeId.name());
			if (value instanceof BsonString writeId) {
				return writeId;
			}
		}
		return null;
	}

	protected void logNonexistentField(String dottedName, InvalidTypeException e) {
		LOGGER.trace("Nonexistent field {}", dottedName, e);
		if (LOGGER.isWarnEnabled() && ALREADY_WARNED.add(dottedName)) {
			LOGGER.warn("Ignoring updates of nonexistent field {}", dottedName);
		}
	}

	/**
	 * Adds this driver's epoch to the given filter, so a write planned
	 * against a format that has since been refurbished away matches nothing
	 * rather than landing in a document from another format.
	 */
	protected BsonDocument withEpoch(BsonDocument filter) {
		BsonDocument result = filter.clone();
		result.put(DocumentFields.epoch.name(), new BsonString(epoch.toString()));
		return result;
	}

	/**
	 * Verifies that a loaded state document carries the epoch the manifest
	 * declares.
	 *
	 * @throws InvalidCollectionContentsException if it doesn't
	 */
	protected void validateEpoch(BsonDocument document) throws InvalidCollectionContentsException {
		BsonString expected = new BsonString(epoch.toString());
		BsonValue found = document.get(DocumentFields.epoch.name());
		if (!expected.equals(found)) {
			throw new InvalidCollectionContentsException(format(), "Epoch mismatch on state document "
				+ document.getString("_id").getValue() + ": expected " + expected.getValue()
				+ " from the manifest, found " + (found == null? "nothing": found.asString().getValue()));
		}
	}

	/**
	 * Verifies that a change event carries this driver's epoch. A document
	 * with a different one means the database has been refurbished, so the driver
	 * must reload it.
	 *
	 * @throws CollectionRewrittenException if the event's document has a different epoch
	 * @throws UnprocessableEventException if the event modifies the epoch, which no valid update does
	 */
	protected void validateEventEpoch(ChangeStreamDocument<BsonDocument> event) throws CollectionRewrittenException, UnprocessableEventException {
		BsonDocument fullDocument = event.getFullDocument();
		if (fullDocument != null) {
			BsonString expected = new BsonString(epoch.toString());
			BsonValue found = fullDocument.get(DocumentFields.epoch.name());
			if (!expected.equals(found)) {
				throw new CollectionRewrittenException("State document " + documentIdOf(event).getValue()
					+ " has epoch " + found + ", but this driver is using " + expected.getValue(),
					event.getOperationType());
			}
		}
		UpdateDescription updateDescription = event.getUpdateDescription();
		if (updateDescription != null && modifiesEpoch(updateDescription)) {
			throw new UnprocessableEventException("Update modifies the epoch of " + documentIdOf(event).getValue(),
				event.getOperationType());
		}
	}

	private static boolean modifiesEpoch(UpdateDescription updateDescription) {
		String field = DocumentFields.epoch.name();
		List<String> removedFields = updateDescription.getRemovedFields();
		return updateDescription.getUpdatedFields().containsKey(field)
			|| (removedFields != null && removedFields.contains(field));
	}

	/**
	 * Checks that the epoch has not changed since this driver was initialized.
	 * <p>
	 * {@link UpdateDriver} calls this when an update changes nothing, because a
	 * write that matched nothing may have missed because the collection was
	 * refurbished to another format rather than because the update had nothing to do.
	 * <p>
	 * The read goes to the primary. A majority read from a lagging secondary is
	 * durable but can still name the old epoch, which would make the driver drop
	 * the update instead of reloading.
	 *
	 * @throws FormatChangedDuringUpdateException if the format has changed
	 */
	@Override
	public void requireFormatUnchanged() throws FormatChangedDuringUpdateException {
		try (var cursor = collection
			.findLatest(new BsonDocument("_id", MANIFEST_ID))
			.projection(fields(include(DocumentFields.epoch.name())))
			.limit(1)
			.cursor()
		) {
			if (!cursor.hasNext()) {
				throw new FormatChangedDuringUpdateException("Missing manifest document");
			}
			BsonValue value = cursor.next().get(DocumentFields.epoch.name());
			if (!(value instanceof BsonString manifestEpoch)) {
				throw new FormatChangedDuringUpdateException("Missing epoch in the manifest");
			}
			if (!manifestEpoch.getValue().equals(epoch.toString())) {
				throw new FormatChangedDuringUpdateException("The database epoch changed from " + epoch + " to " + manifestEpoch.getValue() + " while an update was in progress");
			}
		}
	}

	protected <T> BsonDocument replacementDoc(Reference<T> target, BsonValue value, Reference<?> startingRef) {
		String key = dottedFieldNameOf(target, startingRef);
		LOGGER.debug("| Set field {}", key);
		LOGGER.trace("| Set field {}: {}", key, value);
		BsonDocument result = topmostWrite();
		result.getDocument("$set").append(key, value);
		return result;
	}

	protected <T> BsonDocument deletionDoc(Reference<T> target, Reference<?> startingRef) {
		assert target.isDeletable(): "Cannot delete a non-deletable reference: " + target;
		String key = dottedFieldNameOf(target, startingRef);
		LOGGER.debug("| Unset field {}", key);
		return topmostWrite().append("$unset", new BsonDocument(key, BsonNull.VALUE));
	}

	/**
	 * Replaces {@code target} in one conditional update against {@code documentRef}.
	 * All preconditions are expressed in the filter, so the update result tells
	 * us whether the write matched without a separate read.
	 *
	 * @return true if the write matched
	 */
	protected <T> boolean replaceInDocument(
		Reference<T> target,
		BsonValue value,
		Reference<?> documentRef,
		@Nullable Reference<Identifier> precondition,
		@Nullable Identifier requiredValue
	) {
		BsonDocument filter = preconditions(target, documentRef, documentFilter(documentRef), precondition, requiredValue);
		return doUpdate(replacementDoc(target, value, documentRef), filter);
	}

	/**
	 * Creates {@code target} in one conditional update against {@code documentRef},
	 * provided the target field does not already exist.
	 *
	 * @return true if the write matched
	 */
	protected <T> boolean createInDocument(Reference<T> target, BsonValue value, Reference<?> documentRef) {
		BsonDocument filter = documentFilter(documentRef)
			.append(dottedFieldNameOf(target, documentRef), new BsonDocument("$exists", FALSE));
		filter = standardPreconditions(target, documentRef, filter);
		return doUpdate(replacementDoc(target, value, documentRef), filter);
	}

	/**
	 * Deletes {@code target} in one conditional update against {@code documentRef}.
	 *
	 * @return true if the write matched
	 */
	protected <T> boolean deleteInDocument(
		Reference<T> target,
		Reference<?> documentRef,
		@Nullable Reference<Identifier> precondition,
		@Nullable Identifier requiredValue
	) {
		BsonDocument filter = preconditions(target, documentRef, documentFilter(documentRef), precondition, requiredValue);
		return doUpdate(deletionDoc(target, documentRef), filter);
	}

	private <T> BsonDocument preconditions(
		Reference<T> target,
		Reference<?> startingRef,
		BsonDocument filter,
		@Nullable Reference<Identifier> precondition,
		@Nullable Identifier requiredValue
	) {
		if (precondition == null) {
			return standardPreconditions(target, startingRef, filter);
		} else {
			return explicitPreconditions(target, precondition, requireNonNull(requiredValue), startingRef, filter);
		}
	}

	/**
	 * An update that deliberately does nothing.
	 */
	protected static AtomicUpdateOperation noOp() {
		// Return DONE rather than NOTHING_CHANGED: the decision to do nothing is
		// already made, so there is no need to check whether the format changed.
		return _ -> DONE;
	}

	protected <T> BsonDocument standardPreconditions(Reference<T> target, Reference<?> startingRef, BsonDocument filter) {
		if (!target.path().equals(startingRef.path())) {
			String enclosingObjectKey = dottedFieldNameOf(target.enclosingReference(Object.class), startingRef);
			BsonDocument condition = new BsonDocument("$type", new BsonString("object"));
			filter.put(enclosingObjectKey, condition);
			LOGGER.debug("| Precondition: {} {}", enclosingObjectKey, condition);
			if (isTaggedUnionCase(target)) {
				// Only the active case is present, so requiring the case field to exist
				// makes replacing an inactive case a no-op, like any other nonexistent path.
				String caseKey = dottedFieldNameOf(target, startingRef);
				filter.put(caseKey, new BsonDocument("$exists", TRUE));
				LOGGER.debug("| Precondition: {} exists", caseKey);
			}
		}
		return filter;
	}

	protected <T> BsonDocument explicitPreconditions(
		Reference<T> target,
		Reference<Identifier> precondition,
		Identifier requiredValue,
		Reference<?> startingRef,
		BsonDocument filter
	) {
		BsonDocument result = standardPreconditions(target, startingRef, filter);
		result.put(dottedFieldNameOf(precondition, startingRef),
			new BsonDocument("$eq", new BsonString(requiredValue.toString())));
		return result;
	}

	protected static void requireAcknowledged(UpdateResult result, BsonDocument filter, BsonDocument change, String description) {
		if (!result.wasAcknowledged()) {
			LOGGER.error("MongoDB write was not acknowledged");
			LOGGER.trace("Details of MongoDB write not acknowledged:\n\tFilter: {}\n\t{}: {}\n\tResult: {}", filter, description, change, result);
			throw new IllegalStateException("Mongo write was not acknowledged: " + result);
		}
	}

	/**
	 * We're required to cope with anything we might ourselves do during initialization
	 * (writing the state documents in {@link FormatDriver#writeAllState}, and the
	 * manifest that {@link MainDriver} writes), but outside that, we want to be as
	 * strict as possible so incompatible database changes don't go unnoticed.
	 */
	protected void validateManifestEvent(ChangeStreamDocument<BsonDocument> event, Manifest effectiveManifest) throws UnprocessableEventException, CollectionRewrittenException {
		LOGGER.debug("onManifestEvent({})", event.getOperationType().name());
		if (event.getOperationType() == INSERT || event.getOperationType() == REPLACE) {
			BsonDocument manifestDoc = requireNonNull(event.getFullDocument());
			Manifest manifest;
			try {
				manifest = formatter.decodeManifest(manifestDoc);
			} catch (UnrecognizedFormatException e) {
				throw new UnprocessableEventException("Invalid manifest", e, event.getOperationType());
			}
			if (!manifest.equals(effectiveManifest)) {
				throw new CollectionRewrittenException("Manifest indicates format has changed", event.getOperationType());
			}
		} else {
			// We always use INSERT/REPLACE to update the manifest;
			// anything else is unexpected.
			throw new UnprocessableEventException("Unexpected change to manifest document", event.getOperationType());
		}
		LOGGER.debug("Ignoring benign manifest change event");
	}

	@Override
	public void flush() throws IOException, InterruptedException {
		// These reads catch a collection this driver can no longer follow: another
		// format has a different epoch, and a root deleted without replacement is
		// missing, so fail and reload instead of waiting for writes we never see.
		// A same-format refurbish keeps the epoch and the root, so its root write
		// is a normal state event that the flush can wait for.
		collection.requireNoTransaction();

		// We don't bother applying the deadline to requireExpectedEpoch.
		// It's not worth the complexity, and the "deadline" is not a strict one anyway.
		requireExpectedEpoch();

		barrier.awaitCaughtUpTo(this::readCaughtUp, System.nanoTime() + flushTimeout.toNanos());
		LOGGER.debug("| Flush downstream");
		downstream.flush();
	}

	/**
	 * Checks that the manifest and root still carry this driver's epoch.
	 * A collection rewritten into another format has a different epoch, and so
	 * does a reinitialized collection, so a flush fails and reloads rather than
	 * waiting for writes that belong to the new collection.
	 * A same-format refurbish keeps the epoch and updates the root in place,
	 * so a flush waits for its root write as it would for any other state write.
	 * The root check covers a root deleted without replacing the collection.
	 * <p>
	 * This runs before the flush's deadline starts, and is deliberately not
	 * covered by it: each read is bounded by the client's operation timeout,
	 * and the deadline exists to stop the probe and the barrier wait from
	 * multiplying the timeout, not to interrupt a read already in flight.
	 *
	 * @throws DatabaseContentException if the manifest or root is
	 * missing, unreadable, or carries another epoch
	 */
	private void requireExpectedEpoch() throws DatabaseContentException {
		BsonDocument manifestDocument = collection
			.findLatest(new BsonDocument("_id", MANIFEST_ID))
			.limit(1)
			.first();
		if (manifestDocument == null) {
			throw new DatabaseContentException("Manifest document is missing; reloading");
		}
		Manifest manifest;
		try {
			manifest = formatter.decodeManifest(manifestDocument);
		} catch (UnrecognizedFormatException e) {
			throw new DatabaseContentException("Manifest is no longer readable; reloading", e);
		}
		if (!epoch.equals(manifest.epoch())) {
			throw new DatabaseContentException("Manifest epoch has changed; reloading");
		}
		BsonDocument rootDocument = collection
			.findLatest(rootDocumentsFilter())
			.projection(fields(include(DocumentFields.epoch.name())))
			.limit(1)
			.first();
		if (rootDocument == null) {
			throw new DatabaseContentException("Root document is missing; reloading");
		}
		BsonValue rootEpoch = rootDocument.get(DocumentFields.epoch.name());
		if (!(rootEpoch instanceof BsonString s) || !s.getValue().equals(epoch.toString())) {
			throw new DatabaseContentException("Root document epoch has changed; reloading");
		}
	}

	/**
	 * Selects the change events that complete a Bosk change in this format. A
	 * flush waits for these and ignores every other event.
	 */
	protected abstract Bson lastStateChangeFilter();

	/**
	 * @return a filter selecting events that carry a {@code last:} writeId
	 */
	protected static Bson lastWriteFilter() {
		return or(
			regex("fullDocument." + DocumentFields.writeId.name(), "^" + WriteRole.LAST.prefix()),
			regex("updateDescription.updatedFields." + DocumentFields.writeId.name(), "^" + WriteRole.LAST.prefix()));
	}

	/**
	 * Reads the change stream from {@code start} until it can name a frontier
	 * the barrier can be asked to reach.
	 * <p>
	 * A flush waits for updates acknowledged before it begins; it does not write
	 * anything. The frontier is the position the receiver must reach for those
	 * updates. It comes from reading the change stream ahead of
	 * {@link ChangeReceiver}, which is the only source of the negative evidence
	 * the barrier cannot provide: that nothing is outstanding.
	 * <p>
	 * The backlog probe starts at {@code start}, which the barrier chooses: the
	 * newer of the receiver's frontier and the last frontier a read reported.
	 * That frontier may be partial at its time: it names only the writes the
	 * barrier, or an earlier read, has accounted for, while other writes at the
	 * same time may still be outstanding. The cursor therefore starts at
	 * {@code gte(start.time())}, and the initial loop skips the writes already in
	 * {@code start}. A same-time event with a new writeId changes the frontier and
	 * is collected. Starting at {@code gt(start.time())} would skip the rest of
	 * the group, including the last group, and the flush could return before
	 * those writes are submitted.
	 * <p>
	 * The initial loop only needs the first event that changes the frontier. That
	 * is enough to know there is backlog work; the arrival loop collects the
	 * rest, including the other writes at the same time.
	 * <p>
	 * An update acknowledged before the flush is already in the oplog and
	 * committed: writes use {@link com.mongodb.WriteConcern#MAJORITY}, and the
	 * primary's change stream has reached the same commit point. So if the
	 * backlog probe finds nothing, every update the flush must wait for is at or
	 * before {@code start}, which the barrier waits for anyway.
	 * <p>
	 * Two probes bound the read: the backlog probe when the stream goes quiet,
	 * and the arrival probe when events keep arriving. An arrival cursor has no
	 * start option, so it reports only writes committed after it opens, which is
	 * after the flush begins; its frontier is therefore later than every update
	 * acknowledged before the flush. It opens only once the backlog has found
	 * something, so a flush with nothing outstanding does not add a cursor. If
	 * {@code start} has aged out of the oplog, the probe fails and the flush
	 * reloads instead of skipping events.
	 * <p>
	 * The probes use the query client rather than the change-stream client.
	 * Every flush waits for {@code ChangeReceiver}, so a flood of flushes
	 * competing with it for change-stream connections could mean we never catch
	 * up. Slowing the pace of updates instead actually tends to help us catch
	 * up.
	 *
	 * @param deadlineNanos a {@link System#nanoTime()} value after which the flush may give up
	 * @see <a href="https://www.mongodb.com/docs/manual/changeStreams/#event-notification">MongoDB change streams: Event Notification</a>
	 */
	private Frontier readCaughtUp(Frontier start, long deadlineNanos) throws FlushFailureException, InterruptedException {
		checkDeadline(deadlineNanos);
		try (var source = new MongoProbeSource(openBacklogCursor(start))) {
			return probe(start, deadlineNanos, source);
		} catch (MongoInterruptedException e) {
			Thread.interrupted();
			InterruptedException exception = new InterruptedException("Interrupted while probing the change stream");
			exception.initCause(e);
			throw exception;
		} catch (MongoException e) {
			throwIfOplogHistoryLost(e);
			throw e;
		}
	}

	/**
	 * Throws {@link OplogHistoryLostException} if the database reports that the
	 * probe's starting point has aged out of the oplog, and otherwise returns so
	 * the caller can rethrow the original failure.
	 * <p>
	 * The barrier's starting point is fixed, so no retry against it can succeed;
	 * a reload moves the frontier forward.
	 */
	static void throwIfOplogHistoryLost(MongoException e) throws OplogHistoryLostException {
		if (e.getCode() == CHANGE_STREAM_HISTORY_LOST) {
			throw new OplogHistoryLostException("The oplog no longer contains the flush's starting point; reloading", e);
		}
	}

	/**
	 * Reads the probe source until it can name a frontier the barrier can be
	 * asked to reach. See {@link #readCaughtUp} for the contract.
	 *
	 * @param deadlineNanos a {@link System#nanoTime()} value after which the flush may give up
	 */
	static Frontier probe(Frontier start, long deadlineNanos, ProbeSource source) throws FlushFailureException {
		Frontier frontier = start;
		checkDeadline(deadlineNanos);
		while (true) {
			// The backlog may re-deliver many events that start already accounts for.
			checkDeadline(deadlineNanos);
			var event = source.tryNextBacklog();
			if (event == null) {
				LOGGER.debug("Flush probe found nothing pending");
				return frontier;
			}
			Frontier newFrontier = frontierAfter(frontier, event);
			if (newFrontier.equals(frontier)) {
				// The event is already included; keep looking.
				continue;
			} else {
				// The first event that changes the frontier is enough to know
				// there is pending work. The arrival loop collects the rest,
				// including the other writes at the same time.
				frontier = newFrontier;
				break;
			}
		}

		checkDeadline(deadlineNanos);
		while (true) {
			checkDeadline(deadlineNanos);
			var arrival = source.tryNextArrival();
			if (arrival != null) {
				// An arrival reports a write made after the flush begins, so its
				// frontier is later than every update acknowledged before the flush.
				return frontierAfter(frontier, arrival);
			}
			while (source.backlogAvailable() > 0) {
				frontier = frontierAfter(frontier, source.nextBacklog());
			}
			var event = source.tryNextBacklog();
			if (event == null) {
				return frontier;
			}
			frontier = frontierAfter(frontier, event);
		}
	}

	/**
	 * The events the flush probe reads. The real implementation wraps the two
	 * change-stream cursors, which select only events carrying a last: writeId;
	 * tests can feed events directly.
	 */
	interface ProbeSource extends AutoCloseable {
		ChangeStreamDocument<BsonDocument> tryNextBacklog();
		int backlogAvailable();
		ChangeStreamDocument<BsonDocument> nextBacklog();

		/**
		 * @return the next arrival, which is later than any backlog event already
		 * returned, or null if there is none
		 */
		ChangeStreamDocument<BsonDocument> tryNextArrival();

		@Override void close();
	}

	private final class MongoProbeSource implements ProbeSource {
		private final MongoCursor<ChangeStreamDocument<BsonDocument>> backlog;
		private @Nullable MongoCursor<ChangeStreamDocument<BsonDocument>> arrival;

		MongoProbeSource(MongoCursor<ChangeStreamDocument<BsonDocument>> backlog) {
			this.backlog = backlog;
		}

		@Override
		public ChangeStreamDocument<BsonDocument> tryNextBacklog() {
			return backlog.tryNext();
		}

		@Override
		public int backlogAvailable() {
			return backlog.available();
		}

		@Override
		public ChangeStreamDocument<BsonDocument> nextBacklog() {
			return backlog.next();
		}

		@Override
		public ChangeStreamDocument<BsonDocument> tryNextArrival() {
			if (arrival == null) {
				arrival = openArrivalCursor();
			}
			return arrival.tryNext();
		}

		@Override
		public void close() {
			if (arrival != null) {
				arrival.close();
			}
			backlog.close();
		}
	}

	/**
	 * Returns the frontier after a probe event. The probe source selects only
	 * events carrying a {@code last:} writeId, so the frontier includes every one.
	 */
	private static Frontier frontierAfter(Frontier frontier, ChangeStreamDocument<BsonDocument> event) {
		return frontier.withEvent(
			requireNonNull(event.getClusterTime()),
			requireNonNull(writeIdOf(event)));
	}

	/**
	 * Opens a cursor that reads the state writes at or after {@code start}'s time.
	 * Events already included in {@code start} are skipped by the caller.
	 * <p>
	 * The cursor starts at {@code gte} rather than {@code gt} because
	 * {@code start} may name only some of the writes at its time. The writes at
	 * that time that are already in {@code start} are skipped; the rest are the
	 * pending writes the probe must cover. {@code gt} would skip them, including
	 * the last time group, and the flush could return before they are submitted.
	 * <p>
	 * The read preference is pinned to the primary because a flush's guarantee
	 * depends on reading the latest value, and a client-level preference must
	 * not change that.
	 */
	private MongoCursor<ChangeStreamDocument<BsonDocument>> openBacklogCursor(Frontier start) {
		return collection.fromPrimary().watch(List.of(
				match(and(gte("clusterTime", start.time()), lastStateChangeFilter())),
				project(include(
					"clusterTime",
					"fullDocument." + DocumentFields.writeId.name(),
					"updateDescription.updatedFields." + DocumentFields.writeId.name()))))
			.startAtOperationTime(start.time())
			.batchSize(BACKLOG_PROBE_BATCH_SIZE)
			.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
			.cursor();
	}

	/**
	 * Opens a cursor at the server's current position, with no start option, so
	 * it reports only writes that happened after it opened. That is what makes an
	 * arrival a safe bound: the write it reports happened after the flush began,
	 * so its frontier is later than every update acknowledged before the flush.
	 * <p>
	 * The cursor is on the primary, which is what makes that true. A secondary's
	 * operation time can be behind writes acknowledged before the flush, so its
	 * first arrival could be an earlier write, and returning it would let the
	 * flush wait for less than it must.
	 */
	private MongoCursor<ChangeStreamDocument<BsonDocument>> openArrivalCursor() {
		return collection.fromPrimary().watch(List.of(
				match(lastStateChangeFilter()),
				project(include(
					"clusterTime",
					"fullDocument." + DocumentFields.writeId.name(),
					"updateDescription.updatedFields." + DocumentFields.writeId.name()))))
			.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
			.cursor();
	}

	/**
	 * Fails once the deadline has passed.
	 */
	private static void checkDeadline(long deadlineNanos) throws FlushTimeoutException {
		if (System.nanoTime() - deadlineNanos >= 0) {
			throw new FlushTimeoutException("Flush deadline expired");
		}
	}

	/**
	 * The shortest poll we can ask for. A zero {@code maxAwaitTime} leaves the
	 * server's default, which for a tailable cursor is 1000ms, so the probes ask
	 * for 1ms instead.
	 */
	private static final long MIN_WAIT_MS = 1;

	/**
	 * How many events the backlog probe asks for per round trip. The loop drains whatever
	 * is available and stops at the first quiet moment, so a bigger batch would
	 * only fetch events past the point where the flush finishes.
	 */
	private static final int BACKLOG_PROBE_BATCH_SIZE = 100;

	@Override
	public void close() {
		LOGGER.debug("+ close()");
		barrier.close();
	}

	/**
	 * Writes a freshly initialized root document for {@code initialState}, seeding
	 * the field tracker from it.
	 * <p>
	 * The manifest is written by {@link MainDriver}, so the caller must have
	 * started a transaction when this write must be atomic with the manifest.
	 */
	protected void writeInitialDocument(BsonValue initialState, BsonString documentId) {
		BsonDocument rootDocument = new BsonDocument("_id", documentId);
		rootDocument.put(DocumentFields.epoch.name(), new BsonString(epoch.toString()));
		// This is the last write of the initialization, so it carries a fresh
		// writeId. The write may be an INSERT (a new collection) or an UPDATE
		// (leftover documents); the marker makes an UPDATE recognizable as last.
		rootDocument.put(DocumentFields.writeId.name(), WriteRole.LAST.newWriteId());
		rootDocument.put(DocumentFields.diagnostics.name(), formatter.encodeDiagnostics(context.getAttributes()));
		rootDocument.put(DocumentFields.state.name(), initialState);

		fieldTracker.seed(documentId, rootDocument);
		BsonDocument update = rootUpdateDocument(rootDocument);
		BsonDocument filter = rootDocumentsFilter();
		UpdateOptions options = new UpdateOptions().upsert(true);
		LOGGER.trace("| Filter: {}", filter);
		LOGGER.trace("| Update: {}", update);
		LOGGER.trace("| Options: {}", options);
		UpdateResult result = collection.updateOne(filter, update, options);
		LOGGER.debug("| Result: {}", result);
	}

	/**
	 * Builds the update that writes {@code rootDocument}, preserving an existing
	 * root document in place.
	 * <p>
	 * If there is no root document, the returned update upserts
	 * {@code rootDocument}. Otherwise, the filter identifies the document, so
	 * the update sets every field except {@code _id} and unsets top-level fields
	 * the new document no longer has.
	 */
	private BsonDocument rootUpdateDocument(BsonDocument rootDocument) {
		BsonDocument existingRootDocument = collection
			.find(rootDocumentsFilter())
			.limit(1)
			.first();
		BsonDocument update;
		if (existingRootDocument == null) {
			update = new BsonDocument("$set", rootDocument);
		} else {
			BsonDocument set = rootDocument.clone();
			// MongoDB rejects a $set of _id on an existing document, even when the
			// value is unchanged; the filter identifies the document.
			set.remove(DocumentFields._id.name());
			update = new BsonDocument("$set", set);
			BsonDocument unset = new BsonDocument();
			for (String field : existingRootDocument.keySet()) {
				if (!rootDocument.containsKey(field)) {
					unset.put(field, BsonNull.VALUE);
				}
			}
			if (!unset.isEmpty()) {
				update.put("$unset", unset);
			}
		}
		return update;
	}

	/**
	 * Called when a change event removed a top-level field other than {@link DocumentFields#state state},
	 * <p>
	 * State tree data lives under the {@code state} field, so removing any other
	 * top-level field requires no downstream update. The {@code epoch} field is
	 * the exception, but {@link #validateEventEpoch} rejects an update that
	 * removes it before this method is called. Other metadata fields are either
	 * transient markers, such as {@code lockId}, refreshed bookkeeping, such as
	 * {@code writeId} and {@code diagnostics}, or fields retained by an older
	 * representation that a refurbish removes.
	 */
	private void ignoreRemovedMetadataField(String dottedName) {
		LOGGER.debug("Ignoring removal of metadata field {}", dottedName);
	}

	/**
	 * Resolves a dotted BSON field name to the corresponding reference, logging
	 * and returning null if it cannot be resolved.
	 */
	protected @Nullable Reference<Object> referenceToStateField(String dottedName, Reference<?> startingRef) {
		try {
			return BsonFormatter.referenceTo(dottedName, startingRef);
		} catch (InvalidTypeException e) {
			logNonexistentField(dottedName, e);
			return null;
		}
	}

	/**
	 * Submits a deletion downstream for each removed field under {@code state}.
	 *
	 * @return the number of fields under {@code state} encountered
	 */
	protected int deleteRemovedFields(Reference<?> topmostRef, @Nullable List<String> removedFields) {
		int stateFields = 0;
		if (removedFields == null) {
			LOGGER.trace("| (No removed fields; nothing to delete)");
		} else {
			for (String dottedName : removedFields) {
				if (dottedName.startsWith(DocumentFields.state.name())) {
					stateFields++;
					Reference<Object> ref = referenceToStateField(dottedName, topmostRef);
					if (ref != null) {
						LOGGER.debug("| Delete {}", ref);
						downstream.submitDeletion(ref);
					}
				} else {
					ignoreRemovedMetadataField(dottedName);
				}
			}
		}
		return stateFields;
	}

	protected boolean isManifestID(BsonValue documentId) {
		return MANIFEST_ID.equals(documentId);
	}

	/**
	 * Fails unless {@code target} is a reference that the {@link BoskDriver}
	 * contract permits deleting. Callers at the update boundary use this before
	 * planning a database operation, so a format-specific driver never sees an
	 * invalid deletion target.
	 */
	static void requireDeletable(Reference<?> target) {
		if (!target.isDeletable()) {
			throw new IllegalArgumentException("Object is not deletable: " + target);
		}
	}

	private static final Set<String> ALREADY_WARNED = newSetFromMap(new ConcurrentHashMap<>());
	private static final Logger LOGGER = LoggerFactory.getLogger(AbstractFormatDriver.class);

}
