package works.bosk;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import works.bosk.exceptions.InvalidTypeException;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static org.openjdk.jmh.annotations.Mode.AverageTime;

/**
 * Measures update cost when hooks are in permanent overload mode and updates
 * accumulate in {@link HookBacklog}.
 */
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@OutputTimeUnit(MICROSECONDS)
public class HookCompactionBenchmark {
	static final int ENTRY_COUNT = 256;

	public record Entry(Identifier id, String value) implements Entity {}

	public record Store(Catalog<Entry> entries) implements StateTreeNode {}

	@State(Scope.Benchmark)
	public static class BenchmarkState {
		Bosk<Store> bosk;
		Reference<Entry> anyEntry;
		List<Reference<Entry>> entryRefs;
		Identifier[] ids;
		String[] values;
		CountDownLatch releaseHook;
		Thread drainHolder;

		@Setup(Level.Trial)
		public void setup() throws InvalidTypeException, InterruptedException {
			Catalog<Entry> entries = Catalog.of(IntStream.range(0, ENTRY_COUNT)
				.mapToObj(i -> new Entry(Identifier.from("key-" + i), "value-" + i)));
			bosk = new Bosk<>(
				"HookCompactionBenchmark",
				Store.class,
				_ -> new Store(entries),
				BoskConfig.<Store>builder().hookOverloadThreshold(0).build());
			anyEntry = bosk.rootReference().then(Entry.class, Path.fromParameterized("/entries/-entry-"));
			entryRefs = new ArrayList<>();
			ids = new Identifier[ENTRY_COUNT];
			values = new String[ENTRY_COUNT];
			for (int i = 0; i < ENTRY_COUNT; i++) {
				Identifier id = Identifier.from("key-" + i);
				ids[i] = id;
				values[i] = "replacement-" + i;
				entryRefs.add(anyEntry.boundTo(id));
			}

			CountDownLatch hookStarted = new CountDownLatch(1);
			releaseHook = new CountDownLatch(1);
			AtomicBoolean blockNextHook = new AtomicBoolean(false);
			bosk.hookRegistrar().registerHook("entries", anyEntry, ref -> {
				if (blockNextHook.compareAndSet(true, false)) {
					hookStarted.countDown();
					releaseHook.await();
				}
			});

			// Hold the hook-drain permit so subsequent updates compact without draining.
			blockNextHook.set(true);
			drainHolder = Thread.ofPlatform().name("hook-drain-holder").start(() ->
				bosk.driver().submitReplacement(entryRefs.getFirst(), replacement(0)));
			if (!hookStarted.await(10, TimeUnit.SECONDS)) {
				throw new AssertionError("Timed out waiting for the hook drain to block");
			}
		}

		@TearDown(Level.Trial)
		public void tearDown() throws InterruptedException {
			releaseHook.countDown();
			drainHolder.join(10_000);
			if (drainHolder.isAlive()) {
				throw new AssertionError("Timed out waiting for the hook drain to finish");
			}
		}

		Entry replacement(int index) {
			return new Entry(ids[index], values[index]);
		}
	}

	@State(Scope.Thread)
	public static class Cursor {
		private int next;

		int nextIndex(int size) {
			int result = next;
			next = (next + 1 == size) ? 0 : next + 1;
			return result;
		}
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public void preboundReference(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(ENTRY_COUNT);
		state.bosk.driver().submitReplacement(state.entryRefs.get(i), state.replacement(i));
	}

	@Benchmark
	@BenchmarkMode(AverageTime)
	public void freshlyBoundReference(BenchmarkState state, Cursor cursor) {
		int i = cursor.nextIndex(ENTRY_COUNT);
		Reference<Entry> ref = state.anyEntry.boundTo(state.ids[i]);
		state.bosk.driver().submitReplacement(ref, state.replacement(i));
	}
}
