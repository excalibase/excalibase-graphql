package io.github.excalibase.postgres;

import io.github.excalibase.ArrayColumns;
import io.github.excalibase.DialectFeature;
import io.github.excalibase.ExactNumbers;
import io.github.excalibase.FilterCapabilities;
import io.github.excalibase.SqlDialect;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.permissions.compile.PermissionDialect;
import io.github.excalibase.spi.PlatformSql;

import org.springframework.jdbc.core.SqlParameterValue;

import java.sql.SQLException;
import java.sql.Types;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.github.excalibase.compiler.SqlKeywords.*;

/**
 * PostgreSQL implementation of {@link SqlDialect}.
 * Extracts all Postgres-specific SQL fragments from SqlCompiler.
 */
public class PostgresDialect implements SqlDialect {

    private static final String TO_TEXT = "::text";

    /** The wire protocol counts a statement's parameters in two bytes. */
    @Override
    public boolean countsBoundValues() {
        return true;
    }

    /** As many items as a statement took when every item was a parameter. */
    @Override
    public long maxListItems() {
        return 65_535;
    }

    private static final String JSONB_CAST = "::jsonb";
    /** jsonb_build_object takes at most 100 arguments, so 50 key/value pairs. */
    private static final int MAX_PAIRS_PER_OBJECT = 50;

    @Override
    public PermissionDialect permissionDialect() {
        return PermissionDialect.POSTGRES;
    }

    @Override
    public Optional<DataError> describeError(SQLException failure) {
        return PostgresErrors.describe(failure);
    }

    @Override
    public Set<DialectFeature> features() {
        return EnumSet.allOf(DialectFeature.class);
    }

    @Override
    public FilterCapabilities filterCapabilities() {
        return FilterCapabilities.ALL;
    }

    @Override
    public String buildObject(List<String> keyValuePairs) {
        if (keyValuePairs.size() <= MAX_PAIRS_PER_OBJECT) {
            return "jsonb_build_object(" + String.join(", ", keyValuePairs) + ")";
        }
        // A function takes at most 100 arguments: wider objects are built in parts and merged.
        List<String> parts = new ArrayList<>();
        for (int from = 0; from < keyValuePairs.size(); from += MAX_PAIRS_PER_OBJECT) {
            parts.add(buildObject(keyValuePairs.subList(from, Math.min(from + MAX_PAIRS_PER_OBJECT, keyValuePairs.size()))));
        }
        return "(" + String.join(" || ", parts) + ")";
    }

    @Override
    public String aggregateArray(String expr) {
        return "jsonb_agg(" + expr + ")";
    }

    @Override
    public String coalesceArray(String expr) {
        return "coalesce(" + expr + ", '[]'::jsonb)";
    }

    @Override
    public String quoteIdentifier(String id) {
        return "\"" + id.replace("\"", "\"\"") + "\"";
    }

