package works.bosk;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import works.bosk.annotations.ReferencePath;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.libtesting.AbstractBoskTest;
import works.bosk.libtesting.TestEntityBuilder;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.BoskConfig.simpleDriver;
import static works.bosk.SideTable.toSideTable;

class SideTableTest extends AbstractBoskTest {
	Bosk<TestRoot> bosk;
	Refs refs;
	Bosk<TestRoot>.ReadSession readSession;
	TestEntity firstEntity;

	public interface Refs {
		@ReferencePath("/entities") CatalogReference<TestEntity> entities();
		@ReferencePath("/entities/parent/children") CatalogReference<TestChild> children();
		@ReferencePath("/entities/parent/stringSideTable") SideTableReference<TestChild, String> sideTable();
	}

	@BeforeEach
	void setup() throws InvalidTypeException {
		bosk = setUpBosk(simpleDriver());
		refs = bosk.buildReferences(Refs.class);

		readSession = bosk.readSession();
		firstEntity = refs.entities().value().iterator().next();
	}

	@AfterEach
	void teardown() {
		readSession.close();
	}

	@Test
	void empty_matchesEmptyMap() {
		assertEqualsOrderedMap(emptyMap(), SideTable.empty(refs.entities()));
	}

	@Test
	void singleton_matchesSingletonMap() {
		Identifier id = Identifier.from("x");
		assertEqualsOrderedMap(singletonMap(id, "value"), SideTable.of(refs.entities(), id, "value"));
		assertEqualsOrderedMap(singletonMap(firstEntity.id(), "value"), SideTable.of(refs.entities(), firstEntity, "value"));
	}

	@Test
	void has() {
		SideTable<TestEntity, String> table = SideTable.of(refs.entities(), firstEntity, "value");
		assertTrue(table.hasID(firstEntity.id()));
		assertTrue(table.hasKey(firstEntity));

		Identifier nonexistent = Identifier.from("nonexistent");
		assertFalse(table.hasID(nonexistent));
		assertFalse(table.hasKey(firstEntity.withId(nonexistent)));
	}

	@Test
	void withWithoutAndUpdatedWith_matchMapOperations() throws InvalidTypeException {
		TestEntityBuilder builder = new TestEntityBuilder(bosk);
		TestEntity entity1 = builder.blankEntity(Identifier.from("w1"), TestEnum.OK);
		TestEntity entity2 = builder.blankEntity(Identifier.from("w2"), TestEnum.OK);
		Identifier id3 = Identifier.from("w3");
		SideTable<TestEntity, String> table = SideTable.<TestEntity, String>empty(refs.entities())
			.with(entity1, "v1")
			.with(entity2.id(), "v2");

		Map<Identifier, String> expected = new LinkedHashMap<>();
		expected.put(entity1.id(), "v1");
		expected.put(entity2.id(), "v2");
		assertEquals(expected, table.asMap());

		table = table
			.updatedWith(entity1.id(), () -> "unexpected", v -> v + "-updated")
			.updatedWith(id3, () -> "created", v -> "unexpected");
		expected.put(entity1.id(), "v1-updated");
		expected.put(id3, "created");
		assertEquals(expected, table.asMap());

		expected.remove(entity1.id());
		assertEquals(expected, table.without(entity1).asMap());
		expected.remove(entity2.id());
		assertEquals(expected, table.without(entity1).without(entity2.id()).asMap());
	}

	@Test
	void valueEntryStream_returnsEntityKeyAndValue() {
		try (var _ = bosk.readSession()) {
			TestChild child2 = refs.children().value().get(Identifier.from("child2"));
			List<Map.Entry<TestChild, String>> expected = List.of(Map.entry(child2, "I'm child 2"));
			assertEquals(expected, refs.sideTable().value().valueEntryStream().toList());
			assertEquals(List.of(),
				SideTable.<TestChild, String>empty(refs.children()).valueEntryStream().toList());
		}
	}

