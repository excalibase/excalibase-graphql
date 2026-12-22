package io.github.excalibase.spi;

/**
 * The comment the engine puts on every fixed statement it runs for itself on a customer database (catalog reads,
 * the schema fingerprint, the metadata document reads and writes). The platform's Slow queries and Running
 * queries views leave out statements that carry it (EXC-1082); the statements built from a customer's request
 * never carry it and stay listed.
 *
 * <p>The text must equal the platform's {@code platformsql.Marker}. It sits right after the first keyword and
 * within the first 64 bytes: Postgres 18 cuts a comment in front of a statement from {@code pg_stat_statements},
 * and {@code pg_stat_activity.query} is cut at 1024 bytes.
 */
public final class PlatformSql {

    /** Same text as the platform's {@code platformsql.Marker}. */
    public static final String MARKER = "/* excalibase:platform */";

    /** Start of a marked {@code SELECT}; the statement text continues right after it. */
    public static final String SELECT = "SELECT " + MARKER + " ";

    /** Start of a marked {@code WITH} (a statement that opens with a CTE). */
    public static final String WITH = "WITH " + MARKER + " ";

    /** Start of a marked {@code INSERT}; the table name follows. */
    public static final String INSERT_INTO = "INSERT " + MARKER + " INTO ";

    private PlatformSql() {
    }
}
