package works.bosk.drivers.mongo.internal;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.Value;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.PandoFormat;

public class TestParameters {
	private static final AtomicInteger dbCounter = new AtomicInteger(0);

	/**
	 * For tests that exercise a situation in which the timescale interval expires,
	 * such as waiting for a timeout or observing idle polling. A short value makes
	 * those tests run faster.
	 * <p>
	 * Too short, and the tests might end up exhibiting fallback behaviour as though
	 * there's a database outage. At initialization, it may proceed with the fallback
	 * initial state from the downstream driver, and other operations may throw
	 * {@link works.bosk.drivers.mongo.exceptions.DisconnectedException DisconnectException} or similar.
	 * <p>
	 * This should be much larger than the expected latency of MongoDB and the network.
	 */
	public static final int SHORT_TIMESCALE = 200;

	/**
	 * For tests that are not expecting timeouts. A nice long value makes spurious test failures unlikely.
	 */
	public static final int LONG_TIMESCALE = 150_000;

	@Value
	public static class ParameterSet {
		String name;
		MongoDriverSettings.MongoDriverSettingsBuilder driverSettingsBuilder;

		public static ParameterSet from(MongoDriverSettings.DatabaseFormat format, EventTiming timing) {
			String dbName = TestParameters.class.getSimpleName()
				+ "_" + dbCounter.incrementAndGet()
				+ "_" + format.getClass().getSimpleName()
				+ timing.suffix;
			return new ParameterSet(
				format + "," + timing,
				MongoDriverSettings.builder()
					.preferredDatabaseFormat(format)
					.timescaleMS(LONG_TIMESCALE)
					.testing(MongoDriverSettings.Testing.builder()
						.eventDelayMS(timing.eventDelayMS)
						.build())
					.database(dbName)
			);
		}

		public ParameterSet applyDriverSettings(Consumer<MongoDriverSettings.MongoDriverSettingsBuilder> setterUpper) {
			setterUpper.accept(driverSettingsBuilder);
			return this;
		}

		@Override
		public String toString() {
			return name;
		}
	}

	@SuppressWarnings("unused")
	static Stream<ParameterSet> driverSettings(
		Stream<MongoDriverSettings.DatabaseFormat> formats,
		Stream<EventTiming> timings
	) {
		List<EventTiming> timingsList = timings.toList();
		return formats
			.flatMap(f -> timingsList.stream()
				.map(e -> ParameterSet.from(f,e)));
	}

	/**
	 * The standard driver-format matrix used by the MongoDriver behavior test
	 * classes: {@linkplain MongoDriverSettings.DatabaseFormat#SEQUOIA SEQUOIA}
	 * and the two representative Pando formats, at normal event timing. Tests
	 * that exercise a situation in which the timescale interval expires
	 * override this with {@link #SHORT_TIMESCALE}; the others use
	 * {@link #LONG_TIMESCALE}.
	 */
	static Stream<ParameterSet> standardDriverSettings() {
		return driverSettings(
			Stream.of(
				MongoDriverSettings.DatabaseFormat.SEQUOIA,
				PandoFormat.oneBigDocument(),
				PandoFormat.withGraftPoints("/catalog", "/sideTable")
			),
			Stream.of(EventTiming.NORMAL)
		).map(b -> b.applyDriverSettings(s -> s
			.timescaleMS(LONG_TIMESCALE)
		));
	}

	/**
	 * A representative format matrix for the multi-node tests. Those tests
	 * exercise the driver's connection handling rather than the state layout,
	 * so Sequoia plus one Pando format is enough. They expect operations to
	 * survive real elections and use synchronization rather than waiting for a
	 * timeout, so they use {@link #LONG_TIMESCALE}.
	 */
	static Stream<ParameterSet> multiNodeDriverSettings() {
		return driverSettings(
			Stream.of(
				MongoDriverSettings.DatabaseFormat.SEQUOIA,
				PandoFormat.withGraftPoints("/catalog", "/sideTable")
			),
			Stream.of(EventTiming.NORMAL)
		).map(b -> b.applyDriverSettings(s -> s
			.timescaleMS(LONG_TIMESCALE)
		));
	}

	public enum EventTiming {
		NORMAL(0, ""),

		/**
		 * Updates are delayed to give events a chance to arrive first
		 */
		EARLY(-200, "_early"),

		/**
		 * Events are delayed to give other logic a chance to run first
		 */
		LATE(200, "_late");

		final int eventDelayMS;
		final String suffix;

		EventTiming(int eventDelayMS, String suffix) {
			this.eventDelayMS = eventDelayMS;
			this.suffix = suffix;
		}
	}

}
