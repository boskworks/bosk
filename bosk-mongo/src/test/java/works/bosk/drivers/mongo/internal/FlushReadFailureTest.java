package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.FlushFailureException;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.TestParameters.SHORT_TIMESCALE;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A flush's database reads can fail transiently, for example during a
 * step-down. That says nothing about the receiver's change stream: MongoDB
 * already retried the read once, and the receiver manages its own connection.
 * So the driver retries the flush without disconnecting, and a healthy
 * receiver is left alone. Before this behaviour, the failure tore down the
 * receiver and reloaded the whole state tree.
 * <p>
 * A flush deadline timeout still disconnects: it may mean the receiver is not
 * keeping up, and reloading is the dependable recovery.
 */
@InjectFields
@ReplayLogsOnFailure
class FlushReadFailureTest extends AbstractMongoDriverTest {
	private final AtomicInteger receiverConnections = new AtomicInteger();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return Stream.of(new ParameterSet(
			"FlushReadFailureTest",
			MongoDriverSettings.builder()
				.preferredDatabaseFormat(MongoDriverSettings.DatabaseFormat.SEQUOIA)
				.timescaleMS(SHORT_TIMESCALE)
				.database("FlushReadFailureTest")));
	}

	@Test
	void flushDatabaseFailureDoesNotDisconnectTheReceiver() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failNextManifestRead = new AtomicBoolean();
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					if (start instanceof CursorStart.Now) {
						receiverConnections.incrementAndGet();
					}
					super.onCursorStarted(start);
				}
			})
			.withFindInterceptor((filter, options, cursor) -> {
				if (filter instanceof BsonDocument document
					&& MainDriver.MANIFEST_ID.equals(document.get("_id"))
					&& failNextManifestRead.compareAndSet(true, false)) {
					throw new MongoTimeoutException("Simulated transient read failure");
				}
				return cursor;
			}));
		Bosk<TestEntity> bosk;
		try {
			bosk = new Bosk<>(
				boskName(),
				TestEntity.class,
				AbstractMongoDriverTest::initialState,
				BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		} finally {
			MainDriver.resetProbes();
		}
		int connectionsBefore = receiverConnections.get();
		assertTrue(connectionsBefore >= 1, "Expected the receiver to connect during initialization");

		failNextManifestRead.set(true);
		bosk.driver().flush();

		assertEquals(connectionsBefore, receiverConnections.get(),
			"A flush read failure must not disconnect and reload the receiver");
	}

	@Test
	void nonTransientFlushReadFailureDoesNotDisconnectTheReceiver() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failManifestRead = new AtomicBoolean();
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					if (start instanceof CursorStart.Now) {
						receiverConnections.incrementAndGet();
					}
					super.onCursorStarted(start);
				}
			})
			.withFindInterceptor((filter, options, cursor) -> {
				if (filter instanceof BsonDocument document
					&& MainDriver.MANIFEST_ID.equals(document.get("_id"))
					&& failManifestRead.get()) {
					throw new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
				}
				return cursor;
			}));
		Bosk<TestEntity> bosk;
		try {
			bosk = new Bosk<>(
				boskName(),
				TestEntity.class,
				AbstractMongoDriverTest::initialState,
				BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		} finally {
			MainDriver.resetProbes();
		}
		flushUntilSuccess(bosk, 20_000);
		int connectionsBefore = receiverConnections.get();
		assertTrue(connectionsBefore >= 1, "Expected the receiver to connect during initialization");

		failManifestRead.set(true);
		assertThrows(FlushFailureException.class, bosk.driver()::flush);
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A non-transient flush read failure must not disconnect and reload the receiver");

		failManifestRead.set(false);
		bosk.driver().flush();
	}

}
