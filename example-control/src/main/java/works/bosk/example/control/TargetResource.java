package works.bosk.example.control;

import java.io.IOException;
import java.util.Optional;
import works.bosk.Identifier;
import works.bosk.example.control.state.Observation;

/**
 * The port through which controllers drive one kind of child.
 *
 * <p>
 * Implementations map the target's protocol onto {@link ObserveResult} and {@link WriteResult}.
 * The controller does not branch on protocol details: it only knows whether a write was applied,
 * definitively not applied, or unknown.
 */
public interface TargetResource {
	/**
	 * Observes a child, optionally conditionally on the entity tag of a state we already hold.
	 *
	 * @param id             the child to observe
	 * @param knownEtag      the entity tag to send in {@code If-None-Match}, or empty for an
	 *                       unconditional read
	 * @param cacheControl whether any view is acceptable or the target should make the view fresh
	 * @return the observation, or {@link ObserveResult.NotModified} if the target answered 304
	 * @throws IOException if the child could not be observed; this is an unknown, not evidence that
	 *                     the child needs a write
	 */
	ObserveResult observe(Identifier id, Optional<String> knownEtag, CacheControl cacheControl) throws IOException;

	/**
	 * Creates a child that is currently absent.
	 */
	WriteResult create(Identifier id, String value, Identifier revision);

	/**
	 * Replaces an existing child, fenced on the entity tag in {@code observed}.
	 */
	WriteResult update(Identifier id, Observation observed, String value, Identifier revision);

	/**
	 * Deletes an existing child, fenced on the entity tag in {@code observed}.
	 */
	WriteResult delete(Identifier id, Observation observed);
}
