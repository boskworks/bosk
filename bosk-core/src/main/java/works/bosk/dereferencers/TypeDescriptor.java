package works.bosk.dereferencers;

import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import works.bosk.Catalog;
import works.bosk.Listing;
import works.bosk.Phantom;
import works.bosk.ReferenceUtils;
import works.bosk.SideTable;
import works.bosk.StateTreeNode;
import works.bosk.StateTreeSerializer;
import works.bosk.TaggedUnion;
import works.bosk.exceptions.InvalidTypeException;

import static java.util.Collections.unmodifiableMap;
import static works.bosk.Path.isParameterSegment;
import static works.bosk.ReferenceUtils.parameterType;
import static works.bosk.ReferenceUtils.resolveTypeVariables;
import static works.bosk.dereferencers.PathEdge.CatalogEntryEdge;
import static works.bosk.dereferencers.PathEdge.ComponentEdge;
import static works.bosk.dereferencers.PathEdge.ListingEntryEdge;
import static works.bosk.dereferencers.PathEdge.OptionalEdge;
import static works.bosk.dereferencers.PathEdge.PhantomEdge;
import static works.bosk.dereferencers.PathEdge.SideTableEntryEdge;
import static works.bosk.dereferencers.PathEdge.TaggedUnionCaseEdge;
import static works.bosk.util.ReflectionHelpers.boxedClass;

/**
 * A vertex in the type descriptor graph used to parse paths through the state tree.
 * It describes the legal outgoing path edges for one state-tree type.
 * <p>
 * Descriptors are immutable,
 * and edges store target {@link Type} values rather than other descriptors,
 * so recursive schemas do not require cyclic object graphs.
 * Container and tagged-union types have their own edges;
 * StateTreeNode records expose their record components; other classes are leaves.
 */
sealed interface TypeDescriptor {

	/**
	 * @return the edge for this segment. Record descriptors accept a record component name;
	 * catalog, listing, and side-table descriptors accept any segment as an entry identifier;
	 * tagged-union descriptors accept a case tag.
	 * @throws InvalidTypeException if the segment is not a legal next step from this type
	 */
	PathEdge edgeFor(String segment) throws InvalidTypeException;

	static TypeDescriptor of(Type type, ClassValue<ClassDescriptor> classDescriptors) throws InvalidTypeException {
		Class<?> raw = ReferenceUtils.rawClass(type);
		if (Catalog.class.isAssignableFrom(raw)) {
			return new CatalogDescriptor(parameterType(type, Catalog.class, 0));
		} else if (Listing.class.isAssignableFrom(raw)) {
			return new ListingDescriptor(parameterType(type, Listing.class, 0));
		} else if (SideTable.class.isAssignableFrom(raw)) {
			return new SideTableDescriptor(
				parameterType(type, SideTable.class, 0),
				parameterType(type, SideTable.class, 1));
		} else if (TaggedUnion.class.isAssignableFrom(raw)) {
			return new TaggedUnionDescriptor(type);
		} else if (StateTreeNode.class.isAssignableFrom(raw)) {
			return new RecordDescriptor(type, classDescriptors);
		} else {
			return new LeafDescriptor(raw);
		}
	}

	final class RecordDescriptor implements TypeDescriptor {
		private final Class<?> rawClass;
		private final Map<String, PathEdge> recordComponentEdges;

		RecordDescriptor(Type type, ClassValue<ClassDescriptor> classDescriptors) {
			this.rawClass = ReferenceUtils.rawClass(type);
			ClassDescriptor classDescriptor = classDescriptors.get(rawClass);
			Map<String, PathEdge> edges = new LinkedHashMap<>();
			for (ClassDescriptor.ComponentAccess access : classDescriptor.recordComponents()) {
				edges.put(access.name(), componentEdge(type, access));
			}
			this.recordComponentEdges = unmodifiableMap(edges);
		}

