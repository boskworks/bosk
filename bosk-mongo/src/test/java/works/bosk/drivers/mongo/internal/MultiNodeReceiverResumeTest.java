package works.bosk.drivers.mongo.internal;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.slf4j.event.Level.WARN;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A step-down must not reload the receiver. The receiver resumes its
 * change stream rather than establishing a new format connection.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeReceiverResumeTest extends AbstractMultiNodeMongoDriverTest {
	private final AtomicInteger connectionSuccesses = new AtomicInteger();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings()
			.map(p -> p.applyDriverSettings(s -> s.timescaleMS(10_000)));
	}

	@BeforeEach
	void suppressWarnings() {
		suppressLogging(WARN, MainDriver.class, ChangeReceiver.class);
	}

	@Test
	void stepDownDoesNotReloadReceiver() throws InvalidTypeException, IOException, InterruptedException {
		MainDriver.setProbes(TestProbes.noop().withListenerFactory(listener -> new ForwardingChangeListener(listener) {
			@Override
			public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
				if (start instanceof CursorStart.Now) {
					connectionSuccesses.incrementAndGet();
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
		AbstractMongoDriverTest.Refs refs = bosk.buildReferences(AbstractMongoDriverTest.Refs.class);
		ListingReference<TestEntity> listing = refs.listing();
		Listing<TestEntity> expected = Listing.of(refs.catalog(), AbstractMongoDriverTest.entity123, AbstractMongoDriverTest.entity124);
		flushUntilSuccess(bosk, 20_000);
		assertEquals(1, connectionSuccesses.get(), "Initial connection");

		multiNodeService.stepDown(3);
		bosk.driver().submitReplacement(listing, expected);
		flushUntilSuccess(bosk, 20_000);
		try (var _ = bosk.readSession()) {
			assertEquals(expected, listing.value());
		}
		assertEquals(1, connectionSuccesses.get(),
			"A connectivity failure must not reload the receiver or re-establish a format");
	}
}
