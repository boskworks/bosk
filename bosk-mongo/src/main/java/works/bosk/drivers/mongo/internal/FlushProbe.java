package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.util.List;
import java.util.function.Supplier;
import org.bson.BsonDocument;
import org.bson.BsonTimestamp;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.FlushFailureException;

import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.project;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Projections.include;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Finds the cluster time a flush should wait for.
 * <p>
 * A flush's only job here is to identify a position such that every state write
 * acknowledged before the flush began is at or before it; {@link FlushBarrier}
 * then does the waiting. That position comes from reading the change stream
 * ahead of {@link ChangeReceiver}, which is the only source of the negative
 * evidence the barrier cannot provide: that nothing is outstanding.
 * <p>
 * The cursor is shared, so creating and tearing down a change-stream cursor per
 * flush is avoided. Flushes take turns reading it; when the last one finishes,
 * the cursor closes, so an idle bosk holds none. The cursor lives on the
 * change-stream client because the query client's operation timeout is a
 * cursor-lifetime budget, and a cursor that is reused across flushes can outlive
 * it.
 */
final class FlushProbe implements AutoCloseable {
	private final MongoCollection<BsonDocument> collection;
	private final Supplier<Bson> stateWriteFilter;
	private final FlushBarrier barrier;

	private final Object cursorLock = new Object();
	/** The shared cursor, or null when no flush is using it. Guarded by {@link #cursorLock}. */
	private @Nullable MongoCursor<ChangeStreamDocument<BsonDocument>> cursor;
	/** The newest state write this probe has seen. Guarded by {@link #cursorLock}. */
	private @Nullable BsonTimestamp lastSeen;
	private boolean closed;

	FlushProbe(MongoCollection<BsonDocument> collection, Supplier<Bson> stateWriteFilter, FlushBarrier barrier) {
		// Pin the primary explicitly: the flush's guarantee depends on reading
		// the latest value, and a client-level preference must not change that.
		this.collection = collection.withReadPreference(ReadPreference.primary());
		this.stateWriteFilter = stateWriteFilter;
		this.barrier = barrier;
	}

	/**
	 * Returns the cluster time through which a flush must wait.
	 * <p>
	 * The returned position includes every state write acknowledged before this
	 * call, so waiting for {@link FlushBarrier#awaitSubmittedThrough} to reach it
	 * is sufficient for the caller.
	 */
	BsonTimestamp target(long deadlineNanos) throws FlushFailureException, InterruptedException {
		synchronized (cursorLock) {
			throwIfClosed();
			return observe(deadlineNanos);
		}
	}

	/**
	 * Reads the change stream until it can identify a position that is safe to
	 * wait for: either the stream goes quiet, or an event arrives that postdates
	 * this call.
	 */
	private BsonTimestamp observe(long deadlineNanos) throws FlushFailureException, InterruptedException {
		checkDeadline(deadlineNanos);
		try {
			MongoCursor<ChangeStreamDocument<BsonDocument>> probe = cursor;
			BsonTimestamp last = lastSeen;
			if (probe == null) {
				// Start where the receiver has got to, so the probe covers anything
				// it has not submitted yet. Starting later would miss events.
				BsonTimestamp start = barrier.awaitSubmitted(deadlineNanos);
				checkDeadline(deadlineNanos);
				probe = collection.watch(List.of(
						match(and(gt("clusterTime", start), stateWriteFilter.get())),
						project(include("clusterTime"))))
					.startAtOperationTime(start)
					.batchSize(BATCH_SIZE)
					.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
					.cursor();
				checkDeadline(deadlineNanos);
				last = start;
				lastSeen = start;
				cursor = probe;
				LOGGER.debug("Opened flush probe cursor at {}", start);
			}

			var first = probe.tryNext();
			if (first == null) {
				LOGGER.debug("Flush probe found nothing pending");
				return requireNonNull(last);
			}

			checkDeadline(deadlineNanos);
			try (var arrivalProbe = collection.watch(List.of(match(stateWriteFilter.get()), project(include("clusterTime"))))
				.maxAwaitTime(MIN_WAIT_MS, MILLISECONDS)
				.cursor()) {

				last = remember(last, requireNonNull(first.getClusterTime()));
				while (true) {
					checkDeadline(deadlineNanos);
					var arrival = arrivalProbe.tryNext();
					if (arrival != null) {
						return remember(last, requireNonNull(arrival.getClusterTime()));
					}
					while (probe.available() > 0) {
						last = remember(last, requireNonNull(probe.next().getClusterTime()));
					}
					var event = probe.tryNext();
					if (event == null) {
						return last;
					}
					last = remember(last, requireNonNull(event.getClusterTime()));
				}
			}
		} catch (MongoInterruptedException e) {
			// The driver sets the interrupt flag before throwing. Clear it and
			// rethrow as an interrupt, so doRetryableDriverOperation retries
			// without disconnecting a healthy driver.
			Thread.interrupted();
			InterruptedException exception = new InterruptedException("Interrupted while probing the change stream");
			exception.initCause(e);
			throw exception;
		} catch (MongoException e) {
			discardCursor();
			throw new FlushFailureException("Flush probe failed", e);
		}
	}

	private BsonTimestamp remember(BsonTimestamp previous, BsonTimestamp event) {
		BsonTimestamp latest = latest(previous, event);
		lastSeen = latest;
		return latest;
	}

	private void throwIfClosed() {
		if (closed) {
			throw new DisconnectedException("Flush probe was closed while waiting");
		}
	}

	private void discardCursor() {
		MongoCursor<ChangeStreamDocument<BsonDocument>> toClose = cursor;
		cursor = null;
		closeQuietly(toClose);
	}

	private static void closeQuietly(@Nullable MongoCursor<?> cursor) {
		if (cursor != null) {
			try {
				cursor.close();
			} catch (RuntimeException e) {
				LOGGER.debug("Exception closing flush probe cursor", e);
			}
		}
	}

	@Override
	public void close() {
		synchronized (cursorLock) {
			if (closed) {
				return;
			}
			closed = true;
			MongoCursor<ChangeStreamDocument<BsonDocument>> toClose = cursor;
			cursor = null;
			closeQuietly(toClose);
		}
	}

	private static BsonTimestamp latest(BsonTimestamp first, BsonTimestamp second) {
		return first.compareTo(second) >= 0 ? first : second;
	}

	private static void checkDeadline(long deadlineNanos) throws FlushTimeoutException {
		if (System.nanoTime() - deadlineNanos >= 0) {
			throw new FlushTimeoutException("Timed out probing the change stream");
		}
	}

	/**
	 * The shortest poll we can ask for. A zero {@code maxAwaitTime} leaves the
	 * server's default, which for a tailable cursor is 1000ms, so the probes ask
	 * for 1ms instead.
	 */
	private static final long MIN_WAIT_MS = 1;

	/**
	 * How many events the probe asks for per round trip. The loop drains whatever
	 * is available and stops at the first quiet moment.
	 */
	private static final int BATCH_SIZE = 100;

	private static final Logger LOGGER = LoggerFactory.getLogger(FlushProbe.class);
}
