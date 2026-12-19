package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.CountOptions;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.OperationType;
import com.mongodb.client.model.changestream.UpdateDescription;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonNull;
import org.bson.BsonObjectId;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.bson.BsonValue;
import org.bson.conversions.Bson;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.BoskDriver;
import works.bosk.BoskInfo;
import works.bosk.Entity;
import works.bosk.EnumerableByIdentifier;
import works.bosk.Identifier;
import works.bosk.MapValue;
import works.bosk.Reference;
import works.bosk.RootReference;
import works.bosk.StateTreeNode;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.exceptions.FormatMisconfigurationException;
import works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.NotYetImplementedException;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.regex;
import static com.mongodb.client.model.changestream.OperationType.DELETE;
import static com.mongodb.client.model.changestream.OperationType.INSERT;
import static com.mongodb.client.model.changestream.OperationType.REPLACE;
import static java.util.Collections.singletonList;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toList;
import static org.bson.BsonBoolean.TRUE;
import static works.bosk.Path.parseParameterized;
import static works.bosk.ReferenceUtils.isTaggedUnionCase;
import static works.bosk.ReferenceUtils.requireNotTaggedUnionCase;
import static works.bosk.ReferenceUtils.requireTagMatchesIfTaggedUnion;
import static works.bosk.drivers.mongo.MongoDriverSettings.OrphanDocumentMode.HASTY;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.DONE;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.NOTHING_CHANGED;
import static works.bosk.drivers.mongo.internal.BsonFormatter.docBsonPath;
import static works.bosk.drivers.mongo.internal.BsonFormatter.dottedFieldNameOf;
import static works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome.ABORT;
import static works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome.COMMIT;
import static works.bosk.util.Classes.enumerableByIdentifier;

/**
 * Implements {@link PandoFormat}.
 */
final class PandoFormatDriver<R extends StateTreeNode> extends AbstractFormatDriver<R> {
	private final String description;
	private final PandoFormat format;
	private final MongoDriverSettings settings;
	private final BsonSurgeon bsonSurgeon;
	private final Demultiplexer demultiplexer = new Demultiplexer();
	private final List<Reference<? extends EnumerableByIdentifier<?>>> graftPoints;
	private final BoskInfo<R> boskInfo;

	private static final BsonString ROOT_DOCUMENT_ID = new BsonString("|");


	PandoFormatDriver(
		BoskInfo<R> boskInfo,
		SessionCollection collection,
		MongoDriverSettings driverSettings,
		PandoFormat format,
		BsonSerializer bsonSerializer,
		Duration flushTimeout,
		BoskDriver downstream,
		Identifier epoch
	) {
		super(
			boskInfo.rootReference(),
			boskInfo.context(),
			new Formatter(boskInfo, bsonSerializer),
			collection,
			downstream,
			flushTimeout,
			epoch
		);
		this.description = getClass().getSimpleName() + ": " + driverSettings;
		this.boskInfo = boskInfo;
		this.settings = driverSettings;
		this.format = format;
		this.graftPoints = format.graftPoints().stream()
			.map(s -> referenceTo(s, rootRef))
			.sorted(comparing((Reference<?> ref) -> ref.path().length()).reversed())
			.collect(toList());
		this.bsonSurgeon = new BsonSurgeon(graftPoints);
	}

	private static Reference<EnumerableByIdentifier<Entity>> referenceTo(String pathString, RootReference<?> rootRef) {
		try {
			return rootRef.then(enumerableByIdentifier(Entity.class), parseParameterized(pathString));
		} catch (InvalidTypeException e) {
			throw new FormatMisconfigurationException("Path does not point to a Catalog or SideTable: " + pathString, e);
		}
	}

	@Override
	public DatabaseFormat format() {
		return format;
	}

	@Override
	public <T> UpdateOperation submitReplacement(Reference<T> target, T newValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		PreparedReplacement prepared = prepareReplacement(target, newValue);
		if (prepared.isSingleDocument()) {
			return atomic(() -> doAtomicReplacement(prepared, null, null));
		} else {
			return transactional(_ -> doReplacement(prepared));
		}
	}

	@Override
	public <T> UpdateOperation submitConditionalCreation(Reference<T> target, T newValue) {
		if (target.isRoot()) {
			// Root node always already exists
			return noOp();
		}
		if (isTaggedUnionCase(target)) {
			// Cases aren't created individually: the union already has a case, so
			// this path is either the active case (already exists) or inactive (nonexistent).
			return noOp();
		}
		PreparedReplacement prepared = prepareReplacement(target, newValue);
		if (prepared.isGraftPointEntry()) {
			// The target is itself a graft-point entry. Its own document may be
			// an orphan left behind by a HASTY deletion, so membership comes
			// from the container's stub, and the whole ancestor chain must
			// exist before we can create it. Creation also writes the stub, so
			// it needs a transaction.
			return transactional(_ -> {
				Reference<?> containerRef = targetDocumentRef(target.enclosingReference(Object.class));
				if (!containerExists(containerRef)) {
					LOGGER.debug("Parent does not exist: {}", target);
					return ABORT;
				}
				if (hasStub(target, containerRef)) {
					LOGGER.debug("Already exists: {}", target);
					return ABORT;
				}
				return doReplacement(prepared);
			});
		} else if (prepared.hasSubParts()) {
			// Creating a field that scatters into sub-documents: check existence
			// before writing anything, so a failed conditional creation leaves
			// no orphaned sub-parts behind.
			return transactional(_ -> {
				BsonDocument filter = documentFilter(prepared.targetDocRef())
					.append(dottedFieldNameOf(target, prepared.targetDocRef()), new BsonDocument("$exists", TRUE));
				if (documentExists(filter)) {
					LOGGER.debug("Already exists: {}", filter);
					return ABORT;
				}
				return doReplacement(prepared);
			});
		} else {
			// Field inside an existing document: a single conditional write.
			return atomic(() -> doAtomicConditionalCreation(prepared));
		}
	}