    @Override
    public String qualifiedTable(String schema, String table) {
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    @Override
    public String encodeCursor(String expr) {
        // encode() wraps base64 every 76 characters; a cursor is one token.
        return "translate(encode(convert_to(" + expr + "::text, 'utf-8'), 'base64'), E'\\n', '')";
    }

    @Override
    public String jsonArray(List<String> exprs) {
        return "jsonb_build_array(" + String.join(", ", exprs) + ")";
    }

    @Override
    public String ilike(String colRef, String paramRef) {
        return colRef + " ILIKE " + paramRef;
    }

    /** With {@code extra_float_digits} at 0 or below, real and double precision are written rounded. */
    @Override
    public Optional<String> exactTextStatement() {
        return Optional.of(PlatformSql.SELECT + "set_config('extra_float_digits', '3', true)");
    }

    /**
     * Every type that can be ordered at all: written as {@code col::text} and read back by a cast to the declared
     * type. A type of its own ({@link SchemaInfo.ColumnDeclaration#ownType}) is compared inside a one-element array:
     * array comparison uses the type's own sort order even where its schema is not in the search path, where a bare
     * comparison picks text's or finds no operator. The CASE keeps an empty value empty. A composite type has no
     * declaration here, and so no pair.
     */
    @Override
    public Optional<CursorColumn> cursorColumn(String colRef, SchemaInfo.ColumnDeclaration declaration) {
        if (declaration == null) return Optional.empty();
        String type = declaration.columnType();
        String write = colRef + TO_TEXT;
        Predicate<String> anyText = text -> true;
        if (!declaration.ownType()) {
            return Optional.of(new CursorColumn(write, colRef, param -> "CAST(" + param + " AS " + type + ")", anyText));
        }
        return Optional.of(new CursorColumn(write,
                "CASE WHEN " + colRef + " IS NOT NULL THEN ARRAY[" + colRef + "] END",
                param -> "ARRAY[CAST(" + param + " AS " + type + ")]", anyText));
    }

    /** NULLs sort above every value: last ascending, first descending. */
    @Override
    public boolean nullsLastByDefault(boolean descending) {
        return !descending;
    }

    @Override
    public String orderByNulls(String colRef, String direction, String nullsPosition) {
        return colRef + " " + direction + " NULLS " + nullsPosition;
    }

    @Override
    public String suffixCast(String dataType) {
        if (dataType == null) return "";
        String type = dataType.toLowerCase();
        // Bigints and decimals are answered as strings of every digit (see ExactNumbers)
        if (ExactNumbers.isExact(type)) return TO_TEXT;
        if (ExactNumbers.isExactArray(type)) return "::text[]";
        if (type.equals("json")) return " #>> '{}'";
        return "";
    }

    /** Bigints and decimals as strings of every digit, as GraphQL answers them; everything else as stored. */
    @Override
    public String jsonValue(String expr, String dataType) {
        return ExactNumbers.isExact(dataType) || ExactNumbers.isExactArray(dataType)
                ? expr + suffixCast(dataType) : expr;
    }

    @Override
    public String onConflict(List<String> conflictCols, List<String> updateSetClauses) {
        String sets = updateSetClauses.stream()
                .map(col -> quoteIdentifier(col) + " = EXCLUDED." + quoteIdentifier(col))
                .collect(Collectors.joining(", "));
        // A single value is a constraint name, whatever characters it holds
        if (conflictCols.size() == 1) {
            return "ON CONFLICT ON CONSTRAINT " + quoteIdentifier(conflictCols.getFirst()) + " DO UPDATE SET " + sets;
        }
        String cols = conflictCols.stream()
                .map(this::quoteIdentifier)
                .collect(Collectors.joining(", "));
        return "ON CONFLICT (" + cols + ") DO UPDATE SET " + sets;
    }

    @Override
    public boolean supportsReturning() {
        return true;
    }

    @Override
    public String cteName(String blockAlias, String suffix) {
        String raw = blockAlias.replace("\"", "");
        return "\"" + raw + suffix + "\"";
    }

    @Override
    public String randAlias() {
        return "\"" + UUID.randomUUID().toString().substring(0, 8) + "\"";
    }

    @Override
    public String distinctOn(List<String> columns, String alias) {
        return "DISTINCT ON (" + columns.stream()
                .map(c -> alias + "." + quoteIdentifier(c))
                .collect(Collectors.joining(", ")) + ")";
    }

    // === CTE builder methods ===

    @Override
    public String cteInsert(String alias, String table, String colsSql, String valsSql,
                            String onConflictSql, String objectSql) {
        return WITH + alias + AS_OPEN + INSERT_INTO + table
                + parens(colsSql) + VALUES + parens(valsSql)
                + onConflictSql
                + RETURNING_ALL + " " + SELECT + objectSql + FROM + alias;
    }

    @Override
    public String cteBulkInsert(String alias, String table, String colsSql, String valueRowsSql, String objectSql) {
        return WITH + alias + AS_OPEN + INSERT_INTO + table
                + parens(colsSql) + VALUES + valueRowsSql
                + RETURNING_ALL + " " + SELECT + coalesceArray(aggregateArray(objectSql)) + FROM + alias;
    }

    @Override
    public String cteUpdate(String alias, String table, String setClauses, String whereSql, String objectSql) {
        return WITH + alias + AS_OPEN + UPDATE + table + " " + alias
                + SET + setClauses + whereSql
                + RETURNING_ALL + " " + SELECT + coalesceArray(aggregateArray(objectSql)) + FROM + alias;
    }

    @Override
    public String cteDelete(String alias, String table, String whereSql, String objectSql) {
        return WITH + alias + AS_OPEN + DELETE_FROM + table + " " + alias
                + whereSql
                + RETURNING_ALL + " " + SELECT + coalesceArray(aggregateArray(objectSql)) + FROM + alias;
    }

    @Override
    public String wrapMutationResult(String mutationSql, String fieldName) {
        int selectIdx = mutationSql.lastIndexOf(") " + SELECT.trim());
        if (selectIdx == -1) return mutationSql;
        String ctePart = mutationSql.substring(0, selectIdx + 1);
        String selectPart = mutationSql.substring(selectIdx + 2);
        return ctePart + " " + SELECT + "jsonb_build_object('" + fieldName + "', " + parens(selectPart) + ")";
    }

    /**
     * An array column's value is bound as an untyped array literal, so the server parses it as the column's
     * own array type (text[], int[], an enum array) wherever it is compared or assigned.
     */
    @Override
    public Object bindValue(String columnType, Object value) {
        if (value == null || !ArrayColumns.isArray(columnType)) return value;
        return new SqlParameterValue(Types.OTHER, String.valueOf(ArrayColumns.literal(value)));
    }

    /** The exact names Postgres gives a time column (table columns, and view columns with a precision). */
    private static final Pattern TIME_TYPE = Pattern.compile(
            "time(tz)?|time with(out)? time zone|time\\(\\d+\\) with(out)? time zone");

    @Override
    public String paramCast(String columnType) {
        if (columnType == null) return "";
        String type = columnType.toLowerCase();
        // Types that need explicit cast when binding via JDBC
        if (type.equals("uuid") || type.equals("inet") || type.equals("cidr") || type.equals("macaddr") || type.equals("macaddr8")
                || type.equals("jsonb") || type.equals("json") || type.equals("xml") || type.equals("bytea") || type.equals("interval")
                || type.startsWith("bit") || type.contains("timestamp") || type.equals("date") || TIME_TYPE.matcher(type).matches()
                || type.equals("money")
                || type.contains("range") || type.equals("point") || type.equals("line") || type.equals("box") || type.equals("circle")
                || type.equals("path") || type.equals("polygon") || type.equals("tsvector")) {
            return "::" + type;
        }
        return "";
    }

    /**
     * Postgres FTS dispatch. All variants assume {@code colRef} is already a
     * {@code tsvector}. For plain {@code text} columns, use a
     * {@code GENERATED ALWAYS AS (to_tsvector(...))} column at the DB level.
     *
     * <ul>
     *   <li>{@link FtsVariant#PLAIN} → {@code col @@ plainto_tsquery(:param)}
     *       — stems + stop words + AND, always safe</li>
     *   <li>{@link FtsVariant#WEB_SEARCH} → {@code col @@ websearch_to_tsquery(:param)}
     *       — Google-style quotes, OR, minus exclusion, always safe</li>
     *   <li>{@link FtsVariant#PHRASE} → {@code col @@ phraseto_tsquery(:param)}
     *       — words must be adjacent in the document, always safe</li>
     *   <li>{@link FtsVariant#RAW} → {@code col @@ to_tsquery(:param)} — raw
     *       tsquery syntax ({@code foo & bar | baz}), throws on bad input.
     *       Only use when the input is known-valid.</li>
     * </ul>
     */
    @Override
    public Optional<String> fullTextSearchSql(String colRef, String paramRef, FtsVariant variant) {
        return switch (variant) {
            case PLAIN -> Optional.of(colRef + " @@ plainto_tsquery(" + paramRef + ")");
            case WEB_SEARCH -> Optional.of(colRef + " @@ websearch_to_tsquery(" + paramRef + ")");
            case PHRASE -> Optional.of(colRef + " @@ phraseto_tsquery(" + paramRef + ")");
            case RAW -> Optional.of(colRef + " @@ to_tsquery(" + paramRef + ")");
        };
    }

    /**
     * Postgres POSIX regex operators:
     * {@code col ~ :param} for case-sensitive,
     * {@code col ~* :param} for case-insensitive. Both accept standard POSIX
     * regex syntax. Unlike {@code LIKE}, regex predicates cannot use an
     * ordinary btree index — consider a GIN trigram index
     * ({@code pg_trgm}) for heavy use.
     */
    @Override
    public Optional<String> regexSql(String colRef, String paramRef, boolean caseInsensitive) {
        return Optional.of(colRef + (caseInsensitive ? " ~* " : " ~ ") + paramRef);
    }

    /**
     * Postgres JSONB predicates. Operators with a {@code ?} character
     * ({@code ?}, {@code ?&}, {@code ?|}) use their function-form equivalents
     * ({@code jsonb_exists}, {@code jsonb_exists_all}, {@code jsonb_exists_any})
     * to avoid clashing with Spring's {@code NamedParameterJdbcTemplate}
     * placeholder parser, which treats any {@code ?} in the SQL as a
     * positional bind and errors out on mixing with named parameters.
     * Containment and equality operators don't have this issue.
     */
    @Override
    public Optional<String> jsonPredicateSql(JsonPredicate variant, String colRef, String paramRef) {
        return switch (variant) {
            case EQ -> Optional.of(colRef + " = " + paramRef + JSONB_CAST);
            case NEQ -> Optional.of(colRef + " != " + paramRef + JSONB_CAST);
            case CONTAINS -> Optional.of(colRef + " @> " + paramRef + JSONB_CAST);
            case CONTAINED_BY -> Optional.of(colRef + " <@ " + paramRef + JSONB_CAST);
            case HAS_KEY -> Optional.of("jsonb_exists(" + colRef + ", " + paramRef + ")");
            case HAS_ALL_KEYS -> Optional.of("jsonb_exists_all(" + colRef + ", " + paramRef + ")");
            case HAS_ANY_KEYS -> Optional.of("jsonb_exists_any(" + colRef + ", " + paramRef + ")");
        };
    }

    /**
     * pgvector distance operators. Returns Optional.empty() for unknown
     * distance names so the caller can skip the vector clause on bad input
     * rather than emitting invalid SQL.
     */
    @Override
    public Optional<String> vectorDistanceOperator(String distance) {
        if (distance == null) return Optional.empty();
        return switch (distance.toUpperCase()) {
            case "L2", "EUCLIDEAN" -> Optional.of("<->");
            case "COSINE" -> Optional.of("<=>");
            case "IP", "INNER_PRODUCT" -> Optional.of("<#>");
            default -> Optional.empty();
        };
    }

    /**
     * An array of the type each item would be bound as: its cast, else what the driver sends for a text, a whole
     * number or a decimal. So {@code = ANY} finds the same operator as {@code IN} does, for every column type.
     */
    @Override
    public SharedList sharedList(ListColumn column, List<Object> items) {
        List<Object> sent = items.stream().filter(java.util.Objects::nonNull).toList();
        String cast;
        if (sent.stream().allMatch(String.class::isInstance)) {
            cast = column.itemCast().isEmpty() ? "::varchar" : column.itemCast();
        } else if (!column.itemCast().isEmpty() || !sent.stream().allMatch(Number.class::isInstance)) {
            return null;
        } else {
            cast = numberCast(column.type(), sent);
        }
        return array(items, cast);
    }

    private static String numberCast(String type, List<Object> numbers) {
        if (SINGLE.contains(type)) return "::real";
        if (numbers.stream().allMatch(Integer.class::isInstance) && !BIG.contains(type)) return "::integer";
        return numbers.stream().allMatch(item -> item instanceof Integer || item instanceof Long) ? "::bigint" : "::numeric";
    }

    /** A whole number list on these is bound as {@code bigint[]}, the column's own type, which Postgres can hash. */
    private static final Set<String> BIG = Set.of("bigint", "int8");
    /** IN rounds a decimal to such a column, {@code = ANY} over decimals would not: 1.1 would be missed. */
    private static final Set<String> SINGLE = Set.of("real", "float4");

    private static SharedList array(List<Object> items, String cast) {
        String text = String.valueOf(ArrayColumns.literal(items));
        if ("::box".equals(cast)) {
            // The one type whose arrays are written with semicolons.
            text = items.stream().map(item -> String.valueOf(ArrayColumns.literal(java.util.Collections.singletonList(item))))
                    .map(one -> one.substring(1, one.length() - 1)).collect(Collectors.joining(";", "{", "}"));
        }
        return new SharedList(cast + "[]", new SqlParameterValue(Types.OTHER, text), text.length());
    }

    @Override
    public String inSharedList(String colRef, String param, SharedList list, boolean negate) {
        return colRef + (negate ? " <> ALL(" : " = ANY(") + param + list.form() + ")";
    }

    @Override
    public SharedList sharedKeys(List<Object> keys) {
        return keys.stream().allMatch(String.class::isInstance) ? array(keys, TO_TEXT) : null;
    }

    @Override
    public Optional<String> jsonKeysShared(JsonPredicate variant, String colRef, String param) {
        return jsonPredicateSql(variant, colRef, param + "::text[]");
    }

    private static final String SENDS_CHANGES = """
            SELECT NOT EXISTS (SELECT 1 FROM pg_catalog.pg_publication)
                OR EXISTS (SELECT 1 FROM pg_catalog.pg_publication_tables t
                    WHERE t.schemaname = :schema AND t.tablename = :table AND (t.pubname = 'cdc_watcher_pub'
                    OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_publication WHERE pubname = 'cdc_watcher_pub')))""";

    @Override
    public boolean sendsChanges(String schema, String table, io.github.excalibase.access.ProbeRunner probes) {
        return probes.exists(SENDS_CHANGES, java.util.Map.of("schema", schema, "table", table));
    }
}
