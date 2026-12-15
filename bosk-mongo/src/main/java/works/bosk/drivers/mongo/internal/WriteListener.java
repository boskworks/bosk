package works.bosk.drivers.mongo.internal;

import org.bson.conversions.Bson;

/**
 * Lets tests observe a database write after it has executed. Throwing from
 * {@link #afterWrite} simulates a failure whose outcome is unknown: the write
 * may already have applied even though the caller sees an exception.
 * <p>
 * Installed via {@link TestProbes#withWriteListener(WriteListener)}.
 */
@FunctionalInterface
public interface WriteListener {
	/**
	 * @param filter the filter identifying the document(s) being written,
	 * or, for an {@code insertOne}, a filter matching the inserted document's {@code _id}
	 */
	void afterWrite(Bson filter);

	static WriteListener identity() {
		return filter -> {};
	}
}
