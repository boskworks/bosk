package works.bosk.example.control.state;

import works.bosk.Entity;
import works.bosk.Identifier;

/**
 * One live controller replica. Membership is written state: a replica is live exactly when its row
 * is in the members catalog, so every replica derives the same owner from the same snapshot.
 */
public record Member(Identifier id) implements Entity {
}
