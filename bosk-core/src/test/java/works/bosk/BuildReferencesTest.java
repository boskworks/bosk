package works.bosk;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import works.bosk.annotations.ReferencePath;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.libtesting.AbstractBoskTest;
import works.bosk.libtesting.TestEntityBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static works.bosk.BoskConfig.simpleDriver;

public class BuildReferencesTest extends AbstractBoskTest {
	static Bosk<TestRoot> bosk;
	static TestEntityBuilder teb;
	static Refs refs;

	static final Identifier parentID = Identifier.from("parent");
	static final Identifier childID = Identifier.from("child");

	@BeforeAll
	static void setup() throws InvalidTypeException {
		bosk = setUpBosk(simpleDriver());
		refs = bosk.buildReferences(Refs.class);

		teb = new TestEntityBuilder(bosk);
	}

	@Test
	void root() {
		assertEquals(bosk.rootReference(), refs.root());
	}

	@Test
	void paths_areSharedAcrossCallsAndPrefixes() throws InvalidTypeException {
		Refs moreRefs = bosk.buildReferences(Refs.class);
		assertSame(refs.anyEntity().path(), moreRefs.anyEntity().path());
		assertSame(refs.anyEntity().path().truncatedTo(1), refs.children(parentID).path().truncatedTo(1));
		assertSame(refs.anyEntity().path().truncatedTo(1), refs.entity(parentID).path().truncatedTo(1));
	}

	@Test
	void parameterized() {
		assertEquals(teb.anyEntity(), refs.anyEntity());
	}

	@Test
	void varargs() {
		assertEquals(teb.entityRef(parentID), refs.entity(parentID));
	}

	@Test
	void twoArgs() {
		assertEquals(teb.childrenRef(parentID).then(childID), refs.child(parentID, childID));
	}

	@Test
	void bindingEnvironment() {
		var env = BindingEnvironment.Builder.empty()
			.bind("entity", parentID)
			.bind("child", childID)
			.build();
		assertEquals(teb.childrenRef(parentID).then(childID), refs.child(env));
	}

	@Test
	void mixIdAndBindingEnvironment() {
		var env = BindingEnvironment.Builder.empty()
			.bind("entity", Identifier.from("INVALID"))
			.bind("child", childID)
			.build();
		assertEquals(teb.childrenRef(parentID).then(childID), refs.child(parentID, env));
	}

	@Test
	void mixIdAndIdentifierArray() {
		assertEquals(teb.childrenRef(parentID).then(childID), refs.child(parentID, new Identifier[]{childID}));
	}

	@Test
	void mixBindingEnvironmentAndId() {
		var env = BindingEnvironment.Builder.empty()
			.bind("entity", parentID)
			.build();
		assertEquals(teb.childrenRef(parentID).then(childID), refs.child(env, childID));
	}

	@Test
	void catalogReference() {
		assertEquals(teb.childrenRef(parentID), refs.children(parentID));
	}

	@Test
	void listingReference() throws InvalidTypeException {
		assertEquals(teb.entityRef(parentID).thenListing(TestChild.class, "oddChildren"), refs.oddChildren(parentID));
	}

	@Test
	void sideTableReference() throws InvalidTypeException {
		assertEquals(teb.entityRef(parentID).thenSideTable(TestChild.class, String.class, "stringSideTable"), refs.stringSideTable(parentID));
	}

	public interface Refs {
		@ReferencePath("/")
		Reference<TestRoot> root();

		@ReferencePath("/entities/-entity-")
		Reference<TestEntity> anyEntity();

		@ReferencePath("/entities/-entity-")
		Reference<TestEntity> entity(Identifier... ids);

		@ReferencePath("/entities/-entity-/children/-child-")
		Reference<TestChild> child(Identifier entity, Identifier child);

		@ReferencePath("/entities/-entity-/children/-child-")
		Reference<TestChild> child(BindingEnvironment env);

		@ReferencePath("/entities/-entity-/children/-child-")
		Reference<TestChild> child(Identifier entity, BindingEnvironment env);

		@ReferencePath("/entities/-entity-/children/-child-")
		Reference<TestChild> child(Identifier entity, Identifier[] childIds);

		@ReferencePath("/entities/-entity-/children/-child-")
		Reference<TestChild> child(BindingEnvironment env, Identifier child);

		@ReferencePath("/entities/-entity-/children")
		CatalogReference<TestChild> children(Identifier entity);

		@ReferencePath("/entities/-entity-/oddChildren")
		ListingReference<TestChild> oddChildren(Identifier entity);

		@ReferencePath("/entities/-entity-/stringSideTable")
		SideTableReference<TestChild,String> stringSideTable(Identifier parentID);
	}

}
