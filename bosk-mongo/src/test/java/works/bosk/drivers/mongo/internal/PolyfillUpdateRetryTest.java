package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoTimeoutException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.DriverFactory;
import works.bosk.Reference;
import works.bosk.drivers.mongo.internal.TestParameters.ParameterSet;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.junit.InjectFields;
import works.bosk.junit.InjectorMethod;
import works.bosk.logback.ReplayLogsOnFailure;
import works.bosk.testing.drivers.state.TestEntity;
import works.bosk.testing.drivers.state.TestValues;
import works.bosk.testing.drivers.state.UpgradeableEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * Polyfills are separate updates from the main update, so retrying the main
 * update must not replay a polyfill write that already happened.
 */
@InjectFields
@ReplayLogsOnFailure
class PolyfillUpdateRetryTest extends AbstractMongoDriverTest {
	@InjectorMethod
	static Stream<ParameterSet> parameterSets() {
		return TestParameters.standardDriverSettings();
	}

	@AfterEach
	void resetProbes() {
		MainDriver.resetProbes();
	}

	@Test
	void retryingMainUpdate_doesNotReplayPolyfill() throws InvalidTypeException, IOException, InterruptedException {
		AtomicInteger writes = new AtomicInteger();
		AtomicBoolean failMainWrite = new AtomicBoolean();
		MainDriver.setProbes(TestProbes.noop().withWriteInterceptor(filter -> {
			if (failMainWrite.get() && writes.incrementAndGet() == 2) {
				throw new MongoTimeoutException("Simulated transient failure before the main update");
			}
		}));

		Bosk<TestEntity> originalBosk = new Bosk<>(
			boskName("Original"),
			TestEntity.class,
			AbstractMongoDriverTest::initialState,
			BoskConfig.<TestEntity>builder().driverFactory(driverFactory).build());
		originalBosk.driver().flush();
		@SuppressWarnings({"rawtypes", "unchecked"})
		DriverFactory<UpgradeableEntity> upgradeableFactory = (DriverFactory) driverFactory;
		Bosk<UpgradeableEntity> upgradeableBosk = new Bosk<>(
			boskName("Upgradeable"),
			UpgradeableEntity.class,
			_ -> { throw new AssertionError("The original bosk should have initialized the database"); },
			BoskConfig.<UpgradeableEntity>builder().driverFactory(upgradeableFactory).build());

		Reference<String> targetString = upgradeableBosk.rootReference()
			.then(TestValues.class, "values")
			.then(String.class, "string");
		upgradeableBosk.driver().flush();

		failMainWrite.set(true);
		upgradeableBosk.driver().submitReplacement(targetString, "newValue");
		upgradeableBosk.driver().flush();

		assertEquals(3, writes.get(),
			"The main update retry must not replay the earlier polyfill write");
		try (var _ = upgradeableBosk.readSession()) {
			assertEquals("newValue", targetString.value());
		}
	}
}
