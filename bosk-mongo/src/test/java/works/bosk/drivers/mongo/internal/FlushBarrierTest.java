package works.bosk.drivers.mongo.internal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.FlushFailureException;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.FlushBarrier.Frontier;

class FlushBarrierTest {
	private static final Duration SHORT_TIMEOUT = Duration.ofMillis(10);
	private static final Duration LONG_TIMEOUT = Duration.ofMillis(500);

	private static BsonTimestamp ts(int seconds) {
		return new BsonTimestamp(seconds, 0);
	}

	private static BsonString writeId(String suffix) {
		return new BsonString("last:" + suffix);
	}

	private static Frontier at(int seconds) {
		return new Frontier(ts(seconds), false, HashTreePSet.empty());
	}

	private static Frontier event(int seconds) {
		return event(seconds, "e" + seconds);
	}

	private static Frontier event(int seconds, String writeIdSuffix) {
		return Frontier.forEvent(ts(seconds), writeId(writeIdSuffix));
	}

	private static void markEvent(FlushBarrier barrier, int seconds) {
		barrier.markSubmitted(ts(seconds), writeId("e" + seconds));
	}

	private static long shortDeadline() {
		return System.nanoTime() + SHORT_TIMEOUT.toNanos();
	}

	private static long longDeadline() {
		return System.nanoTime() + LONG_TIMEOUT.toNanos();
	}

	private static long runDeadline() {
		return System.nanoTime() + SECONDS.toNanos(10);
	}

	@Test
	void noFrontierUntilMarked() {
		FlushBarrier barrier = new FlushBarrier();

		assertThrows(FlushTimeoutException.class, () -> barrier.awaitSubmitted(shortDeadline()));
	}

