package works.bosk;

import java.util.LinkedHashMap;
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
import org.pcollections.OrderedPMap;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.libtesting.ReadLatencyWorkload;
import works.bosk.libtesting.ReadLatencyWorkload.Entry;
import works.bosk.libtesting.ReadLatencyWorkload.Store;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;
import static works.bosk.libtesting.ReadLatencyWorkload.INITIAL_SIZE;
import static works.bosk.libtesting.ReadLatencyWorkload.ZIPFIAN_EXPONENT;
import static works.bosk.libtesting.ReadLatencyWorkload.initialEntries;
import static works.bosk.libtesting.ReadLatencyWorkload.key;
import static works.bosk.libtesting.ReadLatencyWorkload.shuffledOrder;
import static works.bosk.libtesting.ReadLatencyWorkload.zipfianOrder;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Measures in-memory latency for a key-value lookup like a Redis GET.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(MICROSECONDS)
public class InMemoryReadLatencyBenchmark {

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		private Bosk<Store> bosk;
		private RootReference<Store> rootRef;
		private Reference<Catalog<Entry>> entriesRef;
		private Reference<Entry> fixedEntryRef;
		private Reference<Entry> anyEntryRef;
		private Identifier[] keys;
		private int[] uniformOrder;
		private int[] zipfianOrder;
		private LinkedHashMap<Identifier, Entry> map;
		private OrderedPMap<Identifier, Entry> orderedMap;

		@Setup(Level.Trial)
		public void setup() throws InvalidTypeException {
			Catalog<Entry> entries = initialEntries();
			LinkedHashMap<Identifier, Entry> map = new LinkedHashMap<>(INITIAL_SIZE);
			entries.forEach(e -> map.put(e.id(), e));
			this.bosk = new Bosk<>(
				boskName(),
				Store.class,
				_-> new Store(entries),
				BoskConfig.simple());
			this.rootRef = bosk.rootReference();
			this.entriesRef = rootRef.thenCatalog(Entry.class, "entries");
			this.fixedEntryRef = rootRef.then(Entry.class, "entries", key(0));
			this.anyEntryRef = rootRef.then(Entry.class, Path.fromParameterized("/entries/-entry-"));
			this.keys = entries.ids().toArray(Identifier[]::new);
			this.uniformOrder = shuffledOrder(INITIAL_SIZE);
			this.zipfianOrder = zipfianOrder(INITIAL_SIZE, ZIPFIAN_EXPONENT);
			this.map = map;
			this.orderedMap = OrderedPMap.from(map);
		}
	}

	// JMH requires @State on the concrete class; the shared cursor supplies the behavior.
	@State(Scope.Thread)
	public static class Cursor extends ReadLatencyWorkload.Cursor {}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object rootRefCatalogGet_uniform(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.uniformOrder);
		try (var _ = state.bosk.readSession()) {
			return state.rootRef.value().entries().get(state.keys[i]);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object rootRefCatalogGet_zipfian(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.zipfianOrder);
		try (var _ = state.bosk.readSession()) {
			return state.rootRef.value().entries().get(state.keys[i]);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object catalogRefGet_uniform(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.uniformOrder);
		try (var _ = state.bosk.readSession()) {
			return state.entriesRef.value().get(state.keys[i]);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object catalogRefGet_zipfian(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.zipfianOrder);
		try (var _ = state.bosk.readSession()) {
			return state.entriesRef.value().get(state.keys[i]);
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object fixedEntryRef_value(BenchmarkState state) {
		try (var _ = state.bosk.readSession()) {
			return state.fixedEntryRef.value();
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object anyEntryRef_boundKey_uniform(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.uniformOrder);
		try (var _ = state.bosk.readSession()) {
			return state.anyEntryRef.boundTo(state.keys[i]).value();
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object anyEntryRef_boundKey_zipfian(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.zipfianOrder);
		try (var _ = state.bosk.readSession()) {
			return state.anyEntryRef.boundTo(state.keys[i]).value();
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object linkedHashMapBaseline_uniform(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.uniformOrder);
		return state.map.get(state.keys[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object linkedHashMapBaseline_zipfian(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.zipfianOrder);
		return state.map.get(state.keys[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object orderedPMapBaseline_uniform(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.uniformOrder);
		return state.orderedMap.get(state.keys[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Object orderedPMapBaseline_zipfian(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(state.zipfianOrder);
		return state.orderedMap.get(state.keys[i]);
	}

}
