package works.bosk.example.control.boskchild;

import works.bosk.Entity;
import works.bosk.Identifier;

/**
 * A controllable node in the Bosk child service.
 *
 * <p>
 * Its identity is the controller-chosen catalog id, addressed by path under {@code /children}.
 * {@code revision} is the controller-assigned desired-state stamp; the Bosk maintenance API exposes
 * it as the node's strong ETag and evaluates {@code If-Match} against it. {@code value} is the
 * controlled state.
 */
public record ControlledChild(Identifier id, String value, Identifier revision) implements Entity {
}
