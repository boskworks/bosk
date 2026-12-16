package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import org.junit.jupiter.api.Test;
import works.bosk.drivers.mongo.MongoDriverSettings;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientSettingsTest {

	@Test
	void retryWritesIsEnabled() {
		MongoDriverSettings driverSettings = MongoDriverSettings.builder()
			.database("ClientSettingsTest")
			.build();
		ClientSettings clients = ClientSettings.derive(
			MongoClientSettings.builder().retryWrites(false).build(),
			driverSettings);

		assertTrue(clients.query().getRetryWrites(),
			"The query client must use retryable writes even if the base settings disabled them");
		assertTrue(clients.changeStream().getRetryWrites(),
			"The change-stream client must use retryable writes even if the base settings disabled them");
	}
}
