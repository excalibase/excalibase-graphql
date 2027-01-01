package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.support.Expect.jsonPath;
import static io.github.excalibase.support.Expect.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;

/**
 * Postgres time and timetz columns on real Postgres: every operator the filter offers returns the expected rows
 * over GraphQL and REST, nulls and unreadable values are answered properly, every kind of write stores its value,
 * and a connection can be paged in timetz order.
 */
class PostgresTimeColumnsIntegrationTest extends EngineIntegrationTest {

    private static final String GRAPHQL = "/test-proj/graphql";
    private static final String REST = "/test-proj/api/v1/slots";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-time-columns.sql");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(postgres, "test-proj");
    }

    // === Filters over GraphQL ===

    @Test
    void filtersTimeAndTimetzByEveryOfferedOperator() throws Exception {
        for (String column : List.of("opens", "closes")) {
            String at = column.equals("opens") ? "12:00:00" : "12:00:00+00";
            String early = column.equals("opens") ? "09:30:00" : "09:30:00+00";
            String late = column.equals("opens") ? "18:00:00" : "18:00:00+00";
            assertLabels(column, "eq: \"" + at + "\"", "seed-c");
            assertLabels(column, "neq: \"" + at + "\"", "seed-a", "seed-b", "seed-d", "seed-e");
            assertLabels(column, "gt: \"" + at + "\"", "seed-d", "seed-e");
            assertLabels(column, "gte: \"" + at + "\"", "seed-c", "seed-d", "seed-e");
            assertLabels(column, "lt: \"" + at + "\"", "seed-a", "seed-b");
            assertLabels(column, "lte: \"" + at + "\"", "seed-a", "seed-b", "seed-c");
            assertLabels(column, "in: [\"" + early + "\", \"" + late + "\"]", "seed-b", "seed-e");
            assertLabels(column, "notIn: [\"" + early + "\", \"" + late + "\"]", "seed-a", "seed-c", "seed-d");
            assertLabels(column, "isNull: true", "seed-n");
            assertLabels(column, "isNotNull: true", "seed-a", "seed-b", "seed-c", "seed-d", "seed-e");
        }
    }

    @Test
    void filtersTimeAndTimetzByAVariable() throws Exception {
        graphql("query ($v: String) { publicSlots(where: { label: { startsWith: \"seed\" }, closes: { gt: $v } }) { label } }",
                Map.of("v", "15:00:00+00"))
                .expect(jsonPath("$.errors").doesNotExist())
                .expect(jsonPath("$.data.publicSlots[*].label", containsInAnyOrder("seed-d", "seed-e")));
    }

    // === Filters over REST ===

    @Test
    void restFiltersTimeAndTimetzByEveryOfferedOperator() throws Exception {
        for (String column : List.of("opens", "closes")) {
            assertRest(column + "=eq.12:00:00", "seed-c");
            assertRest(column + "=neq.12:00:00", "seed-a", "seed-b", "seed-d", "seed-e");
            assertRest(column + "=gt.12:00:00", "seed-d", "seed-e");
            assertRest(column + "=gte.12:00:00", "seed-c", "seed-d", "seed-e");
            assertRest(column + "=lt.12:00:00", "seed-a", "seed-b");
            assertRest(column + "=lte.12:00:00", "seed-a", "seed-b", "seed-c");
            assertRest(column + "=in.(09:30:00,18:00:00)", "seed-b", "seed-e");
            assertRest(column + "=is.null", "seed-n");
            assertRest(column + "=not.is.null", "seed-a", "seed-b", "seed-c", "seed-d", "seed-e");
        }
    }

    // === Unreadable values ===

    @Test
    void invalidTimeAnswersInvalidValue() throws Exception {
        for (String column : List.of("opens", "closes")) {
            graphql("{ publicSlots(where: { " + column + ": { eq: \"25:99\" } }) { label } }", Map.of())
                    .expect(jsonPath("$.errors[0].extensions.code").value("invalid_value"));
            http.get(REST + "?" + column + "=eq.25:99")
                    .expect(status().isBadRequest())
                    .expect(jsonPath("$.code").value("invalid_value"));
        }
        graphql("mutation { createPublicSlots(input: { label: \"bad-time\", opens: \"25:99\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors[0].extensions.code").value("invalid_value"));
        assertThat(count("bad-time")).isZero();
    }

    // === Writes ===

    @Test
    void insertsTimeAndTimetz() throws Exception {
        graphql("mutation { createPublicSlots(input: { label: \"w-insert\", opens: \"10:15:00\","
                + " closes: \"10:15:00+00\", precise: \"10:15:00.123\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(stored("w-insert")).containsExactly("10:15:00", "10:15:00+00", "10:15:00.123");

        graphql("mutation ($o: String, $c: String) { createPublicSlots(input: { label: \"w-var\", opens: $o,"
                + " closes: $c }) { id } }", Map.of("o", "11:00:00", "c", "11:00:00+00"))
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(stored("w-var")).containsExactly("11:00:00", "11:00:00+00", null);

        http.post(REST, "{\"label\":\"w-rest\",\"opens\":\"13:00:00\",\"closes\":\"13:00:00+00\"}",
                "Content-Type", "application/json").expect(status().isCreated());
        assertThat(stored("w-rest")).containsExactly("13:00:00", "13:00:00+00", null);
    }

    @Test
    void bulkInsertsTimeAndTimetz() throws Exception {
        graphql("mutation { createManyPublicSlots(inputs: [{ label: \"w-bulk-1\", opens: \"01:00:00\","
                + " closes: \"01:00:00+00\" }, { label: \"w-bulk-2\", opens: \"02:00:00\","
                + " closes: \"02:00:00+00\" }]) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(stored("w-bulk-1")).containsExactly("01:00:00", "01:00:00+00", null);
        assertThat(stored("w-bulk-2")).containsExactly("02:00:00", "02:00:00+00", null);
    }

    @Test
    void updatesTimeAndTimetz() throws Exception {
        execute("INSERT INTO slots (label, opens, closes) VALUES ('w-update', '03:00:00', '03:00:00+00')");
        graphql("mutation { updatePublicSlots(where: { label: { eq: \"w-update\" } },"
                + " input: { opens: \"04:30:00\", closes: \"04:30:00+00\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(stored("w-update")).containsExactly("04:30:00", "04:30:00+00", null);
    }

    @Test
    void upsertsTimeAndTimetz() throws Exception {
        String upsert = "mutation { createPublicSlots(input: { label: \"w-upsert\", opens: \"%s\", closes: \"%s+00\" },"
                + " onConflict: { constraint: \"slots_label_key\", update_columns: [opens, closes] }) { id } }";
        graphql(upsert.formatted("05:00:00", "05:00:00"), Map.of()).expect(jsonPath("$.errors").doesNotExist());
        graphql(upsert.formatted("06:45:00", "06:45:00"), Map.of()).expect(jsonPath("$.errors").doesNotExist());
        assertThat(stored("w-upsert")).containsExactly("06:45:00", "06:45:00+00", null);
        assertThat(count("w-upsert")).isEqualTo(1);
    }

    @Test
    void nestedInsertWritesTimetz() throws Exception {
        graphql("mutation { createPublicSlots(input: { label: \"w-nested\", opens: \"07:00:00\","
                + " publicSlotEvents: { data: [{ at: \"07:30:00+00\" }, { at: \"08:30:00+00\" }] } })"
                + " { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(events("w-nested")).containsExactly("07:30:00+00", "08:30:00+00");
    }

    // === Cursor paging ===

    @Test
    void paginatesByCursorOrderedByTimetz() throws Exception {
        List<String> seen = new ArrayList<>();
        String after = null;
        for (int page = 0; page < 10; page++) {
            String args = "first: 2, orderBy: { closes: ASC }, where: { label: { startsWith: \"seed\" } }"
                    + (after == null ? "" : ", after: \"" + after + "\"");
            JsonNode connection = MAPPER.readTree(graphql("{ publicSlotsConnection(" + args + ") { edges { node { label } }"
                    + " pageInfo { hasNextPage endCursor } } }", Map.of()).body())
                    .path("data").path("publicSlotsConnection");
            connection.path("edges").forEach(edge -> seen.add(edge.path("node").path("label").asText()));
            if (!connection.path("pageInfo").path("hasNextPage").asBoolean()) break;
            after = connection.path("pageInfo").path("endCursor").asText();
        }
        assertThat(seen).containsExactly("seed-a", "seed-b", "seed-c", "seed-d", "seed-e", "seed-n");
    }

    // === Money ===

    @Test
    void writesMoneyByInsertUpdateAndBulk() throws Exception {
        graphql("mutation { createPublicSlots(input: { label: \"m-insert\", cost: \"12.50\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-insert")).isEqualTo("12.50");

        graphql("mutation { createManyPublicSlots(inputs: [{ label: \"m-bulk-1\", cost: \"1.25\" },"
                + " { label: \"m-bulk-2\", cost: \"2.75\" }]) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-bulk-1")).isEqualTo("1.25");
        assertThat(cost("m-bulk-2")).isEqualTo("2.75");

        graphql("mutation { updatePublicSlots(where: { label: { eq: \"m-insert\" } }, input: { cost: \"20.00\" })"
                + " { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-insert")).isEqualTo("20.00");

        graphql("mutation { updatePublicSlots(where: { label: { startsWith: \"m-bulk\" } }, input: { cost: \"3.00\" })"
                + " { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-bulk-1")).isEqualTo("3.00");
        assertThat(cost("m-bulk-2")).isEqualTo("3.00");
    }

    @Test
    void storesNegativeAndThousandsSeparatedMoney() throws Exception {
        graphql("mutation { createPublicSlots(input: { label: \"m-negative\", cost: \"-5.25\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-negative")).isEqualTo("-5.25");
        graphql("mutation { createPublicSlots(input: { label: \"m-thousands\", cost: \"1,234.56\" }) { id } }",
                Map.of())
                .expect(jsonPath("$.errors").doesNotExist());
        assertThat(cost("m-thousands")).isEqualTo("1234.56");
    }

    @Test
    void unreadableMoneyAnswersInvalidValue() throws Exception {
        graphql("mutation { createPublicSlots(input: { label: \"m-bad\", cost: \"abc\" }) { id } }", Map.of())
                .expect(jsonPath("$.errors[0].extensions.code").value("invalid_value"));
        graphql("mutation { updatePublicSlots(where: { label: { eq: \"seed-a\" } }, input: { cost: \"abc\" }) { id } }",
                Map.of())
                .expect(jsonPath("$.errors[0].extensions.code").value("invalid_value"));
        assertThat(count("m-bad")).isZero();
    }

    @Test
    void filtersMoneyByEqualityAndOrder() throws Exception {
        execute("INSERT INTO slots (label, cost) VALUES ('mf-1', 1.00), ('mf-2', 2.00), ('mf-3', 3.00)");
        for (String[] probe : new String[][] {{"eq: \"2.00\"", "mf-2"}, {"gt: \"2.00\"", "mf-3"},
                {"lt: \"2.00\"", "mf-1"}, {"in: [\"1.00\", \"3.00\"]", "mf-1", "mf-3"}}) {
            String[] expected = java.util.Arrays.copyOfRange(probe, 1, probe.length);
            graphql("{ publicSlots(where: { label: { startsWith: \"mf-\" }, cost: { " + probe[0]
                    + " } }) { label } }", Map.of())
                    .expect(jsonPath("$.errors").doesNotExist())
                    .expect(jsonPath("$.data.publicSlots[*].label", containsInAnyOrder((Object[]) expected)));
        }
    }

    // === Helpers ===

    private void assertLabels(String column, String operator, String... labels) throws Exception {
        graphql("{ publicSlots(where: { label: { startsWith: \"seed\" }, " + column + ": { " + operator
                + " } }, orderBy: { id: ASC }) { label } }", Map.of())
                .expect(jsonPath("$.errors").doesNotExist())
                .expect(jsonPath("$.data.publicSlots[*].label", containsInAnyOrder((Object[]) labels)));
    }

    private void assertRest(String filter, String... labels) throws Exception {
        http.get(REST + "?select=label&label=like.seed*&" + filter.replace("+", "%2B"))
                .expect(status().isOk())
                .expect(jsonPath("$.data[*].label", containsInAnyOrder((Object[]) labels)));
    }

    private HttpAnswer graphql(String query, Map<String, Object> variables) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("query", query);
        body.put("variables", new LinkedHashMap<>(variables));
        return http.post(GRAPHQL, MAPPER.writeValueAsString(body), "Content-Type", "application/json")
                .expect(status().isOk());
    }

    private static Connection open() throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static void execute(String sql) throws Exception {
        try (Connection connection = open(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** opens, closes and precise of the row, as text. */
    private static List<String> stored(String label) throws Exception {
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT opens::text, closes::text, precise::text FROM slots WHERE label = ?")) {
            statement.setString(1, label);
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).as("row " + label).isTrue();
                List<String> values = new ArrayList<>();
                for (int i = 1; i <= 3; i++) values.add(result.getString(i));
                return values;
            }
        }
    }

    private static String cost(String label) throws Exception {
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT cost::numeric::text FROM slots WHERE label = ?")) {
            statement.setString(1, label);
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).as("row " + label).isTrue();
                return result.getString(1);
            }
        }
    }

    private static List<String> events(String label) throws Exception {
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT e.at::text FROM slot_events e JOIN slots s ON s.id = e.slot_id WHERE s.label = ? ORDER BY e.at")) {
            statement.setString(1, label);
            try (ResultSet result = statement.executeQuery()) {
                List<String> values = new ArrayList<>();
                while (result.next()) values.add(result.getString(1));
                return values;
            }
        }
    }

    private static int count(String label) throws Exception {
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement("SELECT count(*) FROM slots WHERE label = ?")) {
            statement.setString(1, label);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }
}
