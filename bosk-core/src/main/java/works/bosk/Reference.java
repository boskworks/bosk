package works.bosk;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.NonexistentReferenceException;

/**
 * A typed pointer to an object stored at a known location in the state tree of a particular {@link Bosk}.
 * The location is indicated by {@link #path()}.
 *
 * @param <T> The type of object being referenced.
 */
public sealed interface Reference<T> permits
	CatalogReference,
	ListingReference,
	RootReference,
	SideTableReference,
	BoskBase.ReferenceImpl
{
	Path path();

	/**
	 * @return For generic {@link #value()} types, returns a {@link ParameterizedType}; otherwise, same as {@link #targetClass()}.
	 */
	Type targetType();

	/**
	 * @return The class that {@link #value()} is an <code>instanceof</code>.
	 */
	Class<T> targetClass();

	/**
	 * @return The value of the referenced object, or <code>null</code> if {@link #path()} refers to a nonexistent object
	 * @throws IllegalStateException if there is no open {@link Bosk.ReadSession} on this thread
	 */
	T valueIfExists();

	/**
	 * @return The value of the referenced object
	 * @throws NonexistentReferenceException if {@link #path()} refers to a nonexistent object
	 * @throws IllegalStateException if there is no open {@link Bosk.ReadSession} on this thread
	 */
	default T value() {
		T result = valueIfExists();
		if (result == null) {
			throw new NonexistentReferenceException(this);
		} else {
			return result;
		}
	}

	/**
	 * @return false iff {@link #path()} refers to a nonexistent object
	 * @throws IllegalStateException if there is no open {@link Bosk.ReadSession} on this thread
	 * @see #valueIfExists()
	 */
	default boolean exists() {
		return valueIfExists() != null;
	}

	/**
	 * @return <code>Optional.ofNullable(valueIfExists())</code>.
	 */
	default Optional<T> optionalValue() {
		return Optional.ofNullable(valueIfExists());
	}

	default T valueOrDefault(T defaultValue) {
		T result = valueIfExists();
		if (result == null) {
			return defaultValue;
		} else {
			return result;
		}
	}

	default T valueOrElse(Supplier<T> defaultSupplier) {
		T result = valueIfExists();
		if (result == null) {
			return defaultSupplier.get();
		} else {
			return result;
		}
	}

	void forEachValue(BiConsumer<T, BindingEnvironment> action, BindingEnvironment existingEnvironment);

	default void forEachValue(BiConsumer<T, BindingEnvironment> action) {
		forEachValue(action, BindingEnvironment.empty());
	}

	default void forEachValue(Consumer<T> action) {
		forEachValue((v,e)->action.accept(v));
	}

	default String pathString() {
		return path().urlEncoded();
	}

	default Identifier idAt(int segmentNum) { return Identifier.from(path().segment(segmentNum)); }

	/**
	 * Any parameters bound in <code>bindings</code> are replaced by their values.
	 * Any parameters not bound in <code>bindings</code> are left as parameters.
	 * Any additional <code>bindings</code> are ignored.
	 * @return a reference like this one, but with any parameters bound in <code>bindings</code>
	 * replaced by their values
	 */
	Reference<T> boundBy(BindingEnvironment bindings);

	/**
	 * Equivalent to {@code boundTo(new Identifier[]{id})}, but without allocating an array.
	 *
	 * @param id the value substituted for this reference's first parameter
	 * @return a reference like this one, but with its first parameter bound to the given value
	 * @throws IllegalArgumentException if this reference has no parameters
	 */
	Reference<T> boundTo(Identifier id);

	/**
	 * @return a reference like this one, but with the first N parameters bound to
	 * the given values, where N is the number of <code>ids</code>
	 * @throws IllegalArgumentException if this reference has fewer parameters than
	 * the number of <code>ids</code>
	 */
	Reference<T> boundTo(Identifier... ids);

	/**
	 * @param definitePath A definite Path ({@link Path#isDefinite()}) whose segments
	 * all match those of this reference's path, up to the limit of whichever one is shorter
	 * @return A Reference like this one, but with as many as possible of its parameters substituted with
	 * values taken from <code>definitePath</code>.
	 */
	default Reference<T> boundBy(Path definitePath) {
		return this.boundBy(parametersFrom(definitePath));
	}

	/**
	 * @return <code>path().{@link Path#parametersFrom parametersFrom}(definitePath)</code>
	 */
	default BindingEnvironment parametersFrom(Path definitePath) {
		return path().parametersFrom(definitePath);
	}

	default boolean isRoot() {
		return path().isEmpty();
	}

	/**
	 * @return true if this reference may be passed to
	 * {@link BoskDriver#submitDeletion(Reference) BoskDriver.submitDeletion} or
	 * {@link BoskDriver#submitConditionalDeletion(Reference, Reference, Identifier) submitConditionalDeletion}
	 * <p>
	 * A reference is deletable if its last segment identifies an entry in a
	 * {@link Catalog}, {@link Listing}, or {@link SideTable}, or an {@link Optional}
	 * value, or a {@link Phantom}. The root reference and a {@link TaggedUnion} case
	 * itself are not deletable.
	 * <p>
	 * This is a structural property of the reference, independent of whether the
	 * referenced object currently exists.
	 */
	boolean isDeletable();

	/**
	 * @return The equivalent of {@link Bosk#rootReference()} on the <code>bosk</code> to which this Reference applies,
	 * but without static type checking; the intent is that you'd call {@link #then} on the resulting reference,
	 * and that's when type checking occurs.
	 */
	RootReference<?> root();

	/**
	 * Dynamically creates a reference to the object at the given segments.
	 *
	 * @param <U> The type of <code>targetClass</code>
	 * @param targetClass The class of the object being referenced
	 * @param segments The {@link Path#segment(int) segments} to add to {@link #path()}
	 * @return The equivalent of <code>bosk.reference(targetClass, {@link #path()}.{@link Path#then(String...) then}(segments))</code> on the <code>bosk</code> to which this Reference applies.
	 * @throws InvalidTypeException if the referenced object is not assignable to <code>targetClass</code>.
	 * @see RootReference#buildReferences(Class)
	 */
	<U> Reference<U> then(Class<U> targetClass, String...segments) throws InvalidTypeException;

	/**
	 * Dynamically resolves a reference like {@link #then(Class, String...)}, but returns {@link Optional#empty() empty}
	 * if the path cannot be resolved for this reference's target type, for example
	 * because the target type has no such field.
	 * <p>
	 * "Valid" here means the same thing as it does for {@link InvalidTypeException}:
	 * the path resolves to the requested type. It does not refer to the existence of
	 * the referenced value; see {@link #exists()} and {@link #optionalValue()}.
	 *
	 * @param <U> The type of <code>targetClass</code>
	 * @param targetClass The class of the object being referenced
	 * @param segments The {@link Path#segment(int) segments} to add to {@link #path()}
	 * @return a reference equivalent to the one {@link #then} would return, or
	 * {@link Optional#empty() empty} if {@link #then} would throw {@link InvalidTypeException}
	 * @see RootReference#buildReferences(Class)
	 */
	default <U> Optional<Reference<U>> thenIfValid(Class<U> targetClass, String... segments) {
		try {
			return Optional.of(then(targetClass, segments));
		} catch (InvalidTypeException e) {
			return Optional.empty();
		}
	}

	/**
	 * Dynamically creates a {@link CatalogReference} to the catalog at the given segments.
	 * @see RootReference#buildReferences(Class)
	 */
	<E extends Entity> CatalogReference<E> thenCatalog(Class<E> entryClass, String... segments) throws InvalidTypeException;
	/**
	 * Dynamically creates a {@link ListingReference} to the listing at the given segments.
	 * @see RootReference#buildReferences(Class)
	 */
	<E extends Entity> ListingReference<E> thenListing(Class<E> entryClass, String... segments) throws InvalidTypeException;
	/**
	 * Dynamically creates a {@link SideTableReference} to the side table at the given segments.
	 * @see RootReference#buildReferences(Class)
	 */
	<K extends Entity,V> SideTableReference<K,V> thenSideTable(Class<K> keyClass, Class<V> valueClass, String... segments) throws InvalidTypeException;
	/**
	 * Dynamically creates a reference to the stored reference at the given segments.
	 * @see RootReference#buildReferences(Class)
	 */
	<TT> Reference<Reference<TT>> thenReference(Class<TT> targetClass, String... segments) throws InvalidTypeException;
	/**
	 * Dynamically creates a reference to the tagged union at the given segments.
	 * @see RootReference#buildReferences(Class)
	 */
	<TT extends TaggedUnionCase> Reference<TaggedUnion<TT>> thenTaggedUnion(Class<TT> taggedUnionCaseClass, String... segments) throws InvalidTypeException;

	default <TT> Reference<TT> truncatedTo(Class<TT> targetClass, int remainingSegments) throws InvalidTypeException {
		return root().then(targetClass, path().truncatedTo(remainingSegments));
	}

	/**
	 * Returns a {@link Reference} to the container of the first parameter in this reference's path.
	 * The returned reference has no parameters.
	 * <p>
	 * For example, if this reference's path is <code>/countries/-country-/cities/-city-</code>,
	 * this returns a reference to <code>/countries</code>.
	 *
	 * @throws IllegalArgumentException if this reference has no parameters
	 */
	@SuppressWarnings({"rawtypes", "unchecked"})
	default Reference<EnumerableByIdentifier<?>> truncatedBeforeFirstParameter() {
		try {
			Reference<EnumerableByIdentifier<?>> result = (Reference) root().then(EnumerableByIdentifier.class, path().truncatedTo(path().firstParameterIndex()));
			assert result.path().isDefinite(): "Expected a definite path after truncation, but got " + result.path();
			return result;
		} catch (InvalidTypeException e) {
			throw new AssertionError("Every parameter must belong to an EnumerableByIdentifier", e);
		}
	}

	/**
	 * Returns a {@link Reference} with the {@link Path#lastSegment() last segment} removed.
	 *
	 * <p>
	 * <em>Design note</em>: we'd usually throw {@link InvalidTypeException} if the caller passes something invalid in here.
	 * However, experience has shown that almost every single time this is called, the user knows the call will always succeed,
	 * and just catches the {@link InvalidTypeException} and wraps it in an {@link AssertionError}.
	 * @param targetClass Type constraint on the reference; the returned
	 * reference will satisfy <code>targetClass.{@link Class#isAssignableFrom isAssignableFrom}(result.{@link
	 * #targetClass()})</code>.
	 * @return a {@link Reference} whose {@link #path()} is a proper prefix of
	 * this.{@link #path()}, and whose {@link #targetClass()} conforms to
	 * <code>targetClass</code>.
	 * @throws IllegalArgumentException if the enclosing reference does not point to the specified {@code targetClass},
	 * or if this reference is the root reference and therefore has no last segment to remove.
	 */
	<TT> Reference<TT> enclosingReference(Class<TT> targetClass);

	/**
	 * @return <code>this.path().{@link Path#isPrefixOf isPrefixOf}(other.path())</code>
	 * @see Path#isPrefixOf
	 */
	default boolean encloses(Reference<?> other) {
		return this.path().isPrefixOf(other.path());
	}

	/**
	 * Two references are equal if they have the same root type and the same path
	 * (even if they come from two different Bosks).
	 */
	@Override boolean equals(Object obj);
	@Override int hashCode();
}
