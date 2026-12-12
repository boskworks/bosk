package works.bosk.drivers.mongo.internal;

import java.io.IOException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.exceptions.RetryableFlushException;

/**
 * A {@link MongoDriverFixture} whose drivers connect to the multi-node replica
 * set from {@link MultiNodeMongoService}, instead of the single-node one that
 * {@link AbstractMongoDriverTest} uses.
 * <p>
 * The lifecycle is the same; see {@link MongoDriverFixture} for what the setup
 * and teardown do.
 */
abstract class AbstractMultiNodeMongoDriverTest extends MongoDriverFixture {
	protected static MultiNodeMongoService multiNodeService;

	@BeforeAll
	static void startMultiNodeMongo() {
		multiNodeService = MultiNodeMongoService.shared();
	}

	@BeforeEach
	void setUp(TestInfo testInfo) {
		// A previous test may have stepped down the primary. Start from a settled
		// set so this test's arrangement isn't racing an election.
		multiNodeService.awaitPrimary();
		setupDriverFactory(testInfo);
		clearTearDown(testInfo);
	}

	@AfterEach
	void runTearDown(TestInfo testInfo) throws InterruptedException {
		tearDown(testInfo);
		multiNodeService.assertNoOpenTransactions(SingleNodeMongoService.clientApplicationName(testInfo));
	}

	@Override
	protected MongoTestService service() {
		return multiNodeService;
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
				if (System.nanoTime() - deadlineNanos >= 0) {
					throw new AssertionError("Flush did not succeed within " + budgetMs + "ms", e);
				}
				Thread.sleep(Math.min(Math.max(1, e.retryAfter().toMillis()), budgetMs));
			} catch (IOException e) {
				throw new AssertionError("Flush failed", e);
			}
		}
	}
}
