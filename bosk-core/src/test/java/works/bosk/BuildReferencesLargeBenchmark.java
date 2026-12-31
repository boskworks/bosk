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
import works.bosk.annotations.ReferencePath;
import works.bosk.exceptions.InvalidTypeException;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;

/**
 * Measures {@code buildReferences} with a large interface whose declared paths
 * share many common prefixes.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(MICROSECONDS)
public class BuildReferencesLargeBenchmark {
	public record Leaf(String s0, String s1, String s2, String s3) implements StateTreeNode {}

	public record Group(Leaf a, Leaf b, Leaf c, Leaf d, Leaf e) implements StateTreeNode {}

	public record Store(Group g0, Group g1, Group g2, Group g3) implements StateTreeNode {}

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		Bosk<Store> bosk;

		@Setup(Level.Trial)
		public void setup() {
			bosk = new Bosk<>(
				"BuildReferencesLargeBenchmark",
				Store.class,
				_ -> initialStore(),
				BoskConfig.simple());
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public LargeRefs buildReferences(BenchmarkState state) throws InvalidTypeException {
		return state.bosk.buildReferences(LargeRefs.class);
	}

	/**
	 * A deliberately large interface of declared references whose paths share prefixes.
	 * It exercises many repeated prefix lookups in {@code buildReferences}.
	 */
	public interface LargeRefs {
		@ReferencePath("/g0/a/s0") Reference<String> g0_a_s0();
		@ReferencePath("/g0/a/s1") Reference<String> g0_a_s1();
		@ReferencePath("/g0/a/s2") Reference<String> g0_a_s2();
		@ReferencePath("/g0/a/s3") Reference<String> g0_a_s3();
		@ReferencePath("/g0/b/s0") Reference<String> g0_b_s0();
		@ReferencePath("/g0/b/s1") Reference<String> g0_b_s1();
		@ReferencePath("/g0/b/s2") Reference<String> g0_b_s2();
		@ReferencePath("/g0/b/s3") Reference<String> g0_b_s3();
		@ReferencePath("/g0/c/s0") Reference<String> g0_c_s0();
		@ReferencePath("/g0/c/s1") Reference<String> g0_c_s1();
		@ReferencePath("/g0/c/s2") Reference<String> g0_c_s2();
		@ReferencePath("/g0/c/s3") Reference<String> g0_c_s3();
		@ReferencePath("/g0/d/s0") Reference<String> g0_d_s0();
		@ReferencePath("/g0/d/s1") Reference<String> g0_d_s1();
		@ReferencePath("/g0/d/s2") Reference<String> g0_d_s2();
		@ReferencePath("/g0/d/s3") Reference<String> g0_d_s3();
		@ReferencePath("/g0/e/s0") Reference<String> g0_e_s0();
		@ReferencePath("/g0/e/s1") Reference<String> g0_e_s1();
		@ReferencePath("/g0/e/s2") Reference<String> g0_e_s2();
		@ReferencePath("/g0/e/s3") Reference<String> g0_e_s3();
		@ReferencePath("/g1/a/s0") Reference<String> g1_a_s0();
		@ReferencePath("/g1/a/s1") Reference<String> g1_a_s1();
		@ReferencePath("/g1/a/s2") Reference<String> g1_a_s2();
		@ReferencePath("/g1/a/s3") Reference<String> g1_a_s3();
		@ReferencePath("/g1/b/s0") Reference<String> g1_b_s0();
		@ReferencePath("/g1/b/s1") Reference<String> g1_b_s1();
		@ReferencePath("/g1/b/s2") Reference<String> g1_b_s2();
		@ReferencePath("/g1/b/s3") Reference<String> g1_b_s3();
		@ReferencePath("/g1/c/s0") Reference<String> g1_c_s0();
		@ReferencePath("/g1/c/s1") Reference<String> g1_c_s1();
		@ReferencePath("/g1/c/s2") Reference<String> g1_c_s2();
		@ReferencePath("/g1/c/s3") Reference<String> g1_c_s3();
		@ReferencePath("/g1/d/s0") Reference<String> g1_d_s0();
		@ReferencePath("/g1/d/s1") Reference<String> g1_d_s1();
		@ReferencePath("/g1/d/s2") Reference<String> g1_d_s2();
		@ReferencePath("/g1/d/s3") Reference<String> g1_d_s3();
		@ReferencePath("/g1/e/s0") Reference<String> g1_e_s0();
		@ReferencePath("/g1/e/s1") Reference<String> g1_e_s1();
		@ReferencePath("/g1/e/s2") Reference<String> g1_e_s2();
		@ReferencePath("/g1/e/s3") Reference<String> g1_e_s3();
		@ReferencePath("/g2/a/s0") Reference<String> g2_a_s0();
		@ReferencePath("/g2/a/s1") Reference<String> g2_a_s1();
		@ReferencePath("/g2/a/s2") Reference<String> g2_a_s2();
		@ReferencePath("/g2/a/s3") Reference<String> g2_a_s3();
		@ReferencePath("/g2/b/s0") Reference<String> g2_b_s0();
		@ReferencePath("/g2/b/s1") Reference<String> g2_b_s1();
		@ReferencePath("/g2/b/s2") Reference<String> g2_b_s2();
		@ReferencePath("/g2/b/s3") Reference<String> g2_b_s3();
		@ReferencePath("/g2/c/s0") Reference<String> g2_c_s0();
		@ReferencePath("/g2/c/s1") Reference<String> g2_c_s1();
		@ReferencePath("/g2/c/s2") Reference<String> g2_c_s2();
		@ReferencePath("/g2/c/s3") Reference<String> g2_c_s3();
		@ReferencePath("/g2/d/s0") Reference<String> g2_d_s0();
		@ReferencePath("/g2/d/s1") Reference<String> g2_d_s1();
		@ReferencePath("/g2/d/s2") Reference<String> g2_d_s2();
		@ReferencePath("/g2/d/s3") Reference<String> g2_d_s3();
		@ReferencePath("/g2/e/s0") Reference<String> g2_e_s0();
		@ReferencePath("/g2/e/s1") Reference<String> g2_e_s1();
		@ReferencePath("/g2/e/s2") Reference<String> g2_e_s2();
		@ReferencePath("/g2/e/s3") Reference<String> g2_e_s3();
		@ReferencePath("/g3/a/s0") Reference<String> g3_a_s0();
		@ReferencePath("/g3/a/s1") Reference<String> g3_a_s1();
		@ReferencePath("/g3/a/s2") Reference<String> g3_a_s2();
		@ReferencePath("/g3/a/s3") Reference<String> g3_a_s3();
		@ReferencePath("/g3/b/s0") Reference<String> g3_b_s0();
		@ReferencePath("/g3/b/s1") Reference<String> g3_b_s1();
		@ReferencePath("/g3/b/s2") Reference<String> g3_b_s2();
		@ReferencePath("/g3/b/s3") Reference<String> g3_b_s3();
		@ReferencePath("/g3/c/s0") Reference<String> g3_c_s0();
		@ReferencePath("/g3/c/s1") Reference<String> g3_c_s1();
		@ReferencePath("/g3/c/s2") Reference<String> g3_c_s2();
		@ReferencePath("/g3/c/s3") Reference<String> g3_c_s3();
		@ReferencePath("/g3/d/s0") Reference<String> g3_d_s0();
		@ReferencePath("/g3/d/s1") Reference<String> g3_d_s1();
		@ReferencePath("/g3/d/s2") Reference<String> g3_d_s2();
		@ReferencePath("/g3/d/s3") Reference<String> g3_d_s3();
		@ReferencePath("/g3/e/s0") Reference<String> g3_e_s0();
		@ReferencePath("/g3/e/s1") Reference<String> g3_e_s1();
		@ReferencePath("/g3/e/s2") Reference<String> g3_e_s2();
		@ReferencePath("/g3/e/s3") Reference<String> g3_e_s3();
	}

	/**
	 * Builds the fixed state tree addressed by {@link LargeRefs}: four groups of five leaves,
	 * each leaf with four fields. The repeated values mirror the repeated path names so the
	 * benchmark data is regular and every declared reference resolves.
	 */
	private static Store initialStore() {
		return new Store(
			new Group(
				new Leaf("v0a0", "v0a1", "v0a2", "v0a3"),
				new Leaf("v0b0", "v0b1", "v0b2", "v0b3"),
				new Leaf("v0c0", "v0c1", "v0c2", "v0c3"),
				new Leaf("v0d0", "v0d1", "v0d2", "v0d3"),
				new Leaf("v0e0", "v0e1", "v0e2", "v0e3")
			),
			new Group(
				new Leaf("v1a0", "v1a1", "v1a2", "v1a3"),
				new Leaf("v1b0", "v1b1", "v1b2", "v1b3"),
				new Leaf("v1c0", "v1c1", "v1c2", "v1c3"),
				new Leaf("v1d0", "v1d1", "v1d2", "v1d3"),
				new Leaf("v1e0", "v1e1", "v1e2", "v1e3")
			),
			new Group(
				new Leaf("v2a0", "v2a1", "v2a2", "v2a3"),
				new Leaf("v2b0", "v2b1", "v2b2", "v2b3"),
				new Leaf("v2c0", "v2c1", "v2c2", "v2c3"),
				new Leaf("v2d0", "v2d1", "v2d2", "v2d3"),
				new Leaf("v2e0", "v2e1", "v2e2", "v2e3")
			),
			new Group(
				new Leaf("v3a0", "v3a1", "v3a2", "v3a3"),
				new Leaf("v3b0", "v3b1", "v3b2", "v3b3"),
				new Leaf("v3c0", "v3c1", "v3c2", "v3c3"),
				new Leaf("v3d0", "v3d1", "v3d2", "v3d3"),
				new Leaf("v3e0", "v3e1", "v3e2", "v3e3")
			)
		);
	}
}
