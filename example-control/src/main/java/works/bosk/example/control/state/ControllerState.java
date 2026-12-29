package works.bosk.example.control.state;

import works.bosk.Catalog;
import works.bosk.SideTable;
import works.bosk.StateTreeNode;

/**
 * The replicated state of a controller cluster.
 *
 * <p>
 * State is arranged by who modifies it:
 * <ul>
 *     <li>{@code setpoints} is configuration: the desired state supplied through the controller's
 *     ingress;</li>
 *     <li>{@code members} is the written membership configuration from which ownership is
 *     derived;</li>
 *     <li>{@code observations} is observations: the last state seen from each external child,
 *     including its entity tag. Replicas write their observations here so that every replica,
 *     including a new owner after a handoff, can decide what to do from its own snapshot.</li>
 * </ul>
 * Decisions, such as which replica owns a child or whether a child is converged with its setpoint,
 * are not stored; they are pure functions of this state.
 */
public record ControllerState(
	Catalog<Setpoint> setpoints,
	Catalog<Member> members,
	SideTable<Setpoint, Observation> observations
) implements StateTreeNode {
}
