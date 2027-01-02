package io.github.excalibase.schema;

import io.github.excalibase.schema.SchemaInfo.ColumnDeclaration;

/**
 * Merges a per-schema {@link SchemaInfo} (source) into a combined target.
 * Each responsibility lives in its own small method so the outer
 * {@link #merge} stays a readable orchestrator.
 * <p>
 * Package-private — used only by {@link GraphqlSchemaManager} to assemble
 * a multi-schema {@code SchemaInfo}.
 */
final class SchemaMerger {

    void merge(SchemaInfo target, String schema, SchemaInfo source) {
        for (String table : source.getTableNames()) {
            String key = schema + "." + table;
            requireFree(target, schema, key);
            mergeColumns(target, source, schema, table, key);
            target.setTableSchema(key, schema);
            mergePrimaryKeys(target, source, table, key);
            source.getUniqueKeys(table).forEach((name, columns) -> target.addUniqueKey(key, name, columns));
            mergeViews(target, source, table, key);
            mergeComputedFields(target, source, table, key);
        }
    }

    /**
     * A table is known by {@code schema.table}, so two (schema, table) pairs that join alike would share one view
     * entry and one permission rule; reflection is refused rather than let a rule reach the wrong table.
     */
    private static void requireFree(SchemaInfo target, String schema, String key) {
        String holder = target.getTableSchema(key);
        if (holder != null && !holder.equals(schema)) {
            throw new IllegalStateException("Schemas \"" + holder + "\" and \"" + schema + "\" both reach the table key \""
                    + key + "\": a dotted schema or table name makes it ambiguous, rename one");
        }
    }

    private void mergeColumns(SchemaInfo target, SchemaInfo source, String schema, String table, String key) {
        for (String col : source.getColumns(table)) {
            target.addColumn(key, col, source.getColumnType(table, col));
            ColumnDeclaration declaration = source.getColumnDeclaration(table, col);
            if (declaration != null) {
                target.addColumnDeclaration(key, col, declaration);
            }
            mergeEnumColumns(target, source, schema, table, col, key);
            if (source.isAutoIncrementColumn(table, col)) {
                target.addAutoIncrementColumn(key, col);
            }
            if (source.isFullTextColumn(table, col)) {
                target.addFullTextColumn(key, col);
            }
        }
    }

    private void mergeEnumColumns(SchemaInfo target, SchemaInfo source, String schema,
                                  String table, String col, String key) {
        String enumType = source.getEnumType(table, col);
        if (enumType != null) {
            target.addColumnEnumType(key, col, schema + "." + enumType);
        }
    }

    private void mergePrimaryKeys(SchemaInfo target, SchemaInfo source, String table, String key) {
        if (!source.hasPrimaryKey(table)) return;
        for (String pk : source.getPrimaryKeys(table)) {
            target.addPrimaryKey(key, pk);
        }
    }

    private void mergeViews(SchemaInfo target, SchemaInfo source, String table, String key) {
        if (source.isView(table)) {
            target.addView(key);
        }
        if (!source.locksBeforeDelete(table)) {
            target.deleteWithoutLock(key);
        }
        if (source.isLiveOff(table)) {
            target.addLiveOffTable(key);
        }
        if (source.reachesForeign(table)) {
            target.addReachesForeign(key);
        }
        if (source.isForeignTable(table)) {
            target.addForeignTable(key);
        }
    }

    private void mergeComputedFields(SchemaInfo target, SchemaInfo source, String table, String key) {
        var computed = source.getComputedFields(table);
        if (computed == null) return;
        for (var cf : computed) {
            target.addComputedField(key, cf.functionName(), cf.returnType());
        }
    }
}
