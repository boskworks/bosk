package works.bosk.dereferencers;

import java.lang.classfile.CodeBuilder;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Value;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.Catalog;
import works.bosk.Listing;
import works.bosk.ListingEntry;
import works.bosk.Path;
import works.bosk.Phantom;
import works.bosk.Reference;
import works.bosk.ReferenceUtils;
import works.bosk.SideTable;
import works.bosk.StateTreeNode;
import works.bosk.StateTreeSerializer;
import works.bosk.TaggedUnion;
import works.bosk.bytecode.Currier;
import works.bosk.bytecode.GeneratedClass;
import works.bosk.exceptions.InvalidTypeException;

import static java.lang.classfile.TypeKind.REFERENCE;
import static java.lang.invoke.MethodHandles.collectArguments;
import static java.lang.invoke.MethodHandles.permuteArguments;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Collections.synchronizedList;
import static java.util.Collections.synchronizedMap;
import static java.util.Locale.ROOT;
import static java.util.stream.Collectors.joining;
import static works.bosk.Path.isParameterSegment;
import static works.bosk.ReferenceUtils.getterMethod;
import static works.bosk.ReferenceUtils.gettersForConstructorParameters;
import static works.bosk.ReferenceUtils.parameterType;
import static works.bosk.ReferenceUtils.rawClass;
import static works.bosk.ReferenceUtils.resolveTypeVariables;
import static works.bosk.bytecode.Codegen.autoBox;
import static works.bosk.bytecode.Codegen.autoUnbox;
import static works.bosk.bytecode.Codegen.castTo;
import static works.bosk.bytecode.Codegen.invoke;
import static works.bosk.bytecode.Codegen.invokeExact;
import static works.bosk.bytecode.Codegen.lineInfo;
import static works.bosk.bytecode.GeneratedClass.here;
import static works.bosk.dereferencers.DereferencerMethods.CATALOG_GET;
import static works.bosk.dereferencers.DereferencerMethods.CATALOG_WITH;
import static works.bosk.dereferencers.DereferencerMethods.CATALOG_WITHOUT;
import static works.bosk.dereferencers.DereferencerMethods.INVALID_WITHOUT;
import static works.bosk.dereferencers.DereferencerMethods.LISTING_GET;
import static works.bosk.dereferencers.DereferencerMethods.LISTING_WITH;
import static works.bosk.dereferencers.DereferencerMethods.LISTING_WITHOUT;
import static works.bosk.dereferencers.DereferencerMethods.OPTIONAL_EMPTY;
import static works.bosk.dereferencers.DereferencerMethods.OPTIONAL_OF;
import static works.bosk.dereferencers.DereferencerMethods.OPTIONAL_OR_THROW;
import static works.bosk.dereferencers.DereferencerMethods.REFERENCE_ID_AT;
import static works.bosk.dereferencers.DereferencerMethods.SIDE_TABLE_GET;
import static works.bosk.dereferencers.DereferencerMethods.SIDE_TABLE_WITH;
import static works.bosk.dereferencers.DereferencerMethods.SIDE_TABLE_WITHOUT;
import static works.bosk.dereferencers.DereferencerMethods.TAGGED_UNION_VALUE;
import static works.bosk.dereferencers.DereferencerMethods.TAGGED_UNION_WITH;
import static works.bosk.dereferencers.DereferencerMethods.TAG_CHECK;
import static works.bosk.dereferencers.DereferencerMethods.THROW_CANNOT_DELETE_TAGGED_UNION_CASE;
import static works.bosk.dereferencers.DereferencerMethods.THROW_CANNOT_REPLACE_PHANTOM;
import static works.bosk.dereferencers.DereferencerMethods.THROW_NONEXISTENT_ENTRY;
import static works.bosk.util.ReflectionHelpers.boxedClass;

/**
 * Compiles {@link Path} objects into {@link Dereferencer}s for a given source {@link Type}.
 *
 * <p>
 * <em>Implementation note:</em> This class has some pretty deep inner-class nesting, because
 * a lot of these classes need context from their outer class. Some could be written another way;
 * others really can't. Whether you find this objectionable depends on your level of distaste
 * for inner classes.
 */
