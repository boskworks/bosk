package works.bosk;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import works.bosk.exceptions.MalformedPathException;

import static java.lang.Character.isDigit;
import static java.lang.String.format;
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
 * Two Path objects are equal if they contain the same segments in the same order.
 * Each Path's hash code is computed as it is built, so paths with different hashes are rejected
 * without comparing segments, while equal paths compare their segments.
 *
 * @author pdoyle
 */
public abstract class Path implements Iterable<String> {
	private final int hash;

	Path(int hash) {
		this.hash = hash;
	}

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
			List<String> remainder = segments.subList(1, segments.size());
			if (isParameterSegment(firstSegment)) {
				if (segmentStream().anyMatch(firstSegment::equals)) {
					throw new MalformedPathException("Duplicate path parameter \"" + firstSegment + "\"");
				} else {
					return new IndefinitePath(this, firstSegment).then(remainder);
				}
			} else {
				NestedPath next = isDefinite()
						? new DefinitePath(this, firstSegment)
						: new IndefinitePath(this, firstSegment);
				return next.then(remainder);
			}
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

	/**
	 * @return the number of parameter segments in this path.
	 * To check whether this path has no parameters, use {@link #isDefinite()}
	 * rather than comparing it to zero.
	 */
	public abstract int numParameters();

	/**
	 * @return true if this path contains no parameter segments
	 */
	public abstract boolean isDefinite();

	/**
	 * @throws IllegalArgumentException if {@link #isDefinite()} returns true
	 */
	public abstract int firstParameterIndex();

	@Override
	public final String toString() {
		return urlEncoded();
	}

	@Override
	public final int hashCode() {
		return hash;
	}

	@Override
	public final boolean equals(Object obj) {
		if (this == obj) {
			return true;
		}
		if (!(obj instanceof Path other)) {
			return false;
		}
		return hash == other.hash
			&& length() == other.length()
			&& equalsImpl(other);
	}

	/**
	 * Compares this path's segments with another path's segments.
	 * Called only after {@link #equals} has matched hash codes and lengths.
	 */
	protected abstract boolean equalsImpl(Path other);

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
		assert definitePath.isDefinite(): "Parameter " + definitePath.segment(definitePath.firstParameterIndex()) + " must be bound";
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
	 * Equivalent to {@code boundBy(parametersFrom(asList(id)))}.
	 *
	 * @param id the value substituted for this path's first parameter
	 * @return a path like this one, but with its first parameter bound to the given value
	 * @throws IllegalArgumentException if this path has no parameters
	 */
	public final Path boundTo(Identifier id) {
		return boundToFirst(id);
	}

	/**
	 * Binds this path's first parameter to {@code id}.
	 *
	 * @param id the value substituted for this path's first parameter
	 * @return a path like this one, but with its first parameter bound to {@code id}
	 * @throws IllegalArgumentException if this path has no parameters
	 */
	protected abstract Path boundToFirst(Identifier id);

	/**
	 * Equivalent to {@code boundBy(parametersFrom(asList(ids)))}.
	 *
	 * @return a path like this one, but with the first N parameters bound to the given values,
	 * where N is the number of ids
	 * @throws IllegalArgumentException if this path has fewer parameters than <code>ids.length</code>
	 */
	public final Path boundTo(Identifier... ids) {
		if (ids.length == 0) {
			return this;
		}
		// boundToImpl reads and advances this shared cursor to bind the next identifier in path
		// order, avoiding a result holder allocation at every recursion level.
		int[] nextIdIndex = {0};
		Path result = boundToImpl(ids, nextIdIndex);
		if (nextIdIndex[0] < ids.length) {
			throw new IllegalArgumentException("Path has fewer than " + ids.length + " parameters: " + this);
		}
		return result;
	}

	/**
	 * Binds the first parameter segments of this path to {@code ids}, in path order.
	 *
	 * @param ids the identifiers to bind
	 * @param nextIdIndex a one-element array containing the index of the next identifier to
	 * bind. The recursive calls share this array: a parameter segment reads the current index
	 * to choose its identifier, then advances it for later parameters as the traversal unwinds
	 * from the prefix. This avoids constructing a BindingEnvironment, allocating a
	 * path-and-index holder at every recursion level, or storing parameter counts on every Path.
	 */
	protected abstract Path boundToImpl(Identifier[] ids, int[] nextIdIndex);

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
	private static abstract class NestedPath extends Path {
		private final Path prefix;
		private final String segment;
		private final int length;

