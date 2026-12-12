package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.ServerAddress;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A probe whose starting point has aged out of the oplog is the one database
 * failure the flush cannot clear by retrying: the barrier's frontier is fixed,
 * so the reload must come from the history loss itself.
 */
class AbstractFormatDriverTest {
	private static final int CHANGE_STREAM_HISTORY_LOST = 286;

	@Test
	void historyLost_becomesOplogHistoryLostException() {
		MongoCommandException e = commandException(CHANGE_STREAM_HISTORY_LOST, "Resume of change stream was not possible");
		OplogHistoryLostException thrown = assertThrows(OplogHistoryLostException.class,
			() -> AbstractFormatDriver.throwIfOplogHistoryLost(e));
		assertSame(e, thrown.getCause());
	}

	@Test
	void otherDatabaseFailure_isLeftAlone() {
		MongoCommandException e = commandException(13, "not authorized");
		assertDoesNotThrow(() -> AbstractFormatDriver.throwIfOplogHistoryLost(e));
	}

	private static MongoCommandException commandException(int code, String message) {
		BsonDocument response = new BsonDocument("ok", new BsonInt32(0))
			.append("code", new BsonInt32(code))
			.append("errmsg", new BsonString(message));
		return new MongoCommandException(response, new ServerAddress());
	}
}
