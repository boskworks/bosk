package works.bosk.example.control;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import works.bosk.Identifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PerChildWorkQueueTest {
	private final PerChildWorkQueue queue = new PerChildWorkQueue(100, 400);

	private static Identifier id(String value) {
		return Identifier.from(value);
	}

	@Test
	void repeatedEnqueuesOfOneChildCoalesce() {
		queue.enqueue(id("r1"));
		queue.enqueue(id("r1"));
		queue.enqueue(id("r1"));

		assertEquals(1, queue.queuedCount());
		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(0));
		assertEquals(0, queue.queuedCount());
		assertEquals(Optional.empty(), queue.takeNextChildDueBy(0));
	}

	@Test
	void dispatchIsFairAcrossChildren() {
		queue.enqueue(id("r1"));
		queue.enqueue(id("r2"));
		queue.enqueue(id("r3"));

		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(0));
		queue.enqueue(id("r1"));
		assertEquals(Optional.of(id("r2")), queue.takeNextChildDueBy(0));
		assertEquals(Optional.of(id("r3")), queue.takeNextChildDueBy(0));
		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(0));
	}

	@Test
	void backoffGatesTheChildEvenWhenAChangeRequeuesIt() {
		queue.enqueue(id("r1"));
		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(0));

		queue.recordFailure(id("r1"), 0);
		queue.enqueue(id("r1"));
		assertTrue(queue.isQueued(id("r1")));
		assertEquals(Optional.empty(), queue.takeNextChildDueBy(0), "a hook cannot bypass the child's backoff");
		assertEquals(Optional.empty(), queue.takeNextChildDueBy(99));
		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(100));
		assertFalse(queue.isQueued(id("r1")));
	}

	@Test
	void aBackedOffChildDoesNotBlockOtherChildren() {
		queue.enqueue(id("r1"));
		queue.recordFailure(id("r1"), 0);
		queue.enqueue(id("r2"));
		queue.enqueue(id("r1"));

		assertEquals(Optional.of(id("r2")), queue.takeNextChildDueBy(0));
		assertEquals(Optional.empty(), queue.takeNextChildDueBy(0));
		assertEquals(Optional.of(id("r1")), queue.takeNextChildDueBy(100));
	}
}
