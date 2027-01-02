package io.github.excalibase.mysql;

import io.github.excalibase.SqlDialect;
import org.springframework.jdbc.core.JdbcOperations;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which written tables a rollback would not take back. A write reaches its table, the tables a view reads (views of
 * views followed), and the tables a trigger of a reached table names in its body (their triggers followed too). It
 * cannot be undone when a reached base table's storage engine has no transactions (MyISAM, MEMORY, CSV, ARCHIVE, ...)
 * or is not listed by the server, when a written table cannot be found, or when a reached trigger calls one of its
 * schema's routines while the server holds a table without transactions: what a routine writes is not seen. The same
 * holds for a reached table whose triggers this login may not see.
 * MySQL's own schemas are never counted. Asked at the write, not kept with the schema: a table can change its engine
 * at any time, and no signal says so.
 */
final class MysqlUndo {

    /** InnoDB, which every MySQL 8 server has, and the engines every server lists without transactions, whether they
     * are enabled or not; any other engine is asked of the server. */
    private static final Set<String> TRANSACTIONAL = Set.of("innodb");
    private static final Set<String> NOT_TRANSACTIONAL = Set.of("myisam", "memory", "csv", "archive", "blackhole",
            "mrg_myisam", "federated", "performance_schema", "ndbinfo");

    private static final String SYSTEM = "('information_schema', 'performance_schema', 'mysql', 'sys')";

    /** Lower case, every run of characters that cannot be part of a name made one space: whole names then match. */
    private static String words(String expression) {
        return "CONCAT(' ', REGEXP_REPLACE(LOWER(" + expression + "), '[^0-9a-z_$]+', ' '), ' ')";
    }

    /** Whether the trigger {@code g}'s body names table {@code x}: bare in its own schema, else with its schema. */
    private static final String NAMES_TABLE = "LOCATE(CONCAT(IF(x.table_schema = g.trigger_schema, ' ', "
            + words("x.table_schema") + "), TRIM(" + words("x.table_name") + "), ' '), " + words("g.action_statement")
            + ") > 0";

    private static final String NAMES_ROUTINE = "LOCATE(" + words("p.routine_name") + ", "
            + words("g.action_statement") + ") > 0";

    private static final String REACHED = """
            WITH RECURSIVE reached (table_schema, table_name) AS (
              SELECT t.table_schema, t.table_name FROM information_schema.tables t
              WHERE t.table_schema NOT IN %1$s AND (%2$s)
              UNION DISTINCT
              SELECT u.table_schema, u.table_name FROM reached r
              JOIN information_schema.view_table_usage u ON u.view_schema = r.table_schema AND u.view_name = r.table_name
              WHERE u.table_schema NOT IN %1$s
              UNION DISTINCT
              SELECT x.table_schema, x.table_name FROM reached r
              JOIN information_schema.triggers g
                ON g.event_object_schema = r.table_schema AND g.event_object_table = r.table_name
              JOIN information_schema.tables x ON x.table_schema NOT IN %1$s AND %3$s
            )
            SELECT r.table_schema, r.table_name, t.table_type, t.engine, 'table' AS kind
            FROM reached r
            LEFT JOIN information_schema.tables t ON t.table_schema = r.table_schema AND t.table_name = r.table_name
            UNION ALL
            SELECT r.table_schema, r.table_name, NULL, NULL, 'table'
            FROM reached r
            JOIN information_schema.tables t ON t.table_schema = r.table_schema AND t.table_name = r.table_name
            WHERE t.table_type = 'VIEW' AND NOT EXISTS (SELECT 1 FROM information_schema.view_table_usage u
              WHERE u.view_schema = r.table_schema AND u.view_name = r.table_name)
            UNION ALL
            SELECT DISTINCT g.event_object_schema, g.event_object_table, NULL, NULL, 'routine'
            FROM reached r
            JOIN information_schema.triggers g
              ON g.event_object_schema = r.table_schema AND g.event_object_table = r.table_name
            JOIN information_schema.routines p ON p.routine_schema = g.trigger_schema AND %4$s
            """;

    /** The engines of the server's own base tables, asked only when a reached trigger calls a routine. */
    private static final String ENGINES_IN_USE = "SELECT DISTINCT engine FROM information_schema.tables"
            + " WHERE table_type = 'BASE TABLE' AND table_schema NOT IN " + SYSTEM;

    private static final String ENGINE = "SELECT transactions FROM information_schema.engines WHERE engine = ?";

    /** The written tables that are plain base tables without a trigger: they reach nothing but themselves. */
    private static final String ALONE = "SELECT t.table_schema, t.table_name, t.table_type, t.engine, 'table' AS kind"
            + " FROM information_schema.tables t WHERE t.table_schema NOT IN " + SYSTEM + " AND (%s)"
            + " AND t.table_type = 'BASE TABLE' AND NOT EXISTS (SELECT 1 FROM information_schema.triggers g"
            + " WHERE g.event_object_schema = t.table_schema AND g.event_object_table = t.table_name)";

    /** The rights, the schema and the table of one grant; a star stands for every one and is no group. A quoted name
     * is read without going back (possessive), so a long one cannot use up the stack. */
    private static final Pattern GRANT = Pattern.compile("^GRANT (.+?) ON (?:\\*|`((?:[^`]|``)++)`)\\.(?:\\*|`((?:[^`]|``)++)`) TO ");

    private MysqlUndo() {
    }

    /** One row of the answer: a reached table, or the table of a reached trigger that calls a routine. */
    private record Reached(String schema, String table, String type, String engine, boolean routine) {
        boolean is(SqlDialect.Place place, String here) {
            String wanted = place.schema() == null ? here : place.schema();
            return !routine && table.equalsIgnoreCase(place.table()) && schema.equalsIgnoreCase(wanted);
        }
    }

