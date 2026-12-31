package works.bosk;

import java.lang.ref.WeakReference;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.WeakHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.exceptions.MalformedPathException;

import static java.lang.Character.isDigit;
import static java.lang.String.format;
import static java.lang.System.identityHashCode;
import static java.util.Arrays.asList;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

/**
 * Represents a sequence of steps from one object to another object in a state tree.
 *
 * <p>
 * {@link MalformedPathException} is thrown for syntactically nonsensical paths,
 * like paths with two consecutive slashes, or two parameter segments with the
 * same name.
 * Semantically invalid paths
 * (meaning paths that couldn't possibly point to anything in a Bosk's state tree)
 * are explicitly allowed; that kind of validity is checked when a Path is turned
 * into a {@link Reference}.
 *
 * <p>
 * Path objects are interned and reused. The {@link #equals} and {@link #hashCode}
 * methods have a low cost comparable to the identity-based implementations inherited
 * from {@link Object}.
 *
 * @author pdoyle
 */
public abstract class Path implements Iterable<String> {
	Path(){}

	public abstract int length();

	public final boolean isEmpty() { return length() == 0; }

	/**
	 * Returns the Path represented by a URL-encoded string.
	 *
	 * @param urlEncoded A string representation of the path with the segments
	 * URLEncoded and separated by slashes. Percent-encoding follows RFC 3986:
	 * a space is {@code %20}, and a {@code +} is a literal plus sign.
	 *
	 * @return A Path with one segment for each string before, between, and
	 * after the slashes, for a string that begins with a slash.  As a special
	 * case, the single slash {@code "/"} denotes the empty path.  Any string
	 * that does not begin with a slash, including a blank string, is invalid.
	 *
	 * @throws MalformedPathException if the given string does not begin with
	 * a slash, or if it contains any segments that are invalid according to
	 * {@link #validPathStringSegment(String)}.
	 */
	public static Path from(String urlEncoded) {
		return Path.of(pathSegments(urlEncoded, Path::validPathStringSegment));
	}

	/**
	 * Like {@link #from} but permits parameter segments.
	 */
	public static Path fromParameterized(String urlEncoded) {
		return Path.of(segmentsFromParameterized(urlEncoded));
	}

	static List<String> segmentsFromParameterized(String urlEncoded) {
		return pathSegments(urlEncoded, Path::validSegment);
	}

	private static List<String> pathSegments(String urlEncoded, Function<String, String> validityChecker) {
		if ("/".equals(urlEncoded)) {
			return List.of();
		} else if (urlEncoded.startsWith("/")) {
			String afterFirstSlash = urlEncoded.substring(1);
			return Stream.of(afterFirstSlash.split("/", Integer.MAX_VALUE))
				.map(Path::decodeSegment)
				.map(validityChecker)
				.collect(toList());
		} else {
			throw new MalformedPathException(format(Locale.ROOT, "Path must start with leading slash: \"%s\"", urlEncoded));
		}
	}

	public final String urlEncoded() {
		return "/" + segmentStream()
			.map(ENCODER)
			.collect(joining("/"));
	}

	/**
	 * @return Path with no segments
	 */
	public static Path empty() {
		return ROOT_PATH;
	}

	/**
	 * @return Path with just one segment
	 */
	public static Path just(String segment) {
		return ROOT_PATH.then(segment);
	}

	/**
	 * Build a path out of the given segments.
	 */
	public static Path of(String... segments) {
		return ROOT_PATH.then(segments);
	}

	/**
	 * @deprecated This method is ambiguous.
	 * Call {@link #just} if you want a path with just one segment.
	 * Call {@link #from} if you want to supply a full URL-encoded path string.
	 */
	@Deprecated
	@SuppressWarnings("unused")
	public static Path of(String segment) {
		throw new IllegalArgumentException("Use Path.just when you have exactly one path segment");
	}

	/**
	 * @deprecated A call to this method is likely to me a mistake.
	 * Call {@link #empty} if you want an empty Path.
	 */
	@Deprecated
	public static Path of() {
		throw new IllegalArgumentException("Use Path.empty when you have no path segments");
	}

	public static Path of(List<String> segments) {
		return ROOT_PATH.then(segments);
	}

	public final Path then(String... segments) {
		return this.then(asList(segments));
	}

