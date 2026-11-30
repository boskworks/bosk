package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.Identifier;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.drivers.mongo.internal.TestParameters.LONG_TIMESCALE;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Verifies that a state with more sub-parts than fit in one bulk write is split
 * across several commands, rather than being sent one document at a time.
 */
@ReplayLogsOnFailure
@InjectFields
public class BulkSubPartWritesTest extends AbstractMongoDriverTest {
	private static final int SUB_PART_COUNT = PandoFormatDriver.MAX_SUB_PARTS_PER_BULK_WRITE + 1;

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return Stream.of(new ParameterSet(
			"BulkSubPartWritesTest",
			MongoDriverSettings.builder()
				.preferredDatabaseFormat(PandoFormat.withGraftPoints("/catalog"))
				.timescaleMS(LONG_TIMESCALE)
				.database("BulkSubPartWritesTest")));
	}

	@Test
	void moreSubPartsThanFitInOneCommand_areSplitAcrossCommands() {
		List<Integer> updateBatchSizes = Collections.synchronizedList(new ArrayList<>());
		CommandListener commandListener = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				BsonValue updates = event.getCommand().get("updates");
				if (updates instanceof BsonArray array) {
					int catalogUpdates = 0;
					for (BsonValue update : array) {
						if (update.asDocument().get("q") instanceof BsonDocument query
							&& query.get("_id") instanceof BsonString id
							&& id.getValue().startsWith("|catalog|")) {
							catalogUpdates++;
						}
					}
					if (catalogUpdates > 0) {
						updateBatchSizes.add(catalogUpdates);
					}
				}
			}
		};
		MainDriver.setProbes(TestProbes.noop().withClientFactory(
			new MainDriver.MongoClientFactory(
				settings -> MongoClients.create(
					MongoClientSettings.builder(settings)
						.addCommandListener(commandListener)
						.build()),
				true)));
		try {
			new Bosk<>(
				boskName(getClass().getSimpleName()),
				TestEntity.class,
				this::initialStateWithSubParts,
				BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());

			assertTrue(updateBatchSizes.contains(PandoFormatDriver.MAX_SUB_PARTS_PER_BULK_WRITE),
				"Expected a bulk write containing " + PandoFormatDriver.MAX_SUB_PARTS_PER_BULK_WRITE
					+ " sub-parts, but the batch sizes were " + updateBatchSizes);
			assertTrue(updateBatchSizes.contains(SUB_PART_COUNT - PandoFormatDriver.MAX_SUB_PARTS_PER_BULK_WRITE),
				"Expected the remaining sub-part in its own bulk write, but the batch sizes were "
					+ updateBatchSizes);
			assertEquals(SUB_PART_COUNT, updateBatchSizes.stream().mapToInt(Integer::intValue).sum(),
				"Expected every catalog sub-part to be written exactly once");
		} finally {
			MainDriver.resetProbes();
		}
	}

	private TestEntity initialStateWithSubParts(Bosk<TestEntity> bosk) throws InvalidTypeException {
		Refs refs = bosk.buildReferences(Refs.class);
		return initialRootWithEmptyCatalog(bosk).withCatalog(Catalog.of(
			IntStream.range(0, SUB_PART_COUNT)
				.mapToObj(i -> {
					Identifier id = Identifier.from("entity" + i);
					return TestEntity.empty(id, refs.childCatalog(id));
				})));
	}
}