    static Optional<String> first(JdbcOperations jdbc, Collection<SqlDialect.Place> tables) {
        if (tables.isEmpty()) return Optional.empty();
        List<SqlDialect.Place> places = new ArrayList<>(tables);
        String here = places.stream().anyMatch(place -> place.schema() == null)
                ? jdbc.queryForObject("SELECT DATABASE()", String.class) : null;
        List<Reached> reached = reach(jdbc, places);
        Optional<String> missing = places.stream()
                .filter(place -> reached.stream().noneMatch(row -> row.is(place, here)))
                .map(SqlDialect.Place::table).findFirst();
        if (missing.isPresent()) return missing;
        return cannotUndo(jdbc, reached, here != null ? here : places.getFirst().schema());
    }

    private static List<Reached> reach(JdbcOperations jdbc, List<SqlDialect.Place> places) {
        List<String> written = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (SqlDialect.Place place : places) {
            if (place.schema() == null) {
                written.add("(t.table_schema = DATABASE() AND t.table_name = ?)");
            } else {
                written.add("(t.table_schema = ? AND t.table_name = ?)");
                params.add(place.schema());
            }
            params.add(place.table());
        }
        String named = String.join(" OR ", written);
        List<Reached> alone = ask(jdbc, ALONE.formatted(named), params);
        // Following views and triggers costs several times as much, so it is asked only where there is one to follow.
        return alone.size() == places.size() ? alone
                : ask(jdbc, REACHED.formatted(SYSTEM, named, NAMES_TABLE, NAMES_ROUTINE), params);
    }

    private static List<Reached> ask(JdbcOperations jdbc, String sql, List<Object> params) {
        return jdbc.query(sql, (row, number) -> new Reached(row.getString("table_schema"),
                row.getString("table_name"), row.getString("table_type"), row.getString("engine"),
                "routine".equals(row.getString("kind"))), params.toArray());
    }

    private static Optional<String> cannotUndo(JdbcOperations jdbc, List<Reached> reached, String home) {
        for (Reached row : reached) {
            if (!row.routine() && !"VIEW".equals(row.type()) && !undoes(jdbc, row.engine())) return named(row, home);
        }
        Optional<Reached> routine = reached.stream().filter(Reached::routine).findFirst();
        if (routine.isPresent() && serverHoldsATableWithoutTransactions(jdbc)) return named(routine.get(), home);
        Optional<Reached> hidden = triggersNotSeen(jdbc, reached);
        if (hidden.isPresent() && serverHoldsATableWithoutTransactions(jdbc)) return named(hidden.get(), home);
        return Optional.empty();
    }

    /** The first reached table whose triggers MySQL hides: it lists them only to a user with the TRIGGER right. */
    private static Optional<Reached> triggersNotSeen(JdbcOperations jdbc, List<Reached> reached) {
        List<String> grants = jdbc.queryForList("SHOW GRANTS", String.class);
        return reached.stream().filter(row -> !row.routine() && !"VIEW".equals(row.type()))
                .filter(row -> grants.stream().noneMatch(grant -> showsTriggers(grant, row.schema(), row.table())))
                .findFirst();
    }

    /** Whether {@code grant}, a line of SHOW GRANTS (which adds the rights of active roles), covers the table's triggers. */
    static boolean showsTriggers(String grant, String schema, String table) {
        Matcher parts = GRANT.matcher(grant);
        if (!parts.find()) return false;
        List<String> rights = List.of(parts.group(1).split(", "));
        if (!rights.contains("TRIGGER") && !rights.contains("ALL PRIVILEGES")) return false;
        return (parts.group(2) == null || like(parts.group(2), schema))
                && (parts.group(3) == null || parts.group(3).replace("``", "`").equalsIgnoreCase(table));
    }

    /** A granted schema name is a pattern: {@code %} any run, {@code _} any one character, a backslash before either none. */
    private static boolean like(String granted, String schema) {
        StringBuilder pattern = new StringBuilder();
        boolean escaped = false;
        for (char c : granted.replace("``", "`").toCharArray()) {
            if (escaped) {
                pattern.append(Pattern.quote(String.valueOf(c)));
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '%') {
                pattern.append(".*");
            } else {
                pattern.append(c == '_' ? "." : Pattern.quote(String.valueOf(c)));
            }
        }
        if (escaped) {
            pattern.append(Pattern.quote("\\")); // a backslash at the end stands for itself
        }
        return Pattern.compile(pattern.toString(), Pattern.CASE_INSENSITIVE).matcher(schema).matches();
    }

    private static Optional<String> named(Reached row, String home) {
        return Optional.of(row.schema().equalsIgnoreCase(String.valueOf(home)) ? row.table()
                : row.schema() + "." + row.table());
    }

    private static boolean serverHoldsATableWithoutTransactions(JdbcOperations jdbc) {
        return jdbc.queryForList(ENGINES_IN_USE, String.class).stream().anyMatch(engine -> !undoes(jdbc, engine));
    }

    /**
     * Whether tables of {@code engine} undo a write: by name for the engines MySQL and its common builds list, else
     * as the server's own engine list says. No engine, or one the server does not list, does not.
     */
    static boolean undoes(JdbcOperations jdbc, String engine) {
        if (engine == null) return false;
        String name = engine.toLowerCase(Locale.ROOT);
        if (TRANSACTIONAL.contains(name)) return true;
        if (NOT_TRANSACTIONAL.contains(name)) return false;
        return jdbc.queryForList(ENGINE, String.class, engine).contains("YES");
    }
}
