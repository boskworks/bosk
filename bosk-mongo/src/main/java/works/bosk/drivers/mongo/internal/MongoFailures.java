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

	/**
	 * The server's {@code WriteConflict} error code, from
	 * <a href="https://www.mongodb.com/docs/manual/reference/error-codes/">MongoDB's error codes table</a>.
	 * The client library has no constant for it. We need the code as well as the
	 * transient-transaction-error label because the library attaches that label
	 * to connectivity failures too.
	 */
	static final int WRITE_CONFLICT_CODE = 112;

	/**
	 * MongoDB's error code for a change stream whose resume point has aged out
	 * of the oplog.
	 */
	static final int CHANGE_STREAM_HISTORY_LOST = 286;
}