public final class PathCompiler {
	private final Type sourceType;
	private final Map<Path, DereferencerBuilder> memoizedBuilders = synchronizedMap(new WeakHashMap<>());
	private final Map<DereferencerBuilder, Dereferencer> memoizedDereferencers = synchronizedMap(new WeakHashMap<>());

	private PathCompiler(Type sourceType) {
		this.sourceType = sourceType;
	}

	/**
	 * The weak hashmaps are a bit too weak. We can't use normal maps because there
	 * could be an unlimited number of different Paths, so that would be a memory leak.
	 * But if the builders for parameterized paths get collected, then they won't be
	 * reused as they should be, and performance could suffer dramatically due to
	 * unnecessary compilation and class loading overhead.
	 *
	 * <p>
	 * As a compromise, we keep alive all fully parameterized paths here to make
	 * sure their dereferencers don't get collected. In the absence of recursive
	 * data structures, any one bosk has only a finite variety of possible fully
	 * parameterized paths, so this list has a bounded size.
	 */
	private final List<Path> keepAliveFullyParameterizedPaths = pathList();

	private static final Map<Type, PathCompiler> compilersByType = new ConcurrentHashMap<>();

	public static PathCompiler withSourceType(Type sourceType) {
		/* We instantiate just one PathCompiler per sourceType.

		PathCompiler takes a few seconds to warm up because of all
		the class loading.  This generally doesn't matter in
		production, because you have a small number of Bosks
		(usually just one) and once it warms up, it's fast.
		But for unit tests, we make hundreds of Bosks, so sharing
		their PathCompilers makes the tests much, much faster.
		 */
		return compilersByType.computeIfAbsent(sourceType, PathCompiler::new);
	}

	public Dereferencer compiled(Path path) throws InvalidTypeException {
		return memoizedDereferencers.computeIfAbsent(builderFor(path), DereferencerBuilder::buildInstance);
	}

	public Path fullyParameterizedPathOf(Path path) throws InvalidTypeException {
		return builderFor(path).fullyParameterizedPath();
	}

	public Type targetTypeOf(Path path) throws InvalidTypeException {
		return builderFor(path).targetType();
	}

	/**
	 * @return true if a reference with the given {@code path} is deletable,
	 * independent of whether the target exists
	 */
	public boolean isDeletable(Path path) {
		try {
			return builderFor(path).isDeletable();
		} catch (InvalidTypeException e) {
			return false;
		}
	}

	private DereferencerBuilder builderFor(Path path) throws InvalidTypeException {
		// We'd like to use computeIfAbsent for this, but we can't,
		// because in some cases we need to add two entries to the map
		// (for the given path and the fully parameterized one)
		// and computeIfAbsent can't do that.
		DereferencerBuilder result = memoizedBuilders.get(path);
		if (result == null) {
			result = getOrCreateBuilder(path);
			DereferencerBuilder previous = memoizedBuilders.putIfAbsent(path, result);
			if (previous != null) {
				// Must not switch to a new DereferencerBuilder, even if it's equivalent.
				// We guarantee that we'll always use the same one.
				return previous;
			}
		}
		return result;
	}

	/**
	 * Note: also memoizes the resulting builder under the fully parameterized path
	 * if different from the given path.
	 */
	private DereferencerBuilder getOrCreateBuilder(Path path) throws InvalidTypeException {
		if (path.isEmpty()) {
			return ROOT_BUILDER;
		} else {
			StepwiseDereferencerBuilder candidate = new StepwiseDereferencerBuilder(path, here());

			// If there's already an equivalent one filed under
			// the fully parameterized path, reuse that instead;
			// else, file our candidate under that path.
			Path fullyParameterizedPath = candidate.fullyParameterizedPath();
			DereferencerBuilder result = memoizedBuilders.computeIfAbsent(fullyParameterizedPath, x -> candidate);
			if (result == candidate) {
				// Keep this dereferencer from being collected, so it can be reused
				keepAliveFullyParameterizedPaths.add(fullyParameterizedPath);
			}
			return result;
		}
	}

