package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.Tag;
import com.mongodb.TagSet;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.Listing;
import works.bosk.ListingReference;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.MultiNodeMongoService.MEMBER_TAG;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A receiver is allowed to follow a secondary. That costs flush latency,
 * because the receiver sees a write only once its member has applied it, but it
 * must not cost correctness: the flush waits for the receiver and then reports
 * the write as visible.
 * <p>
 * The receiver holds its event on a latch, so the flush is observably waiting
 * for it rather than racing it. (A delayed replica is not an option here: it
 * must be hidden, and a hidden member is omitted from {@code hello}, so no
 * replica-set client can select one.)
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeSecondaryReceiverTest extends AbstractMultiNodeMongoDriverTest {
	private final AtomicReference<ServerAddress> receiverAddress = new AtomicReference<>();
	private int secondaryMember;
	private final AtomicBoolean holdEvents = new AtomicBoolean();
	private final CountDownLatch eventHeld = new CountDownLatch(1);
	private final CountDownLatch releaseEvent = new CountDownLatch(1);

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings();
	}

	@Test
	void flushWaitsForAReceiverFollowingASecondary() throws InvalidTypeException, IOException, InterruptedException {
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

		assertEquals(multiNodeService.memberAddress(secondaryMember), receiverAddress.get(),
			"The receiver must follow the secondary");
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
		assertTrue(flusher.isAlive(), "The flush must still be waiting for the held event");

		releaseEvent.countDown();
		flusher.join(SECONDS.toMillis(EVENT_TIMEOUT_SECONDS));
		assertNull(flushFailure.get(), () -> "The flush must succeed once the event is released: " + flushFailure.get());

		try (var _ = bosk.readSession()) {
			assertEquals(expected, listing.value(),
				"The update must be visible when the flush returns");
		}
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		secondaryMember = multiNodeService.secondaryMember();
		CommandListener recorder = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				// The receiver's stream has only the $changeStream stage; a
				// flush's probe adds a $match after it.
				BsonDocument command = event.getCommand();
				BsonArray pipeline = command.getArray("pipeline", new BsonArray());
				if (pipeline.size() == 1 && pipeline.get(0).asDocument().containsKey("$changeStream")) {
					receiverAddress.compareAndSet(null, event.getConnectionDescription().getServerAddress());
				}
			}
		};
		return createDriverFactory(logController, testInfo, settings -> settings
			.readPreference(ReadPreference.secondary(List.of(
				new TagSet(List.of(new Tag(MEMBER_TAG, String.valueOf(secondaryMember)))))))
			.addCommandListener(recorder));
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	// Generous guards against a hang, except FLUSH_CHECK_MS, which is expected
	// to elapse: the flush must still be waiting when it does.
	private static final int EVENT_TIMEOUT_SECONDS = 10;
	private static final long FLUSH_CHECK_MS = 500;
	private static final long INITIAL_FLUSH_BUDGET_MS = 20_000;
}
