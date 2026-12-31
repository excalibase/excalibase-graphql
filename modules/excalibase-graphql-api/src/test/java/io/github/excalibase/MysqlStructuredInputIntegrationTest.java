package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link StructuredInputContract} on MySQL. */
class MysqlStructuredInputIntegrationTest extends StructuredInputContract {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.mysql(database, "test-proj");
    }

    @Override
    JdbcTemplate open() {
        return new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()));
    }

    @Override
    void createWorks() {
        jdbc.execute("CREATE TABLE works (id INT PRIMARY KEY, j JSON)");
    }

    /** MySQL has no list of its types to read. */
    @Override
    List<String> plainTypes() {
        return List.of("TINYINT", "BOOLEAN", "SMALLINT", "MEDIUMINT", "INT", "BIGINT", "BIGINT UNSIGNED", "DECIMAL(10,2)", "FLOAT", "DOUBLE",
                "BIT(8)", "DATE", "TIME", "DATETIME", "TIMESTAMP NULL", "YEAR", "CHAR(40)", "VARCHAR(40)", "TINYTEXT", "TEXT", "MEDIUMTEXT",
                "LONGTEXT", "BINARY(40)", "VARBINARY(400)", "TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB", "ENUM('a','b')", "SET('a','b')");
    }

    @Override
    String create(String table) {
        return "createTest" + Character.toUpperCase(table.charAt(0)) + table.substring(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\": 1}", "[1, 2]", "{}", "[]"})
    void whatWorksKeepsWorking(String value) {
        jdbc.update("DELETE FROM works");
        var rest = http.send("POST", REST + "works", "{\"id\":1,\"j\":" + value + "}", "Content-Type", "application/json");
        var graphql = variable("works", "j", json(value));

        assertThat(rest.status()).as(rest.body()).isEqualTo(201);
        assertThat(graphql.json().has("errors")).as(graphql.body()).isFalse();
        assertThat(jdbc.queryForList("SELECT CAST(j AS CHAR) FROM works", String.class)).containsExactly(value, value);
    }

    @Test
    void anUpdateAndACreateManyRefuseItToo() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS box (id INT PRIMARY KEY, t TEXT)");
        jdbc.update("DELETE FROM box");
        jdbc.update("INSERT INTO box (id, t) VALUES (1, 'old')");
        schemas.reloadIfSchemaChanged();
        for (Object value : List.of(Map.of("a", 1), List.of("a"))) {
            for (String mutation : List.of("updateTestBox(where: { id: { eq: 1 } }, input: { t: $v }) { id }",
                    "createManyTestBox(inputs: [{ id: 2, t: \"ok\" }, { id: 3, t: $v }]) { id }")) {
                var answer = http.postJson(GRAPHQL, Map.of("query", "mutation($v: JSON) { " + mutation + " }",
                        "variables", Map.of("v", value)));
                assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).contains("column 't'");
            }
        }
        assertThat(jdbc.queryForList("SELECT CONCAT(id, ':', t) FROM box", String.class)).containsExactly("1:old");
    }
}
