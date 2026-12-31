package works.bosk.dereferencers;

import java.lang.reflect.Method;
import java.util.Optional;
import works.bosk.Catalog;
import works.bosk.Entity;
import works.bosk.Identifier;
import works.bosk.Listing;
import works.bosk.Reference;
import works.bosk.SideTable;
import works.bosk.TaggedUnion;
import works.bosk.TaggedUnionCase;

/**
 * Reflective lookups of the runtime helpers invoked by generated dereferencers.
 */
final class DereferencerMethods {
	private DereferencerMethods() {}

	static final Method CATALOG_GET, CATALOG_WITH, CATALOG_WITHOUT;
	static final Method REFERENCE_ID_AT;
	static final Method LISTING_GET, LISTING_WITH, LISTING_WITHOUT;
	static final Method SIDE_TABLE_GET, SIDE_TABLE_WITH, SIDE_TABLE_WITHOUT;
	static final Method OPTIONAL_OF, OPTIONAL_OR_THROW, OPTIONAL_EMPTY;
	static final Method TAGGED_UNION_VALUE, TAGGED_UNION_WITH, TAG_CHECK;
	static final Method THROW_NONEXISTENT_ENTRY, THROW_CANNOT_REPLACE_PHANTOM, THROW_CANNOT_DELETE_TAGGED_UNION_CASE;
	static final Method INVALID_WITHOUT;

	static {
		try {
			CATALOG_GET = DereferencerRuntime.class.getDeclaredMethod("catalogEntryOrThrow", Catalog.class, Identifier.class, Reference.class);
			REFERENCE_ID_AT = Reference.class.getDeclaredMethod("idAt", int.class);
			CATALOG_WITH = Catalog.class.getDeclaredMethod("with", Entity.class);
			CATALOG_WITHOUT = Catalog.class.getDeclaredMethod("without", Identifier.class);
			LISTING_GET = DereferencerRuntime.class.getDeclaredMethod("listingEntryOrThrow", Listing.class, Identifier.class, Reference.class);
			LISTING_WITH = DereferencerRuntime.class.getDeclaredMethod("listingWith", Listing.class, Identifier.class, Object.class);
			LISTING_WITHOUT = Listing.class.getDeclaredMethod("withoutID", Identifier.class);
			SIDE_TABLE_GET = DereferencerRuntime.class.getDeclaredMethod("sideTableEntryOrThrow", SideTable.class, Identifier.class, Reference.class);
			SIDE_TABLE_WITH = SideTable.class.getDeclaredMethod("with", Identifier.class, Object.class);
			SIDE_TABLE_WITHOUT = SideTable.class.getDeclaredMethod("without", Identifier.class);
			OPTIONAL_OF = Optional.class.getDeclaredMethod("ofNullable", Object.class);
			OPTIONAL_OR_THROW = DereferencerRuntime.class.getDeclaredMethod("optionalOrThrow", Optional.class, Reference.class);
			OPTIONAL_EMPTY = Optional.class.getDeclaredMethod("empty");
			TAGGED_UNION_VALUE = TaggedUnion.class.getDeclaredMethod("value");
			TAGGED_UNION_WITH = DereferencerRuntime.class.getDeclaredMethod("taggedUnionWith", Object.class, TaggedUnionCase.class, String.class, Reference.class);
			TAG_CHECK = DereferencerRuntime.class.getDeclaredMethod("tagCheck", TaggedUnionCase.class, String.class, Reference.class);
			THROW_NONEXISTENT_ENTRY = DereferencerRuntime.class.getDeclaredMethod("throwNonexistentEntry", Reference.class);
			THROW_CANNOT_REPLACE_PHANTOM = DereferencerRuntime.class.getDeclaredMethod("throwCannotReplacePhantom", Reference.class);
			THROW_CANNOT_DELETE_TAGGED_UNION_CASE = DereferencerRuntime.class.getDeclaredMethod("throwCannotDeleteTaggedUnionCase", Reference.class);
			INVALID_WITHOUT = DereferencerRuntime.class.getDeclaredMethod("invalidWithout", Object.class, Reference.class);
		} catch (NoSuchMethodException e) {
			throw new AssertionError(e);
		}
	}
}
