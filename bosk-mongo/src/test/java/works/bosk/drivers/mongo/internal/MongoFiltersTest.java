package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import java.util.List;
import java.util.Map;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static works.bosk.drivers.mongo.internal.MongoFilters.startsWithFilter;

class MongoFiltersTest {
	@Test
	void startsWithFilter_usesNextAsciiCharacterAsUpperBound() {
		for (var entry : List.of(Map.entry("|", "}"), Map.entry("last:", "last;"))) {
			String prefix = entry.getKey();
			BsonDocument actual = startsWithFilter("field", prefix)
				.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
			BsonDocument expected = new BsonDocument("$and", new BsonArray(List.of(
				new BsonDocument("field", new BsonDocument("$gte", new BsonString(prefix))),
				new BsonDocument("field", new BsonDocument("$lt", new BsonString(entry.getValue()))))));
			assertEquals(expected, actual);
		}
	}

	@Test
	void startsWithFilter_rejectsEmptyOrNonAsciiPrefix() {
		assertThrows(IllegalArgumentException.class, () -> startsWithFilter("field", ""));
		assertThrows(IllegalArgumentException.class, () -> startsWithFilter("field", "caf\u00e9"));
		assertThrows(IllegalArgumentException.class, () -> startsWithFilter("field", "del\u007f"));
	}
}
