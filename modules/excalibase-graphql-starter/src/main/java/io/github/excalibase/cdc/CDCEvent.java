package io.github.excalibase.cdc;

/**
 * CDC event from excalibase-watcher (via NATS JetStream or injected directly in tests).
 * Simplified record for the lite SQL compiler — no Jackson annotations needed,
 * ObjectMapper handles records natively.
 *
 * <p>{@code kind} is {@link #DOCUMENT_KIND} for a change the document watcher published, where {@code schema} is the
 * database and {@code table} the collection; anything else is a row. Rows and documents of one project share the
 * project's subjects, so the kind alone keeps a table and a collection of the same name apart.
 */
public record CDCEvent(
        String type,       // INSERT, UPDATE, DELETE, DDL, HEARTBEAT
        String schema,
        String table,
        String data,       // JSON string of row data
        long timestamp,
        String kind
) {

    public static final String DOCUMENT_KIND = "document";

    /** A row change. */
    public CDCEvent(String type, String schema, String table, String data, long timestamp) {
        this(type, schema, table, data, timestamp, null);
    }

    public boolean document() {
        return DOCUMENT_KIND.equals(kind);
    }
}
