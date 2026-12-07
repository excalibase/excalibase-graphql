package io.github.excalibase.cdc;

/**
 * A table or collection named by its (schema, table) pair. Postgres lets an owner quote a dot into either name, so
 * the pair (schema "a.b", table "c") and the pair (schema "a", table "b.c") must never share a key: a joined
 * {@code schema.table} string cannot tell them apart, this record can.
 *
 * @param schema the schema or document database; {@code null} when a change carries none
 * @param table  the table or collection
 */
public record TableRef(String schema, String table) {

    /** Reads a legacy {@code schema.table} key: its first dot splits the two, a key without a dot has no schema. */
    public static TableRef parse(String key) {
        int dot = key.indexOf('.');
        return dot < 0 ? new TableRef(null, key) : new TableRef(key.substring(0, dot), key.substring(dot + 1));
    }

    /** The pair a change names. */
    public static TableRef of(CDCEvent event) {
        return new TableRef(event.schema(), event.table());
    }

    /** A key in which no two distinct pairs coincide: the schema's length leads, so no name can run into the other. */
    String key() {
        return schema == null ? "-|" + table : schema.length() + "|" + schema + "|" + table;
    }
}
