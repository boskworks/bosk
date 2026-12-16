package works.bosk.exceptions;

import java.time.Duration;

import static java.util.Objects.requireNonNull;

/**
 * Indicates that an update could not be completed because a transient condition
 * outlasted the driver's retry budget, but a later attempt may succeed. This
 * includes transaction write conflicts and transient database failures such as
 * a step-down or a timeout.
 * <p>
 * The update may already have been applied. In particular, when a transient
 * failure happens after a write was dispatched, the driver reports it this way
 * instead of retrying, because it cannot know whether the write took effect.
 * Callers should consider whether retrying is safe for their operation.
 * <p>
 * This is the update counterpart to {@link RetryableFlushException}. It is
 * unchecked because update methods such as
 * {@link works.bosk.BoskDriver#submitReplacement} do not declare checked
 * exceptions. {@link #retryAfter()} is an estimate of how long to wait before
 * retrying; it is a hint, not a promise that a retry will succeed.
 */
public class RetryableUpdateException extends RuntimeException {
	private final Duration retryAfter;

	public RetryableUpdateException(String message, Duration retryAfter) {
		super(message);
		this.retryAfter = requireNonNull(retryAfter);
	}

	public RetryableUpdateException(String message, Duration retryAfter, Throwable cause) {
		super(message, cause);
		this.retryAfter = requireNonNull(retryAfter);
	}

	public RetryableUpdateException(Duration retryAfter, Throwable cause) {
		super(cause);
		this.retryAfter = requireNonNull(retryAfter);
	}

	/**
	 * @return the driver's estimate of how long to wait before retrying
	 */
	public Duration retryAfter() {
		return retryAfter;
	}
}
