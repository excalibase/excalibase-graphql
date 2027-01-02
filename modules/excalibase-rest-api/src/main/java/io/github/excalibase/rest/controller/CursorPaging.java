package io.github.excalibase.rest.controller;

import io.github.excalibase.rest.compiler.RestCursor;
import io.github.excalibase.rest.compiler.RestQueryCompiler.OrderBySpec;
import io.github.excalibase.rest.compiler.RestQueryCompiler.Paging;
import io.github.excalibase.schema.SchemaInfo;

import java.util.List;

/**
 * How a {@code first}/{@code after} page reads on. The primary key ends its order when the caller can read all of it,
 * and the answer's {@code pageInfo.endCursor} then names the last row. An {@code after} that is not such a cursor is a
 * plain value of the first order column, as every {@code after} was before.
 */
final class CursorPaging {

    private CursorPaging() {
    }

    /** The table's primary key when the caller may read every column of it; empty otherwise, or with no key. */
    static List<String> readableKey(SchemaInfo schemaInfo, String table) {
        if (!schemaInfo.hasPrimaryKey(table)) return List.of();
        List<String> key = schemaInfo.getPrimaryKeys(table);
        return !key.isEmpty() && schemaInfo.getColumns(table).containsAll(key) ? List.copyOf(key) : List.of();
    }

    /** Where the page starts. A cursor is read only for the order it was made for; it is refused otherwise. */
    static Paging paging(List<OrderBySpec> order, String orderText, List<String> key, String after) {
        if (after == null) return Paging.fromStart(key);
        if (RestCursor.isCursor(after)) {
            RestCursor cursor = RestCursor.decode(after)
                    .filter(made -> made.order().equals(orderText))
                    .orElseThrow(() -> new IllegalArgumentException(RestCursor.OTHER_ORDER));
            return new Paging(key, cursor.values(), null, null);
        }
        String column = order.isEmpty() ? null : order.getFirst().column();
        return new Paging(key, null, column, after);
    }
}
