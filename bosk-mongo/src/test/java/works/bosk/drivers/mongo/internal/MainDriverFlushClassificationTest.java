package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoConnectionPoolClearedException;
import com.mongodb.MongoCursorNotFoundException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoStalePrimaryException;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterId;
import com.mongodb.connection.ServerId;
import java.io.IOException;
import java.time.Duration;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.FlushFailureException;
import works.bosk.exceptions.RetryableFlushException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainDriverFlushClassificationTest {
	private static final Duration RETRY_AFTER = Duration.ofSeconds(42);

	@Test
	void flushTimeout_becomesRetryableFlush() {
		FlushTimeoutException e = new FlushTimeoutException("Timed out");
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void mongoTimeoutException_becomesRetryableFlush() {
		MongoTimeoutException e = new MongoTimeoutException("No primary");
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void notPrimaryException_becomesRetryableFlush() {
		MongoNotPrimaryException e = new MongoNotPrimaryException(commandResponse(10107, "not primary"), new ServerAddress());
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void connectionPoolCleared_becomesRetryableFlush() {
		MongoConnectionPoolClearedException e = new MongoConnectionPoolClearedException(
			new ServerId(new ClusterId(), new ServerAddress()), null);
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void stalePrimary_becomesRetryableFlush() {
		MongoStalePrimaryException e = new MongoStalePrimaryException("Stale primary");
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void cursorNotFound_becomesRetryableFlush() {
		MongoCursorNotFoundException e = new MongoCursorNotFoundException(1L, commandResponse(43, "cursor not found"), new ServerAddress());
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void executionTimeout_becomesRetryableFlush() {
		MongoExecutionTimeoutException e = new MongoExecutionTimeoutException(50, "operation exceeded time limit");
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void nonTransientMongoException_staysFlushFailure() {
		MongoCommandException e = new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
		FlushFailureException result = assertInstanceOf(FlushFailureException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertFalse(result instanceof RetryableFlushException,
			"An error that a retry cannot fix must not become a retryable flush");
	}

	@Test
	void timeoutNeedsReload() {
		assertTrue(MainDriver.flushNeedsReload(new FlushTimeoutException("Timed out")));
	}

	@Test
	void databaseContentChangeNeedsReload() {
		assertTrue(MainDriver.flushNeedsReload(new DatabaseContentException("Database content changed")));
	}

	@Test
	void oplogHistoryLostNeedsReload() {
		assertTrue(MainDriver.flushNeedsReload(
			new OplogHistoryLostException("Outside the oplog", new MongoTimeoutException("Aged out"))));
	}

	@Test
	void plainFlushFailureDoesNotNeedReload() {
		assertFalse(MainDriver.flushNeedsReload(new FlushFailureException("Probe failed")));
	}

	@Test
	void transientMongoExceptionDoesNotNeedReload() {
		assertFalse(MainDriver.flushNeedsReload(new MongoTimeoutException("No primary")));
	}

	@Test
	void nonTransientMongoExceptionNeedsReload() {
		assertTrue(MainDriver.flushNeedsReload(
			new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress())));
	}

	@Test
	void unexpectedExceptionNeedsReload() {
		assertTrue(MainDriver.flushNeedsReload(new IllegalStateException("Bug")));
	}

	@Test
	void plainFlushFailure_staysFlushFailure() {
		FlushFailureException e = new FlushFailureException("Read failed");
		assertSame(e, MainDriver.classifyFlushFailure(e, RETRY_AFTER));
	}

	@Test
	void retryableFlush_staysRetryableFlush() {
		RetryableFlushException e = new RetryableFlushException("Retry later", RETRY_AFTER);
		assertSame(e, MainDriver.classifyFlushFailure(e, RETRY_AFTER));
	}

	@Test
	void plainIOException_staysIOException() {
		IOException e = new IOException("I/O");
		assertSame(e, MainDriver.classifyFlushFailure(e, RETRY_AFTER));
	}

	@Test
	void disconnectedException_becomesRetryableFlush() {
		DisconnectedException e = new DisconnectedException("Disconnected");
		RetryableFlushException result = assertInstanceOf(RetryableFlushException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertEquals(RETRY_AFTER, result.retryAfter());
	}

	@Test
	void immediateReconnect_staysFlushFailure() {
		ImmediateReconnectException e = new ImmediateReconnectException(new IllegalStateException("Disrupted"));
		FlushFailureException result = assertInstanceOf(FlushFailureException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertFalse(result instanceof RetryableFlushException,
			"An immediate-reconnect condition must not become a retryable flush");
	}

	@Test
	void otherRuntimeException_becomesFlushFailure() {
		IllegalStateException e = new IllegalStateException("Bug");
		FlushFailureException result = assertInstanceOf(FlushFailureException.class,
			MainDriver.classifyFlushFailure(e, RETRY_AFTER));
		assertFalse(result instanceof RetryableFlushException,
			"A programming error must not become a retryable flush");
	}

	private static BsonDocument commandResponse(int code, String message) {
		return new BsonDocument("ok", new BsonInt32(0))
			.append("code", new BsonInt32(code))
			.append("errmsg", new BsonString(message));
	}
}
