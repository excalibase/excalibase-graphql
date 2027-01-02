package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The paging contract on a MySQL server, with the column types and values only MySQL has. */
abstract class MysqlCursorPagingContract extends RestCursorPagingContract {

    abstract MySQLContainer<?> mysql();

    @Override
    Map<String, String> database() {
        Map<String, String> properties = EngineProperties.datasource(mysql());
        properties.put("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver");
        properties.put("app.database-type", "mysql");
        return properties;
    }

    /** A session without strict mode, so a table can be given the zero dates an older application wrote. */
    @Override
    void run(String sql) throws Exception {
        Properties owner = new Properties();
        owner.setProperty("user", mysql().getUsername());
        owner.setProperty("password", mysql().getPassword());
        owner.setProperty("sessionVariables", "sql_mode=''");
        try (Connection connection = DriverManager.getConnection(mysql().getJdbcUrl(), owner);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    String schema() {
        return "test";
    }

    @Override
    List<Typed> typedColumns() {
        String members = IntStream.range(0, 64).mapToObj(i -> "'m" + i + "'").collect(Collectors.joining(","));
        String same = "x".repeat(1100);
        return List.of(
                Typed.of("c_float", "FLOAT", "0.1", "0.123456789", "16777216", "1234567", "1234568", "-0.0", "1e-7"),
                Typed.of("c_double", "DOUBLE", "0.1", "0.30000000000000004", "1e308", "2.5", "1e-300"),
                Typed.of("c_decimal", "DECIMAL(30,10)", "1.1000000001", "1.1", "12345678901234567890.0123456789",
                        "12345678901234567890.0123456788", "-2"),
                Typed.of("c_ubig", "BIGINT UNSIGNED", "18446744073709551615", "18446744073709551614",
                        "9007199254740993"),
                Typed.of("c_big", "BIGINT", "-9223372036854775808", "9223372036854775807", "9007199254740993"),
                Typed.of("c_tiny", "TINYINT", "-128", "127", "0"),
                Typed.of("c_bool", "TINYINT(1)", "0", "1"),
                Typed.of("c_date", "DATE", "'2024-01-01'", "'0001-01-01'", "'9999-12-31'", "'2024-02-29'"),
                Typed.of("c_datetime", "DATETIME(6)", "'2024-01-01 10:00:00.000001'", "'2024-01-01 10:00:00.000002'",
                        "'2024-01-01 10:00:00'"),
                Typed.of("c_timestamp", "TIMESTAMP(3) NULL", "'2024-01-01 10:00:00.001'", "'2024-01-01 10:00:00.002'",
                        "'2024-01-01 10:00:00'"),
                Typed.of("c_time", "TIME(6)", "'-10:00:00.000001'", "'100:00:00'", "'-838:59:59'", "'10:00:00.000001'"),
                Typed.of("c_year", "YEAR", "2000", "1901", "2155"),
                Typed.of("c_binary", "BINARY(16)", "UNHEX('A0EEBC999C0B4EF8BB6D6BB9BD380A11')",
                        "UNHEX('A0EEBC999C0B4EF8BB6D6BB9BD380A12')", "UNHEX('00')", "UNHEX('FF')"),
                Typed.of("c_varbinary", "VARBINARY(8)", "UNHEX('00')", "UNHEX('FF')", "UNHEX('00FF')", "''"),
                Typed.of("c_blob", "BLOB", "UNHEX('00')", "UNHEX('FF')", "UNHEX('00FF')", "UNHEX('7F')"),
                Typed.of("c_longblob", "LONGBLOB", "'" + same + "a'", "'" + same + "b'", "'" + same + "'"),
                Typed.of("c_bit", "BIT(8)", "b'0'", "b'1'", "b'10000000'", "b'11111111'"),
                Typed.of("c_bit64", "BIT(64)", "b'" + "1".repeat(64) + "'", "b'1" + "0".repeat(63) + "'",
                        "b'" + "1".repeat(63) + "0'", "b'1'"),
                Typed.of("c_enum", "ENUM('sad','ok','happy')", "'happy'", "'sad'", "'ok'"),
                Typed.of("c_set", "SET(" + members + ")", "'m0'", "'m63'", "'m0,m63'", "'m62'", "'m1,m63'", "''"),
                Typed.of("c_char", "CHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci", "'a'", "'ab'", "'b'"),
                Typed.of("c_varchar", "VARCHAR(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci", "'a'", "'B'", "'b'",
                        "'A'", "'é'"),
                Typed.of("c_padded", "VARCHAR(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci", "'a'", "'a  '", "'B'"),
                Typed.of("c_latin", "VARCHAR(10) CHARACTER SET latin1", "'a'", "'B'", "'é'"),
                Typed.of("c_utf16", "VARCHAR(10) CHARACTER SET utf16", "'a'", "'B'", "'é'"),
                Typed.of("c_utf16le", "VARCHAR(10) CHARACTER SET utf16le", "'a'", "'B'", "'é'"),
                Typed.of("c_ucs2", "VARCHAR(10) CHARACTER SET ucs2", "'a'", "'B'", "'é'"),
                Typed.of("c_utf32", "VARCHAR(10) CHARACTER SET utf32", "'a'", "'B'", "'é'"),
                Typed.of("c_text", "TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci", "'" + same + "a'",
                        "'" + same + "b'", "'" + same + "'"));
    }

    /**
     * A list without pages sorts a SET holding its 64th member as a negative number, unless it reads an index; a
     * paged one sorts by the members' bits, lowest first, which this computes from the literals.
     */
    @Override
    List<Integer> oneList(String table, String order) {
        if (!order.startsWith("c_set.")) return super.oneList(table, order);
        boolean descending = order.contains(".desc");
        boolean emptyLast = order.contains("nullslast") || order.equals("c_set.desc");
        Comparator<Integer> byId = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
        Comparator<Integer> byBits = Comparator.comparing(
                (Integer id) -> SET_BITS.get(id % SET_BITS.size()), Long::compareUnsigned);
        Comparator<Integer> values = (descending ? byBits.reversed() : byBits).thenComparing(byId);
        List<Integer> ids = new ArrayList<>(IntStream.rangeClosed(1, 27).filter(id -> !EMPTY_ROWS.contains(id))
                .boxed().sorted(values).toList());
        List<Integer> empty = EMPTY_ROWS.stream().sorted(byId).toList();
        ids.addAll(emptyLast ? ids.size() : 0, empty);
        return ids;
    }

    /** The bits of each literal of {@code c_set}, in the order the rows take them. */
    private static final List<Long> SET_BITS = List.of(1L, 1L << 63, 1L | 1L << 63, 1L << 62, 2L | 1L << 63, 0L);

    @Override
    Typed refusedColumn() {
        return Typed.of("c_json", "JSON", "'{\"a\":1}'", "'[1,2]'");
    }

    @Override
    String forgedValueSentence() {
        return OTHER_ORDER;
    }

    @Override
    List<String> moreTables() throws Exception {
        List<String> tables = new ArrayList<>(super.moreTables());
        createTyped("zero_dates", List.of(
                Typed.of("c_date", "DATE", "'0000-00-00'", "'2026-00-00'", "'2026-03-00'", "'2026-01-01'"),
                Typed.of("c_datetime", "DATETIME", "'0000-00-00 00:00:00'", "'2026-00-00 10:00:00'",
                        "'2026-01-01 10:00:00'")));
        createTyped("padded", List.of(
                padded("c_bin", "utf8mb4_bin", 400), padded("c_general", "utf8mb4_general_ci", 1100),
                padded("c_unicode", "utf8mb4_unicode_ci", 1100),
                Typed.of("c_latin", "TEXT CHARACTER SET latin1", longText(1100, "a"), longText(1100, "b"))));
        tables.add("zero_dates");
        tables.add("padded");
        return tables;
    }

    private static Typed padded(String name, String collation, int same) {
        return Typed.of(name, "TEXT CHARACTER SET utf8mb4 COLLATE " + collation, longText(same, "a"),
                longText(same, "b"));
    }

    private static String longText(int same, String last) {
        return "'" + "x".repeat(same) + last + "'";
    }

    @ParameterizedTest
    @ValueSource(strings = {"c_date", "c_datetime"})
    void zeroDate_noEndCursorWithTheSentence(String column) {
        // Ascending, the zero dates come after the empty values: a page ending on one has no position.
        HttpAnswer page = get("reader", "zero_dates?select=id&first=4&order=" + column + ".asc");
        assertNoCursor(page, TYPE_REFUSED);
        assertThat(page.json().path("pageInfo").path("hasNextPage").asBoolean()).isTrue();
        // A page that ends on a real date has one.
        // Descending, the six rows of 2026-03-00 come before 2026-01-01.
        HttpAnswer real = get("reader", "zero_dates?select=id&first=" + ("c_date".equals(column) ? 8 : 2)
                + "&order=" + column + ".desc");
        assertThat(real.json().path("pageInfo").path("endCursor").asText(null)).as(real.body()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"c_bin", "c_general", "c_unicode", "c_latin"})
    void paddedTextLongerThanTheSortReads_noEndCursorWithTheSentence(String column) {
        for (String direction : List.of("asc", "desc")) {
            HttpAnswer page = get("reader", "padded?select=id&first=5&order=" + column + "." + direction);
            assertNoCursor(page, TOO_LONG);
            assertThat(page.json().path("data")).hasSize(5);
        }
    }
}
