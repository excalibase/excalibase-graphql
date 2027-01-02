package io.github.excalibase.compiler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.schema.SchemaInfo;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates and deletes that reach a Postgres foreign table. Postgres sends the whole condition to the other server
 * when it can; otherwise it names each row there by its place (ctid), which a partitioned table holds once in every
 * partition. A write by place therefore looks up each place first and is refused when more than one row is there.
 * That is asked at the write, for every table of a database that has a foreign server: a foreign partition can be
 * attached at any time, and the schema is read again only later.
 */
public final class ForeignWrites {

    public static final String SQL_MARKER = "excalibase_foreign_row_not_unique";
    public static final String REFUSED = "this write cannot tell rows of a foreign table apart: on the other server "
            + "more than one row has the same place, so nothing was written; filter by plain columns, or write on the other server";
    private static final String NO_RIGHT_MARKER = SQL_MARKER + "_no_select";
    public static final String NO_RIGHT = "this write through a view has to read the foreign table behind it: grant the "
            + "engine's database user SELECT on that whole table and USAGE on its schema; nothing was written";

    /** A parameter of this name stands, always true, where the look-up goes when a write turns out to go by place. */
    private static final String DIRECT = "foreign_direct_";
    /** Before such a name: the look-up itself, kept beside the values and never bound. A view has none. */
    private static final String LOOK_UP = "look_up_";
    private static final ObjectMapper PLANS = new ObjectMapper();

    private ForeignWrites() {
    }

    /**
     * Appended to the condition of a write of {@code table}, named {@code ref} there; empty in a database without a foreign server.
     * The look-up is not in the statement yet: naming ctid needs more rights than a login with some columns has.
     */
    public static String guard(SchemaInfo schema, String table, String quotedTable, String ref, Map<String, Object> params) {
        if (!schema.reachesForeign(table)) return "";
        String direct = SqlKeywords.namedParam(DIRECT, params.size());
        params.put(direct, true);
        if (!schema.isView(table)) params.put(LOOK_UP + direct, onePerPlace(quotedTable, ref));
        return " AND :" + direct;
    }

    private static String onePerPlace(String quotedTable, String ref) {
        return "CAST(CASE WHEN (SELECT count(*) FROM " + quotedTable + " __o WHERE __o.ctid = " + ref + ".ctid AND __o.tableoid = "
                + ref + ".tableoid) <> 1 THEN '" + SQL_MARKER + "' END AS integer) IS NULL";
    }

    /** One statement's first column, on the write's own connection. */
    @FunctionalInterface
    public interface Asker {
        String ask(String sql, Map<String, Object> params) throws SQLException;
    }

    /**
     * {@code sql} as it may run; unchanged, and nothing asked, without a foreign table. A write by place gets its
     * look-up. A view shows no place, so the whole table behind it is asked instead, and it is refused when that
     * cannot be asked.
     */
    public static String judged(String sql, Map<String, Object> params, Asker asker) throws SQLException {
        List<String> guards = params.keySet().stream().filter(name -> name.startsWith(DIRECT)
                && named(name).matcher(sql).find()).toList();
        if (guards.isEmpty()) return sql;
        // The plan is made for these values each time, so the write runs the plan that was judged.
        asker.ask("SELECT set_config('plan_cache_mode', 'force_custom_plan', true)", Map.of());
        List<JsonNode> byPlace = byPlace(asker.ask("EXPLAIN (VERBOSE, COSTS OFF, FORMAT JSON) " + sql, params));
        if (byPlace.isEmpty()) return sql;
        String checked = sql;
        for (String guard : guards) {
            if (params.get(LOOK_UP + guard) instanceof String lookUp) {
                checked = named(guard).matcher(checked).replaceAll(Matcher.quoteReplacement(lookUp));
            } else {
                requireOnePerPlace(byPlace, asker);
            }
        }
        return checked;
    }

    private static Pattern named(String guard) {
        return Pattern.compile(":" + guard + "\\b");
    }

    /**
     * Refuses a write through a view when a place of a foreign table behind it holds more than one row. Asked only
     * where the answer stays true for the write: with one user mapping both use one connection, and so one snapshot.
     */
    private static void requireOnePerPlace(List<JsonNode> targets, Asker asker) throws SQLException {
        for (JsonNode target : targets) {
            String schema = target.path("Schema").asText();
            String table = target.path("Relation Name").asText();
            String mayAsk = asker.ask("SELECT CASE WHEN NOT (has_schema_privilege(n.oid, 'USAGE') AND has_table_privilege(c.oid, 'SELECT'))"
                    + " THEN 'no right' WHEN (SELECT count(*) = 1 AND bool_and((m.umuser = 0 OR m.usename = current_user))"
                    + " FROM pg_catalog.pg_user_mappings m WHERE m.srvid = f.ftserver) THEN 'yes' ELSE 'no' END"
                    + " FROM pg_catalog.pg_foreign_table f JOIN pg_catalog.pg_class c ON c.oid = f.ftrelid"
                    + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
                    + " WHERE n.nspname = " + literal(schema) + " AND c.relname = " + literal(table), Map.of());
            if ("no right".equals(mayAsk)) {
                throw new SQLException(NO_RIGHT_MARKER);
            }
            if (!"yes".equals(mayAsk) || !"0".equals(asker.ask("SELECT count(*) FROM (SELECT 1 FROM ONLY " + identifier(schema)
                    + "." + identifier(table) + " GROUP BY ctid HAVING count(*) > 1) held_twice", Map.of()))) {
                throw new SQLException(SQL_MARKER);
            }
        }
    }

    private static String literal(String name) {
        return "'" + name.replace("'", "''") + "'";
    }

    private static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /** The foreign tables this plan writes row by row: there the ModifyTable, not its scan, carries the remote statement. */
    static List<JsonNode> byPlace(String plan) {
        try {
            List<JsonNode> targets = new ArrayList<>();
            collect(PLANS.readTree(plan), targets);
            return targets;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("plan of a foreign write not read", e);
        }
    }

    private static void collect(JsonNode node, List<JsonNode> targets) {
        if ("ModifyTable".equals(node.path("Node Type").asText()) && !"Insert".equals(node.path("Operation").asText())) {
            if (node.has("Remote SQL")) targets.add(node);
            for (JsonNode target : node.path("Target Tables")) {
                if (target.has("Remote SQL")) targets.add(target);
            }
        }
        for (JsonNode child : node) {
            collect(child, targets);
        }
    }

    /** The refusal behind a database error, looked for anywhere in the cause chain. */
    public static Optional<String> refusal(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException && cause.getMessage() != null && cause.getMessage().contains(SQL_MARKER)) {
                return Optional.of(cause.getMessage().contains(NO_RIGHT_MARKER) ? NO_RIGHT : REFUSED);
            }
        }
        return Optional.empty();
    }
}
