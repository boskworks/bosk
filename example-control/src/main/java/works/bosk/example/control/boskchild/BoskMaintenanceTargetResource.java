package works.bosk.example.control.boskchild;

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
 * Drives a Bosk child service through its maintenance API.
 *
 * <p>
 * Identity is the node path under {@code /children}, so the controller chooses it. The child's node
 * carries a {@code revision} field that the maintenance API exposes as a strong ETag and evaluates
 * in {@code If-Match} and {@code If-None-Match: *} preconditions. The maintenance API answers
 * {@code 202 Accepted} whether or not a write applied, so every accepted write is {@code UNKNOWN}:
 * the controller must confirm through the next observation.
 */
public final class BoskMaintenanceTargetResource implements TargetResource {
	private static final String CHILDREN_PATH = "/children/";

	private final String baseUrl;
	private final String maintenancePath;
	private final HttpClient httpClient;
	private final ObjectMapper mapper = JsonMapper.builder().build();

	public BoskMaintenanceTargetResource(String baseUrl) {
		this(baseUrl, "/bosk/state");
	}

	public BoskMaintenanceTargetResource(String baseUrl, String maintenancePath) {
		this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
		this.maintenancePath = maintenancePath.endsWith("/")
			? maintenancePath.substring(0, maintenancePath.length() - 1)
			: maintenancePath;
		this.httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(5))
			.build();
	}

	@Override
	public ObserveResult observe(Identifier id, Optional<String> knownEtag, CacheControl cacheControl) throws IOException {
		HttpRequest.Builder request = HttpRequest.newBuilder(nodeUri(id))
			.header("Accept", "application/json")
			.GET();
		knownEtag.ifPresent(etag -> request.header("If-None-Match", etag));
		if (cacheControl == CacheControl.NO_CACHE) {
			request.header("Cache-Control", "no-cache");
		}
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
		HttpRequest request = HttpRequest.newBuilder(nodeUri(id))
			.header("Content-Type", "application/json")
			.header("Accept", "application/json")
			.header("If-None-Match", "*")
			.PUT(HttpRequest.BodyPublishers.ofString(body(id, value, revision)))
			.build();
		return write(request);
	}

	@Override
	public WriteResult update(Identifier id, Observation observed, String value, Identifier revision) {
		HttpRequest request = HttpRequest.newBuilder(nodeUri(id))
			.header("Content-Type", "application/json")
			.header("Accept", "application/json")
			.header("If-Match", observed.etag())
			.PUT(HttpRequest.BodyPublishers.ofString(body(id, value, revision)))
			.build();
		return write(request);
	}

	@Override
	public WriteResult delete(Identifier id, Observation observed) {
		HttpRequest request = HttpRequest.newBuilder(nodeUri(id))
			.header("Accept", "application/json")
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
			case 202 -> WriteResult.unknown();
			case 200, 201, 204 -> WriteResult.applied(etagOf(response));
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
		String etag = etagOf(response)
			.orElseThrow(() -> new IOException("Child response has no ETag"));
		return new Observation(value, Identifier.from(revisionNode.asString()), etag);
	}

	private static Optional<String> etagOf(HttpResponse<?> response) {
		return response.headers().firstValue("ETag");
	}

	private String body(Identifier id, String value, Identifier revision) {
		// Serialize the identifiers as their string values, matching the maintenance API's JSON
		// representation of Identifier fields.
		return mapper.writeValueAsString(Map.of(
			"id", id.toString(),
			"value", value,
			"revision", revision.toString()
		));
	}

	private URI nodeUri(Identifier id) {
		String encoded = URLEncoder.encode(id.toString(), StandardCharsets.UTF_8).replace("+", "%20");
		return URI.create(baseUrl + maintenancePath + CHILDREN_PATH + encoded);
	}
}
