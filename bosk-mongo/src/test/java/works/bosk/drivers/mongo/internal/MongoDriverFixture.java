package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import works.bosk.Bosk;
import works.bosk.DriverFactory;
import works.bosk.DriverStack;
import works.bosk.Entity;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.RetryableFlushException;
import works.bosk.junit.Injected;
import works.bosk.logback.BoskLogFilter;
import works.bosk.testing.drivers.state.TestEntity;

/**
 * One Bosk's connection to the test MongoDB: the settings that determine how it
 * talks to the database, the factory that creates its driver, and the actions
 * that close what the test created.
 * <p>
 * Most tests use one of these through {@link AbstractMongoDriverTest}, which
 * adds the JUnit lifecycle. A test that needs several Bosks at once, such as
 * {@code SchemaEvolutionTest}, holds one fixture per Bosk directly.
 */
abstract class MongoDriverFixture {
	protected static SingleNodeMongoService mongoService;

	protected @Injected ParameterSet parameters;
	protected BoskLogFilter.LogController logController;
	protected DriverFactory<TestEntity> driverFactory;
	protected Deque<Runnable> tearDownActions;
	protected MongoDriverSettings driverSettings;

	/**
	 * Builds this fixture's settings and driver factory, and empties its
	 * collection so that the test starts from a clean slate.
	 */
	void setupDriverFactory(TestInfo testInfo) {
		this.driverSettings = parameters.driverSettingsBuilder().build();
		logController = new BoskLogFilter.LogController();
		driverFactory = createDriverFactory(logController, testInfo);

		// Start with a clean slate
		service().client()
			.getDatabase(driverSettings.database())
			.getCollection(driverSettings.collection())
			.drop();
	}

	/**
	 * The deployment this fixture's drivers connect to.
	 * <p>
	 * Subclasses that need a different deployment, such as the multi-node
	 * replica set, override this instead of the static field that
	 * {@link AbstractMongoDriverTest} keeps for its own lifecycle.
	 */
	protected MongoTestService service() {
		return mongoService;
	}

	/**
	 * Starts a fresh list of teardown actions and logs the start of the test.
	 */
	void clearTearDown(TestInfo testInfo) {
		logTest("/=== Start", testInfo);
		tearDownActions = new ArrayDeque<>();
//		tearDownActions.addLast(() ->  {
//			try {
//				LOGGER.debug("Sleeping after teardown");
//				Thread.sleep(10_000);
//			} catch (InterruptedException e) {
//				LOGGER.debug("Interrupted", e);
//				Thread.interrupted();
//			} finally {
//				LOGGER.debug("Done sleeping");
//			}
//		});
	}

	/**
	 * Runs the actions this fixture registered for teardown, closing the clients
	 * it created, and logs the end of the test.
	 */
	void tearDown(TestInfo testInfo) {
		tearDownActions.forEach(Runnable::run);
		logTest("\\=== Done", testInfo);
	}

	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		return createDriverFactory(logController, testInfo, UnaryOperator.identity());
	}

	/**
	 * Like {@link #createDriverFactory(BoskLogFilter.LogController, TestInfo)},
	 * with a chance to adjust the deployment's client settings, such as a read
	 * preference or a command listener.
	 */
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo, UnaryOperator<MongoClientSettings.Builder> adjustClientSettings) {
		DriverFactory<E> mongoDriverFactory = (boskInfo, downstream) -> {
			MongoDriver driver = MongoDriver.<E>factory(
				adjustClientSettings.apply(MongoClientSettings.builder(service().clientSettings(testInfo))).build(),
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

	protected void suppressLogging(Level level, Class<?>... loggers) {
		logController.suppressLogging(level, loggers);
	}

	public static void logTest(String verb, TestInfo testInfo) {
		String method =
			testInfo.getTestClass().map(Class::getSimpleName).orElse(null)
				+ "."
				+ testInfo.getTestMethod().map(Method::getName).orElse(null);
		LOGGER.info("{} {} {}", verb, method, testInfo.getDisplayName());
	}

	/**
	 * Flushes, retrying while the driver reports the flush as retryable. Tests
	 * use this for flushes that are not the behaviour under test, so an election
	 * or a reload does not fail a test that is about something else.
	 */
	protected static void flushUntilSuccess(Bosk<?> bosk, long budgetMs) throws InterruptedException {
		long deadlineNanos = System.nanoTime() + budgetMs * 1_000_000L;
		while (true) {
			try {
				bosk.driver().flush();
				return;
			} catch (RetryableFlushException e) {
				long remainingNanos = deadlineNanos - System.nanoTime();
				if (remainingNanos <= 0) {
					throw new AssertionError("Flush did not succeed within " + budgetMs + "ms", e);
				}
				long retryAfterNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1, e.retryAfter().toMillis()));
				TimeUnit.NANOSECONDS.sleep(Math.min(retryAfterNanos, remainingNanos));
				if (System.nanoTime() - deadlineNanos >= 0) {
					throw new AssertionError("Flush did not succeed within " + budgetMs + "ms", e);
				}
			} catch (IOException e) {
				throw new AssertionError("Flush failed", e);
			}
		}
	}

	protected static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	protected static BsonDocument commandResponse(int code, String message) {
		return new BsonDocument("ok", new BsonInt32(0))
			.append("code", new BsonInt32(code))
			.append("errmsg", new BsonString(message));
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(MongoDriverFixture.class);
}