	@Test
	void markSubmittedSetsTheFrontier() throws FlushTimeoutException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);

		assertEquals(ts(10), barrier.awaitSubmitted(longDeadline()).time());
	}

	@Test
	void markSubmittedAdvancesAndWakesWaiters() throws InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);

		CountDownLatch done = new CountDownLatch(1);
		Thread waiter = Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitSubmittedThrough(at(20), longDeadline());
				done.countDown();
			} catch (Exception e) {
				throw new AssertionError(e);
			}
		});

		awaitWaiterEnqueued(barrier);

		markEvent(barrier, 20);
		assertTrue(done.await(1, TimeUnit.SECONDS));
		waiter.join();
	}

	@Test
	void twoWritesAtTheSameTimeAreBothRequired() throws InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		BsonTimestamp time = ts(10);
		BsonString writeId1 = writeId("w1");
		BsonString writeId2 = writeId("w2");
		Frontier target = Frontier.forEvent(time, writeId1).plus(writeId2);

		barrier.markSubmitted(time, writeId1);

		CountDownLatch done = new CountDownLatch(1);
		Thread waiter = Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitSubmittedThrough(target, longDeadline());
				done.countDown();
			} catch (Exception e) {
				throw new AssertionError(e);
			}
		});

		awaitWaiterEnqueued(barrier);
		assertFalse(done.await(100, MILLISECONDS),
			"The first write at the cluster time must not satisfy a frontier containing the second");

		barrier.markSubmitted(time, writeId2);
		assertTrue(done.await(1, SECONDS));
		waiter.join();
	}

	@Test
	void laterTimeSatisfiesEarlierWriteIds() throws FlushTimeoutException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		barrier.markSubmitted(ts(10), writeId("w1"));
		barrier.markSubmitted(ts(20), writeId("w2"));

		barrier.awaitSubmittedThrough(
			Frontier.forEvent(ts(10), writeId("w1")).plus(writeId("w3")),
			longDeadline());
	}

	@Test
	void loadedFrontierSatisfiesEveryWriteIdAtItsTime() throws FlushTimeoutException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		barrier.markLoaded(ts(10));

		barrier.awaitSubmittedThrough(
			Frontier.forEvent(ts(10), writeId("w1")).plus(writeId("w2")),
			longDeadline());
	}

	@Test
	void markSubmittedIsMonotone() throws FlushTimeoutException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		markEvent(barrier, 20);
		markEvent(barrier, 15);

		assertEquals(ts(20), barrier.awaitSubmitted(longDeadline()).time());
		barrier.awaitSubmittedThrough(at(20), longDeadline());
		assertThrows(FlushTimeoutException.class, () -> barrier.awaitSubmittedThrough(at(21), shortDeadline()));
	}

	@Test
	void closedBarrierStaysClosedAfterMarkSubmitted() {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		barrier.close();
		markEvent(barrier, 20);

		assertThrows(DisconnectedException.class, () -> barrier.awaitSubmitted(longDeadline()));
	}

	@Test
	void closedBarrierFailsAnAlreadySatisfiedWait() {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		barrier.close();

		assertThrows(DisconnectedException.class, () -> barrier.awaitSubmittedThrough(at(10), longDeadline()));
	}

	@Test
	void closeWakesWaitersWithDisconnectedException() throws InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);

		CountDownLatch failed = new CountDownLatch(1);
		Thread waiter = Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitSubmittedThrough(at(20), longDeadline());
				throw new AssertionError("Should have thrown");
			} catch (DisconnectedException e) {
				failed.countDown();
			} catch (Exception e) {
				throw new AssertionError(e);
			}
		});

		awaitWaiterEnqueued(barrier);
		barrier.close();
		assertTrue(failed.await(1, TimeUnit.SECONDS));
		waiter.join();
	}

	@Test
	void callersWaitingDuringAReadShareTheNextOne() throws InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		markEvent(barrier, 20);

		AtomicInteger reads = new AtomicInteger();
		CountDownLatch firstReadStarted = new CountDownLatch(1);
		CountDownLatch releaseFirstRead = new CountDownLatch(1);
		CountDownLatch secondReadStarted = new CountDownLatch(1);
		CountDownLatch releaseSecondRead = new CountDownLatch(1);
		FlushBarrier.ProbeRead read = (start, deadline) -> {
			if (reads.incrementAndGet() == 1) {
				firstReadStarted.countDown();
				releaseFirstRead.await();
			} else {
				secondReadStarted.countDown();
				releaseSecondRead.await();
			}
			return at(20);
		};

		CountDownLatch done = new CountDownLatch(3);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread.ofPlatform().start(() -> catchUp(barrier, read, done, failure));
		assertTrue(firstReadStarted.await(1, SECONDS));

		List<Thread> waiters = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			waiters.add(Thread.ofPlatform().start(() -> catchUp(barrier, read, done, failure)));
		}
		awaitWaiterCount(barrier, 2);

		releaseFirstRead.countDown();
		assertTrue(secondReadStarted.await(1, SECONDS));
		awaitWaiterCount(barrier, 1);

		releaseSecondRead.countDown();
		assertTrue(done.await(1, SECONDS));
		for (Thread waiter : waiters) {
			waiter.join();
		}

		assertNull(failure.get());
		assertEquals(2, reads.get(), "Expected one read for the first caller and one shared by the two who waited");
	}

	@Test
	void failedReadDoesNotFailTheCallersWaitingForTheNextOne() throws InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		markEvent(barrier, 20);

		AtomicInteger reads = new AtomicInteger();
		CountDownLatch firstReadStarted = new CountDownLatch(1);
		CountDownLatch releaseFirstRead = new CountDownLatch(1);
		FlushBarrier.ProbeRead read = (start, deadline) -> {
			if (reads.incrementAndGet() == 1) {
				firstReadStarted.countDown();
				releaseFirstRead.await();
				throw new FlushFailureException("Read failed");
			} else {
				return at(20);
			}
		};

		AtomicReference<Throwable> firstFailure = new AtomicReference<>();
		CountDownLatch firstDone = new CountDownLatch(1);
		Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitCaughtUpTo(read, runDeadline());
			} catch (Throwable e) {
				firstFailure.set(e);
			} finally {
				firstDone.countDown();
			}
		});
		assertTrue(firstReadStarted.await(1, SECONDS));

		AtomicReference<Throwable> waitingFailure = new AtomicReference<>();
		CountDownLatch waitingDone = new CountDownLatch(1);
		Thread waiter = Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitCaughtUpTo(read, runDeadline());
			} catch (Throwable e) {
				waitingFailure.set(e);
			} finally {
				waitingDone.countDown();
			}
		});
		awaitWaiterCount(barrier, 1);

		releaseFirstRead.countDown();
		assertTrue(firstDone.await(1, SECONDS));
		assertTrue(waitingDone.await(1, SECONDS));
		waiter.join();

		assertTrue(firstFailure.get() instanceof FlushFailureException,
			"Expected the caller that ran the read to get the failure");
		assertNull(waitingFailure.get(), "Expected the waiting caller to be served by the next read");
		assertEquals(2, reads.get());
	}

	@Test
	void aNewReadStartsWhereThePreviousOneFinished() throws FlushFailureException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);

		List<Frontier> starts = new CopyOnWriteArrayList<>();
		AtomicInteger reads = new AtomicInteger();
		FlushBarrier.ProbeRead read = (start, deadline) -> {
			starts.add(start);
			if (reads.incrementAndGet() == 1) {
				return at(30);                  // ahead of the receiver, and not marked
			} else {
				markEvent(barrier, 30);
				return at(30);
			}
		};

		AtomicReference<Throwable> firstFailure = new AtomicReference<>();
		CountDownLatch firstDone = new CountDownLatch(1);
		Thread first = Thread.ofPlatform().start(() -> {
			try {
				barrier.awaitCaughtUpTo(read, runDeadline());
			} catch (Throwable e) {
				firstFailure.set(e);
			} finally {
				firstDone.countDown();
			}
		});

		awaitWaiterCount(barrier, 1);       // the first flush is waiting for ts(30)

		barrier.awaitCaughtUpTo(read, runDeadline());

		assertTrue(firstDone.await(1, SECONDS));
		first.join();
		assertNull(firstFailure.get());
		assertEquals(List.of(event(10), at(30)), starts,
			"Expected the second read to start where the first one finished");
	}

	private static void catchUp(FlushBarrier barrier, FlushBarrier.ProbeRead read, CountDownLatch done, AtomicReference<Throwable> failure) {
		try {
			barrier.awaitCaughtUpTo(read, runDeadline());
		} catch (Throwable e) {
			failure.compareAndSet(null, e);
		} finally {
			done.countDown();
		}
	}

	private static void awaitWaiterCount(FlushBarrier barrier, int expected) throws InterruptedException {
		long deadline = System.nanoTime() + SECONDS.toNanos(5);
		while (barrier.waiterCount() != expected) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Timed out waiting for " + expected + " flush waiters");
			}
			Thread.sleep(1);
		}
	}

	private static void awaitWaiterEnqueued(FlushBarrier barrier) throws InterruptedException {
		long deadline = System.nanoTime() + SECONDS.toNanos(5);
		while (barrier.waiterCount() == 0) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Timed out waiting for a flush waiter to block");
			}
			Thread.sleep(1);
		}
	}

	@Test
	void awaitSubmittedThroughReturnsImmediatelyWhenAlreadySatisfied() throws FlushTimeoutException, InterruptedException {
		FlushBarrier barrier = new FlushBarrier();
		markEvent(barrier, 10);
		markEvent(barrier, 30);

		barrier.awaitSubmittedThrough(at(20), longDeadline());
		barrier.awaitSubmittedThrough(at(30), longDeadline());
	}
}
