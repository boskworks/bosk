package works.bosk.drivers.mongo.internal;

import java.util.concurrent.TimeUnit;
import org.bson.BsonTimestamp;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.FlushFailureException;

import static java.lang.System.identityHashCode;
import static java.util.Objects.requireNonNull;

/**
 * Tracks the cluster time through which the format driver has submitted change
 * events downstream, and lets {@link AbstractFormatDriver#flush() flush} wait
 * for the format driver to reach a given frontier.
 * <p>
 * The receiver calls {@link #markSubmitted} with an event's cluster time only
 * after it has submitted that event's changes downstream, if any. For a
 * transaction, it marks the cluster time of the event that completes the tree, once
 * the whole tree's changes have been submitted.
 * <p>
 * This assumes the state collection is unsharded, so all of its events come from
 * one oplog, whose entries have distinct, increasing times. On a sharded
 * collection, cluster times no longer order all events, so {@code flush()} is
 * best-effort.
 * <p>
 * It also decides which read of the change stream produces the frontier a flush
 * waits for. A flush that arrives while a read is in flight waits for the next
 * one, so every flush waiting when a read begins shares its frontier. A flood of
 * flushes therefore costs one read per cohort rather than one per flush.
 *
 * @see <a href="https://github.com/boskworks/bosk/issues/567">issue #567</a>
 */
class FlushBarrier {
	/**
	 * The latest frontier through which changes have been submitted downstream,
	 * or null until the first frontier is marked.
	 */
	private @Nullable Frontier submittedThrough;
	private boolean closed;
	private int waiterCount;
	/** The cohort that flush calls arriving now will wait for. */
	private Cohort currentCohort = new Cohort();
	/** Whether a read is running on behalf of a cohort. */
	private boolean reading;
	/**
	 * The newest frontier a read has reported, or a frontier before any real one
	 * until then. The next read starts from here rather than from the submitted
	 * frontier, so a burst of flushes reads each event once instead of once per
	 * cohort.
	 */
	private Frontier probeFrontier = Frontier.BEFORE_EVERYTHING;

	FlushBarrier() {
		LOGGER.debug("New flush barrier [{}]", identityHashCode(this));
	}

	/**
	 * Records the cluster time of the freshly loaded state. The load already
	 * includes every state write at or before this time.
	 */
	synchronized void markLoaded(BsonTimestamp loadTime) {
		markFrontier(new Frontier(loadTime));
	}

	/**
	 * Records that a change event has been submitted downstream, waking any flush
	 * waiting for such a frontier.
	 * <p>
	 * This assumes the change stream delivers events in non-decreasing
	 * cluster-time order, so nothing older can still arrive.
	 */
	synchronized void markSubmitted(BsonTimestamp submittedThrough) {
		markFrontier(new Frontier(submittedThrough));
	}

	private void markFrontier(Frontier frontier) {
		if (closed) {
			LOGGER.debug("Closed FlushBarrier ignoring frontier {} [{}]", frontier, identityHashCode(this));
			return;
		}
		if (submittedThrough == null || frontier.time().compareTo(submittedThrough.time()) > 0) {
			LOGGER.trace("Submitted through {} [{}]", frontier, identityHashCode(this));
			submittedThrough = frontier;
			notifyAll();
		}
	}

	/**
	 * Waits until a frontier has been submitted, then returns it. The first
	 * frontier is the initial state's, so this waits until a flush may start.
	 */
	synchronized Frontier awaitSubmitted(long deadlineNanos) throws InterruptedException, FlushTimeoutException {
		while (true) {
			throwIfClosed();
			if (submittedThrough != null) {
				return submittedThrough;
			}
			awaitUntil(deadlineNanos, "a submitted frontier");
		}
	}

	/**
	 * Waits until the receiver has submitted every event at or before {@code target},
	 * using the caller's deadline.
	 */
	synchronized void awaitSubmittedThrough(Frontier target, long deadlineNanos) throws InterruptedException, FlushTimeoutException {
		while (true) {
			throwIfClosed();
			if (submittedThrough != null && submittedThrough.time().compareTo(target.time()) >= 0) {
				LOGGER.debug("Frontier {} is satisfied by {} [{}]", target, submittedThrough, identityHashCode(this));
				return;
			}
			awaitUntil(deadlineNanos, "submitted frontier " + target + " (seen: " + submittedThrough + ")");
		}
	}

