package dev.simi.waybill.tracking;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;

import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.impl.DSL;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.list;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.val;

/**
 * A batch of rows bound as one array per column and unnested in SQL:
 * {@code unnest(?, ?, ...)}. The statement is the same whatever the batch size, so
 * Postgres plans it once, and a thousand rows are a dozen binds rather than ten thousand.
 * Each column takes its type from the table column it feeds, so a mismatch is a compile
 * error like anywhere else in jOOQ.
 */
final class Unnest {

	private final String alias;

	private final List<Field<?>> arrays = new ArrayList<>();

	private final List<String> names = new ArrayList<>();

	Unnest(String alias) {
		this.alias = alias;
	}

	/** Adds a column typed like {@code like}, named after it. */
	<T> Field<T> column(Field<T> like, List<? extends T> values) {
		return column(like.getName(), like, values);
	}

	/** Adds a column typed like {@code like}, for when two columns share a name. */
	<T> Field<T> column(String columnName, Field<T> like, List<? extends T> values) {
		if (names.contains(columnName)) {
			throw new IllegalArgumentException("column " + columnName + " added twice");
		}
		@SuppressWarnings("unchecked")
		T[] array = (T[]) Array.newInstance(like.getType(), values.size());
		arrays.add(val(values.toArray(array), like.getDataType().array()));
		names.add(columnName);
		return field(name(alias, columnName), like.getDataType());
	}

	// Postgres's multi-array unnest, a template because jOOQ's unnest takes one array
	// and its rowsFrom aliases each one, which Postgres rejects inside ROWS FROM.
	Table<Record> table() {
		return DSL.table("unnest({0})", list(arrays)).as(alias, names.toArray(String[]::new));
	}

}
