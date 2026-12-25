package works.bosk.drivers.mongo.internal;

import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.util.List;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;

import static com.mongodb.client.model.Aggregates.match;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static works.bosk.drivers.mongo.internal.AbstractFormatDriver.lastWriteFilter;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;

@ReplayLogsOnFailure
@InjectFields
class LastWriteFilterTest extends AbstractMongoDriverTest {
	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(MongoDriverSettings.DatabaseFormat.SEQUOIA),
			Stream.of(TestParameters.EventTiming.NORMAL));
	}

	@Test
	void lastWriteFilterMatchesLastRoleWriteIds() {
		MongoCollection<BsonDocument> collection = freshCollection();
		collection.insertOne(withWriteId("updated", "part:old"));
		collection.insertOne(withWriteId("updated-last-semicolon", "part:old"));
		collection.insertOne(withWriteId("updated-part", "part:old"));
		try (MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor =
				collection.watch(List.of(match(lastWriteFilter())))
					.maxAwaitTime(200, MILLISECONDS)
					.cursor()) {
			for (String writeId : List.of("part:1", "last", "last;")) {
				collection.insertOne(withWriteId(writeId, writeId));
			}
			collection.insertOne(withWriteId("exact", "last:"));
			collection.insertOne(withWriteId("suffix", "last:abc"));
			collection.updateOne(new BsonDocument("_id", new BsonString("updated-last-semicolon")),
				new BsonDocument("$set", new BsonDocument(DocumentFields.writeId.name(), new BsonString("last;"))));
			collection.updateOne(new BsonDocument("_id", new BsonString("updated-part")),
				new BsonDocument("$set", new BsonDocument(DocumentFields.writeId.name(), new BsonString("part:1"))));
			collection.updateOne(new BsonDocument("_id", new BsonString("updated")),
				new BsonDocument("$set", new BsonDocument(DocumentFields.writeId.name(), new BsonString("last:updated"))));

			assertEquals(new BsonString("exact"), cursor.next().getDocumentKey().get("_id"));
			assertEquals(new BsonString("suffix"), cursor.next().getDocumentKey().get("_id"));
			assertEquals(new BsonString("updated"), cursor.next().getDocumentKey().get("_id"),
				"The non-matching updates before this one must not match");
		}
	}

	private MongoCollection<BsonDocument> freshCollection() {
		MongoDatabase database = mongoService.client().getDatabase(driverSettings.database());
		MongoCollection<BsonDocument> collection =
			database.getCollection(driverSettings.collection(), BsonDocument.class);
		collection.drop();
		database.createCollection(driverSettings.collection());
		return collection;
	}

	private static BsonDocument withWriteId(String id, String writeId) {
		return new BsonDocument("_id", new BsonString(id))
			.append(DocumentFields.writeId.name(), new BsonString(writeId));
	}
}
