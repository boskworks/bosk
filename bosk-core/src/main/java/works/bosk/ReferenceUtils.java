package works.bosk;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import lombok.experimental.Delegate;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.util.Types;

import static java.lang.String.format;
import static java.lang.reflect.Modifier.STATIC;

/**
 * Collection of utilities for implementing {@link Reference}s.
 *
 * @author pdoyle
 *
 */
public final class ReferenceUtils {

	@SuppressWarnings("unused")
	private interface CovariantOverrides<T> {
		Reference<T> boundBy(BindingEnvironment bindings);
		Reference<T> boundBy(Path definitePath);
		Reference<T> boundTo(Identifier id);
		Reference<T> boundTo(Identifier... ids);
	}

	record CatalogRef<E extends Entity>(
		@Delegate(excludes = CovariantOverrides.class) Reference<Catalog<E>> ref,
		Class<E> entryClass
	) implements CatalogReference<E> {
		@Override
		public CatalogReference<E> boundBy(BindingEnvironment bindings) {
			return new CatalogRef<>(ref.boundBy(bindings), entryClass());
		}

		@Override
		public CatalogReference<E> boundTo(Identifier id) {
			return new CatalogRef<>(ref.boundTo(id), entryClass());
		}

		@Override
		public CatalogReference<E> boundTo(Identifier... ids) {
			return new CatalogRef<>(ref.boundTo(ids), entryClass());
		}

		@Override
		public Reference<E> then(Identifier id) {
			try {
				return ref.then(entryClass, id.toString());
			} catch (InvalidTypeException e) {
				throw new AssertionError("Entry class must match", e);
			}
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			} else {
				return ref.equals(o);
			}
		}