	/**
	 * A position-independent edge in the type graph: what a path segment means
	 * when followed from a particular state-tree type.
	 */
	private sealed interface PathEdge {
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
	}

	/**
	 * A path edge leading to an object that can be removed,
	 * as reported by {@link works.bosk.Reference#isDeletable()}.
	 */
	private sealed interface DeletableEdge extends PathEdge {
	}

	/**
	 * Implements {@link DereferencerBuilder} by analyzing a path into resolved
	 * {@link PathEdge}s and generating the {@link Dereferencer} methods from them.
	 */
	private final class StepwiseDereferencerBuilder implements DereferencerBuilder {
		final List<PathEdge> edges;
		private final Path fullyParameterizedPath;
		private final Type targetType;
		private final StackWalker.StackFrame sourceFileOrigin;
		private final Currier currier = new Currier();

		//
		// Construction
		//

		public StepwiseDereferencerBuilder(Path path, StackWalker.StackFrame sourceFileOrigin) throws InvalidTypeException {
			assert !path.isEmpty();
			this.sourceFileOrigin = sourceFileOrigin;
			edges = new ArrayList<>();
			Type currentType = sourceType;
			for (int i = 0; i < path.length(); i++) {
				PathEdge edge = newSegmentEdge(currentType, path.segment(i));
				edges.add(edge);
				currentType = edge.targetType();
			}
			LOGGER.debug("Steps for {}: {}", path, edges);
			this.fullyParameterizedPath = computeFullyParameterizedPath();
			this.targetType = edges.getLast().targetType();
		}

		@Override
		public Dereferencer buildInstance() {
			return GeneratedClass.instantiate("DEREFERENCER", DereferencerRuntime.class, rawClass(sourceType).getClassLoader(), sourceFileOrigin, currier, cb -> {
				cb.withMethodBody("get", GeneratedClass.mtd(Object.class, Object.class, Reference.class), PUBLIC.mask(), codeBuilder -> {
					lineInfo(codeBuilder, sourceFileOrigin);
					generate_get(codeBuilder);
					codeBuilder.areturn();
				});

				cb.withMethodBody("with", GeneratedClass.mtd(Object.class, Object.class, Reference.class, Object.class), PUBLIC.mask(), codeBuilder -> {
					lineInfo(codeBuilder, sourceFileOrigin);
					generate_with(codeBuilder);
					codeBuilder.areturn();
				});

				cb.withMethodBody("without", GeneratedClass.mtd(Object.class, Object.class, Reference.class), PUBLIC.mask(), codeBuilder -> {
					lineInfo(codeBuilder, sourceFileOrigin);
					generate_without(codeBuilder);
					codeBuilder.areturn();
				});
			});
		}

