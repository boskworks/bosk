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

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;

/**
 * Measures the costs of constructing, hashing, and comparing paths.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(NANOSECONDS)
public class PathConstructionBenchmark {

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		private Path pathA;
		private Path pathB;
		private Path differentPath;
		private Path parameterizedPath;
		private BindingEnvironment bindings;

		@Setup(Level.Trial)
		public void setup() {
			pathA = Path.from("/entities/parent/children/child1/string");
			pathB = Path.from("/entities/parent/children/child1/string");
			differentPath = Path.from("/entities/parent/children/child1/id");
			parameterizedPath = Path.fromParameterized("/entities/-entity-");
			bindings = BindingEnvironment.singleton("entity", Identifier.from("parent"));
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Path from() {
		return Path.from("/entities/parent/children/child1/string");
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public Path boundBy(BenchmarkState state) {
		return state.parameterizedPath.boundBy(state.bindings);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public boolean equalsEqualPaths(BenchmarkState state) {
		return state.pathA.equals(state.pathB);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public boolean equalsDifferentPaths(BenchmarkState state) {
		return state.pathA.equals(state.differentPath);
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public int hashCode(BenchmarkState state) {
		return state.pathA.hashCode();
	}
}
