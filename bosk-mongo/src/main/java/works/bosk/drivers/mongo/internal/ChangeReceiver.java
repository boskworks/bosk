package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.ChangeStreamIterable;
import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.io.Closeable;
import java.io.IOException;
import java.util.NoSuchElementException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.bson.BsonDocument;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import works.bosk.Identifier;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.drivers.mongo.exceptions.InitialCursorCommandException;
import works.bosk.drivers.mongo.exceptions.InitialCursorTimeoutException;
import works.bosk.drivers.mongo.exceptions.InitialStateFailureException;
import works.bosk.logging.MdcKeys;

import static java.lang.Thread.currentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static works.bosk.drivers.mongo.MongoDriverSettings.InitialDatabaseUnavailableMode.FAIL_FAST;
import static works.bosk.logging.MappedDiagnosticContext.MDCScope;
import static works.bosk.logging.MappedDiagnosticContext.setupMDC;

/**
 * Houses a background thread that repeatedly initializes, processes, and closes a change stream cursor.
 * Ideally, the opening and closing happen just once, but they're done in a loop for fault tolerance,
 * so that the driver can reinitialize if certain unusual conditions arise.
 * <p>
 * This object's monitor is acquired while processing each event,
 * so other operations that must occur atomically with respect to event processing
 * can synchronize on this object.
 * Note that when the monitor is released, event processing will resume with an event
 * received before or during that other operation,
 * so the other operation must leave the driver in a state where such events are
 * correctly handled or ignored.
 * <p>
 * We're maintaining an in-memory replica of database state, and so
 * the loading of database state and the subsequent handling of events are inherently coupled.
 * To coordinate this, we call back into {@link ChangeListener#onCursorStarted(CursorStart)}
 * to indicate the appropriate time to load the initial state before any event processing begins.
 * The code ends up looking a bit complicated, with {@link MainDriver} creating a {@link ChangeReceiver}
 * that calls back into {@link MainDriver} via {@link ChangeListener};
 * but it eliminates all race conditions
 * (which dramatically simplifies the reasoning about parallelism and corner cases)
 * because the state loading and event processing happen on the same thread.
 */
class ChangeReceiver implements Closeable {
	private final String boskName;
	private final Identifier boskID;
	private final ChangeListener listener;
	private final MongoDriverSettings settings;
	private final Thread.Builder threadBuilder = Thread.ofPlatform().name("bosk-mongo-change-receiver");
	private final ScheduledExecutorService ex = Executors.newScheduledThreadPool(1, threadBuilder::unstarted);
	private final Exception creationPoint;
	private final MongoCollection<BsonDocument> collection;
	private final long changeStreamMaxAwaitTimeMS;
	private volatile @Nullable Thread thread = null;
	private volatile boolean isClosed = false;
	/**
	 * Held while {@link ChangeListener#onCursorStarted(CursorStart)} runs, so that
	 * {@link #close()} can wait for it to finish. See
	 * {@link #awaitConnectionSetup()} for why that matters.
	 */
	private final ReentrantLock connectionSetupLock = new ReentrantLock();

	ChangeReceiver(String boskName, Identifier boskID, ChangeListener listener, MongoDriverSettings settings, long changeStreamMaxAwaitTimeMS, MongoCollection<BsonDocument> collection) {
		this.boskName = boskName;
		this.boskID = boskID;
		this.listener = listener;
		this.settings = settings;
		this.creationPoint = new Exception("Additional context: ChangeReceiver creation stack trace:");
		this.collection = collection;
		this.changeStreamMaxAwaitTimeMS = changeStreamMaxAwaitTimeMS;
		if (settings.initialDatabaseUnavailableMode() == FAIL_FAST) {
			// User requested fail-fast behaviour; try to open the cursor right away
			// to ensure the database is set up for change streams.
			probeChangeStreamCursor();
		}
		LOGGER.debug("Scheduling ChangeReceiver connectionLoop task with {} ms interval", settings.timescaleMS());
		ex.scheduleWithFixedDelay(
			this::connectionLoop,
			0,
			settings.timescaleMS(),
			MILLISECONDS
		);
	}

