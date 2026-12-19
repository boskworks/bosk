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
import works.bosk.drivers.mongo.MongoDriver;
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
 * A step-down during a refurbish transaction must let the MongoDB client retry
 * the transaction normally, and the receiver must establish one replacement
 * format connection when it processes the committed rewrite.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeRefurbishFailoverTest extends AbstractMultiNodeMongoDriverTest {
	private final AtomicBoolean pauseNextDelete = new AtomicBoolean();
	private final CountDownLatch deleteCommandStarted = new CountDownLatch(1);
	private final CountDownLatch releaseDeleteCommand = new CountDownLatch(1);
	private final AtomicInteger formatConnections = new AtomicInteger();
	private final AtomicInteger deleteCommands = new AtomicInteger();
	private final CommandListener pauseDeleteCommand = new CommandListener() {
		@Override
		public void commandStarted(CommandStartedEvent event) {
			if ("delete".equals(event.getCommandName())) {
				deleteCommands.incrementAndGet();
				if (pauseNextDelete.compareAndSet(true, false)) {
					deleteCommandStarted.countDown();
					awaitQuietly(releaseDeleteCommand);
				}
			}
		}
	};

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings()
			.map(p -> p.applyDriverSettings(s -> s.timescaleMS(10_000)));
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		return createDriverFactory(logController, testInfo, settings -> settings
			.readPreference(ReadPreference.secondaryPreferred())
			.addCommandListener(pauseDeleteCommand));
	}

	@BeforeEach
	void suppressExpectedWarnings() {
		// The step-down can disconnect the receiver while the transaction retries.
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@Test
	void refurbishInProgressSurvivesPrimaryStepDown() throws InvalidTypeException, IOException, InterruptedException {
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					if (start instanceof CursorStart.Now) {
						formatConnections.incrementAndGet();
					}
					super.onCursorStarted(start);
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
		flushUntilSuccess(bosk, INITIAL_FLUSH_BUDGET_MS);
		assertEquals(1, formatConnections.get(), "Initial format connection");

		pauseNextDelete.set(true);
		AtomicReference<Throwable> refurbishFailure = new AtomicReference<>();
		Thread refurbisher = Thread.ofPlatform().daemon(true).name("test-refurbish").start(() -> {
			try {
				bosk.getDriver(MongoDriver.class).refurbish();
			} catch (Throwable e) {
				refurbishFailure.set(e);
			}
		});
		assertTrue(deleteCommandStarted.await(EVENT_TIMEOUT_SECONDS, SECONDS),
			"The refurbish delete must reach the database driver");
		multiNodeService.stepDown(STEP_DOWN_SECONDS);
		releaseDeleteCommand.countDown();
		refurbisher.join(SECONDS.toMillis(EVENT_TIMEOUT_SECONDS));
		assertFalse(refurbisher.isAlive(), "The refurbish must finish after the step-down");
		assertNull(refurbishFailure.get(), () -> "The step-down must not fail the refurbish: " + refurbishFailure.get());
		assertEquals(2, deleteCommands.get(),
			"The MongoDB client must retry the transaction after the step-down failure");

		flushUntilSuccess(bosk, FINAL_FLUSH_BUDGET_MS);
		assertEquals(2, formatConnections.get(),
			"The committed refurbish must establish one replacement format connection");
	}

	private static final int EVENT_TIMEOUT_SECONDS = 30;
	private static final int STEP_DOWN_SECONDS = 5;
	private static final long INITIAL_FLUSH_BUDGET_MS = 20_000;
	private static final long FINAL_FLUSH_BUDGET_MS = 20_000;
}
