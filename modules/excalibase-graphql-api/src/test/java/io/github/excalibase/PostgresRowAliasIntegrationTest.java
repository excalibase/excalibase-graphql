package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A REST list on Postgres answers whole rows as JSON. A column named like the row's alias, a row whose every value is
 * empty, a generated column and a dropped column each answer their rows, with the keys in the table's order, on a
 * plain list and on a {@code first} page.
 */
class PostgresRowAliasIntegrationTest extends EngineIntegrationTest {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String REST = "/test-proj/api/v1/";

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(postgres, "test-proj");
        run("CREATE TABLE named (id INT PRIMARY KEY, c INT, label TEXT)",
                "INSERT INTO named VALUES (1, 5, 'a'), (2, NULL, 'b')",
                "CREATE VIEW named_view AS SELECT c, label FROM named",
                "CREATE TABLE empty_row (a INT, b TEXT)",
                "INSERT INTO empty_row VALUES (NULL, NULL)",
                "CREATE TABLE gen_cols (id INT PRIMARY KEY, a INT, doubled INT GENERATED ALWAYS AS (a * 2) STORED)",
                "INSERT INTO gen_cols (id, a) VALUES (1, 4)",
                "CREATE TABLE dropped (id INT PRIMARY KEY, gone TEXT, kept TEXT)",
                "ALTER TABLE dropped DROP COLUMN gone",
                "INSERT INTO dropped VALUES (1, 'k')",
                "CREATE TABLE written (id INT PRIMARY KEY, \"out\" INT)");
        return properties;
    }

    private static void run(String... statements) {
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void aColumnNamedLikeTheRowAlias_answersItsRows() {
        assertRows("named?order=id.asc", "[{\"id\":1,\"c\":5,\"label\":\"a\"},{\"id\":2,\"c\":null,\"label\":\"b\"}]",
                List.of("id", "c", "label"));
        assertRows("named?first=1&order=id.asc", "[{\"id\":1,\"c\":5,\"label\":\"a\"}]", List.of("id", "c", "label"));
        assertRows("named_view?order=label.asc", "[{\"c\":5,\"label\":\"a\"},{\"c\":null,\"label\":\"b\"}]",
                List.of("c", "label"));
        assertRows("named_view?first=1&order=label.asc", "[{\"c\":5,\"label\":\"a\"}]", List.of("c", "label"));
    }

    @Test
    void aRowWhoseEveryValueIsEmpty_answersItsEmptyValues() {
        assertRows("empty_row", "[{\"a\":null,\"b\":null}]", List.of("a", "b"));
        assertRows("empty_row?first=1", "[{\"a\":null,\"b\":null}]", List.of("a", "b"));
    }

    @Test
    void aGeneratedColumn_answersItsValue() {
        assertRows("gen_cols", "[{\"id\":1,\"a\":4,\"doubled\":8}]", List.of("id", "a", "doubled"));
        assertRows("gen_cols?first=1", "[{\"id\":1,\"a\":4,\"doubled\":8}]", List.of("id", "a", "doubled"));
    }

    @Test
    void aDroppedColumn_isNotAnswered() {
        assertRows("dropped", "[{\"id\":1,\"kept\":\"k\"}]", List.of("id", "kept"));
        assertRows("dropped?first=1", "[{\"id\":1,\"kept\":\"k\"}]", List.of("id", "kept"));
    }

    @Test
    void aWrittenRowWithAColumnNamedLikeTheRowAlias_isAnsweredWhole() {
        HttpAnswer written = http.postJson(REST + "written", Map.of("id", 1, "out", 7), "Prefer", "return=representation");
        assertThat(written.status()).as(written.body()).isEqualTo(201);
        JsonNode data = written.json().get("data");
        assertThat((data.isArray() ? data.get(0) : data).toString()).as(written.body()).isEqualTo("{\"id\":1,\"out\":7}");
        assertRows("written", "[{\"id\":1,\"out\":7}]", List.of("id", "out"));
    }

    private void assertRows(String path, String rows, List<String> keys) {
        HttpAnswer answer = http.get(REST + path);
        assertThat(answer.status()).as(path + " " + answer.body()).isEqualTo(200);
        JsonNode data = answer.json().get("data");
        assertThat(data.toString()).as(path).isEqualTo(rows);
        for (JsonNode row : data) {
            List<String> names = new ArrayList<>();
            row.fieldNames().forEachRemaining(names::add);
            assertThat(names).as(path).isEqualTo(keys);
        }
    }
}
