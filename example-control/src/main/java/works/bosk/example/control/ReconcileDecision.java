package works.bosk.example.control;

import java.util.Optional;
import works.bosk.example.control.state.Observation;
import works.bosk.example.control.state.Setpoint;

/**
 * A pure decision about what reconciliation should do for one child, computed from configuration
 * (the setpoint) and observation. It performs no I/O.
 */
public record ReconcileDecision(Action action) {
	public enum Action {
		/** The child is already at the desired state. */
		NONE,
		/** The child is absent and should be created. */
		CREATE,
		/** The child exists and should be replaced with the desired value. */
		UPDATE,
		/** The child exists and should be deleted. */
		DELETE
	}

	public static ReconcileDecision decide(Setpoint setpoint, Optional<Observation> observation) {
		if (setpoint.deleted()) {
			return new ReconcileDecision(observation.isPresent() ? Action.DELETE : Action.NONE);
		}
		if (observation.isEmpty()) {
			return new ReconcileDecision(Action.CREATE);
		}
		return new ReconcileDecision(isConverged(observation.get(), setpoint) ? Action.NONE : Action.UPDATE);
	}

	/**
	 * A child is converged when both its revision and its value equal the setpoint's. Revisions are
	 * opaque identifiers compared only for equality, so the controller makes no assumption about
	 * their format or ordering.
	 */
	public static boolean isConverged(Observation observation, Setpoint setpoint) {
		return observation.revision().equals(setpoint.revision())
			&& observation.value().equals(setpoint.value().orElseThrow());
	}
}
