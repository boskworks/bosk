package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadPreference;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.Reference;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.RetryableFlushException;
import works.bosk.exceptions.RetryableUpdateException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.libtesting.BlockingGate;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slf4j.event.Level.WARN;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Checks the flush contract while a primary steps down. A writer submits a
 * sequence of absolute values and flusher threads assert that, whenever a
 * flush returns, the state reflects every value acknowledged before that flush
 * began. A step-down may legitimately make a flush fail with
 * {@link RetryableFlushException}; a successful flush with a missing update, or
 * any other exception, is a bug.
 * <p>
 * Update commands are paused before they are sent, and the primary steps down
 * each time while an update is in flight and the flushers are running. This
 * gives the test deterministic repeated overlaps without relying on a timed
 * stress loop.
 * <p>
 * The updates are absolute, so a retried write is harmless, and the final
 * flush checks that everything acknowledged by the end is visible.
 * <p>
 * The receiver follows a secondary, which is a supported configuration: a
 * secondary can trail the primary, so the receiver may be behind when the
 * step-down happens. The flush must still report every acknowledged update
 * when it returns.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeFlushContractTest extends AbstractMultiNodeMongoDriverTest {
	private final AtomicReference<BlockingGate> pauseNextUpdate = new AtomicReference<>();
	private final CommandListener pauseUpdateCommand = new CommandListener() {
		@Override
		public void commandStarted(CommandStartedEvent event) {
			if ("update".equals(event.getCommandName())) {
				BlockingGate gate = pauseNextUpdate.getAndSet(null);
				if (gate != null) {
					gate.signal();
					gate.awaitRelease(Duration.ofSeconds(EVENT_TIMEOUT_SECONDS));
				}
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
			.readPreference(ReadPreference.secondaryPreferred())
			.addCommandListener(pauseUpdateCommand));
	}

	@BeforeEach
	void suppressExpectedWarnings() {
		// The step-down disconnects the receiver, which is the point of the test.
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@Test
	void flushContractSurvivesStepDowns() throws InvalidTypeException, IOException, InterruptedException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			MultiNodeFlushContractTest::initialState,
			BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		Reference<String> field = bosk.rootReference().then(String.class, TestEntity.Fields.string);
		flushUntilSuccess(bosk, INITIAL_FLUSH_BUDGET_MS);

		AtomicLong acknowledged = new AtomicLong();
		AtomicBoolean stopFlushers = new AtomicBoolean();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		CountDownLatch writerDone = new CountDownLatch(1);

		ExecutorService flushers = Executors.newFixedThreadPool(FLUSHER_COUNT,
			Thread.ofPlatform().daemon(true).name("flusher-", 0).factory());
		for (int i = 0; i < FLUSHER_COUNT; i++) {
			flushers.submit(() -> {
				while (!stopFlushers.get()) {
					long before = acknowledged.get();
					try {
						bosk.driver().flush();
						assertVisibleAtLeast(bosk, field, before);
					} catch (RetryableFlushException e) {
						LOGGER.debug("The election outlasted the flush's budget; the final flush covers visibility", e);
					} catch (InterruptedException e) {
						return;
					} catch (Throwable e) {
						if (!stopFlushers.get()) {
							failure.compareAndSet(null, e);
							stopFlushers.set(true);
						}
					}
				}
			});
		}

		BlockingGate gate = new BlockingGate("the update before step-down 1");
		pauseNextUpdate.set(gate);
		Thread writer = Thread.ofPlatform().daemon(true).name("test-writer").start(() -> {
			try {
				for (long next = 1; next <= UPDATE_COUNT; next++) {
					submitUntilAcknowledged(bosk, field, next, acknowledged);
				}
			} catch (Throwable e) {
				failure.compareAndSet(null, e);
			} finally {
				stopFlushers.set(true);
				writerDone.countDown();
			}
		});

		for (int stepDown = 1; stepDown <= STEP_DOWN_COUNT; stepDown++) {
			gate.awaitSignal(Duration.ofSeconds(EVENT_TIMEOUT_SECONDS));
			try {
				multiNodeService.stepDown(STEP_DOWN_SECONDS);
			} finally {
				if (stepDown < STEP_DOWN_COUNT) {
					BlockingGate nextGate = new BlockingGate("the update before step-down " + (stepDown + 1));
					pauseNextUpdate.set(nextGate);
					gate.release();
					gate = nextGate;
				} else {
					gate.release();
				}
			}
		}
		assertTrue(writerDone.await(EVENT_TIMEOUT_SECONDS, SECONDS),
			"The writer must finish after the step-downs");
		writer.join(SECONDS.toMillis(EVENT_TIMEOUT_SECONDS));
		assertFalse(writer.isAlive(), "The writer must finish after the step-downs");

		flushers.shutdownNow();
		assertTrue(flushers.awaitTermination(GRACE_MS, MILLISECONDS),
			"The flusher threads must stop when asked");

		assertNull(failure.get(), () -> "The concurrent run failed: " + failure.get());
		assertTrue(acknowledged.get() > 0, "The writer must have submitted updates");
		flushUntilSuccess(bosk, FINAL_FLUSH_BUDGET_MS);
		assertVisibleAtLeast(bosk, field, acknowledged.get());
	}

	private static void submitUntilAcknowledged(
		Bosk<TestEntity> bosk,
		Reference<String> field,
		long value,
		AtomicLong acknowledged
	) {
		boolean submitted = false;
		while (!submitted) {
			try {
				bosk.driver().submitReplacement(field, String.valueOf(value));
				acknowledged.set(value);
				submitted = true;
			} catch (RetryableUpdateException | DisconnectedException e) {
				// An election can fail a submit; the value is absolute, so
				// submitting it again is safe.
				LOGGER.debug("Retrying update {} after a retryable failure", value, e);
			}
		}
	}

	private static TestEntity initialState(Bosk<TestEntity> bosk) throws InvalidTypeException {
		return AbstractMongoDriverTest.initialRoot(bosk).withString("0");
	}

	/**
	 * Reads the field and asserts that it names a later value than the last one
	 * acknowledged before {@code minimum}, if any.
	 */
	private static void assertVisibleAtLeast(Bosk<TestEntity> bosk, Reference<String> field, long minimum) {
		try (var _ = bosk.readSession()) {
			assertTrue(Long.parseLong(field.value()) >= minimum,
				"The state must reflect every update acknowledged before the flush, but showed "
					+ field.value() + " and expected at least " + minimum);
		}
	}

	// Guards against a hang.
	private static final int EVENT_TIMEOUT_SECONDS = 30;
	private static final int STEP_DOWN_SECONDS = 5;
	private static final int STEP_DOWN_COUNT = 2;
	private static final int FLUSHER_COUNT = 2;
	private static final long GRACE_MS = 10_000;
	private static final long UPDATE_COUNT = 20;
	private static final long INITIAL_FLUSH_BUDGET_MS = 20_000;
	private static final long FINAL_FLUSH_BUDGET_MS = 20_000;
	private static final Logger LOGGER = LoggerFactory.getLogger(MultiNodeFlushContractTest.class);
}
