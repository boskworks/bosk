package works.bosk.example.control;

/**
 * How an observation may be served, named after the HTTP {@code Cache-Control} header it maps to.
 */
public enum CacheControl {
	/**
	 * No special requirement: any view the target can serve is acceptable. A stale view is safe
	 * because writes are fenced.
	 */
	DEFAULT,
	/**
	 * Ask the target to revalidate or flush before reading so the observation reflects at least
	 * the target's authoritative state, like {@code Cache-Control: no-cache}. This escapes a
	 * persistently stale serving replica.
	 */
	NO_CACHE
}
