package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every Postgres column type the engine offers can be written through GraphQL, by insert and by update, and reads
 * back as written. A column added to the fixture without a row here fails the test.
 */
class PostgresColumnWritesIntegrationTest extends EngineIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-column-writes.sql");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(postgres, "test-proj");
    }

    /** column, GraphQL value for insert, expected text, GraphQL value for update, expected text. */
    private static final String[][] CASES = {
        {"c_time", "\"10:00:00\"", "10:00:00", "\"11:00:00\"", "11:00:00"},
        {"c_timetz", "\"10:00:00+00\"", "10:00:00+00", "\"11:00:00+00\"", "11:00:00+00"},
        {"c_date", "\"2024-01-02\"", "2024-01-02", "\"2024-02-03\"", "2024-02-03"},
        {"c_ts", "\"2024-01-02T03:04:05\"", "2024-01-02 03:04:05", "\"2024-02-03T04:05:06\"", "2024-02-03 04:05:06"},
        {"c_tstz", "\"2024-01-02T03:04:05Z\"", "2024-01-02 03:04:05+00", "\"2024-02-03T04:05:06Z\"",
                "2024-02-03 04:05:06+00"},
        {"c_interval", "\"1 day\"", "1 day", "\"2 days\"", "2 days"},
        {"c_uuid", "\"11111111-1111-1111-1111-111111111111\"", "11111111-1111-1111-1111-111111111111",
                "\"22222222-2222-2222-2222-222222222222\"", "22222222-2222-2222-2222-222222222222"},
        {"c_inet", "\"10.0.0.1\"", "10.0.0.1/32", "\"10.0.0.2\"", "10.0.0.2/32"},
        {"c_cidr", "\"10.0.0.0/24\"", "10.0.0.0/24", "\"10.1.0.0/16\"", "10.1.0.0/16"},
        {"c_macaddr", "\"08:00:2b:01:02:03\"", "08:00:2b:01:02:03", "\"08:00:2b:01:02:04\"", "08:00:2b:01:02:04"},
        {"c_bytea", "\"\\\\x0102\"", "\\x0102", "\"\\\\x0304\"", "\\x0304"},
        {"c_bit", "\"10101010\"", "10101010", "\"01010101\"", "01010101"},
        {"c_money", "\"12.34\"", "12.34", "\"56.78\"", "56.78"},
        {"c_numeric", "12.5", "12.50", "13.5", "13.50"},
        {"c_json", "{a: 1}", "{\"a\":1}", "{a: 2}", "{\"a\":2}"},
        {"c_jsonb", "{a: 1}", "{\"a\": 1}", "{a: 2}", "{\"a\": 2}"},
        {"c_xml", "\"<a>1</a>\"", "<a>1</a>", "\"<a>2</a>\"", "<a>2</a>"},
        {"c_int4range", "\"[1,5)\"", "[1,5)", "\"[2,6)\"", "[2,6)"},
        {"c_tsrange", "\"[2024-01-01 00:00,2024-01-02 00:00)\"", "[\"2024-01-01 00:00:00\",\"2024-01-02 00:00:00\")",
                "\"[2024-02-01 00:00,2024-02-02 00:00)\"", "[\"2024-02-01 00:00:00\",\"2024-02-02 00:00:00\")"},
        {"c_daterange", "\"[2024-01-01,2024-01-05)\"", "[2024-01-01,2024-01-05)", "\"[2024-02-01,2024-02-05)\"",
                "[2024-02-01,2024-02-05)"},
        {"c_tsvector", "\"'a' 'b'\"", "'a' 'b'", "\"'c' 'd'\"", "'c' 'd'"},
        {"c_int_arr", "[1, 2]", "{1,2}", "[3, 4]", "{3,4}"},
        {"c_text_arr", "[\"a\", \"b\"]", "{a,b}", "[\"c\", \"d\"]", "{c,d}"},
        {"c_uuid_arr", "[\"11111111-1111-1111-1111-111111111111\"]", "{11111111-1111-1111-1111-111111111111}",
                "[\"22222222-2222-2222-2222-222222222222\"]", "{22222222-2222-2222-2222-222222222222}"},
        {"c_ts_arr", "[\"2024-01-02T03:04:05\"]", "{\"2024-01-02 03:04:05\"}", "[\"2024-02-03T04:05:06\"]",
                "{\"2024-02-03 04:05:06\"}"},
        {"c_mood", "\"happy\"", "happy", "\"sad\"", "sad"},
    };

    @Test
    void everyOfferedColumnTypeWritesByInsertAndUpdateAndReadsBack() throws Exception {
        List<String> problems = new ArrayList<>();
        for (String[] each : CASES) {
            String column = each[0];
            String inserted = answer("mutation { createPublicSw(input: { label: \"i-" + column + "\", " + column + ": "
                    + each[1] + " }) { id } }");
            check(problems, "insert " + column, inserted, "i-" + column, column, each[2]);

            execute("INSERT INTO sw (label) VALUES ('u-" + column + "')");
            String updated = answer("mutation { updatePublicSw(where: { label: { eq: \"u-" + column + "\" } },"
                    + " input: { " + column + ": " + each[3] + " }) { id } }");
            check(problems, "update " + column, updated, "u-" + column, column, each[4]);
        }
        assertThat(problems).isEmpty();
    }

    @Test
    void everyColumnOfTheFixtureHasACase() throws Exception {
        Set<String> covered = new LinkedHashSet<>();
        for (String[] each : CASES) covered.add(each[0]);
        Set<String> columns = new LinkedHashSet<>();
        try (Connection connection = open(); var statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT column_name FROM information_schema.columns"
                     + " WHERE table_name = 'sw' AND column_name LIKE 'c\\_%'")) {
            while (result.next()) columns.add(result.getString(1));
        }
        assertThat(covered).containsExactlyInAnyOrderElementsOf(columns);
    }

    private void check(List<String> problems, String what, String answer, String label, String column, String expected)
            throws Exception {
        if (answer.contains("\"errors\"")) {
            problems.add(what + ": " + answer);
            return;
        }
        String stored = read(label, column);
        if (!expected.equals(stored)) problems.add(what + ": stored " + stored + ", expected " + expected);
    }

    @Test
    void aBinaryValueWithBrokenHexIsRefusedNamingItsColumn() throws Exception {
        assertThat(answer("{ publicSw(where: { c_bytea: { eq: \"\\\\xzz\" } }) { id } }"))
                .contains("Invalid value for column 'c_bytea'");
        assertThat(http.get("/test-proj/api/v1/sw?c_bytea=eq.%5Cx0").body()).contains("\"column\":\"c_bytea\"");
    }

    private String answer(String query) throws Exception {
        return http.post("/test-proj/graphql", MAPPER.writeValueAsString(Map.of("query", query)),
                "Content-Type", "application/json").body();
    }

    private static Connection open() throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static void execute(String sql) throws Exception {
        try (Connection connection = open(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String read(String label, String column) throws Exception {
        String sql = column.equals("c_money") ? "SELECT c_money::numeric::text FROM sw WHERE label = ?"
                : "SELECT " + column + "::text FROM sw WHERE label = ?";
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, label);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : "no row";
            }
        }
    }
}
