package works.bosk.example.control;

import works.bosk.example.control.state.Observation;

/**
 * The result of observing one child.
 */
public sealed interface ObserveResult {
	/**
	 * The child exists and here is its current state.
	 */
	record Present(Observation observation) implements ObserveResult {
	}

	/**
	 * The child does not exist.
	 */
	record Absent() implements ObserveResult {
	}

	/**
	 * The target confirmed that the child is unchanged since the entity tag supplied in the
	 * conditional GET.
	 */
	record NotModified() implements ObserveResult {
	}
}
