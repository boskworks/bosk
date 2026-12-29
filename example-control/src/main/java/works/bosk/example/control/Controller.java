package works.bosk.example.control;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import works.bosk.Bosk;
import works.bosk.CatalogReference;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.SideTableReference;
import works.bosk.annotations.Hook;
import works.bosk.annotations.ReferencePath;
import works.bosk.example.control.state.ControllerState;
import works.bosk.example.control.state.Member;
import works.bosk.example.control.state.Observation;
import works.bosk.example.control.state.Setpoint;
import works.bosk.exceptions.InvalidTypeException;

/**
 * One controller replica.
 *
 * <p>
 * Hooks on setpoints and membership enqueue prompt work, and a continuous loop enqueues every child
 * this replica owns. Both feed the same {@link PerChildWorkQueue}, which coalesces changes per
 * child, serializes work per child, applies per-child backoff, and dispatches FIFO so a hot child
 * cannot starve its neighbours. Work is only handed out when it is due, so neither a hook nor the
 * loop can bypass backoff.
 *
 * <p>
 * Reconciliation is read-first and fenced: observe the child, compare the whole observed state
 * with the setpoint, and only if they differ issue a conditional write using the observed entity
 * tag. A synchronous success is taken at its word; an unknown outcome is left for the next
 * observation to confirm. Ownership is checked from the current snapshot when the work executes,
 * not when it was enqueued, because ownership is a preference for the prompt path rather than a
 * veto.
 *
 * <p>
 * This class is written for explicit, deterministic driving: tests call {@link #runWorkDueBy} and
 * {@link #runLoop} with a controlled clock. It uses no wall-clock sleeps.
 */
public final class Controller {
	private final Bosk<ControllerState> bosk;
	private final Refs refs;
	private final TargetResource target;
	private final Identifier instanceId;
	private final LongSupplier clockMillis;
	private final PerChildWorkQueue workQueue;
	private Set<Identifier> previouslyOwned = new HashSet<>();

	public interface Refs {
		@ReferencePath("/observations/-id-") Reference<Observation> anyObservation();
		@ReferencePath("/setpoints/-id-") Reference<Setpoint> anySetpoint();
		@ReferencePath("/members/-id-") Reference<Member> member(Identifier id);
		@ReferencePath("/members") CatalogReference<Member> members();
		@ReferencePath("/observations/-id-") Reference<Observation> observation(Identifier id);
		@ReferencePath("/observations") SideTableReference<Setpoint, Observation> observations();
		@ReferencePath("/setpoints/-id-") Reference<Setpoint> setpoint(Identifier id);
		@ReferencePath("/setpoints/-id-/revision") Reference<Identifier> setpointRevision(Identifier id);
		@ReferencePath("/setpoints") CatalogReference<Setpoint> setpoints();
	}

	public Controller(
		Bosk<ControllerState> bosk,
		TargetResource target,
		Identifier instanceId,
		LongSupplier clockMillis,
		long baseBackoffMillis,
		long maxBackoffMillis
	) throws InvalidTypeException {
		this.bosk = bosk;
		this.refs = bosk.buildReferences(Refs.class);
		this.target = target;
		this.instanceId = instanceId;
		this.clockMillis = clockMillis;
		this.workQueue = new PerChildWorkQueue(baseBackoffMillis, maxBackoffMillis);
		bosk.registerHooks(this, MethodHandles.lookup());
	}

	public Identifier instanceId() {
		return instanceId;
	}

	public Refs refs() {
		return refs;
	}

	public Bosk<ControllerState> bosk() {
		return bosk;
	}

	public PerChildWorkQueue workQueue() {
		return workQueue;
	}

	/**
	 * Prompt updates: every replica sees the change, enqueues the child, and the owner acts when
	 * the work executes.
	 */
	@Hook("/setpoints/-id-")
	void setpointChanged(Reference<Setpoint> ref) {
		Setpoint setpoint = ref.valueIfExists();
		if (setpoint != null) {
			workQueue.enqueue(setpoint.id());
		}
	}

	/**
	 * Ownership acquisition is an event. On registration this runs against the initial snapshot
	 * with an empty previously-owned set, so cold start is the largest acquisition event and needs
	 * no special boot sweep.
	 */
	@Hook("/members")
	void membersChanged() {
		acquireNewlyOwnedChildren();
	}

	private void acquireNewlyOwnedChildren() {
		Set<Identifier> nowOwned = ownedChildIds();
		Set<Identifier> gained = new HashSet<>(nowOwned);
		gained.removeAll(previouslyOwned);
		previouslyOwned = nowOwned;
		gained.forEach(workQueue::enqueue);
	}

	private Set<Identifier> ownedChildIds() {
		Collection<Identifier> liveMembers = refs.members().value().ids();
		Set<Identifier> result = new HashSet<>();
		for (Setpoint setpoint : refs.setpoints().value()) {
			if (instanceId.equals(Ownership.owner(setpoint.id(), liveMembers))) {
				result.add(setpoint.id());
			}
		}
		return result;
	}

	/**
	 * Hands out and reconciles work that is due at {@code now}, in FIFO order across children.
	 *
	 * @return the number of reconciles performed
	 */
	public int runWorkDueBy(long now) {
		int processed = 0;
		Optional<Identifier> next;
		while ((next = workQueue.takeNextChildDueBy(now)).isPresent()) {
			reconcile(next.get(), now);
			processed++;
		}
		return processed;
	}

