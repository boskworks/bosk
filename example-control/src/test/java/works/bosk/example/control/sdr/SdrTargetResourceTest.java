package works.bosk.example.control.sdr;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import works.bosk.Identifier;
import works.bosk.example.control.CacheControl;
import works.bosk.example.control.ObserveResult;
import works.bosk.example.control.WriteResult;
import works.bosk.example.control.state.Observation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = SdrChildApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SdrTargetResourceTest {
	@LocalServerPort
	int port;

	private SdrTargetResource target() {
		return new SdrTargetResource("http://localhost:" + port);
	}

	private static Identifier revision(long value) {
		return Identifier.from(Long.toString(value));
	}

	@Test
	void createsObservesUpdatesAndDeletes() throws IOException {
		SdrTargetResource target = target();
		Identifier id = Identifier.from("r1");

		WriteResult.Applied created = assertInstanceOf(WriteResult.Applied.class,
			target.create(id, "v1", revision(1)));
		assertTrue(created.etag().isPresent());

		ObserveResult.Present observed = assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT));
		assertEquals("v1", observed.observation().value());
		assertEquals(revision(1), observed.observation().revision());
		assertEquals(created.etag().orElseThrow(), observed.observation().etag());

		assertInstanceOf(ObserveResult.NotModified.class,
			target.observe(id, Optional.of(observed.observation().etag()), CacheControl.DEFAULT));

		WriteResult.Applied updated = assertInstanceOf(WriteResult.Applied.class,
			target.update(id, observed.observation(), "v2", revision(2)));
		assertTrue(updated.etag().isPresent());
		assertNotEquals(observed.observation().etag(), updated.etag().orElseThrow());

		// A stale entity tag is a definitive non-application.
		assertInstanceOf(WriteResult.NotApplied.class,
			target.update(id, observed.observation(), "v3", revision(3)));

		ObserveResult.Present afterUpdate = assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT));
		assertEquals("v2", afterUpdate.observation().value());
		assertEquals(revision(2), afterUpdate.observation().revision());
		assertEquals(updated.etag().orElseThrow(), afterUpdate.observation().etag());

		assertInstanceOf(WriteResult.Applied.class, target.delete(id, afterUpdate.observation()));
		assertInstanceOf(ObserveResult.Absent.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT));
	}

	@Test
	void createOnExistingReplacesBecauseSdrIgnoresIfNoneMatchOnPut() throws IOException {
		SdrTargetResource target = target();
		Identifier id = Identifier.from("r3");
		assertInstanceOf(WriteResult.Applied.class, target.create(id, "v1", revision(1)));

		// The adapter sends If-None-Match: * on create, but Spring Data REST does not evaluate it
		// on PUT, so this replaces the record. Create races are therefore repaired by the loop
		// rather than fenced by the target.
		assertInstanceOf(WriteResult.Applied.class, target.create(id, "v2", revision(2)));
		Observation after = assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT)).observation();
		assertEquals("v2", after.value());
		assertEquals(revision(2), after.revision());
	}

	@Test
	void createSendsIfNoneMatchWildcardAndHonoursPreconditionFailure() throws IOException {
		AtomicReference<String> seenHeader = new AtomicReference<>();
		HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		server.createContext("/controlRecords/", exchange -> {
			seenHeader.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
			exchange.sendResponseHeaders(412, -1);
			exchange.close();
		});
		server.start();
		try {
			SdrTargetResource target = new SdrTargetResource("http://localhost:" + server.getAddress().getPort());
			WriteResult result = target.create(Identifier.from("r4"), "v1", revision(1));
			assertEquals("*", seenHeader.get(), "create must send If-None-Match: * by default");
			assertInstanceOf(WriteResult.NotApplied.class, result, "a 412 on create is a precondition failure");
		} finally {
			server.stop(0);
		}
	}

	@Test
	void directPutDriftChangesObservation() throws IOException, InterruptedException {
		SdrTargetResource target = target();
		Identifier id = Identifier.from("r2");
		assertInstanceOf(WriteResult.Applied.class, target.create(id, "v1", revision(1)));
		Observation before = assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.empty(), CacheControl.DEFAULT)).observation();

		HttpResponse<String> response = HttpClient.newHttpClient().send(
			HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/controlRecords/r2"))
				.header("Content-Type", "application/json")
				.PUT(HttpRequest.BodyPublishers.ofString("{\"revision\":\"1\",\"value\":\"drifted\"}"))
				.build(),
			HttpResponse.BodyHandlers.ofString()
		);
		assertTrue(response.statusCode() / 100 == 2, "Direct PUT should succeed: " + response.statusCode());

		Observation after = assertInstanceOf(ObserveResult.Present.class,
			target.observe(id, Optional.of(before.etag()), CacheControl.DEFAULT)).observation();
		assertEquals("drifted", after.value());
		assertEquals(before.revision(), after.revision());
		assertNotEquals(before.etag(), after.etag());
	}
}