		@Override public int hashCode() { return ref.hashCode(); }
		@Override public String toString() { return ref.toString(); }
	}

	record ListingRef<E extends Entity>(
		@Delegate(excludes = {CovariantOverrides.class}) Reference<Listing<E>> ref
	) implements ListingReference<E> {
		@Override
		public ListingReference<E> boundBy(BindingEnvironment bindings) {
			return new ListingRef<>(ref.boundBy(bindings));
		}

		@Override
		public ListingReference<E> boundTo(Identifier id) {
			return new ListingRef<>(ref.boundTo(id));
		}

		@Override
		public ListingReference<E> boundTo(Identifier... ids) {
			return new ListingRef<>(ref.boundTo(ids));
		}

		@Override
		public Reference<ListingEntry> then(Identifier id) {
			try {
				return ref.then(ListingEntry.class, id.toString());
			} catch (InvalidTypeException e) {
				throw new AssertionError("Entry class must match", e);
			}
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			} else {
				return ref.equals(o);
			}
		}

		@Override public int hashCode() { return ref.hashCode(); }
		@Override public String toString() { return ref.toString(); }
	}

	record SideTableRef<K extends Entity, V>(
		@Delegate(excludes = {CovariantOverrides.class}) Reference<SideTable<K, V>> ref,
		Class<K> keyClass,
		Class<V> valueClass
	) implements SideTableReference<K, V> {
		@Override
		public Reference<V> then(Identifier id) {
			try {
				return ref.then(valueClass, id.toString());
			} catch (InvalidTypeException e) {
				throw new AssertionError("Value class must match", e);
			}
		}

		@Override public Reference<V> then(K key) { return this.then(key.id()); }

		@Override
		public SideTableReference<K, V> boundBy(BindingEnvironment bindings) {
			return new SideTableRef<>(ref.boundBy(bindings), keyClass(), valueClass());
		}

		@Override
		public SideTableReference<K, V> boundTo(Identifier id) {
			return new SideTableRef<>(ref.boundTo(id), keyClass(), valueClass());
		}

		@Override
		public SideTableReference<K, V> boundTo(Identifier... ids) {
			return new SideTableRef<>(ref.boundTo(ids), keyClass(), valueClass());
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			} else {
				return ref.equals(o);
			}
		}

		@Override public int hashCode() { return ref.hashCode(); }
		@Override public String toString() { return ref.toString(); }
	}

	/**
	 * Lookup a type parameter of a given generic class made concrete by a given parameterized subtype.
	 *
	 * <p>
	 * This stuff can get incredibly abstract. Let's consider these specific types as an example:
	 *
	 * <pre>
interface S&lt;A,B> {}
interface I&lt;C,D> implements S&lt;A,B> {}
class C&lt;T> implements I&lt;T,Integer> {}
...
C&lt;String> someField;
	 * </pre>
	 *
	 * Note that the type <code>C&lt;String></code> implements (indirectly)
	 * <code>S&lt;String,Integer></code>. That means in the context of <code>C&lt;String></code>,
	 * type parameter 0 of <code>S</code> would be <code>String</code>.
	 *
	 * <p>
	 * Hence, if you use reflection to get a {@link Field} <code>f</code> for
	 * <code>someField</code>, then calling
	 * <code>parameterType(f.getGenericType(), S.class, 0)</code> would return
	 * <code>String.class</code>.
	 *
	 * @param parameterizedType The {@link Type} providing the context for the parameter lookup
	 * @param genericClass The generic class whose parameter you want
	 * @param index The position of the desired parameter within the parameter list of <code>genericClass</code>
	 * @return the {@link Type} of the desired parameter
	 */
	public static Type parameterType(Type parameterizedType, Class<?> genericClass, int index) {
		Class<?> actualClass = rawClass(parameterizedType);
		assert genericClass.isAssignableFrom(actualClass): genericClass.getSimpleName() + " must be assignable from " + parameterizedType;
		if (actualClass == genericClass) {
			return parameterType(parameterizedType, index);
		} else try {
			// We're dealing with inheritance. Find which of our
			// superclass/superinterfaces to pursue.
			//
			// Repeated inheritance of the same interface is not a problem
			// because Java's generics require that multiply-implemented
			// interfaces must have consistent types, so any occurrence of the
			// interface will serve.
			//
			Type supertype = lowestCompatibleSupertype(genericClass, actualClass);

			// Recurse with supertype
			Type returned = parameterType(supertype, genericClass, index);

			return resolveTypeVariables(returned, parameterizedType);
		} catch (AssertionError e) {
			// Help diagnose assertion errors from recursive calls
			throw new AssertionError(format(Locale.ROOT, "parameterType(%s, %s, %s): %s", parameterizedType, genericClass, index, e.getMessage()), e);
		}
	}

	private static Type lowestCompatibleSupertype(Class<?> requiredSupertype, Class<?> givenClass) {
		Type supertype = givenClass.getGenericSuperclass();
		if (supertype == null || !requiredSupertype.isAssignableFrom(rawClass(supertype))) {
			// Must come from interface inheritance
			supertype = null; // Help catch errors
			for (Type candidate: givenClass.getGenericInterfaces()) {
				if (requiredSupertype.isAssignableFrom(rawClass(candidate))) {
					supertype = candidate;
					break;
				}
			}
			assert supertype != null: "If requiredSupertype isAssignableFrom givenClass, and they're not equal, then it must be assignable from something givenClass inherits";
		}
		return supertype;
	}

	/**
	 * Resolves the type variables in {@code typeWithVariables} using the type arguments
	 * of {@code environmentType}. For example, if {@code environmentType} is
	 * {@code Node<String>}, resolving the type variable {@code T} yields {@code String}.
	 *
	 * @param typeWithVariables a type that may mention type variables, such as a record
	 *   component's generic type
	 * @param environmentType the parameterized type that gives those variables their meaning
	 * @return a type whose variables are all bound by {@code environmentType}
	 */
	public static Type resolveTypeVariables(Type typeWithVariables, Type environmentType) {
		if (typeWithVariables instanceof TypeVariable) {
			// `typeWithVariables` is one of the type variables declared by the class
			// named in environmentType. For example, if environmentType is C<String>,
			// then C's type variable T resolves to String.
			Class<?> parameterizedClass = rawClass(environmentType);
			TypeVariable<?>[] typeVariables = parameterizedClass.getTypeParameters();
			for (int i = 0; i < typeVariables.length; i++) {
				if (typeWithVariables.equals(typeVariables[i])) {
					return parameterType(environmentType, i);
				}
			}
			throw new AssertionError("Expected type variable match for " + typeWithVariables + " in " + parameterizedClass.getSimpleName() + " type parameters: " + Arrays.toString(parameterizedClass.getTypeParameters()));
		} else if (typeWithVariables instanceof ParameterizedType pt) {
			Type[] resolvedParameters = Stream.of(pt.getActualTypeArguments())
				.map(t -> resolveTypeVariables(t, environmentType))
				.toArray(Type[]::new);
			return Types.parameterizedType(rawClass(pt), resolvedParameters);
		} else {
			return typeWithVariables;
		}
	}

	static Type parameterType(Type parameterizedType, int index) {
		return ((ParameterizedType)parameterizedType).getActualTypeArguments()[index];
	}

	public static Class<?> rawClass(Type sourceType) {
		if (sourceType instanceof ParameterizedType pt) {
			return (Class<?>)pt.getRawType();
		} else {
			return (Class<?>)sourceType;
		}
	}

	/**
	 * @return true if {@code ref} refers to a case of a {@link TaggedUnion},
	 * which exists only when that case is the union's active case
	 */
	public static boolean isTaggedUnionCase(Reference<?> ref) {
		if (ref.isRoot()) {
			return false;
		} else {
			return TaggedUnion.class.isAssignableFrom(rawClass(ref.enclosingReference(Object.class).targetType()));
		}
	}

	/**
	 * @throws IllegalArgumentException if {@code ref} refers to a {@link TaggedUnion}
	 * case and {@code newValue} is a case with a different tag, because that would
	 * change which case is active without replacing the union
	 */
	public static void requireTagMatchesIfTaggedUnion(Reference<?> ref, Object newValue) {
		if (newValue instanceof TaggedUnionCase newCase
			&& isTaggedUnionCase(ref)
			&& !ref.path().lastSegment().equals(newCase.tag())) {
			throw new IllegalArgumentException("Cannot replace " + ref + " with a case tagged \"" + newCase.tag()
				+ "\"; replace the TaggedUnion to change cases");
		}
	}

	/**
	 * @throws IllegalArgumentException if {@code ref} refers to a {@link TaggedUnion}
	 * case, because a union must always have exactly one case
	 */
	public static void requireNotTaggedUnionCase(Reference<?> ref) {
		if (isTaggedUnionCase(ref)) {
			throw new IllegalArgumentException("Cannot delete " + ref + ": a TaggedUnion must have exactly one case");
		}
	}

	/**
	 * @return {@code type} and all its supertypes, including {@link Object},
	 * each appearing exactly once and ordered so that each type comes after
	 * all the types it extends or implements
	 */
	static Stream<Class<?>> supertypes(Class<?> type) {
		List<Class<?>> result = new ArrayList<>();
		collectSupertypes(type, new HashSet<>(), result);
		return result.stream();
	}

	/**
	 * @return {@code type} and all its superclasses, excluding {@link Object},
	 * ordered so that each class comes after its superclass
	 */
	static Stream<Class<?>> superclasses(Class<?> type) {
		List<Class<?>> result = new ArrayList<>();
		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			result.add(c);
		}
		return result.reversed().stream();
	}

	private static void collectSupertypes(Class<?> type, Set<Class<?>> visited, List<Class<?>> result) {
		if (type == null || !visited.add(type)) {
			return;
		}
		collectSupertypes(type.getSuperclass(), visited, result);
		for (Class<?> iface : type.getInterfaces()) {
			collectSupertypes(iface, visited, result);
		}
		result.add(type);
	}

	public static Method getterMethod(Class<?> objectClass, String fieldName) throws InvalidTypeException {
		String methodName = fieldName; // fluent
		for (Class<?> c = objectClass; c != Object.class; c = c.getSuperclass()) {
			try {
				Method result = c.getDeclaredMethod(methodName);
				if (result.getParameterCount() != 0) {
					throw new InvalidTypeException("Getter method \"" + methodName + "\" has unexpected arguments: " + Arrays.toString(result.getParameterTypes()));
				} else if ((result.getModifiers() & STATIC) != 0) {
					throw new InvalidTypeException("Getter method \"" + methodName + "\" is static");
				}
				return result;
			} catch (NoSuchMethodException e) {
				// No prob; try the superclass
			}
		}

		// If the program is compiled without parameter info, we'll see the generated name "arg0".
		// In that case, try to give a helpful error message.
		if (methodName.equals("arg0")) {
			throw new InvalidTypeException(objectClass.getSimpleName() + " was compiled without parameter info; see https://github.com/boskworks/bosk#build-settings");
		} else {
			throw new InvalidTypeException("No method \"" + methodName + "()\" in type " + objectClass.getSimpleName());
		}
	}

	public static <T> Constructor<T> theOnlyConstructorFor(Class<T> nodeClass) {
		List<Constructor<?>> constructors = Stream.of(nodeClass.getDeclaredConstructors())
			.filter(ctor -> !ctor.isSynthetic())
			.toList();
		if (constructors.isEmpty()) {
			throw new IllegalArgumentException("No suitable constructor for " + nodeClass.getSimpleName());
		} else if (constructors.size() >= 2) {
			throw new IllegalArgumentException("Ambiguous constructor list for " + nodeClass.getSimpleName() + ": " + constructors);
		}
		@SuppressWarnings("unchecked")
		Constructor<T> theConstructor = (Constructor<T>) constructors.getFirst();
		return theConstructor;
	}

	/**
	 * @see Class#getRecordComponents()
	 */
	public static <T> Constructor<T> getCanonicalConstructor(Class<T> cls) {
		assert Record.class.isAssignableFrom(cls): cls.getSimpleName() + " must be a record";
		Class<?>[] paramTypes =
			Arrays.stream(cls.getRecordComponents())
				.map(RecordComponent::getType)
				.toArray(Class<?>[]::new);
		try {
			return cls.getDeclaredConstructor(paramTypes);
		} catch (NoSuchMethodException e) {
			throw new AssertionError("Record class must have a canonical constructor; is " + cls.getSimpleName() + " a record class?", e);
		}
	}

}
