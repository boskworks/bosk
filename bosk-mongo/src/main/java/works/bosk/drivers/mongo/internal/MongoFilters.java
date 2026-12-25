package works.bosk.drivers.mongo.internal;

import org.bson.conversions.Bson;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.lt;

/**
 * MongoDB filter helpers.
 */
final class MongoFilters {
	private MongoFilters() {
	}

	/**
	 * Selects string values that begin with {@code prefix}.
	 * <p>
	 * This is a range comparison rather than a {@code $regex} because a
	 * change-stream {@code $match} has no index-backed prefix optimization; the
	 * server evaluates it for each candidate event.
	 * <p>
	 * The prefix must be non-empty and end with a character below 0x7F, so its
	 * last byte can be incremented to form the next prefix.
	 *
	 * @throws IllegalArgumentException if the prefix is empty or its last
	 * character is not below 0x7F
	 */
	static Bson startsWithFilter(String field, String prefix) {
		if (prefix.isEmpty()) {
			throw new IllegalArgumentException("Prefix must not be empty");
		}
		char last = prefix.charAt(prefix.length() - 1);
		if (last >= 0x7F) {
			throw new IllegalArgumentException("Prefix must end with a character below 0x7F: " + prefix);
		}
		String upperBound = prefix.substring(0, prefix.length() - 1) + (char) (last + 1);
		return and(gte(field, prefix), lt(field, upperBound));
	}
}
