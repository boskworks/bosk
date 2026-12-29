package works.bosk.example.control.sdr;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import works.bosk.Identifier;
import works.bosk.example.control.CacheControl;
import works.bosk.example.control.ObserveResult;
import works.bosk.example.control.TargetResource;
import works.bosk.example.control.WriteResult;
import works.bosk.example.control.state.Observation;

/**
 * Drives a child service through its Spring Data REST repository of {@link ControlRecord}s.
 *
 * <p>
 * Status mapping:
 * <ul>
 *     <li>{@code GET}: 200 is present, 304 is not modified, 404 is absent.</li>
 *     <li>Successful writes (200, 201, 204) are {@code APPLIED}; the response entity tag is
 *     captured if present.</li>
 *     <li>412 and 409 are {@code NOT_APPLIED}.</li>
 *     <li>202, transport failures, and anything else are {@code UNKNOWN}.</li>
 * </ul>
 */
public final class SdrTargetResource implements TargetResource {
	private static final String REPOSITORY_PATH = "/controlRecords/";

	private final String baseUrl;
	private final HttpClient httpClient;
	private final ObjectMapper mapper = JsonMapper.builder().build();

	public SdrTargetResource(String baseUrl) {
		this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
		this.httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(5))
			.build();
	}

	@Override
	public ObserveResult observe(Identifier id, Optional<String> knownEtag, CacheControl cacheControl) throws IOException {
		// Spring Data REST has no flush concept; the cache-control requirement is a no-op here.
		HttpRequest.Builder request = HttpRequest.newBuilder(itemUri(id))
			.header("Accept", "application/hal+json")
			.GET();
		knownEtag.ifPresent(etag -> request.header("If-None-Match", etag));
		HttpResponse<String> response = send(request.build());
		return switch (response.statusCode()) {
			case 200 -> new ObserveResult.Present(parseObserved(response));
			case 304 -> new ObserveResult.NotModified();
			case 404 -> new ObserveResult.Absent();
			default -> throw new IOException("Unexpected GET status " + response.statusCode() + " for " + id);
		};
	}

	@Override
	public WriteResult create(Identifier id, String value, Identifier revision) {
		// RFC 9110 defines If-None-Match: * on PUT as create-only-if-absent. We send it
		// unconditionally by default; a target that evaluates it returns 412 if the item already
		// exists. Spring Data REST currently ignores If-None-Match on PUT, so under SDR a create
		// race is not fenced at the target and the controller's loop repairs it.
		HttpRequest request = HttpRequest.newBuilder(itemUri(id))
			.header("Content-Type", "application/json")
			.header("Accept", "application/hal+json")
			.header("If-None-Match", "*")
			.PUT(HttpRequest.BodyPublishers.ofString(body(revision, value)))
			.build();
		return write(request);
	}

	@Override
	public WriteResult update(Identifier id, Observation observed, String value, Identifier revision) {
		HttpRequest request = HttpRequest.newBuilder(itemUri(id))
			.header("Content-Type", "application/json")
			.header("Accept", "application/hal+json")
			.header("If-Match", observed.etag())
			.PUT(HttpRequest.BodyPublishers.ofString(body(revision, value)))
			.build();
		return write(request);
	}

	@Override
	public WriteResult delete(Identifier id, Observation observed) {
		HttpRequest request = HttpRequest.newBuilder(itemUri(id))
			.header("Accept", "application/hal+json")
			.header("If-Match", observed.etag())
			.DELETE()
			.build();
		return write(request);
	}

	private WriteResult write(HttpRequest request) {
		HttpResponse<String> response;
		try {
			response = send(request);
		} catch (IOException e) {
			return WriteResult.unknown();
		}
		return switch (response.statusCode()) {
			case 200, 201, 204 -> WriteResult.applied(etagOf(response));
			case 202 -> WriteResult.unknown();
			case 404 -> request.method().equals("DELETE") ? WriteResult.applied(Optional.empty()) : WriteResult.unknown();
			case 412, 409 -> WriteResult.notApplied();
			default -> WriteResult.unknown();
		};
	}

	private HttpResponse<String> send(HttpRequest request) throws IOException {
		try {
			return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while calling the child", e);
		}
	}

	private Observation parseObserved(HttpResponse<String> response) throws IOException {
		JsonNode tree = mapper.readTree(response.body());
		JsonNode valueNode = tree.get("value");
		String value = valueNode == null || valueNode.isNull() ? null : valueNode.asString();
		JsonNode revisionNode = tree.get("revision");
		if (revisionNode == null || revisionNode.isNull()) {
			throw new IOException("Child response has no revision");
		}
		return new Observation(value, Identifier.from(revisionNode.asString()), etagOf(response)
			.orElseThrow(() -> new IOException("Child response has no ETag")));
	}

	private static Optional<String> etagOf(HttpResponse<?> response) {
		return response.headers().firstValue("ETag");
	}

	private String body(Identifier revision, String value) {
		return mapper.writeValueAsString(Map.of(
			"revision", revision.toString(),
			"value", value
		));
	}

	private URI itemUri(Identifier id) {
		String encoded = URLEncoder.encode(id.toString(), StandardCharsets.UTF_8).replace("+", "%20");
		return URI.create(baseUrl + REPOSITORY_PATH + encoded);
	}
}
