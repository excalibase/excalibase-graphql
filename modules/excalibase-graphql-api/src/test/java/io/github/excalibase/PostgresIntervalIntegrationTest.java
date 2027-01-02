package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Interval columns on Postgres: a String in the GraphQL document, and filtered on views that give them a precision. */
class PostgresIntervalIntegrationTest extends EngineIntegrationTest {

    static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String GRAPHQL = "/test-proj/graphql";
    private static final String REST = "/test-proj/api/v1/";

    @Override
    public Map<String, String> getProperties() {
        DB.start();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t (id INT PRIMARY KEY, label TEXT, n INT, dur INTERVAL, durs INTERVAL[])");
            statement.execute("INSERT INTO t VALUES (1,'a',1,'1 day 02:00',ARRAY['1 day']::interval[]),"
                    + "(2,'b',2,'15 minutes',NULL),(3,'c',3,NULL,NULL)");
            statement.execute("CREATE MATERIALIZED VIEW mv AS SELECT id, dur::interval(3) AS dur3, "
                    + "dur::interval day to second(2) AS dur4, ARRAY[dur]::interval(3)[] AS durs3 FROM t");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return EngineProperties.postgres(DB, "test-proj");
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    }

    private List<Integer> rest(String filter) {
        return ids(http.get(REST + "t?" + filter + "&select=id&order=id.asc"));
    }

    private static List<Integer> ids(HttpAnswer answer) {
        assertThat(answer.status()).as(String.valueOf(answer.body())).isEqualTo(200);
        return ids(answer.json().get("data"));
    }

    private static List<Integer> ids(JsonNode rows) {
        List<Integer> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.get("id").asInt()));
        return ids;
    }

    private JsonNode graphql(String query) {
        HttpAnswer answer = http.postJson(GRAPHQL, Map.of("query", query));
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.json().get("errors")).as(String.valueOf(answer.body())).isNull();
        return answer.json().get("data");
    }

    private Map<String, String> typeNames(String type, String fields) {
        Map<String, String> names = new java.util.HashMap<>();
        graphql("{ __type(name: \"" + type + "\") { " + fields + " { name type { name ofType { name } } } } }")
                .get("__type").get(fields).forEach(field -> {
                    JsonNode name = field.path("type").path("name");
                    if (!name.isTextual()) {
                        name = field.path("type").path("ofType").path("name");
                    }
                    names.put(field.get("name").asText(), name.asText());
                });
        return names;
    }

    @Test
    void intervalIsTextInTheDocument() {
        assertThat(typeNames("PublicT", "fields")).containsEntry("dur", "String").containsEntry("n", "Int");
        assertThat(typeNames("PublicTCreateInput", "inputFields")).containsEntry("dur", "String");
        assertThat(typeNames("PublicTUpdateInput", "inputFields")).containsEntry("dur", "String");
        assertThat(typeNames("PublicTWhereInput", "inputFields")).containsEntry("durs", "StringArrayFilterInput");
        assertThat(typeNames("PublicMv", "fields")).containsEntry("dur3", "String").containsEntry("dur4", "String");
    }

    @Test
    void viewIntervalWithPrecisionIsFiltered() {
        assertThat(ids(graphql("{ publicMv(where: {dur3: {eq: \"15 minutes\"}}) { id } }").get("publicMv")))
                .containsExactly(2);
        assertThat(ids(graphql("{ publicMv(where: {dur3: {gt: \"15 minutes\"}}) { id } }").get("publicMv")))
                .containsExactly(1);
        assertThat(ids(graphql("{ publicMv(where: {dur4: {in: [\"15 minutes\"]}}) { id } }").get("publicMv")))
                .containsExactly(2);
        assertThat(ids(graphql("{ publicMv(where: {durs3: {contains: [\"15 minutes\"]}}) { id } }").get("publicMv")))
                .containsExactly(2);
        assertThat(ids(http.get(REST + "mv?dur3=eq.15%20minutes&select=id"))).containsExactly(2);
        assertThat(ids(http.get(REST + "mv?dur4=gt.1%20day&select=id"))).containsExactly(1);
    }

    @Test
    void normalColumnsBesideStayReadable() {
        JsonNode row = graphql("{ publicT(where: {n: {eq: 1}}) { id n label dur } }").get("publicT").get(0);
        assertThat(row.get("n").asInt()).isEqualTo(1);
        assertThat(row.get("label").asText()).isEqualTo("a");
        assertThat(row.get("dur").asText()).isEqualTo("1 day 02:00:00");
        assertThat(rest("n=gte.2&label=neq.c")).containsExactly(2);
    }

    @Test
    void textThatIsNoIntervalIsRefusedOnAView() {
        for (String column : List.of("dur3", "dur4")) {
            for (String text : List.of("soon", "", "%20", "9".repeat(5000))) {
                HttpAnswer answer = http.get(REST + "mv?" + column + "=neq." + text + "&select=id");
                assertThat(answer.status()).as("%s with %s", column, text).isEqualTo(400);
                assertThat(answer.json().get("code").asText()).isEqualTo("invalid_value");
            }
        }
    }
}
