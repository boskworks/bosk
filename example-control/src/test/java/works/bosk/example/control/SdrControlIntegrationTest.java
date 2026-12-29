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
import works.bosk.example.control.sdr.SdrChildApplication;
import works.bosk.example.control.sdr.SdrTargetResource;
import works.bosk.example.control.state.Observation;
import works.bosk.exceptions.InvalidTypeException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end: an in-JVM controller replica cluster drives a real Spring Data REST child over HTTP.
 */
@SpringBootTest(classes = SdrChildApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SdrControlIntegrationTest {
	@LocalServerPort
	int port;

	private String childUrl(Identifier id) {
		return "http://localhost:" + port + "/controlRecords/" + id;
	}

	private SdrTargetResource target() {
		return new SdrTargetResource("http://localhost:" + port);
	}

	private ControllerCluster cluster(SdrTargetResource target, AtomicLong clock) throws InvalidTypeException {
		return new ControllerCluster(
			List.of(Identifier.from("c1"), Identifier.from("c2")),
			List.of(),
			target,
			clock::get,
			100,
			400
		);
	}

	private Observation observe(SdrTargetResource target, Identifier id) throws IOException {
		return assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT)).observation();
	}

	private static Identifier revision(long value) {
		return Identifier.from(Long.toString(value));
	}

	@Test
	void controllerCreatesUpdatesRepairsDriftAndDeletesThroughSdr() throws IOException, InvalidTypeException, InterruptedException {
		SdrTargetResource target = target();
		AtomicLong clock = new AtomicLong(0);
		ControllerCluster cluster = cluster(target, clock);
		Identifier id = Identifier.from("sdr-r1");

		cluster.putSetpoint(id, "v1", revision(1));
		cluster.runWorkDueBy(0);
		assertEquals("v1", observe(target, id).value());
		assertEquals(revision(1), observe(target, id).revision());

		// Subsequent loop passes are read-only while the child is converged.
		String convergedEtag = observe(target, id).etag();
		cluster.runLoop(0);
		assertEquals("v1", observe(target, id).value());
		assertEquals(convergedEtag, observe(target, id).etag());

		// A prompt change updates the child.
		cluster.putSetpoint(id, "v2", revision(2));
		cluster.runWorkDueBy(0);
		assertEquals("v2", observe(target, id).value());
		assertEquals(revision(2), observe(target, id).revision());

		// Out-of-band direct PUT changes the value without changing the revision stamp.
		directRequest("PUT", id, "{\"revision\":\"2\",\"value\":\"drifted\"}");
		assertEquals("drifted", observe(target, id).value());

		// The loop detects the same-revision value drift and repairs it.
		cluster.runLoop(0);
		assertEquals("v2", observe(target, id).value());
		assertEquals(revision(2), observe(target, id).revision());

		// Out-of-band DELETE is repaired by recreating the desired state.
		directRequest("DELETE", id, null);
		assertInstanceOf(ObserveResult.Absent.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT));
		cluster.runLoop(0);
		assertEquals("v2", observe(target, id).value());

		// A desired deletion deletes the record.
		cluster.deleteSetpoint(id, revision(3));
		cluster.runWorkDueBy(0);
		assertInstanceOf(ObserveResult.Absent.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT));
	}

	private void directRequest(String method, Identifier id, String body) throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(childUrl(id)));
		if (body == null) {
			request.DELETE();
		} else {
			request.header("Content-Type", "application/json")
				.PUT(HttpRequest.BodyPublishers.ofString(body));
		}
		HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
		assertTrue(response.statusCode() / 100 == 2, "Direct " + method + " should succeed: " + response.statusCode());
	}
}
