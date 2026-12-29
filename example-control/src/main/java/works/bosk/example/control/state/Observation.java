package works.bosk.example.control.state;

import works.bosk.Identifier;
import works.bosk.StateTreeNode;

/**
 * The last state observed from one external child. Observations are not configuration: they live
 * in the {@code observations} side table of {@link ControllerState}.
 *
 * @param value    the child's value
 * @param revision the controller-assigned revision stamp stored in the child
 * @param etag     the target's entity tag, used to fence conditional writes and reads
 */
public record Observation(String value, Identifier revision, String etag) implements StateTreeNode {
}
