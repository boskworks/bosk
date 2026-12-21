package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.RetryableUpdateException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.libtesting.BlockingGate;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;
import works.bosk.testing.drivers.state.TestValues;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slf4j.event.Level.WARN;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * An update can fail transiently before its write is dispatched, for example
 * while waiting for a session. That says nothing about the receiver's change
 * stream, so the driver retries the update against the same driver and leaves
 * the receiver alone. Once a write was dispatched, its outcome may be unknown:
 * the driver reports the failure instead of replaying it, and leaves the
 * receiver alone as long as the failure is transient.
 */
@InjectFields
@ReplayLogsOnFailure
class UpdateTransientFailureTest extends AbstractMongoDriverTest {
	private final AtomicInteger receiverConnections = new AtomicInteger();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.standardDriverSettings();
	}

	@BeforeEach
	void suppressExpectedWarnings() {
		// A non-transient failure disconnects the receiver, which is the point
		// of that test.
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@AfterEach
	void resetProbes() {
		MainDriver.resetProbes();
	}

	@Test
	void transientFailure_isRetriedWithoutDisconnecting() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failNextWrite = new AtomicBoolean();
		Bosk<TestEntity> bosk = newBosk(filter -> {
			if (failNextWrite.compareAndSet(true, false)) {
				throw new MongoTimeoutException("Simulated transient write failure");
			}
		});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<TestEntity> entry = refs.catalog().then(entity123);
		TestEntity newValue = TestEntity.empty(entity123, refs.childCatalog(entity123)).withString("retried");
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		failNextWrite.set(true);
		bosk.driver().submitReplacement(entry, newValue);
		bosk.driver().flush();

		try (var _ = bosk.readSession()) {
			assertEquals("retried", entry.value().string());
		}
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A transient update failure must not disconnect and reload the receiver");
	}

	@Test
	void repeatedTransientFailure_isRetryableWithoutDisconnecting() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failWrites = new AtomicBoolean(false);
		Bosk<TestEntity> bosk = newBosk(filter -> {
			if (failWrites.get()) {
				throw new MongoTimeoutException("Simulated transient write failure");
			}
		});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<TestEntity> entry = refs.catalog().then(entity123);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		failWrites.set(true);
		RetryableUpdateException e = assertThrows(RetryableUpdateException.class,
			() -> bosk.driver().submitReplacement(entry,
				TestEntity.empty(entity123, refs.childCatalog(entity123)).withString("first")));
		assertEquals(Duration.ofMillis(driverSettings.timescaleMS()), e.retryAfter());
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A transient update failure must not disconnect and reload the receiver");

		failWrites.set(false);
		bosk.driver().submitReplacement(entry,
			TestEntity.empty(entity123, refs.childCatalog(entity123)).withString("after"));
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertEquals("after", entry.value().string());
		}
	}

	@Test
	void transientFailureAfterWrite_isNotRetriedWithoutDisconnecting() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failAfterWrite = new AtomicBoolean();
		AtomicInteger writes = new AtomicInteger();
		Bosk<TestEntity> bosk = newBosk(
			filter -> writes.incrementAndGet(),
			FindInterceptor.identity(),
			filter -> {
				if (failAfterWrite.compareAndSet(true, false)) {
					throw new MongoTimeoutException("Simulated lost response");
				}
			});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<String> targetString = bosk.rootReference().then(String.class, TestEntity.Fields.string);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();
		writes.set(0);

		failAfterWrite.set(true);
		RetryableUpdateException e = assertThrows(RetryableUpdateException.class,
			() -> bosk.driver().submitReplacement(targetString, "appliedThenReported"));
		assertInstanceOf(MongoTimeoutException.class, e.getCause());
		bosk.driver().flush();

		assertEquals(1, writes.get(), "The update must not be retried after the write may have applied");
		try (var _ = bosk.readSession()) {
			assertEquals("appliedThenReported", targetString.value());
		}
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A transient update failure must not disconnect and reload the receiver");
	}

	@Test
	void nonTransientFailureAfterWrite_isNotRetried() throws InvalidTypeException, IOException, InterruptedException {
		// This test waits for the receiver to reconnect after the failure.
		useShortTimescale();
		AtomicBoolean failAfterWrite = new AtomicBoolean();
		AtomicInteger writes = new AtomicInteger();
		Bosk<TestEntity> bosk = newBosk(
			filter -> writes.incrementAndGet(),
			FindInterceptor.identity(),
			filter -> {
				if (failAfterWrite.compareAndSet(true, false)) {
					throw new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
				}
			});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<String> targetString = bosk.rootReference().then(String.class, TestEntity.Fields.string);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();
		writes.set(0);

		failAfterWrite.set(true);
		assertThrows(MongoCommandException.class,
			() -> bosk.driver().submitReplacement(targetString, "appliedThenReported"));
		flushUntilSuccess(bosk, FLUSH_BUDGET_MS);

		assertEquals(1, writes.get(), "The update must not be retried after the write may have applied");
		try (var _ = bosk.readSession()) {
			assertEquals("appliedThenReported", targetString.value());
		}
		assertTrue(receiverConnections.get() > connectionsBefore,
			"A non-transient failure after a write must disconnect and reload the receiver");
	}

	@Test
	void disconnectDuringEventProcessing_reconnectsImmediately() throws InvalidTypeException, IOException, InterruptedException {
		BlockingGate eventGate = new BlockingGate("the receiver's event processing");
		AtomicBoolean holdNextEvent = new AtomicBoolean();
		AtomicBoolean failAfterWrite = new AtomicBoolean();
		AtomicBoolean reconnectArmed = new AtomicBoolean();
		CountDownLatch reconnected = new CountDownLatch(1);
		Bosk<TestEntity> bosk = newBosk(
			filter -> {},
			FindInterceptor.identity(),
			filter -> {
				if (failAfterWrite.compareAndSet(true, false)) {
					// Wait until the receiver is actually processing this write's event,
					// so the disconnect happens while it is inside event processing.
					eventGate.awaitSignal(Duration.ofSeconds(30));
					throw new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
				}
			},
			() -> {
				if (holdNextEvent.compareAndSet(true, false)) {
					eventGate.signal();
					eventGate.awaitRelease(Duration.ofSeconds(30));
				}
			},
			() -> {
				if (reconnectArmed.get()) {
					reconnected.countDown();
				}
			});
		Reference<String> targetString = bosk.rootReference().then(String.class, TestEntity.Fields.string);
		bosk.driver().flush();

		reconnectArmed.set(true);
		holdNextEvent.set(true);
		failAfterWrite.set(true);
		try {
			assertThrows(MongoCommandException.class,
				() -> bosk.driver().submitReplacement(targetString, "appliedThenReported"));
		} finally {
			eventGate.release();
		}
		assertTrue(reconnected.await(10, SECONDS),
			"The receiver must reconnect immediately after noticing the driver is disconnected");

		flushUntilSuccess(bosk, FLUSH_BUDGET_MS);
		try (var _ = bosk.readSession()) {
			assertEquals("appliedThenReported", targetString.value());
		}
	}

	@Test
	void conditionalCreationAfterAmbiguousFailure_isNotReplayed() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failAfterWrite = new AtomicBoolean();
		AtomicReference<Bosk<TestEntity>> boskRef = new AtomicReference<>();
		AtomicReference<Refs> refsRef = new AtomicReference<>();
		AtomicReference<Throwable> deletionFailure = new AtomicReference<>();
		Bosk<TestEntity> bosk = newBosk(
			filter -> {},
			FindInterceptor.identity(),
			filter -> {
				if (failAfterWrite.compareAndSet(true, false)) {
					// Re-establish the conditional creation's precondition before
					// the first attempt's failure is reported.
					Thread deleter = Thread.ofPlatform().daemon(true).name("test-deleter").start(() -> {
						try {
							boskRef.get().driver().submitDeletion(refsRef.get().values());
						} catch (Throwable e) {
							deletionFailure.set(e);
						}
					});
					try {
						deleter.join(30_000);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new AssertionError("Interrupted while deleting", e);
					}
					assertFalse(deleter.isAlive(), "The competing deletion must finish before the failure is reported");
					assertNull(deletionFailure.get(), () -> "The competing deletion must succeed: " + deletionFailure.get());
					throw new MongoTimeoutException("Simulated lost response");
				}
			});
		boskRef.set(bosk);
		Refs refs = bosk.buildReferences(Refs.class);
		refsRef.set(refs);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		failAfterWrite.set(true);
		RetryableUpdateException e = assertThrows(RetryableUpdateException.class,
			() -> bosk.driver().submitConditionalCreation(refs.values(), TestValues.blank()));
		assertInstanceOf(MongoTimeoutException.class, e.getCause());
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertFalse(refs.values().exists(),
				"The conditional creation must not be replayed after the deletion");
		}
		assertEquals(connectionsBefore, receiverConnections.get(),
			"An ambiguous update failure must not disconnect and reload the receiver");
	}

	@Test
	void conditionalUpdates_areRetriedWithoutDisconnecting() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failNextWrite = new AtomicBoolean();
		Bosk<TestEntity> bosk = newBosk(filter -> {
			if (failNextWrite.compareAndSet(true, false)) {
				throw new MongoTimeoutException("Simulated transient write failure");
			}
		});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<Identifier> precondition = bosk.rootReference().then(Identifier.class, TestEntity.Fields.id);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		Identifier newId = Identifier.from("newEntry");
		Reference<TestEntity> newEntry = refs.catalog().then(newId);
		failNextWrite.set(true);
		bosk.driver().submitConditionalCreation(newEntry,
			TestEntity.empty(newId, refs.childCatalog(newId)).withString("created"));
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertEquals("created", newEntry.value().string());
		}

		Reference<String> targetString = refs.catalog().then(entity123).then(String.class, "string");
		failNextWrite.set(true);
		bosk.driver().submitConditionalReplacement(targetString, "replaced", precondition, rootID);
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertEquals("replaced", targetString.value());
		}

		Reference<TestEntity> victim = refs.catalog().then(entity124);
		failNextWrite.set(true);
		bosk.driver().submitConditionalDeletion(victim, precondition, rootID);
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertFalse(victim.exists(), "Conditional deletion must be retried");
		}
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A transient update failure must not disconnect and reload the receiver");
	}

	@Test
	void nonTransientFailureOnRetry_doesNotDisconnect() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failNextWrite = new AtomicBoolean();
		AtomicBoolean failManifestRead = new AtomicBoolean();
		Bosk<TestEntity> bosk = newBosk(
			filter -> {
				if (failNextWrite.compareAndSet(true, false)) {
					failManifestRead.set(true);
					throw new MongoTimeoutException("Simulated transient write failure");
				}
			},
			(filter, options, cursor) -> {
				if (failManifestRead.compareAndSet(true, false)) {
					throw new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
				}
				return cursor;
			});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<Identifier> precondition = bosk.rootReference().then(Identifier.class, TestEntity.Fields.id);
		Reference<String> targetString = bosk.rootReference().then(String.class, TestEntity.Fields.string);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		failNextWrite.set(true);
		assertThrows(MongoCommandException.class,
			() -> bosk.driver().submitConditionalReplacement(targetString, "ignored",
				precondition, Identifier.from("wrong")));
		flushUntilSuccess(bosk, FLUSH_BUDGET_MS);
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A non-transient failure before any write must not disconnect and reload the receiver");
	}

	@Test
	void nonTransientFailureBeforeWrite_doesNotDisconnect() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean failNextWrite = new AtomicBoolean();
		Bosk<TestEntity> bosk = newBosk(filter -> {
			if (failNextWrite.compareAndSet(true, false)) {
				throw new MongoCommandException(commandResponse(13, "not authorized"), new ServerAddress());
			}
		});
		Refs refs = bosk.buildReferences(Refs.class);
		Reference<TestEntity> entry = refs.catalog().then(entity123);
		bosk.driver().flush();
		int connectionsBefore = receiverConnections.get();

		failNextWrite.set(true);
		TestEntity newValue = TestEntity.empty(entity123, refs.childCatalog(entity123)).withString("afterRequestError");
		assertThrows(MongoCommandException.class, () -> bosk.driver().submitReplacement(entry, newValue));
		assertEquals(connectionsBefore, receiverConnections.get(),
			"A non-transient failure before any write must not disconnect and reload the receiver");

		bosk.driver().submitReplacement(entry, newValue);
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertEquals("afterRequestError", entry.value().string());
		}
	}

	private Bosk<TestEntity> newBosk(WriteInterceptor writeInterceptor) {
		return newBosk(writeInterceptor, FindInterceptor.identity(), WriteListener.identity());
	}

	private Bosk<TestEntity> newBosk(WriteInterceptor writeInterceptor, FindInterceptor findInterceptor) {
		return newBosk(writeInterceptor, findInterceptor, WriteListener.identity());
	}

	private Bosk<TestEntity> newBosk(WriteInterceptor writeInterceptor, FindInterceptor findInterceptor, WriteListener writeListener) {
		return newBosk(writeInterceptor, findInterceptor, writeListener, () -> {}, () -> {});
	}

	private Bosk<TestEntity> newBosk(
		WriteInterceptor writeInterceptor,
		FindInterceptor findInterceptor,
		WriteListener writeListener,
		Runnable beforeEventProcessing,
		Runnable onCursorStarted
	) {
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					if (start instanceof CursorStart.Now) {
						receiverConnections.incrementAndGet();
					}
					super.onCursorStarted(start);
					onCursorStarted.run();
				}

				@Override
				public void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
					beforeEventProcessing.run();
					super.onEvent(event);
				}
			})
			.withFindInterceptor(findInterceptor)
			.withWriteInterceptor(writeInterceptor)
			.withWriteListener(writeListener));
		try {
			return new Bosk<>(
				boskName(),
				TestEntity.class,
				AbstractMongoDriverTest::initialState,
				BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		} finally {
			MainDriver.resetProbes();
		}
	}

	private static final long FLUSH_BUDGET_MS = 20_000;
}