		NestedPath(Path prefix, String segment) {
			super(31 * prefix.hashCode() + segment.hashCode());
			this.prefix = prefix;
			this.segment = segment;
			this.length = 1 + prefix.length();
		}

		final Path prefix() { return prefix; }
		final String segment() { return segment; }

		@Override public int length() { return length; }
		@Override public String lastSegment() { return segment; }

		@Override
		protected boolean equalsImpl(Path other) {
			if (other instanceof NestedPath that) {
				return segment.equals(that.segment) && prefix.equals(that.prefix);
			} else {
				return false;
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
	 * A non-empty {@link Path} containing no parameter segments.
	 */
	private static final class DefinitePath extends NestedPath {
		DefinitePath(Path prefix, String segment) {
			super(prefix, segment);
		}

		@Override
		public int numParameters() {
			return 0;
		}

		@Override
		public boolean isDefinite() {
			return true;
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
		protected Path boundToFirst(Identifier id) {
			throw new IllegalArgumentException("Path has no parameters: " + this);
		}

		@Override
		protected Path boundToImpl(Identifier[] ids, int[] nextIdIndex) {
			return this;
		}
	}

	/**
	 * A non-empty {@link Path} containing at least one parameter segment.
	 */
	private static final class IndefinitePath extends NestedPath {
		IndefinitePath(Path prefix, String segment) {
			super(prefix, segment);
		}

		@Override
		public int numParameters() {
			return prefix().numParameters() + (isParameterSegment(segment()) ? 1 : 0);
		}

		@Override
		public boolean isDefinite() {
			return false;
		}

		@Override
		public int firstParameterIndex() {
			if (prefix().isDefinite()) {
				assert isParameterSegment(segment());
				return prefix().length();
			} else {
				return prefix().firstParameterIndex();
			}
		}

		@Override
		public Path boundBy(BindingEnvironment bindings) {
			Path newPrefix = prefix().boundBy(bindings);
			String newSegment = segment();
			if (isParameterSegment(segment())) {
				Identifier id = bindings.getOrDefault(parameterNameFromSegment(segment()), null);
				if (id != null) {
					newSegment = id.toString();
				}
			}
			return rebuildIfChanged(newPrefix, newSegment);
		}

		@Override
		protected Path boundToFirst(Identifier id) {
			if (prefix().isDefinite()) {
				assert isParameterSegment(segment());
				assert id != null;
				return prefix().then(id.toString());
			} else {
				return rebuildIfChanged(prefix().boundToFirst(id), segment());
			}
		}

		@Override
		protected Path boundToImpl(Identifier[] ids, int[] nextIdIndex) {
			Path newPrefix = prefix().boundToImpl(ids, nextIdIndex);
			String newSegment = segment();
			if (isParameterSegment(segment()) && nextIdIndex[0] < ids.length) {
				// Read and advance the shared cursor: each parameter consumes the next identifier
				// in path order as recursion unwinds from the prefix.
				int idIndex = nextIdIndex[0]++;
				Identifier id = ids[idIndex];
				assert id != null;
				newSegment = id.toString();
			}
			return rebuildIfChanged(newPrefix, newSegment);
		}

		private Path rebuildIfChanged(Path newPrefix, String newSegment) {
			if (newPrefix == prefix() && newSegment.equals(segment())) {
				// Reuse this node only when the prefix itself was reused and the segment is unchanged;
				// a changed prefix or segment rebuilds this node and every enclosing node.
				return this;
			} else {
				return newPrefix.then(newSegment);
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
		RootPath() {
			super(0);
		}

		@Override public int length() { return 0; }

		@Override
		public boolean isDefinite() {
			return true;
		}

		@Override
		protected boolean equalsImpl(Path other) {
			assert other.isEmpty();
			return true;
		}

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
		protected Path boundToFirst(Identifier id) {
			throw new IllegalArgumentException("Path has no parameters: " + this);
		}

		@Override
		protected Path boundToImpl(Identifier[] ids, int[] nextIdIndex) {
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

}
