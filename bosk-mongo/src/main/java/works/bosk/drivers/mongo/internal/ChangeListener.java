package works.bosk.drivers.mongo.internal;

import com.mongodb.client.model.changestream.ChangeStreamDocument;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.bson.BsonDocument;
import works.bosk.BoskDriver;

/**
 * Used by {@link ChangeReceiver} to delegate handling of events to other components.
 * <p>
 * The listener is opinionated about the events it consumes. Returning normally
 * from {@link #onEvent} means the event was consumed; throwing means the
 * receiver cannot assume the event was consumed.
 * <p>
 * Meeting the ordering guarantees of {@link works.bosk.BoskDriver BoskDriver}
 * is simplified tremendously if all change events are processed by the same thread,
 * and we use the {@code ChangeReceiver} thread for that purpose,
 * yet we don't want to cram all the event handling logic
 * into {@code ChangeReceiver} itself.
 */
interface ChangeListener {

	/**
	 * Called when the change stream connection to MongoDB has been established.
	 * Throws a rich variety of exceptions that the {@link ChangeReceiver} is prepared to handle.
	 */
	void onConnectionSucceeded() throws
		FailedMongoClientSessionException,
		InitialStateException,
		InterruptedException,
		InvalidCollectionContentsException,
		IOException,
		TimeoutException,
		UnrecognizedFormatException;

	/**
	 * Processes a change event, accepting any event kind it is prepared to see and
	 * throwing {@link UnprocessableEventException} for one it is not.
	 */
	void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException;

	/**
	 * @throws DownstreamInitialStateException if {@link BoskDriver#initialState}
	 * is still underway but the downstream driver fails to provide an initial state.
	 */
	void onConnectionFailed(Exception cause) throws DownstreamInitialStateException;

	void onDisconnect(Throwable e);
}
