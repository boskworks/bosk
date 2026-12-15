package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.CountOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.drivers.mongo.internal.SessionCollection.Session;
import works.bosk.drivers.mongo.internal.SessionCollection.SessionType;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionCollectionTest {
	private static SingleNodeMongoService mongoService;
	private static final String DB_NAME = "SessionCollectionTest";
	private static final String COLLECTION_NAME = "testCollection";
	private MongoClient client;
	private MongoCollection<BsonDocument> raw;
	private SessionCollection collection;

	@BeforeAll
	static void setupMongo() {
		mongoService = new SingleNodeMongoService();
	}

	@BeforeEach
	void setupCollection() {
		client = mongoService.client();
		raw = client
			.getDatabase(DB_NAME)
			.getCollection(COLLECTION_NAME, BsonDocument.class);
		raw.drop();
		collection = SessionCollection.of(raw, client);
	}

	@Test
	void findLatest_worksWithoutSession() throws FailedMongoClientSessionException {
		makeData("test");
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("test")))
			.cursor()
		) {
			assertTrue(cursor.hasNext());
			assertEquals("test", cursor.next().getString("_id").getValue());
		}
	}

	@Test
	void findLatest_returnsData() throws FailedMongoClientSessionException {
		makeData("doc1");
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("doc1")))
			.cursor()
		) {
			assertTrue(cursor.hasNext());
		}
	}

	@Test
	void fromPrimary_doesNotInheritClientReadPreference(TestInfo testInfo) throws FailedMongoClientSessionException {
		MongoClientSettings settings = MongoClientSettings
			.builder(mongoService.clientSettings(testInfo))
			// A user may prefer secondary reads, but a caller that asks for the
			// deployment's latest value must not inherit that: LOCAL on a secondary
			// is not the latest value in the deployment.
			.readPreference(ReadPreference.secondaryPreferred())
			.build();
		try (MongoClient secondaryClient = MongoClients.create(settings)) {
			assertEquals(ReadPreference.primary(), sessionCollection(secondaryClient).fromPrimary().getReadPreference(),
				"Latest-value reads must go to the primary");
		}
	}

	@Test
	void findLatest_doesNotInheritClientReadPreference(TestInfo testInfo) throws FailedMongoClientSessionException {
		List<String> readPreferenceModes = new CopyOnWriteArrayList<>();
		CommandListener recorder = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				if ("find".equals(event.getCommandName())) {
					// The command document is backed by a buffer that is only valid
					// during this callback, so extract what we need right away.
					BsonDocument readPreference = event.getCommand().getDocument("$readPreference", null);
					readPreferenceModes.add(readPreference == null
						? "primary"
						: readPreference.getString("mode").getValue());
				}
			}
		};
		MongoClientSettings settings = MongoClientSettings
			.builder(mongoService.clientSettings(testInfo))
			.readPreference(ReadPreference.secondaryPreferred())
			.addCommandListener(recorder)
			.build();
		try (MongoClient secondaryClient = MongoClients.create(settings)) {
			sessionCollection(secondaryClient)
				.findLatest(new BsonDocument("_id", new BsonString("absent")))
				.first();
		}

		assertEquals(1, readPreferenceModes.size(), "Expected one find command, got " + readPreferenceModes);
		// The test client connects directly to one replica-set member, where the
		// driver renders a primary read as "primaryPreferred", so we can't assert
		// "primary" here; what we can see is that the client's preference didn't
		// leak through.
		assertNotEquals(ReadPreference.secondaryPreferred().getName(), readPreferenceModes.getFirst(),
			"findLatest must not inherit the client's read preference");
	}

	private static SessionCollection sessionCollection(MongoClient client) {
		return SessionCollection.of(
			client.getDatabase(DB_NAME).getCollection(COLLECTION_NAME, BsonDocument.class),
			client);
	}

	@Test
	void newSession_createsSession() throws FailedMongoClientSessionException {
		try (Session session = collection.newSession()) {
			assertNotNull(session.clientSession);
			assertEquals(SessionType.WRITEABLE, session.type);
		}
	}

	@Test
	void newReadOnlySession_createsSession() throws FailedMongoClientSessionException {
		try (Session session = collection.newReadOnlySession()) {
			assertNotNull(session.clientSession);
			assertEquals(SessionType.READ_ONLY, session.type);
		}
	}

	@Test
	void readOnlySession_rejectsTransactions() throws FailedMongoClientSessionException {
		try (Session _ = collection.newReadOnlySession()) {
			assertThrows(IllegalStateException.class, collection::ensureTransactionStarted);
		}
	}

	/**
	 * When the state is loaded, the collection may not exist yet: that's how a
	 * brand new database looks. A snapshot read of a nonexistent collection
	 * establishes no snapshot and reports no time, which is why
	 * {@link SessionCollection#establishSnapshot()} doesn't read the collection.
	 */
	@Test
	void establishSnapshot_worksWhenCollectionDoesNotExist() throws FailedMongoClientSessionException {
		try (Session _ = collection.newReadOnlySession()) {
			assertNotNull(collection.establishSnapshot(),
				"A snapshot read must report its snapshot time even when the collection does not exist");
		}
	}

	@Test
	void establishSnapshot_doesNotChangeWithinSession() throws FailedMongoClientSessionException {
		makeData("doc1");
		try (Session _ = collection.newReadOnlySession()) {
			BsonTimestamp first = collection.establishSnapshot();
			BsonTimestamp second = collection.establishSnapshot();
			assertNotNull(first, "A snapshot read must report its snapshot time");
			assertEquals(first, second, "The snapshot time must not change within a session");
		}
	}

	@Test
	void readOnlySession_seesOnlyWritesBeforeItsSnapshot() throws FailedMongoClientSessionException {
		makeData("before");
		MongoCollection<BsonDocument> raw2 = client
			.getDatabase(DB_NAME)
			.getCollection(COLLECTION_NAME, BsonDocument.class);
		SessionCollection otherCollection = SessionCollection.of(raw2, client);

		try (Session _ = collection.newReadOnlySession()) {
			collection.establishSnapshot();
			insertFresh(otherCollection, new BsonDocument("_id", new BsonString("after")));
			try (DocCursor cursor = collection.find(new BsonDocument()).cursor()) {
				long count = 0;
				while (cursor.hasNext()) {
					cursor.next();
					count++;
				}
				assertEquals(1, count, "Reads must see the snapshot taken before the later write");
			}
		}
	}

	@Test
	void establishSnapshot_withoutReadOnlySession_throws() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			assertThrows(IllegalStateException.class, collection::establishSnapshot);
		}
		assertThrows(IllegalStateException.class, collection::establishSnapshot);
	}

	@Test
	void readOnlySession_rejectsWrites() throws FailedMongoClientSessionException {
		try (Session _ = collection.newReadOnlySession()) {
			BsonDocument filter = new BsonDocument("_id", new BsonString("doc1"));
			BsonDocument update = new BsonDocument("$set", new BsonDocument("x", new BsonInt32(1)));
			assertThrows(IllegalStateException.class,
				() -> collection.insertOne(new BsonDocument("_id", new BsonString("new"))));
			assertThrows(IllegalStateException.class, () -> collection.updateOne(filter, update));
			assertThrows(IllegalStateException.class, () -> collection.updateOne(filter, update, new UpdateOptions()));
			assertThrows(IllegalStateException.class, () -> collection.deleteOne(filter));
			assertThrows(IllegalStateException.class, () -> collection.deleteMany(filter));
			assertThrows(IllegalStateException.class,
				() -> collection.replaceOne(filter, new BsonDocument("_id", new BsonString("doc1")), new ReplaceOptions()));
		}
	}

	@Test
	void nestedSession_throws() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			assertThrows(IllegalStateException.class, () -> collection.newSession());
		}
	}

	@Test
	void nestedReadOnlySession_throws() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			assertThrows(IllegalStateException.class, () -> collection.newReadOnlySession());
		}
	}

	@Test
	void requireNoTransaction_allowsNoSession() {
		assertDoesNotThrow(collection::requireNoTransaction);
	}

	@Test
	void requireNoTransaction_allowsSessionWithoutTransaction() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			assertDoesNotThrow(collection::requireNoTransaction);
		}
	}

	@Test
	void requireNoTransaction_throwsInsideTransaction() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			assertThrows(IllegalStateException.class, collection::requireNoTransaction);
		}
	}

	@Test
	void sessionCreation_afterClose_allowed() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) { }
		assertDoesNotThrow(() -> {
			try (Session _ = collection.newSession()) { }
		});
	}

	@Test
	void close_whenAbortFails_stillClosesClientSession() throws FailedMongoClientSessionException {
		collection = SessionCollection.of(raw, client,
			FindInterceptor.identity(), WriteInterceptor.identity(), WriteListener.identity(), CommitInterceptor.identity(),
			() -> { throw new MongoException("simulated abort failure"); });

		Session session = collection.newSession();
		collection.ensureTransactionStarted();
		collection.insertOne(new BsonDocument("_id", new BsonString("doc1")));

		assertThrows(MongoException.class, session::close);

		// The client session must be closed even though the explicit abort failed,
		// which leaves the thread-local clear for a subsequent session.
		assertDoesNotThrow(() -> {
			try (Session _ = collection.newSession()) { }
		});
	}

	@Test
	void close_clearsInterruptWhileAborting_andRestoresIt() throws FailedMongoClientSessionException {
		AtomicBoolean interruptedDuringAbort = new AtomicBoolean();
		collection = SessionCollection.of(raw, client,
			FindInterceptor.identity(), WriteInterceptor.identity(), WriteListener.identity(), CommitInterceptor.identity(),
			() -> interruptedDuringAbort.set(Thread.currentThread().isInterrupted()));

		Session session = collection.newSession();
		collection.ensureTransactionStarted();
		collection.insertOne(new BsonDocument("_id", new BsonString("doc1")));

		Thread.currentThread().interrupt();
		try {
			session.close();
			assertFalse(interruptedDuringAbort.get(),
				"The interrupt must be cleared while the transaction is aborted");
			assertTrue(Thread.currentThread().isInterrupted(),
				"The interrupt must be restored after the session is closed");
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void find_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.find(new BsonDocument("_id", new BsonString("x"))));
	}

	@Test
	void countDocuments_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.countDocuments(new BsonDocument(), new CountOptions()));
	}

	@Test
	void insertOne_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.insertOne(new BsonDocument("_id", new BsonString("x"))));
	}

	@Test
	void deleteOne_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.deleteOne(new BsonDocument("_id", new BsonString("x"))));
	}

	@Test
	void deleteMany_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.deleteMany(new BsonDocument()));
	}

	@Test
	void replaceOne_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.replaceOne(
				new BsonDocument("_id", new BsonString("x")),
				new BsonDocument("_id", new BsonString("x")),
				new ReplaceOptions()));
	}

	@Test
	void updateOne_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.updateOne(
				new BsonDocument("_id", new BsonString("x")),
				new BsonDocument("$set", new BsonDocument("val", new BsonInt32(1)))));
	}

	@Test
	void updateOneWithOptions_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.updateOne(
				new BsonDocument("_id", new BsonString("x")),
				new BsonDocument("$set", new BsonDocument("val", new BsonInt32(1))),
				new UpdateOptions()));
	}

	@Test
	void ensureTransactionStarted_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.ensureTransactionStarted());
	}

	@Test
	void abortTransaction_withoutSession_throws() {
		assertThrows(IllegalStateException.class,
			() -> collection.abortTransaction());
	}

	@Test
	void insertAndFindLatest_withSession_works() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("sdoc")));
			collection.commitTransactionIfAny();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("sdoc"))).cursor()
		) {
			assertTrue(cursor.hasNext());
		}
	}

	@Test
	void deleteOne_withSession_works() throws FailedMongoClientSessionException {
		makeData("delme");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			DeleteResult result = collection.deleteOne(new BsonDocument("_id", new BsonString("delme")));
			assertEquals(1, result.getDeletedCount());
			collection.commitTransactionIfAny();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("delme"))).cursor()
		) {
			assertFalse(cursor.hasNext());
		}
	}

	@Test
	void deleteMany_withSession_works() throws FailedMongoClientSessionException {
		makeData("dm1");
		makeData("dm2");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			DeleteResult result = collection.deleteMany(new BsonDocument("_id", new BsonString("dm1")));
			assertEquals(1, result.getDeletedCount());
			collection.commitTransactionIfAny();
		}
	}

	@Test
	void replaceOne_withSession_works() throws FailedMongoClientSessionException {
		makeData("rpl");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			BsonDocument replacement = new BsonDocument("_id", new BsonString("rpl"))
				.append("val", new BsonInt32(42));
			UpdateResult result = collection.replaceOne(
				new BsonDocument("_id", new BsonString("rpl")),
				replacement,
				new ReplaceOptions().upsert(true));
			assertEquals(1, result.getMatchedCount());
			collection.commitTransactionIfAny();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("rpl"))).cursor()
		) {
			assertTrue(cursor.hasNext());
			assertEquals(42, cursor.next().getInt32("val").getValue());
		}
	}

	@Test
	void updateOne_withSession_works() throws FailedMongoClientSessionException {
		makeData("upd");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			UpdateResult result = collection.updateOne(
				new BsonDocument("_id", new BsonString("upd")),
				new BsonDocument("$set", new BsonDocument("val", new BsonInt32(99))));
			assertEquals(1, result.getMatchedCount());
			collection.commitTransactionIfAny();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("upd"))).cursor()
		) {
			assertTrue(cursor.hasNext());
			assertEquals(99, cursor.next().getInt32("val").getValue());
		}
	}

	@Test
	void updateOneWithOptions_withSession_works() throws FailedMongoClientSessionException {
		makeData("updo");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			UpdateResult result = collection.updateOne(
				new BsonDocument("_id", new BsonString("updo")),
				new BsonDocument("$set", new BsonDocument("val", new BsonInt32(88))),
				new UpdateOptions().upsert(false));
			assertEquals(1, result.getMatchedCount());
			collection.commitTransactionIfAny();
		}
	}

	@Test
	void countDocuments_withSession_works() throws FailedMongoClientSessionException {
		makeData("cd1");
		makeData("cd2");
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			long count = collection.countDocuments(new BsonDocument(), new CountOptions());
			assertEquals(2, count);
			collection.commitTransactionIfAny();
		}
	}

	@Test
	void commit_persistsData() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("commitDoc")));
			collection.commitTransactionIfAny();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("commitDoc"))).cursor()
		) {
			assertTrue(cursor.hasNext(), "Committed data must be visible");
		}
	}

	@Test
	void withTransaction_mergesSessionDefaultOptions() throws FailedMongoClientSessionException {
		try (Session session = collection.newSession()) {
			collection.withTransaction(
				TransactionOptions.builder().timeout(10_000L, MILLISECONDS).build(),
				() -> {
					TransactionOptions options = session.clientSession.getTransactionOptions();
					assertEquals(WriteConcern.MAJORITY, options.getWriteConcern());
					assertEquals(ReadConcern.MAJORITY, options.getReadConcern());
					assertEquals(ReadPreference.primary(), options.getReadPreference());
					return null;
				});
		}
	}

	@Test
	void commitTransactionIfAny_retriesCommit_whenCommitResultUnknown() throws FailedMongoClientSessionException {
		AtomicInteger commitAttempts = new AtomicInteger();
		SessionCollection coll = withCommitInterceptor(() -> {
			if (commitAttempts.getAndIncrement() == 0) {
				throw unknownCommitResult();
			}
		});
		try (Session _ = coll.newSession()) {
			coll.ensureTransactionStarted();
			assertDoesNotThrow(coll::commitTransactionIfAny);
		}
		assertEquals(2, commitAttempts.get(), "Commit must be retried after an unknown result");
	}

	@Test
	void commitTransactionIfAny_rethrows_whenCommitRetriesExhausted() throws FailedMongoClientSessionException {
		AtomicInteger commitAttempts = new AtomicInteger();
		SessionCollection coll = withCommitInterceptor(() -> {
			commitAttempts.getAndIncrement();
			throw unknownCommitResult();
		});
		try (Session _ = coll.newSession()) {
			coll.ensureTransactionStarted();
			MongoException e = assertThrows(MongoException.class, coll::commitTransactionIfAny);
			assertTrue(e.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL));
		}
		assertEquals(3, commitAttempts.get(), "All commit attempts must be exhausted before rethrowing");
	}

	@Test
	void abortOnClose_rollsBackData() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("rollbackDoc")));
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("rollbackDoc"))).cursor()
		) {
			assertFalse(cursor.hasNext(), "Uncommitted data must not be visible after abort");
		}
	}

	@Test
	void explicitAbort_rollsBackData() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("abortDoc")));
			collection.abortTransaction();
		}
		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("abortDoc"))).cursor()
		) {
			assertFalse(cursor.hasNext(), "Aborted data must not be visible");
		}
	}

	@Test
	void afterWrite_runsAfterTheWriteApplies() throws FailedMongoClientSessionException {
		AtomicBoolean observed = new AtomicBoolean();
		WriteListener afterWrite = filter ->
			observed.set(raw.find(new BsonDocument("_id", new BsonString("afterWriteDoc"))).first() != null);
		SessionCollection coll = SessionCollection.of(raw, client,
			FindInterceptor.identity(), WriteInterceptor.identity(), afterWrite,
			CommitInterceptor.identity(), SessionInterceptor.identity());
		try (Session _ = coll.newSession()) {
			coll.insertOne(new BsonDocument("_id", new BsonString("afterWriteDoc")));
		}
		assertTrue(observed.get(), "afterWrite must run after the write has been applied");
	}

	@Test
	void ensureTransactionStarted_twice_isIdempotent() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.ensureTransactionStarted();
			collection.commitTransactionIfAny();
		}
	}

	@Test
	void findLatestWithSession_seesTransactionData() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("txDoc")));
			try (DocCursor cursor = collection
				.find(new BsonDocument("_id", new BsonString("txDoc")))
				.cursor()
			) {
				assertTrue(cursor.hasNext(), "Transaction should see its own writes");
			}
			collection.abortTransaction();
		}
	}

	@Test
	void standaloneFindLatest_doesNotSeeUncommittedData() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("uncommittedDoc")));
			try (DocCursor cursor = collection
				.findLatest(new BsonDocument("_id", new BsonString("uncommittedDoc")))
				.cursor()
			) {
				assertFalse(cursor.hasNext(), "Standalone reads must not see uncommitted transaction data");
			}
			collection.abortTransaction();
		}
	}

	@Test
	void multipleInsertsAndFindsWithinSession() throws FailedMongoClientSessionException {
		try (Session _ = collection.newSession()) {
			collection.ensureTransactionStarted();
			collection.insertOne(new BsonDocument("_id", new BsonString("a")));
			collection.insertOne(new BsonDocument("_id", new BsonString("b")));
			collection.insertOne(new BsonDocument("_id", new BsonString("c")));
			long count = collection.countDocuments(new BsonDocument(), new CountOptions());
			assertEquals(3, count);
			collection.abortTransaction();
		}
	}

	@Test
	void findAfterSessionClose_throws() throws FailedMongoClientSessionException {
		{
			try (Session _ = collection.newSession()) { }
		}
		assertThrows(IllegalStateException.class,
			() -> collection.find(new BsonDocument("_id", new BsonString("x"))));
	}

	@Test
	void sessionNames_areDistinct() throws FailedMongoClientSessionException {
		String name1, name2;
		try (Session s = collection.newSession()) {
			name1 = s.name;
		}
		try (Session s = collection.newSession()) {
			name2 = s.name;
		}
		assertNotNull(name1);
		assertNotNull(name2);
		assertNotEquals(name1, name2, "Session names should be distinct");
	}

	@Test
	void readOnlySessionNames_prefixedWithR() throws FailedMongoClientSessionException {
		try (Session s = collection.newReadOnlySession()) {
			assertTrue(s.name.startsWith("r"));
		}
	}

	@Test
	void sessionNames_prefixedWithS() throws FailedMongoClientSessionException {
		try (Session s = collection.newSession()) {
			assertTrue(s.name.startsWith("s"));
		}
	}

	@Test
	void concurrentSessions_areIsolated() throws FailedMongoClientSessionException {
		MongoClient client = mongoService.client();
		MongoCollection<BsonDocument> raw = client
			.getDatabase(DB_NAME)
			.getCollection(COLLECTION_NAME, BsonDocument.class);
		SessionCollection collection2 = SessionCollection.of(raw, client);

		try (Session _ = collection.newSession();
			Session _ = collection2.newSession()
		) {
			collection.ensureTransactionStarted();
			collection2.ensureTransactionStarted();

			collection.insertOne(new BsonDocument("_id", new BsonString("s1Doc")));

			try (DocCursor cursor = collection
				.find(new BsonDocument("_id", new BsonString("s1Doc"))).cursor()
			) {
				assertTrue(cursor.hasNext(), "Session should see its own write");
			}

			try (DocCursor cursor = collection2
				.find(new BsonDocument("_id", new BsonString("s1Doc"))).cursor()
			) {
				assertFalse(cursor.hasNext(), "Session must not see other session's uncommitted write");
			}

			collection.commitTransactionIfAny();

			try (DocCursor cursor = collection2
				.find(new BsonDocument("_id", new BsonString("s1Doc"))).cursor()
			) {
				assertFalse(cursor.hasNext(), "Snapshot isolation: still should not see s1Doc after s1 committed");
			}

			collection2.commitTransactionIfAny();
		}

		try (DocCursor cursor = collection
			.findLatest(new BsonDocument("_id", new BsonString("s1Doc"))).cursor()
		) {
			assertTrue(cursor.hasNext(), "s1Doc should be visible after s1 commit");
		}
		try (DocCursor cursor = collection2
			.findLatest(new BsonDocument("_id", new BsonString("s1Doc"))).cursor()
		) {
			assertTrue(cursor.hasNext(), "s1Doc should be visible to collection2 after s1 commit");
		}
	}

	private static void insertFresh(SessionCollection coll, BsonDocument doc) throws FailedMongoClientSessionException {
		try (Session _ = coll.newSession()) {
			coll.ensureTransactionStarted();
			coll.insertOne(doc);
			coll.commitTransactionIfAny();
		}
	}

	private void makeData(String id) throws FailedMongoClientSessionException {
		insertFresh(collection, new BsonDocument("_id", new BsonString(id)));
	}

	/**
	 * A {@link SessionCollection} whose session commits consult the given
	 * {@link CommitInterceptor}, which can throw to simulate a commit failure.
	 */
	private SessionCollection withCommitInterceptor(CommitInterceptor interceptor) {
		MongoClient client = mongoService.client();
		MongoCollection<BsonDocument> raw = client
			.getDatabase(DB_NAME)
			.getCollection(COLLECTION_NAME, BsonDocument.class);
		return SessionCollection.of(raw, client, FindInterceptor.identity(), WriteInterceptor.identity(), WriteListener.identity(), interceptor, SessionInterceptor.identity());
	}

	private static MongoException unknownCommitResult() {
		MongoException e = new MongoException(117, "Simulated unknown commit result");
		e.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
		return e;
	}

}
