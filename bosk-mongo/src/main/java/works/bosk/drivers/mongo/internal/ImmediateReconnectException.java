package works.bosk.drivers.mongo.internal;

import works.bosk.drivers.mongo.exceptions.DisconnectedException;

/**
 * A {@link DisconnectedException} meaning the driver's view is stale because of a
 * format change, so reconnecting immediately is appropriate and a flush should
 * fail rather than be reported as retryable later.
 * <p>
 * Throw this only when you're confident that reconnecting won't itself cause the
 * same condition to reoccur immediately, or else you can end up with a rapid
 * reconnect spin loop.
 * <p>
 * This is an internal signal used by {@link DisconnectedDriver}, not part of the
 * public API.
 */
class ImmediateReconnectException extends DisconnectedException {
	public ImmediateReconnectException(Throwable cause) {
		super(cause);
	}
}
