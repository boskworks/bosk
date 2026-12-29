package works.bosk.example.control;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import works.bosk.Identifier;

/**
 * Chooses an owner for each child by highest-random-weight hashing, also known as rendezvous
 * hashing: each pair of a child and a member is hashed to a score, and the member with the highest
 * score owns it.
 *
 * <p>
 * Every replica that sees the same live set computes the same owner. Ownership is a preference for
 * the prompt path; the continuous loop is the backstop, so ownership is checked again at execution
 * time rather than trusted from when work was enqueued.
 */
public final class Ownership {
	private Ownership() {
	}

	/**
	 * Ranks the live members from most to least preferred as owner of the given child.
	 *
	 * <p>
	 * The ranking is deterministic: given the same child and member set, every replica produces the
	 * same order. Ties in hash score are broken by member id so the order is total and stable.
	 *
	 * @return the members in descending order of preference; empty if there are no members
	 */
	public static List<Identifier> rank(Identifier childId, Collection<Identifier> liveMembers) {
		List<Identifier> result = new ArrayList<>(liveMembers);
		result.sort((a, b) -> {
			int byScore = Long.compare(score(childId, b), score(childId, a));
			if (byScore != 0) {
				return byScore;
			}
			return a.toString().compareTo(b.toString());
		});
		return result;
	}

	/**
	 * Returns the preferred owner of the given child, which is the first member in its
	 * {@link #rank ranking}.
	 *
	 * @return the owner, or null if there are no live members
	 */
	public static Identifier owner(Identifier childId, Collection<Identifier> liveMembers) {
		List<Identifier> ranked = rank(childId, liveMembers);
		return ranked.isEmpty() ? null : ranked.getFirst();
	}

	static long score(Identifier childId, Identifier member) {
		return mix64(childId.toString().hashCode() * 0x9E3779B97F4A7C15L ^ member.toString().hashCode());
	}

	static long mix64(long z) {
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}
}
