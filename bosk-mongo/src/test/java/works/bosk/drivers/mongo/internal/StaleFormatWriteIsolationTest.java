package works.bosk.drivers.mongo.internal;

import com.mongodb.client.MongoCollection;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.DriverFactory;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static works.bosk.drivers.mongo.internal.AbstractMongoDriverTest.entity123;
import static works.bosk.drivers.mongo.internal.AbstractMongoDriverTest.entity124;
import static works.bosk.drivers.mongo.internal.AbstractMongoDriverTest.rootID;
import static works.bosk.drivers.mongo.internal.TestParameters.LONG_TIMESCALE;
import static works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * An update planned against one database format must never touch the documents
 * of another format. Once the collection has been refurbished into a new
 * format, the old format's documents are gone and the new ones may reuse some
 * of the same {@code _id}s. A driver that has not learned about the refurbish
 * yet must still leave those documents alone.
 * <p>
 * The format pairs cover disjoint document IDs, a shared root document, and
 * shared sub-part documents. Each stale operation runs directly through a
 * real format driver and {@link UpdateDriver} against the refurbished
 * collection, so any write that escapes its transaction, upserts a stray
 * document, or deletes or changes a document shows up as a difference in the
 * full-collection snapshot.
 */
@ReplayLogsOnFailure
@InjectFields
class StaleFormatWriteIsolationTest extends AbstractMongoDriverTest {
	private static final Identifier entity125 = Identifier.from("125");

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.of(
				DatabaseFormat.SEQUOIA,
				PandoFormat.oneBigDocument(),
				PandoFormat.withGraftPoints("/catalog"),
				PandoFormat.withGraftPoints("/catalog", "/sideTable")
			),
			Stream.of(TestParameters.EventTiming.NORMAL)
		).map(b -> b.applyDriverSettings(s -> s.timescaleMS(LONG_TIMESCALE)));
	}

	@Test
	void staleFormatUpdates_leaveCurrentFormatDocumentsUntouched(TestInfo testInfo) throws InvalidTypeException, IOException, InterruptedException, FailedMongoClientSessionException, UninitializedCollectionException, UnrecognizedFormatException {
		DatabaseFormat oldFormat = driverSettings.preferredDatabaseFormat();
		MongoDriverSettings refurbishedSettings = driverSettings.toBuilder()
			.preferredDatabaseFormat(differentFormat(oldFormat))
			.build();

		Bosk<TestEntity> oldBosk = newBosk(testInfo, driverSettings, "old");
		oldBosk.driver().flush();
		Refs refs = oldBosk.buildReferences(Refs.class);
		Identifier oldEpoch = oldBosk.getDriver(MainDriver.class).loadManifestInfo().manifest().epoch();
		oldBosk.getDriver(MongoDriver.class).close();

		Bosk<TestEntity> refurbisher = newBosk(testInfo, refurbishedSettings, "refurbisher");
		refurbisher.getDriver(MongoDriver.class).refurbish();
		MainDriver.ManifestInfo manifestInfo = refurbisher.getDriver(MainDriver.class).loadManifestInfo();
		assertEquals(refurbishedSettings.preferredDatabaseFormat(), manifestInfo.manifest().format(),
			"The refurbish should install the new format");
		assertNotEquals(oldEpoch, manifestInfo.manifest().epoch(),
			"A format-changing refurbish should mint a new epoch");
		refurbisher.getDriver(MongoDriver.class).close();

		SessionCollection sessionCollection = SessionCollection.of(collection(), mongoService.client());
		FormatDriver<TestEntity> staleFormatDriver = newFormatDriver(oldBosk, oldFormat, oldEpoch, sessionCollection);
		List<StaleOperation> operations = List.of(
			new StaleOperation("root field replacement", (updateDriver, bosk, victimRefs) ->
				updateDriver.submitReplacement(
					bosk.rootReference().then(String.class, TestEntity.Fields.string),
					"must not reach the new format")),
			new StaleOperation("graft-point field replacement", (updateDriver, bosk, victimRefs) ->
				updateDriver.submitReplacement(stringOf(victimRefs, entity123), "must not reach the new format")),
			new StaleOperation("whole graft-point entry replacement", (updateDriver, bosk, victimRefs) ->
				updateDriver.submitReplacement(
					victimRefs.catalog().then(entity123),
					TestEntity.empty(entity123, victimRefs.childCatalog(entity123)).withString("must not reach the new format"))),
			new StaleOperation("conditional replacement across documents", (updateDriver, bosk, victimRefs) -> {
				Reference<Identifier> rootIdRef = bosk.rootReference().then(Identifier.class, TestEntity.Fields.id);
				updateDriver.submitConditionalReplacement(
					stringOf(victimRefs, entity123), "must not reach the new format", rootIdRef, rootID);
			}),
			new StaleOperation("conditional creation", (updateDriver, bosk, victimRefs) ->
				updateDriver.submitConditionalCreation(
					victimRefs.catalog().then(entity125),
					TestEntity.empty(entity125, victimRefs.childCatalog(entity125)))),
			new StaleOperation("conditional deletion", (updateDriver, bosk, victimRefs) -> {
				Reference<Identifier> rootIdRef = bosk.rootReference().then(Identifier.class, TestEntity.Fields.id);
				updateDriver.submitConditionalDeletion(victimRefs.catalog().then(entity124), rootIdRef, rootID);
			}),
			new StaleOperation("replacement with sub-parts", (updateDriver, bosk, victimRefs) ->
				updateDriver.submitReplacement(victimRefs.catalog(), Catalog.of(
					TestEntity.empty(entity123, victimRefs.childCatalog(entity123)).withString("must not reach the new format"),
					TestEntity.empty(entity124, victimRefs.childCatalog(entity124)))))
		);

		Map<String, BsonDocument> before = snapshot();
		for (StaleOperation operation : operations) {
			AtomicReference<Throwable> failureReason = new AtomicReference<>();
			UpdateDriver updateDriver = new UpdateDriver(staleFormatDriver, sessionCollection, LONG_TIMESCALE, failureReason::set);
			assertThrows(DisconnectedException.class,
				() -> operation.update().submit(updateDriver, oldBosk, refs),
				"Stale " + operation.description() + " should detect the format change");
			assertInstanceOf(FormatChangedDuringUpdateException.class, failureReason.get(),
				"Stale " + operation.description() + " should report a format change, not another failure");
			assertEquals(before, snapshot(),
				"Stale " + operation.description() + " must not modify any document in the collection");
		}
	}

	private record StaleOperation(String description, StaleUpdate update) {
	}

	@FunctionalInterface
	private interface StaleUpdate {
		void submit(UpdateDriver updateDriver, Bosk<TestEntity> bosk, Refs refs) throws InvalidTypeException;
	}

	private Reference<String> stringOf(Refs refs, Identifier entity) throws InvalidTypeException {
		return refs.catalog().then(entity).then(String.class, "string");
	}

	private Map<String, BsonDocument> snapshot() {
		Map<String, BsonDocument> result = new TreeMap<>();
		try (var cursor = collection().find().cursor()) {
			while (cursor.hasNext()) {
				BsonDocument document = cursor.next();
				result.put(document.getString("_id").getValue(), document);
			}
		}
		return result;
	}

	private MongoCollection<BsonDocument> collection() {
		return mongoService.client()
			.getDatabase(driverSettings.database())
			.getCollection(driverSettings.collection(), BsonDocument.class);
	}

	private FormatDriver<TestEntity> newFormatDriver(
		Bosk<TestEntity> bosk,
		DatabaseFormat format,
		Identifier epoch,
		SessionCollection sessionCollection
	) {
		BsonSerializer serializer = new BsonSerializer();
		Duration flushTimeout = Duration.ofSeconds(1);
		return switch (format) {
			case MongoDriverSettings.SequoiaFormat _ -> new SequoiaFormatDriver<>(
				bosk, sessionCollection, driverSettings, serializer, flushTimeout, bosk.driver(), epoch);
			case PandoFormat pandoFormat -> new PandoFormatDriver<>(
				bosk, sessionCollection, driverSettings, pandoFormat, serializer, flushTimeout, bosk.driver(), epoch);
		};
	}

	private Bosk<TestEntity> newBosk(TestInfo testInfo, MongoDriverSettings settings, String name) {
		DriverFactory<TestEntity> factory = (boskInfo, downstream) -> {
			MongoDriver driver = MongoDriver.<TestEntity>factory(
				mongoService.clientSettings(testInfo),
				settings,
				new BsonSerializer())
				.build(boskInfo, downstream);
			tearDownActions.addFirst(driver::close);
			return driver;
		};
		return new Bosk<>(
			boskName(name),
			TestEntity.class,
			AbstractMongoDriverTest::initialRoot,
			BoskConfig.<TestEntity>builder().driverFactory(factory).build());
	}

	private static DatabaseFormat differentFormat(DatabaseFormat current) {
		if (current.equals(PandoFormat.withGraftPoints("/catalog", "/sideTable"))) {
			return DatabaseFormat.SEQUOIA;
		} else {
			return PandoFormat.withGraftPoints("/catalog", "/sideTable");
		}
	}

}
