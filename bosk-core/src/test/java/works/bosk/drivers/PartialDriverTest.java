package works.bosk.drivers;

import org.junit.jupiter.api.Test;
import works.bosk.BoskDriver;

import static org.junit.jupiter.api.Assertions.assertThrows;

class PartialDriverTest {
	private final BoskDriver driver = new PartialDriver() { };

	@Test
	void initialStateThrows() {
		assertThrows(UnsupportedOperationException.class, driver::initialState);
	}

	@Test
	void submitMethodsThrow() {
		assertThrows(UnsupportedOperationException.class, () -> driver.submitReplacement(null, null));
		assertThrows(UnsupportedOperationException.class, () -> driver.submitConditionalReplacement(null, null, null, null));
		assertThrows(UnsupportedOperationException.class, () -> driver.submitConditionalCreation(null, null));
		assertThrows(UnsupportedOperationException.class, () -> driver.submitDeletion(null));
		assertThrows(UnsupportedOperationException.class, () -> driver.submitConditionalDeletion(null, null, null));
	}

	@Test
	void flushThrows() {
		assertThrows(UnsupportedOperationException.class, driver::flush);
	}
}