		/**
		 * @param currentType the type within which {@code segment} is defined
		 */
		private PathEdge newSegmentEdge(Type currentType, String segment) throws InvalidTypeException {
			Class<?> currentClass = rawClass(currentType);
			if (Catalog.class.isAssignableFrom(currentClass)) {
				return new CatalogEntryEdge(parameterType(currentType, Catalog.class, 0));
			} else if (Listing.class.isAssignableFrom(currentClass)) {
				return new ListingEntryEdge(parameterType(currentType, Listing.class, 0));
			} else if (SideTable.class.isAssignableFrom(currentClass)) {
				Type keyType = parameterType(currentType, SideTable.class, 0);
				Type targetType = parameterType(currentType, SideTable.class, 1);
				return new SideTableEntryEdge(keyType, targetType);
			} else if (TaggedUnion.class.isAssignableFrom(currentClass)) {
				Type caseSupertype = parameterType(currentType, TaggedUnion.class, 0);
				Class<?> caseStaticClass = rawClass(caseSupertype);
				Map<String, Type> typeMap = StateTreeSerializer.getTaggedUnionCaseMap(caseStaticClass);
				Type targetType = typeMap.get(segment);
				if (targetType == null) {
					throw new InvalidTypeException("Invalid tag \"" + segment + "\" for TaggedUnion<" + caseStaticClass.getSimpleName() + ">: expected one of " + typeMap.keySet());
				} else {
					// The case's declared type may mention the case supertype's type variables.
					return new TaggedUnionCaseEdge(segment, resolveTypeVariables(targetType, caseSupertype));
				}
			} else if (StateTreeNode.class.isAssignableFrom(currentClass)) {
				if (isParameterSegment(segment)) {
					throw new InvalidTypeException("Invalid parameter location: expected a field of " + currentClass.getSimpleName());
				}
				Map<String, Method> getters = gettersForConstructorParameters(currentClass);
				// We currently support getters that are not constructor parameters. Useful for
				// "transient" fields that are actually computed dynamically, but they're also
				// a bit complicated and problematic. If we drop support, we should throw
				// InvalidTypeException here instead of adding the getter to the map. -pdoyle
				getters.put(segment, getterMethod(currentClass, segment));

				PathEdge componentEdge = newComponentEdge(segment, getters, ReferenceUtils.getCanonicalConstructor(currentClass), currentType);
				Class<?> targetClass = rawClass(componentEdge.targetType());
				if (Optional.class.isAssignableFrom(targetClass)) {
					return new OptionalEdge(parameterType(componentEdge.targetType(), Optional.class, 0), componentEdge);
				} else if (Phantom.class.isAssignableFrom(targetClass)) {
					return new PhantomEdge(parameterType(componentEdge.targetType(), Phantom.class, 0), segment);
				} else {
					return componentEdge;
				}
			} else {
				throw new InvalidTypeException("Can't reference contents of " + currentClass.getSimpleName());
			}
		}

		@NonNull
		private PathEdge newComponentEdge(String segment, Map<String, Method> getters, Constructor<?> constructor, Type containingType) {
			Method getter = getters.get(segment);
			Type targetType = resolveTypeVariables(getter.getGenericReturnType(), containingType);
			MethodHandle methodHandle_get;
			MethodHandle methodHandle_with;
			try {
				methodHandle_get = MethodHandles.lookup().unreflect(getter);
				methodHandle_with = methodHandle_with(segment, getters, constructor);
			} catch (IllegalAccessException e) {
				throw new IllegalStateException("Unable to access getter for " + segment, e);
			}
			return new ComponentEdge(
				targetType,
				segment,
				methodHandle_get,
				methodHandle_with
			);
		}

		private MethodHandle methodHandle_with(String segment, Map<String, Method> getters, Constructor<?> constructor) throws IllegalAccessException {
			MethodHandle result = MethodHandles.lookup().unreflectConstructor(constructor);
			Parameter[] parameters = constructor.getParameters();
			int[] permutation = new int[parameters.length]; // Note: all but one parameter will be left as zero
			for (int i = 0; i < parameters.length; i++) {
				Parameter p = parameters[i];
				if (segment.equals(p.getName())) {
					// This is the one parameter we just pass through
					permutation[i] = 1;
				} else {
					MethodHandle getter = MethodHandles.lookup().unreflect(getters.get(p.getName()));
					result = collectArguments(result, i, getter);
				}
			}
			MethodType resultType = MethodType.methodType(
				constructor.getDeclaringClass(),
				constructor.getDeclaringClass(),
				getters.get(segment).getReturnType());
			return permuteArguments(result, resultType, permutation);
		}

		//
		// Skeleton "generate" methods
		//

		private void generate_get(CodeBuilder codeBuilder) {
			pushSourceObject(codeBuilder, rawClass(sourceType));
			for (int i = 0; i < edges.size(); i++) {
				PathEdge edge = edges.get(i);
				generateEdge_get(edge, codeBuilder, i);
				castTo(codeBuilder, edge.targetClass());
			}
		}

		private void generate_with(CodeBuilder codeBuilder) {
			pushSegmentStack(codeBuilder);
			int lastIndex = edges.size() - 1;
			PathEdge lastEdge = edges.get(lastIndex);
			pushNewValueObject(codeBuilder, lastEdge.targetClass());
			generateEdge_with(lastEdge, codeBuilder, lastIndex);
			generateVineFoldingSequence(codeBuilder);
		}

