package works.bosk.example.control.state;

import java.util.Optional;
import works.bosk.Entity;
import works.bosk.Identifier;

/**
 * The setpoint for one controllable child: what the controller wants the child's state to be.
 *
 * <p>
 * Revisions are opaque identifiers compared only for equality. An empty value means the desired
 * state is for the child to be absent.
 */
public record Setpoint(Identifier id, Identifier revision, Optional<String> value) implements Entity {
	public boolean deleted() {
		return value.isEmpty();
	}
}
