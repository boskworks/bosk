package works.bosk.dereferencers;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;
import works.bosk.Path;

import static works.bosk.dereferencers.PathEdge.DeletableEdge;

/**
 * Immutable result of analyzing a path against a source type.
 * <p>
 * A {@code PathInfo} describes the source type, target type, resolved edges,
 * and fully parameterized segments of a path pattern.
 * The fully parameterized segments replace concrete parameter values with parameter segments
 * and disambiguate duplicate parameter names,
 * so they identify the path's structure independently of the concrete path values bound into it.
 * <p>
 * Two {@code PathInfo} objects are equal when their source type and fully parameterized segments are equal;
 * those two values determine the target type and resolved edges.
 * <p>
 * This is a class rather than a record because only those two values participate in equality,
 * and the source type and resolved edges are package-private details.
 */
public final class PathInfo {
	private final Type sourceType;
	private final List<String> fullyParameterizedSegments;
	private final List<PathEdge> edges;
	private final Type targetType;

	PathInfo(Type sourceType, List<String> fullyParameterizedSegments, List<PathEdge> edges, Type targetType) {
		this.sourceType = sourceType;
		this.fullyParameterizedSegments = List.copyOf(fullyParameterizedSegments);
		this.edges = List.copyOf(edges);
		this.targetType = targetType;
	}

	/**
	 * @return the type reached at the end of this path
	 */
	public Type targetType() {
		return targetType;
	}

	/**
	 * @return true if a reference with this path is deletable,
	 * independent of whether the target exists
	 */
	public boolean isDeletable() {
		return !edges.isEmpty() && edges.getLast() instanceof DeletableEdge;
	}

	Type sourceType() {
		return sourceType;
	}

	List<PathEdge> edges() {
		return edges;
	}

	Path fullyParameterizedPath() {
		return Path.of(fullyParameterizedSegments);
	}

	@Override
	public boolean equals(Object obj) {
		return obj instanceof PathInfo other
			&& sourceType.equals(other.sourceType)
			&& fullyParameterizedSegments.equals(other.fullyParameterizedSegments);
	}

	@Override
	public int hashCode() {
		return Objects.hash(sourceType, fullyParameterizedSegments);
	}

	@Override
	public String toString() {
		return fullyParameterizedPath().toString();
	}
}
