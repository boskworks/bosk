package works.bosk.drivers.mongo.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;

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
}
