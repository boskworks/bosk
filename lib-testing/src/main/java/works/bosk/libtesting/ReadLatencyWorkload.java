package works.bosk.libtesting;

import java.util.Random;
import java.util.stream.IntStream;
import works.bosk.Catalog;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.StateTreeNode;

import static java.util.Arrays.binarySearch;

/**
 * Shared workload definitions for the read latency benchmarks.
 */
public final class ReadLatencyWorkload {
	/**
	 * Number of key-value entries in the benchmark state tree.
	 */
	public static final int INITIAL_SIZE = 100_000;

	/**
	 * Exponent used by the Zipfian key access workload.
	 */
	public static final double ZIPFIAN_EXPONENT = 0.99;

	/**
	 * Value stored for every benchmark entry.
	 */
	public static final String VALUE = "value-0123456789abcdef0123456789abcdef";

	private ReadLatencyWorkload() {}

	/**
	 * @return a permutation of {@code 0..size-1} for uniform key access
	 */
	public static int[] shuffledOrder(int size) {
		int[] order = new int[size];
		for (int i = 0; i < size; i++) {
			order[i] = i;
		}
		Random random = new Random(RANDOM_SEED);
		for (int i = size - 1; i > 0; i--) {
			int j = random.nextInt(i + 1);
			int temp = order[i];
			order[i] = order[j];
			order[j] = temp;
		}
		return order;
	}

	/**
	 * @return {@code size} samples drawn with replacement from a Zipfian distribution of ranks
	 */
	public static int[] zipfianOrder(int size, double exponent) {
		double[] cumulative = new double[size];
		double total = 0;
		for (int i = 0; i < size; i++) {
			total += 1.0 / Math.pow(i + 1, exponent);
			cumulative[i] = total;
		}
		int[] order = new int[size];
		Random random = new Random(RANDOM_SEED);
		for (int i = 0; i < size; i++) {
			int rank = binarySearch(cumulative, random.nextDouble() * total);
			if (rank < 0) {
				rank = -rank - 1;
			}
			order[i] = rank;
		}
		return order;
	}

	/**
	 * @return the catalog containing entries {@link #key(int) key(0)}
	 * through {@code key(INITIAL_SIZE - 1)}
	 */
	public static Catalog<Entry> initialEntries() {
		return Catalog.of(IntStream.range(0, INITIAL_SIZE).mapToObj(i ->
			new Entry(Identifier.from(key(i)), VALUE)));
	}

	/**
	 * @return the identifier string for the entry at the given index
	 */
	public static String key(int index) {
		return "key-" + index;
	}

	/**
	 * Root node containing the benchmark entries.
	 */
	public record Store(Catalog<Entry> entries) implements StateTreeNode {}

	/**
	 * Entry stored in the benchmark catalog.
	 */
	public record Entry(Identifier id, String value) implements Entity {}

	/**
	 * A cursor over an access order.
	 * The benchmarks subclass this so JMH can put one in each thread's state
	 * via {@code @State(Scope.Thread)}.
	 */
	public static class Cursor {
		private int next;

		/**
		 * @return the next key index in {@code order}, wrapping back to the start
		 */
		public int nextIndex(int[] order) {
			int position = next;
			next = (position + 1 == order.length) ? 0 : position + 1;
			return order[position];
		}
	}

	// Fixed so every fork gets the same access order.
	private static final long RANDOM_SEED = 12345;
}
