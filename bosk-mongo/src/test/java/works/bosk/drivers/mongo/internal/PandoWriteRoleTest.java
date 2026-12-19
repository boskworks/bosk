package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.UpdateDescription;
import java.time.Duration;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.EnumerableByIdentifier;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.AbstractMongoDriverTest.Refs;
import static works.bosk.drivers.mongo.internal.AbstractMongoDriverTest.entity123;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Synthesizes change stream events in representations the current MongoDB
 * server does not choose for these writes:
 * <ul>
 *     <li>A pre-delete update reported as a {@code REPLACE}, which the server
 *     docs permit when the replace representation is more concise.</li>
 *     <li>A sub-part replacement reported as an {@code UPDATE}, which would
 *     lack the full document the receiver needs to gather the sub-part.</li>
 * </ul>
 */
class PandoWriteRoleTest {
	@Test
	void preDeleteReportedAsReplaceIsAcceptedAndExcludedFromGather() throws InvalidTypeException, UnprocessableEventException, CollectionRewrittenException {
		Bosk<TestEntity> bosk = newSyntheticEventBosk();
		Refs refs = bosk.buildReferences(Refs.class);
		TestEntity root;
		try (var _ = bosk.readSession()) {
			root = bosk.rootReference().value();
		}
		BsonSerializer serializer = new BsonSerializer();
		Identifier epoch = Manifest.newEpoch();
		PandoFormat format = PandoFormat.withGraftPoints("/catalog");
		Formatter formatter = new Formatter(bosk, serializer);
		PandoFormatDriver<TestEntity> driver = new PandoFormatDriver<>(
			bosk,
			null,
			MongoDriverSettings.builder().preferredDatabaseFormat(format).build(),
			format,
			serializer,
			Duration.ofSeconds(1),
			bosk.driver(),
			epoch);

		TestEntity newEntry = TestEntity.empty(entity123, refs.childCatalog(entity123)).withString("replaced");
		Catalog<TestEntity> replacement = Catalog.of(newEntry);
		BsonDocument catalogBson = (BsonDocument) formatter.object2bsonValue(replacement, refs.catalog().targetType());
		List<BsonDocument> parts = new BsonSurgeon(List.<Reference<? extends EnumerableByIdentifier<?>>>of(refs.catalog()))
			.scatter(refs.catalog(), catalogBson);
		BsonDocument partDocument = parts.getFirst()
			.append(DocumentFields.epoch.name(), new BsonString(epoch.toString()))
			.append(DocumentFields.writeId.name(), WriteRole.PART.newWriteId());
		BsonDocument stub = parts.getLast().getDocument(DocumentFields.state.name());

		BsonDocument rootState = ((BsonDocument) formatter.object2bsonValue(root, bosk.rootReference().targetType())).clone();
		rootState.remove("catalog");
		BsonDocument preDeleteDocument = new BsonDocument(DocumentFields._id.name(), new BsonString("|"))
			.append(DocumentFields.epoch.name(), new BsonString(epoch.toString()))
			.append(DocumentFields.writeId.name(), WriteRole.PDEL.newWriteId())
			.append(DocumentFields.state.name(), rootState);

		BsonDocument lsid = new BsonDocument("id", new BsonString("synthetic-session"));
		long txnNumber = 1;
		ChangeStreamDocument<BsonDocument> partEvent = replaceEvent(lsid, txnNumber, partDocument);
		ChangeStreamDocument<BsonDocument> preDeleteEvent = replaceEvent(lsid, txnNumber, preDeleteDocument);
		ChangeStreamDocument<BsonDocument> lastEvent = updateEvent(lsid, txnNumber, "|",
			new BsonDocument()
				.append("state.catalog", stub)
				.append(DocumentFields.writeId.name(), WriteRole.LAST.newWriteId()));

		driver.onEvent(partEvent);
		driver.onEvent(preDeleteEvent);
		driver.onEvent(lastEvent);

		try (var _ = bosk.readSession()) {
			assertEquals(replacement, refs.catalog().value(),
				"The receiver must gather part: events and ignore the pre-delete");
		}
	}

	@Test
	void partReportedAsUpdateIsRejected() {
		Bosk<TestEntity> bosk = newSyntheticEventBosk();
		Identifier epoch = Manifest.newEpoch();
		PandoFormat format = PandoFormat.withGraftPoints("/catalog");
		PandoFormatDriver<TestEntity> driver = new PandoFormatDriver<>(
			bosk,
			null,
			MongoDriverSettings.builder().preferredDatabaseFormat(format).build(),
			format,
			new BsonSerializer(),
			Duration.ofSeconds(1),
			bosk.driver(),
			epoch);
		ChangeStreamDocument<BsonDocument> partUpdate = updateEvent(
			new BsonDocument("id", new BsonString("synthetic-session")),
			1,
			"|catalog|123",
			new BsonDocument()
				.append("state.string", new BsonString("replaced"))
				.append(DocumentFields.writeId.name(), WriteRole.PART.newWriteId()));

		UnprocessableEventException e = assertThrows(UnprocessableEventException.class,
			() -> driver.onEvent(partUpdate));

		assertTrue(e.getMessage().contains("A sub-part write must be a REPLACE"),
			"Expected a message explaining why a part: UPDATE is rejected: " + e.getMessage());
	}

	private static Bosk<TestEntity> newSyntheticEventBosk() {
		return new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.simple());
	}

	private static ChangeStreamDocument<BsonDocument> replaceEvent(BsonDocument lsid, long txnNumber, BsonDocument fullDocument) {
		String documentId = fullDocument.getString(DocumentFields._id.name()).getValue();
		return new ChangeStreamDocument<>(
			"replace",
			new BsonDocument(),
			null,
			null,
			null,
			fullDocument,
			null,
			new BsonDocument(DocumentFields._id.name(), new BsonString(documentId)),
			new BsonTimestamp(1, 1),
			null,
			new BsonInt64(txnNumber),
			lsid,
			null,
			null,
			null);
	}

	private static ChangeStreamDocument<BsonDocument> updateEvent(BsonDocument lsid, long txnNumber, String documentId, BsonDocument updatedFields) {
		return new ChangeStreamDocument<>(
			"update",
			new BsonDocument(),
			null,
			null,
			null,
			null,
			null,
			new BsonDocument(DocumentFields._id.name(), new BsonString(documentId)),
			new BsonTimestamp(1, 1),
			new UpdateDescription(List.of(), updatedFields),
			new BsonInt64(txnNumber),
			lsid,
			null,
			null,
			null);
	}
}
