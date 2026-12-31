package works.bosk.spring.boot;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Identifier;
import works.bosk.Path;
import works.bosk.Reference;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.jackson.JacksonSerializer;
import works.bosk.libtesting.ReadLatencyWorkload;
import works.bosk.libtesting.ReadLatencyWorkload.Entry;
import works.bosk.libtesting.ReadLatencyWorkload.Store;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;
import static works.bosk.libtesting.ReadLatencyWorkload.INITIAL_SIZE;
import static works.bosk.libtesting.ReadLatencyWorkload.VALUE;
import static works.bosk.libtesting.ReadLatencyWorkload.ZIPFIAN_EXPONENT;
import static works.bosk.libtesting.ReadLatencyWorkload.initialEntries;
import static works.bosk.libtesting.ReadLatencyWorkload.key;
import static works.bosk.libtesting.ReadLatencyWorkload.shuffledOrder;
import static works.bosk.libtesting.ReadLatencyWorkload.zipfianOrder;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Measures end-to-end latency of a purpose-built key lookup endpoint
 * that binds a single parameterized entry reference per request.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(MICROSECONDS)
public class LookupEndpointReadLatencyBenchmark {

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		private ConfigurableApplicationContext context;
		private HttpClient client;
		private HttpRequest[] requestsByKey;
		private int[] uniformOrder;
		private int[] zipfianOrder;

		@Setup(Level.Trial)
		public void setup() throws IOException, InterruptedException {
			context = new SpringApplicationBuilder(BenchmarkConfig.class)
				.web(WebApplicationType.SERVLET)
				.properties(
					"server.port=0",
					"spring.main.banner-mode=off",
					"logging.level.root=WARN"
				)
				.run();
			int port = ((WebServerApplicationContext) context).getWebServer().getPort();
			String baseUrl = "http://localhost:" + port + "/lookup/";
			requestsByKey = new HttpRequest[INITIAL_SIZE];
			for (int i = 0; i < INITIAL_SIZE; i++) {
				requestsByKey[i] = HttpRequest.newBuilder(URI.create(baseUrl + key(i)))
					.header("Authorization", TOKEN)
					.GET()
					.build();
			}
			uniformOrder = shuffledOrder(INITIAL_SIZE);
			zipfianOrder = zipfianOrder(INITIAL_SIZE, ZIPFIAN_EXPONENT);
			client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_1_1)
				.connectTimeout(Duration.ofSeconds(5))
				.build();
			HttpResponse<String> response = client.send(requestsByKey[0], HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200 || !response.body().contains(VALUE)) {
				throw new AssertionError("Expected status 200 with a body containing " + VALUE + " but got " + response.statusCode() + " " + response.body());
			}
		}

		@TearDown(Level.Trial)
		public void tearDown() {
			context.close();
		}
	}

	// JMH requires @State on the concrete class; the shared cursor supplies the behavior.
	@State(Scope.Thread)
	public static class Cursor extends ReadLatencyWorkload.Cursor {}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public String anyEntryRef_boundKey_uniform(BenchmarkState state, Cursor cursor) throws IOException, InterruptedException {
		int i = cursor.nextIndex(state.uniformOrder);
		return getEntry(state, state.requestsByKey[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public String anyEntryRef_boundKey_zipfian(BenchmarkState state, Cursor cursor) throws IOException, InterruptedException {
		int i = cursor.nextIndex(state.zipfianOrder);
		return getEntry(state, state.requestsByKey[i]);
	}

	private static String getEntry(BenchmarkState state, HttpRequest request) throws IOException, InterruptedException {
		HttpResponse<String> response = state.client.send(request, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() != 200) {
			throw new AssertionError("Expected status 200 but got " + response.statusCode() + ": " + response.body());
		}
		return response.body();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration(exclude = UserDetailsServiceAutoConfiguration.class)
	static class BenchmarkConfig {
		@Bean
		Bosk<Store> bosk() {
			return new Bosk<>(
				boskName("LookupEndpointReadLatencyBenchmark"),
				Store.class,
				_ -> new Store(initialEntries()),
				BoskConfig.simple());
		}

		@Bean
		ObjectMapper objectMapper(Bosk<Store> bosk, JacksonSerializer jacksonSerializer) {
			return JsonMapper.builder()
				.addModule(jacksonSerializer.moduleFor(bosk))
				.build();
		}

		@Bean
		LookupEndpoint lookupEndpoint(Bosk<Store> bosk) throws InvalidTypeException {
			return new LookupEndpoint(bosk);
		}

		@Bean
		SecurityFilterChain securityFilterChain(HttpSecurity http, TokenAuthenticationFilter tokenAuthenticationFilter) throws Exception {
			http
				.authorizeHttpRequests(auth -> auth
					.requestMatchers("/lookup/**").hasAuthority("bosk:state")
					.anyRequest().permitAll())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.addFilterBefore(tokenAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
			return http.build();
		}

		@Bean
		TokenAuthenticationFilter tokenAuthenticationFilter() {
			return new TokenAuthenticationFilter();
		}

	}

	@RestController
	static class LookupEndpoint {
		private final Reference<Entry> anyEntry;

		LookupEndpoint(Bosk<Store> bosk) throws InvalidTypeException {
			this.anyEntry = bosk.rootReference().then(Entry.class, Path.fromParameterized("/entries/-entry-"));
		}

		@GetMapping("/lookup/{key}")
		Entry getEntry(@PathVariable("key") String key) {
			return anyEntry.boundTo(Identifier.from(key)).value();
		}
	}

	static final class TokenAuthenticationFilter extends OncePerRequestFilter {
		@Override
		protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
			if (TOKEN.equals(request.getHeader("Authorization"))) {
				var authentication = UsernamePasswordAuthenticationToken.authenticated(
					"benchmark",
					null,
					List.of(new SimpleGrantedAuthority("bosk:state")));
				SecurityContextHolder.getContext().setAuthentication(authentication);
			}
			filterChain.doFilter(request, response);
		}
	}

	static final String TOKEN = "Bearer benchmark";
}
