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
 * A database user that may read and write but not look into views (no SHOW VIEW): MySQL does not tell it which tables
 * a view reads, so a trial or a cap through a view is refused, and the rows behind it are left.
 */
class MysqlNoUndoRightsIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-rights";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4").withUsername("root");

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        for (String statement : List.of("CREATE TABLE isam (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = MyISAM",
                "CREATE TABLE plain (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB",
                "CREATE VIEW isam_view AS SELECT id, label FROM isam",
                "INSERT INTO isam VALUES (1, 'a'), (2, 'b')",
                "CREATE USER writer@'%' IDENTIFIED BY 'writer'",
                "GRANT SELECT, INSERT, UPDATE, DELETE, TRIGGER ON " + mysql.getDatabaseName() + ".* TO writer@'%'")) {
            database().execute(statement);
        }
        Map<String, String> properties = EngineProperties.singleDatabase(mysql, "mysql", PROJECT);
        properties.put("spring.datasource.driver-class-name", mysql.getDriverClassName());
        properties.put("spring.datasource.username", "writer");
        properties.put("spring.datasource.password", "writer");
        return properties;
    }

    @Test
    void aViewTheUserCannotLookIntoIsRefusedAndItsRowsAreLeft() {
        for (String prefer : List.of("tx=rollback", "max-affected=1")) {
            HttpAnswer deleted = send("DELETE", "isam_view?id=gt.0", prefer, null);
            assertThat(deleted.status()).as(deleted.body()).isEqualTo(400);
            assertThat(deleted.body()).contains("isam_view", "SHOW VIEW");
            assertThat(send("PATCH", "isam_view?id=gt.0", prefer, "{\"label\":\"x\"}").status()).isEqualTo(400);
            assertThat(labels("isam")).containsExactlyInAnyOrder("a", "b");
        }
    }

    @Test
    void aTableTheUserSeesIsTriedAsBefore() {
        HttpAnswer tried = send("POST", "plain", "tx=rollback", "{\"id\":1,\"label\":\"t\"}");
        assertThat(tried.status()).as(tried.body()).isEqualTo(201);
        assertThat(labels("plain")).isEmpty();
    }

    private HttpAnswer send(String method, String path, String prefer, String body) {
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Prefer", prefer, "Content-Type", "application/json");
    }

    private static List<String> labels(String table) {
        return database().queryForList("SELECT label FROM " + table, String.class);
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()));
    }
}