	/**
	 * If the connectionLoop is running, interrupt it.
	 * (Otherwise it's going to reinitialize on its own anyway,
	 * so there's no need to do anything because the effect is the same.)
	 */
	public void interrupt() {
		Thread t = thread;
		if (t == null) {
			LOGGER.debug("ChangeReceiver thread is not running; no need to interrupt");
		} else if (t == currentThread()) {
			LOGGER.debug("ChangeReceiver thread is doing the disconnecting; no need to interrupt");
		} else {
			LOGGER.debug("Interrupting ChangeReceiver thread {}", t.getName());
			t.interrupt();
		}
	}

	private void probeChangeStreamCursor() {
		try (var _ = openCursor(new CursorStart.Now())) {
			LOGGER.debug("Successfully opened MongoDB cursor");
		} catch (MongoTimeoutException e) {
			throw new InitialCursorTimeoutException("Timed out attempting to open MongoDB cursor; check database connectivity", e);
		} catch (MongoCommandException e) {
			throw new InitialCursorCommandException("Failed to open change stream cursor; ensure MongoDB server configured as a replica set", e);
		} catch (MongoException e) {
			throw new InitialStateFailureException("Unexpected failure opening MongoDB cursor", e);
		}
	}

	@Override
	public void close() {
		isClosed = true;
		awaitConnectionSetup();
		ex.shutdownNow();
		// Note: don't awaitTermination. It seems like a good idea, but it makes the tests crawl, and it doesn't matter for correctness
	}

	/**
	 * Gives an in-flight {@link ChangeListener#onCursorStarted(CursorStart)} one
	 * {@link MongoDriverSettings#timescaleMS() timescale} to finish before the
	 * caller proceeds with its interrupt.
	 * <p>
	 * Interrupting a database command partway through leaves the MongoDB client
	 * library unable to abort the transaction that command belongs to: it only
	 * sends the abort if it believes a message has been sent, and a command that
	 * fails this way never updates that belief. The server then holds the
	 * transaction's locks until it reaps the transaction, up to a minute later.
	 * <p>
	 * In practice the setup finishes much sooner; the timeout only matters when
	 * something has gone wrong, and then it's a fair chance rather than a
	 * guarantee.
	 */
	private void awaitConnectionSetup() {
		try {
			if (connectionSetupLock.tryLock(settings.timescaleMS(), MILLISECONDS)) {
				connectionSetupLock.unlock();
			} else {
				LOGGER.debug("Timed out waiting for connection setup to finish");
			}
		} catch (InterruptedException e) {
			// We were asked to stop waiting; stop, and let close() proceed.
			currentThread().interrupt();
		}
	}

	/**
	 * Runs {@link ChangeListener#onCursorStarted(CursorStart)} unless the receiver has
	 * been closed. Holds {@link #connectionSetupLock} so {@link #close()} waits
	 * for connection setup to finish before interrupting it.
	 */
	private void onCursorStarted(CursorStart start) throws
		FailedMongoClientSessionException,
		InitialStateException,
		InterruptedException,
		InvalidCollectionContentsException,
		IOException,
		TimeoutException,
		UnrecognizedFormatException
	{
		connectionSetupLock.lock();
		try {
			if (!isClosed) {
				listener.onCursorStarted(start);
			}
		} finally {
			connectionSetupLock.unlock();
		}
	}

