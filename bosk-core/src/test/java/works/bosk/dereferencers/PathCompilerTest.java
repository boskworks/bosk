package works.bosk.dereferencers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import works.bosk.Bosk;
import works.bosk.Bosk.NonexistentEntryException;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.Listing;
import works.bosk.MapValue;
import works.bosk.Path;
import works.bosk.Reference;
import works.bosk.SideTable;
import works.bosk.StateTreeNode;
import works.bosk.TaggedUnion;
import works.bosk.TaggedUnionCase;
import works.bosk.annotations.ReferencePath;
import works.bosk.annotations.TaggedUnionCaseMap;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.NonexistentReferenceException;
import works.bosk.libtesting.AbstractBoskTest;
import works.bosk.libtesting.TestEntityBuilder;
import works.bosk.util.Types;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static works.bosk.BoskConfig.simpleDriver;
import static works.bosk.ListingEntry.LISTING_ENTRY;
import static works.bosk.testing.BoskTestUtils.boskName;

public class PathCompilerTest extends AbstractBoskTest {
	PathCompiler pathCompiler;
	Bosk<TestRoot> bosk;
	TestRoot root;
	TestEntityBuilder teb;

	private final Identifier parentID = Identifier.from("parent");
	private final Identifier child1ID = Identifier.from("child1");

	@BeforeEach
	void setup() throws InvalidTypeException, InterruptedException, IOException {
		pathCompiler = PathCompiler.withSourceType(TestRoot.class);
		bosk = setUpBosk(simpleDriver());
		teb = new TestEntityBuilder(bosk);
		root = initialRoot(bosk);
		bosk.driver().submitReplacement(bosk.rootReference(), root);
		bosk.driver().flush();
	}

	@Test
	void analyze_reportsTargetTypeAndDeletability() throws InvalidTypeException {
		Path path = Path.from("/entities/parent");
		PathInfo analyzed = pathCompiler.analyze(path);
		assertEquals(pathCompiler.targetTypeOf(path), analyzed.targetType());
		assertTrue(analyzed.isDeletable());
		assertSame(pathCompiler.compiled(path), pathCompiler.compiled(analyzed));
		Path nonDeletablePath = Path.from("/entities/parent/string");
		assertFalse(pathCompiler.analyze(nonDeletablePath).isDeletable());
	}

	@Test
	void pathInfo_equalityUsesFullyParameterizedSegments() throws InvalidTypeException {
		Path parameterized = Path.fromParameterized("/entities/-entity-");
		Path concrete = Path.from("/entities/parent");
		PathInfo parameterizedInfo = pathCompiler.analyze(parameterized);
		PathInfo concreteInfo = pathCompiler.analyze(concrete);
		assertEquals(parameterizedInfo, concreteInfo);
		assertEquals(parameterizedInfo.hashCode(), concreteInfo.hashCode());
		assertSame(pathCompiler.compiled(parameterizedInfo), pathCompiler.compiled(concreteInfo));
	}

	@TestFactory
	Stream<DynamicTest> compiler_shouldThrow_withBadPath() {
		return Stream.of(
			assertThrowsInvalidTypeException(Path.from("/no/such/thing")),
			assertThrowsInvalidTypeException(Path.just("-p-")),
			assertThrowsInvalidTypeException(Path.of(TestRoot.Fields.entities, "parent", "-p-"))
		).flatMap(x->x);
	}

	private Stream<DynamicTest> assertThrowsInvalidTypeException(Path path) {
		return Stream.of(
			dynamicTest("Should throw: compiled(" + path + ")", ()->assertThrows(InvalidTypeException.class, () -> pathCompiler.compiled(path))),
			dynamicTest("Should throw: targetTypeOf(" + path + ")", ()->assertThrows(InvalidTypeException.class, () -> pathCompiler.targetTypeOf(path)))
		);
	}

	/**
	 * Ensure we're not allowed to poke around outside the walled garden.
	 */
	@Test
	void noseyPath_throws() {
		assertThrows(InvalidTypeException.class, () -> pathCompiler.compiled(Path.from("/entities/parent/string/length")));
	}

