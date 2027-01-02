package io.github.excalibase;

import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrors;
import io.github.excalibase.permissions.compile.PermissionDialect;
import io.github.excalibase.schema.SchemaInfo;

import org.springframework.jdbc.core.JdbcOperations;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Abstraction for database-specific SQL syntax.
 * Implementations: PostgresDialect, MysqlDialect.
 *
 * <h2>Declaring what a database can do</h2>
 * A plugin states its abilities; the engine builds the schema from them and refuses everything else, so a
 * request is never answered with part of it silently left out.
 * <ul>
 *   <li><b>Filter operators</b>: override {@link #filterCapabilities()} with
 *       {@code FilterCapabilities.of(operatorsByColumnKind, restOperators)}. Start from
 *       {@link FilterCapabilities#PORTABLE} (comparisons, lists, LIKE, null checks) and add what the database
 *       runs, e.g. regex. For each operator added, implement its SQL here ({@link #regexSql},
 *       {@link #fullTextSearchSql}, {@link #jsonPredicateSql}); a method left at its default returns empty and
 *       the compiler refuses the operator. The where-input types list exactly the declared operators.</li>
 *   <li><b>Features</b>: override {@link #features()} with the {@link DialectFeature}s the database runs
 *       (aggregates, upsert, distinct-on, subscriptions). The default is none.</li>
 *   <li><b>Mutations</b>: {@code MutationCompiler#arguments} names the arguments a create/update/delete
 *       takes, and {@code MutationCompiler#supportsNestedInserts} the relationship inserts.</li>
 *   <li><b>Other switches</b>: {@link #supportsFunctions()}, {@link #supportsReturning()},
 *       {@link #supportsRowToJson()}.</li>
 * </ul>
 */
public interface SqlDialect {
    /** Build a JSON object from key-value pairs. PG: jsonb_build_object(k1, v1, ...) */
    String buildObject(List<String> keyValuePairs);

    /** Aggregate rows into a JSON array. PG: jsonb_agg(expr) */
    String aggregateArray(String expr);

    /** Coalesce null aggregate to empty array. PG: coalesce(expr, '[]'::jsonb) */
    String coalesceArray(String expr);

    default String rowToJson(String alias) {
        return "row_to_json(" + alias + ")";
    }

    /** A SQL string literal for {@code value}; the default doubles quotes. */
    default String stringLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /** Whether {@link #rowToJson} exists; without it a row's JSON names every column. MySQL: false */
    default boolean supportsRowToJson() {
        return true;
    }

    /** Whether a request on this database is held to a number of bound values, and may bind a long list as one. */
    default boolean countsBoundValues() {
        return false;
    }

    /**
     * How many list items one statement may be asked to compare with, an item counted once for every
     * use of its list.
     */
    default long maxListItems() {
        return Long.MAX_VALUE;
    }

    /**
     * A whole list as one bound value: {@code value} is bound, {@code form} is how this dialect reads it back into
     * items, {@code length} the text it takes.
     */
    record SharedList(String form, Object value, int length) {}

    /** What the list is compared with. {@code itemCast} is the cast each item takes, or empty. */
    record ListColumn(String type, String itemCast) {}

    /** {@code items}, as each would be bound by itself, as one value; null: they have to go item by item. */
    default SharedList sharedList(ListColumn column, List<Object> items) { return null; }

    /** {@code column IN list}, the list bound as {@code param}. */
    default String inSharedList(String colRef, String param, SharedList list, boolean negate) {
        throw new UnsupportedOperationException("This dialect has no form for a shared list");
    }

    /** As {@link #jsonKeysPredicateSql} with all keys in one value; empty: key by key. */
    default Optional<String> jsonKeysShared(JsonPredicate variant, String colRef, String param) { return Optional.empty(); }

    /** The one value {@link #jsonKeysShared} reads. */
    default SharedList sharedKeys(List<Object> keys) { return null; }

    /** The database's name as a client reads it in a refusal. */
    default String databaseName() {
        return "Postgres";
    }

    /** {@code colRef} differs from {@code paramRef}, NULL being a value. MySQL: {@code NOT (col <=> :param)} */
    default String isDistinctFrom(String colRef, String paramRef) {
        return colRef + " IS DISTINCT FROM " + paramRef;
    }

    /** Whether a value bound untyped is parsed by the server as its column's type. MySQL: false, it is text */
    default boolean parsesUntypedParameters() {
        return true;
    }

    /** The document a full-text search of a text column matches. MySQL: the column, under its FULLTEXT index */
    default String fullTextDocument(String colRef) {
        return "to_tsvector(" + colRef + ")";
    }

    /** Whether tracked database functions can be called. MySQL: false (its routines are not reflected) */
    default boolean supportsFunctions() {
        return true;
    }

    /** Quote an identifier. PG: "id", MySQL: `id` */
    String quoteIdentifier(String id);

    /** Qualify a table with schema. PG: schema."table" */
    String qualifiedTable(String schema, String table);

    /** Encode a value as a cursor. PG: encode(convert_to(expr::text, 'utf-8'), 'base64') */
    String encodeCursor(String expr);

    /** The bytes a cursor {@link #encodeCursor} wrote stand for; IllegalArgumentException when it is no cursor. */
    default byte[] decodeCursor(String cursor) {
        return java.util.Base64.getDecoder().decode(cursor);
    }

    /** A JSON array of the given SQL expressions. */
    default String jsonArray(List<String> exprs) {
        return "JSON_ARRAY(" + String.join(", ", exprs) + ")";
    }

    /** Case-insensitive LIKE. PG: col ILIKE :param, MySQL: LOWER(col) LIKE LOWER(:param) */
    String ilike(String colRef, String paramRef);

    /** ORDER BY with nulls positioning. PG: ASC NULLS FIRST, MySQL: needs CASE workaround */
    String orderByNulls(String colRef, String direction, String nullsPosition);

    /**
     * Where this database sorts NULLs when an ORDER BY does not say: true when after every value in that direction.
     * Postgres puts NULLs above every value (last ascending, first descending).
     */
    default boolean nullsLastByDefault(boolean descending) {
        return !descending;
    }

    /**
     * How a page cursor carries a column's value exactly: the database's own text of it, read back inside the
     * database as the column's declared type and compared by the expression ORDER BY sorts by. Empty when this
     * database has no such form for the declaration, and then no cursor is made for an order by that column.
     */
    default Optional<CursorColumn> cursorColumn(String colRef, SchemaInfo.ColumnDeclaration declaration) {
        return Optional.empty();
    }

    /**
     * A statement to run first, in the same transaction, so that {@link CursorColumn#write()} writes each value
     * whole whatever the server's settings are; empty where no setting shortens it.
     */
    default Optional<String> exactTextStatement() {
        return Optional.empty();
    }

    /**
     * @param write   the SQL that writes the column's value into a cursor, as text
     * @param compare the SQL that stands for the column in a comparison
     * @param read    from a parameter holding a cursor's text, the SQL that stands for its value
     * @param shape   whether a text is one {@code write} produces and {@code read} reads back as the same value
     * @param sortsByCompare whether a page with a position must be ordered by {@code compare}, because the database
     *                       does not sort the column itself the same way under every query plan
     */
    record CursorColumn(String write, String compare, UnaryOperator<String> read, Predicate<String> shape,
                        boolean sortsByCompare) {
        public CursorColumn(String write, String compare, UnaryOperator<String> read, Predicate<String> shape) {
            this(write, compare, read, shape, false);
        }
    }

    /** Suffix cast for type compatibility. PG: bigint->::text, json->#>>'{}'  */
    String suffixCast(String dataType);

    /** A column as the response renders it; {@code dataType} is the reflected type, or null when unknown. */
    default String selectColumn(String colRef, String dataType) {
        return dataType == null ? colRef : colRef + suffixCast(dataType);
    }

    /**
     * A value of {@code dataType} where the database's own JSON rendering differs from the API's: REST's
     * columns and GraphQL's MIN/MAX aggregates. Postgres renders booleans and timestamps as the API does.
     */
    default String jsonValue(String expr, String dataType) {
        return expr;
    }

    /** A request value bound to a column of {@code columnType}, in the form the database accepts. */
    default Object bindValue(String columnType, Object value) {
        return value;
    }

    /** ON CONFLICT clause for upsert. PG: ON CONFLICT (cols) DO UPDATE SET ... */
    String onConflict(List<String> conflictCols, List<String> updateSetClauses);

    /** Whether this dialect supports RETURNING * */
    boolean supportsReturning();

    /** CTE name from block alias + suffix. Must handle quoting. */
    String cteName(String blockAlias, String suffix);

    /** Generate a random quoted alias. PG: "abc12345" */
    String randAlias();

    /** DISTINCT ON clause for deduplication. PG: DISTINCT ON ("col1", "col2") */
    String distinctOn(List<String> columns, String alias);

    /**
     * The client error behind a database failure, or empty when it is a server fault. Overridden by
     * dialects whose driver reports the constraint, column or raised message; the default reads only
     * the SQLSTATE.
     */
    default Optional<DataError> describeError(SQLException failure) {
        return DataErrors.fromSqlState(failure);
    }

    /**
     * The filter operators this database runs, per column kind and for REST. The schema offers only these and the
     * compilers refuse anything else, so a filter is never silently left out.
     */
    default FilterCapabilities filterCapabilities() {
        return FilterCapabilities.PORTABLE;
    }

    /** The optional features this database runs; the schema offers only these. A new database declares its own. */
    default Set<DialectFeature> features() {
        return Set.of();
    }

    /** Asked for a table the catalog read as not sending changes: whether that is still so. */
    default boolean sendsChanges(String schema, String table, ProbeRunner probes) {
        return true;
    }

    /**
     * What keeps this database's change stream from carrying every change, asked of the database itself, one
     * message per problem; empty when the stream is sound or the database needs no setting. A database that
     * declares {@link DialectFeature#SUBSCRIPTIONS} overrides this, so a misconfigured server is refused with
     * its reasons instead of subscribing quietly to nothing.
     */
    default List<String> changeStreamProblems(ProbeRunner probes) {
        return List.of();
    }

    /** Whether this database runs {@code feature}. */
    default boolean supports(DialectFeature feature) {
        return features().contains(feature);
    }

    /**
     * The fetch size that makes the driver hand rows over one at a time, so the rows a write reads back can be
     * counted and refused before they are all in memory; 0 where the driver bounds a whole result itself.
     */
    default int readBackFetchSize() {
        return 0;
    }

    /** Appended to a SELECT whose rows a write then changes, so no other writer slips between them. */
    default String lockRows() {
        return " FOR UPDATE";
    }

    /**
     * What follows the user's own {@code LIKE} pattern: Postgres and MySQL read a backslash there as the escape, a
     * database with no default escape names it. A pattern the engine builds escapes with its own character instead.
     */
    default String userLikeEscape() {
        return "";
    }

    /**
     * A column as a filter compares it. A database that stores one type in more than one text form normalises the
     * column here, so a bound value compares the same as a row the database wrote itself; the default is the column.
     */
    default String comparableColumn(String colRef, String dataType) {
        return colRef;
    }

    /**
     * Runs first in every keyed write, inside its transaction, before any statement reads {@code quotedTable}. A
     * database whose writers must queue for one lock takes it here, so no write starts as a read it cannot upgrade.
     */
    default void beforeWrite(JdbcOperations jdbc, String quotedTable) {
        // a server database locks the rows a write touches, as it reads them
    }

    /** A written table: its schema (null for the connection's own) and its bare name. */
    record Place(String schema, String table) {}

    /**
     * The first of {@code tables} whose changes a rollback would not take back (a MySQL table of an engine without
     * transactions), asked inside the write's transaction before anything is written; empty when every one can.
     */
    default Optional<String> cannotUndo(JdbcOperations jdbc, Collection<Place> tables) {
        return Optional.empty();
    }

    /**
     * Whether a keyed upsert tries its INSERT before looking for the existing row, updating only after a duplicate
     * key. A database whose lookup of a missing key locks a gap (MySQL under REPEATABLE READ) says true.
     */
    default boolean insertsBeforeLookup() {
        return false;
    }

    /** Whether {@code failure}, or a cause of it, is this database's duplicate-key error. */
    default boolean isDuplicateKey(Throwable failure) {
        return false;
    }

    /** The row values {@code (a, b) IN <list>} compares against, one parenthesised tuple per entry. */
    default String rowValueList(List<String> tuples) {
        return "(" + String.join(", ", tuples) + ")";
    }

    /** What stands between a table and its alias in an UPDATE target. */
    default String updateAliasKeyword() {
        return " ";
    }

    /** Parameter cast suffix for non-standard types. PG: ::uuid, ::jsonb, etc. Empty string if no cast needed. */
    default String paramCast(String columnType) { return ""; }

    /**
     * FTS variants supported by {@link #fullTextSearchSql(String, String, FtsVariant)}.
     * <ul>
     *   <li>{@link #PLAIN} — {@code plainto_tsquery}: raw user text, stems
     *       and drops stop words, always safe.</li>
     *   <li>{@link #WEB_SEARCH} — {@code websearch_to_tsquery}: Google-style
     *       syntax with {@code "phrase"}, {@code OR}, {@code -exclude}.
     *       Always safe against bad input.</li>
     *   <li>{@link #PHRASE} — {@code phraseto_tsquery}: words must be
     *       adjacent in the document in the order given. Safe input.</li>
     *   <li>{@link #RAW} — {@code to_tsquery}: raw tsquery syntax
     *       ({@code foo & bar | baz}). Throws on malformed input — only
     *       use when the caller knows the input is well-formed.</li>
     * </ul>
     */
    enum FtsVariant { PLAIN, WEB_SEARCH, PHRASE, RAW }

    /**
     * Build the SQL fragment for a full-text search predicate against a
     * tsvector column. {@code colRef} is the qualified column reference
     * (e.g. {@code "t.search_vec"}), {@code paramRef} is the bind parameter
     * (e.g. {@code ":p_body_search_0"}), and {@code variant} selects the
     * tsquery function to wrap the bind with.
     *
     * <p>Returns {@link Optional#empty()} when the dialect does not implement
     * this variant; the compiler then refuses the operator.
     */
    default Optional<String> fullTextSearchSql(String colRef, String paramRef, FtsVariant variant) {
        return Optional.empty();
    }

    /** The value bound for a full-text search of {@code text}; a dialect may rewrite it into its own query syntax. */
    default String fullTextSearchValue(FtsVariant variant, String text) {
        return text;
    }

    /**
     * Build the SQL fragment for a POSIX regex predicate on a text column.
     * Postgres uses {@code col ~ :param} (case-sensitive) and
     * {@code col ~* :param} (case-insensitive). MySQL uses
     * {@code col REGEXP :param} and {@code col REGEXP BINARY :param}.
     * Returns {@link Optional#empty()} when the dialect doesn't support
     * regex predicates; the compiler then refuses the operator.
     *
     * @param caseInsensitive {@code true} for the {@code iregex}/{@code imatch}
     *        variant, {@code false} for the case-sensitive {@code regex}/{@code match} variant
     */
    default Optional<String> regexSql(String colRef, String paramRef, boolean caseInsensitive) {
        return Optional.empty();
    }

    /**
     * JSON predicate variants supported by {@link #jsonPredicateSql(JsonPredicate, String, String)}.
     * Each maps to a Postgres jsonb operator or function:
     * <ul>
     *   <li>{@link #EQ} / {@link #NEQ} — direct equality on jsonb with {@code ::jsonb} cast</li>
     *   <li>{@link #CONTAINS} → {@code @>}</li>
     *   <li>{@link #CONTAINED_BY} → {@code <@}</li>
     *   <li>{@link #HAS_KEY} → {@code jsonb_exists(col, :param)} — function form
     *       avoids the {@code ?} character clash with JDBC placeholder parsing</li>
     *   <li>{@link #HAS_ALL_KEYS} → {@code jsonb_exists_all(col, :param)} — all
     *       requested keys must be present</li>
     *   <li>{@link #HAS_ANY_KEYS} → {@code jsonb_exists_any(col, :param)} — at
     *       least one requested key must be present</li>
     * </ul>
     */
    enum JsonPredicate { EQ, NEQ, CONTAINS, CONTAINED_BY, HAS_KEY, HAS_ALL_KEYS, HAS_ANY_KEYS }

    /**
     * Build the SQL fragment for a JSONB predicate. {@code colRef} is the
     * qualified column reference, {@code paramRef} is the bind parameter
     * (e.g. {@code ":p_metadata_contains_0"}), and {@code variant} selects
     * the Postgres operator / function to wrap the bind with.
     *
     * <p>Returns {@link Optional#empty()} when the dialect doesn't support
     * the predicate; the compiler then refuses the operator.
     */
    default Optional<String> jsonPredicateSql(JsonPredicate variant, String colRef, String paramRef) {
        return Optional.empty();
    }

    /**
     * {@link JsonPredicate#HAS_ALL_KEYS} or {@link JsonPredicate#HAS_ANY_KEYS} over keys bound one parameter each.
     * Postgres passes them as one {@code ARRAY[...]} to {@link #jsonPredicateSql}.
     */
    default Optional<String> jsonKeysPredicateSql(JsonPredicate variant, String colRef, List<String> keyParamRefs) {
        return jsonPredicateSql(variant, colRef, "ARRAY[" + String.join(", ", keyParamRefs) + "]");
    }

    /**
     * Maps a vector distance operator name to the dialect-specific SQL
     * operator used by {@code ORDER BY col &lt;OP&gt; :embedding}. Postgres
     * with pgvector exposes:
     * <ul>
     *   <li>{@code "L2"}     → {@code <->} (Euclidean / L2 distance)</li>
     *   <li>{@code "COSINE"} → {@code <=>} (cosine distance)</li>
     *   <li>{@code "IP"}     → {@code <#>} (negative inner product)</li>
     * </ul>
     * Returns {@link Optional#empty()} when the dialect doesn't ship a vector
     * type, allowing callers to silently skip the {@code vector} operator on
     * unsupported backends. Unknown distance names also return empty.
     */
    default Optional<String> vectorDistanceOperator(String distance) {
        return Optional.empty();
    }

    /** Wrap a boolean expression for use inside JSON object builders.
     *  PG returns native boolean. MySQL needs CAST(IF(expr, 'true', 'false') AS JSON). */
    default String jsonBool(String boolExpr) {
        return boolExpr;
    }

    /** A literal boolean value for JSON context. PG: true/false. MySQL: CAST('true' AS JSON). */
    default String jsonBoolLiteral(boolean value) {
        return value ? "true" : "false";
    }

    /** Convert enum column to uppercase text for GraphQL convention.
     *  PG: upper(col::text), MySQL: upper(col) */
    default String enumToText(String colRef) {
        return "upper(" + colRef + "::text)";
    }

    /** Cast a parameter to an enum type. PG: ::schema."type", MySQL: "" (implicit) */
    default String enumCast(String schema, String enumType) {
        return "::" + schema + "." + quoteIdentifier(enumType);
    }

    // === CTE builder methods — dialect-specific SQL statement templates ===

    /** CTE INSERT returning single row: WITH alias AS (INSERT ... RETURNING *) SELECT obj FROM alias */
    default String cteInsert(String alias, String table, String colsSql, String valsSql,
                     String onConflictSql, String objectSql) {
        throw new UnsupportedOperationException("cteInsert not implemented for this dialect");
    }

    /** CTE bulk INSERT returning array: WITH alias AS (INSERT ... RETURNING *) SELECT agg(obj) FROM alias */
    default String cteBulkInsert(String alias, String table, String colsSql, String valueRowsSql, String objectSql) {
        throw new UnsupportedOperationException("cteBulkInsert not implemented for this dialect");
    }

    /** CTE UPDATE returning array: WITH alias AS (UPDATE ... RETURNING *) SELECT agg(obj) FROM alias */
    default String cteUpdate(String alias, String table, String setClauses, String whereSql, String objectSql) {
        throw new UnsupportedOperationException("cteUpdate not implemented for this dialect");
    }

    /** CTE DELETE returning array: WITH alias AS (DELETE ... RETURNING *) SELECT agg(obj) FROM alias */
    default String cteDelete(String alias, String table, String whereSql, String objectSql) {
        throw new UnsupportedOperationException("cteDelete not implemented for this dialect");
    }

    /**
     * The SQL permissions compile to on this database. A dialect without one serves no permission:
     * the engine refuses to build a role's plan rather than compile it for another database.
     */
    default PermissionDialect permissionDialect() {
        throw new UnsupportedOperationException("Permissions are not supported on this database");
    }

    /** Wrap final mutation SQL with field name: SELECT jsonb_build_object('fieldName', (innerSql)) */
    default String wrapMutationResult(String mutationSql, String fieldName) {
        return mutationSql;
    }
}