		private void generate_without(CodeBuilder codeBuilder) {
			int lastIndex = edges.size() - 1;
			switch (edges.get(lastIndex)) {
				case DeletableEdge deletable -> {
					pushSegmentStack(codeBuilder);
					generateEdge_without(deletable, codeBuilder, lastIndex);
					generateVineFoldingSequence(codeBuilder);
				}
				case TaggedUnionCaseEdge _ -> {
					pushReference(codeBuilder);
					invoke(codeBuilder, THROW_CANNOT_DELETE_TAGGED_UNION_CASE);
				}
				case ComponentEdge _ -> {
					pushSourceObject(codeBuilder, rawClass(sourceType));
					pushReference(codeBuilder);
					invoke(codeBuilder, INVALID_WITHOUT);
				}
			}
		}

		@Override
		public Type targetType() {
			return targetType;
		}

		@Override
		public boolean isDeletable() {
			return !edges.isEmpty() && edges.getLast() instanceof DeletableEdge;
		}

		/**
		 * Push values on the stack for each segment in order, except for the last segment
		 * (because that one usually needs special treatment).
		 *
		 * <p>
		 * Initial stack: (nothing)
		 * Final stack: sourceObject, segment_0, segment_1, ..., segment_n-2
		 */
		private void pushSegmentStack(CodeBuilder codeBuilder) {
			pushSourceObject(codeBuilder, rawClass(sourceType));
			for (int i = 0; i < edges.size() - 1; i++) {
				codeBuilder.dup();
				generateEdge_get(edges.get(i), codeBuilder, i);
				castTo(codeBuilder, edges.get(i).targetClass());
			}
		}

		/**
		 * Repeatedly call "with" until we work our way back out to a new root object.
		 * This is a bit like a "right fold" of the "with" functions.
		 *
		 * <p>
		 * Initial stack: sourceObject, segment_0, segment_1, ..., segment_n-3, newValue_n-2
		 * Final stack: newSourceObject
		 */
		private void generateVineFoldingSequence(CodeBuilder codeBuilder) {
			for (int i = edges.size() - 2; i >= 0; i--) {
				PathEdge edge = edges.get(i);
				castTo(codeBuilder, edge.targetClass());
				generateEdge_with(edge, codeBuilder, i);
			}
		}

