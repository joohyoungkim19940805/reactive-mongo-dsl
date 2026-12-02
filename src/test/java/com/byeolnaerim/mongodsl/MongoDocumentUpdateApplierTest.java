package com.byeolnaerim.mongodsl;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import com.byeolnaerim.mongodsl.internal.MongoDocumentUpdateApplier;
import com.mongodb.client.model.changestream.TruncatedArray;
import com.mongodb.client.model.changestream.UpdateDescription;


class MongoDocumentUpdateApplierTest {

	@Test
	void appliesUpdatedRemovedAndTruncatedFieldsToMaterializedDocument() {

		Document source = new Document( "_id", "1" )
			.append( "content", "before" )
			.append( "profile", new Document( "name", "A" ).append( "legacy", true ) )
			.append( "tags", new java.util.ArrayList<>( List.of( "a", "b", "c" ) ) );
		BsonDocument updated = BsonDocument.parse( "{content: 'after', 'profile.name': 'B'}" );
		UpdateDescription description = new UpdateDescription(
			List.of( "profile.legacy" ),
			updated,
			List.of( new TruncatedArray( "tags", 2 ) )
		);

		var result = MongoDocumentUpdateApplier.apply( source, description );
		assertTrue( result.applied() );
		assertEquals( "after", result.document().getString( "content" ) );
		assertEquals( "B", result.document().get( "profile", Document.class ).getString( "name" ) );
		assertFalse( result.document().get( "profile", Document.class ).containsKey( "legacy" ) );
		assertEquals( List.of( "a", "b" ), result.document().getList( "tags", String.class ) );
		assertEquals( "before", source.getString( "content" ), "source snapshot must not be mutated" );

	}

	@Test
	void appliesExplicitNumericObjectKeyWhenItMatchesTheSnapshot() {

		Document source = new Document( "_id", "1" )
			.append( "a", new Document( "0", "before" ) );
		BsonDocument disambiguatedPaths = BsonDocument.parse( "{'a.0': ['a', '0']}" );
		UpdateDescription description = new UpdateDescription(
			List.of(),
			BsonDocument.parse( "{'a.0': 'after'}" ),
			List.of(),
			disambiguatedPaths
		);

		var result = MongoDocumentUpdateApplier.apply( source, description );
		assertTrue( result.applied() );
		assertEquals( "after", result.document().get( "a", Document.class ).getString( "0" ) );
		assertEquals( "before", source.get( "a", Document.class ).getString( "0" ) );

	}

	@Test
	void appliesTheSameNumericPathToObjectsAndArrays() {
		Document item = new Document( "price", 100 ).append( "old", true );
		for (Document source : List.of(
			new Document( "items", new Document( "0", item ) ),
			new Document( "items", List.of( item ) )
		)) {
			var change = new UpdateDescription( List.of( "items.0.old" ), BsonDocument.parse( "{'items.0.price': 200}" ) );
			var result = MongoDocumentUpdateApplier.apply( source, change );
			assertTrue( result.applied() );
			var updated = new Document( "price", 200 );
			assertEquals( source.get( "items" ) instanceof List<?> ? List.of( updated ) : new Document( "0", updated ), result.document().get( "items" ) );
			assertEquals( 100, item.getInteger( "price" ) );
			assertTrue( item.containsKey( "old" ) );
		}
	}

	@Test
	void incompatibleNumericPathCannotOverwriteTheSnapshot() {
		var update = BsonDocument.parse( "{'items.0.price': 200}" );
		var change = new UpdateDescription( List.of(), update );
		assertFalse( MongoDocumentUpdateApplier.apply( new Document(), change ).applied() );
		assertFalse( MongoDocumentUpdateApplier.apply( new Document( "items", List.of() ), change ).applied() );
		var metadata = new UpdateDescription( List.of(), update, List.of(), BsonDocument.parse( "{'items.0.price':['items','0','price']}" ) );
		assertFalse( MongoDocumentUpdateApplier.apply( new Document( "items", List.of( new Document( "price", 100 ) ) ), metadata ).applied() );
	}

	@Test
	void nullUpdatePreservesArrayPositions() {
		var source = new Document( "items", List.of( "a", "b" ) );
		var change = new UpdateDescription( List.of(), BsonDocument.parse( "{'items.0': null}" ) );
		var result = MongoDocumentUpdateApplier.apply( source, change );
		assertTrue( result.applied() );
		assertEquals( java.util.Arrays.asList( null, "b" ), result.document().get( "items" ) );
	}

	@Test
	void removedArrayIndexRequiresLookupWithoutShiftingElements() {

		Document source = new Document( "_id", "1" )
			.append( "items", new java.util.ArrayList<>( List.of( "a", "b" ) ) );
		UpdateDescription description = new UpdateDescription(
			List.of( "items.0" ),
			new BsonDocument(),
			List.of()
		);

		var result = MongoDocumentUpdateApplier.apply( source, description );
		assertFalse( result.applied() );
		assertEquals( List.of( "a", "b" ), source.getList( "items", String.class ) );

	}

}
