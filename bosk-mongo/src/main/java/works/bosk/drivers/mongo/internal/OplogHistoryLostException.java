package works.bosk.drivers.mongo.internal;

import works.bosk.exceptions.FlushFailureException;

/**
 * The oplog no longer contains the history the flush needs: its starting point
 * has aged out. Retrying against the same barrier cannot succeed; the receiver
 * must reload, which advances its frontier, before a flush can work again.
 */
class OplogHistoryLostException extends FlushFailureException {
	public OplogHistoryLostException(String message) {
		super(message);
	}

	public OplogHistoryLostException(String message, Throwable cause) {
		super(message, cause);
	}

	public OplogHistoryLostException(Throwable cause) {
		super(cause);
	}
}
