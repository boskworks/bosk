package works.bosk.drivers.mongo.internal;

import works.bosk.exceptions.FlushFailureException;

/**
 * The database content no longer matches this driver: the manifest or root is
 * missing, unreadable, or carries another epoch. Retrying the flush against the
 * same driver cannot help; the receiver must reload first.
 * <p>
 * It exists so {@link MainDriver#flush} can tell this from a transient database
 * failure: this takes the reload path, while a database failure retries without
 * disconnecting.
 */
class DatabaseContentException extends FlushFailureException {
	public DatabaseContentException(String message) {
		super(message);
	}

	public DatabaseContentException(String message, Throwable cause) {
		super(message, cause);
	}

	public DatabaseContentException(Throwable cause) {
		super(cause);
	}
}