	/**
	 * @throws MalformedPathException if <code>segments</code> contains an invalid path segment.
	 */
	public final Path then(List<String> segments) {
		if (segments.isEmpty()) {
			return this;
		} else {
			String firstSegment = validSegment(segments.getFirst());
			if (isParameterSegment(firstSegment)) {
				if (segmentStream().anyMatch(firstSegment::equals)) {
					throw new MalformedPathException("Duplicate path parameter \"" + firstSegment + "\"");
				}
			}
			List<String> remainder = segments.subList(1, segments.size());
			return INTERNER
				.apply(
					new InternKey(this, firstSegment),
					() -> new NestedPath(this, firstSegment))
				.then(remainder);
		}
	}

	/**
	 * @return <code>str</code> if a valid segment; otherwise, throws {@link MalformedPathException}.
	 * @throws MalformedPathException if <code>str</code> is not a valid path segment.
	 */
	public static String validSegment(String str) {
		if (str == null) {
			throw new MalformedPathException("Segment cannot be null");
		} else if (str.isEmpty()) {
			throw new MalformedPathException("Segment cannot be blank");
		} else if (str.startsWith("-")) {
			if (isParameterSegment(str)) {
				return str;
			} else {
				throw new MalformedPathException("Segment starting with \"-\" must be a valid parameter");
			}
		} else {
			return str;
		}
	}

	/**
	 * @return true if {@code other} equals {@code this} or can be truncated to equal {@code this}.
	 */
	public final boolean isPrefixOf(Path other) {
		int excessSegments = other.length() - this.length();
		if (excessSegments >= 0) {
			return this.equals(other.truncatedBy(excessSegments));
		} else {
			return false;
		}
	}

	/**
	 * @return true iff some truncated version of <code>other</code> {@link #matches} <code>this</code>.
	 */
	public final boolean matchesPrefixOf(Path other) {
		int excessSegments = other.length() - this.length();
		if (excessSegments >= 0) {
			return this.matches(other.truncatedBy(excessSegments));
		} else {
			return false;
		}
	}

	public final Path truncatedBy(int droppedSegments) {
		if (droppedSegments < 0) {
			throw new IllegalArgumentException("Negative number of segments to drop: " + droppedSegments);
		} else if (droppedSegments == 0) {
			return this;
		} else if (droppedSegments > length()) {
			throw new IllegalArgumentException("Cannot truncate " + droppedSegments + " segments from path of length " + length() + ": " + this);
		} else {
			return truncatedByImpl(droppedSegments);
		}
	}

	public final Path truncatedTo(int remainingSegments) {
		return truncatedBy(length() - remainingSegments);
	}

	/**
	 * @return true if there exists a hypothetical binding environment in which
	 * this path equals <code>other</code>. If there is no parameter name common
	 * to both paths, the match is reliable, and becomes "if and only if".
	 * If there is a parameter name in common, there are cases where this could return an incorrect
	 * <code>true</code> value, such as <code>/-a-/123</code> and <code>/456/-a-</code>.
	 * (We could fix this, if it turns out to matter, though I'm not sure it isn't NP-complete. -pdoyle)
	 */
	public final boolean matches(Path other) {
		if (this == other) {
			return true;
		} else if (this.length() == other.length()) {
			return matchesImpl(other);
		} else {
			return false;
		}
	}

	public final String segment(int index) {
		return this.truncatedBy(length()-1-index).lastSegment();
	}

	/**
	 * @return the rightmost segment
	 * @throws IllegalArgumentException if {@link #isEmpty()}
	 */
	public abstract String lastSegment();

	public abstract int numParameters();

	/**
	 * @throws IllegalArgumentException if {@link #numParameters()} is 0
	 */
	public abstract int firstParameterIndex();

	@Override
	public final String toString() {
		return urlEncoded();
	}

	@Override
	public final Iterator<String> iterator() {
		return segmentStream().iterator();
	}

	public final Stream<String> segmentStream() {
		Stream.Builder<String> builder = Stream.builder();
		addSegmentsTo(builder);
		return builder.build();
	}

	protected abstract void addSegmentsTo(Stream.Builder<String> builder);
	protected abstract Path truncatedByImpl(int n);
	protected abstract boolean matchesImpl(Path other);

