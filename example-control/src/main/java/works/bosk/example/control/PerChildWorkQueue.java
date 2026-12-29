package works.bosk.example.control;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import works.bosk.Identifier;

import static java.util.Objects.requireNonNull;

/**
 * Per-replica schedule of children that may need reconciliation.
 *
 * <p>
 * <b>Contract.</b> Each child has at most one pending entry, so repeated changes coalesce onto the
 * same entry and the reconciler later reads the latest setpoint. Ready children are handed out in
 * FIFO order, so a busy child that keeps being re-enqueued goes to the back of the line and cannot
 * starve the others. A child that failed is backed off: its pending entry stays queued but
 * {@link #takeNextChildDueBy} will not hand it out before its deadline, and a hook cannot bypass that
 * deadline by re-enqueueing it.
 *
 * <p>
 * <b>Invariants.</b> The pending ids are exactly the ids in the ready queue and the backed-off
 * priority queue, with no duplicates. Every backed-off child has a future deadline in
 * {@code nextAttemptAtMillis}; a ready child has none.
 *
 * <p>
 * All methods are thread-safe. Times are supplied by the caller in milliseconds, so the queue has
 * no clock of its own and is deterministic under test.
 */
public final class PerChildWorkQueue {
	private final Deque<Identifier> ready = new ArrayDeque<>();
	private final PriorityQueue<ScheduledChild> backedOff = new PriorityQueue<>(
		Comparator.comparingLong(ScheduledChild::dueAtMillis).thenComparingLong(ScheduledChild::sequence));
	private final Set<Identifier> pending = new HashSet<>();
	private final Map<Identifier, Long> nextAttemptAtMillis = new HashMap<>();
	private final Map<Identifier, Integer> consecutiveFailures = new HashMap<>();
	private final long baseBackoffMillis;
	private final long maxBackoffMillis;
	private long nextSequence;

	public PerChildWorkQueue(long baseBackoffMillis, long maxBackoffMillis) {
		if (baseBackoffMillis <= 0) {
			throw new IllegalArgumentException("baseBackoffMillis must be positive");
		}
		if (maxBackoffMillis < baseBackoffMillis) {
			throw new IllegalArgumentException("maxBackoffMillis must be at least baseBackoffMillis");
		}
		this.baseBackoffMillis = baseBackoffMillis;
		this.maxBackoffMillis = maxBackoffMillis;
	}

	/**
	 * Marks a child as needing reconciliation. If the child is already pending, including while
	 * backed off, this has no effect.
	 *
	 * <p>
	 * Postcondition: the child is pending. If it has a backoff deadline, it will not be handed out
	 * before that deadline, even though this call may have been prompted by a fresh change.
	 */
	public synchronized void enqueue(Identifier childId) {
		requireNonNull(childId);
		if (pending.add(childId)) {
			Long dueAt = nextAttemptAtMillis.get(childId);
			if (dueAt == null) {
				ready.addLast(childId);
			} else {
				backedOff.add(new ScheduledChild(childId, dueAt, nextSequence++));
			}
		}
		assertInvariant();
	}

	/**
	 * Returns the next child whose work is due at {@code now}.
	 *
	 * <p>
	 * Ready children are considered in FIFO order. Any backed-off child whose deadline has elapsed
	 * joins the end of the ready queue. The returned child is no longer pending, so reconciling it
	 * may enqueue it again.
	 *
	 * @return the next due child, or empty if none is due
	 */
	public synchronized Optional<Identifier> takeNextChildDueBy(long now) {
		promoteDueChildren(now);
		Identifier next = ready.pollFirst();
		if (next != null) {
			pending.remove(next);
		}
		assertInvariant();
		return Optional.ofNullable(next);
	}

	/**
	 * Tells the queue that the attempt for this child failed or was not confirmed.
	 *
	 * <p>
	 * "Record failure" means: increment the child's consecutive-failure count, compute the
	 * exponential backoff from that count, and prevent the child from being handed out again until
	 * the backoff has elapsed. If the child is pending, its entry moves behind the new deadline;
	 * otherwise its next {@link #enqueue} will respect the deadline. Successes reset both the
	 * count and the deadline.
	 */
	public synchronized void recordFailure(Identifier childId, long now) {
		requireNonNull(childId);
		int failures = consecutiveFailures.merge(childId, 1, Integer::sum);
		long dueAt = now + backoffMillis(failures);
		nextAttemptAtMillis.put(childId, dueAt);
		if (pending.contains(childId)) {
			removeFromQueues(childId);
			backedOff.add(new ScheduledChild(childId, dueAt, nextSequence++));
		}
		assertInvariant();
	}

	/**
	 * Tells the queue that the attempt for this child converged or was applied. This clears the
	 * child's failure count and backoff deadline; if the child is pending, it becomes ready
	 * immediately.
	 */
	public synchronized void recordSuccess(Identifier childId) {
		requireNonNull(childId);
		consecutiveFailures.remove(childId);
		nextAttemptAtMillis.remove(childId);
		if (pending.contains(childId) && removeFromQueues(childId)) {
			ready.addLast(childId);
		}
		assertInvariant();
	}

	/**
	 * @return the deadline before which this child will not be handed out, or
	 * {@link Long#MIN_VALUE} if it is not backed off
	 */
	public synchronized long nextAttemptAt(Identifier childId) {
		return nextAttemptAtMillis.getOrDefault(childId, Long.MIN_VALUE);
	}

	/**
	 * @return whether the child currently has a pending entry
	 */
	public synchronized boolean isQueued(Identifier childId) {
		return pending.contains(childId);
	}

	/**
	 * @return how many consecutive failures have been recorded for the child since its last success
	 */
	public synchronized int consecutiveFailures(Identifier childId) {
		return consecutiveFailures.getOrDefault(childId, 0);
	}

	public synchronized int queuedCount() {
		return pending.size();
	}

	private void promoteDueChildren(long now) {
		while (!backedOff.isEmpty() && backedOff.peek().dueAtMillis() <= now) {
			ScheduledChild due = backedOff.poll();
			nextAttemptAtMillis.remove(due.childId());
			ready.addLast(due.childId());
		}
	}

	/**
	 * Removes a pending child from whichever queue holds it.
	 *
	 * @return whether it was found
	 */
	private boolean removeFromQueues(Identifier childId) {
		if (ready.remove(childId)) {
			return true;
		}
		return backedOff.removeIf(scheduled -> scheduled.childId().equals(childId));
	}

	private long backoffMillis(int failures) {
		long delay = baseBackoffMillis;
		for (int i = 1; i < failures && delay < maxBackoffMillis; i++) {
			delay = delay > maxBackoffMillis / 2 ? maxBackoffMillis : delay * 2;
		}
		return Math.min(delay, maxBackoffMillis);
	}

	private void assertInvariant() {
		assert pending.equals(unionOfQueueIds()) : "Pending ids must match the queued ids";
		assert ready.size() + backedOff.size() == pending.size() : "Each pending child must be in exactly one queue";
		assert backedOff.stream().allMatch(s -> nextAttemptAtMillis.getOrDefault(s.childId(), Long.MIN_VALUE) == s.dueAtMillis())
			: "Every backed-off child must have a matching deadline";
		assert ready.stream().noneMatch(nextAttemptAtMillis::containsKey) : "Ready children must not have backoff deadlines";
	}

	private Set<Identifier> unionOfQueueIds() {
		Set<Identifier> result = new HashSet<>(ready);
		backedOff.forEach(scheduled -> result.add(scheduled.childId()));
		return result;
	}

	private record ScheduledChild(Identifier childId, long dueAtMillis, long sequence) {
	}
}
