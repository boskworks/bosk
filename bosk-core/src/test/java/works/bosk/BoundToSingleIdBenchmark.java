package works.bosk;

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
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.libtesting.AbstractBoskTest;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;
import static works.bosk.BoskConfig.simpleDriver;

/**
 * Compares binding one identifier with the single-identifier overload and the varargs overload.
 * Each operation cycles through distinct template path instances and identifiers
 * so that binding work is not loop-invariant across benchmark iterations,
 * even though the template paths all have the same value.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(NANOSECONDS)
public class BoundToSingleIdBenchmark extends AbstractBoskTest {

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		private Reference<TestChild>[] templateRefs;
		private Path[] templatePaths;
		private Identifier[] parentIds;

		@Setup(Level.Trial)
		@SuppressWarnings({"unchecked", "rawtypes"})
		public void setup() throws InvalidTypeException {
			Bosk<TestRoot> bosk = setUpBosk(simpleDriver());
			templateRefs = new Reference[TEMPLATE_COUNT];
			templatePaths = new Path[TEMPLATE_COUNT];
			parentIds = new Identifier[TEMPLATE_COUNT];
			for (int i = 0; i < TEMPLATE_COUNT; i++) {
				templatePaths[i] = Path.fromParameterized("/entities/-entity-/children/-child-");
				templateRefs[i] = bosk.rootReference().then(TestChild.class, templatePaths[i]);
				parentIds[i] = Identifier.from("parent" + i);
			}
		}
	}

	// JMH requires @State on the concrete class; the shared cursor supplies the behavior.
	@State(Scope.Thread)
	public static class Cursor extends BenchmarkCursor {}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Reference<TestChild> reference_singleId(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(TEMPLATE_COUNT);
		return state.templateRefs[i].boundTo(state.parentIds[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Reference<TestChild> reference_varargsSingleId(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(TEMPLATE_COUNT);
		// Passing an array explicitly selects the varargs overload.
		return state.templateRefs[i].boundTo(new Identifier[]{state.parentIds[i]});
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Path path_singleId(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(TEMPLATE_COUNT);
		return state.templatePaths[i].boundTo(state.parentIds[i]);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Path path_varargsSingleId(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(TEMPLATE_COUNT);
		// Passing an array explicitly selects the varargs overload.
		return state.templatePaths[i].boundTo(new Identifier[]{state.parentIds[i]});
	}

	private static final int TEMPLATE_COUNT = 16;
}
