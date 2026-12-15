package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.OperationType;
import com.mongodb.client.model.changestream.UpdateDescription;
import com.mongodb.client.result.UpdateResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.BooleanSupplier;
import org.bson.BsonDocument;
import org.bson.BsonInvalidOperationException;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.BoskDriver;
import works.bosk.BoskInfo;
import works.bosk.Identifier;
import works.bosk.MapValue;
import works.bosk.Reference;
import works.bosk.StateTreeNode;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat;
import works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import works.bosk.exceptions.InvalidTypeException;

import static com.mongodb.client.model.Filters.and;
import static java.util.Objects.requireNonNull;
import static works.bosk.ReferenceUtils.isTaggedUnionCase;
import static works.bosk.ReferenceUtils.requireNotTaggedUnionCase;
import static works.bosk.ReferenceUtils.requireTagMatchesIfTaggedUnion;
import static works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat.SEQUOIA;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.DONE;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.NOTHING_CHANGED;
import static works.bosk.drivers.mongo.internal.BsonFormatter.referenceTo;

/**
 * Implements the {@link MongoDriverSettings.DatabaseFormat#SEQUOIA Sequoia} format.
 */
final class SequoiaFormatDriver<R extends StateTreeNode> extends AbstractFormatDriver<R> {
	private final String description;

	static final BsonString DOCUMENT_ID = new BsonString("boskDocument");

	SequoiaFormatDriver(
		BoskInfo<R> boskInfo,
		SessionCollection collection,
		MongoDriverSettings driverSettings,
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
	}

	@Override
	public DatabaseFormat format() {
		return SEQUOIA;
	}

	@Override
	public <T> UpdateOperation submitReplacement(Reference<T> target, T newValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		return atomic(() -> replaceInDocument(target, formatter.object2bsonValue(newValue, target.targetType()), rootRef, null, null));
	}

	@Override
	public <T> UpdateOperation submitConditionalCreation(Reference<T> target, T newValue) {
		if (isTaggedUnionCase(target)) {
			// Cases aren't created individually: the union already has a case, so
			// this path is either the active case (already exists) or inactive (nonexistent).
			return noOp();
		}
		return atomic(() -> {
			boolean changed = createInDocument(target, formatter.object2bsonValue(newValue, target.targetType()), rootRef);
			if (changed) {
				LOGGER.debug("| Object initialized");
			} else {
				LOGGER.debug("| No update");
			}
			return changed;
		});
	}

