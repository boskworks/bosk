package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.TaggedUnion;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.DONE;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.NOTHING_CHANGED;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.needsTransaction;
import static works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome.ABORT;
import static works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome.COMMIT;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Checks the execution half of {@link UpdateOperation}: an atomic operation
 * reports whether it matched a document and may return one transactional
 * fallback, which runs in a transaction on the same session. An update that
 * matches nothing makes the driver ask the format driver whether the format
 * changed.
 * <p>
 * The format driver here is a {@link DisconnectedDriver}, which throws whenever
 * it is asked anything. That makes it a convenient tripwire: a test that
 * expects no exception also demonstrates that the driver did not consult the
 * format driver.
 */
class UpdateDriverTest {
	private static SingleNodeMongoService mongoService;
	private MongoClient client;
	private MongoCollection<BsonDocument> raw;
	private UpdateDriver driver;

	@BeforeAll
	static void setupMongoConnection() {
		mongoService = new SingleNodeMongoService();
	}

	@AfterAll
	static void closeMongoConnection() {
		mongoService.close();
	}

	@BeforeEach
	void setup(TestInfo testInfo) {
		MongoClientSettings settings = mongoService.clientSettings(testInfo);
		client = MongoClients.create(settings);
		raw = client
			.getDatabase(getClass().getSimpleName())
			.getCollection("collection", BsonDocument.class);
		raw.drop();
		SessionCollection collection = SessionCollection.of(raw, client);
		driver = new UpdateDriver(
			new DisconnectedDriver<TestEntity>(new Exception("test")),
			collection,
			1_000,
			reason -> { throw new AssertionError("Unexpected disconnect", reason); });
	}

	@AfterEach
	void assertNoOpenTransactions(TestInfo testInfo) throws InterruptedException {
		try {
			mongoService.assertNoOpenTransactions(MongoTestSupport.clientApplicationName(testInfo));
		} finally {
			client.close();
		}
	}

	@Test
	void atomicOperation_completesWithoutTransaction() {
		driver.execute((AtomicUpdateOperation) collection -> {
			collection.insertOne(new BsonDocument("_id", new BsonString("atomic")));
			return DONE;
		});
		assertTrue(documentExists("atomic"));
	}

