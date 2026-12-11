package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.DriverFactory;
import works.bosk.StateTreeNode;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.internal.ErrorRecordingChangeListener.ErrorRecorder;
import works.bosk.drivers.mongo.internal.MainDriver.MongoClientFactory;
import works.bosk.drivers.mongo.internal.TestParameters.EventTiming;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.junit.InjectFields;
import works.bosk.junit.Injected;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.PolyfillDriverConformanceTest;

import static works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat.SEQUOIA;

@InjectFields
@ReplayLogsOnFailure
class MongoDriverConformanceTest extends PolyfillDriverConformanceTest {
	private final Deque<Runnable> tearDownActions = new ArrayDeque<>();
	private static SingleNodeMongoService mongoService;
	@Injected ParameterSet parameters;
	private MongoDriverSettings driverSettings;
	private final AtomicInteger numOpenDrivers = new AtomicInteger(0);
	private ErrorRecorder errorRecorder;

	@BeforeEach
	void setupErrorRecording() {
		errorRecorder = new ErrorRecorder();

		// This guy uses a literal bazillion TCP ports if we don't share clients
		var defaultFactory = TestProbes.noop().clientFactory();
		MainDriver.setProbes(TestProbes.noop()
			.withListenerFactory(downstream -> new ErrorRecordingChangeListener(errorRecorder, downstream))
			.withFailOnDisruption()
			.withClientFactory(new MongoClientFactory(
				settings -> SHARED_CLIENTS.computeIfAbsent(settings, defaultFactory.function()),
				false
			)));
	}

	@AfterEach
	void teardownErrorRecording() {
		MainDriver.resetProbes();
		errorRecorder.assertAllClear("after test");
	}

	@AfterAll
	static void closeClients() {
		SHARED_CLIENTS.values().forEach(MongoClient::close);
	}

	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.driverSettings(
			Stream.concat(sequoiaFormats(), pandoFormats()),
			Stream.of(EventTiming.NORMAL)); // EARLY is slow; LATE is really slow
	}

	private static Stream<DatabaseFormat> sequoiaFormats() {
		return Stream.of(SEQUOIA);
	}

	private static Stream<DatabaseFormat> pandoFormats() {
		return Stream.of(
			PandoFormat.oneBigDocument(),
			PandoFormat.withGraftPoints("/catalog", "/catalog/-x-/catalog"), // Graft point inside a graft-point entry
			PandoFormat.withGraftPoints("/catalog", "/sideTable"), // Exercises pre-deletion
			PandoFormat.withGraftPoints("/nestedSideTable/-x-"), // Graft points are side table entries
			PandoFormat.withGraftPoints("/nestedSideTable"), // Documents are themselves side tables
			PandoFormat.withGraftPoints("/catalog/-x-/sideTable", "/sideTable/-x-/catalog", "/sideTable/-x-/sideTable/-y-/catalog"), // Nesting, parameters
			PandoFormat.withGraftPoints("/sideTable/-x-/sideTable/-y-/catalog") // Multiple parameters in the not-separated part
		);
	}

	@BeforeAll
	static void setupMongoConnection() {
		mongoService = new SingleNodeMongoService();
	}

	@BeforeEach
	void setupDriverFactory(TestInfo testInfo) {
		driverSettings = parameters.driverSettingsBuilder().build();
		driverFactory = createDriverFactory(testInfo);
	}

	@AfterEach
	void runTearDown(TestInfo testInfo) throws InterruptedException {
		tearDownActions.forEach(Runnable::run);
		// Check before dropping the collection: an open transaction would make
		// the drop wait for the server to reap it.
		mongoService.assertNoOpenTransactions(SingleNodeMongoService.clientApplicationName(testInfo));
		mongoService.client()
			.getDatabase(driverSettings.database())
			.getCollection(driverSettings.collection())
			.drop();
	}

	private <R extends StateTreeNode> DriverFactory<R> createDriverFactory(TestInfo testInfo) {
		return (boskInfo, downstream) -> {
			MongoDriver driver = MongoDriver.<R>factory(
				mongoService.clientSettings(testInfo), driverSettings, new BsonSerializer()
			).build(boskInfo, downstream);
			LOGGER.debug("Driver created; {} open", numOpenDrivers.incrementAndGet());
			tearDownActions.addFirst(() -> {
				driver.close();
				LOGGER.debug("Driver closed; {} remaining", numOpenDrivers.decrementAndGet());
			});
			return driver;
		};
	}

	private static final Map<MongoClientSettings, MongoClient> SHARED_CLIENTS = new ConcurrentHashMap<>();

	private static final Logger LOGGER = LoggerFactory.getLogger(MongoDriverConformanceTest.class);
}