	/**
	 * Waits until the receiver has submitted every state write acknowledged
	 * before the flush began.
	 * <p>
	 * One read of the change stream serves the cohort of flushes that was waiting
	 * when it began. A flush that arrives while a read is in flight waits for the
	 * next one, because that read began before the flush called, so the frontier
	 * it finds can be behind the flush's writes. Flushes that share a frontier
	 * then wait for it separately, each with its own deadline.
	 *
	 * @param read reads the change stream until it can name a frontier
	 */
	void awaitCaughtUpTo(ProbeRead read, long deadlineNanos) throws InterruptedException, FlushFailureException {
		awaitSubmittedThrough(catchUpBound(read, deadlineNanos), deadlineNanos);
	}

	/**
	 * Returns a frontier this flush can wait for, using a read shared with the
	 * other flushes that were waiting when it began.
	 */
	private Frontier catchUpBound(ProbeRead read, long deadlineNanos) throws InterruptedException, FlushFailureException {
		while (true) {
			Cohort cohort;
			boolean reader = false;
			synchronized (this) {
				cohort = currentCohort;
				while (cohort.bound == null && !cohort.failed) {
					throwIfClosed();
					if (!reading) {
						reading = true;
						currentCohort = new Cohort();
						reader = true;
						break;
					} else {
						awaitUntil(deadlineNanos, "a flush probe read");
					}
				}
			}
			if (reader) {
				return serveCohort(read, cohort, deadlineNanos);
			} else if (cohort.failed) {
				LOGGER.debug("Flush probe read failed; joining the next cohort [{}]", identityHashCode(this));
			} else {
				return requireNonNull(cohort.bound);
			}
		}
	}

	/**
	 * Runs one read for a cohort and publishes its result.
	 * <p>
	 * A failure goes only to the caller that ran the read. The cohort's waiters
	 * are released to join the next one.
	 */
	private Frontier serveCohort(ProbeRead read, Cohort cohort, long deadlineNanos) throws InterruptedException, FlushFailureException {
		try {
			Frontier frontier = read.read(probeStartFrontier(deadlineNanos), deadlineNanos);
			synchronized (this) {
				probeFrontier = Frontier.later(probeFrontier, frontier);
				cohort.bound = frontier;
				reading = false;
				notifyAll();
			}
			return frontier;
		} catch (FlushFailureException | InterruptedException | RuntimeException | Error e) {
			synchronized (this) {
				cohort.failed = true;
				reading = false;
				notifyAll();
			}
			throw e;
		}
	}

	/**
	 * Returns the frontier a new read should start from: the newer of the
	 * receiver's frontier and the last frontier a read reported.
	 */
	private synchronized Frontier probeStartFrontier(long deadlineNanos) throws InterruptedException, FlushTimeoutException {
		return Frontier.later(awaitSubmitted(deadlineNanos), probeFrontier);
	}

	/**
	 * The result of one read, published to the flushes waiting for it.
	 */
	private static final class Cohort {
		private @Nullable Frontier bound;
		private boolean failed;
	}

	/**
	 * Reads the change stream from {@code start} until it can name a frontier the
	 * barrier can be asked to reach.
	 */
	@FunctionalInterface
	interface ProbeRead {
		Frontier read(Frontier start, long deadlineNanos) throws FlushFailureException, InterruptedException;
	}

	/**
	 * A frontier in the collection's change stream.
	 * <p>
	 * The time orders frontiers.
	 */
	record Frontier(BsonTimestamp time) {
		/**
		 * @return the later of two frontiers
		 */
		static Frontier later(Frontier first, Frontier second) {
			return first.time.compareTo(second.time) >= 0 ? first : second;
		}

		/**
		 * A cluster time before any the server can report, so the first read starts
		 * from the receiver's frontier.
		 */
		static final Frontier BEFORE_EVERYTHING = new Frontier(new BsonTimestamp(0, 0));
	}

	private void awaitUntil(long deadline, String description) throws InterruptedException, FlushTimeoutException {
		long remainingNanos = deadline - System.nanoTime();
		if (remainingNanos <= 0) {
			throw new FlushTimeoutException("Timed out waiting for " + description);
		}
		waiterCount++;
		try {
			TimeUnit.NANOSECONDS.timedWait(this, remainingNanos);
		} finally {
			waiterCount--;
		}
	}

	private void throwIfClosed() {
		if (closed) {
			throw new DisconnectedException("FlushBarrier was closed while waiting");
		}
	}

	synchronized void close() {
		LOGGER.debug("Closing [{}]", identityHashCode(this));
		closed = true;
		notifyAll();
	}

	/**
	 * @return the number of threads currently blocked in this barrier
	 */
	synchronized int waiterCount() {
		return waiterCount;
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(FlushBarrier.class);
}
