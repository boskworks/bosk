package works.bosk.dereferencers;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Type;
import works.bosk.ListingEntry;

import static java.util.Locale.ROOT;
import static works.bosk.ReferenceUtils.rawClass;

/**
 * A position-independent edge in the type graph: what a path segment means
 * when followed from a particular state-tree type.
 */
sealed interface PathEdge {
	/**
	 * @return the type of the value reached by this edge; primitive types are boxed
	 */
	Type targetType();

	/**
	 * @return the segment this edge contributes to the fully parameterized path;
	 * parameter segments are not guaranteed to be unique until duplicate parameters are disambiguated for the whole path
	 */
	String fullyParameterizedPathSegment();

	default Class<?> targetClass() {
		return rawClass(targetType());
	}

	/**
	 * @return the conventional parameter segment for entries of the given type, e.g. {@code -entry-}
	 */
	static String pathParameterSegment(Type type) {
		String name = rawClass(type).getSimpleName();
		return "-"
			+ name.substring(0, 1).toLowerCase(ROOT)
			+ name.substring(1)
			+ "-";
	}

	/**
	 * A path edge leading to an object that can be removed,
	 * as reported by {@link works.bosk.Reference#isDeletable()}.
	 */
	sealed interface DeletableEdge extends PathEdge {
	}

	/**
	 * An edge to a record component, carrying the method handles used by generated dereferencers to read and replace it.
	 * {@code accessorReturnType} is the accessor method's declared return type,
	 * used when boxing or unboxing its result,
	 * and {@code targetType} is the boxed type exposed by {@link #targetType()}.
	 */
	record ComponentEdge(
		String componentName,
		Type accessorReturnType,
		Type targetType,
		MethodHandle methodHandle_get,
		MethodHandle methodHandle_with
	) implements PathEdge {
		@Override
		public String fullyParameterizedPathSegment() {
			return componentName;
		}

		@Override
		public String toString() {
			return getClass().getSimpleName() + "(" + componentName + ")";
		}
	}

	record OptionalEdge(Type targetType, ComponentEdge componentEdge) implements DeletableEdge {
		@Override
		public String fullyParameterizedPathSegment() {
			return componentEdge.fullyParameterizedPathSegment();
		}

		@Override
		public String toString() {
			return getClass().getSimpleName() + "(" + componentEdge + ")";
		}
	}

	record PhantomEdge(Type targetType, String name) implements DeletableEdge {
		@Override
		public String fullyParameterizedPathSegment() {
			return name;
		}

		@Override
		public String toString() {
			return getClass().getSimpleName() + "(" + name + ")";
		}
	}

	record CatalogEntryEdge(Type targetType, String fullyParameterizedPathSegment) implements DeletableEdge {
		CatalogEntryEdge(Type targetType) {
			this(targetType, pathParameterSegment(targetType));
		}

		@Override
		public String toString() {
			return getClass().getSimpleName();
		}
	}

	record ListingEntryEdge(String fullyParameterizedPathSegment) implements DeletableEdge {
		ListingEntryEdge(Type entryType) {
			this(pathParameterSegment(entryType));
		}

		/**
		 * A reference to a listing entry points at a {@link ListingEntry},
		 * not the Listing's entry type.
		 */
		@Override
		public Type targetType() {
			return ListingEntry.class;
		}

		@Override
		public String toString() {
			return getClass().getSimpleName();
		}
	}

	record SideTableEntryEdge(Type targetType, String fullyParameterizedPathSegment) implements DeletableEdge {
		SideTableEntryEdge(Type keyType, Type targetType) {
			this(targetType, pathParameterSegment(keyType));
		}

		@Override
		public String toString() {
			return getClass().getSimpleName();
		}
	}

	/**
	 * A path segment naming a case of a {@link works.bosk.TaggedUnion}.
	 * <p>
	 * Not deletable: a union must always have exactly one case,
	 * so deleting the case itself is rejected.
	 * Its contents are ordinary nodes,
	 * and the edges beyond this one handle them normally.
	 */
	record TaggedUnionCaseEdge(String tag, Type targetType) implements PathEdge {
		@Override
		public String fullyParameterizedPathSegment() {
			return tag;
		}

		@Override
		public String toString() {
			return getClass().getSimpleName() + "(" + tag + ")";
		}
	}
}
