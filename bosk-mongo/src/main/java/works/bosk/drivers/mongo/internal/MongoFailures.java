package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoConnectionPoolClearedException;
import com.mongodb.MongoCursorNotFoundException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoStalePrimaryException;
import com.mongodb.MongoTimeoutException;

/**
 * Classifies MongoDB failures by what a retry can achieve.
 */
final class MongoFailures {
	private MongoFailures() {
	}

	/**
	 * Whether retrying may succeed.
	 * True for failures whose cause can clear before the next attempt:
	 * a timeout, an expired cursor, a step-down, or a server that is recovering.
	 * False for errors caused by the request itself,
	 * like an invalid command or a permission error,
	 * which the server will reject the same way every time.
	 */
	static boolean isTransient(MongoException e) {
		return switch (e) {
			case MongoTimeoutException _,
				MongoSocketException _,
				MongoConnectionPoolClearedException _,
				MongoNotPrimaryException _,
				MongoNodeIsRecoveringException _,
				MongoServerUnavailableException _,
				MongoStalePrimaryException _,
				MongoCursorNotFoundException _,
				MongoExecutionTimeoutException _ -> true;
			default -> false;
		};
	}
}