	@Test
	void mongoInterrupt_doesNotDisconnect() {
		MongoInterruptedException interrupt = new MongoInterruptedException(
			"Interrupted",
			new InterruptedException());
		try {
			assertThrows(MongoInterruptedException.class, () -> driver.execute((AtomicUpdateOperation) collection -> {
				Thread.currentThread().interrupt();
				throw interrupt;
			}));
			assertFalse(Thread.currentThread().isInterrupted(), "The driver must clear the interrupt flag");
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void startSessionInterrupt_doesNotDisconnect() {
		MongoInterruptedException interrupt = new MongoInterruptedException(
			"Interrupted",
			new InterruptedException());
		UpdateDriver flakyDriver = driverWithStartSessionFailure(interrupt);
		try {
			assertThrows(MongoInterruptedException.class,
				() -> flakyDriver.execute((AtomicUpdateOperation) collection -> {
					throw new AssertionError("The operation must not run without a session");
				}));
			assertFalse(Thread.currentThread().isInterrupted(), "The driver must clear the interrupt flag");
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void startSessionTransientFailure_doesNotDisconnect() {
		UpdateDriver flakyDriver = driverWithStartSessionFailure(new MongoTimeoutException("Session unavailable"));
		assertThrows(MongoTimeoutException.class,
			() -> flakyDriver.execute((AtomicUpdateOperation) collection -> {
				throw new AssertionError("The operation must not run without a session");
			}));
	}

	@Test
	void atomicOperationChangingNothing_checksFormat() {
		assertThrows(DisconnectedException.class,
			() -> driver.execute((AtomicUpdateOperation) collection -> NOTHING_CHANGED));
	}

	@Test
	void fallbackOperation_runsInTransaction() {
		driver.execute((AtomicUpdateOperation) collection -> needsTransaction(sessionCollection -> {
			sessionCollection.insertOne(new BsonDocument("_id", new BsonString("fallback")));
			return COMMIT;
		}));
		assertTrue(documentExists("fallback"));
	}

	@Test
	void fallbackOperation_abortRollsBack() {
		assertThrows(DisconnectedException.class,
			() -> driver.execute((AtomicUpdateOperation) collection -> needsTransaction(sessionCollection -> {
				sessionCollection.insertOne(new BsonDocument("_id", new BsonString("aborted")));
				return ABORT;
			})));
		assertFalse(documentExists("aborted"));
	}

	@Test
	void atomicOperationStartingTransaction_isRejected() {
		assertThrows(IllegalStateException.class,
			() -> driver.execute((AtomicUpdateOperation) collection -> {
				collection.ensureTransactionStarted();
				return DONE;
			}));
	}

	@Test
	void nonDeletableTarget_isRejectedBeforeTheFormatDriver() throws InvalidTypeException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialRoot,
			BoskConfig.simple());
		Reference<TestEntity> root = bosk.rootReference();
		Reference<String> string = root.then(String.class, "string");
		Reference<Identifier> rootID = root.then(Identifier.class, "id");

		assertThrows(IllegalArgumentException.class, () -> driver.submitDeletion(root));
		assertThrows(IllegalArgumentException.class, () -> driver.submitDeletion(string));
		assertThrows(IllegalArgumentException.class,
			() -> driver.submitConditionalDeletion(string, rootID, Identifier.from("wrong")));
	}

	@Test
	void taggedUnionRuleViolations_areRejectedBeforeTheFormatDriver() throws InvalidTypeException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialRoot,
			BoskConfig.simple());
		Reference<TaggedUnion<TestEntity.Variant>> variant = bosk.rootReference().thenTaggedUnion(
			TestEntity.Variant.class, TestEntity.Fields.variant);
		Reference<TestEntity.KeyedCase> alphaCase = variant.then(TestEntity.KeyedCase.class, "alpha");
		Reference<Identifier> rootID = bosk.rootReference().then(Identifier.class, "id");
		TestEntity.KeyedCase betaValue = new TestEntity.KeyedCase("beta", "value", Optional.empty());

		assertThrows(IllegalArgumentException.class, () -> driver.submitReplacement(alphaCase, betaValue));
		assertThrows(IllegalArgumentException.class,
			() -> driver.submitConditionalReplacement(alphaCase, betaValue, rootID, Identifier.from("wrong")));
		assertThrows(IllegalArgumentException.class, () -> driver.submitDeletion(alphaCase));
		assertThrows(IllegalArgumentException.class,
			() -> driver.submitConditionalDeletion(alphaCase, rootID, Identifier.from("wrong")));
	}

	@Test
	void deletableTarget_reachesTheFormatDriver() throws InvalidTypeException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialRoot,
			BoskConfig.simple());
		Reference<TestEntity> catalogEntry = bosk.rootReference().then(
			TestEntity.class, "catalog", AbstractMongoDriverTest.entity123.toString());

		assertThrows(DisconnectedException.class, () -> driver.submitDeletion(catalogEntry));
	}

	private UpdateDriver driverWithStartSessionFailure(RuntimeException failure) {
		MongoClient failingClient = (MongoClient) Proxy.newProxyInstance(
			MongoClient.class.getClassLoader(),
			new Class<?>[] { MongoClient.class },
			(proxy, method, args) -> {
				if ("startSession".equals(method.getName())) {
					if (failure instanceof MongoInterruptedException) {
						Thread.currentThread().interrupt();
					}
					throw failure;
				}
				try {
					return method.invoke(client, args);
				} catch (InvocationTargetException e) {
					throw e.getCause();
				}
			});
		return new UpdateDriver(
			new DisconnectedDriver<TestEntity>(new Exception("test")),
			SessionCollection.of(raw, failingClient),
			1_000,
			reason -> { throw new AssertionError("Unexpected disconnect", reason); });
	}

	private boolean documentExists(String id) {
		try (var cursor = raw.find(new BsonDocument("_id", new BsonString(id))).cursor()) {
			return cursor.hasNext();
		}
	}
}
