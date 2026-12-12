package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.Test;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;

import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Sorts.ascending;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.AbstractFormatDriver.lastWriteFilter;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;

/**
 * Verifies the MongoDB behaviour the flush probe relies on: the cluster time a
 * transaction's events carry, and where a cursor with no start option begins.
 * <p>
 * If either fails after a MongoDB upgrade, revisit {@link FlushBarrier.Frontier}
 * and the flush probe.
 */
@ReplayLogsOnFailure
@InjectFields
class ChangeStreamFrontierTest extends AbstractMongoDriverTest {
	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(MongoDriverSettings.DatabaseFormat.SEQUOIA),
			Stream.of(TestParameters.EventTiming.NORMAL));
	}

	@Test
	void multiEntryTransactionEventsShareTheCommitTime() {
		MongoClient client = mongoService.client();
		MongoDatabase database = client.getDatabase(driverSettings.database());
		MongoCollection<BsonDocument> collection =
			database.getCollection(driverSettings.collection(), BsonDocument.class);
		collection.drop();
		database.createCollection(driverSettings.collection());
		BsonTimestamp start = clusterTime(client);

		int transactionDocuments = 25;
		List<BsonDocument> documents = IntStream.range(0, transactionDocuments)
			.mapToObj(i -> new BsonDocument("_id", new BsonString("d" + i))
				.append("blob", new BsonString("x".repeat(900 * 1024))))
			.toList();

		List<ChangeStreamDocument<BsonDocument>> events = new ArrayList<>();
		try (MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor =
				collection.watch().maxAwaitTime(200, MILLISECONDS).cursor()) {
			assertNull(cursor.tryNext(), "No event should precede the transaction");

			try (ClientSession session = client.startSession()) {
				session.startTransaction(TransactionOptions.builder()
					.readConcern(ReadConcern.SNAPSHOT)
					.writeConcern(WriteConcern.MAJORITY)
					.build());
				collection.insertMany(session, documents);
				session.commitTransaction();
			}

			long deadline = System.nanoTime() + SECONDS.toNanos(30);
			while (events.size() < transactionDocuments && System.nanoTime() < deadline) {
				ChangeStreamDocument<BsonDocument> event = cursor.tryNext();
				if (event != null) {
					events.add(event);
				}
			}
		}

		assertEquals(transactionDocuments, events.size(),
			"Every document in the transaction must produce an event");

		// The replica set is shared by every test, so its oplog contains other
		// transactions; without the namespace filter, getLast() could be
		// another test's commit entry.
		String namespace = driverSettings.database() + "." + driverSettings.collection();
		List<BsonDocument> oplogEntries = client.getDatabase("local")
			.getCollection("oplog.rs", BsonDocument.class)
			.find(and(gt("ts", start), exists("o.applyOps"), eq("o.applyOps.ns", namespace)))
			.sort(ascending("ts"))
			.into(new ArrayList<>());
		assertTrue(oplogEntries.size() >= 2,
			"A 22 MB transaction should span several oplog entries");
		assertTrue(oplogEntries.stream().anyMatch(ChangeStreamFrontierTest::isPartial),
			"At least one oplog entry should be marked partialTxn");

		BsonTimestamp commitTime = oplogEntries.getLast().getTimestamp("ts");
		for (ChangeStreamDocument<BsonDocument> event : events) {
			assertEquals(commitTime, event.getClusterTime(),
				"Events must carry the transaction's commit time, not their oplog entry's time");
		}

		BsonTimestamp partialTime = oplogEntries.getFirst().getTimestamp("ts");
		assertEquals(0, countAt(database, driverSettings.collection(), partialTime),
			"A snapshot before the commit entry must not contain the transaction");
		assertEquals(transactionDocuments, countAt(database, driverSettings.collection(), commitTime),
			"A snapshot at the commit entry must contain the whole transaction");
	}

	@Test
	void cursorWithoutAStartOptionReportsOnlyLaterWrites() {
		MongoClient client = mongoService.client();
		MongoDatabase database = client.getDatabase(driverSettings.database());
		MongoCollection<BsonDocument> collection =
			database.getCollection(driverSettings.collection(), BsonDocument.class);
		collection.drop();
		database.createCollection(driverSettings.collection());
		collection.insertOne(stateWrite("w1"));

		List<ChangeStreamDocument<BsonDocument>> events = new ArrayList<>();
		try (MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor =
				collection.watch(List.of(match(lastWriteFilter())))
					.maxAwaitTime(200, MILLISECONDS)
					.cursor()) {
			collection.insertOne(stateWrite("w2"));

			long deadline = System.nanoTime() + SECONDS.toNanos(30);
			while (events.isEmpty() && System.nanoTime() < deadline) {
				ChangeStreamDocument<BsonDocument> event = cursor.tryNext();
				if (event != null) {
					events.add(event);
				}
			}
		}

		assertEquals(List.of(stateWrite("w2")),
			events.stream().map(ChangeStreamDocument::getFullDocument).toList(),
			"The cursor must not replay writes made before it opened");
	}

	private static BsonDocument stateWrite(String suffix) {
		return new BsonDocument("_id", new BsonString(suffix))
			.append(DocumentFields.writeId.name(), new BsonString("last:" + suffix));
	}

	private static boolean isPartial(BsonDocument entry) {
		BsonDocument operation = entry.getDocument("o");
		return operation.containsKey("partialTxn")
			&& operation.getBoolean("partialTxn").getValue();
	}

	private static BsonTimestamp clusterTime(MongoClient client) {
		BsonDocument hello = client.getDatabase("admin")
			.runCommand(new BsonDocument("hello", new BsonInt32(1)), BsonDocument.class);
		return hello.getDocument("$clusterTime").getTimestamp("clusterTime");
	}

	private static int countAt(MongoDatabase database, String collectionName, BsonTimestamp time) {
		BsonDocument command = new BsonDocument("find", new BsonString(collectionName))
			.append("filter", new BsonDocument())
			.append("projection", new BsonDocument("_id", new BsonInt32(1)))
			.append("readConcern", new BsonDocument("level", new BsonString("snapshot"))
				.append("atClusterTime", time))
			.append("limit", new BsonInt32(100));
		BsonDocument result = database.runCommand(command, BsonDocument.class);
		return result.getDocument("cursor").getArray("firstBatch").size();
	}
}
