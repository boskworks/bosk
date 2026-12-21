package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.client.ChangeStreamIterable;
import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.Test;
import works.bosk.Identifier;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slf4j.event.Level.WARN;
import static works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat.SEQUOIA;
import static works.bosk.drivers.mongo.internal.TestParameters.EventTiming.NORMAL;
import static works.bosk.drivers.mongo.internal.TestParameters.SHORT_TIMESCALE;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Tests the cursor start transitions performed by a single {@link ChangeReceiver}.
 * <p>
 * The MongoDB client's change-stream iterable is mutable, so the receiver must
 * create a fresh iterable for every cursor; otherwise options from an earlier
 * cursor leak into later ones.
 */
@InjectFields
@ReplayLogsOnFailure
public class ChangeReceiverResumeTest extends AbstractMongoDriverTest {
	private static final AtomicInteger RECEIVER_ID_COUNTER = new AtomicInteger();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(SEQUOIA),
			Stream.of(NORMAL)
		).map(b -> b.applyDriverSettings(s -> s
			.timescaleMS(SHORT_TIMESCALE)
		));
	}

	@Test
	void cursorCanStartAtTimeThenResumeAfterToken() throws InterruptedException {
		MongoCollection<BsonDocument> collection = collection();
		ObservedInsert seed = insertAndObserve(collection, "seed");

		AtomicReference<CursorStart> start = new AtomicReference<>(new CursorStart.AtTime(seed.time()));
		CountDownLatch atTimeStarted = new CountDownLatch(1);
		CountDownLatch afterTokenStarted = new CountDownLatch(1);
		CountDownLatch firstEvent = new CountDownLatch(1);
		CountDownLatch secondEvent = new CountDownLatch(1);
		List<Throwable> disconnects = new CopyOnWriteArrayList<>();
		ChangeListener listener = new ChangeListener() {
			@Override
			public CursorStart cursorStart() {
				return start.get();
			}

			@Override
			public void onCursorStarted(CursorStart actual) {
				if (actual instanceof CursorStart.AtTime) {
					atTimeStarted.countDown();
				} else if (actual instanceof CursorStart.AfterToken) {
					afterTokenStarted.countDown();
				}
			}

			@Override
			public void onEvent(ChangeStreamDocument<BsonDocument> event) {
				start.set(new CursorStart.AfterToken(event.getResumeToken()));
				String id = event.getDocumentKey().getString("_id").getValue();
				if ("first".equals(id)) {
					firstEvent.countDown();
				} else if ("second".equals(id)) {
					secondEvent.countDown();
				}
			}

			@Override
			public void onConnectionFailed(Exception cause) {
				disconnects.add(cause);
			}

			@Override
			public void onDisconnect(Throwable e) {
				disconnects.add(e);
			}
		};
		ChangeReceiver receiver = newReceiver(listener, collection);
		try {
			assertTrue(atTimeStarted.await(10, SECONDS), "Cursor must open from AtTime");
			collection.insertOne(new BsonDocument("_id", new BsonString("first")));
			assertTrue(firstEvent.await(10, SECONDS), "Event from AtTime cursor must arrive");

			receiver.interrupt();
			assertTrue(afterTokenStarted.await(10, SECONDS), "Cursor must reopen from AfterToken");

			collection.insertOne(new BsonDocument("_id", new BsonString("second")));
			assertTrue(secondEvent.await(10, SECONDS), "Resumed cursor must deliver later events");
			assertEquals(List.of(), disconnects, "Resuming from AfterToken after AtTime must not disconnect");
		} finally {
			receiver.close();
		}
	}

	@Test
	void setupMongoExceptionTakesConnectionFailurePath() throws InterruptedException {
		suppressLogging(WARN, ChangeReceiver.class);
		MongoCollection<BsonDocument> collection = collection();
		MongoTimeoutException setupFailure = new MongoTimeoutException("Simulated setup failure");
		CountDownLatch disconnected = new CountDownLatch(1);
		AtomicReference<Throwable> disconnectCause = new AtomicReference<>();
		ChangeListener listener = new ChangeListener() {
			@Override
			public CursorStart cursorStart() {
				return new CursorStart.Now();
			}

			@Override
			public void onCursorStarted(CursorStart start) {
				throw setupFailure;
			}

			@Override
			public void onEvent(ChangeStreamDocument<BsonDocument> event) {
			}

			@Override
			public void onConnectionFailed(Exception cause) {
			}

			@Override
			public void onDisconnect(Throwable e) {
				disconnectCause.set(e);
				disconnected.countDown();
			}
		};
		ChangeReceiver receiver = newReceiver(listener, collection);
		try {
			assertTrue(disconnected.await(10, SECONDS), "Connection setup failure must disconnect the receiver");
			assertEquals(setupFailure, disconnectCause.get(), "Setup failure must propagate unchanged");
		} finally {
			receiver.close();
		}
	}

	@Test
	void cursorCanStartFromNowAfterResuming() throws InterruptedException {
		MongoCollection<BsonDocument> collection = collection();
		ObservedInsert seed = insertAndObserve(collection, "seed");
		collection.insertOne(new BsonDocument("_id", new BsonString("old")));

		AtomicReference<CursorStart> start = new AtomicReference<>(new CursorStart.AfterToken(seed.token()));
		CountDownLatch oldEvent = new CountDownLatch(1);
		CountDownLatch nowStarted = new CountDownLatch(1);
		CountDownLatch newEvent = new CountDownLatch(1);
		AtomicInteger oldEvents = new AtomicInteger();
		List<Throwable> disconnects = new CopyOnWriteArrayList<>();
		ChangeListener listener = new ChangeListener() {
			@Override
			public CursorStart cursorStart() {
				return start.get();
			}

			@Override
			public void onCursorStarted(CursorStart actual) {
				if (actual instanceof CursorStart.Now) {
					nowStarted.countDown();
				}
			}

			@Override
			public void onEvent(ChangeStreamDocument<BsonDocument> event) {
				String id = event.getDocumentKey().getString("_id").getValue();
				if ("old".equals(id)) {
					oldEvents.incrementAndGet();
					start.set(new CursorStart.Now());
					oldEvent.countDown();
				} else if ("new".equals(id)) {
					newEvent.countDown();
				}
			}

			@Override
			public void onConnectionFailed(Exception cause) {
				disconnects.add(cause);
			}

			@Override
			public void onDisconnect(Throwable e) {
				disconnects.add(e);
			}
		};
		ChangeReceiver receiver = newReceiver(listener, collection);
		try {
			assertTrue(oldEvent.await(10, SECONDS), "Initial AfterToken cursor must deliver the saved event");
			receiver.interrupt();
			assertTrue(nowStarted.await(10, SECONDS), "Cursor must reopen from Now");

			collection.insertOne(new BsonDocument("_id", new BsonString("new")));
			assertTrue(newEvent.await(10, SECONDS), "Fresh cursor must deliver new events");
			assertEquals(1, oldEvents.get(), "Fresh Now cursor must not replay events from an old resume token");
			assertEquals(List.of(), disconnects, "Starting from Now after resuming must not disconnect");
		} finally {
			receiver.close();
		}
	}

	@Test
	void nonTransientRequestErrorKeepsSavedPosition() throws InterruptedException {
		suppressLogging(WARN, ChangeReceiver.class);
		assertOpenFailureHandling(
			new MongoCommandException(MongoDriverFixture.commandResponse(13, "not authorized"), new ServerAddress()),
			false,
			"A failure that leaves the saved position usable must not disconnect");
	}

	@Test
	void changeStreamHistoryLostReplacesFormatConnection() throws InterruptedException {
		suppressLogging(WARN, ChangeReceiver.class);
		assertOpenFailureHandling(
			new MongoCommandException(MongoDriverFixture.commandResponse(MongoFailures.CHANGE_STREAM_HISTORY_LOST, "ChangeStreamHistoryLost"), new ServerAddress()),
			true,
			"A lost resume point must disconnect and reload");
	}

	@Test
	void cursorReadRequestErrorKeepsSavedPosition() throws InterruptedException {
		suppressLogging(WARN, ChangeReceiver.class);
		assertReadFailureHandling(
			new MongoCommandException(MongoDriverFixture.commandResponse(13, "not authorized"), new ServerAddress()),
			false,
			"A cursor read failure that leaves the saved position usable must not disconnect");
	}

	@Test
	void cursorReadHistoryLostReplacesFormatConnection() throws InterruptedException {
		suppressLogging(WARN, ChangeReceiver.class);
		assertReadFailureHandling(
			new MongoCommandException(MongoDriverFixture.commandResponse(MongoFailures.CHANGE_STREAM_HISTORY_LOST, "ChangeStreamHistoryLost"), new ServerAddress()),
			true,
			"A lost resume point while reading must disconnect and reload");
	}

	private void assertOpenFailureHandling(MongoException failure, boolean expectDisconnect, String message) throws InterruptedException {
		MongoCollection<BsonDocument> realCollection = collection();
		@SuppressWarnings("unchecked")
		MongoCollection<BsonDocument> failingCollection = (MongoCollection<BsonDocument>) Proxy.newProxyInstance(
			MongoCollection.class.getClassLoader(),
			new Class<?>[] { MongoCollection.class },
			(proxy, method, args) -> {
				if ("watch".equals(method.getName())) {
					throw failure;
				}
				return method.invoke(realCollection, args);
			});
		CountDownLatch outcome = new CountDownLatch(1);
		AtomicInteger disconnects = new AtomicInteger();
		AtomicInteger connectionFailures = new AtomicInteger();
		ChangeListener listener = new ChangeListener() {
			@Override
			public CursorStart cursorStart() {
				return new CursorStart.AfterToken(new BsonDocument("_id", new BsonString("saved")));
			}

			@Override
			public void onCursorStarted(CursorStart start) {
			}

			@Override
			public void onEvent(ChangeStreamDocument<BsonDocument> event) {
			}

			@Override
			public void onConnectionFailed(Exception cause) {
				connectionFailures.incrementAndGet();
				outcome.countDown();
			}

			@Override
			public void onDisconnect(Throwable e) {
				disconnects.incrementAndGet();
				outcome.countDown();
			}
		};
		ChangeReceiver receiver = newReceiver(listener, failingCollection);
		try {
			assertTrue(outcome.await(10, SECONDS), "The open failure must be handled");
			if (expectDisconnect) {
				assertEquals(1, disconnects.get(), message);
				assertEquals(0, connectionFailures.get(), message);
			} else {
				assertEquals(0, disconnects.get(), message);
				assertTrue(connectionFailures.get() >= 1, message);
			}
		} finally {
			receiver.close();
		}
	}

	private void assertReadFailureHandling(MongoException failure, boolean expectDisconnect, String message) throws InterruptedException {
		CountDownLatch disconnected = new CountDownLatch(1);
		CountDownLatch secondCursorOpened = new CountDownLatch(1);
		AtomicInteger disconnects = new AtomicInteger();
		ChangeListener listener = new ChangeListener() {
			@Override
			public CursorStart cursorStart() {
				return new CursorStart.Now();
			}

			@Override
			public void onCursorStarted(CursorStart start) {
			}

			@Override
			public void onEvent(ChangeStreamDocument<BsonDocument> event) {
			}

			@Override
			public void onConnectionFailed(Exception cause) {
			}

			@Override
			public void onDisconnect(Throwable e) {
				disconnects.incrementAndGet();
				disconnected.countDown();
			}
		};
		ChangeReceiver receiver = newReceiver(listener, collectionWithFailingNext(failure, secondCursorOpened));
		try {
			if (expectDisconnect) {
				assertTrue(disconnected.await(10, SECONDS), "The non-resumable read failure must disconnect the receiver");
				assertEquals(1, disconnects.get(), message);
			} else {
				assertTrue(secondCursorOpened.await(10, SECONDS),
					"The receiver must open another cursor after a resumable read failure");
				assertEquals(0, disconnects.get(), message);
			}
		} finally {
			receiver.close();
		}
	}

	@SuppressWarnings("unchecked")
	private MongoCollection<BsonDocument> collectionWithFailingNext(
		MongoException failure,
		CountDownLatch secondCursorOpened
	) {
		MongoCollection<BsonDocument> realCollection = collection();
		AtomicInteger cursorsOpened = new AtomicInteger();
		return (MongoCollection<BsonDocument>) Proxy.newProxyInstance(
			MongoCollection.class.getClassLoader(),
			new Class<?>[] { MongoCollection.class },
			(proxy, method, args) -> {
				if ("watch".equals(method.getName())) {
					ChangeStreamIterable<BsonDocument> realIterable = (ChangeStreamIterable<BsonDocument>) invokeMethod(realCollection, method, args);
					return Proxy.newProxyInstance(
						ChangeStreamIterable.class.getClassLoader(),
						new Class<?>[] { ChangeStreamIterable.class },
						(iterableProxy, iterableMethod, iterableArgs) -> {
							if ("maxAwaitTime".equals(iterableMethod.getName())) {
								invokeMethod(realIterable, iterableMethod, iterableArgs);
								return iterableProxy;
							} else if ("cursor".equals(iterableMethod.getName())) {
								MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> realCursor =
									(MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>>) invokeMethod(realIterable, iterableMethod, iterableArgs);
								if (cursorsOpened.incrementAndGet() == 2) {
									secondCursorOpened.countDown();
								}
								return Proxy.newProxyInstance(
									MongoChangeStreamCursor.class.getClassLoader(),
									new Class<?>[] { MongoChangeStreamCursor.class },
									(cursorProxy, cursorMethod, cursorArgs) -> {
										if ("next".equals(cursorMethod.getName())) {
											throw failure;
										}
										return invokeMethod(realCursor, cursorMethod, cursorArgs);
									});
							} else {
								return invokeMethod(realIterable, iterableMethod, iterableArgs);
							}
						});
				}
				return invokeMethod(realCollection, method, args);
			});
	}

	private static Object invokeMethod(Object target, Method method, Object[] args) throws Throwable {
		try {
			return method.invoke(target, args);
		} catch (InvocationTargetException e) {
			throw e.getCause();
		}
	}

	private ChangeReceiver newReceiver(ChangeListener listener, MongoCollection<BsonDocument> collection) {
		Identifier boskID = Identifier.from("receiver-" + RECEIVER_ID_COUNTER.incrementAndGet());
		BoskLogFilter.registerController(boskID, logController);
		return new ChangeReceiver(boskName(), boskID, listener, driverSettings, 100, collection);
	}

	private MongoCollection<BsonDocument> collection() {
		return mongoService.client()
			.getDatabase(driverSettings.database())
			.getCollection(driverSettings.collection(), BsonDocument.class);
	}

	private static ObservedInsert insertAndObserve(MongoCollection<BsonDocument> collection, String id) {
		try (var cursor = ChangeReceiver.watch(collection, 100).cursor()) {
			collection.insertOne(new BsonDocument("_id", new BsonString(id)));
			ChangeStreamDocument<BsonDocument> event = cursor.next();
			assertNotNull(event, "Insert must produce a change stream event");
			return new ObservedInsert(event.getClusterTime(), event.getResumeToken());
		}
	}

	private record ObservedInsert(BsonTimestamp time, BsonDocument token) {}
}
