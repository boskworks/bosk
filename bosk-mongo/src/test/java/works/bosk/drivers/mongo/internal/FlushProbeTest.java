package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.junit.jupiter.api.Test;
import works.bosk.drivers.mongo.internal.AbstractFormatDriver.ProbeSource;
import works.bosk.exceptions.FlushFailureException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.drivers.mongo.internal.FlushBarrier.Frontier;

class FlushProbeTest {
	@Test
	void collectsSameTimeWritesFromTheBacklog() throws FlushFailureException {
		BsonTimestamp time = ts(10);
		Frontier start = Frontier.forEvent(time, writeId("a"));
		ProbeSource source = new FakeProbeSource(
			List.of(event(time, "a"), event(time, "b")),
			List.of());

		Frontier result = AbstractFormatDriver.probe(start, deadline(), source);

		assertEquals(start.withEvent(time, writeId("b")), result);
	}

	@Test
	void laterArrivalBoundsTheBacklog() throws FlushFailureException {
		BsonTimestamp earlier = ts(10);
		Frontier start = Frontier.forEvent(earlier, writeId("a"));
		BsonTimestamp later = ts(30);
		ProbeSource source = new FakeProbeSource(
			List.of(event(earlier, "a"), event(earlier, "b"), event(ts(20), "c")),
			List.of(event(later, "d")));

		Frontier result = AbstractFormatDriver.probe(start, deadline(), source);

		assertEquals(Frontier.forEvent(later, writeId("d")), result);
	}

	@Test
	void doesNotOpenTheArrivalCursorWhenTheBacklogIsEmpty() throws FlushFailureException {
		BsonTimestamp time = ts(10);
		Frontier start = Frontier.forEvent(time, writeId("a"));
		FakeProbeSource source = new FakeProbeSource(List.of(), List.of());

		Frontier result = AbstractFormatDriver.probe(start, deadline(), source);

		assertEquals(start, result);
		assertFalse(source.arrivalRequested, "The arrival cursor must not be opened when nothing is pending");
	}

	private static ChangeStreamDocument<BsonDocument> event(BsonTimestamp time, String writeId) {
		return new ChangeStreamDocument<>(
			"insert",
			new BsonDocument(),
			new BsonDocument("db", new BsonString("db")).append("coll", new BsonString("c")),
			"collection",
			null,
			new BsonDocument(DocumentFields.writeId.name(), new BsonString("last:" + writeId)),
			null,
			new BsonDocument("_id", new BsonString("doc")),
			time,
			null,
			null,
			null,
			null,
			null,
			null);
	}

	private static BsonTimestamp ts(int seconds) {
		return new BsonTimestamp(seconds, 1);
	}

	private static BsonString writeId(String suffix) {
		return new BsonString("last:" + suffix);
	}

	private static long deadline() {
		return System.nanoTime() + SECONDS.toNanos(10);
	}

	private static final class FakeProbeSource implements ProbeSource {
		private final Deque<ChangeStreamDocument<BsonDocument>> backlog;
		private final Deque<ChangeStreamDocument<BsonDocument>> arrival;
		private boolean arrivalRequested;

		FakeProbeSource(List<ChangeStreamDocument<BsonDocument>> backlog, List<ChangeStreamDocument<BsonDocument>> arrival) {
			this.backlog = new ArrayDeque<>(backlog);
			this.arrival = new ArrayDeque<>(arrival);
		}

		@Override
		public ChangeStreamDocument<BsonDocument> tryNextBacklog() {
			return backlog.poll();
		}

		@Override
		public int backlogAvailable() {
			return backlog.size();
		}

		@Override
		public ChangeStreamDocument<BsonDocument> nextBacklog() {
			return backlog.remove();
		}

		@Override
		public ChangeStreamDocument<BsonDocument> tryNextArrival() {
			arrivalRequested = true;
			return arrival.poll();
		}

		@Override
		public void close() {
		}
	}
}