	/**
	 * This method has a loop to do immediate reconnections and skip the
	 * {@link MongoDriverSettings#timescaleMS()} delay,
	 * but besides that, exiting this method has the same effect as continuing
	 * around the loop.
	 */
	private void connectionLoop() {
		try (MDCScope _ = setupMDC(boskName, boskID)) {
			LOGGER.debug("Starting connectionLoop task");
			try {
				thread = currentThread();
				while (!isClosed) {
					// Design notes:
					//
					// For the following try-catch clause, a `continue` causes us to attempt an immediate reconnection,
					// while a `return` causes us to wait for the "recovery polling" interval to elapse first.
					// When in doubt, `return` is a bit safer because it's unlikely to cause a spin-loop of rapid reconnections.
					//
					// Log `warn` and `error` levels are likely to be logged by applications in production,
					// and so they will be visible to whatever team is operating the application that uses Bosk.
					// They should be written with a reader in mind who is not a Bosk expert, perhaps not even
					// knowing what bosk is, and should contain enough information to guide their troubleshooting efforts.
					//
					// Logs at `info` levels can target knowledgeable Bosk users, and should aim to explain what
					// the library is doing in a way that helps them learn to use it more effectively.
					//
					// Logs at the `debug` level target Bosk developers. They can use some Bosk jargon, though
					// they should also be helping new Bosk developers climb the learning curve. They should
					// allow developers to tell what code paths executed.
					//
					// Logs at the `trace` level target expert Bosk developers troubleshooting very tricky bugs,
					// and can include information that would be too voluminous to emit under most circumstances.
					// Examples include stack traces for routine situations, or dumps of entire data structures,
					// neither of which should be done at the `debug` level. It can also include high-frequency messages
					// emitted many times for a single user action (again, not recommended at the `debug` level),
					// though this must be done cautiously, since even disabled log statements still have nonzero overhead.
					//
					// This start belongs to the connection current at this moment. A concurrent
					// driver replacement installs a new connection and discards this one, so
					// this start is still safe for this attempt; the next attempt will ask again.
					CursorStart start = listener.cursorStart();
					LOGGER.debug("Opening cursor with {}", start);
					try (var cursor = openCursor(start)) {
						try {
							try {
								onCursorStarted(start);

								// Note that eventLoop does not throw RuntimeException; therefore,
								// any RuntimeException must have occurred before this point.
								// TODO: Two try blocks?
								eventLoop(cursor);
							} finally {
								if (isClosed) {
									LOGGER.debug("Cursor is already closed; skipping usual error handling");
									return;
								}
							}
						} catch (CursorMongoException e) {
							handleMongoException(e.mongoException());
							return;
						} catch (CollectionRewrittenException e) {
							// Expected when the collection is rewritten: a format-changing refurbish, or a deleted root document.
							disconnectExpected("Collection rewritten", REMEDY_CONTINUE, e);
							continue;
						} catch (UnprocessableEventException | UnexpectedEventProcessingException e) {
							disconnect("Unable to process MongoDB change event", REMEDY_CONTINUE, e);
							// Reconnection will skip this event, so it's safe to try it right away
							continue;
						} catch (InterruptedException e) {
							disconnect("Interrupted while processing MongoDB change events", REMEDY_CONTINUE, e);
							continue;
						} catch (IOException | FailedMongoClientSessionException e) {
							disconnect("Unexpected exception while processing MongoDB change events", REMEDY_RETURN, e);
							return;
						} catch (UnrecognizedFormatException e) {
							disconnect("Unrecognized MongoDB database content format", REMEDY_RETURN, e);
							return;
						} catch (InvalidCollectionContentsException e) {
							disconnect("MongoDB collection contents are invalid", REMEDY_RETURN, e);
							return;
						} catch (InitialStateException e) {
							disconnect("Unable to load bosk state", REMEDY_RETURN, e);
							return;
						} catch (TimeoutException e) {
							disconnect("Timed out waiting for bosk state to initialize", REMEDY_RETURN, e);
							return;
						} catch (ImmediateReconnectException e) {
							// Don't call disconnect: we're already disconnected
							addContextToException(e);
							LOGGER.info("Driver is disconnected; will retry immediately", e);
							continue;
						} catch (DisconnectedException e) {
							// Don't call disconnect: we're already disconnected.
							// Another thread disconnected us while this event was being
							// processed, so retry immediately instead of waiting for
							// the next poll. Clear the interrupt that woke us for this
							// disconnect, or the reconnect's database call would fail
							// immediately; if the database is still unhealthy, the
							// connection attempt will fail and fall back to polling.
							addContextToException(e);
							Thread.interrupted();
							LOGGER.warn("Driver is disconnected; will retry immediately", e);
							continue;
						} catch (RuntimeException | Error e) {
							disconnect("Unexpected exception after connecting to MongoDB", REMEDY_RETURN, e);
							return;
						}
					} catch (RuntimeException e) {
						handleConnectionFailure(start, e);
						return;
					}
					LOGGER.trace("Change event processing returned normally");
				}
			} finally {
				LOGGER.debug("Ending connectionLoop task; isClosed={}", isClosed);
				thread = null;
			}
		} catch (RuntimeException e) {
			addContextToException(e);
			LOGGER.warn("connectionLoop task ended with unexpected {}; discarding", e.getClass().getSimpleName(), e);
		}
	}

