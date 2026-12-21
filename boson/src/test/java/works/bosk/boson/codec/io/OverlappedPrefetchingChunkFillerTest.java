package works.bosk.boson.codec.io;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.boson.codec.io.ByteChunkJsonReader.CARRYOVER_BYTES;
import static works.bosk.boson.codec.io.ByteChunkJsonReader.MIN_CHUNK_SIZE;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OverlappedPrefetchingChunkFillerTest {
	@Test
	@Order(1) // If this doesn't work, we're pretty hosed
	void eof() {
		byte[] data = new byte[0];
		try (ChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(new ByteArrayInputStream(data))) {
			assertNull(prefetcher.nextChunk());
		}
	}

	@Test
	void singleSmallBuffer() {
		int bytesPerChunk = MIN_CHUNK_SIZE - CARRYOVER_BYTES;
		// Two full chunks plus one byte
		var ones = "1".repeat(bytesPerChunk);
		var twos = "2".repeat(bytesPerChunk);
		byte[] data = (ones + twos + "4").getBytes(UTF_8);
		try (ChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(new ByteArrayInputStream(data), MIN_CHUNK_SIZE, 1)) {
			ByteChunk buf1 = prefetcher.nextChunk();
			assertEquals(bytesPerChunk, buf1.length());
			assertArrayEquals(ones.getBytes(UTF_8), Arrays.copyOfRange(buf1.bytes(), buf1.start(), buf1.stop()));
			prefetcher.recycleChunk(buf1);

			ByteChunk buf2 = prefetcher.nextChunk();
			assertEquals(bytesPerChunk, buf2.length());
			assertEquals(twos, new String(buf2.bytes(), buf2.start(), buf2.length(), UTF_8));
			prefetcher.recycleChunk(buf2);

			ByteChunk buf3 = prefetcher.nextChunk();
			assertEquals(1, buf3.length());
			assertEquals("4", new String(buf3.bytes(), buf3.start(), buf3.length(), UTF_8));
			prefetcher.recycleChunk(buf3);

			assertNull(prefetcher.nextChunk());
		}
	}

	@Test
	void multipleTinyBuffers() {
		int bytesPerChunk = MIN_CHUNK_SIZE - CARRYOVER_BYTES;
		byte[] data = "abcdef".repeat(bytesPerChunk).getBytes(UTF_8);
		try (ChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(new ByteArrayInputStream(data), MIN_CHUNK_SIZE, 3)) {
			for (int i = 0; i < bytesPerChunk; i++) {
				ByteChunk buf = prefetcher.nextChunk();
				assertEquals(6, buf.length());
				assertArrayEquals("abcdef".getBytes(UTF_8), Arrays.copyOfRange(buf.bytes(), buf.start(), buf.stop()));
				prefetcher.recycleChunk(buf);
			}
			assertNull(prefetcher.nextChunk());
		}
	}

	@Test
	void nextChunkWhenInterrupted_returnsNullAndPreservesInterrupt() throws InterruptedException {
		BlockingInputStream stream = new BlockingInputStream();
		try (OverlappedPrefetchingChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(stream, MIN_CHUNK_SIZE, 1)) {
			assertTrue(stream.readStarted.await(10, SECONDS), "The prefetcher should start reading");
			Thread.currentThread().interrupt();
			try {
				assertNull(prefetcher.nextChunk(), "An interrupted nextChunk should return null");
				assertTrue(Thread.currentThread().isInterrupted(), "nextChunk should preserve the interrupt status");
			} finally {
				Thread.interrupted();
			}
		}
	}

	@Test
	void closeInterruptsBackgroundReaderAndClosesStream() throws InterruptedException {
		BlockingInputStream stream = new BlockingInputStream();
		OverlappedPrefetchingChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(stream, MIN_CHUNK_SIZE, 1);
		assertTrue(stream.readStarted.await(10, SECONDS), "The prefetcher should start reading");
		prefetcher.close();
		assertTrue(stream.readFinished.await(10, SECONDS), "Closing should release the background reader");
		assertTrue(stream.interruptObserved, "Closing should interrupt the background reader");
		assertTrue(stream.closed, "Closing should close the underlying stream");
	}

	@Test
	void recycleAllowsReuse() {
		int bytesPerChunk = MIN_CHUNK_SIZE - CARRYOVER_BYTES;
		var xs = "x".repeat(bytesPerChunk);
		var ys = "y".repeat(bytesPerChunk);
		byte[] data = (xs+ys).getBytes(UTF_8);
		try (ChunkFiller prefetcher = new OverlappedPrefetchingChunkFiller(new ByteArrayInputStream(data), MIN_CHUNK_SIZE, 1)) {
			ByteChunk buf1 = prefetcher.nextChunk();
			assertEquals(bytesPerChunk, buf1.length());
			assertArrayEquals(xs.getBytes(UTF_8), Arrays.copyOfRange(buf1.bytes(), buf1.start(), buf1.stop()));
			prefetcher.recycleChunk(buf1);

			ByteChunk buf2 = prefetcher.nextChunk();
			assertSame(buf1.bytes(), buf2.bytes());
			assertEquals(bytesPerChunk, buf2.length());
			assertEquals(ys, new String(buf2.bytes(), buf2.start(), buf2.length(), UTF_8));
			prefetcher.recycleChunk(buf2);

			assertNull(prefetcher.nextChunk());
		}
	}

	private static final class BlockingInputStream extends InputStream {
		final CountDownLatch readStarted = new CountDownLatch(1);
		final CountDownLatch readFinished = new CountDownLatch(1);
		volatile boolean closed;
		volatile boolean interruptObserved;

		@Override
		public synchronized int read(byte[] b, int off, int len) throws IOException {
			readStarted.countDown();
			while (!closed) {
				try {
					wait();
				} catch (InterruptedException e) {
					interruptObserved = true;
				}
			}
			if (Thread.currentThread().isInterrupted()) {
				interruptObserved = true;
			}
			readFinished.countDown();
			throw new ClosedChannelException();
		}

		@Override
		public int read() throws IOException {
			return read(new byte[1], 0, 1);
		}

		@Override
		public synchronized void close() {
			closed = true;
			notifyAll();
		}
	}

}