	@Test
	void multipleEntries_matchesLinkedHashMap() {
		// Note that these IDs are not in lexicographic order. This tests that we retain insertion order.
		Identifier id1 = Identifier.from("first");
		Identifier id2 = Identifier.from("second");
		Identifier id3 = Identifier.from("third");
		Identifier id4 = Identifier.from("fourth");
		Map<Identifier, String> expected = new LinkedHashMap<>();
		expected.put(id1, "value1");
		expected.put(id2, "value2");
		expected.put(id3, "value3");
		expected.put(id4, "value4");

		assertEqualsOrderedMap(expected, SideTable.copyOf(refs.entities(), expected));
		assertEqualsOrderedMap(expected, SideTable.fromFunction(refs.entities(), expected.keySet().stream(), expected::get));
		assertEqualsOrderedMap(expected, SideTable.fromEntries(refs.entities(), expected.entrySet().stream()));
	}

	@Test
	void duplicateEntries_throws() {
		assertThrows(IllegalArgumentException.class, ()-> {
			SideTable.fromFunction(refs.entities(), Stream.of("dup", "dup").map(Identifier::from), Identifier::toString);
		});
		assertThrows(IllegalArgumentException.class, ()-> {
			SideTable.fromEntries(refs.entities(), Stream.of("dup", "dup").map(v -> new SimpleEntry<>(Identifier.from(v), v)));
		});
	}

	@Test
	void nulls_disallowed() {
		Map<Identifier, TestEntity> contents = new HashMap<>();

		contents.put(null, firstEntity);
		assertThrows(NullPointerException.class, ()-> SideTable.copyOf(refs.entities(), contents));

		contents.clear();
		contents.put(firstEntity.id(), null);
		assertThrows(NullPointerException.class, ()-> SideTable.copyOf(refs.entities(), contents));
	}

	@Test
	void forEachValue_expectedResults() {
		Map<TestChild, String> expected = new LinkedHashMap<>();
		Map<TestChild, String> actual = new LinkedHashMap<>();
		try (var _ = bosk.readSession()) {
			SideTable<TestChild, String> sideTable = refs.sideTable().value();

			// Record everything that forEachValue produces
			sideTable.forEachValue(actual::put);

			// Compute what it ought to have produced
			Catalog<TestChild> entities = refs.children().value();
			expected.put(entities.get(Identifier.from("child2")), "I'm child 2");
		}

		assertEquals(expected, actual);
	}

	@Test
	void collector_works() throws InvalidTypeException {
		var builder = new TestEntityBuilder(bosk);
		var items = List.of("a", "b", "c", "d", "e"); // Enough to make accidental correct ordering unlikely
		SideTable<TestEntity, TestEntity> sideTable = items.stream()
			.collect(toSideTable(refs.entities(),
				Identifier::from,
				s -> builder.blankEntity(Identifier.from(s), TestEnum.OK)));

		assertEquals(items.stream().map(Identifier::from).toList(), List.copyOf(sideTable.ids()));
		sideTable.forEachID((id,value) -> {
			assertEquals(id, value.id());
		});
	}

	private <V> void assertEqualsOrderedMap(Map<Identifier,V> expected, SideTable<TestEntity,V> actual) {
		assertEquals(expected, actual.asMap());

		assertEquals(expected.isEmpty(), actual.isEmpty());
		assertEquals(expected.size(), actual.size());
		assertEquals(new ArrayList<>(expected.keySet()), List.copyOf(actual.ids()));
		assertEquals(Listing.of(refs.entities(), actual.ids()), actual.keys());
		assertEquals(new ArrayList<>(expected.values()), new ArrayList<>(actual.values()));
		assertEquals(new ArrayList<>(expected.entrySet()), new ArrayList<>(actual.idEntrySet()));

		ArrayList<Identifier> expectedIDs = new ArrayList<>(expected.keySet());
		assertEquals(expectedIDs, List.copyOf(actual.ids()));
		assertEquals(expectedIDs, actual.keys().idStream().collect(toList()));

		expected.forEach((id,value) -> {
			assertEquals(expected.get(id), actual.get(id));
			TestEntity phonyEntity = firstEntity.withId(id);
			assertEquals(expected.get(id), actual.get(phonyEntity));
			assertTrue(actual.hasID(id));
			assertTrue(actual.hasKey(phonyEntity));
		});

		// No dupes
		Map<Identifier, V> encounteredItems = new LinkedHashMap<>();
		actual.forEachID((id, v) -> {
			V existing = encounteredItems.put(id,v);
			assertNull(existing);
		});
		assertEquals(expected, encounteredItems);

		// Sundry checks
		assertEquals(refs.entities(), actual.domain());
	}
}
