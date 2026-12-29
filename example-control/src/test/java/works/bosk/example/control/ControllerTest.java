package works.bosk.example.control;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import works.bosk.Identifier;
import works.bosk.example.control.state.Observation;
import works.bosk.example.control.state.Setpoint;
import works.bosk.exceptions.InvalidTypeException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControllerTest {
	private final AtomicLong clock = new AtomicLong(0);
	private final InMemoryTarget target = new InMemoryTarget();

	private static Identifier id(String value) {
		return Identifier.from(value);
	}

	private static Identifier rev(long value) {
		return Identifier.from(Long.toString(value));
	}

	private ControllerCluster cluster(List<Identifier> members, List<Setpoint> initialSetpoints) throws InvalidTypeException {
		return new ControllerCluster(members, initialSetpoints, target, clock::get, 100, 400);
	}

	private static List<Identifier> members(int count) {
		return LongStream.rangeClosed(1, count).mapToObj(i -> id("c" + i)).toList();
	}

	private static List<Setpoint> initialSetpoints(int count) {
		List<Setpoint> result = new ArrayList<>();
		for (int i = 1; i <= count; i++) {
			result.add(new Setpoint(id("r" + i), rev(1), Optional.of("v1")));
		}
		return result;
	}

	@Test
	void singleChangeIsAppliedOnceAcrossTheCluster() throws InvalidTypeException {
		ControllerCluster cluster = cluster(members(3), List.of());

		cluster.putSetpoint(id("r1"), "v1", rev(1));
		cluster.runWorkDueBy(0);

		assertEquals(1, target.writes(), "exactly one replica should write the changed child");
		assertEquals(1, target.writesByChild(id("r1")));
		assertEquals(new InMemoryTarget.Record("v1", rev(1), 1), target.record(id("r1")));

		// Every replica sees the observation recorded in replicated state.
		for (Controller controller : cluster.controllers()) {
			try (var _ = controller.bosk().readSession()) {
				Observation observation = controller.refs().observation(id("r1")).valueIfExists();
				assertEquals("v1", observation.value());
				assertEquals(rev(1), observation.revision());
				assertTrue(observation.etag() != null);
			}
		}

		target.resetCounters();
		cluster.runLoop(0);
		assertEquals(0, target.writes(), "a converged child needs no writes on the loop");
		assertEquals(1, target.observes(), "only the owner observes the child");
		assertEquals(1, target.notModifieds(), "the loop's conditional GET should be answered 304");
	}

	@Test
	void coldStartCreatesEachOwnedChildOnceWithoutWaitingForTheLoop() throws InvalidTypeException {
		List<Identifier> members = members(3);
		List<Setpoint> initial = initialSetpoints(12);

		ControllerCluster cluster = cluster(members, initial);
		cluster.runWorkDueBy(0);

		for (Setpoint setpoint : initial) {
			assertEquals(1, target.writesByChild(setpoint.id()), "each child created once: " + setpoint.id());
			assertEquals(new InMemoryTarget.Record(setpoint.value().orElseThrow(), setpoint.revision(), 1), target.record(setpoint.id()));
		}
		assertEquals(12, target.writes());

		target.resetCounters();
		cluster.runLoop(0);
		assertEquals(0, target.writes(), "converged after cold start");
		assertEquals(12, target.notModifieds(), "loop reads use the recorded entity tags");
	}

	@Test
	void membershipChangeReassignsChildrenWithReadsButNoWrites() throws InvalidTypeException {
		List<Identifier> members = members(3);
		List<Setpoint> initial = initialSetpoints(15);
		ControllerCluster cluster = cluster(members, initial);
		cluster.runWorkDueBy(0);
		assertEquals(15, target.writes());

		long reassigned = initial.stream()
			.filter(setpoint -> Ownership.owner(setpoint.id(), members).equals(members.getFirst()))
			.count();
		assertTrue(reassigned > 0, "precondition: the departing member owned some children");

		target.resetCounters();
		cluster.removeMember(members.getFirst());
		cluster.runWorkDueBy(0);

		assertEquals(0, target.writes(), "already-converged children need no writes after handoff");
		assertEquals(reassigned, target.observes(), "the new owners read each reassigned child once");
		assertEquals(reassigned, target.notModifieds(),
			"recorded entity tags make each takeover read a conditional GET answered 304");
		for (Setpoint setpoint : initial) {
			assertEquals(new InMemoryTarget.Record(setpoint.value().orElseThrow(), setpoint.revision(), 1), target.record(setpoint.id()));
		}
	}

	@Test
	void addingMemberReassignsChildrenWithReadsButNoWrites() throws InvalidTypeException {
		List<Identifier> members = members(2);
		List<Setpoint> initial = initialSetpoints(12);
		ControllerCluster cluster = cluster(members, initial);
		cluster.runWorkDueBy(0);
		assertEquals(12, target.writes());

		Identifier newMember = id("c3");
		List<Identifier> newMembers = new ArrayList<>(members);
		newMembers.add(newMember);
		long reassigned = initial.stream()
			.filter(setpoint -> Ownership.owner(setpoint.id(), newMembers).equals(newMember))
			.count();
		assertTrue(reassigned > 0, "precondition: the new member owns some children");

		target.resetCounters();
		cluster.addMember(newMember);
		cluster.runWorkDueBy(0);

		assertEquals(0, target.writes(), "already-converged children need no writes after handoff");
		assertEquals(reassigned, target.observes(), "the new owner reads each newly owned child once");
		assertEquals(reassigned, target.notModifieds(), "the new owner uses the recorded entity tags");
		for (Setpoint setpoint : initial) {
			assertEquals(new InMemoryTarget.Record(setpoint.value().orElseThrow(), setpoint.revision(), 1), target.record(setpoint.id()));
		}
	}

	@Test
	void sameRevisionValueDriftIsRepairedByTheLoop() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.directPut(setpoint.id(), "drifted", rev(1));
		target.resetCounters();
		cluster.runLoop(0);

		assertEquals(1, target.updates(), "drift at the same revision is repaired");
		assertEquals("v1", target.record(setpoint.id()).value());
		assertEquals(rev(1), target.record(setpoint.id()).revision());
	}

	@Test
	void deletedChildIsRecreatedByTheLoop() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(2), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.directDelete(setpoint.id());
		target.resetCounters();
		cluster.runLoop(0);

		assertEquals(1, target.creates());
		assertEquals("v1", target.record(setpoint.id()).value());
	}

	@Test
	void differentRevisionIsBroughtToTheSetpoint() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.directPut(setpoint.id(), "changed", rev(2));
		target.resetCounters();
		cluster.runLoop(0);

		assertEquals(1, target.updates(), "revisions are compared for equality; a different revision is updated");
		assertEquals("v1", target.record(setpoint.id()).value());
		assertEquals(rev(1), target.record(setpoint.id()).revision());
	}

	@Test
	void setpointDeletionDeletesTheChild() throws InvalidTypeException {
		ControllerCluster cluster = cluster(members(2), List.of());
		cluster.putSetpoint(id("r1"), "v1", rev(1));
		cluster.runWorkDueBy(0);
		assertEquals("v1", target.record(id("r1")).value());

		cluster.deleteSetpoint(id("r1"), rev(2));
		cluster.runWorkDueBy(0);

		assertNull(target.record(id("r1")));
		assertEquals(1, target.deletes());
	}

	@Test
	void failedConditionalWriteBacksOffThenRetries() throws InvalidTypeException {
		ControllerCluster cluster = cluster(members(1), List.of());
		cluster.putSetpoint(id("r1"), "v1", rev(1));
		cluster.runWorkDueBy(0);

		// A concurrent writer moves the child after the controller has observed revision 1, so
		// the controller's conditional PUT is rejected.
		target.beforeNextUpdate(() -> target.directPut(id("r1"), "other", rev(2)));
		target.resetCounters();
		cluster.putSetpoint(id("r1"), "v2", rev(2));
		cluster.runWorkDueBy(0);

		assertEquals(1, target.updates(), "the first update was rejected");
		assertEquals("other", target.record(id("r1")).value(), "rejected write must not apply");

		cluster.runWorkDueBy(0);
		assertEquals(1, target.updates(), "backoff must prevent an immediate retry");

		clock.set(100);
		cluster.runWorkDueBy(100);
		assertEquals(2, target.updates(), "retry after backoff re-observes and applies");
		assertEquals("v2", target.record(id("r1")).value());
		assertEquals(rev(2), target.record(id("r1")).revision());
	}

	@Test
	void unknownOutcomeThatAppliedIsConfirmedByTheNextObservation() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.applyAndReportUnknownNextWrite();
		target.resetCounters();
		cluster.putSetpoint(setpoint.id(), "v2", rev(2));
		cluster.runWorkDueBy(0);

		assertEquals(1, target.updates());
		assertEquals("v2", target.record(setpoint.id()).value(), "the write actually landed");
		assertFalse(cluster.controllers().getFirst().workQueue().isQueued(setpoint.id()),
			"unknown outcomes are not retried immediately");

		cluster.runWorkDueBy(0);
		assertEquals(1, target.updates(), "no immediate duplicate write");

		clock.set(100);
		cluster.runLoop(100);
		assertEquals(1, target.updates(), "the next observation confirms the write");
		assertEquals("v2", target.record(setpoint.id()).value());
	}

	@Test
	void unknownOutcomeThatDidNotApplyIsRepairedAfterBackoff() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.reportUnknownWithoutApplyNextWrite();
		target.resetCounters();
		cluster.putSetpoint(setpoint.id(), "v2", rev(2));
		cluster.runWorkDueBy(0);

		assertEquals(1, target.updates());
		assertEquals("v1", target.record(setpoint.id()).value(), "the write did not land");

		cluster.runWorkDueBy(0);
		assertEquals(1, target.updates(), "no immediate retry on an ambiguous outcome");

		clock.set(100);
		cluster.runLoop(100);
		assertEquals(2, target.updates(), "after backoff, the loop observes and rewrites");
		assertEquals("v2", target.record(setpoint.id()).value());
	}

	@Test
	void failedObservationDoesNotTriggerAWriteAndBacksOff() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		cluster.runWorkDueBy(0);

		target.failNextObserve();
		target.resetCounters();
		cluster.putSetpoint(setpoint.id(), "v2", rev(2));
		cluster.runWorkDueBy(0);

		assertEquals(0, target.updates(), "a failed read is not evidence that a write is needed");
		cluster.runWorkDueBy(0);
		assertEquals(0, target.updates(), "the child is backed off");

		clock.set(100);
		cluster.runWorkDueBy(100);
		assertEquals(1, target.updates());
		assertEquals("v2", target.record(setpoint.id()).value());
	}

	@Test
	void freshReadIsRequestedOnlyAfterConsecutiveFailures() throws InvalidTypeException {
		ControllerCluster cluster = cluster(members(1), List.of());
		cluster.putSetpoint(id("r1"), "v1", rev(1));
		cluster.runWorkDueBy(0);
		target.resetCounters();

		cluster.putSetpoint(id("r1"), "v2", rev(2));
		// Two attempts whose writes are silently not applied.
		target.reportUnknownWithoutApplyNextWrite();
		cluster.runWorkDueBy(0);
		assertEquals(0, target.freshObserves(), "the first attempt reads plainly");
		assertEquals("v1", target.record(id("r1")).value());

		target.reportUnknownWithoutApplyNextWrite();
		cluster.runLoop(100);
		assertEquals(0, target.freshObserves(), "the second attempt reads plainly");
		assertEquals("v1", target.record(id("r1")).value());

		cluster.runLoop(300);
		assertEquals(1, target.freshObserves(), "the third consecutive attempt asks for a fresh read");
		assertEquals("v2", target.record(id("r1")).value());
		assertEquals(rev(2), target.record(id("r1")).revision());
	}

	@Test
	void backoffIsExponentialAndCapped() throws InvalidTypeException {
		Setpoint setpoint = new Setpoint(id("r1"), rev(1), Optional.of("v1"));
		ControllerCluster cluster = cluster(members(1), List.of(setpoint));
		PerChildWorkQueue queue = cluster.controllers().getFirst().workQueue();

		queue.recordFailure(setpoint.id(), 0);
		assertEquals(100, queue.nextAttemptAt(setpoint.id()));
		queue.recordFailure(setpoint.id(), 0);
		assertEquals(200, queue.nextAttemptAt(setpoint.id()));
		queue.recordFailure(setpoint.id(), 0);
		assertEquals(400, queue.nextAttemptAt(setpoint.id()));
		queue.recordFailure(setpoint.id(), 0);
		assertEquals(400, queue.nextAttemptAt(setpoint.id()), "backoff is capped");

		queue.recordSuccess(setpoint.id());
		assertEquals(Long.MIN_VALUE, queue.nextAttemptAt(setpoint.id()));
	}
}