	@Override
	public <T> UpdateOperation submitDeletion(Reference<T> target) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		return atomic(() -> deleteInDocument(target, rootRef, null, null));
	}

	@Override
	public <T> UpdateOperation submitConditionalReplacement(Reference<T> target, T newValue, Reference<Identifier> precondition, Identifier requiredValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		return atomic(() -> replaceInDocument(target, formatter.object2bsonValue(newValue, target.targetType()), rootRef, precondition, requiredValue));
	}

	@Override
	public <T> UpdateOperation submitConditionalDeletion(Reference<T> target, Reference<Identifier> precondition, Identifier requiredValue) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		return atomic(() -> deleteInDocument(target, rootRef, precondition, requiredValue));
	}

	private static AtomicUpdateOperation atomic(BooleanSupplier operation) {
		return _ -> operation.getAsBoolean()? DONE: NOTHING_CHANGED;
	}

	@Override
	BsonDocument readBsonState() throws InvalidCollectionContentsException {
		try (DocCursor cursor = collection
			.find(documentFilter(rootRef))
			.limit(1)
			.cursor()
		) {
			BsonDocument document = cursor.next();
			validateEpoch(document);
			BsonString id = document.getString("_id");
			fieldTracker.seed(id, document);
			return document.getDocument(DocumentFields.state.name());
		} catch (NoSuchElementException e) {
			throw new InvalidCollectionContentsException(SEQUOIA, "State document not found: " + DOCUMENT_ID, e);
		} catch (BsonInvalidOperationException e) {
			throw new InvalidCollectionContentsException(SEQUOIA, "State document is missing required fields: " + DOCUMENT_ID, e);
		}

	}

	@Override
	public void writeAllState(R state, @Nullable BsonDocument existingRootDocument) {
		// Sequoia has only one document
		BsonValue initialState = formatter.object2bsonValue(state, rootRef.targetType());

		// Note: the manifest is written by MainDriver, so the caller must have started
		// a transaction that makes this state document write and the manifest write atomic.
		BsonDocument document = initialDocument(initialState, DOCUMENT_ID);
		fieldTracker.seed(DOCUMENT_ID, document);
		BsonDocument update = existingRootDocument == null
			? new BsonDocument("$set", document)
			: inPlaceRootUpdate(document, existingRootDocument);
		writeDocument(update);
	}

	private void writeDocument(BsonDocument update) {
		BsonDocument filter = documentFilter(rootRef);
		UpdateOptions options = new UpdateOptions().upsert(true);
		LOGGER.debug("** Writing state document for {}", DOCUMENT_ID);
		LOGGER.trace("| Filter: {}", filter);
		LOGGER.trace("| Update: {}", update);
		LOGGER.trace("| Options: {}", options);
		UpdateResult result = collection.updateOne(filter, update, options);
		LOGGER.debug("| Result: {}", result);
	}

	/**
	 * We're required to cope with anything we might ourselves do during initialization
	 * (writing the state document in {@link #writeAllState}, and the manifest that
	 * {@link MainDriver} writes).
	 */
	@Override
	public void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
		fieldTracker.processEvent(event);
		assert event.getDocumentKey() != null;
		if (isManifestID(event.getDocumentKey().get("_id"))) {
			/* We're required to cope with anything we might ourselves do during initialization,
			 * but outside that, we want to be as strict as we can
			 * so incompatible database changes don't go unnoticed.
			 */
			validateManifestEvent(event, Manifest.forSequoia(epoch));
			return;
		}
		if (!DOCUMENT_FILTER.equals(event.getDocumentKey())) {
			LOGGER.debug("Ignoring event for unrecognized document key: {}", event.getDocumentKey());
			return;
		}
		validateEventEpoch(event);
		switch (event.getOperationType()) {
			case INSERT: case REPLACE: {
				BsonDocument fullDocument = event.getFullDocument();
				if (fullDocument == null) {
					// The MongoDB docs are confusing, but it seems there should
					// always be a fullDocument for INSERT events, and probably
					// also REPLACE. That would imply that this case is impossible.
					throw new UnprocessableEventException("Missing fullDocument", event.getOperationType());
				}
				BsonString docId = documentIdOf(event);
				MapValue<String> diagnosticAttributes = diagnosticAttributesFor(docId);
				try (
					var _ = context.withOnly(diagnosticAttributes)
				) {
					BsonDocument state = fullDocument.getDocument(DocumentFields.state.name(), null);
					if (state == null) {
						throw new UnprocessableEventException("Missing state field", event.getOperationType());
					}
					R newRoot = formatter.document2object(state, rootRef);
					LOGGER.debug("| Replace {}", rootRef);
					downstream.submitReplacement(rootRef, newRoot);
				}
			} break;
			case UPDATE: {
				UpdateDescription updateDescription = event.getUpdateDescription();
				if (updateDescription != null) {
					BsonString updateDocId = documentIdOf(event);
					MapValue<String> diagnosticAttributes = diagnosticAttributesFor(updateDocId);
					try (
						var _ = context.withOnly(diagnosticAttributes)
					) {
						replaceUpdatedFields(updateDescription.getUpdatedFields());
						deleteRemovedFields(updateDescription.getRemovedFields(), event.getOperationType());
					}
				}
			} break;
			case DELETE: {
				// The only state document is the root, so its deletion means the
				// stored state is gone. Only a format-changing refurbish deletes it,
				// so the deletion signals a rewrite: reload.
				throw new CollectionRewrittenException("Root document has been deleted", event.getOperationType());
			}
			default: {
				throw new UnprocessableEventException("Cannot process event", event.getOperationType());
			}
		}
		BsonString writeId = writeIdOf(event);
		if (writeId != null) {
			markSubmitted(requireNonNull(event.getClusterTime()), writeId);
		}
	}

	@Override
	protected Bson lastStateChangeFilter() {
		// Sequoia keeps the whole state in the root document. A write carrying a
		// last: writeId completes a Bosk change, whether standalone or part of a
		// transaction.
		return and(
			new BsonDocument("documentKey._id", DOCUMENT_ID),
			lastWriteFilter());
	}

	//
	// MongoDB helpers
	//

	@Override
	protected BsonDocument documentFilter(Reference<?> documentRef) {
		return new BsonDocument("_id", DOCUMENT_ID);
	}

	@Override
	public BsonDocument rootDocumentsFilter() {
		return DOCUMENT_FILTER;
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
		// NOTE: A no-match is normal here: a conditional update whose precondition
		// failed, or an update inside a node that doesn't exist, is a no-op.
		//
		// It can also mean the bosk document has disappeared. If it was replaced
		// by a refurbish to another format, the update is not a no-op at all: it
		// was planned against the old format and would be lost unless it is
		// retried against the new one.
		//
		// Sequoia can't tell these apart from the update result, so UpdateDriver
		// asks the format driver to check the manifest whenever an update matches
		// nothing; that check turns the refurbish case into a retry against the
		// new format instead of a lost update.

		requireAcknowledged(result, filter, updateDoc, "Update");
		assert result.getMatchedCount() <= 1;
		return result.getMatchedCount() >= 1;
	}

	/**
	 * Call <code>downstream.{@link BoskDriver#submitReplacement submitReplacement}</code>
	 * for each updated field.
	 */
	private void replaceUpdatedFields(@Nullable BsonDocument updatedFields) {
		if (updatedFields == null) {
			LOGGER.trace("| (No updated fields; nothing to replace)");
		} else {
			for (Map.Entry<String, BsonValue> entry : updatedFields.entrySet()) {
				String dottedName = entry.getKey();
				if (dottedName.startsWith(DocumentFields.state.name())) {
					Reference<Object> ref;
					try {
						ref = referenceTo(dottedName, rootRef);
					} catch (InvalidTypeException e) {
						logNonexistentField(dottedName, e);
						continue;
					}
					LOGGER.debug("| Replace {}", ref);
					Object replacement = formatter.bsonValue2object(entry.getValue(), ref);
					downstream.submitReplacement(ref, replacement);
				} else {
					LOGGER.trace("| (Ignoring field: {})", dottedName);
				}
			}
		}
	}

	/**
	 * Call <code>downstream.{@link BoskDriver#submitDeletion submitDeletion}</code>
	 * for each removed field.
	 */
	private void deleteRemovedFields(@Nullable List<String> removedFields, OperationType operationType) throws UnprocessableEventException {
		if (removedFields == null) {
			LOGGER.trace("| (No removed fields; nothing to delete)");
		} else {
			for (String dottedName : removedFields) {
				if (dottedName.startsWith(DocumentFields.state.name())) {
					Reference<Object> ref;
					try {
						ref = referenceTo(dottedName, rootRef);
					} catch (InvalidTypeException e) {
						logNonexistentField(dottedName, e);
						continue;
					}
					LOGGER.debug("| Delete {}", ref);
					downstream.submitDeletion(ref);
				} else if (DocumentFields.isField(dottedName) && !DocumentFields.lockId.name().equals(dottedName)) {
					throw new UnprocessableEventException("Deletion of metadata field " + dottedName, operationType);
				} else {
					// A refurbish removes fields the current code no longer recognizes,
					// and the lockId is only a write-intent marker.
					LOGGER.debug("Ignoring removal of metadata field {}", dottedName);
				}
			}
		}
	}

	@Override
	public String toString() {
		return description;
	}

	private static final BsonDocument DOCUMENT_FILTER = new BsonDocument("_id", DOCUMENT_ID);
	private static final Logger LOGGER = LoggerFactory.getLogger(SequoiaFormatDriver.class);
}