		@Override
		public PathEdge edgeFor(String segment) throws InvalidTypeException {
			if (isParameterSegment(segment)) {
				throw new InvalidTypeException("Invalid parameter location: expected a record component of " + rawClass.getSimpleName());
			}
			PathEdge edge = recordComponentEdges.get(segment);
			if (edge == null) {
				throw new InvalidTypeException("No record component \"" + segment + "\" in type " + rawClass.getSimpleName());
			}
			return edge;
		}

		private static PathEdge componentEdge(Type containingType, ClassDescriptor.ComponentAccess access) {
			Type accessorReturnType = resolveTypeVariables(access.genericType(), containingType);
			Type targetType = accessorReturnType instanceof Class<?> c ? boxedClass(c) : accessorReturnType;
			Class<?> targetClass = ReferenceUtils.rawClass(targetType);
			if (Phantom.class.isAssignableFrom(targetClass)) {
				return new PhantomEdge(parameterType(targetType, Phantom.class, 0), access.name());
			}
			ComponentEdge componentEdge = new ComponentEdge(
				access.name(), accessorReturnType, targetType,
				access.methodHandle_get(), access.methodHandle_with());
			if (Optional.class.isAssignableFrom(targetClass)) {
				return new OptionalEdge(parameterType(targetType, Optional.class, 0), componentEdge);
			} else {
				return componentEdge;
			}
		}
	}

	final class CatalogDescriptor implements TypeDescriptor {
		private final CatalogEntryEdge entryEdge;

		CatalogDescriptor(Type entryType) {
			this.entryEdge = new CatalogEntryEdge(entryType);
		}

		@Override
		public PathEdge edgeFor(String segment) {
			return entryEdge;
		}
	}

	final class ListingDescriptor implements TypeDescriptor {
		private final ListingEntryEdge entryEdge;

		ListingDescriptor(Type entryType) {
			this.entryEdge = new ListingEntryEdge(entryType);
		}

		@Override
		public PathEdge edgeFor(String segment) {
			return entryEdge;
		}
	}

	final class SideTableDescriptor implements TypeDescriptor {
		private final SideTableEntryEdge entryEdge;

		SideTableDescriptor(Type keyType, Type valueType) {
			this.entryEdge = new SideTableEntryEdge(keyType, valueType);
		}

		@Override
		public PathEdge edgeFor(String segment) {
			return entryEdge;
		}
	}

	final class TaggedUnionDescriptor implements TypeDescriptor {
		private final Class<?> caseStaticClass;
		private final Map<String, PathEdge> caseEdges;

		TaggedUnionDescriptor(Type type) throws InvalidTypeException {
			Type caseSupertype = parameterType(type, TaggedUnion.class, 0);
			this.caseStaticClass = ReferenceUtils.rawClass(caseSupertype);
			Map<String, Type> typeMap = StateTreeSerializer.getTaggedUnionCaseMap(caseStaticClass);
			Map<String, PathEdge> edges = new LinkedHashMap<>();
			for (Map.Entry<String, Type> entry : typeMap.entrySet()) {
				edges.put(entry.getKey(), new TaggedUnionCaseEdge(
					entry.getKey(),
					resolveTypeVariables(entry.getValue(), caseSupertype)));
			}
			this.caseEdges = unmodifiableMap(edges);
		}

		@Override
		public PathEdge edgeFor(String segment) throws InvalidTypeException {
			PathEdge edge = caseEdges.get(segment);
			if (edge == null) {
				throw new InvalidTypeException("Invalid tag \"" + segment + "\" for TaggedUnion<"
					+ caseStaticClass.getSimpleName() + ">: expected one of " + caseEdges.keySet());
			}
			return edge;
		}
	}

	final class LeafDescriptor implements TypeDescriptor {
		private final Class<?> rawClass;

		LeafDescriptor(Class<?> rawClass) {
			this.rawClass = rawClass;
		}

		@Override
		public PathEdge edgeFor(String segment) throws InvalidTypeException {
			throw new InvalidTypeException("Can't reference contents of " + rawClass.getSimpleName());
		}
	}
}
