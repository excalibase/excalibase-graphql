package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An engine login without UPDATE may not lock rows before it deletes them, so its deletes are written another way.
 * Those too never reach a row of a foreign table outside their condition.
 */
class ForeignTableDeleteWithoutLockIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-fdw-unlocked";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-foreign-writes.sql");

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        database().execute("CREATE ROLE \"delete-app\" LOGIN PASSWORD 'delete-app'");
        database().execute("CREATE USER MAPPING FOR \"delete-app\" SERVER far_server OPTIONS (user 'test', password_required 'false')");
        database().execute("GRANT USAGE ON SCHEMA near TO \"delete-app\"");
        database().execute("GRANT SELECT, DELETE ON near.ev, near.plain TO \"delete-app\"");
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        properties.put("app.schemas", "near");
        properties.replaceAll((name, value) -> name.endsWith("datasource.username") || name.endsWith("datasource.password")
                || name.endsWith("default.username") || name.endsWith("default.password") ? "delete-app" : value);
        return properties;
    }

    @BeforeEach
    void rows() {
        for (String table : new String[] {"far.ev", "far.plain"}) {
            database().execute("TRUNCATE " + table);
            database().execute("INSERT INTO " + table + " (id, region, note) VALUES (1,'a','old'),(2,'b','old'),(3,'c','old')");
        }
    }

    @Test
    void aDeleteWithoutALockIsHeldToTheFilter() {
        for (String words : new String[] {
                "mutation { deleteFromNearEvCollection(filter: {id: {eq: 1}}, atMost: 1) { id } }",
                "mutation { deleteNearEv(where: {id: {eq: 1}, kind: {eq: open}}) { id } }"}) {
            HttpAnswer answer = graphql(words);
            assertThat(ids("far.ev")).as(answer.status() + " " + answer.body()).isEqualTo("1 2 3");
            assertThat(answer.status()).as(answer.body()).isEqualTo(400);
            assertThat(answer.body()).contains("foreign table");
        }
        HttpAnswer plain = graphql("mutation { deleteFromNearPlainCollection(filter: {id: {eq: 1}}, atMost: 1) { id } }");
        assertThat(plain.body()).doesNotContain("errors");
        assertThat(ids("far.plain")).isEqualTo("2 3");
    }

    private HttpAnswer graphql(String query) {
        return http.postJson("/" + PROJECT + "/graphql", Map.of("query", query));
    }

    private static String ids(String table) {
        return database().queryForObject("SELECT string_agg(id::text, ' ' ORDER BY id) FROM " + table, String.class);
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
