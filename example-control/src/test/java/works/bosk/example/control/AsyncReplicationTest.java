package works.bosk.example.control;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import works.bosk.DriverStack;
import works.bosk.Identifier;
import works.bosk.drivers.ReplicaSet;
import works.bosk.example.control.state.ControllerState;
import works.bosk.example.control.state.Setpoint;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.testing.drivers.AsyncDriver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gives each replica its own asynchronous driver so updates arrive at different times, then checks
 * that the controller cluster still performs exactly one write for a change.
 */
class AsyncReplicationTest {
	@Test
	void asynchronousReplicationStillWritesOnce() throws InvalidTypeException, InterruptedException {
		InMemoryTarget target = new InMemoryTarget();
		AtomicLong clock = new AtomicLong(0);
		List<Identifier> members = List.of(Identifier.from("c1"), Identifier.from("c2"));
		ControllerCluster cluster = new ControllerCluster(
			members,
			List.of(),
			target,
			clock::get,
			100,
			400,
			(ReplicaSet<ControllerState> replicaSet) -> DriverStack.of(
				replicaSet.driverFactory(),
				AsyncDriver.<ControllerState>factory()
			)
		);
		Identifier child = Identifier.from("r1");

		CountDownLatch appliedEverywhere = new CountDownLatch(members.size());
		for (Controller controller : cluster.controllers()) {
			controller.bosk().hookRegistrar().registerHook(
				"observe asynchronous application",
				controller.refs().anySetpoint(),
				ref -> {
					Setpoint entry = ref.valueIfExists();
					if (entry != null && entry.id().equals(child)) {
						appliedEverywhere.countDown();
					}
				}
			);
		}

		cluster.putSetpoint(child, "v1", Identifier.from("1"));
		assertTrue(appliedEverywhere.await(5, TimeUnit.SECONDS), "every replica should apply the change asynchronously");

		cluster.runWorkDueBy(0);
		assertEquals(1, target.writes(), "only the owner writes even when replicas see changes at different times");
		assertEquals("v1", target.record(child).value());
	}
}
