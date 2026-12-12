package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Listing;
import works.bosk.ListingReference;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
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
 * A step-down during a flush must not surface as an exception. The flush's
 * database failure is retried without disconnecting; the receiver reloads only
 * if it needs to. The receiver holds its event on a latch, so the flush is
 * observably waiting when the step-down happens.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeFailoverTest extends AbstractMultiNodeMongoDriverTest {

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings();
	}

	@BeforeEach
	void suppressExpectedWarnings() {
		// The step-down can disconnect the receiver while the flush retries.
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@Test
	void flushInProgressSurvivesPrimaryStepDown() throws InvalidTypeException, IOException, InterruptedException {
		AtomicBoolean holdEvents = new AtomicBoolean();
		CountDownLatch eventHeld = new CountDownLatch(1);
		CountDownLatch releaseEvent = new CountDownLatch(1);
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
					if (holdEvents.get()) {
						eventHeld.countDown();
						awaitQuietly(releaseEvent);
					}
					super.onEvent(event);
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
		ListingReference<TestEntity> listing = refs.listing();
		Listing<TestEntity> expected = Listing.of(refs.catalog(), AbstractMongoDriverTest.entity123, AbstractMongoDriverTest.entity124);

		flushUntilSuccess(bosk, INITIAL_FLUSH_BUDGET_MS);

		holdEvents.set(true);
		bosk.driver().submitReplacement(listing, expected);
		assertTrue(eventHeld.await(EVENT_TIMEOUT_SECONDS, SECONDS),
			"The receiver must receive the update");

		AtomicReference<Throwable> flushFailure = new AtomicReference<>();
		Thread flusher = Thread.ofPlatform().daemon(true).name("test-flush").start(() -> {
			try {
				bosk.driver().flush();
			} catch (Throwable e) {
				flushFailure.set(e);
			}
		});
		flusher.join(FLUSH_CHECK_MS);
		assertTrue(flusher.isAlive(), "The flush must still be waiting for the held update");

		multiNodeService.stepDown(STEP_DOWN_SECONDS);

		releaseEvent.countDown();
		flusher.join(SECONDS.toMillis(EVENT_TIMEOUT_SECONDS));
		assertFalse(flusher.isAlive(), "The flush must finish once the update is released");
		assertNull(flushFailure.get(), () -> "The step-down must not fail the flush: " + flushFailure.get());

		try (var _ = bosk.readSession()) {
			assertEquals(expected, listing.value(),
				"The update acknowledged before the step-down must be visible when the flush returns");
		}
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	// EVENT_TIMEOUT_SECONDS and INITIAL_FLUSH_BUDGET_MS are guards against a
	// hang. FLUSH_CHECK_MS is expected to elapse: the flush must still be
	// waiting when it does.
	private static final int EVENT_TIMEOUT_SECONDS = 10;
	private static final int STEP_DOWN_SECONDS = 5;
	private static final long FLUSH_CHECK_MS = 500;
	private static final long INITIAL_FLUSH_BUDGET_MS = 20_000;
}
