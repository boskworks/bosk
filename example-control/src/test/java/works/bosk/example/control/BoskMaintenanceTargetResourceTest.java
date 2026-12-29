package works.bosk.example.control;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import works.bosk.Identifier;
import works.bosk.example.control.boskchild.BoskMaintenanceTargetResource;
import works.bosk.example.control.state.Observation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class BoskMaintenanceTargetResourceTest {
	private static final Identifier CHILD = Identifier.from("r1");
	private static final Identifier REV_1 = Identifier.from("1");
	private static final Identifier REV_2 = Identifier.from("2");

	@Test
	void observesConditionallyAndRequestsFreshReadsOnlyWhenAsked() throws IOException {
		try (StubServer server = new StubServer()) {
			BoskMaintenanceTargetResource target = new BoskMaintenanceTargetResource(server.baseUrl());

			server.respond(200, "{\"id\":\"r1\",\"value\":\"v1\",\"revision\":\"1\"}", "\"1\"");
			ObserveResult.Present observed = assertInstanceOf(ObserveResult.Present.class,
				target.observe(CHILD, Optional.empty(), CacheControl.DEFAULT));
			assertEquals(new Observation("v1", REV_1, "\"1\""), observed.observation());
			assertNull(server.lastRequest().headers().getFirst("If-None-Match"));
			assertNull(server.lastRequest().headers().getFirst("Cache-Control"));

			server.respond(304, "", null);
			assertInstanceOf(ObserveResult.NotModified.class,
				target.observe(CHILD, Optional.of("\"1\""), CacheControl.NO_CACHE));
			assertEquals("\"1\"", server.lastRequest().headers().getFirst("If-None-Match"));
			assertEquals("no-cache", server.lastRequest().headers().getFirst("Cache-Control"));
		}
	}

	@Test
	void writesUsePreconditionsAndAcceptedMeansUnknown() throws IOException {
		try (StubServer server = new StubServer()) {
			BoskMaintenanceTargetResource target = new BoskMaintenanceTargetResource(server.baseUrl());
			Observation observed = new Observation("v1", REV_1, "\"1\"");

			server.respond(202, "", null);
			assertInstanceOf(WriteResult.Unknown.class, target.create(CHILD, "v1", REV_1));
			assertEquals("PUT", server.lastRequest().method());
			assertEquals("*", server.lastRequest().headers().getFirst("If-None-Match"));
			assertNull(server.lastRequest().headers().getFirst("If-Match"));

			server.respond(202, "", null);
			assertInstanceOf(WriteResult.Unknown.class, target.update(CHILD, observed, "v2", REV_2));
			assertEquals("PUT", server.lastRequest().method());
			assertEquals("\"1\"", server.lastRequest().headers().getFirst("If-Match"));
			assertNull(server.lastRequest().headers().getFirst("If-None-Match"));

			server.respond(202, "", null);
			assertInstanceOf(WriteResult.Unknown.class, target.delete(CHILD, observed));
			assertEquals("DELETE", server.lastRequest().method());
			assertEquals("\"1\"", server.lastRequest().headers().getFirst("If-Match"));
		}
	}

	private record RecordedRequest(String method, Headers headers, String body) {
	}

	private static final class StubServer implements AutoCloseable {
		private final HttpServer server;
		private final List<RecordedRequest> requests = new ArrayList<>();
		private final AtomicInteger status = new AtomicInteger(200);
		private final AtomicReference<String> responseBody = new AtomicReference<>("");
		private final AtomicReference<String> responseEtag = new AtomicReference<>(null);

		StubServer() throws IOException {
			server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/", exchange -> {
				String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				synchronized (requests) {
					requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestHeaders(), body));
				}
				if (responseEtag.get() != null) {
					exchange.getResponseHeaders().add("ETag", responseEtag.get());
				}
				int code = status.get();
				byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(code, code == 304 || bytes.length == 0 ? -1 : bytes.length);
				if (bytes.length > 0 && code != 304) {
					exchange.getResponseBody().write(bytes);
				}
				exchange.close();
			});
			server.start();
		}

		String baseUrl() {
			return "http://localhost:" + server.getAddress().getPort();
		}

		void respond(int code, String body, String etag) {
			status.set(code);
			responseBody.set(body);
			responseEtag.set(etag);
		}

		RecordedRequest lastRequest() {
			synchronized (requests) {
				return requests.getLast();
			}
		}

		@Override
		public void close() {
			server.stop(0);
		}
	}
}
