package works.bosk;

/**
 * Cycles through indices from zero to {@code size - 1}.
 * Benchmarks subclass this so JMH can put one in each thread's state
 * via {@code @State(Scope.Thread)}.
 */
class BenchmarkCursor {
	private int next;

	int nextIndex(int size) {
		int result = next;
		next = (result + 1 == size) ? 0 : result + 1;
		return result;
	}
}