		private void generateEdge_without(DeletableEdge edge, CodeBuilder codeBuilder, int segmentNum) {
			switch (edge) {
				case OptionalEdge optional -> {
					invoke(codeBuilder, OPTIONAL_EMPTY);
					generateEdge_with(optional.componentEdge(), codeBuilder, segmentNum);
				}
				case PhantomEdge _ -> { }
				case CatalogEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					invoke(codeBuilder, CATALOG_WITHOUT);
				}
				case ListingEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					invoke(codeBuilder, LISTING_WITHOUT);
				}
				case SideTableEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					invoke(codeBuilder, SIDE_TABLE_WITHOUT);
				}
			}
		}

		private void generateEdge_with(PathEdge edge, CodeBuilder codeBuilder, int segmentNum) {
			switch (edge) {
				case ComponentEdge component -> {
					autoUnbox(codeBuilder, component.valueType());
					invokeExact(codeBuilder, currier, component.handle_with(), "with");
				}
				case OptionalEdge optional -> {
					invoke(codeBuilder, OPTIONAL_OF);
					generateEdge_with(optional.componentEdge(), codeBuilder, segmentNum);
				}
				case PhantomEdge _ -> {
					codeBuilder.pop();
					codeBuilder.pop();
					pushReference(codeBuilder);
					invoke(codeBuilder, THROW_CANNOT_REPLACE_PHANTOM);
				}
				case CatalogEntryEdge _ -> invoke(codeBuilder, CATALOG_WITH);
				case ListingEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					codeBuilder.swap();
					invoke(codeBuilder, LISTING_WITH);
				}
				case SideTableEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					codeBuilder.swap();
					invoke(codeBuilder, SIDE_TABLE_WITH);
				}
				case TaggedUnionCaseEdge taggedUnionCase -> {
					codeBuilder.loadConstant(taggedUnionCase.name());
					pushReference(codeBuilder);
					invoke(codeBuilder, TAGGED_UNION_WITH);
				}
			}
		}

		private void generateEdge_get(PathEdge edge, CodeBuilder codeBuilder, int segmentNum) {
			switch (edge) {
				case ComponentEdge component -> {
					invokeExact(codeBuilder, currier, component.handle_get(), "get");
					autoBox(codeBuilder, component.valueType());
				}
				case OptionalEdge optional -> {
					generateEdge_get(optional.componentEdge(), codeBuilder, segmentNum);
					pushReference(codeBuilder);
					invoke(codeBuilder, OPTIONAL_OR_THROW);
				}
				case PhantomEdge _ -> {
					codeBuilder.pop();
					pushReference(codeBuilder);
					invoke(codeBuilder, THROW_NONEXISTENT_ENTRY);
				}
				case CatalogEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					pushReference(codeBuilder);
					invoke(codeBuilder, CATALOG_GET);
				}
				case ListingEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					pushReference(codeBuilder);
					invoke(codeBuilder, LISTING_GET);
				}
				case SideTableEntryEdge _ -> {
					pushIdAt(codeBuilder, segmentNum);
					pushReference(codeBuilder);
					invoke(codeBuilder, SIDE_TABLE_GET);
				}
				case TaggedUnionCaseEdge taggedUnionCase -> {
					invoke(codeBuilder, TAGGED_UNION_VALUE);
					codeBuilder.loadConstant(taggedUnionCase.name());
					pushReference(codeBuilder);
					invoke(codeBuilder, TAG_CHECK);
				}
			}
		}

		private void pushSourceObject(CodeBuilder codeBuilder, Class<?> expectedType) {
			codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(0));
			castTo(codeBuilder, expectedType);
		}

		private void pushNewValueObject(CodeBuilder codeBuilder, Class<?> expectedType) {
			codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(2));
			castTo(codeBuilder, expectedType);
		}

		private void pushIdAt(CodeBuilder codeBuilder, int segmentNum) {
			pushReference(codeBuilder);
			codeBuilder.loadConstant(segmentNum);
			invoke(codeBuilder, REFERENCE_ID_AT);
		}

		private void pushReference(CodeBuilder codeBuilder) {
			codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(1));
		}

		//
		// Fully-parameterized path calculation
		//

		@Override
		public Path fullyParameterizedPath() {
			return fullyParameterizedPath;
		}

		private Path computeFullyParameterizedPath() {
			String[] segments =
				edges.stream()
					.map(PathEdge::fullyParameterizedPathSegment)
					.toArray(String[]::new);
			disambiguateDuplicateParameters(segments);
			return Path.of(segments);
		}

		/**
		 * Ensures that all parameter names are unique in the given array of segments
		 * suffixing them with a number if necessary.
		 */
		private void disambiguateDuplicateParameters(String[] segments) {
			Set<String> parametersAlreadyUsed = new HashSet<>();
			for (int i = 0; i < segments.length; i++) {
				String initialSegment = segments[i];
				if (isParameterSegment(initialSegment)) {
					String segment = initialSegment;

					// As long as the segment is a dup, keep incrementing the suffix
					for (
						int suffix = 2;
						!parametersAlreadyUsed.add(segment);
						suffix++
					) {
						segment = initialSegment.substring(0, initialSegment.length() - 1) + "_" + suffix + "-";
					}

					segments[i] = segment;
				}
			}
		}

		/**
		 * @return the conventional name to use for a parameter of the given type
		 */
		private String pathParameterName(Type targetType) {
			String name = rawClass(targetType).getSimpleName();
			return "-"
				+ name.substring(0, 1).toLowerCase(ROOT)
				+ name.substring(1)
				+ "-";
		}


		//
		// PathEdge implementations for the possible varieties of objects in the tree
		//

		@Value
		class CatalogEntryEdge implements DeletableEdge {
			Type targetType;

			@Override
			public String fullyParameterizedPathSegment() {
				return pathParameterName(targetType);
			}

			@Override
			public String toString() {
				return getClass().getSimpleName();
			}
		}

		@Value
		class ListingEntryEdge implements DeletableEdge {
			Type entryType;

			/**
			 * A reference to a listing entry points at a {@link ListingEntry},
			 * not the Listing's entry type.
			 */
			@Override
			public Type targetType() {
				return ListingEntry.class;
			}

			@Override
			public String fullyParameterizedPathSegment() {
				return pathParameterName(entryType);
			}

			@Override
			public String toString() {
				return getClass().getSimpleName();
			}
		}

		@Value
		class SideTableEntryEdge implements DeletableEdge {
			Type keyType;
			Type targetType;

			@Override
			public String fullyParameterizedPathSegment() {
				return pathParameterName(keyType);
			}

			@Override
			public String toString() {
				return getClass().getSimpleName();
			}
		}

		@Value
		class OptionalEdge implements DeletableEdge {
			Type targetType;
			PathEdge componentEdge;

			@Override
			public String fullyParameterizedPathSegment() {
				return componentEdge.fullyParameterizedPathSegment();
			}

			@Override
			public String toString() {
				return getClass().getSimpleName() + "(" + componentEdge + ")";
			}
		}

		@Value
		class PhantomEdge implements DeletableEdge {
			Type targetType;
			String name;

			@Override
			public String fullyParameterizedPathSegment() {
				return name;
			}

			@Override
			public String toString() {
				return getClass().getSimpleName() + "(" + name + ")";
			}
		}

		/**
		 * A path segment naming a case of a {@link TaggedUnion}.
		 * <p>
		 * Not deletable: a union must always have exactly one case,
		 * so deleting the case itself is rejected.
		 * Its contents are ordinary nodes,
		 * and the edges beyond this one handle them normally.
		 */
		@Value
		class TaggedUnionCaseEdge implements PathEdge {
			String name;
			Type targetType;

			@Override
			public Type targetType() {
				return targetType;
			}

			@Override
			public String fullyParameterizedPathSegment() {
				return name;
			}

			@Override
			public String toString() {
				return getClass().getSimpleName() + "(" + name + ")";
			}
		}

		@Value
		class ComponentEdge implements PathEdge {
			Type valueType;
			String fullyParameterizedPathSegment;
			MethodHandle handle_get;
			MethodHandle handle_with;

			@Override
			public Type targetType() {
				if (valueType instanceof Class<?> c) {
					return boxedClass(c);
				} else {
					return valueType;
				}
			}

			@Override
			public String fullyParameterizedPathSegment() {
				return fullyParameterizedPathSegment;
			}

			@Override
			public String toString() {
				return getClass().getSimpleName();
			}
		}

	}

	/**
	 * Special-purpose {@link Dereferencer} for the empty path.
	 * This peels off a corner case so {@link StepwiseDereferencerBuilder} doesn't
	 * need to deal with it.
	 */
	private static final class RootDereferencer implements Dereferencer {
		@Override
		public Object get(Object source, Reference<?> ref) {
			return source;
		}

		@Override
		public Object with(Object source, Reference<?> ref, Object newValue) {
			return newValue;
		}

		@Override
		public Object without(Object source, Reference<?> ref) {
			return DereferencerRuntime.invalidWithout(source, ref);
		}
	}

	private final DereferencerBuilder ROOT_BUILDER = new DereferencerBuilder() {
		@Override
		public Type targetType() {
			return sourceType;
		}

		@Override
		public Path fullyParameterizedPath() {
			return Path.empty();
		}

		@Override
		public boolean isDeletable() {
			return false;
		}

		@Override
		public Dereferencer buildInstance() {
			return new RootDereferencer();
		}
	};

	private static List<Path> pathList() {
		List<Path> result = synchronizedList(new ArrayList<>());
		if (LOGGER.isTraceEnabled()) {
			Runtime.getRuntime().addShutdownHook(new Thread(() ->
				LOGGER.trace("keepAliveFullyParameterizedPaths:{}",
					result.stream()
						.map(Path::urlEncoded)
						.sorted()
						.collect(joining("\n\t", "\n\t", "")))));
		}
		return result;
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(PathCompiler.class);
}