	public final BindingEnvironment parametersFrom(Path definitePath) {
		assert definitePath.numParameters() == 0: "Parameter " + definitePath.segment(definitePath.firstParameterIndex()) + " must be bound";
		int commonLength = Math.min(length(), definitePath.length());
		Path thisTruncated = this.truncatedTo(commonLength);
		Path definitePathTruncated = definitePath.truncatedTo(commonLength);
		assert thisTruncated.matches(definitePathTruncated): "Path mismatch: " + this + " vs " + definitePath;

		BindingEnvironment.Builder result = BindingEnvironment.empty().builder();
		thisTruncated.addParametersTo(result, definitePathTruncated);
		return result.build();
	}

	/**
	 * Requires <code>definitePath.length()</code> equals {@link #length() this.length()}.
	 */
	protected abstract void addParametersTo(BindingEnvironment.Builder builder, Path definitePath);

	/**
	 * @param bindings provides values for zero or more parameters. <code>bindings</code> may leave some parameters unbound, and may provide bindings for names not present in this Path.
	 * @return {@link Path} with parameters substituted for the IDs provided in <code>bindings</code> if any
	 */
	public abstract Path boundBy(BindingEnvironment bindings);

	/**
	 * @return a BindingEnvironment sideTable the parameters in this path, in order, to the given <code>ids</code>.
	 * If this path has excess parameters, they have no effect on the result.
	 * @throws IllegalArgumentException if this path has fewer parameters than <code>ids.size()</code>
	 */
	public final BindingEnvironment parametersFrom(Collection<Identifier> ids) {
		Iterator<String> parameterIter = segmentStream().filter(Path::isParameterSegment).iterator();
		BindingEnvironment.Builder env = BindingEnvironment.empty().builder();
		try {
			for (Identifier id: ids) {
				env.bind(parameterNameFromSegment(parameterIter.next()), id);
			}
		} catch (NoSuchElementException e) {
			throw new IllegalArgumentException("Path has fewer than " + ids.size() + " parameters: " + this, e);
		}
		return env.build();
	}

	private static final UnaryOperator<String> DECODER;
	private static final UnaryOperator<String> ENCODER;

	/*
	 * Eclipse has an annoying bug: if I put these lambdas right in the declarations of ENCODER and DECODER, Eclipse keeps deleting the semicolons.
	 */
	static {
		// URLDecoder implements form decoding, where a plus sign stands for a space.
		// A path segment is not form data: RFC 3986 gives the plus sign no special
		// meaning there, so escape the plus signs before decoding to keep them literal.
		DECODER = s -> URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);

