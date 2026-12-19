package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static works.bosk.drivers.mongo.internal.TestParameters.LONG_TIMESCALE;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A failed refurbish transaction must not disconnect the format connection or
 * retry the refurbish on its own. The caller receives the failure and can retry
 * the operation; a successful same-format refurbish then updates the root in
 * place without reconnecting.
 */
@InjectFields
@ReplayLogsOnFailure
class RefurbishFailureTest extends AbstractMongoDriverTest {
	private final AtomicInteger formatConnections = new AtomicInteger();
	private final AtomicInteger writeAttempts = new AtomicInteger();
	private final AtomicBoolean failWrite = new AtomicBoolean();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(
				MongoDriverSettings.DatabaseFormat.SEQUOIA,
				PandoFormat.oneBigDocument(),
				PandoFormat.withGraftPoints("/catalog")
			),
			Stream.of(TestParameters.EventTiming.NORMAL)
		).map(b -> b.applyDriverSettings(s -> s.timescaleMS(LONG_TIMESCALE)));
	}

	@AfterEach
	void resetProbes() {
		MainDriver.resetProbes();
	}

	@Test
	void failedTransaction_doesNotDisconnectOrRetry() throws InvalidTypeException, IOException, InterruptedException {
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(listener -> new ForwardingChangeListener(listener) {
				@Override
				public void onCursorStarted(CursorStart start) throws UnrecognizedFormatException, InterruptedException, IOException, InitialStateException, TimeoutException, FailedMongoClientSessionException, InvalidCollectionContentsException {
					if (start instanceof CursorStart.Now) {
						formatConnections.incrementAndGet();
					}
					super.onCursorStarted(start);
				}
			})
			.withWriteInterceptor(filter -> {
				if (failWrite.get()) {
					writeAttempts.incrementAndGet();
					throw new MongoException(123, "Simulated refurbish failure");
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
		flushUntilSuccess(bosk, 20_000);
		assertEquals(1, formatConnections.get(), "Initial format connection");

		failWrite.set(true);
		assertThrows(IOException.class, () -> bosk.getDriver(MongoDriver.class).refurbish());
		assertEquals(1, writeAttempts.get(), "The failed refurbish must be attempted once");
		assertEquals(1, formatConnections.get(), "A failed refurbish must not re-establish the format connection");

		failWrite.set(false);
		bosk.getDriver(MongoDriver.class).refurbish();
		flushUntilSuccess(bosk, 20_000);
		assertEquals(1, formatConnections.get(), "A same-format refurbish must not re-establish the format connection");
	}
}
