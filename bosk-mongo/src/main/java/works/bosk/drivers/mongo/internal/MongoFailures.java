package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoBulkWriteException;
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
import com.mongodb.bulk.WriteConcernError;
import java.util.Set;

import static com.mongodb.MongoException.RETRYABLE_ERROR_LABEL;
import static com.mongodb.MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL;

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
		if (e instanceof MongoBulkWriteException bulk) {
			if (hasRetryableLabel(bulk)
				|| bulk.getWriteErrors().stream().anyMatch(error -> isTransientCode(error.getCode()))) {
				return true;
			} else {
				WriteConcernError writeConcernError = bulk.getWriteConcernError();
				return writeConcernError != null && isTransientCode(writeConcernError.getCode());
			}
		} else if (hasRetryableLabel(e)) {
			return true;
		} else {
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
				default -> isTransientCode(e.getCode());
			};
		}
	}

	private static boolean hasRetryableLabel(MongoException e) {
		return e.hasErrorLabel(RETRYABLE_WRITE_ERROR_LABEL)
			|| e.hasErrorLabel(TRANSIENT_TRANSACTION_ERROR_LABEL)
			|| e.hasErrorLabel(RETRYABLE_ERROR_LABEL);
	}

	private static boolean isTransientCode(int code) {
		return TRANSIENT_SERVER_CODES.contains(code);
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
	 * Whether MongoDB rejected the change stream's saved position, so the stream
	 * cannot continue from it.
	 * <p>
	 * These are the failures whose error code means the saved resume token or
	 * operation time is unusable: {@code InvalidResumeToken} (260),
	 * {@code ChangeStreamFatalError} (280), and {@code ChangeStreamHistoryLost}
	 * (286). Most other failures leave the saved position usable: a timeout or
	 * step-down can clear, and an authorization error says nothing about the
	 * position itself.
	 */
	static boolean isNonResumableChangeStreamError(MongoException e) {
		return switch (e.getCode()) {
			case INVALID_RESUME_TOKEN, CHANGE_STREAM_FATAL_ERROR, CHANGE_STREAM_HISTORY_LOST -> true;
			default -> false;
		};
	}

	/**
	 * MongoDB's error code for a malformed or unrecognized resume token.
	 */
	static final int INVALID_RESUME_TOKEN = 260;

	/**
	 * MongoDB's error code for a fatal change-stream error that MongoDB
	 * classifies as non-resumable, including a resume point that is no longer
	 * available.
	 */
	static final int CHANGE_STREAM_FATAL_ERROR = 280;

	/**
	 * MongoDB's error code for a change stream whose resume point has aged out
	 * of the oplog.
	 */
	static final int CHANGE_STREAM_HISTORY_LOST = 286;

	/**
	 * The client library's label for a write that may succeed if retried.
	 * The library doesn't expose a public constant for it.
	 */
	private static final String RETRYABLE_WRITE_ERROR_LABEL = "RetryableWriteError";

	/**
	 * Server error codes that a step-down or recovery can produce. These can
	 * arrive wrapped in a write or bulk-write exception whose class doesn't
	 * identify them.
	 */
	private static final Set<Integer> TRANSIENT_SERVER_CODES = Set.of(
		91,		// ShutdownInProgress
		189,	// PrimarySteppedDown
		10058,	// NotMasterNoSlaveOk
		10107,	// NotWritablePrimary
		11600,	// InterruptedAtShutdown
		11602,	// InterruptedDueToReplStateChange
		13435,	// NotPrimaryNoSecondaryOk
		13436,	// NotMasterOrSecondary
		WRITE_CONFLICT_CODE
	);
}