	private void handleConnectionFailure(CursorStart start, RuntimeException e) {
		addContextToException(e);
		if (isClosed) {
			// close() interrupts the connection attempt, so this is shutdown, not a fault.
			LOGGER.debug("(Driver is already closed) Unable to connect to MongoDB database", e);
		} else {
			LOGGER.warn("Unable to connect to MongoDB database; will wait and retry", e);
		}
		if (canResumeFrom(start, e)) {
			try {
				listener.onConnectionFailed(e);
			} catch (DownstreamInitialStateException e2) {
				addContextToException(e2);
				LOGGER.error("Unable to initialize; will wait and reconnect", e2);
			}
		} else {
			disconnect("Unable to follow MongoDB change stream", REMEDY_RETURN, e);
		}
	}

	/**
	 * Handles a MongoException from an already-opened cursor. A failure that
	 * leaves the saved position usable keeps the start intact so the next
	 * attempt resumes from it. A non-resumable change-stream error means the
	 * format connection must be replaced.
	 */
	private void handleMongoException(MongoException e) {
		if (MongoFailures.isNonResumableChangeStreamError(e)) {
			disconnect("Unable to follow MongoDB change stream", REMEDY_RETURN, e);
		} else if (MongoFailures.isTransient(e)) {
			addContextToException(e);
			LOGGER.warn("Lost connection to MongoDB change stream; will resume from saved position", e);
		} else {
			addContextToException(e);
			LOGGER.warn("Unable to read from MongoDB change stream; will resume from saved position", e);
		}
	}

	/**
	 * Whether a failure {@code e} while opening a cursor from {@code start}
	 * leaves {@code start} worth retrying.
	 * <p>
	 * {@link CursorStart.Now} has no saved position, so any failure leaves it
	 * worth retrying. For a saved time or token, only a non-resumable
	 * change-stream error makes the saved position unusable; a transient failure
	 * may clear, and any other failure leaves the saved position worth retrying.
	 */
	private boolean canResumeFrom(CursorStart start, RuntimeException e) {
		if (start instanceof CursorStart.Now) {
			// No saved position is involved.
			return true;
		} else if (e instanceof MongoException m) {
			return !MongoFailures.isNonResumableChangeStreamError(m);
		} else {
			// A non-Mongo failure leaves the saved position worth retrying.
			return true;
		}
	}

	private void disconnect(String description, String remedy, Throwable e) {
		addContextToException(e);
		if (isClosed) {
			LOGGER.debug("(Driver is already closed) {}", description, e);
		} else {
			LOGGER.warn("{}; {}", description, remedy, e);
		}
		listener.onDisconnect(e);
	}

	/**
	 * Like {@link #disconnect(String, String, Throwable)},
	 * but for a disconnection caused by something expected,
	 * such as another replica refurbishing the collection to a different format,
	 * so it logs at {@code info} rather than {@code warn}.
	 * <p>
	 * It is a separate method rather than a parameterized log level
	 * because a level-parameterized call would bypass the logging system's filters,
	 * defeating {@code ReplayLogsOnFailure}, which replays suppressed logs when a test fails.
	 */
	private void disconnectExpected(String description, String remedy, Throwable e) {
		addContextToException(e);
		if (isClosed) {
			LOGGER.debug("(Driver is already closed) {}", description, e);
		} else {
			LOGGER.info("{}; {}", description, remedy, e);
		}
		listener.onDisconnect(e);
	}

	private void addContextToException(Throwable x) {
		x.addSuppressed(creationPoint);
	}

	/**
	 * Opens a change stream on {@code collection}, configured the way this
	 * receiver needs it. Exposed so tests can open the same stream the receiver
	 * uses, rather than duplicating the configuration and risking drift.
	 *
	 * @param changeStreamMaxAwaitTimeMS how long the server may wait for an
	 * event before answering a {@code getMore}
	 */
	static ChangeStreamIterable<BsonDocument> watch(MongoCollection<BsonDocument> collection, long changeStreamMaxAwaitTimeMS) {
		return collection.watch().maxAwaitTime(changeStreamMaxAwaitTimeMS, MILLISECONDS);
	}

