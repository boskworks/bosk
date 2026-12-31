package works.bosk.jackson;

import java.util.stream.IntStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.Path;
import works.bosk.StateTreeNode;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;

/**
 * Measures JSON round trips and deserialization of a state tree, including the
 * deserialization scopes that build a {@link Path} for each node and field.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(MICROSECONDS)
public class JacksonDeserializationBenchmark {
	static final int ENTRY_COUNT = 256;

	public record Entry(Identifier id, String value) implements Entity {}

	public record Store(Catalog<Entry> entries) implements StateTreeNode {}

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		JacksonSerializer serializer;
		ObjectMapper mapper;
		Store store;
		String json;

		@Setup(Level.Trial)
		public void setup() {
			store = new Store(Catalog.of(IntStream.range(0, ENTRY_COUNT)
				.mapToObj(i -> new Entry(Identifier.from("key-" + i), "value-" + i))));
			Bosk<Store> bosk = new Bosk<>(
				"JacksonDeserializationBenchmark",
				Store.class,
				_ -> store,
				BoskConfig.simple());
			serializer = new JacksonSerializer();
			mapper = JsonMapper.builder()
				.addModule(serializer.moduleFor(bosk))
				.build();
			json = mapper.writeValueAsString(store);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Store roundTrip(BenchmarkState state) {
		String serialized = state.mapper.writeValueAsString(state.store);
		try (var _ = state.serializer.newDeserializationScope(Path.empty())) {
			return state.mapper.readerFor(Store.class).readValue(serialized);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Store deserialize(BenchmarkState state) {
		try (var _ = state.serializer.newDeserializationScope(Path.empty())) {
			return state.mapper.readerFor(Store.class).readValue(state.json);
		}
	}
}
