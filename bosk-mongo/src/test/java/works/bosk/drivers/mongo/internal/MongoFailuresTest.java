package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoWriteConcernException;
import com.mongodb.MongoWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.WriteConcernError;
import java.util.List;
import java.util.Set;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.MongoDriverFixture.commandResponse;

class MongoFailuresTest {
	private static final ServerAddress SERVER = new ServerAddress();

	@Test
	void notPrimaryWriteException_isTransient() {
		MongoWriteException e = new MongoWriteException(
			new WriteError(10107, "not primary", new BsonDocument()), SERVER, Set.of());
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void notPrimaryWriteConcernException_isTransient() {
		MongoWriteConcernException e = new MongoWriteConcernException(
			new WriteConcernError(10107, "NotWritablePrimary", "not primary", new BsonDocument()),
			null, SERVER, Set.of());
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void writeConcernExceptionWithRetryableWriteErrorLabel_isTransient() {
		MongoWriteConcernException e = new MongoWriteConcernException(
			new WriteConcernError(64, "WriteConcernFailed", "retryable", new BsonDocument()),
			null, SERVER, Set.of("RetryableWriteError"));
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void nonTransientWriteException_isNotTransient() {
		MongoWriteException e = new MongoWriteException(
			new WriteError(11000, "duplicate key", new BsonDocument()), SERVER, Set.of());
		assertFalse(MongoFailures.isTransient(e));
	}

	@Test
	void bulkWriteExceptionWithNotPrimaryWriteError_isTransient() {
		MongoBulkWriteException e = new MongoBulkWriteException(
			acknowledgedBulkResult(),
			List.of(new BulkWriteError(10107, "not primary", new BsonDocument(), 0)),
			null, SERVER, Set.of());
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void bulkWriteExceptionWithNotPrimaryWriteConcernError_isTransient() {
		MongoBulkWriteException e = new MongoBulkWriteException(
			acknowledgedBulkResult(),
			List.of(),
			new WriteConcernError(10107, "NotWritablePrimary", "not primary", new BsonDocument()),
			SERVER, Set.of());
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void bulkWriteExceptionWithTransientTransactionErrorLabel_isTransient() {
		MongoBulkWriteException e = new MongoBulkWriteException(
			acknowledgedBulkResult(),
			List.of(new BulkWriteError(11000, "duplicate key", new BsonDocument(), 0)),
			null, SERVER, Set.of(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL));
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void nonTransientBulkWriteException_isNotTransient() {
		MongoBulkWriteException e = new MongoBulkWriteException(
			acknowledgedBulkResult(),
			List.of(new BulkWriteError(11000, "duplicate key", new BsonDocument(), 0)),
			null, SERVER, Set.of());
		assertFalse(MongoFailures.isTransient(e));
	}

	@Test
	void commandExceptionWithNotPrimaryCode_isTransient() {
		MongoCommandException e = new MongoCommandException(commandResponse(10107, "not primary"), SERVER);
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void nonTransientCommandException_isNotTransient() {
		MongoCommandException e = new MongoCommandException(commandResponse(13, "not authorized"), SERVER);
		assertFalse(MongoFailures.isTransient(e));
	}

	@Test
	void interruptedDueToReplStateChange_isTransient() {
		MongoCommandException e = new MongoCommandException(commandResponse(11602, "InterruptedDueToReplStateChange"), SERVER);
		assertTrue(MongoFailures.isTransient(e));
	}

	@Test
	void changeStreamHistoryLost_isNotTransient() {
		MongoCommandException e = new MongoCommandException(commandResponse(MongoFailures.CHANGE_STREAM_HISTORY_LOST, "ChangeStreamHistoryLost"), SERVER);
		assertFalse(MongoFailures.isTransient(e));
	}

	@Test
	void changeStreamFatalError_isNotTransient() {
		MongoCommandException e = new MongoCommandException(commandResponse(280, "ChangeStreamFatalError"), SERVER);
		assertFalse(MongoFailures.isTransient(e));
	}

	@Test
	void invalidResumeToken_isNonResumable() {
		MongoCommandException e = new MongoCommandException(commandResponse(260, "InvalidResumeToken"), SERVER);
		assertTrue(MongoFailures.isNonResumableChangeStreamError(e));
	}

	@Test
	void changeStreamFatalError_isNonResumable() {
		MongoCommandException e = new MongoCommandException(commandResponse(280, "ChangeStreamFatalError"), SERVER);
		assertTrue(MongoFailures.isNonResumableChangeStreamError(e));
	}

	@Test
	void changeStreamHistoryLost_isNonResumable() {
		MongoCommandException e = new MongoCommandException(commandResponse(MongoFailures.CHANGE_STREAM_HISTORY_LOST, "ChangeStreamHistoryLost"), SERVER);
		assertTrue(MongoFailures.isNonResumableChangeStreamError(e));
	}

	@Test
	void authorizationError_isResumable() {
		MongoCommandException e = new MongoCommandException(commandResponse(13, "not authorized"), SERVER);
		assertFalse(MongoFailures.isNonResumableChangeStreamError(e));
	}

	@Test
	void transientFailure_isResumable() {
		MongoNotPrimaryException e = new MongoNotPrimaryException(commandResponse(10107, "not primary"), SERVER);
		assertFalse(MongoFailures.isNonResumableChangeStreamError(e));
	}

	@Test
	void notPrimaryException_isTransient() {
		MongoNotPrimaryException e = new MongoNotPrimaryException(commandResponse(10107, "not primary"), SERVER);
		assertTrue(MongoFailures.isTransient(e));
	}

	private static BulkWriteResult acknowledgedBulkResult() {
		return BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of());
	}
}
