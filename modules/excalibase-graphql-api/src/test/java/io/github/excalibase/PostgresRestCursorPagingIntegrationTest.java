package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

class PostgresRestCursorPagingIntegrationTest extends RestCursorPagingContract {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    /** Extensions and types in a schema the search path does not reach. */
    private static final List<String> OUTSIDE_THE_SEARCH_PATH = List.of(
            "CREATE SCHEMA ext",
            "CREATE EXTENSION citext SCHEMA ext",
            "CREATE EXTENSION ltree SCHEMA ext",
            "CREATE TYPE ext.mood AS ENUM ('sad', 'ok', 'happy')",
            "CREATE DOMAIN ext.nickname AS ext.citext",
            "CREATE DOMAIN public.score AS integer",
            "CREATE TYPE public.place AS (street text, zip integer)",
            // The settings that write a value as another text: the walk is read under them.
            "ALTER DATABASE test SET extra_float_digits = 0",
            "ALTER DATABASE test SET datestyle = 'SQL, DMY'",
            "ALTER DATABASE test SET timezone = 'Asia/Kathmandu'",
            "ALTER DATABASE test SET intervalstyle = 'sql_standard'",
            "ALTER DATABASE test SET bytea_output = 'escape'");

    @Override
    Map<String, String> database() {
        Map<String, String> properties = EngineProperties.datasource(postgres);
        properties.put("app.database-type", "postgres");
        return properties;
    }

    @Override
    void run(String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    String schema() {
        return "public";
    }

    @Override
    List<String> moreTables() throws Exception {
        for (String sql : OUTSIDE_THE_SEARCH_PATH) {
            run(sql);
        }
        List<String> tables = super.moreTables();
        run("CREATE DOMAIN public.cased AS text COLLATE \"en-x-icu\"");
        run("ALTER TABLE typed ADD COLUMN c_recollated public.cased COLLATE \"C\"");
        return tables;
    }

    @Override
    List<Typed> typedColumns() {
        String same = "x".repeat(1100);
        return List.of(
                Typed.of("c_real", "real", "0.1", "0.123456789", "16777216", "1234567", "1234568", "'NaN'", "0.2"),
                Typed.of("c_double", "double precision", "0.1", "0.30000000000000004", "'NaN'", "'Infinity'", "-0.0",
                        "1e308"),
                Typed.of("c_numeric", "numeric", "1.1000000001", "1.1", "12345678901234567890.0123456789",
                        "12345678901234567890.0123456788", "'NaN'"),
                Typed.of("c_price", "numeric(10,2)", "2.50", "2.51", "-3"),
                Typed.of("c_ts", "timestamp", "'2024-01-01 10:00:00.000001'", "'2024-01-01 10:00:00.000002'",
                        "'2024-01-01 10:00:00'"),
                Typed.of("c_tstz", "timestamptz", "'2024-10-27 00:30:00+00'", "'2024-10-27 01:30:00+00'", "'infinity'"),
                Typed.of("c_time", "time", "'10:00:00.000001'", "'10:00'", "'23:59:59.999999'"),
                Typed.of("c_timetz", "timetz", "'10:00+02'", "'09:00+01'", "'10:00+00'"),
                Typed.of("c_date", "date", "'2024-01-01'", "'0001-01-01 BC'", "'infinity'", "'2024-01-02'"),
                Typed.of("c_uuid", "uuid", "'A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11'",
                        "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a12'", "'00000000-0000-0000-0000-000000000000'"),
                Typed.of("c_bytea", "bytea", "'\\x00'", "'\\xff'", "'\\x00ff'", "''"),
                Typed.of("c_mood", "ext.mood", "'happy'", "'sad'", "'ok'"),
                Typed.of("c_jsonb", "jsonb", "'{\"a\":1}'", "'[1,2]'", "'\"x\"'", "'1'"),
                Typed.of("c_ints", "integer[]", "'{1,2}'", "'{1}'", "'{}'", "'{NULL}'"),
                Typed.of("c_texts", "text[]", "'{a,b}'", "'{\"a b\"}'", "'{NULL}'"),
                Typed.of("c_oid", "oid", "'1'", "'4000000000'", "'7'"),
                Typed.of("c_interval", "interval", "'1 mon'", "'30 days'", "'1 day 2 hours'", "'31 days'"),
                Typed.of("c_money", "money", "'1.10'", "'12345678.99'", "'-1'"),
                Typed.of("c_inet", "inet", "'10.0.0.1'", "'10.0.0.1/24'", "'::1'"),
                Typed.of("c_citext", "ext.citext", "'a'", "'B'", "'b'", "'A'", "'c'"),
                Typed.of("c_citexts", "ext.citext[]", "'{a}'", "'{B}'", "'{b}'", "'{A}'"),
                Typed.of("c_nickname", "ext.nickname", "'a'", "'B'", "'b'", "'A'", "'c'"),
                Typed.of("c_ltree", "ext.ltree", "'a.b'", "'a.B'", "'b'", "'a'"),
                Typed.of("c_score", "public.score", "1", "2", "3"),
                Typed.of("c_bool", "boolean", "true", "false"),
                Typed.of("c_collated", "text COLLATE \"en-x-icu\"", "'a'", "'B'", "'b'", "'A'", "'é'"),
                Typed.of("c_char", "char(3)", "'a'", "'ab'", "'b'"),
                Typed.of("c_varbit", "bit varying", "B'1'", "B'10'", "B'0'"),
                Typed.of("c_bit", "bit(3)", "B'101'", "B'010'", "B'100'"),
                Typed.of("c_range", "int4range", "'[1,3)'", "'[1,2)'", "'empty'"),
                Typed.of("c_long", "text", "'" + same + "a'", "'" + same + "b'", "'" + same + "'"));
    }

    /** A composite type: its empty test and its order do not agree, so it has no position. */
    @Override
    Typed refusedColumn() {
        return Typed.of("c_place", "public.place", "ROW('a', 1)", "ROW('b', NULL)");
    }

    @Override
    String forgedValueSentence() {
        return null;
    }

    /** Comparing it with a value of its type would be an error: two collations, and nothing says which. */
    @Test
    void columnWithAnotherCollationThanItsDomain_noEndCursorWithTheSentence() {
        assertNoCursor(get("reader", "typed?select=id&first=3&order=c_recollated.asc"), TYPE_REFUSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"c_citext", "c_nickname", "c_ltree", "c_citexts"})
    void extensionTypeOutsideTheSearchPath_everyRowOnce(String column) {
        assertSameAsOneRead("typed", column + ".asc", 2);
        assertSameAsOneRead("typed", column + ".desc", 2);
    }
}
