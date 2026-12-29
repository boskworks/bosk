package works.bosk.example.control;

import java.util.Optional;

/**
 * What a conditional write told us about its outcome.
 */
public sealed interface WriteResult {
	/**
	 * The target reported success (for example 200, 201, or 204). No confirmation read is needed.
	 * The entity tag is present if the response supplied one.
	 */
	record Applied(Optional<String> etag) implements WriteResult {
	}

	/**
	 * The target definitively did not apply the write (for example 412 or 409). The prompt path may
	 * re-observe and retry without risking a duplicate write.
	 */
	record NotApplied() implements WriteResult {
	}

	/**
	 * The outcome is unknown (for example 202, a timeout, or a lost response). Do not assume the
	 * write applied and do not retry immediately; the next observation is the confirmation.
	 */
	record Unknown() implements WriteResult {
	}

	static WriteResult applied(Optional<String> etag) {
		return new Applied(etag);
	}

	static WriteResult notApplied() {
		return new NotApplied();
	}

	static WriteResult unknown() {
		return new Unknown();
	}
}
