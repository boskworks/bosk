package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadPreference;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Loading the initial state must not leave a gap with the change stream.
 * <p>
 * Two facts make the load gapless. The receiver opens its cursor before the
 * snapshot is taken, so the cursor starts no later than the snapshot command.
 * And the snapshot is a snapshot or majority read, so the time it reports is a
 * commit point: every write committed before the cursor started is at or before
 * that time, and is therefore in the snapshot, while every write committed
 * afterwards is delivered by the stream. Nothing can fall between them.
 * <p>
 * This is what lets a receiver follow a secondary safely. A secondary's applied
 * time can trail the primary's commit point, but the snapshot's time is the
 * commit point, taken later, so it still covers every write the cursor might
 * have skipped.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeStartupTest extends AbstractMultiNodeMongoDriverTest {
	private final List<String> steps = new CopyOnWriteArrayList<>();
	private String snapshotReadConcern;

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.multiNodeDriverSettings();
	}

	@Test
	void loadLeavesNoGapWithTheChangeStream() throws InvalidTypeException, IOException, InterruptedException {
		new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());

		assertTrue(steps.size() >= 2,
			"The receiver must issue its change-stream and snapshot commands; saw " + steps);
		assertEquals(List.of("changeStream", "snapshot"), steps.subList(0, 2),
			"The receiver must open its change stream before the state snapshot");
		assertTrue(Set.of("snapshot", "majority").contains(snapshotReadConcern),
			"The snapshot must be a snapshot or majority read, whose time is a commit point, but the command carried readConcern "
				+ snapshotReadConcern);
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		CommandListener recorder = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				// The command document is backed by a buffer that is only valid
				// during this callback, so extract what we need right away.
				BsonArray pipeline = event.getCommand().getArray("pipeline", new BsonArray());
				if (!pipeline.isEmpty()) {
					BsonDocument firstStage = pipeline.get(0).asDocument();
					if (firstStage.containsKey("$changeStream")) {
						steps.add("changeStream");
					} else if (firstStage.containsKey("$documents")) {
						steps.add("snapshot");
						BsonDocument readConcern = event.getCommand().getDocument("readConcern", new BsonDocument());
						snapshotReadConcern = readConcern.getString("level", new BsonString("none")).getValue();
					}
				}
			}
		};
		return createDriverFactory(logController, testInfo, settings -> settings
			// The receiver is allowed to follow a secondary; this test is about
			// the load, not about which member serves the stream.
			.readPreference(ReadPreference.secondaryPreferred())
			.addCommandListener(recorder));
	}
}
