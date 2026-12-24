package works.bosk.drivers.mongo.internal;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static com.mongodb.client.model.Projections.fields;
import static com.mongodb.client.model.Projections.include;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static works.bosk.drivers.mongo.internal.BsonFormatter.DocumentFields;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Flush only needs the root document's epoch, so it must not fetch the rest of
 * the document. For Sequoia and one-document Pando the root is the entire
 * state; for grafted Pando it is the non-grafted state plus every graft stub.
 */
@InjectFields
@ReplayLogsOnFailure
class FlushEpochProjectionTest extends AbstractMongoDriverTest {
	private final List<ReadOptions> rootReads = new CopyOnWriteArrayList<>();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.standardDriverSettings();
	}

	@Test
	void flushReadsOnlyEpochFromRootDocument() throws IOException, InterruptedException {
		MainDriver.setProbes(TestProbes.noop()
			.withFindInterceptor((filter, options, cursor) -> {
				if (isRootStateDocument(filter)) {
					rootReads.add(options);
				}
				return cursor;
			}));
		try {
			Bosk<TestEntity> bosk = new Bosk<>(
				boskName(),
				TestEntity.class,
				AbstractMongoDriverTest::initialState,
				BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());

			// Ignore everything the driver read during initialization.
			rootReads.clear();

			bosk.driver().flush();
		} finally {
			MainDriver.resetProbes();
		}

		assertFalse(rootReads.isEmpty(), "Flush must read the root document");
		assertEquals(
			fields(include(DocumentFields.epoch.name())),
			rootReads.getLast().projection(),
			"Flush should fetch only the root document's epoch"
		);
	}

	private static boolean isRootStateDocument(Bson filter) {
		if (!(filter instanceof BsonDocument document)) {
			return false;
		}
		BsonValue id = document.get("_id");
		if (id == null || !id.isString()) {
			return false;
		}
		String value = id.asString().getValue();
		return value.equals("|") || value.equals("boskDocument");
	}
}
