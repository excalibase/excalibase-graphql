package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A write is judged by what it reaches: through a view, the tables the view reads; on a table with a trigger, the
 * tables the trigger names. Harmless views and triggers beside tables without transactions, in this database and in
 * another one, still try and cap. The tables are read back through JDBC after each request.
 */
class MysqlNoUndoReachIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-reach";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withUsername("root")
            .withInitScript("init-mysql-no-undo-reach.sql")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(512L * 1024 * 1024));

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.singleDatabase(mysql, "mysql", PROJECT);
        properties.put("spring.datasource.driver-class-name", mysql.getDriverClassName());
        properties.put("app.cache.schema-poll-seconds", "0");
        return properties;
    }

    @Test
    void aWriteThroughAViewOrATriggerIsJudgedByWhatItReaches() {
        Map<String, String> reaches = Map.of("isam_view", "isam_base", "isam_view_view", "isam_base",
                "logged", "audit", "pay", "other.cash$");
        reaches.forEach((written, reached) -> {
            refused(rest("POST", written, "tx=rollback", "{\"id\":1,\"label\":\"tried\"}"), reached);
            refused(rest("PATCH", written + "?id=gt.0", "max-affected=1", "{\"label\":\"b\"}"), reached);
        });
        assertThat(rows("isam_base")).isZero();
        assertThat(rows("logged")).isZero();
        assertThat(rows("audit")).isZero();
        assertThat(rows("pay")).isZero();
        assertThat(rows("other.cash$")).isZero();
    }

    @Test
    void aHarmlessTriggerAndViewStillWriteBesideAMemoryTable() {
        for (String written : List.of("inno_view", "stamped", "note", "ping", "pong", "login", "till")) {
            HttpAnswer tried = rest("POST", written, "tx=rollback", "{\"id\":1,\"label\":\"tried\"}");
            assertThat(tried.status()).as(written + " " + tried.body()).isEqualTo(201);
            assertThat(rows(written)).as(written).isZero();

            database().update("INSERT INTO " + written + " (id, label) VALUES (2, 'a')");
            HttpAnswer capped = rest("PATCH", written + "?id=eq.2", "max-affected=1", "{\"label\":\"b\"}");
            assertThat(capped.status()).as(written + " " + capped.body()).isEqualTo(200);
            assertThat(database().queryForObject("SELECT label FROM " + written + " WHERE id = 2", String.class))
                    .as(written).isEqualTo("b");
            database().update("DELETE FROM " + written);
        }
        assertThat(rows("audit_ok")).isEqualTo(1);
        assertThat(rows("other.cash")).isEqualTo(1);
    }

    /** A 400 that names the table and InnoDB. */
    private static void refused(HttpAnswer answer, String name) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains(name).contains("InnoDB");
    }

    private HttpAnswer rest(String method, String path, String prefer, String body) {
        // The second database is listed first, so the written one is named.
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Prefer", prefer,
                "Content-Profile", mysql.getDatabaseName(), "Content-Type", "application/json");
    }

    private static int rows(String table) {
        return database().queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(),
                mysql.getPassword()));
    }
}
