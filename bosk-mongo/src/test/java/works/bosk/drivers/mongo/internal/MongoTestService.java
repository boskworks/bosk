package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import org.junit.jupiter.api.TestInfo;

/**
 * The MongoDB deployment a test class runs against: the shared single-node
 * replica set, or the multi-node one.
 * <p>
 * {@link MongoDriverFixture} builds its drivers from this, so a test class that
 * needs several replica-set members supplies its own deployment by overriding
 * {@link MongoDriverFixture#service()}.
 */
interface MongoTestService {
	MongoClientSettings clientSettings(TestInfo testInfo);

	/**
	 * The client the test uses to set up and inspect the collections directly,
	 * as opposed to the clients the driver creates.
	 */
	MongoClient client();

	/**
	 * Fails if a client with the given application name left a transaction open.
	 *
	 * @see SingleNodeMongoService#assertNoOpenTransactions(String)
	 */
	void assertNoOpenTransactions(String applicationName) throws InterruptedException;
}
