package works.bosk.drivers.mongo.internal;

import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.BoskLogFilter;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static works.bosk.drivers.mongo.internal.TestParameters.MULTI_NODE_TIMESCALE;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * An update that matches nothing may have missed because the collection was
 * rewritten into another format. The driver distinguishes the two by re-reading
 * the manifest, and that read is a correctness gate: a stale answer drops the
 * update.
 * <p>
 * A majority read from a lagging secondary is durable but out of date, so it
 * can return the old epoch after a format change. The check must therefore read
 * the primary, like flush's epoch check does, rather than inherit the client's
 * read preference.
 */
@InjectFields
@MultiNodeMongo
@ReplayLogsOnFailure
class MultiNodeFormatCheckTest extends AbstractMultiNodeMongoDriverTest {
	private final List<ServerAddress> manifestReads = new CopyOnWriteArrayList<>();

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return Stream.of(new ParameterSet(
			"MultiNodeFormatCheckTest",
			MongoDriverSettings.builder()
				// A graft point gives the test a reference inside a catalog entry
				// whose parent does not exist, so the update matches nothing.
				.preferredDatabaseFormat(PandoFormat.withGraftPoints("/catalog"))
				.timescaleMS(MULTI_NODE_TIMESCALE)
				.database("MultiNodeFormatCheckTest")));
	}

	@Test
	void zeroMatchUpdateReadsTheManifestFromThePrimary() throws InvalidTypeException, IOException, InterruptedException {
		Bosk<TestEntity> bosk = new Bosk<>(
			boskName(),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		AbstractMongoDriverTest.Refs refs = bosk.buildReferences(AbstractMongoDriverTest.Refs.class);
		Reference<String> ghostField = refs.catalog()
			.then(Identifier.from("ghost"))
			.then(String.class, "string");

		ServerAddress primary = multiNodeService.primaryAddress();
		manifestReads.clear();
		bosk.driver().submitReplacement(ghostField, "ignored");

		assertFalse(manifestReads.isEmpty(),
			"A zero-match update must re-read the manifest");
		assertEquals(List.of(primary), manifestReads.stream().distinct().toList(),
			"The format check must read the manifest from the primary");
	}

	@Override
	protected <E extends Entity> DriverFactory<E> createDriverFactory(BoskLogFilter.LogController logController, TestInfo testInfo) {
		CommandListener recorder = new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				// The command document is backed by a buffer that is only valid
				// during this callback, so extract what we need right away.
				BsonDocument command = event.getCommand();
				BsonValue target = command.get("find");
				if (event.getCommandName().equals("find")
					&& target != null
					&& target.isString()
					&& driverSettings.collection().equals(target.asString().getValue())) {
					BsonDocument filter = command.getDocument("filter", new BsonDocument());
					BsonValue id = filter.get("_id");
					if (id != null
						&& id.isString()
						&& MainDriver.MANIFEST_ID.getValue().equals(id.asString().getValue())) {
						manifestReads.add(event.getConnectionDescription().getServerAddress());
					}
				}
			}
		};
		return createDriverFactory(logController, testInfo, settings -> settings
			// A session read would follow this preference; the format check must not.
			.readPreference(ReadPreference.secondary())
			.addCommandListener(recorder));
	}
}
