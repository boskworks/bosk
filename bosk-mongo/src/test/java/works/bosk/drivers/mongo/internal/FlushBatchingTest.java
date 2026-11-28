package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.DriverStack;
import works.bosk.Entity;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Many concurrent flushes should share one read of the change stream rather
 * than each opening its own cursor.
 */
@InjectFields
class FlushBatchingTest extends AbstractMongoDriverTest {
	private final AtomicInteger probeAggregates = new AtomicInteger();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.standardDriverSettings();
	}

	@Test
	void concurrentFlushesShareOneProbeRead() throws InvalidTypeException, IOException, InterruptedException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());

		// Includes the cursor this initial flush opens, so a broken listener
		// cannot make the assertion below pass by counting nothing.
		bosk.driver().flush();

		int threadCount = 32;
		CountDownLatch start = new CountDownLatch(1);
		List<Throwable> failures = new ArrayList<>();
		List<Thread> threads = new ArrayList<>();
		for (int i = 0; i < threadCount; i++) {
			Thread thread = new Thread(() -> {
				try {
					start.await();
					bosk.driver().flush();
				} catch (Throwable e) {
					synchronized (failures) {
						failures.add(e);
					}
				}
			});
			thread.start();
			threads.add(thread);
		}
		start.countDown();
		for (Thread thread : threads) {
			thread.join(TimeUnit.SECONDS.toMillis(30));
			assertFalse(thread.isAlive(), "Expected every flush to finish");
		}

		assertTrue(failures.isEmpty(), "Expected all flushes to succeed, but: " + failures);
		assertTrue(probeAggregates.get() >= 1, "Expected at least one probe read");
		assertTrue(probeAggregates.get() < threadCount / 2,
			"Expected the burst to share its probe cursor, but saw " + probeAggregates.get()
				+ " change-stream aggregates for " + threadCount + " flushes");
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		CommandListener recorder = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				BsonDocument command = event.getCommand();
				BsonValue target = command.get(event.getCommandName());
				if (target != null
					&& target.isString()
					&& driverSettings.collection().equals(target.asString().getValue())
					&& event.getCommandName().equals("aggregate")
					&& command.getArray("pipeline", new BsonArray()).size() > 1) {
					probeAggregates.incrementAndGet();
				}
			}
		};
		MongoClientSettings clientSettings = MongoClientSettings
			.builder(mongoService.clientSettings(testInfo))
			.addCommandListener(recorder)
			.build();
		DriverFactory<E> mongoDriverFactory = (boskInfo, downstream) -> {
			MongoDriver driver = MongoDriver.<E>factory(
				clientSettings,
				driverSettings,
				new BsonSerializer()
			).build(boskInfo, downstream);
			tearDownActions.addFirst(driver::close);
			return driver;
		};
		return DriverStack.of(
			BoskLogFilter.withController(logController),
			mongoDriverFactory
		);
	}
}