	@TestFactory
	List<DynamicTest> root() {
		Dereferencer expected = dereferencer(
			s->s,
			(s,v)->v,
			(s)->{ throw new IllegalArgumentException("Can't delete root"); }
		);
		return standardEquivalenceTests(expected, "/", new TestRoot(Identifier.from("newRoot"), Catalog.empty(), new StringListValueSubclass("A string"), MapValue.singleton("key", "value")));
	}

	@TestFactory
	List<DynamicTest> catalog() {
		Dereferencer expected = fieldDereferencer(
			TestRoot::entities,
			TestRoot::withEntities
		);
		return standardEquivalenceTests(expected, "/entities", Catalog.empty());
	}

	@TestFactory
	List<DynamicTest> catalogEntry() {
		Dereferencer expected = dereferencer(
			s->s.entities().get(parentID),
			(s,v) -> s.withEntities(s.entities().with(v)),
			s->s.withEntities(s.entities().without(parentID))
		);
		return standardEquivalenceTests(expected, "/entities/parent", teb.blankEntity(parentID, TestEnum.OK));
	}

	@TestFactory
	List<DynamicTest> nestedCatalog() {
		Dereferencer expected = fieldDereferencer(
			s->s.entities().get(parentID).children(),
			(s,v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withChildren(v)))
		);
		return standardEquivalenceTests(expected, "/entities/parent/children", Catalog.empty());
	}

	@TestFactory
	List<DynamicTest> nestedCatalogEntry() {
		// Wow, deep dereferencers get to be a pain to build by hand...
		Dereferencer expected = dereferencer(
			s->s.entities().get(parentID).children().get(child1ID),
			(s,v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withChildren(s.entities().get(parentID).children().with(v)))),
			s-> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withChildren(s.entities().get(parentID).children().without(child1ID))))
		);
		return standardEquivalenceTests(expected, "/entities/parent/children/child1", new TestChild(child1ID, "New child 1", TestEnum.OK, Catalog.empty()));
	}

	@TestFactory
	List<DynamicTest> listing() {
		Dereferencer expected = fieldDereferencer(
			s->s.entities().get(parentID).oddChildren(),
			(s,v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withOddChildren(v)))
		);
		return standardEquivalenceTests(expected, "/entities/parent/oddChildren", Listing.empty(teb.childrenRef(parentID)));
	}

	@TestFactory
	List<DynamicTest> listingEntry() {
		List<DynamicTest> results = new ArrayList<>();
		for (Identifier childID: ids("child1", "child2", "child3", "nonexistent")) {
			Dereferencer expected = dereferencer(
				s->s.entities().get(parentID).oddChildren().containsID(childID) ? LISTING_ENTRY : null,
				(s,v) -> s
					.withEntities(s.entities()
						.with(s.entities().get(parentID)
							.withOddChildren(s.entities().get(parentID).oddChildren()
								.withID(childID)))), // v can only be LISTING_ENTRY
				s -> s
					.withEntities(s.entities()
						.with(s.entities().get(parentID)
							.withOddChildren(s.entities().get(parentID).oddChildren()
								.withoutID(childID))))
			);
			results.addAll(
				standardEquivalenceTests(expected, "/entities/parent/oddChildren/" + childID, LISTING_ENTRY)
			);
		}
		return results;
	}

	@TestFactory
	List<DynamicTest> sideTable() {
		Dereferencer expected = fieldDereferencer(
			s->s.entities().get(parentID).stringSideTable(),
			(s,v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withStringSideTable(v)))
		);
		return standardEquivalenceTests(expected, "/entities/parent/stringSideTable", SideTable.empty(teb.childrenRef(parentID)));
	}

	@TestFactory
	List<DynamicTest> sideTableEntry() {
		List<DynamicTest> results = new ArrayList<>();
		for (Identifier childID: ids("child1", "child2", "child3", "nonexistent")) {
			Dereferencer expected = dereferencer(
				s->s.entities().get(parentID).stringSideTable().get(childID),
				(s,v) -> s
					.withEntities(s.entities()
						.with(s.entities().get(parentID)
							.withStringSideTable(s.entities().get(parentID).stringSideTable()
								.with(childID, v)))),
				s -> s
					.withEntities(s.entities()
						.with(s.entities().get(parentID)
							.withStringSideTable(s.entities().get(parentID).stringSideTable()
								.without(childID))))
			);
			results.addAll(
				standardEquivalenceTests(expected, "/entities/parent/stringSideTable/" + childID, "Example string")
			);
		}
		return results;
	}

	@TestFactory
	List<DynamicTest> optional() {
		Dereferencer expected = dereferencer(
			s->s.entities().get(parentID).optionals().optionalString().orElse(null),
			(s,v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withOptionals(s.entities().get(parentID).optionals()
							.withOptionalString(Optional.of(v))))),
			s -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withOptionals(s.entities().get(parentID).optionals()
							.withOptionalString(Optional.empty()))))
		);
		return standardEquivalenceTests(expected, "/entities/parent/optionals/optionalString", "Example string");
	}

	@TestFactory
	List<DynamicTest> taggedUnionCase() {
		Dereferencer expected = dereferencer(
			s -> (TaggedUnionCase1) s.entities().get(parentID).variant().value(),
			(s, v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withVariant(TaggedUnion.of(v)))),
			s -> {
				throw new IllegalArgumentException("Cannot delete a tagged-union case");
			}
		);
		return standardEquivalenceTests(expected, "/entities/parent/variant/variant1", new TaggedUnionCase1("new"));
	}

	@TestFactory
	List<DynamicTest> taggedUnionCaseField() {
		Dereferencer expected = dereferencer(
			s -> ((TaggedUnionCase1) s.entities().get(parentID).variant().value()).stringField(),
			(s, v) -> s
				.withEntities(s.entities()
					.with(s.entities().get(parentID)
						.withVariant(TaggedUnion.of(new TaggedUnionCase1(v))))),
			s -> {
				throw new IllegalArgumentException("Cannot delete a field");
			}
		);
		return standardEquivalenceTests(expected, "/entities/parent/variant/variant1/stringField", "new");
	}

	@Test
	void analyzeAndReferenceCreation_deferDereferencerCompilation() throws ClassNotFoundException, NoSuchMethodException, InvocationTargetException, InstantiationException, IllegalAccessException, InvalidTypeException {
		AtomicInteger dereferencerRuntimeLoads = new AtomicInteger();
		ClassLoader countingLoader = new ClassLoader(getClass().getClassLoader()) {
			private volatile Class<?> loadedSimpleEntity;

			@Override
			protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
				if ("works.bosk.dereferencers.DereferencerRuntime".equals(name)) {
					dereferencerRuntimeLoads.incrementAndGet();
				}
				if (SimpleEntity.class.getName().equals(name)) {
					synchronized (this) {
						if (loadedSimpleEntity == null) {
							byte[] bytes = classBytes(SimpleEntity.class);
							Class<?> c = defineClass(name, bytes, 0, bytes.length);
							if (resolve) {
								resolveClass(c);
							}
							loadedSimpleEntity = c;
						}
						return loadedSimpleEntity;
					}
				} else {
					return super.loadClass(name, resolve);
				}
			}
		};

		Class<? extends StateTreeNode> rootClass = countingLoader.loadClass(SimpleEntity.class.getName()).asSubclass(StateTreeNode.class);
		Identifier rootID = Identifier.from("root");
		StateTreeNode initialRoot = rootClass.getConstructor(Identifier.class).newInstance(rootID);
		Bosk<StateTreeNode> lazyBosk = new Bosk<>(
			boskName("Lazy"),
			rootClass,
			_ -> initialRoot,
			BoskConfig.simple());
		Reference<Identifier> idRef = lazyBosk.rootReference().then(Identifier.class, Path.from("/id"));
		assertEquals(0, dereferencerRuntimeLoads.get(), "Creating a reference must not compile a dereferencer");
		try (var _ = lazyBosk.readSession()) {
			assertSame(rootID, idRef.valueIfExists());
		}
		assertTrue(dereferencerRuntimeLoads.get() > 0, "First read must compile the dereferencer");
	}

	@Test
	void differentClassLoader() throws ClassNotFoundException, NoSuchMethodException, InvocationTargetException, InstantiationException, IllegalAccessException, InvalidTypeException {
		ClassLoader parent = getClass().getClassLoader();
		ClassLoader classLoader = new ClassLoader(parent) {
			volatile Class<?> memo = null;

			@Override
			protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
				if (SimpleEntity.class.getName().equals(name)) {
					synchronized (this) {
						if (memo == null) {
							byte[] bytes = classBytes(SimpleEntity.class);
							Class<?> c = defineClass(name, bytes, 0, bytes.length);
							if (resolve) {
								resolveClass(c);
							}
							memo = c;
						}
					}
					return memo;
				} else {
					return super.loadClass(name, resolve);
				}
			}
		};

		Class<? extends StateTreeNode> rootClass = SimpleEntity.class;
		@SuppressWarnings({"unchecked","rawtypes"})
		Class<? extends StateTreeNode> differentRootClass = (Class)classLoader.loadClass(SimpleEntity.class.getName());
		assertNotSame(rootClass, differentRootClass);

		Identifier rootID = Identifier.from("root");
		StateTreeNode initialRoot = differentRootClass
			.getConstructor(Identifier.class)
			.newInstance(rootID);
		Bosk<StateTreeNode> differentBosk = new Bosk<>(
			boskName("Different"),
			differentRootClass,
			_ -> initialRoot,
			BoskConfig.simple());
		Reference<Identifier> idRef = differentBosk.rootReference().then(Identifier.class, Path.from(
			"/id" ));

		try (Bosk<?>.ReadSession _ = differentBosk.readSession()) {
			assertSame(rootID, idRef.valueIfExists());
		}
	}

	@Test
	void parameterize_similarPaths_sameDereferencer() throws InvalidTypeException {
		Path p1 = Path.of(TestRoot.Fields.entities, "e1", TestEntity.Fields.children, "c1", TestChild.Fields.string);
		Path p2 = Path.of(TestRoot.Fields.entities, "e2", TestEntity.Fields.children, "c2", TestChild.Fields.string);
		Dereferencer d1 = pathCompiler.compiled(p1);
		System.gc(); // Compiled dereferencers must remain identical across GC.
		Dereferencer d2 = pathCompiler.compiled(p2);
		assertSame(d1, d2);
	}

	@Test
	void parameterize_catalogEntry_entryType() throws InvalidTypeException {
		Path p1 = Path.of(TestRoot.Fields.entities, "e1");
		Path expected = Path.of(TestRoot.Fields.entities, "-testEntity-");
		assertEquals(expected, pathCompiler.fullyParameterizedPathOf(p1));
	}

	@Test
	void parameterize_listingEntry_entryType() throws InvalidTypeException {
		Path p1 = Path.of(
			TestRoot.Fields.entities, "e1",
			TestEntity.Fields.oddChildren, "c1");
		Path expected = Path.of(
			TestRoot.Fields.entities, "-testEntity-",
			TestEntity.Fields.oddChildren, "-testChild-");
		assertEquals(expected, pathCompiler.fullyParameterizedPathOf(p1));
	}

	@Test
	void parameterize_sideTableEntry_keyType() throws InvalidTypeException {
		Path p1 = Path.of(
			TestRoot.Fields.entities, "e1",
			TestEntity.Fields.stringSideTable, "c1");
		Path expected = Path.of(
			TestRoot.Fields.entities, "-testEntity-",
			TestEntity.Fields.stringSideTable, "-testChild-");
		assertEquals(expected, pathCompiler.fullyParameterizedPathOf(p1));
	}

	@Test
	void parameterize_optional_fieldName() throws InvalidTypeException {
		Path p1 = Path.of(
			TestRoot.Fields.entities, "e1",
			TestEntity.Fields.optionals, Optionals.Fields.optionalString);
		Path expected = Path.of(
			TestRoot.Fields.entities, "-testEntity-",
			TestEntity.Fields.optionals, Optionals.Fields.optionalString);
		assertEquals(expected, pathCompiler.fullyParameterizedPathOf(p1));
	}

	@Test
	void parameterize_phantom_fieldName() throws InvalidTypeException {
		Path p1 = Path.of(
			TestRoot.Fields.entities, "e1",
			TestEntity.Fields.phantoms, Phantoms.Fields.phantomString);
		Path expected = Path.of(
			TestRoot.Fields.entities, "-testEntity-",
			TestEntity.Fields.phantoms, Phantoms.Fields.phantomString);
		assertEquals(expected, pathCompiler.fullyParameterizedPathOf(p1));
	}

	@Test
	void parameterize_recursivePath_disambiguated() throws InvalidTypeException {
		Path p1 = Path.of(
			TestRoot.Fields.entities, "e1",
			TestEntity.Fields.children, "c1",
			TestChild.Fields.recursiveChildren, "c2");
		Path parameterized = Path.of(
			TestRoot.Fields.entities, "-testEntity-",
			TestEntity.Fields.children, "-testChild-",
			TestChild.Fields.recursiveChildren, "-testChild_2-");
		assertEquals(parameterized, pathCompiler.fullyParameterizedPathOf(p1));
		pathCompiler.compiled(p1); // just make sure this doesn't throw
	}

	public record SimpleEntity(Identifier id) implements Entity { }

	public record ExtraMethodRoot(Identifier id, String value) implements StateTreeNode {
		public String computed() {
			return value + "!";
		}

		public static String staticMethod() {
			return "static";
		}
	}

	@Test
	void nonRecordComponent_throwsInvalidTypeException() {
		assertInvalidRecordComponent(PathCompiler.withSourceType(ExtraMethodRoot.class), "computed");
	}

	@Test
	void staticMethod_throwsInvalidTypeException() {
		assertInvalidRecordComponent(PathCompiler.withSourceType(ExtraMethodRoot.class), "staticMethod");
	}

	@Test
	void missingComponent_throwsInvalidTypeException() {
		assertInvalidRecordComponent(PathCompiler.withSourceType(ExtraMethodRoot.class), "missing");
	}

	private static void assertInvalidRecordComponent(PathCompiler compiler, String segment) {
		Path path = Path.just(segment);
		InvalidTypeException targetTypeException = assertThrows(InvalidTypeException.class,
			() -> compiler.targetTypeOf(path));
		assertTrue(targetTypeException.getMessage().contains(segment),
			"Exception message must mention the invalid record component name");
		InvalidTypeException compiledException = assertThrows(InvalidTypeException.class,
			() -> compiler.compiled(path));
		assertTrue(compiledException.getMessage().contains(segment),
			"Exception message must mention the invalid record component name");
	}

	public record RecordA(String value) implements StateTreeNode {}

	public record RecordB(String value) implements StateTreeNode {}

	@Test
	void pathInfo_isScopedToSourceType() throws InvalidTypeException {
		PathCompiler compiler = PathCompiler.withSourceType(RecordA.class);
		PathCompiler otherCompiler = PathCompiler.withSourceType(RecordB.class);
		Path path = Path.just("value");
		PathInfo pathInfo = compiler.analyze(path);
		PathInfo otherPathInfo = otherCompiler.analyze(path);
		assertNotEquals(pathInfo, otherPathInfo);
		assertThrows(IllegalArgumentException.class, () -> compiler.compiled(otherPathInfo));
	}

	private byte[] classBytes(Class<?> c) {
		InputStream inputStream = c.getClassLoader().getResourceAsStream(
			c.getName().replace('.', '/') + ".class");
		try (ByteArrayOutputStream byteStream = new ByteArrayOutputStream()) {
			int codePoint;
			while ( (codePoint = inputStream.read()) != -1 ) {
				byteStream.write(codePoint);
			}
			return byteStream.toByteArray();
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}


	private List<DynamicTest> standardEquivalenceTests(Dereferencer expected, String pathString, Object exampleValue) {
		String description = '[' + pathString + ']';
		Path path = Path.from(pathString);

		Reference<?> ref;
		Dereferencer actual;
		try {
			// This code uses PathCompiler. A bug there can cause these to throw.
			// Because this is a test of PathCompiler, we want this to look like
			// a test failure, not an initialization error, especially because
			// pitest doesn't count initialization errors as "killed mutations".
			ref = bosk.rootReference().then(Object.class, path);
			actual = pathCompiler.compiled(path);
		} catch (Exception | AssertionError e) {
			return singletonList(DynamicTest.dynamicTest(description + ": PathCompiler should not throw", () -> { throw new AssertionError("PathCompiler exception", e); }));
		}

		// The pattern here is:
		// 1. Determine the expected behaviour before the test begins, outside any lambdas
		// 2. If the expected behaviour is a valid exception that a Dereferencer may throw, create a test that asserts the same exception
		// 3. else, create a test that asserts the correct return value
		// 4. Bonus: also assert the correct result from the corresponding Reference method
		List<DynamicTest> tests = new ArrayList<>();

		try {
			Object expectedGet = expected.get(root, ref);
			tests.add(dynamicTest(description + ": Dereferencer.get should return the right object", () ->
				assertSame(expectedGet, actual.get(root, ref))));
			try (Bosk<TestRoot>.ReadSession session = bosk.readSession()) {
				tests.add(dynamicTest(description + ": Reference.value should return the right object", () ->
					usingSession(session, () -> assertSame(expectedGet, ref.value()))));
				tests.add(dynamicTest(description + ": Reference.valueIfExists should return the right object", () ->
					usingSession(session, () -> assertSame(expectedGet, ref.valueIfExists()))));
				tests.add(dynamicTest(description + ": Reference.optionalValue should return the right object", () ->
					usingSession(session, () -> assertSame(expectedGet, ref.optionalValue().orElse(null)))));
			}
		} catch (NonexistentEntryException e) {
			tests.add(dynamicTest(description + ": Dereferencer.get should throw " + e.getClass().getSimpleName(), () ->
				assertThrows(e.getClass(), () -> actual.get(root, ref))));
			try (Bosk<TestRoot>.ReadSession session = bosk.readSession()) {
				tests.add(dynamicTest(description + ": Reference.value should throw " + e.getClass().getSimpleName(), () ->
					usingSession(session, () -> assertThrows(NonexistentReferenceException.class, ref::value))));
				tests.add(dynamicTest(description + ": Reference.valueIfExists should return null", () ->
					usingSession(session, () -> assertNull(ref.valueIfExists()))));
				tests.add(dynamicTest(description + ": Reference.optionalValue should return empty()", () ->
					usingSession(session, () -> assertFalse(ref.optionalValue().isPresent()))));
			}
		}

		try {
			Object expectedWith = expected.with(root, ref, exampleValue);
			tests.add(dynamicTest(description + ": Dereferencer.with should return the expected result", () ->
			{
				Object actualWith = actual.with(root, ref, exampleValue);
				assertEquals(expectedWith, actualWith);
				assertSame(exampleValue, actual.get(actualWith, ref), description + ": Dereferencer.get after with should return the new value");
			}));
		} catch (NonexistentEntryException | IllegalArgumentException e) {
			tests.add(dynamicTest(description + ": With should throw " + e.getClass().getSimpleName(), () ->
				assertThrows(e.getClass(), () -> actual.with(root, ref, exampleValue))));
		}

		try {
			Object expectedWithout = expected.without(root, ref);
			tests.add(dynamicTest(description + ": Dereferencer.without should return the expected result", () ->
			{
				Object actualWithout = actual.without(root, ref);
				assertEquals(expectedWithout, actualWithout);
				assertThrows(NonexistentEntryException.class, () -> actual.get(actualWithout, ref), description + ": Dereferencer.get after without should throw NonexistentEntryException");
			}));
		} catch (NonexistentEntryException | IllegalArgumentException e) {
			tests.add(dynamicTest(description + ": Dereferencer.without should throw " + e.getClass().getSimpleName(), () ->
				assertThrows(e.getClass(), () -> actual.without(root, ref))));
		}

		return tests;
	}

	private void usingSession(Bosk<TestRoot>.ReadSession session, Runnable action) {
		try (@SuppressWarnings("unused") Bosk<TestRoot>.ReadSession rc = session.adopt()) {
			action.run();
		}
	}

	@SuppressWarnings("unchecked")
	private <V> Dereferencer dereferencer(Function<TestRoot, V> get, BiFunction<TestRoot, V, TestRoot> with, Function<TestRoot, TestRoot> without) {
		return new Dereferencer() {
			@Override public Object get(Object source, Reference<?> ref) throws NonexistentEntryException { return throwIfNull(get.apply((TestRoot) source)); }
			@Override public Object with(Object source, Reference<?> ref, Object newValue) { return with.apply((TestRoot)source, (V)newValue); }
			@Override public Object without(Object source, Reference<?> ref) { return without.apply((TestRoot)source); }

			/**
			 * As a convenience, getter is allowed to return null in lieu of throwing NonexistentEntryException
			 */
			private Object throwIfNull(Object obj) throws NonexistentEntryException {
				if (obj == null) {
					throw new NonexistentEntryException(Path.just("UNAVAILABLE"));
				} else {
					return obj;
				}
			}

		};
	}

	private <V> Dereferencer fieldDereferencer(Function<TestRoot, V> get, BiFunction<TestRoot, V, TestRoot> with) {
		return dereferencer(get, with, s -> {
			throw new IllegalArgumentException("Cant delete field");
		});
	}

	private Iterable<Identifier> ids(String... strings) {
		return Stream.of(strings).map(Identifier::from)::iterator;
	}

	public record GenericNode<T>(T value) implements StateTreeNode {}

	public record GenericNodeRoot(GenericNode<String> node) implements StateTreeNode {}

	public record MultiGenericNodeRoot(GenericNode<String> stringNode, GenericNode<Integer> intNode) implements StateTreeNode {}

	public interface GenericNodeRefs {
		@ReferencePath("/node")
		Reference<GenericNode<String>> node();

		@ReferencePath("/node/value")
		Reference<String> value();
	}

	@Test
	void referenceIntoGenericNode() throws InvalidTypeException {
		var genericBosk = Bosk.simple("test", new GenericNodeRoot(new GenericNode<>("hello")));
		var refs = genericBosk.rootReference().buildReferences(GenericNodeRefs.class);
		try (var _ = genericBosk.readSession()) {
			assertEquals("hello", refs.value().value());
			assertEquals(new GenericNode<>("hello"), refs.node().value());
			assertEquals(Types.parameterizedType(GenericNode.class, String.class), refs.node().targetType());
		}
	}

	@Test
	void multipleGenericInstantiations_useRespectiveTypes() throws InvalidTypeException, InterruptedException, IOException {
		var bosk = Bosk.simple("test", new MultiGenericNodeRoot(
			new GenericNode<>("hello"),
			new GenericNode<>(42)));
		PathCompiler compiler = PathCompiler.withSourceType(MultiGenericNodeRoot.class);
		Path stringPath = Path.of("stringNode", "value");
		Path intPath = Path.of("intNode", "value");
		assertEquals(String.class, compiler.targetTypeOf(stringPath));
		assertEquals(Integer.class, compiler.targetTypeOf(intPath));
		Reference<String> stringRef = bosk.rootReference().then(String.class, stringPath);
		Reference<Integer> intRef = bosk.rootReference().then(Integer.class, intPath);
		try (var _ = bosk.readSession()) {
			assertEquals("hello", stringRef.value());
			assertEquals(42, intRef.value());
		}
		bosk.driver().submitReplacement(stringRef, "goodbye");
		bosk.driver().submitReplacement(intRef, 43);
		bosk.driver().flush();
		try (var _ = bosk.readSession()) {
			assertEquals("goodbye", stringRef.value());
			assertEquals(43, intRef.value());
		}
	}

	public record GenericVariantRoot(TaggedUnion<GenericVariant<String>> variant) implements StateTreeNode {}

	public interface GenericVariant<T> extends TaggedUnionCase {
		@TaggedUnionCaseMap
		MapValue<Type> CASES = MapValue.singleton("caseA",
			Types.parameterizedType(GenericCase.class, GenericVariant.class.getTypeParameters()[0]));
	}

	public record GenericCase<T>(T value) implements GenericVariant<T> {
		@Override public String tag() { return "caseA"; }
	}

	public interface GenericVariantRefs {
		@ReferencePath("/variant/caseA/value")
		Reference<String> value();
	}

	@Test
	void referenceIntoGenericTaggedUnionCase() throws InvalidTypeException {
		var variantBosk = Bosk.simple("test", new GenericVariantRoot(TaggedUnion.of(new GenericCase<>("hello"))));
		var refs = variantBosk.rootReference().buildReferences(GenericVariantRefs.class);
		try (var _ = variantBosk.readSession()) {
			assertEquals("hello", refs.value().value());
		}
	}

}
