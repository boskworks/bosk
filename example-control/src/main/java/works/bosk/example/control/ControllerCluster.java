package works.bosk.example.control;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongSupplier;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.DriverFactory;
import works.bosk.Identifier;
import works.bosk.SideTable;
import works.bosk.drivers.ReplicaSet;
import works.bosk.example.control.state.ControllerState;
import works.bosk.example.control.state.Member;
import works.bosk.example.control.state.Setpoint;
import works.bosk.exceptions.InvalidTypeException;

/**
 * An in-JVM controller replica set built on {@link ReplicaSet}. All replicas receive every update;
 * each runs its own hooks, workqueue, and continuous loop, and deterministic ownership decides which
 * replica performs each external effect.
 *
 * <p>
 * Replicas are added to the {@link ReplicaSet} only when they are created; membership in the
 * controller's replicated state is controlled separately with {@link #addMember} and
 * {@link #removeMember}, which is what ownership and the hooks react to.
 */
public final class ControllerCluster {
	private final ReplicaSet<ControllerState> replicaSet = new ReplicaSet<>();
	private final BoskConfig<ControllerState> config;
	private final TargetResource target;
	private final LongSupplier clockMillis;
	private final long baseBackoffMillis;
	private final long maxBackoffMillis;
	private final List<Controller> controllers = new ArrayList<>();

	public ControllerCluster(
		List<Identifier> memberIds,
		List<Setpoint> initialSetpoints,
		TargetResource target,
		LongSupplier clockMillis,
		long baseBackoffMillis,
		long maxBackoffMillis
	) throws InvalidTypeException {
		this(memberIds, initialSetpoints, target, clockMillis, baseBackoffMillis, maxBackoffMillis, ReplicaSet::driverFactory);
	}

	/**
	 * Package-private constructor for tests that want to wrap the replica-set driver, for example
	 * with an asynchronous driver to give each replica its own replication lag.
	 */
	ControllerCluster(
		List<Identifier> memberIds,
		List<Setpoint> initialSetpoints,
		TargetResource target,
		LongSupplier clockMillis,
		long baseBackoffMillis,
		long maxBackoffMillis,
		Function<ReplicaSet<ControllerState>, DriverFactory<ControllerState>> driverFactoryWrapper
	) throws InvalidTypeException {
		if (memberIds.isEmpty()) {
			throw new IllegalArgumentException("At least one controller is required");
		}
		Catalog<Setpoint> setpoints = Catalog.of(initialSetpoints);
		Catalog<Member> members = Catalog.of(memberIds.stream().map(Member::new));
		this.config = BoskConfig.<ControllerState>builder()
			.driverFactory(driverFactoryWrapper.apply(replicaSet))
			.build();
		this.target = target;
		this.clockMillis = clockMillis;
		this.baseBackoffMillis = baseBackoffMillis;
		this.maxBackoffMillis = maxBackoffMillis;
		for (Identifier memberId : memberIds) {
			createReplica(memberId, setpoints, members);
		}
	}

	public List<Controller> controllers() {
		return List.copyOf(controllers);
	}

	public Controller primary() {
		return controllers.getFirst();
	}

	/**
	 * Creates a new controller replica in the replica set and adds its membership row. The new
	 * replica starts from the current state and immediately acquires its share of the children
	 * through the membership hook.
	 */
	public Controller addMember(Identifier memberId) throws InvalidTypeException {
		Catalog<Setpoint> currentSetpoints;
		Catalog<Member> currentMembers;
		try (var _ = primary().bosk().readSession()) {
			if (primary().refs().member(memberId).valueIfExists() != null) {
				throw new IllegalStateException("Already a member: " + memberId);
			}
			currentSetpoints = primary().refs().setpoints().value();
			currentMembers = primary().refs().members().value();
		}
		Controller controller = createReplica(memberId, currentSetpoints, currentMembers);
		primary().bosk().driver().submitReplacement(primary().refs().members(),
			currentMembers.with(new Member(memberId)));
		return controller;
	}

	/**
	 * Removes a replica's membership row. The replica process is still alive in the in-JVM
	 * harness, but it no longer owns any children and will not act on them.
	 */
	public void removeMember(Identifier memberId) {
		Catalog<Member> remaining;
		try (var _ = primary().bosk().readSession()) {
			remaining = Catalog.of(primary().refs().members().value().stream()
				.filter(member -> !member.id().equals(memberId)));
		}
		primary().bosk().driver().submitReplacement(primary().refs().members(), remaining);
	}

	/**
	 * Submits a setpoint through the controller's ingress. If a setpoint for the child already
	 * exists, the write is conditional on the revision this call read, so a concurrent writer
	 * causes this one to be a silent no-op.
	 */
	public void putSetpoint(Identifier childId, String value, Identifier revision) {
		putSetpoint(childId, Optional.of(value), revision);
	}

	/**
	 * Desires that the child be deleted. See {@link #putSetpoint(Identifier, String, Identifier)}.
	 */
	public void deleteSetpoint(Identifier childId, Identifier revision) {
		putSetpoint(childId, Optional.empty(), revision);
	}

	private void putSetpoint(Identifier childId, Optional<String> value, Identifier revision) {
		Setpoint current;
		try (var _ = primary().bosk().readSession()) {
			current = primary().refs().setpoint(childId).valueIfExists();
		}
		Setpoint setpoint = new Setpoint(childId, revision, value);
		if (current == null) {
			primary().bosk().driver().submitConditionalCreation(primary().refs().setpoint(childId), setpoint);
		} else {
			primary().bosk().driver().submitConditionalReplacement(
				primary().refs().setpoint(childId),
				setpoint,
				primary().refs().setpointRevision(childId),
				current.revision()
			);
		}
	}

	/**
	 * Runs due work on every replica at {@code now}.
	 *
	 * @return the total number of reconciles performed across all replicas
	 */
	public int runWorkDueBy(long now) {
		int processed = 0;
		for (Controller controller : controllers) {
			processed += controller.runWorkDueBy(now);
		}
		return processed;
	}

	/**
	 * Runs one tick of the continuous loop on every replica at {@code now}.
	 *
	 * @return the total number of reconciles performed across all replicas
	 */
	public int runLoop(long now) {
		int processed = 0;
		for (Controller controller : controllers) {
			processed += controller.runLoop(now);
		}
		return processed;
	}

	public int runLoop() {
		return runLoop(clockMillis.getAsLong());
	}

	private Controller createReplica(Identifier memberId, Catalog<Setpoint> setpoints, Catalog<Member> members) throws InvalidTypeException {
		Bosk<ControllerState> bosk = new Bosk<>(
			memberId + "-controller",
			ControllerState.class,
			b -> initialState(b, setpoints, members),
			config
		);
		Controller controller = new Controller(
			bosk,
			target,
			memberId,
			clockMillis,
			baseBackoffMillis,
			maxBackoffMillis
		);
		controllers.add(controller);
		return controller;
	}

	private static ControllerState initialState(Bosk<ControllerState> bosk, Catalog<Setpoint> setpoints, Catalog<Member> members) throws InvalidTypeException {
		Controller.Refs refs = bosk.buildReferences(Controller.Refs.class);
		return new ControllerState(setpoints, members, SideTable.empty(refs.setpoints()));
	}
}