	/**
	 * One tick of the continuous owner loop: enqueue every child this replica owns, then run due
	 * work. The loop is the backstop for lag, lost responses, races, missed prompts, and drift.
	 *
	 * @return the number of reconciles performed
	 */
	public int runLoop(long now) {
		Set<Identifier> owned;
		try (var _ = bosk.readSession()) {
			owned = ownedChildIds();
		}
		owned.forEach(workQueue::enqueue);
		return runWorkDueBy(now);
	}

	/**
	 * Runs one tick of the loop using the injected clock.
	 */
	public int runLoop() {
		return runLoop(clockMillis.getAsLong());
	}

	/**
	 * Reconciles one child. Package-private for tests that want to exercise a single child directly.
	 *
	 * <p>
	 * The method separates three things: it reads configuration and the recorded observation from
	 * one snapshot, records any new observation in replicated state, computes a pure
	 * {@link ReconcileDecision} from configuration and observation, and only then performs the
	 * resulting external side effect.
	 */
	void reconcile(Identifier childId, long now) {
		Optional<Setpoint> setpoint;
		Collection<Identifier> liveMembers;
		Optional<Observation> recorded;
		try (var _ = bosk.readSession()) {
			setpoint = refs.setpoint(childId).optionalValue();
			liveMembers = refs.members().value().ids();
			recorded = refs.observation(childId).optionalValue();
		}
		if (setpoint.isEmpty()) {
			recordObservation(childId, recorded, Optional.empty());
			return;
		}
		if (!instanceId.equals(Ownership.owner(childId, liveMembers))) {
			return;
		}

		CacheControl cacheControl = workQueue.consecutiveFailures(childId) >= FRESH_READ_AFTER_FAILURES
			? CacheControl.NO_CACHE
			: CacheControl.DEFAULT;
		ObserveResult observation;
		try {
			observation = target.observe(childId, recorded.map(Observation::etag), cacheControl);
		} catch (IOException e) {
			// A failed observation is an unknown, not evidence that the child needs a write.
			retryAfterFailure(childId, now);
			return;
		}

		Optional<Observation> observed;
		if (observation instanceof ObserveResult.NotModified) {
			if (recorded.isEmpty()) {
				retryAfterFailure(childId, now);
				return;
			}
			observed = recorded;
		} else if (observation instanceof ObserveResult.Absent) {
			observed = Optional.empty();
			recorded = recordObservation(childId, recorded, Optional.empty());
		} else if (observation instanceof ObserveResult.Present present) {
			observed = Optional.of(present.observation());
			recorded = recordObservation(childId, recorded, observed);
		} else {
			throw new AssertionError("Unexpected observation: " + observation);
		}

		ReconcileDecision decision = ReconcileDecision.decide(setpoint.get(), observed);
		switch (decision.action()) {
			case NONE -> workQueue.recordSuccess(childId);
			case CREATE -> handleWriteResult(childId, setpoint.get(), recorded,
				target.create(childId, setpoint.get().value().orElseThrow(), setpoint.get().revision()), now);
			case UPDATE -> handleWriteResult(childId, setpoint.get(), recorded,
				target.update(childId, observed.orElseThrow(), setpoint.get().value().orElseThrow(), setpoint.get().revision()), now);
			case DELETE -> handleWriteResult(childId, setpoint.get(), recorded,
				target.delete(childId, observed.orElseThrow()), now);
		}
	}

	/**
	 * Records the latest observation of a child in replicated state so every replica, including a
	 * future owner, can decide from its own snapshot. Returns the observation now recorded.
	 */
	private Optional<Observation> recordObservation(Identifier childId, Optional<Observation> recorded, Optional<Observation> updated) {
		if (recorded.equals(updated)) {
			return recorded;
		}
		Reference<Observation> ref = refs.observation(childId);
		if (updated.isEmpty()) {
			if (recorded.isPresent()) {
				bosk.driver().submitDeletion(ref);
			}
		} else if (recorded.isEmpty()) {
			bosk.driver().submitConditionalCreation(ref, updated.get());
		} else {
			bosk.driver().submitReplacement(ref, updated.get());
		}
		return updated;
	}

	private void handleWriteResult(Identifier childId, Setpoint setpoint, Optional<Observation> recorded, WriteResult result, long now) {
		if (result instanceof WriteResult.Applied applied) {
			workQueue.recordSuccess(childId);
			Optional<Observation> after = Optional.empty();
			if (!setpoint.deleted()) {
				after = applied.etag().map(etag -> new Observation(setpoint.value().orElseThrow(), setpoint.revision(), etag));
			}
			recordObservation(childId, recorded, after);
		} else if (result instanceof WriteResult.NotApplied) {
			retryAfterFailure(childId, now);
		} else if (result instanceof WriteResult.Unknown) {
			// Do not assume the write applied and do not retry immediately. The loop's next
			// observation will confirm whether it landed.
			workQueue.recordFailure(childId, now);
		} else {
			throw new AssertionError("Unexpected write result: " + result);
		}
	}

	private void retryAfterFailure(Identifier childId, long now) {
		workQueue.recordFailure(childId, now);
		workQueue.enqueue(childId);
	}

	/**
	 * Plain reads are safe for correctness, so normal operation is flush-free. After two
	 * consecutive failed attempts, ask the target for a fresh view to escape a persistently stale
	 * serving replica.
	 */
	private static final int FRESH_READ_AFTER_FAILURES = 2;
}