		ENCODER = s->{
			// Wow, this code sucks.
			// Unbelievably, URLEncoder does not encode URLs. It's for HTML forms.
			// Somehow, this means we must manually turn '+' characters into '%20'.
			// This does not technically make the result equivalent to actual URL
			// encoding, but the differences (like normalization of newlines)
			// seem either desirable or irrelevant.
			String formEncoded = URLEncoder.encode(s, StandardCharsets.UTF_8);
			return formEncoded.replace("+", "%20");
		};
	}

	/**
	 * Decodes a percent-encoded path segment, translating the generic
	 * {@link IllegalArgumentException} from {@link URLDecoder} into a
	 * {@link MalformedPathException}.
	 */
	private static String decodeSegment(String s) {
		try {
			return DECODER.apply(s);
		} catch (IllegalArgumentException e) {
			throw new MalformedPathException("Invalid percent-encoding in path segment \"" + s + "\"", e);
		}
	}

	/**
	 * Validates a decoded segment for use in a path string, rejecting parameter segments.
	 * Path strings have slightly stronger rules than paths created programmatically from separate segment strings.
	 *
	 * @param segment a decoded path segment
	 * @return {@code segment} if it is valid
	 * @throws MalformedPathException if {@code segment} is a parameter segment or is otherwise invalid
	 */
	public static String validPathStringSegment(String segment) {
		if (isParameterSegment(segment)) {
			throw new MalformedPathException("Parameter segment not permitted in path string: \"" + segment + "\"");
		} else {
			return validSegment(segment);
		}
	}

	public static String parameterNameFromSegment(String segment) {
		if (isParameterSegment(segment)) {
			return segment.substring(1, segment.length()-1);
		} else {
			throw new MalformedPathException("Not a valid parameter segment: \"" + segment + "\"");
		}
	}

	public static boolean isParameterSegment(String segment) {
		if (segment == null || segment.length() <= 2) {
			return false;
		}
		if (segment.startsWith("-") && segment.endsWith("-")) {
			// Note: can't call parameterNameForSegment here - infinite recursion
			return isValidParameterName(segment.substring(1, segment.length() - 1));
		} else {
			return false;
		}
	}

	public static boolean isValidParameterName(String name) {
		if (name.isEmpty()) {
			return false;
		} else if (!isValidFirstCharacter(name.codePointAt(0))) {
			return false;
		}
		for (int i = 1; i < name.length(); i++) {
			if (!isValidSubsequentCharacter(name.codePointAt(i))) {
				return false;
			}
		}
		return true;
	}

	private static boolean isValidFirstCharacter(int ch) {
		// A subset of URL encoding "unreserved characters"
		return ('A' <= ch && ch <= 'Z')
			|| ('a' <= ch && ch <= 'z');
	}

	private static boolean isValidSubsequentCharacter(int ch) {
		return isValidFirstCharacter(ch)
			|| isDigit(ch)
			|| (ch == '_');
	}

	/**
	 * A {@link Path} that isn't the root path <code>"/"</code>.
	 * Implemented as a linked list.
	 */
	private static final class NestedPath extends Path {
		private final Path prefix;
		private final String segment;
		private final int length;

		public NestedPath(Path prefix, String segment) {
			this.prefix = prefix;
			this.segment = segment;
			this.length = 1 + prefix.length();
		}

		@Override public int length() { return length; }
		@Override public String lastSegment() { return segment; }

		@Override
		public int numParameters() {
			return prefix.numParameters() + ((isParameterSegment(segment))? 1 : 0);
		}

		@Override
		public int firstParameterIndex() {
			// This is a cumbersome little method. It walks the whole linked list multiple times.
			// Not super elegant.
			if (prefix.numParameters() >= 1) {
				return prefix.firstParameterIndex();
			} else if (isParameterSegment(segment)) {
				return prefix.length();
			} else {
				throw new IllegalArgumentException("Path has no parameters");
			}
		}

		@Override
		public Path boundBy(BindingEnvironment bindings) {
			Path newPrefix = prefix.boundBy(bindings);
			String newSegment = segment;
			if (isParameterSegment(segment)) {
				Identifier id = bindings.getOrDefault(parameterNameFromSegment(segment), null);
				if (id != null) {
					newSegment = id.toString();
				}
			}
			if (newPrefix == prefix && newSegment.equals(segment)) {
				// Reuse this node only when the prefix itself was reused and the segment is unchanged;
				// a changed prefix or segment rebuilds this node and every enclosing node.
				return this;
			} else {
				return newPrefix.then(newSegment);
			}
		}

		@Override
		protected void addSegmentsTo(Stream.Builder<String> builder) {
			prefix.addSegmentsTo(builder);
			builder.add(segment);
		}

		@Override
		protected void addParametersTo(BindingEnvironment.Builder builder, Path definitePath) {
			assert length() == definitePath.length();
			prefix.addParametersTo(builder, definitePath.truncatedBy(1));
			if (isParameterSegment(segment)) {
				builder.bind(parameterNameFromSegment(segment), Identifier.from(definitePath.lastSegment()));
			}
		}

		@Override
		protected Path truncatedByImpl(int n) {
			if (n == 0) {
				return this;
			} else {
				return prefix.truncatedByImpl(n-1);
			}
		}

		@Override
		protected boolean matchesImpl(Path other) {
			assert this.length() == other.length();
			if (this == other) {
				return true;
			} else if (lastSegmentMatches(other.lastSegment())) {
				return prefix.matchesImpl(other.truncatedBy(1));
			} else {
				return false;
			}
		}

		private boolean lastSegmentMatches(String otherSegment) {
			if (lastSegment().equals(otherSegment)) {
				// Either both are the same parameter, or they are two equal non-parameter strings
				return true;
			} else {
				// If either segment is a parameter, the other one doesn't matter:
				// by appropriate choice of binding, we could make them equal.
				return isParameterSegment(lastSegment()) || isParameterSegment(otherSegment);
			}
		}

	}

	/**
	 * Special subclass of {@link Path} representing the root path <code>"/"</code>.
	 *
	 * <p>
	 * Implementing this as its own subclass prevents lots of
	 * corner-case <code>if</code> statements elsewhere.
	 */
	private static final class RootPath extends Path {
		@Override public int length() { return 0; }

		@Override protected void addSegmentsTo(Stream.Builder<String> builder) { }
		@Override protected void addParametersTo(BindingEnvironment.Builder builder, Path definitePath) { assert definitePath.isEmpty(); }

		@Override
		public int numParameters() {
			return 0;
		}

		@Override
		public int firstParameterIndex() {
			throw new IllegalArgumentException("Path has no parameters");
		}

		@Override
		public Path boundBy(BindingEnvironment bindings) {
			return this;
		}

		@Override
		public String lastSegment() {
			throw new IllegalArgumentException("Root path has no lastSegment");
		}

		@Override
		protected Path truncatedByImpl(int n) {
			assert n == 0: "Should never be called with any value of n other than 0";
			return this;
		}

		@Override
		protected boolean matchesImpl(Path other) {
			assert other.isEmpty(): "Should never be called with a path of a different length";
			return true;
		}
	}

	private static final Path ROOT_PATH = new RootPath();

	private static final Interner<InternKey, Path> INTERNER = new Interner<>();

	record InternKey(Path prefix, String segment) {
		@Override
		public String toString() {
			return identityHashCode(prefix) + "/" + segment;
		}
	}

	static final class Interner<K, V> {
		public V apply(K key, Supplier<V> supplier) {
			synchronized (INTERNED) {
				WeakReference<V> ref = INTERNED.get(key);
				if (ref == null) {
					logMapContents(this::isPathOfLength1, "No entry for {}", key);
				} else {
					V existing = ref.get();
					if (existing == null) {
						logMapContents(this::isPathOfLength1, "Empty entry for {}", key);
					} else {
//						LOGGER.trace("Path interner has entry for {}", key);
						return existing;
					}
				}
				V newValue = supplier.get();
				LOGGER.debug("Path interner created {} for {}", identityHashCode(newValue), key);
				K oldKey = KEEP_ALIVE.put(newValue, key);

				// Important! Make sure INTERNED doesn't hang on to the old key object.
				// We need to use the same key object that we put into the KEEP_ALIVE map,
				// even though the old key is supposedly equivalent as per equals and hashCode.
				INTERNED.remove(key);
				INTERNED.put(key, new WeakReference<>(newValue));

				if (oldKey == null) {
					logMapContents(this::isPathOfLength1, "New entry in KEEP_ALIVE for {}: {}->{}", key, identityHashCode(newValue), identityHashCode(key));
				} else {
					logMapContents(v->true, "REPLACED entry in KEEP_ALIVE for {}: {}->{} (was {})", key, identityHashCode(newValue), identityHashCode(key), identityHashCode(oldKey));
				}
				return newValue;
			}
		}

		private boolean isPathOfLength1(V v) {
			return v == null || ((Path) v).length() == 1;
		}

		private void logMapContents(Predicate<V> filter, String titleFormat, Object... args) {
//			if (LOGGER.isTraceEnabled()) {
//				LOGGER.debug(titleFormat + ": intern map contents {", args);
//				LOGGER.trace("\tINTERNED {");
//				INTERNED.forEach((k,ref) -> {
//					V v = ref.get();
//					if (filter.test(v)) {
//						LOGGER.trace("\t\t{}->{} ; {}", identityHashCode(k), identityHashCode(v), k);
//					}
//				});
//				LOGGER.trace("\t}");
//				LOGGER.trace("\tKEEP_ALIVE {");
//				KEEP_ALIVE.forEach((k,v) -> {
//					if (filter.test(k)) {
//						LOGGER.trace("\t\t{}->{} ; {}", identityHashCode(k), identityHashCode(v), v);
//					}
//				});
//				LOGGER.trace("\t}");
//				LOGGER.debug("}");
//			} else {
//				LOGGER.debug(titleFormat, args);
//			}
		}

		private final Map<K, WeakReference<V>> INTERNED = new WeakHashMap<>();

		/**
		 * The key object we use in {@link #INTERNED} needs to stay alive as long as the
		 * value is in use. This map achieves this.
		 */
		private final Map<V, K> KEEP_ALIVE = new WeakHashMap<>();
	}

	public static void logMapContents(String titleFormat, Object... args) {
		INTERNER.logMapContents(p->true, titleFormat, args);
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(Path.class);
}
