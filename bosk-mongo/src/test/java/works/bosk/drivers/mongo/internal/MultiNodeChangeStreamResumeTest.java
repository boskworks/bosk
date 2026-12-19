package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@InjectFields
@MultiNodeMongo
class MultiNodeChangeStreamResumeTest extends AbstractMultiNodeMongoDriverTest {
	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings();
	}

	@Test
	void resumeAfterTokenWorksAcrossStepDown(TestInfo testInfo) throws InterruptedException {
		ClientSettings clients = ClientSettings.derive(multiNodeService.clientSettings(testInfo), driverSettings);
		try (MongoClient client = MongoClients.create(clients.changeStream())) {
			MongoCollection<BsonDocument> collection = client.getDatabase("probeResume").getCollection("probe", BsonDocument.class);
			collection.drop();
			BsonDocument token;
			try (MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor = ChangeReceiver.watch(collection, 1000).cursor()) {
				collection.insertOne(new BsonDocument("_id", new BsonString("a")));
				assertEquals("a", cursor.next().getDocumentKey().getString("_id").getValue());
				token = cursor.getResumeToken();
				multiNodeService.stepDown(3);
				collection.insertOne(new BsonDocument("_id", new BsonString("b")));
				MongoException e = assertThrows(MongoException.class, cursor::next);
				assertEquals(11602, e.getCode(), "Step-down interrupts a primary change stream with InterruptedDueToReplStateChange");
			}
			try (MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor2 = ChangeReceiver.watch(collection, 1000).resumeAfter(token).cursor()) {
				collection.insertOne(new BsonDocument("_id", new BsonString("c")));
				assertEquals("b", cursor2.next().getDocumentKey().getString("_id").getValue(),
					"Resuming from the saved token delivers the write made during the step-down");
			}
		}
	}
}
