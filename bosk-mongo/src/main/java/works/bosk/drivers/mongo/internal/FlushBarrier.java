package works.bosk.drivers.mongo.internal;

import java.util.concurrent.TimeUnit;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.jspecify.annotations.Nullable;
import org.pcollections.HashTreePSet;
import org.pcollections.PSet;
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
 * The receiver calls {@link #markSubmitted} with an event's cluster time and
 * {@code writeId} only after it has submitted that event's changes downstream.
 * For a transaction, it marks the event that completes the tree, once the
 * whole tree's changes have been submitted. The {@code writeId} distinguishes
 * state writes that share a cluster time.
 * <p>
 * This assumes the state collection is unsharded, so all of its events come from
 * one oplog, whose entries have non-decreasing times. A change event carries the
 * commit time of the write that produced it; {@link Frontier} explains why that
 * makes a cluster time plus a set of writeIds a complete frontier. On a sharded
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
		markFrontier(Frontier.forLoad(loadTime));
	}

	/**
	 * Records that a change event completing a state write has been submitted
	 * downstream, waking any flush waiting for such a frontier.
	 * <p>
	 * This assumes the change stream delivers events in non-decreasing
	 * cluster-time order, so nothing older can still arrive.
	 */
	synchronized void markSubmitted(BsonTimestamp submittedThrough, BsonString writeId) {
		markFrontier(Frontier.forEvent(submittedThrough, writeId));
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
		} else if (frontier.time().equals(submittedThrough.time())) {
			Frontier merged = submittedThrough.merge(frontier);
			if (!merged.equals(submittedThrough)) {
				LOGGER.trace("Submitted through {} [{}]", merged, identityHashCode(this));
				submittedThrough = merged;
				notifyAll();
			}
		}
	}

	/**
	 * Waits until a frontier has been submitted, then returns it. The first
	 * frontier is the initial state's, so this waits until a flush may start.
	 *
	 * @param deadlineNanos a {@link System#nanoTime()} value after which the flush may give up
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
	 * Waits until the receiver has submitted every state write in {@code target},
	 * using the caller's deadline.
	 *
	 * @param deadlineNanos a {@link System#nanoTime()} value after which the flush may give up
	 */
	synchronized void awaitSubmittedThrough(Frontier target, long deadlineNanos) throws InterruptedException, FlushTimeoutException {
		while (true) {
			throwIfClosed();
			if (submittedThrough != null && submittedThrough.satisfies(target)) {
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
	 * <p>
	 * The operation will try until at least {@code deadlineNanos}, maybe more.
	 * The timeout is expressed as a deadline instead of a duration to avoid
	 * "timeout inflation" when the flush comprises multiple operations having
	 * their own timeouts: instead, we have one collective timeout for all
	 * operations. It's not a strict guarantee of prompt termination.
	 *
	 * @param read reads the change stream until it can name a frontier
	 * @param deadlineNanos a {@link System#nanoTime()} value after which the flush may give up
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
	 * The boundary between state writes already accounted for and those not yet
	 * processed.
	 * <p>
	 * Every state write before {@code time} is included. At {@code time},
	 * {@link #writeIds()} names the included state writes, or {@link #allAtTime()}
	 * includes every state write at that time. Nothing after {@code time} is
	 * included. Each entry in {@code writeIds} is the writeId of one state write
	 * that completes a change. The receiver submits a transaction's changes as a
	 * unit and marks its completing write, so the set does not grow with the number
	 * of documents in a transaction.
	 * <p>
	 * This representation relies on the following properties of MongoDB. They are
	 * load-bearing: if any of them stops holding, the flush design needs to be
	 * re-evaluated.
	 * <ul>
	 * <li>The state collection is unsharded, so all of its events come from one
	 *     oplog and their cluster times are non-decreasing. The receiver processes
	 *     events sequentially and marks a write only after submitting it, so a
	 *     strictly later cluster time proves that every write at an earlier time
	 *     has already been submitted.
	 * <li>A change event's {@code clusterTime} is the commit time of the write that
	 *     produced it. For a multi-document transaction, every event reports the
	 *     transaction's commit time, including when the transaction is large enough
	 *     to span several oplog entries; change streams emit the transaction only
	 *     after its final entry.
	 * <li>A snapshot read at {@code atClusterTime = T} reflects exactly the writes
	 *     committed at or before {@code T}. So a state loaded from such a snapshot
	 *     can start at {@code T} with {@code allAtTime} set: every state write at
	 *     {@code T} is already reflected in it.
	 * <li>Different transactions can share a cluster time. Starting in MongoDB
	 *     8.0, one oplog entry can contain events from several transactions, so a
	 *     cluster time alone does not identify a complete set of state writes.
	 *     {@link #writeIds()} supplies the missing identities.
	 * </ul>
	 * <p>
	 * Write identifiers are compared only for equality. Their values carry no
	 * order, so this class never infers that one write preceded another from them;
	 * order comes solely from {@link #time()}.
	 */
	record Frontier(BsonTimestamp time, boolean allAtTime, PSet<BsonString> writeIds) {
		/**
		 * A frontier representing the state loaded at {@code time}: it includes
		 * every state write at or before that time.
		 */
		static Frontier forLoad(BsonTimestamp time) {
			return new Frontier(time, true, HashTreePSet.empty());
		}

		static Frontier forEvent(BsonTimestamp time, BsonString writeId) {
			return new Frontier(time, false, HashTreePSet.singleton(writeId));
		}

		/**
		 * @return true if a barrier at {@code this} has submitted everything in {@code target}
		 */
		boolean satisfies(Frontier target) {
			int comparison = time.compareTo(target.time);
			if (comparison > 0) {
				return true;
			} else if (comparison < 0) {
				return false;
			} else if (allAtTime) {
				return true;
			} else {
				return writeIds.containsAll(target.writeIds);
			}
		}

		/**
		 * @return a frontier that also includes the state write at {@code eventTime}
		 * with {@code writeId}
		 */
		Frontier withEvent(BsonTimestamp eventTime, BsonString writeId) {
			int comparison = eventTime.compareTo(time);
			if (comparison > 0) {
				return forEvent(eventTime, writeId);
			} else if (comparison < 0 || allAtTime) {
				return this;
			} else {
				return plus(writeId);
			}
		}

		/**
		 * @return a frontier at the same time that includes this frontier's events
		 * and {@code writeId}
		 */
		Frontier plus(BsonString writeId) {
			if (allAtTime || writeIds.contains(writeId)) {
				return this;
			} else {
				return new Frontier(time, false, writeIds.plus(writeId));
			}
		}

		/**
		 * The frontiers must have the same time.
		 *
		 * @return a frontier at this frontier's time that includes both frontiers'
		 * events
		 */
		Frontier merge(Frontier other) {
			assert time.equals(other.time) : "Cannot merge frontiers at different times: " + this + " and " + other;
			if (allAtTime) {
				return this;
			} else if (other.allAtTime) {
				return other;
			} else {
				return new Frontier(time, false, writeIds.plusAll(other.writeIds));
			}
		}

		/**
		 * @return the later of two frontiers, merging their events when the times
		 * are equal
		 */
		static Frontier later(Frontier first, Frontier second) {
			int comparison = first.time.compareTo(second.time);
			if (comparison > 0) {
				return first;
			} else if (comparison < 0) {
				return second;
			} else {
				return first.merge(second);
			}
		}

		/**
		 * A cluster time before any the server can report, so the first read starts
		 * from the receiver's frontier.
		 */
		static final Frontier BEFORE_EVERYTHING = new Frontier(new BsonTimestamp(0, 0), false, HashTreePSet.empty());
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
