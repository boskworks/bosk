package works.bosk.dereferencers;

import java.lang.reflect.Type;
import java.util.List;
import works.bosk.Path;

import static works.bosk.dereferencers.PathEdge.DeletableEdge;

/**
 * Immutable result of analyzing a path.
 * <p>
 * A {@code PathInfo} describes the resolved edges, target type,
 * and fully parameterized segments of a path pattern.
 * The fully parameterized segments replace concrete parameter values with parameter segments
 * and disambiguate duplicate parameter names,
 * so they identify the path's structure independently of the concrete path values bound into it.
 */
final class PathInfo {
	private final List<String> fullyParameterizedSegments;
	private final List<PathEdge> edges;
	private final Type targetType;

	PathInfo(List<String> fullyParameterizedSegments, List<PathEdge> edges, Type targetType) {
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

	List<PathEdge> edges() {
		return edges;
	}

	Path fullyParameterizedPath() {
		return Path.of(fullyParameterizedSegments);
	}
}
