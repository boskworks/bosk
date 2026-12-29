package works.bosk.example.control;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import works.bosk.Identifier;
import works.bosk.example.control.boskchild.BoskChildApplication;
import works.bosk.example.control.boskchild.BoskMaintenanceTargetResource;
import works.bosk.example.control.state.Observation;
import works.bosk.exceptions.InvalidTypeException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * End-to-end: an in-JVM controller replica cluster drives a real Bosk child service through its
 * maintenance API. Writes are accepted with 202 and confirmed by later observations.
 */
@SpringBootTest(
	classes = BoskChildApplication.class,
	webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = "bosk.web.maintenance.access=UNSECURED"
)
class BoskMaintenanceControlIntegrationTest {
	@LocalServerPort
	int port;

	private String childUrl(Identifier id) {
		return "http://localhost:" + port + "/bosk/state/children/" + id;
	}

	private BoskMaintenanceTargetResource target() {
		return new BoskMaintenanceTargetResource("http://localhost:" + port);
	}

	private ControllerCluster cluster(BoskMaintenanceTargetResource target, AtomicLong clock) throws InvalidTypeException {
		return new ControllerCluster(
			List.of(Identifier.from("c1"), Identifier.from("c2")),
			List.of(),
			target,
			clock::get,
			100,
			400
		);
	}

	private Observation observe(BoskMaintenanceTargetResource target, Identifier id) throws IOException {
		return assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT)).observation();
	}

	private static Identifier revision(long value) {
		return Identifier.from(Long.toString(value));
	}

	@Test
	void controllerDrivesBoskMaintenanceChildAndConfirmsUnknownOutcomes() throws IOException, InvalidTypeException, InterruptedException {
		BoskMaintenanceTargetResource target = target();
		AtomicLong clock = new AtomicLong(0);
		ControllerCluster cluster = cluster(target, clock);
		Identifier id = Identifier.from("bosk-r1");

		// Create: the maintenance API accepts with 202 before we know whether the precondition
		// held, so the controller treats it as unknown and confirms by observation.
		cluster.putSetpoint(id, "v1", revision(1));
		cluster.runWorkDueBy(0);
		assertEquals("v1", observe(target, id).value());
		assertEquals(revision(1), observe(target, id).revision());

		clock.set(100);
		cluster.runLoop(100);
		assertEquals("v1", observe(target, id).value());

		// Update: conditional PUT is also answered 202.
		cluster.putSetpoint(id, "v2", revision(2));
		cluster.runWorkDueBy(100);
		Observation afterUpdate = observe(target, id);
		assertEquals("v2", afterUpdate.value());
		assertEquals(revision(2), afterUpdate.revision());

		clock.set(200);
		cluster.runLoop(200);
		assertEquals("v2", observe(target, id).value());
		assertEquals(revision(2), observe(target, id).revision());

		// A stale If-Match is a silent 202 no-op: the adapter reports UNKNOWN and the target is
		// unchanged.
		Observation staleObservation = observe(target, id);
		directPut(id, "newer", 3);
		WriteResult staleWrite = target.update(id, staleObservation, "v9", revision(9));
		assertInstanceOf(WriteResult.Unknown.class, staleWrite);
		assertEquals("newer", observe(target, id).value());
		assertEquals(revision(3), observe(target, id).revision());

		// The loop sees the newer revision and drives to the current desired state.
		cluster.putSetpoint(id, "v4", revision(4));
		cluster.runWorkDueBy(200);
		clock.set(300);
		cluster.runLoop(300);
		clock.set(400);
		cluster.runLoop(400);
		assertEquals("v4", observe(target, id).value());
		assertEquals(revision(4), observe(target, id).revision());

		// Out-of-band regression to an older revision is repaired.
		directPut(id, "regressed", 1);
		clock.set(500);
		cluster.runLoop(500);
		clock.set(600);
		cluster.runLoop(600);
		clock.set(700);
		cluster.runLoop(700);
		assertEquals("v4", observe(target, id).value());
		assertEquals(revision(4), observe(target, id).revision());

		// Out-of-band deletion is repaired by recreating the child.
		directDelete(id);
		assertInstanceOf(ObserveResult.Absent.class, target.observe(id, Optional.empty(), CacheControl.DEFAULT));
		for (long t = 800; t <= 1100; t += 100) {
			clock.set(t);
			cluster.runLoop(t);
		}
		assertEquals("v4", observe(target, id).value());

		// A desired deletion deletes the child.
		cluster.deleteSetpoint(id, revision(5));
		long now = 1100;
		for (long t = now; t <= now + 400; t += 100) {
			clock.set(t);
			cluster.runWorkDueBy(t);
			cluster.runLoop(t);
		}
		assertInstanceOf(ObserveResult.Absent.class, target.observe(id, Optional.empty(), CacheControl.DEFAULT));
	}

	private void directPut(Identifier id, String value, long revision) throws IOException, InterruptedException {
		String body = "{\"id\":\"" + id + "\",\"value\":\"" + value + "\",\"revision\":\"" + revision + "\"}";
		HttpResponse<String> response = HttpClient.newHttpClient().send(
			HttpRequest.newBuilder(URI.create(childUrl(id)))
				.header("Content-Type", "application/json")
				.PUT(HttpRequest.BodyPublishers.ofString(body))
				.build(),
			HttpResponse.BodyHandlers.ofString()
		);
		assertEquals(202, response.statusCode());
	}

	private void directDelete(Identifier id) throws IOException, InterruptedException {
		HttpResponse<String> response = HttpClient.newHttpClient().send(
			HttpRequest.newBuilder(URI.create(childUrl(id))).DELETE().build(),
			HttpResponse.BodyHandlers.ofString()
		);
		assertEquals(202, response.statusCode());
	}
}
