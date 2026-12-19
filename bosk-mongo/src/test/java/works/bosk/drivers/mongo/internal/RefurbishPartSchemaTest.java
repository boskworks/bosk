package works.bosk.drivers.mongo.internal;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.StateTreeNode;
import works.bosk.annotations.Polyfill;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static works.bosk.drivers.mongo.internal.TestParameters.LONG_TIMESCALE;
import static works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * A same-format refurbish can materialize a polyfilled field inside a Pando
 * graft-point entry. It is important for that field to appear in the change
 * stream for the benefit of bosks using a different data structure, where the
 * field is not a polyfill but just an optional field.
 * <p>
 * Here {@link LegacyRoot}/{@link LegacyPart} model such an old-schema reader,
 * where a missing note is {@link Optional#empty()}, while
 * {@link UpgradeableRoot}/{@link UpgradeablePart} use a polyfill that treats a
 * missing field as {@link UpgradeablePart#DEFAULT_NOTE}.
 */
@ReplayLogsOnFailure
@InjectFields
public class RefurbishPartSchemaTest extends AbstractMongoDriverTest {
	private static final Identifier PART_ID = Identifier.from("part1");

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(PandoFormat.withGraftPoints("/parts")),
			Stream.of(TestParameters.EventTiming.NORMAL)
		).map(b -> b.applyDriverSettings(s -> s.timescaleMS(LONG_TIMESCALE)));
	}

	@Test
	void refurbishAddsPolyfilledFieldInsidePart(TestInfo testInfo) throws IOException, InterruptedException {
		Bosk<LegacyRoot> observer = newBosk(testInfo, LegacyRoot.class,
			_ -> new LegacyRoot(Catalog.of(new LegacyPart(PART_ID, Optional.empty()))),
			"Observer");
		Bosk<UpgradeableRoot> refurbisher = newBosk(testInfo, UpgradeableRoot.class,
			_ -> { throw new AssertionError("refurbisher should load its state from MongoDB"); },
			"Refurbisher");

		refurbisher.getDriver(MongoDriver.class).refurbish();
		observer.driver().flush();
		refurbisher.driver().flush();

		try (var _ = observer.readSession()) {
			assertEquals(Optional.of(UpgradeablePart.DEFAULT_NOTE),
				observer.rootReference().value().parts().get(PART_ID).note(),
				"The connected bosk must observe the part's new polyfilled field");
		}
	}

	@Test
	void refurbishAddsPolyfilledFieldsInRootAndPart(TestInfo testInfo) throws IOException, InterruptedException {
		Bosk<LegacyRootWithNote> observer = newBosk(testInfo, LegacyRootWithNote.class,
			_ -> new LegacyRootWithNote(
				Catalog.of(new LegacyPart(PART_ID, Optional.empty())),
				Optional.empty()),
			"Observer");
		Bosk<UpgradeableRootWithNote> refurbisher = newBosk(testInfo, UpgradeableRootWithNote.class,
			_ -> { throw new AssertionError("refurbisher should load its state from MongoDB"); },
			"Refurbisher");

		refurbisher.getDriver(MongoDriver.class).refurbish();
		observer.driver().flush();
		refurbisher.driver().flush();

		try (var _ = observer.readSession()) {
			LegacyRootWithNote state = observer.rootReference().value();
			assertEquals(Optional.of(UpgradeableRootWithNote.DEFAULT_ROOT_NOTE), state.rootNote(),
				"The connected bosk must observe the root's new polyfilled field");
			assertEquals(Optional.of(UpgradeablePart.DEFAULT_NOTE),
				state.parts().get(PART_ID).note(),
				"The connected bosk must observe the part's new polyfilled field");
		}
	}

	private <R extends StateTreeNode> Bosk<R> newBosk(TestInfo testInfo, Type rootType, Bosk.DefaultStateFunction<R> initialState, String name) {
		DriverFactory<R> factory = (boskInfo, downstream) -> {
			MongoDriver driver = MongoDriver.<R>factory(
				mongoService.clientSettings(testInfo),
				driverSettings,
				new BsonSerializer())
				.build(boskInfo, downstream);
			tearDownActions.addFirst(driver::close);
			return driver;
		};
		return new Bosk<>(
			boskName(name),
			rootType,
			initialState,
			BoskConfig.<R>builder().driverFactory(factory).build());
	}

	public record LegacyRoot(Catalog<LegacyPart> parts) implements StateTreeNode { }

	public record LegacyRootWithNote(Catalog<LegacyPart> parts, Optional<String> rootNote) implements StateTreeNode { }

	public record LegacyPart(Identifier id, Optional<String> note) implements Entity { }

	public record UpgradeableRoot(Catalog<UpgradeablePart> parts) implements StateTreeNode { }

	public record UpgradeableRootWithNote(Catalog<UpgradeablePart> parts, String rootNote) implements StateTreeNode {
		@Polyfill("rootNote")
		public static final String DEFAULT_ROOT_NOTE = "root default note";
	}

	public record UpgradeablePart(Identifier id, String note) implements Entity {
		@Polyfill("note")
		public static final String DEFAULT_NOTE = "default note";
	}
}
