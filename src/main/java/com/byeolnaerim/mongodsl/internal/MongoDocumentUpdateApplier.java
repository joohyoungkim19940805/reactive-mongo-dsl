package com.byeolnaerim.mongodsl.internal;


import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.BsonValue;
import org.bson.Document;
import com.mongodb.client.model.changestream.TruncatedArray;
import com.mongodb.client.model.changestream.UpdateDescription;


/** Applies ordinary change-stream updateDescription deltas to an already materialized Document. */
public final class MongoDocumentUpdateApplier {

	public record ApplyResult(boolean applied, Document document, Set<String> changedFields) {}

	private MongoDocumentUpdateApplier() {}

	public static Set<String> changedFields(
		UpdateDescription description
	) {
		Set<String> fields = new LinkedHashSet<>();
		if (description == null)
			return fields;
		if (description.getUpdatedFields() != null)
			fields.addAll( description.getUpdatedFields().keySet() );
		if (description.getRemovedFields() != null)
			fields.addAll( description.getRemovedFields() );
		if (description.getTruncatedArrays() != null)
			description.getTruncatedArrays().stream().map( TruncatedArray::getField ).forEach( fields::add );
		return Set.copyOf( fields );
	}

	public static ApplyResult apply(
		Document source, UpdateDescription description
	) {
		if (source == null || description == null)
			return new ApplyResult( false, source, changedFields( description ) );
		// Without path metadata, interpret bid.price as a nested field. A literal key named
		// "bid.price" is ambiguous here; looking it up would require a read for every dotted update.
		// For items.0.price, use "0" as a key in a document and as an index in an array.
		Document copy = MongoDocumentSupport.copy( source );
		try {
			var paths = description.getDisambiguatedPaths();
			if (paths != null) {
				for (var path : paths.entrySet())
					if (! matchesSnapshotPath( copy, path.getKey(), path.getValue() ))
						return new ApplyResult( false, source, changedFields( description ) );
			}
			if (description.getUpdatedFields() != null) {
				Document updates = MongoBsonSupport.toDocument( description.getUpdatedFields() );
				for (Map.Entry<String, Object> entry : updates.entrySet())
					if (! setPath( copy, entry.getKey(), MongoDocumentSupport.copyValue( entry.getValue() ) ))
						return new ApplyResult( false, source, changedFields( description ) );
			}
			if (description.getRemovedFields() != null) {
				for (String field : description.getRemovedFields())
					if (! removePath( copy, field ))
						return new ApplyResult( false, source, changedFields( description ) );
			}
			if (description.getTruncatedArrays() != null) {
				for (TruncatedArray truncated : description.getTruncatedArrays())
					if (! truncateArray( copy, truncated.getField(), truncated.getNewSize() ))
						return new ApplyResult( false, source, changedFields( description ) );
			}
			return new ApplyResult( true, copy, changedFields( description ) );
		} catch (RuntimeException ignored) {
			return new ApplyResult( false, source, changedFields( description ) );
		}
	}

	private static boolean setPath(
		Document document, String path, Object value
	) {
		String[] segments = path.split( "\\." );
		Object current = document;
		for (int i = 0; i < segments.length - 1; i++) {
			String segment = segments[i];
			String next = segments[i + 1];
			if (current instanceof Document currentDocument) {
				Object nested = currentDocument.get( segment );
				if (nested == null) {
					if (isArrayIndex( next ))
						return false;
					Document created = new Document();
					currentDocument.put( segment, created );
					current = created;
				} else {
					current = nested;
				}
				continue;
			}
			if (current instanceof List<?> list && isArrayIndex( segment )) {
				int index = Integer.parseInt( segment );
				if (index < 0 || index >= list.size())
					return false;
				current = list.get( index );
				continue;
			}
			return false;
		}
		String terminal = segments[segments.length - 1];
		if (current instanceof Document currentDocument) {
			currentDocument.put( terminal, value );
			return true;
		}
		if (current instanceof List<?> list && isArrayIndex( terminal )) {
			int index = Integer.parseInt( terminal );
			if (index < 0 || index >= list.size())
				return false;
			@SuppressWarnings("unchecked")
			List<Object> mutable = (List<Object>) list;
			mutable.set( index, value );
			return true;
		}
		return false;
	}

	private static boolean removePath(
		Document document, String path
	) {
		String[] segments = path.split( "\\." );
		Object current = document;
		for (int i = 0; i < segments.length - 1; i++) {
			String segment = segments[i];
			if (current instanceof Document currentDocument) {
				if (! currentDocument.containsKey( segment ))
					return true;
				current = currentDocument.get( segment );
				continue;
			}
			if (current instanceof List<?> list && isArrayIndex( segment )) {
				int index = Integer.parseInt( segment );
				if (index < 0 || index >= list.size())
					return false;
				current = list.get( index );
				continue;
			}
			return false;
		}
		String terminal = segments[segments.length - 1];
		if (current instanceof Document currentDocument) {
			currentDocument.remove( terminal );
			return true;
		}
		// A removed field is not an instruction to shift array elements.
		return false;
	}

	private static boolean truncateArray(
		Document document, String path, int newSize
	) {
		Object current = readPath( document, path );
		if (! (current instanceof List<?> list) || newSize < 0 || newSize > list.size())
			return false;
		@SuppressWarnings("unchecked")
		List<Object> mutable = (List<Object>) list;
		while (mutable.size() > newSize)
			mutable.remove( mutable.size() - 1 );
		return true;
	}

	private static Object readPath(
		Document document, String path
	) {
		Object current = document;
		for (String segment : path.split( "\\." )) {
			if (current instanceof Document currentDocument) {
				if (! currentDocument.containsKey( segment ))
					return null;
				current = currentDocument.get( segment );
			} else if (current instanceof List<?> list && isArrayIndex( segment )) {
				int index = Integer.parseInt( segment );
				if (index < 0 || index >= list.size())
					return null;
				current = list.get( index );
			} else {
				return null;
			}
		}
		return current;
	}

	private static boolean matchesSnapshotPath(
		Document document, String path, BsonValue components
	) {
		String[] segments = path.split( "\\." );
		if (! components.isArray() || components.asArray().size() != segments.length)
			return false;
		Object current = document;
		for (int i = 0; i < segments.length; i++) {
			BsonValue component = components.asArray().get( i );
			if (current instanceof Document parent && component.isString() && component.asString().getValue().equals( segments[i] )) {
				current = parent.get( segments[i] );
			} else if (current instanceof List<?> parent && component.isInt32()) {
				int index = component.asInt32().getValue();
				if (index < 0 || index >= parent.size() || ! Integer.toString( index ).equals( segments[i] ))
					return false;
				current = parent.get( index );
			} else {
				return false;
			}
		}
		return true;
	}

	private static boolean isArrayIndex(
		String value
	) {
		if (value == null || value.isEmpty() || (value.length() > 1 && value.charAt( 0 ) == '0'))
			return false;
		for (int i = 0; i < value.length(); i++)
			if (value.charAt( i ) < '0' || value.charAt( i ) > '9')
				return false;
		return true;
	}

}
