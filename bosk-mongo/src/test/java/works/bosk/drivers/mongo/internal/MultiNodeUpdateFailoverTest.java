package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadPreference;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.Reference;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slf4j.event.Level.WARN;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A step-down during an update must not fail the update. A real update write is
 * paused before it is sent, the primary steps down while it is in flight, and
 * the update must then retry against the newly elected primary without
 * disconnecting the receiver.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeUpdateFailoverTest extends AbstractMultiNodeMongoDriverTest {
	private final AtomicBoolean pauseNextUpdate = new AtomicBoolean();
	private final CountDownLatch updateCommandStarted = new CountDownLatch(1);
	private final CountDownLatch releaseUpdateCommand = new CountDownLatch(1);
	private final AtomicInteger receiverConnections = new AtomicInteger();
	private final CommandListener pauseUpdateCommand = new CommandListener() {
		@Override
		public void commandStarted(CommandStartedEvent event) {
			if ("update".equals(event.getCommandName()) && pauseNextUpdate.compareAndSet(true, false)) {
				updateCommandStarted.countDown();
				awaitQuietly(releaseUpdateCommand);
			}
		}
	};

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings();
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		return createDriverFactory(logController, testInfo, settings -> settings
			// Let the step-down error reach MainDriver's retry path instead of
			// letting the client library retry the write itself.
			.retryWrites(false)
			// Keep the receiver off the stepped-down primary so this test isolates
			// the update retry from the change-stream's own step-down behavior.
			.readPreference(ReadPreference.secondaryPreferred())
			.addCommandListener(pauseUpdateCommand));
	}

	@BeforeEach
	void suppressExpectedWarnings() {
		// The step-down can disconnect the receiver while the update retries.
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@Test
	void updateInProgressSurvivesPrimaryStepDown() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean armed = new AtomicBoolean();
		AtomicInteger writeAttempts = new AtomicInteger();
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onConnectionSucceeded() throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					receiverConnections.incrementAndGet();
					super.onConnectionSucceeded();
				}
			})
			.withWriteInterceptor(filter -> {
				if (armed.get()) {
					writeAttempts.incrementAndGet();
				}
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
		AbstractMongoDriverTest.Refs refs = bosk.buildReferences(AbstractMongoDriverTest.Refs.class);
		Reference<TestEntity> entry = refs.catalog().then(AbstractMongoDriverTest.entity123);
		TestEntity newValue = TestEntity.empty(AbstractMongoDriverTest.entity123, refs.childCatalog(AbstractMongoDriverTest.entity123))
			.withString("afterStepDown");

		flushUntilSuccess(bosk, INITIAL_FLUSH_BUDGET_MS);
		int connectionsBefore = receiverConnections.get();

		armed.set(true);
		pauseNextUpdate.set(true);
		AtomicReference<Throwable> updateFailure = new AtomicReference<>();
		Thread updater = Thread.ofPlatform().daemon(true).name("test-update").start(() -> {
			try {
				bosk.driver().submitReplacement(entry, newValue);
			} catch (Throwable e) {
				updateFailure.set(e);
			}
		});
		assertTrue(updateCommandStarted.await(EVENT_TIMEOUT_SECONDS, SECONDS),
			"The update must reach the database driver");
		multiNodeService.stepDown(STEP_DOWN_SECONDS);
		releaseUpdateCommand.countDown();
		updater.join(SECONDS.toMillis(EVENT_TIMEOUT_SECONDS));
		assertFalse(updater.isAlive(), "The update must finish after the step-down");
		assertNull(updateFailure.get(), () -> "The step-down must not fail the update: " + updateFailure.get());
		assertEquals(2, writeAttempts.get(),
			"The update must be retried after the step-down failure");

		flushUntilSuccess(bosk, INITIAL_FLUSH_BUDGET_MS);
		try (var _ = bosk.readSession()) {
			assertEquals("afterStepDown", entry.value().string(),
				"The update must be visible when the flush returns");
		}
		assertEquals(connectionsBefore, receiverConnections.get(),
			"The update retry must not disconnect and reload the receiver");
	}

	// EVENT_TIMEOUT_SECONDS is a guard against a hang. STEP_DOWN_SECONDS is
	// long enough for the election the fixture forces to settle.
	private static final int EVENT_TIMEOUT_SECONDS = 30;
	private static final int STEP_DOWN_SECONDS = 5;
	private static final long INITIAL_FLUSH_BUDGET_MS = 20_000;
}
