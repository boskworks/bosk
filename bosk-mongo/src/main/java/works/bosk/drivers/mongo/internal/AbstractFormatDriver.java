package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.UpdateDescription;
import com.mongodb.client.result.UpdateResult;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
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
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import works.bosk.drivers.mongo.status.BsonComparator;
import works.bosk.drivers.mongo.status.MongoStatus;
import works.bosk.drivers.mongo.status.StateStatus;
import works.bosk.exceptions.FlushFailureException;
import works.bosk.exceptions.InvalidTypeException;

import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.project;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.gt;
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
import static works.bosk.drivers.mongo.internal.MainDriver.MANIFEST_ID;

abstract non-sealed class AbstractFormatDriver<R extends StateTreeNode> implements FormatDriver<R> {
	final RootReference<R> rootRef;
	final BoskContext context;
	final Formatter formatter;
	final SessionCollection collection;
	final MongoCollection<BsonDocument> changeStreamCollection;
	final BoskDriver downstream;
	final Duration flushTimeout;
	final Identifier epoch;

	final FlushBarrier barrier;

	/**
	 * Guards the flush probe's cursor and bookkeeping. A catch-up reads the
	 * cursor without holding the lock, because the reads block; the lock
	 * guards the handoff between catch-ups, of which only one runs at a time.
	 */
	private final Object probeLock = new Object();
	/** The shared backlog cursor, or {@code null} when there is none. Guarded by {@link #probeLock}. */
	private @Nullable MongoCursor<ChangeStreamDocument<BsonDocument>> probeCursor;
	/** How far {@link #probeCursor} has read. Guarded by {@link #probeLock}. */
	private @Nullable BsonTimestamp cursorPosition;
	/** The position from the most recently completed catch-up. Guarded by {@link #probeLock}. */
	private @Nullable BsonTimestamp lastSeen;
	/** Catch-ups begun, including the one in flight. Guarded by {@link #probeLock}. */
	private long catchUpsStarted;
	/** Catch-ups completed. Guarded by {@link #probeLock}. */
	private long catchUpsFinished;
	/** Whether {@link #close()} has run. Guarded by {@link #probeLock}. */
	private boolean closed;

	final DocumentFieldTracker fieldTracker = new DocumentFieldTracker();

	public AbstractFormatDriver(
		RootReference<R> rootRef,
		BoskContext context,
		Formatter formatter,
		SessionCollection collection,
		MongoCollection<BsonDocument> changeStreamCollection,
		BoskDriver downstream,
		Duration flushTimeout,
		Identifier epoch
	) {
		this.rootRef = rootRef;
		this.context = context;
		this.formatter = formatter;
		this.collection = collection;
		// A cursor reused across flushes can outlive the query client's
		// operation timeout, so the flush probe reads the change-stream client.
		this.changeStreamCollection = changeStreamCollection.withReadPreference(ReadPreference.primary());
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
	public void markSubmitted(BsonTimestamp position) {
		barrier.markSubmitted(position);
	}

	abstract BsonDocument readBsonState() throws InvalidCollectionContentsException;

	/**
	 * @return a filter selecting the state document corresponding to {@code documentRef}
	 */
	protected abstract BsonDocument documentFilter(Reference<?> documentRef);

	/**
	 * Applies one database update.
	 *
	 * @return true if the update matched at least one document
	 */
	protected abstract boolean doUpdate(BsonDocument updateDoc, BsonDocument filter);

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
	 *
	 * @throws FormatChangedDuringUpdateException if the format has changed
	 */
	@Override
	public void requireFormatUnchanged() throws FormatChangedDuringUpdateException {
		try (var cursor = collection
			.find(new BsonDocument("_id", MANIFEST_ID))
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
		// A same-format refurbish keeps the epoch; the receiver's reload catches it.
		collection.requireNoTransaction();
		requireExpectedEpoch();
		// A single absolute deadline for the whole attempt: the probe and the
		// barrier wait stop at the same instant, so their combined time cannot
		// exceed flushTimeout.
		long flushDeadline = System.nanoTime() + flushTimeout.toNanos();
		awaitCaughtUpTo(flushDeadline);
		LOGGER.debug("| Flush downstream");
		downstream.flush();
	}

	/**
	 * Checks that the manifest and root still carry this driver's epoch.
	 * A collection rewritten into another format has a different epoch, and so
	 * does a reinitialized collection, so a flush fails and reloads rather than
	 * waiting for writes that belong to the new collection.
	 * A same-format refurbish keeps the epoch, but it deletes the root, which
	 * makes the receiver reload; its writes are state writes, so a flush waits
	 * for them in any case.
	 * The root check covers a root deleted without replacing the collection.
	 *
	 * @throws FlushFailureException if the manifest or root is missing,
	 * unreadable, or carries another epoch
	 */
	private void requireExpectedEpoch() throws FlushFailureException {
		BsonDocument manifestDocument = collection
			.findLatest(new BsonDocument("_id", MANIFEST_ID))
			.limit(1)
			.first();
		if (manifestDocument == null) {
			throw new FlushFailureException("Manifest document is missing; reloading");
		}
		Manifest manifest;
		try {
			manifest = formatter.decodeManifest(manifestDocument);
		} catch (UnrecognizedFormatException e) {
			throw new FlushFailureException("Manifest is no longer readable; reloading", e);
		}
		if (!epoch.equals(manifest.epoch())) {
			throw new FlushFailureException("Manifest epoch has changed; reloading");
		}
		BsonDocument rootDocument = collection
			.findLatest(rootDocumentsFilter())
			.limit(1)
			.first();
		if (rootDocument == null) {
			throw new FlushFailureException("Root document is missing; reloading");
		}
		BsonValue rootEpoch = rootDocument.get(DocumentFields.epoch.name());
		if (!(rootEpoch instanceof BsonString s) || !s.getValue().equals(epoch.toString())) {
			throw new FlushFailureException("Root document epoch has changed; reloading");
		}
	}

	/**
	 * Selects the change events that complete a Bosk change in this format. A
	 * flush waits for these and ignores every other event.
	 */
	protected abstract Bson lastStateChangeFilter();

	/**
	 * Waits until the receiver has submitted every state write acknowledged
	 * before the flush began.
	 * <p>
	 * {@link #catchUpBound} finds the position to wait for, and the barrier
	 * does the waiting.
	 */
	private void awaitCaughtUpTo(long deadlineNanos) throws FlushFailureException, InterruptedException {
		barrier.awaitSubmittedThrough(catchUpBound(deadlineNanos), deadlineNanos);
	}

	/**
	 * Returns a position the barrier can be asked to reach, such that every
	 * state write acknowledged before this call is at or before it.
	 * <p>
	 * The position comes from the first catch-up that begins after this call,
	 * because that is the first one whose reads are guaranteed to follow it. A
	 * catch-up already in flight began before this call, so this caller waits
	 * for the next one. The first caller to find none in flight runs it, and
	 * every caller already waiting is served by its result.
	 */
	private BsonTimestamp catchUpBound(long deadlineNanos) throws FlushFailureException, InterruptedException {
		long catchUpsAtArrival;
		synchronized (probeLock) {
			throwIfClosed();
			catchUpsAtArrival = catchUpsStarted;
		}
		while (true) {
			synchronized (probeLock) {
				throwIfClosed();
				if (catchUpsFinished > catchUpsAtArrival) {
					return requireNonNull(lastSeen);
				} else if (catchUpsStarted > catchUpsFinished) {
					awaitCatchUp(deadlineNanos);
				} else {
					catchUpsStarted++;
					break;
				}
			}
		}
		return runCatchUp(deadlineNanos);
	}

	/**
	 * Runs one catch-up and publishes the position it found.
	 * <p>
	 * Exactly one caller is here at a time, because {@link #catchUpBound}
	 * records the catch-up as begun before letting a caller through. A failure
	 * rolls the count back, so the catch-up did not happen: the waiting callers
	 * wake and may claim it, and the exception reaches only the caller that ran
	 * it.
	 */
	private BsonTimestamp runCatchUp(long deadlineNanos) throws FlushFailureException, InterruptedException {
		boolean succeeded = false;
		try {
			BsonTimestamp bound = readUntilCaughtUp(deadlineNanos);
			synchronized (probeLock) {
				lastSeen = bound;
				catchUpsFinished++;
				succeeded = true;
				probeLock.notifyAll();
			}
			return bound;
		} finally {
			if (!succeeded) {
				synchronized (probeLock) {
					catchUpsStarted = catchUpsFinished;
					probeLock.notifyAll();
				}
			}
		}
	}

	/**
	 * Reads the shared cursor until it can name a position.
	 * <p>
	 * It names the position the cursor has read through when the cursor catches
	 * up, or the timestamp of a write the arrival probe reported after this
	 * catch-up began, whichever is later. On first use the cursor opens at the
	 * position the barrier has submitted, which may block.
	 * <p>
	 * The arrival probe keeps the read bounded when the stream is busy: on a
	 * sustained stream of writes the backlog never drains, and a write that can
	 * only have happened after this catch-up began is the reliable thing to
	 * wait for. Creating it per catch-up rather than per flush is where sharing
	 * saves its cursor.
	 * <p>
	 * The cursor's position is tracked separately from {@link #lastSeen}, so a
	 * catch-up that fails part way through does not leave the cursor ahead of
	 * the position the next catch-up reports. A driver error discards the
	 * cursor; a timeout leaves it in place to be resumed.
	 *
	 * @see <a href="https://www.mongodb.com/docs/manual/changeStreams/#event-notification">MongoDB change streams: Event Notification</a>
	 */
	private BsonTimestamp readUntilCaughtUp(long deadlineNanos) throws FlushFailureException, InterruptedException {
		MongoCursor<ChangeStreamDocument<BsonDocument>> backlogProbe;
		BsonTimestamp position;
		synchronized (probeLock) {
			throwIfClosed();
			backlogProbe = probeCursor;
			position = cursorPosition;
		}
		if (backlogProbe == null) {
			// Start where the receiver has got to, so the cursor covers anything
			// it has not submitted yet. Starting later would miss events.
			BsonTimestamp start = barrier.awaitSubmitted(deadlineNanos);
			checkDeadline(deadlineNanos);
			backlogProbe = openBacklogCursor(start);
			position = start;
			synchronized (probeLock) {
				if (closed) {
					backlogProbe.close();
					throw new DisconnectedException("Flush probe was closed while waiting");
				}
				probeCursor = backlogProbe;
				cursorPosition = start;
			}
		}
		BsonTimestamp bound = requireNonNull(position);
		try {
			var first = backlogProbe.tryNext();
			if (first == null) {
				LOGGER.debug("Flush probe found nothing pending");
				return bound;
			}

			checkDeadline(deadlineNanos);
			bound = remember(bound, requireNonNull(first.getClusterTime()));
			try (var arrivalProbe = openArrivalCursor()) {
				while (true) {
					checkDeadline(deadlineNanos);
					var arrival = arrivalProbe.tryNext();
					if (arrival != null) {
						return remember(bound, requireNonNull(arrival.getClusterTime()));
					}
					while (backlogProbe.available() > 0) {
						bound = remember(bound, requireNonNull(backlogProbe.next().getClusterTime()));
					}
					var event = backlogProbe.tryNext();
					if (event == null) {
						return bound;
					}
					bound = remember(bound, requireNonNull(event.getClusterTime()));
				}
			}
		} catch (MongoInterruptedException e) {
			// The driver sets the interrupt flag before throwing. Clear it and
			// rethrow as an interrupt, so doRetryableDriverOperation retries
			// without disconnecting a healthy driver.
			Thread.interrupted();
			discardCursor();
			InterruptedException exception = new InterruptedException("Interrupted while probing the change stream");
			exception.initCause(e);
			throw exception;
		} catch (MongoException e) {
			discardCursor();
			throw new FlushFailureException("Flush probe failed", e);
		}
	}

	/**
	 * Advances the cursor's known position and returns the later of the two.
	 * <p>
	 * The position is recorded as soon as it is read, so a catch-up that fails
	 * before publishing still leaves the cursor's true position behind for the
	 * next one.
	 */
	private BsonTimestamp remember(BsonTimestamp position, BsonTimestamp event) {
		BsonTimestamp latest = latest(position, event);
		synchronized (probeLock) {
			cursorPosition = latest;
		}
		return latest;
	}

	/**
	 * Waits until another catch-up completes, or the deadline passes.
	 * <p>
	 * The caller holds {@link #probeLock}, which the wait releases. It must
	 * re-check its condition after every wakeup, because another waiting caller
	 * may claim the next catch-up first.
	 */
	private void awaitCatchUp(long deadlineNanos) throws InterruptedException, FlushTimeoutException {
		long remainingNanos = deadlineNanos - System.nanoTime();
		if (remainingNanos <= 0) {
			throw new FlushTimeoutException("Timed out waiting for a flush probe catch-up");
		}
		TimeUnit.NANOSECONDS.timedWait(probeLock, remainingNanos);
	}

	private void discardCursor() {
		synchronized (probeLock) {
			closeCursor();
		}
	}

	/**
	 * Closes and forgets the cursor. The caller holds {@link #probeLock}.
	 */
	private void closeCursor() {
		MongoCursor<ChangeStreamDocument<BsonDocument>> cursor = probeCursor;
		probeCursor = null;
		cursorPosition = null;
		if (cursor != null) {
			cursor.close();
		}
	}

	private void throwIfClosed() {
		if (closed) {
			throw new DisconnectedException("Flush probe was closed while waiting");
		}
	}

	/**
	 * Opens a cursor that reads the state writes after {@code startPosition}.
	 * <p>
	 * The read preference is pinned to the primary because a flush's guarantee
	 * depends on reading the latest value, and a client-level preference must
	 * not change that.
	 */
	private MongoCursor<ChangeStreamDocument<BsonDocument>> openBacklogCursor(BsonTimestamp startPosition) {
		return changeStreamCollection.watch(List.of(
				match(and(gt("clusterTime", startPosition), lastStateChangeFilter())),
				project(include("clusterTime"))))
			.startAtOperationTime(startPosition)
			.batchSize(BACKLOG_PROBE_BATCH_SIZE)
			.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
			.cursor();
	}

	/**
	 * Opens a cursor that starts where the server is now and reads only state
	 * writes, so any event it reports postdates its creation.
	 */
	private MongoCursor<ChangeStreamDocument<BsonDocument>> openArrivalCursor() {
		return changeStreamCollection.watch(List.of(match(lastStateChangeFilter()), project(include("clusterTime"))))
			.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
			.cursor();
	}

	private static BsonTimestamp latest(BsonTimestamp first, BsonTimestamp second) {
		return first.compareTo(second) >= 0 ? first : second;
	}

	private static void checkDeadline(long deadlineNanos) throws FlushTimeoutException {
		if (System.nanoTime() - deadlineNanos >= 0) {
			throw new FlushTimeoutException("Timed out probing the change stream");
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
		try {
			synchronized (probeLock) {
				closed = true;
				closeCursor();
				probeLock.notifyAll();
			}
		} finally {
			// Always wake the flushes already waiting on the barrier, even if
			// closing the probe failed.
			barrier.close();
		}
	}

	protected BsonDocument initialDocument(BsonValue initialState, BsonString documentId) {
		BsonDocument fieldValues = new BsonDocument("_id", documentId);

		fieldValues.put(DocumentFields.epoch.name(), new BsonString(epoch.toString()));
		// This is the last write of the initialization, so it carries a fresh
		// writeId. The write may be an INSERT (a new collection) or an UPDATE
		// (leftover documents); the marker makes an UPDATE recognizable as last.
		fieldValues.put(DocumentFields.writeId.name(), WriteRole.LAST.newWriteId());
		fieldValues.put(DocumentFields.diagnostics.name(), formatter.encodeDiagnostics(context.getAttributes()));
		fieldValues.put(DocumentFields.state.name(), initialState);

		return fieldValues;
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