	private MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> openCursor(CursorStart start) {
		ChangeStreamIterable<BsonDocument> iterable = switch (start) {
			case CursorStart.Now _ -> watch(collection, changeStreamMaxAwaitTimeMS);
			case CursorStart.AtTime t -> watch(collection, changeStreamMaxAwaitTimeMS).startAtOperationTime(t.loadTime());
			case CursorStart.AfterToken t -> watch(collection, changeStreamMaxAwaitTimeMS).resumeAfter(t.resumeToken());
		};
		var result = iterable.cursor();
		LOGGER.debug("Cursor is open");
		return result;
	}

	/**
	 * Should not throw RuntimeException, or else {@link #connectionLoop()} is likely to overreact.
	 */
	private void eventLoop(MongoChangeStreamCursor<ChangeStreamDocument<BsonDocument>> cursor) throws UnprocessableEventException, UnexpectedEventProcessingException, CollectionRewrittenException, CursorMongoException {
		if (isClosed) {
			LOGGER.debug("Receiver is closed");
			return;
		}
		try {
			LOGGER.debug("Starting event loop");
			while (!isClosed) {
				ChangeStreamDocument<BsonDocument> event;
				try {
					event = cursor.next();
				} catch (NoSuchElementException e) {
					LOGGER.debug("Cursor is finished");
					break;
				} catch (MongoInterruptedException e) {
					LOGGER.debug("Interrupted while waiting for change event: {}", e.toString());
					// The interruption has completed; clear the thread interrupt flag
					Thread.interrupted();
					break;
				}
				if (!isClosed) {
					processEvent(event);
				}
			}
		} catch (DisconnectedException e) {
			LOGGER.trace("connectionLoop can handle this exception; rethrow it", e);
			throw e;
		} catch (MongoException e) {
			throw new CursorMongoException(e);
		} catch (RuntimeException e) {
			addContextToException(e);
			LOGGER.debug("Unexpected {} while processing events", e.getClass().getSimpleName(), e);
			throw new UnexpectedEventProcessingException(e);
		} finally {
			LOGGER.debug("Exited event loop");
		}
	}

	private void processEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
		if (settings.testing().eventDelayMS() > 0) {
			LOGGER.debug("| eventDelayMS {}ms ", settings.testing().eventDelayMS());
			try {
				Thread.sleep(settings.testing().eventDelayMS());
			} catch (InterruptedException e) {
				LOGGER.debug("| Interrupted");
			}
		}
		try {
			MDC.put(MdcKeys.EVENT, "e" + EVENT_COUNTER.incrementAndGet());
			synchronized (this) {
				listener.onEvent(event);
			}
		} finally {
			MDC.remove(MdcKeys.EVENT);
		}
	}

	/**
	 * Carries a {@link MongoException} from {@link #eventLoop} to {@link #connectionLoop},
	 * so the latter can distinguish a cursor failure from a {@link MongoException}
	 * thrown during connection setup. The two paths respond differently: a transient
	 * cursor failure reopens from the saved start, while a setup failure disconnects
	 * as an unexpected connection exception. This is private control flow rather than
	 * part of the module's exception vocabulary; it is checked so the compiler ensures
	 * {@link #connectionLoop} handles it.
	 */
	private static final class CursorMongoException extends Exception {
		private final MongoException mongoException;

		private CursorMongoException(MongoException mongoException) {
			super(mongoException);
			this.mongoException = mongoException;
		}

		MongoException mongoException() {
			return mongoException;
		}
	}

	private static final AtomicLong EVENT_COUNTER = new AtomicLong(0);
	private static final Logger LOGGER = LoggerFactory.getLogger(ChangeReceiver.class);

	/**
	 * Suitable for {@code continue} in {@link #connectionLoop()}
	 */
	private static final String REMEDY_CONTINUE = "reconnecting";

	/**
	 * Suitable for {@code return} in {@link #connectionLoop()}
	 */
	private static final String REMEDY_RETURN = "will wait and retry";
}
