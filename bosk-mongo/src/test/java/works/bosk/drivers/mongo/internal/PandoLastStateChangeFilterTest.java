package works.bosk.drivers.mongo.internal;

import com.mongodb.client.MongoCollection;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static com.mongodb.client.model.Aggregates.match;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * The flush probe applies {@link AbstractFormatDriver#lastStateChangeFilter()} to
 * the change stream, so the Pando filter has to restrict both the document id and
 * the writeId.
 */
@ReplayLogsOnFailure
@InjectFields
class PandoLastStateChangeFilterTest extends AbstractMongoDriverTest {
	private static final PandoFormat FORMAT = PandoFormat.withGraftPoints("/catalog");

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(FORMAT),
			Stream.of(TestParameters.EventTiming.NORMAL));
	}

	@Test
	void eventsBesidesLast_ignored() {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(getClass().getSimpleName()),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.simple());
		var database = mongoService.client().getDatabase(driverSettings.database());
		MongoCollection<BsonDocument> collection =
			database.getCollection(driverSettings.collection(), BsonDocument.class);
		collection.drop();
		database.createCollection(driverSettings.collection());
		SessionCollection sessionCollection = SessionCollection.of(collection, mongoService.client());
		PandoFormatDriver<TestEntity> driver = new PandoFormatDriver<>(
			bosk, sessionCollection, driverSettings, FORMAT, new BsonSerializer(),
			Duration.ofSeconds(1), bosk.driver(), Manifest.newEpoch());

		try (var cursor = collection.watch(List.of(match(driver.lastStateChangeFilter())))
			.maxAwaitTime(200, MILLISECONDS)
			.cursor()) {
			for (String id : List.of("unrelated", "}", "|not-last")) {
				String writeId = id.equals("|not-last") ? "part:1" : "last:ignored";
				collection.insertOne(new BsonDocument("_id", new BsonString(id))
					.append(DocumentFields.writeId.name(), new BsonString(writeId)));
			}
			collection.insertOne(new BsonDocument("_id", new BsonString("|matched"))
				.append(DocumentFields.writeId.name(), WriteRole.LAST.newWriteId()));

			var event = cursor.next();
			assertEquals(new BsonString("|matched"), event.getDocumentKey().get("_id"),
				"The probe filter must match only last writes to state documents");
		}
	}
}
