package works.bosk.drivers.mongo.internal;

import org.bson.BsonDocument;
import org.bson.BsonTimestamp;

/**
 * Describes how {@link ChangeReceiver} should open the next change stream cursor.
 * <p>
 * The current {@link ChangeListener} reports this value because the position
 * that can be resumed corresponds to the state the listener holds.
 */
sealed interface CursorStart {
	/**
	 * Starts a new cursor from now, without a saved position. The listener can
	 * use this to establish a format before events are processed.
	 */
	record Now() implements CursorStart {}

	/**
	 * Resumes from a snapshot time, including writes at or after that time.
	 */
	record AtTime(BsonTimestamp loadTime) implements CursorStart {}

	/**
	 * Resumes after an event that the listener has already processed.
	 */
	record AfterToken(BsonDocument resumeToken) implements CursorStart {}
}