	@Override
	public <T> UpdateOperation submitDeletion(Reference<T> target) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		if (deletionWritesOneDocument()) {
			return atomic(() -> doAtomicDeletion(target, null, null));
		} else {
			return transactional(_ -> doDelete(target));
		}
	}

	@Override
	public <T> UpdateOperation submitConditionalReplacement(Reference<T> target, T newValue, Reference<Identifier> precondition, Identifier requiredValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		PreparedReplacement prepared = prepareReplacement(target, newValue);
		if (prepared.isSingleDocument()
			&& targetDocumentRef(precondition).equals(prepared.targetDocRef())) {
			return atomic(() -> doAtomicReplacement(prepared, precondition, requiredValue));
		} else {
			return transactional(_ -> {
				if (checkPrecondition(precondition, requiredValue)) {
					return doReplacement(prepared);
				} else {
					return ABORT;
				}
			});
		}
	}

	@Override
	public <T> UpdateOperation submitConditionalDeletion(Reference<T> target, Reference<Identifier> precondition, Identifier requiredValue) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		if (deletionWritesOneDocument()
			&& targetDocumentRef(precondition).equals(deletionDocumentRef(target))) {
			return atomic(() -> doAtomicDeletion(target, precondition, requiredValue));
		} else {
			return transactional(_ -> {
				if (checkPrecondition(precondition, requiredValue)) {
					return doDelete(target);
				} else {
					return ABORT;
				}
			});
		}
	}

	/**
	 * Whether deleting a target writes exactly one document.
	 * <p>
	 * In HASTY mode a document's sub-documents are left behind as orphans, so a
	 * deletion writes only the target's field, or the container's stub when the
	 * target is a whole document. In EARNEST mode the sub-documents are deleted
	 * as well, which takes more than one write, though a leaf could still be
	 * deleted atomically. EARNEST mode is not implemented yet.
	 */
	private boolean deletionWritesOneDocument() {
		return settings.experimental().orphanDocumentMode() == HASTY;
	}

	private <T> PreparedReplacement prepareReplacement(Reference<T> target, T newValue) {
		BsonValue value = formatter.object2bsonValue(newValue, target.targetType());
		List<BsonDocument> subParts = List.of();
		if (value instanceof BsonDocument b) {
			List<BsonDocument> allParts = scatter(target, b);
			subParts = List.copyOf(allParts.subList(0, allParts.size() - 1));
			// `value` has now been stubbed-out to match the sub-parts
		}
		if (!subParts.isEmpty()) {
			LOGGER.debug("Prepared replacement of {} with {} sub-parts", target, subParts.size());
		}
		return new PreparedReplacement(target, targetDocumentRef(target), value, subParts);
	}

	private record PreparedReplacement(
		Reference<?> target,
		Reference<?> targetDocRef,
		BsonValue value,
		List<BsonDocument> subParts
	) {
		boolean hasSubParts() {
			return !subParts.isEmpty();
		}

		/**
		 * Whether the target is a whole graft-point entry, rather than a field
		 * within a document. Replacing or deleting one may also write the
		 * container's stub, so it spans documents. The root document is not a
		 * graft-point entry.
		 */
		boolean isGraftPointEntry() {
			return target.equals(targetDocRef) && !targetDocRef.isRoot();
		}

		/**
		 * Whether this replacement can be performed as a single-document
		 * retryable write.
		 * <p>
		 * A replacement that scatters into sub-documents writes those separately,
		 * and a whole graft-point entry replacement may create the entry, which
		 * also writes the parent stub. The root is not special: a root replacement
		 * with no sub-parts is one write, and one that scatters is not.
		 * <p>
		 * In these conditions one database write updates the target document's
		 * state, writeId, and diagnostics together.
		 */
		boolean isSingleDocument() {
			return !hasSubParts() && !isGraftPointEntry();
		}
	}

	private AtomicUpdateOperation.Outcome doAtomicReplacement(PreparedReplacement prepared, @Nullable Reference<Identifier> precondition, @Nullable Identifier requiredValue) {
		if (replaceInDocument(prepared.target(), prepared.value(), prepared.targetDocRef(), precondition, requiredValue)) {
			LOGGER.debug("| Replacement changed the document");
			return DONE;
		} else {
			LOGGER.debug("| Replacement had no effect");
			return NOTHING_CHANGED;
		}
	}

	private AtomicUpdateOperation.Outcome doAtomicConditionalCreation(PreparedReplacement prepared) {
		if (createInDocument(prepared.target(), prepared.value(), prepared.targetDocRef())) {
			LOGGER.debug("| Object initialized");
			return DONE;
		} else {
			LOGGER.debug("| No update");
			return NOTHING_CHANGED;
		}
	}

	private AtomicUpdateOperation.Outcome doAtomicDeletion(Reference<?> target, @Nullable Reference<Identifier> precondition, @Nullable Identifier requiredValue) {
		if (deleteInDocument(target, deletionDocumentRef(target), precondition, requiredValue)) {
			LOGGER.debug("| Deletion changed the document");
			return DONE;
		} else {
			LOGGER.debug("| Deletion had no effect");
			return NOTHING_CHANGED;
		}
	}

	private Reference<?> deletionDocumentRef(Reference<?> target) {
		Reference<?> targetDocRef = targetDocumentRef(target);
		if (targetDocRef.equals(target)) {
			assert !targetDocRef.path().isEmpty(): "Can't delete the root reference";
			return targetDocumentRef(targetDocRef.enclosingReference(Object.class));
		} else {
			return targetDocRef;
		}
	}

	private static TransactionalUpdateOperation transactional(TransactionalUpdateOperation operation) {
		return operation;
	}

	private static AtomicUpdateOperation atomic(Supplier<AtomicUpdateOperation.Outcome> operation) {
		return _ -> operation.get();
	}

	@Override
	BsonDocument readBsonState() throws InvalidCollectionContentsException {
		BsonDocument stateDocument = null;
		List<BsonDocument> partsBuffer = new ArrayList<>();
		try (DocCursor cursor = collection
			.find(regex("_id", "^[|]"))
			.sort(new BsonDocument("_id", new BsonInt32(-1))) // Root doc last
			.cursor()
		) {
			while (cursor.hasNext()) {
				BsonDocument lastPart = cursor.next();
				validateEpoch(lastPart);
				BsonString id = lastPart.getString("_id");
				fieldTracker.seed(id, lastPart);
				partsBuffer.add(lastPart);
				// The root document sorts last by _id.
				if (ROOT_DOCUMENT_ID.equals(id)) {
					// The lastPart is the root document

					// Pull what we need from the parts before gather() mutates them
					BsonDocument state = gather(partsBuffer); // mutates partsBuffer!

					stateDocument = state;

					// For historical reasons, this code is written as though there may be multiple independent
					// state trees. This style is still valid even though there's now only one state tree,
					// but the structure is still valid and interesting. But if this becomes a burden to maintain,
					// it could definitely be simplified; for example, there's no reason to do partsBuffer.clear().

					partsBuffer.clear();
				}
			}
		}

		if (!partsBuffer.isEmpty()) {
			throw new InvalidCollectionContentsException(format,
				"Found parts without a root document: "
					+ partsBuffer.stream().map(part -> part.get("_id")).toList());
		}

		if (stateDocument == null) {
			throw new InvalidCollectionContentsException(format,
				"State document not found: " + ROOT_DOCUMENT_ID.getValue());
		}
		return stateDocument;
	}

	/**
	 * For efficiency, this modifies <code>partsList</code> in-place.
	 */
	private BsonDocument gather(List<BsonDocument> allParts) {
		return bsonSurgeon.gather(allParts);
	}

	private <T> List<BsonDocument> scatter(Reference<T> target, BsonDocument value) {
		return bsonSurgeon.scatter(target, value);
	}

	@Override
	public void writeAllState(R state) {
		BsonValue initialState = formatter.object2bsonValue(state, rootRef.targetType());

		LOGGER.debug("** Initial upsert");
		writeAllState(initialState);
	}

	private void writeAllState(BsonValue initialState) {
		// The diagnostic attributes come from the current thread.
		// Note: the manifest is written by MainDriver, so the caller must have started
		// a transaction that makes these state document writes and the manifest write atomic.
		if (initialState instanceof BsonDocument initialStateDocument) {
			List<BsonDocument> allParts = scatter(rootRef, initialStateDocument);
			writeSubParts(allParts.subList(0, allParts.size() - 1));
			// initialState has now been stubbed-out where the sub-parts were written
		}
		BsonDocument rootDocument = initialDocument(initialState, ROOT_DOCUMENT_ID);
		fieldTracker.seed(ROOT_DOCUMENT_ID, rootDocument);
		BsonDocument update = rootUpdateDocument(rootDocument);
		BsonDocument filter = rootDocumentsFilter();
		filter.put("_id", ROOT_DOCUMENT_ID);
		UpdateOptions options = new UpdateOptions().upsert(true);
		LOGGER.trace("| Filter: {}", filter);
		LOGGER.trace("| Update: {}", update);
		LOGGER.trace("| Options: {}", options);
		UpdateResult result = collection.updateOne(filter, update, options);
		LOGGER.debug("| Result: {}", result);
	}

	/**
	 * We're required to cope with anything we might ourselves do during initialization
	 * (writing the state documents in {@link #writeAllState}, and the manifest that
	 * {@link MainDriver} writes).
	 */
	@Override
	public void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
		if (isLockOnlyUpdate(event)) {
			LOGGER.trace("Ignoring lock-only update on {}", event.getDocumentKey());
			return;
		}
		fieldTracker.processEvent(event);
		assert event.getDocumentKey() != null;
		BsonValue bsonDocumentID = event.getDocumentKey().get("_id");
		if (isManifestID(bsonDocumentID)) {
			/* We're required to cope with anything we might ourselves do during initialization,
			 * but outside that, we want to be as strict as we can
			 * so incompatible database changes don't go unnoticed.
			 */
			validateManifestEvent(event, Manifest.forPando(format, epoch));
			return;
		}
		if (!(bsonDocumentID instanceof BsonString s) || !(s.getValue().contains("|"))) {
			LOGGER.debug("Ignoring event for unrecognized document key: {} type {}", event.getDocumentKey(), bsonDocumentID.getClass());
			return;
		}
		if (event.getOperationType() == DELETE && ROOT_DOCUMENT_ID.equals(bsonDocumentID)) {
			throw new CollectionRewrittenException("Root document has been deleted", event.getOperationType());
		}
		validateEventEpoch(event);

		routeEvent(event);
	}

	@Override
	protected Bson lastStateChangeFilter() {
		// Only state documents can complete a Bosk change. The last write ends a
		// transaction, so it is the one that submits the transaction downstream.
		return and(
			regex("documentKey._id", "^[|]"),
			lastWriteFilter());
	}

	private void routeEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException {
		if (event.getTxnNumber() == null) {
			LOGGER.debug("Processing standalone event {} on {}", event.getOperationType(), event.getDocumentKey());
			processTree(singletonList(event));
		} else {
			demultiplexer.add(event);
			// The write marked LAST ends the transaction: the writer decides,
			// and the receiver finds the marker on the event.
			if (writeRoleOf(event) == WriteRole.LAST) {
				LOGGER.debug("Processing last write {} on {}", event.getOperationType(), event.getDocumentKey());
				processTree(demultiplexer.pop(event));
			} else {
				LOGGER.debug("Queueing event {} on {}", event.getOperationType(), event.getDocumentKey());
			}
		}
	}

	/**
	 * Catches writer mistakes that would otherwise leave a transaction without
	 * its last write, or make another write look like the last one. These throw
	 * so the receiver reconnects and reloads instead of waiting forever.
	 * <p>
	 * A sub-part write is a replacement operation, which the server reports as an
	 * {@code INSERT} or {@code REPLACE} carrying the full document. The receiver
	 * needs that full document to assemble the replaced state, so a {@code part:}
	 * {@code UPDATE}, which has no full document, is rejected. A pre-delete uses
	 * update modifiers, which the server may report as either an {@code UPDATE}
	 * or, when the replacement representation is more concise, a {@code REPLACE};
	 * the receiver queues it until the transaction's last write in either form
	 * and never includes it in the gather.
	 */
	private static void validateWriteRole(ChangeStreamDocument<BsonDocument> event, WriteRole role) throws UnprocessableEventException {
		switch (event.getOperationType()) {
			case UPDATE -> {
				if (role == WriteRole.PART) {
					throw new UnprocessableEventException(
						"A sub-part write must be a REPLACE, not an UPDATE",
						event.getOperationType());
				}
			}
			case INSERT -> {
				if (role == WriteRole.PDEL) {
					throw new UnprocessableEventException(
						"A pre-delete must be an UPDATE or REPLACE, not an INSERT",
						event.getOperationType());
				}
			}
			default -> { }
		}
	}

	/**
	 * Every state write in a transaction carries a {@code writeId} naming its
	 * role. The one exception is a {@code DELETE}, which cannot set fields and
	 * so is {@link WriteRole#UNMARKED}. A missing marker on any other event, or
	 * a value with an unrecognized prefix, is a writer error.
	 */
	private static WriteRole writeRoleOf(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException {
		if (event.getOperationType() == DELETE) {
			return WriteRole.UNMARKED;
		}
		BsonValue writeId = switch (event.getOperationType()) {
			case UPDATE -> {
				UpdateDescription description = event.getUpdateDescription();
				yield description == null || description.getUpdatedFields() == null
					? null
					: description.getUpdatedFields().get(DocumentFields.writeId.name());
			}
			case INSERT, REPLACE -> {
				BsonDocument fullDocument = event.getFullDocument();
				yield fullDocument == null ? null : fullDocument.get(DocumentFields.writeId.name());
			}
			default -> null;
		};
		if (writeId == null) {
			throw new UnprocessableEventException(
				(isRootDocumentEvent(event) ? "Root " : "")
					+ event.getOperationType().getValue() + " without a writeId",
				event.getOperationType());
		}
		WriteRole role = WriteRole.of(writeId).orElseThrow(() -> new UnprocessableEventException(
			"Unrecognized writeId " + writeId, event.getOperationType()));
		validateWriteRole(event, role);
		return role;
	}

	private static boolean isRootDocumentEvent(ChangeStreamDocument<BsonDocument> event) {
		if (event.getDocumentKey() == null) {
			return false;
		}
		return ROOT_DOCUMENT_ID.equals(documentIdOf(event));
	}

	/**
	 * @return true if this update changes only the {@code lockId} field, which does
	 * not change the state
	 */
	private static boolean isLockOnlyUpdate(ChangeStreamDocument<BsonDocument> event) {
		if (event.getOperationType() != OperationType.UPDATE) {
			LOGGER.trace("Not a lock-only update: operation is {}", event.getOperationType());
			return false;
		}
		UpdateDescription description = event.getUpdateDescription();
		if (description == null) {
			LOGGER.trace("Not a lock-only update: update has no description");
			return false;
		}
		if (description.getRemovedFields() != null && !description.getRemovedFields().isEmpty()) {
			LOGGER.trace("Not a lock-only update: removed fields {}", description.getRemovedFields());
			return false;
		}
		BsonDocument updatedFields = description.getUpdatedFields();
		if (updatedFields == null
			|| updatedFields.size() != 1
			|| !updatedFields.containsKey(DocumentFields.lockId.name())) {
			LOGGER.trace("Not a lock-only update: updated fields {}", updatedFields);
			return false;
		}
		return true;
	}

	private void processTree(List<ChangeStreamDocument<BsonDocument>> treeEvents) throws UnprocessableEventException {
		if (treeEvents.isEmpty()) {
			return;
		}
		// The writer sends the topmost document's write last, so the last event
		// is the topmost write, and its cluster time is the frontier a flush
		// waits for.
		ChangeStreamDocument<BsonDocument> topmostEvent = treeEvents.getLast();
		BsonTimestamp submitted = requireNonNull(topmostEvent.getClusterTime());
		List<ChangeStreamDocument<BsonDocument>> priorEvents = treeEvents.subList(0, treeEvents.size() - 1);
		BsonString docId = documentIdOf(topmostEvent);
		LOGGER.debug("Event tree: topmost {}; {} prior events", docId.getValue(), priorEvents.size());
		MapValue<String> diagnosticAttributes = diagnosticAttributesFor(docId);

		try (
			var _ = context.withOnly(diagnosticAttributes)
		) {
			switch (topmostEvent.getOperationType()) {
				case INSERT, REPLACE: {
					BsonDocument fullDocument = topmostEvent.getFullDocument();
					if (fullDocument == null) {
						throw new UnprocessableEventException("Missing fullDocument on topmost event", topmostEvent.getOperationType());
					}

					LOGGER.debug("Topmost event is last event: {}", topmostEvent.getOperationType());
					propagateDownstream(topmostEvent, priorEvents);
				} break;
				case UPDATE: {
					LOGGER.debug("Topmost event is last event: {}", topmostEvent.getOperationType());
					propagateDownstream(topmostEvent, priorEvents);
				} break;
				case DELETE: {
					// Root-document deletions are rejected in onEvent, so this is a
					// sub-document deletion, which leaves the assembled state unchanged.
					assert !ROOT_DOCUMENT_ID.equals(docId) : "Root document deletion should have been rejected";
					LOGGER.debug("Document has been deleted");
				} break;
				default: {
					throw new UnprocessableEventException("Cannot process event", topmostEvent.getOperationType());
				}
			}
		}
		BsonString writeId = writeIdOf(topmostEvent);
		if (writeId != null) {
			markSubmitted(submitted, writeId);
		}
	}

	private void propagateDownstream(ChangeStreamDocument<BsonDocument> topmostEvent, List<ChangeStreamDocument<BsonDocument>> priorEvents) throws UnprocessableEventException {
		switch (topmostEvent.getOperationType()) {
			case INSERT: case REPLACE: {
				BsonDocument fullDocument = topmostEvent.getFullDocument();
				if (fullDocument == null) {
					throw new UnprocessableEventException("Missing fullDocument on topmost event", topmostEvent.getOperationType());
				}

				BsonDocument state = fullDocument.getDocument(DocumentFields.state.name(), null);
				if (state == null) {
					throw new UnprocessableEventException("Missing state field", topmostEvent.getOperationType());
				}

				Reference<?> topmostRef = documentIdToRef(
					documentIdOf(topmostEvent).getValue(), topmostEvent);
				BsonDocument bsonState;
				List<BsonDocument> parts = subpartDocuments(priorEvents);
				if (parts.isEmpty()) {
					LOGGER.debug("No prior events");
					bsonState = state;
				} else {
					LOGGER.debug("{} prior events", parts.size());
					parts.add(fullDocument);
					bsonState = gather(parts); // Mutates parts
				}

				LOGGER.debug("| Replace downstream {}", topmostRef);
				submitReplacementDownstream(topmostRef, bsonState);
			} break;
			case UPDATE: {
				Reference<?> topmostRef = documentIdToRef(documentIdOf(topmostEvent).getValue(), topmostEvent);
				UpdateDescription updateDescription = topmostEvent.getUpdateDescription();
				if (updateDescription != null) {
					BsonDocument updatedFields = updateDescription.getUpdatedFields();
					if (updatesState(updatedFields)) {
						replaceUpdatedFields(topmostRef, updatedFields, subpartDocuments(priorEvents), topmostEvent.getOperationType());
					} else {
						// The root update changed only metadata. Any state change in this
						// transaction is in the part documents written earlier, as in a
						// same-format refurbish whose root stub state is unchanged.
						submitChangedSubparts(priorEvents);
					}
					deleteRemovedFields(topmostRef, updateDescription.getRemovedFields(), topmostEvent.getOperationType());
				}
			} break;
			case DELETE: {
				// No other events in the transaction matter if the topmost document is deleted
				Reference<?> deletedDocRef = targetDocumentRef(documentIdToRef(documentIdOf(topmostEvent).getValue(), topmostEvent));
				LOGGER.debug("| Delete downstream {}", deletedDocRef);
				downstream.submitDeletion(deletedDocRef);
			} break;
			default: {
				throw new UnprocessableEventException("Cannot process event", topmostEvent.getOperationType());
			}
		}
	}

	private List<BsonDocument> subpartDocuments(List<ChangeStreamDocument<BsonDocument>> priorEvents) {
		return priorEvents.stream()
			.filter(PandoFormatDriver::isPart)
			.map(this::fullDocumentForSubPart)
			.collect(toCollection(ArrayList::new));
	}

	private static boolean isPart(ChangeStreamDocument<BsonDocument> event) {
		return WriteRole.of(writeIdOf(event))
			.filter(WriteRole.PART::equals)
			.isPresent();
	}

	private static boolean updatesState(@Nullable BsonDocument updatedFields) {
		return updatedFields != null
			&& updatedFields.keySet().stream().anyMatch(name -> name.startsWith(DocumentFields.state.name()));
	}

	/**
	 * Submits replacements for prior sub-part writes whose content changed.
	 * <p>
	 * Because there is no topmost state field to gather into, each changed part
	 * is submitted separately, so this can produce multiple downstream updates
	 * from one change event. Unchanged part rewrites are skipped so they do not
	 * fire hooks.
	 * <p>
	 * This occurs when a same-format refurbish rewrites part documents while
	 * changing only root metadata, typically to materialize polyfilled fields
	 * for readers whose data structure treats them as optional fields. Normal
	 * Pando updates carry their state change in the topmost document, so they
	 * never reach this path.
	 */
	private void submitChangedSubparts(List<ChangeStreamDocument<BsonDocument>> priorEvents) throws UnprocessableEventException {
		for (ChangeStreamDocument<BsonDocument> event : priorEvents) {
			if (isPart(event)) {
				Reference<?> ref = documentIdToRef(documentIdOf(event).getValue(), event);
				BsonDocument state = fullDocumentForSubPart(event).getDocument(DocumentFields.state.name(), null);
				if (state == null) {
					throw new UnprocessableEventException("Missing state field", event.getOperationType());
				}
				submitReplacementIfChanged(ref, state);
			}
		}
	}

	private <T> void submitReplacementIfChanged(Reference<T> ref, BsonDocument state) {
		T newValue = formatter.document2object(state, ref);
		boolean changed;
		try (var _ = boskInfo.bosk().readSession()) {
			changed = !newValue.equals(ref.valueIfExists());
		}
		if (changed) {
			LOGGER.debug("Replacing changed sub-part downstream {}", ref);
			downstream.submitReplacement(ref, newValue);
		} else {
			LOGGER.debug("Ignoring unchanged sub-part {}", ref);
		}
	}

	private @NonNull BsonDocument fullDocumentForSubPart(ChangeStreamDocument<BsonDocument> event) {
		BsonDocument result = event.getFullDocument();
		if (result == null) {
			throw new IllegalStateException("No full document in change stream event for subpart: " + event.getOperationType() + " on " + event.getDocumentKey());
		}
		return result;
	}

	/**
	 * This lets us use Java generics to avoid some ugly typecasts
	 */
	private <T> void submitReplacementDownstream(Reference<T> topmostRef, BsonDocument bsonState) {
		T newValue = formatter.document2object(bsonState, topmostRef);
		downstream.submitReplacement(topmostRef, newValue);
	}

	private Reference<?> documentIdToRef(String documentId, ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException {
		// referenceTo does everything we need already. Build a fake dotted field name and use that
		String dottedName = "state" + documentId
			.replace('|', '.');
		try {
			return BsonFormatter.referenceTo(dottedName, rootRef);
		} catch (InvalidTypeException e) {
			throw new UnprocessableEventException("Invalid path from document ID: \"" + documentId + "\"", e, event.getOperationType());
		}
	}

	//
	// MongoDB helpers
	//

	/**
	 * A note on <em>pre-delete</em> operations:
	 * <p>
	 * A replacement that has sub-parts writes those sub-parts as separate
	 * documents, then sets the target field to a stub in the topmost document.
	 * The topmost document's update carries the {@code writeId} that identifies
	 * the transaction's last write.
	 * <p>
	 * Before setting the field, we pre-delete it: we unset it.
	 * This ensures the field changes even when the new value equals
	 * the old one, so the last write's {@code updatedFields} includes it and we
	 * can gather the sub-parts into the value we send downstream. Without this,
	 * an update whose value happened to be unchanged could leave us unable to
	 * tell which state field changed.
	 * <p>
	 * Sub-parts are written only once the operation has established that the
	 * replacement will write the target document, so a replacement that turns
	 * out to be a no-op performs no writes at all.
	 * <p>
	 * <em>Implementation note</em>: While {@link SequoiaFormatDriver} has calls like <code>doUpdate</code>,
	 * Pando uses <code>doReplacement</code> and <code>doDelete</code>.
	 * The reason is that Sequoia, being a single-document format, can implement all its preconditions
	 * (be they conditional updates, or existence of containing objects, etc.) as query filters,
	 * and so can do every update (replacements and deletions) as a single document update operation.
	 * In contrast, Pando implements its preconditions using read operations and actual if statements in the code,
	 * and so the actual replacement/deletion is unconditional, because it won't be executed if the precondition fails.
	 * <p>
	 * TODO: We could organize the Sequoia code in a similar manner if doReplacement and doDelete
	 *  accepted filter arguments (which Pando simply wouldn't use).
	 *  Sequoia can't tell the zero-match cases apart from the write result alone,
	 *  but {@link UpdateDriver} resolves them by checking the format whenever an
	 *  update matches nothing.
	 */
	private Outcome doReplacement(PreparedReplacement prepared) {
		Reference<?> target = prepared.target();
		Reference<?> targetDocRef = prepared.targetDocRef();
		BsonValue value = prepared.value();
		boolean hasSubParts = prepared.hasSubParts();
		LOGGER.debug("doReplacement({})", target);
		if (value instanceof BsonDocument) {
			deletePartsUnder(target);
		}
		if (rootRef.equals(targetDocRef)) {
			LOGGER.debug("| Root ref is topmost");
			writeSubPartsIfAny(prepared);
			if (hasSubParts) {
				preDeleteField(prepared, rootRef, documentFilter(rootRef));
			} else {
				LOGGER.debug("| Skipping root pre-delete for {}: no sub-parts", target);
			}
			LOGGER.debug("| Update root document");
			boolean changed = doUpdate(replacementDoc(target, value, rootRef), standardPreconditions(target, rootRef, documentFilter(rootRef)));
			if (changed) {
				return COMMIT;
			} else {
				LOGGER.debug("| Replacement had no effect; aborting transaction");
				return ABORT;
			}
		} else if (target.equals(targetDocRef)) {
			return replaceGraftPointEntry(prepared);
		} else if (hasSubParts && !containerExists(targetDocRef)) {
			LOGGER.debug("Container is not part of the state; ignoring replacement of {}", target);
			return ABORT;
		} else {
			writeSubPartsIfAny(prepared);
			BsonDocument filter = documentFilter(targetDocRef);
			if (hasSubParts) {
				preDeleteField(prepared, targetDocRef, filter);
			} else {
				LOGGER.debug("| Skipping pre-delete for {}: no sub-parts", target);
			}
			// This is the topmost document's write, and the writer writes it last,
			// so it carries the last: writeId and the diagnostics.
			// No other document is written here.
			boolean changed = doUpdate(replacementDoc(target, value, targetDocRef), standardPreconditions(target, targetDocRef, filter));

			if (changed) {
				return COMMIT;
			} else {
				LOGGER.debug("| Replacement had no effect; aborting transaction");
				return ABORT;
			}
		}
	}

	/**
	 * Replaces a whole state document, which is an entry in a graft-point container.
	 * <p>
	 * If the container does not exist, the replacement is ignored and the
	 * transaction is aborted.
	 * <p>
	 * Otherwise, if the container has a stub for the entry, the entry already
	 * exists, and the replacement is an update of the entry's own document: it
	 * refreshes the document's writeId and leaves the container untouched. The
	 * entry's document is then the topmost document of the transaction.
	 * <p>
	 * Otherwise, the entry is being created. Its document is replaced, and the
	 * container's stub is added as the transaction's topmost write. That applies
	 * also when a deleted entry's document is still present as an orphan, so the
	 * presence of the document alone does not mean the entry exists.
	 * <p>
	 * The sub-parts are written only after the container check succeeds, so a
	 * replacement into a deleted subtree performs no writes at all.
	 */
	private Outcome replaceGraftPointEntry(PreparedReplacement prepared) {
		Reference<?> target = prepared.target();
		Reference<?> containerRef = targetDocumentRef(target.enclosingReference(Object.class));
		if (!containerExists(containerRef)) {
			LOGGER.debug("Parent does not exist; ignoring replacement of {}", target);
			return ABORT;
		}
		writeSubPartsIfAny(prepared);
		if (hasStub(target, containerRef)) {
			return updateGraftPointEntry(prepared);
		} else {
			return createGraftPointEntryAndStub(target, containerRef, prepared.value());
		}
	}

	/**
	 * A whole graft-point entry exists iff its container has a stub for it and
	 * that container itself exists. The entry's own document may be an orphan
	 * left behind by a HASTY deletion, so its presence alone does not mean the
	 * entry exists, and a whole deleted subtree can remain on disk.
	 */
	private boolean entryExists(Reference<?> entryRef) {
		Reference<?> containerRef = targetDocumentRef(entryRef.enclosingReference(Object.class));
		if (!hasStub(entryRef, containerRef)) {
			return false;
		} else if (containerRef.isRoot()) {
			return true;
		} else {
			return entryExists(containerRef);
		}
	}

	/**
	 * @return true if the entry's container exists, so the entry can be created
	 * or updated
	 */
	private boolean containerExists(Reference<?> containerRef) {
		return containerRef.isRoot() || entryExists(containerRef);
	}

	private boolean hasStub(Reference<?> entryRef, Reference<?> containerRef) {
		String stubKey = dottedFieldNameOf(entryRef, containerRef);
		BsonDocument stubFilter = documentFilter(containerRef)
			.append(stubKey, new BsonDocument("$exists", TRUE));
		return documentExists(stubFilter);
	}

	private Outcome updateGraftPointEntry(PreparedReplacement prepared) {
		Reference<?> target = prepared.target();
		LOGGER.debug("| Replacing existing document {}", target);
		if (prepared.hasSubParts()) {
			preDeleteField(prepared, target, documentFilter(target));
		}
		BsonDocument update = replacementDoc(target, prepared.value(), target);
		// The container has a stub for this entry, so its document exists:
		// creation and deletion write the two atomically.
		if (doUpdate(update, documentFilter(target))) {
			return COMMIT;
		} else {
			LOGGER.debug("| Replacement had no effect; aborting transaction");
			return ABORT;
		}
	}

	private <T> Outcome createGraftPointEntryAndStub(Reference<T> target, Reference<?> containerRef, BsonValue value) {
		LOGGER.debug("| Creating document {}", target);
		BsonDocument document = documentFilter(target).clone()
			.append(DocumentFields.epoch.name(), new BsonString(epoch.toString()))
			// This is a sub-part write, so not the last one. It still needs a
			// fresh writeId: an orphan document can already contain this state,
			// and replacing it with identical contents emits no event, leaving
			// the receiver unable to assemble the entry.
			.append(DocumentFields.writeId.name(), WriteRole.PART.newWriteId())
			.append(DocumentFields.diagnostics.name(), formatter.encodeDiagnostics(context.getAttributes()));
		document.append(DocumentFields.state.name(), value);
		doReplace(documentFilter(target), document);

		// The container's stub is the transaction's topmost and last write.
		BsonDocument containerUpdate = replacementDoc(target, TRUE, containerRef);
		if (doUpdate(containerUpdate, standardPreconditions(target, containerRef, documentFilter(containerRef)))) {
			return COMMIT;
		} else {
			LOGGER.debug("| Container write had no effect; aborting transaction");
			return ABORT;
		}
	}

	private <T> Outcome doDelete(Reference<T> target) {
		deletePartsUnder(target);
		Reference<?> targetDocRef = targetDocumentRef(target);
		Reference<?> topmostRef = targetDocRef;
		if (targetDocRef.equals(target)) {
			// Delete the whole document
			if (settings.experimental().orphanDocumentMode() == HASTY) {
				LOGGER.debug("Skipping deleting document({}) in {} mode", target, HASTY);
			} else {
				throw new NotYetImplementedException("Earnest mode not yet implemented");
			}

			assert !targetDocRef.path().isEmpty(): "Can't delete the root reference";
			// Move up to the parent document to delete the "true" stub
			topmostRef = targetDocumentRef(targetDocRef.enclosingReference(Object.class));
			LOGGER.debug("| Move up to enclosing topmost reference {}", topmostRef);
		}

		// The topmost write is the update that removes the field from its
		// containing document, setting that document's writeId. A DELETE cannot
		// carry a writeId, so it is never the last write.
		if (doUpdate(deletionDoc(target, topmostRef), standardPreconditions(target, topmostRef, documentFilter(topmostRef)))) {
			return COMMIT;
		} else {
			LOGGER.debug("| Deletion had no effect; aborting transaction");
			return ABORT;
		}
	}

	/**
	 * Evaluates the precondition as a conditional update that also makes this
	 * transaction a writer of the document that holds it, so a concurrent write cannot
	 * change the value before this transaction commits. If the update matches nothing,
	 * the precondition does not hold, and the caller must not write the target.
	 * <p>
	 * The lock is this transaction's write intent, so there is nothing to release;
	 * commit or abort ends it.
	 *
	 * @return true if the precondition holds
	 * @see <a href="https://www.mongodb.com/docs/manual/core/transactions-production-consideration/#in-progress-transactions-and-stale-reads">In-progress Transactions and Stale Reads</a>
	 */
	private boolean checkPrecondition(Reference<Identifier> precondition, Identifier requiredValue) {
		Reference<?> preconditionDocRef = targetDocumentRef(precondition);
		if (!preconditionDocRef.isRoot() && !entryExists(preconditionDocRef)) {
			LOGGER.debug("Precondition fail: {} does not exist", preconditionDocRef);
			return false;
		}
		BsonDocument filter = documentFilter(preconditionDocRef)
			.append(dottedFieldNameOf(precondition, preconditionDocRef), new BsonString(requiredValue.toString()));
		LOGGER.debug("Precondition filter: {}", filter);
		BsonDocument lockUpdate = new BsonDocument("$set",
			new BsonDocument(DocumentFields.lockId.name(), new BsonObjectId()));
		if (doUpdate(lockUpdate, filter)) {
			return true;
		} else {
			LOGGER.debug("Precondition fail: {} != {}", precondition, requiredValue);
			return false;
		}
	}

	private boolean documentExists(BsonDocument filter) {
		return 0 != collection.countDocuments(filter, new CountOptions().limit(1));
	}

	/**
	 * @return {@link Reference} to the bosk object corresponding to the document
	 * that contains the given <code>target</code>.
	 */
	private Reference<?> targetDocumentRef(Reference<?> target) {
		if (target.path().isEmpty()) {
			return rootRef;
		}

		// The target document reference is the "deepest" one that matches the target reference.
		// graftPoints is in descending order of depth.
		// TODO: This could be done more efficiently, perhaps using a trie
		int targetPathLength = target.path().length();
		for (var candidateContainer: graftPoints) {
			int containerPathLength = candidateContainer.path().length();
			if (containerPathLength <= targetPathLength - 1) {
				if (candidateContainer.path().matchesPrefixOf(target.path())) {
					try {
						return candidateContainer.boundBy(target.path()).then(Object.class,
							// The container plus one segment from the target ref
							target.path().segment(containerPathLength)
						);
					} catch (InvalidTypeException e) {
						throw new AssertionError("Unexpected exception forming targetDocumentRef from container " + candidateContainer + " and target " + target);
					}
				}
			}
		}
		return rootRef;
	}

	@Override
	public BsonDocument rootDocumentsFilter() {
		return new BsonDocument("_id", ROOT_DOCUMENT_ID);
	}

	@Override
	protected BsonDocument documentFilter(Reference<?> docRef) {
		return new BsonDocument("_id", new BsonString(docBsonPath(docRef, rootRef)));
	}

	private void preDeleteField(PreparedReplacement prepared, Reference<?> startingRef, BsonDocument filter) {
		Reference<?> target = prepared.target();
		String key = dottedFieldNameOf(target, startingRef);
		BsonDocument update = new BsonDocument("$unset", new BsonDocument(key, BsonNull.VALUE))
			.append("$set", new BsonDocument(DocumentFields.writeId.name(), WriteRole.PDEL.newWriteId()));
		preDelete(target, startingRef, filter, key, update);
	}

	private <T> void preDelete(Reference<T> target, Reference<?> startingRef, BsonDocument filter, String key, BsonDocument update) {
		LOGGER.debug("| Pre-delete field {} in {}", key, startingRef);
		// Marked PDEL so the receiver can tell this is not the last write.
		doUpdate(update, standardPreconditions(target, startingRef, filter));
	}

	/**
	 * @return true if something changed
	 */
	@Override
	protected boolean doUpdate(BsonDocument updateDoc, BsonDocument rawFilter) {
		BsonDocument filter = withEpoch(rawFilter);
		LOGGER.trace("| Update: {}", updateDoc);
		LOGGER.debug("| Filter: {}", filter);
		UpdateResult result = collection.updateOne(filter, updateDoc);
		LOGGER.debug("| Update result: {}", result);
		requireAcknowledged(result, filter, updateDoc, "Update");
		return result.getMatchedCount() >= 1;
	}

	/**
	 * Replaces a whole document, creating it if it does not exist.
	 * <p>
	 * Unlike {@link #doUpdate}, which does nothing unless the document already
	 * exists, this creates the document when it is absent.
	 */
	private void doReplace(BsonDocument rawFilter, BsonDocument replacement) {
		BsonDocument filter = withEpoch(rawFilter);
		LOGGER.debug("| Replace: filter={} replacement={}", filter, replacement);
		UpdateResult result = collection.replaceOne(filter, replacement, new ReplaceOptions().upsert(true));
		LOGGER.debug("| Replace result: {}", result);
		requireAcknowledged(result, filter, replacement, "Replacement");
	}

	/**
	 * Call <code>downstream.{@link BoskDriver#submitReplacement submitReplacement}</code>
	 * for each updated field.
	 */
	private void replaceUpdatedFields(Reference<?> topmostRef, @Nullable BsonDocument updatedFields, List<BsonDocument> subParts, OperationType operationType) throws UnprocessableEventException {
		LOGGER.trace("| Updated fields: {}", updatedFields);
		if (updatedFields != null) {
			boolean alreadyUsedSubparts = false;
			for (Entry<String, BsonValue> entry : updatedFields.entrySet()) {
				String dottedName = entry.getKey();
				if (dottedName.startsWith(DocumentFields.state.name())) {
					Reference<Object> ref;
					try {
						ref = BsonFormatter.referenceTo(dottedName, topmostRef);
					} catch (InvalidTypeException e) {
						logNonexistentField(dottedName, e);
						continue;
					}

					if (alreadyUsedSubparts) {
						throw new IllegalStateException("Not expecting an update event that changes multiple state fields");
					} else {
						alreadyUsedSubparts = true;
					}

					BsonValue replacementValue = entry.getValue();
					if (replacementValue instanceof BsonDocument) {
						LOGGER.debug("Replacement value for {} is a document; gathering with {} sub-parts",
							ref, subParts.size());
						// Sub-part document IDs are absolute BSON paths, so the
						// synthetic part for the replaced value must be absolute too.
						String partID = docBsonPath(ref, rootRef);
						BsonDocument partDocument = new BsonDocument()
							.append("_id", new BsonString(partID))
							.append("state", replacementValue);
						ArrayList<BsonDocument> parts = new ArrayList<>(subParts.size() + 1);
						parts.addAll(subParts);
						parts.add(partDocument);

						replacementValue = gather(parts);
					} else if (subParts.isEmpty()) {
						LOGGER.debug("Replacement value is scalar: {}", replacementValue);
					} else if (TRUE.equals(replacementValue)) {
						LOGGER.debug("Replacement value is stub; gather {} subparts", subParts.size());
						replacementValue = gather(subParts);
					} else {
						throw new UnprocessableEventException("Scalar " + replacementValue + " has subparts:\n\t" + subParts, operationType);
					}

					LOGGER.debug("| Replace {}", ref);
					LOGGER.trace("| New value: {}", replacementValue);
					Object replacement = formatter.bsonValue2object(replacementValue, ref);
					downstream.submitReplacement(ref, replacement);
					LOGGER.trace("| Done replacing {}", ref);
				}
			}
		}
	}

	/**
	 * Call <code>downstream.{@link BoskDriver#submitDeletion submitDeletion}</code>
	 * for each removed field.
	 */
	private void deleteRemovedFields(Reference<?> topmostRef, @Nullable List<String> removedFields, OperationType operationType) throws UnprocessableEventException {
		if (removedFields != null) {
			for (String dottedName : removedFields) {
				if (dottedName.startsWith(DocumentFields.state.name())) {
					Reference<Object> ref;
					try {
						ref = BsonFormatter.referenceTo(dottedName, topmostRef);
					} catch (InvalidTypeException e) {
						logNonexistentField(dottedName, e);
						continue;
					}
					LOGGER.debug("| Delete {}", ref);
					downstream.submitDeletion(ref);
				} else {
					ignoreRemovedMetadataField(dottedName);
				}
			}
		}
	}

	private <T> void deletePartsUnder(Reference<T> target) {
		// This whole method is pretty "best-effort" right now. More work to do if we really want to be EARNEST
		Reference<?> targetDocRef = targetDocumentRef(target);
		if (targetDocRef.equals(target)) {
			if (settings.experimental().orphanDocumentMode() == HASTY) {
				LOGGER.debug("Skipping deletePartsUnder({}) in {} mode", target, HASTY);
			} else {
				String prefix;
				if (targetDocRef.path().isEmpty()) {
					prefix = "|";
				} else {
					prefix = docBsonPath(targetDocRef, rootRef) + "|";
				}

				// Every doc whose ID starts with the prefix and has at least one more character
				Bson filter = regex("_id", "^" + Pattern.quote(prefix) + ".");

				DeleteResult result = collection.deleteMany(filter);
				LOGGER.debug("deletePartsUnder({}) result: {} filter: {}", targetDocRef, result, filter);
			}
		} else {
			// TODO!
			assert settings.experimental().orphanDocumentMode() == HASTY;
			LOGGER.debug("Skipping deletePartsUnder({}) because target document is different: {}", target, targetDocRef);
		}
	}


	private void writeSubPartsIfAny(PreparedReplacement prepared) {
		if (prepared.hasSubParts()) {
			writeSubParts(prepared.subParts());
		}
	}

	/**
	 * Writes the sub-part documents produced by {@link #scatter}.
	 */
	private void writeSubParts(List<BsonDocument> subParts) {
		LOGGER.debug("Writing {} sub-parts", subParts.size());
		List<SessionCollection.WriteRequest> writes = new ArrayList<>(
			Math.min(subParts.size(), MAX_SUB_PARTS_PER_BULK_WRITE));
		for (BsonDocument part: subParts) {
			// scatter() already prepended idPrefix to the _id; don't prepend it again
			BsonString id = part.getString("_id");
			BsonDocument filter = new BsonDocument("_id", id);
			part.put(DocumentFields.epoch.name(), new BsonString(epoch.toString()));
			// A fresh writeId makes the write observable even when the part's
			// state is unchanged. The receiver needs the full document of every
			// part to assemble the replaced state; an identical replacement
			// would otherwise not appear in the change stream at all.
			part.put(DocumentFields.writeId.name(), WriteRole.PART.newWriteId());
			// We _must_ get the precise full document for sub-parts in the event
			// stream, or we can't form the whole. Both an INSERT (when the part is
			// absent) and a REPLACE (when it already exists) carry it, so one
			// upserting replace suffices; a delete followed by an insert would be
			// two writes per part.
			LOGGER.trace("Upsert sub-part: filter={} replacement={}", filter, part);
			writes.add(new SessionCollection.WriteRequest(
				new ReplaceOneModel<>(filter, part, new ReplaceOptions().upsert(true))));
			if (writes.size() == MAX_SUB_PARTS_PER_BULK_WRITE) {
				collection.bulkWrite(writes);
				writes.clear();
			}
		}
		if (!writes.isEmpty()) {
			collection.bulkWrite(writes);
		}
	}

	@Override
	public String toString() {
		return description;
	}

	/**
	 * The largest number of sub-parts sent in a single {@code bulkWrite}.
	 * <p>
	 * We don't know how large the documents will be: that depends on the graft
	 * points the user chooses. Three thousand is a compromise that has no
	 * pathological case across that range. For small documents it gives commands
	 * of about a megabyte and saves nearly all of the round trips; for documents
	 * up to about 8 KB it keeps the command at half the server's message-size
	 * limit; and for larger documents the driver splits the command further at
	 * that limit. It is also well past the point where per-command overhead
	 * matters, so larger groups would save little.
	 */
	static final int MAX_SUB_PARTS_PER_BULK_WRITE = 3_000;

	private static final Logger LOGGER = LoggerFactory.getLogger(PandoFormatDriver.class);
}
