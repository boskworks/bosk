package works.bosk.libtesting;

import java.util.Arrays;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import works.bosk.Identifier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.libtesting.ReadLatencyWorkload.Cursor;
import static works.bosk.libtesting.ReadLatencyWorkload.INITIAL_SIZE;
import static works.bosk.libtesting.ReadLatencyWorkload.VALUE;
import static works.bosk.libtesting.ReadLatencyWorkload.ZIPFIAN_EXPONENT;
import static works.bosk.libtesting.ReadLatencyWorkload.initialEntries;
import static works.bosk.libtesting.ReadLatencyWorkload.key;
import static works.bosk.libtesting.ReadLatencyWorkload.shuffledOrder;
import static works.bosk.libtesting.ReadLatencyWorkload.zipfianOrder;

class ReadLatencyWorkloadTest {
	@Test
	void initialEntries_containsExpectedKeysAndValues() {
		var entries = initialEntries();
		assertEquals(INITIAL_SIZE, entries.ids().size());
		assertEquals("key-0", key(0));
		assertEquals(VALUE, entries.get(Identifier.from(key(0))).value());
		String lastKey = key(INITIAL_SIZE - 1);
		assertEquals(VALUE, entries.get(Identifier.from(lastKey)).value());
	}

	@Test
	void shuffledOrder_isPermutation() {
		int[] order = shuffledOrder(100);
		int[] expected = IntStream.range(0, order.length).toArray();
		int[] sorted = Arrays.stream(order).sorted().toArray();
		assertArrayEquals(expected, sorted);
	}

	@Test
	void zipfianOrder_isSkewedInRange() {
		int size = 1000;
		int[] order = zipfianOrder(size, ZIPFIAN_EXPONENT);
		int firstRankCount = 0;
		int lastRankCount = 0;
		for (int rank : order) {
			assertTrue(rank >= 0 && rank < size, "Rank must be between 0 and " + (size - 1));
			if (rank == 0) {
				firstRankCount++;
			} else if (rank == size - 1) {
				lastRankCount++;
			}
		}
		assertTrue(firstRankCount > lastRankCount,
			"Rank 0 must appear more often than rank " + (size - 1));
	}

	@Test
	void cursor_nextIndexWraps() {
		int[] order = {3, 1, 4};
		Cursor cursor = new Cursor();
		assertEquals(3, cursor.nextIndex(order));
		assertEquals(1, cursor.nextIndex(order));
		assertEquals(4, cursor.nextIndex(order));
		assertEquals(3, cursor.nextIndex(order));
	}
}
