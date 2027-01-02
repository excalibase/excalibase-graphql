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
 * A database user without the TRIGGER right: MySQL does not tell it that a table has triggers. While the server holds a
 * table without transactions, a trial or a cap is refused, because what a hidden trigger writes there would stay.
 */
class MysqlNoTriggerRightIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-no-trigger-right";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4").withUsername("root");

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        for (String statement : List.of("CREATE TABLE isam (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = MyISAM",
                "CREATE TABLE plain (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB",
                "CREATE VIEW isam_view AS SELECT id, label FROM isam",
                "INSERT INTO isam VALUES (1, 'a'), (2, 'b')",
                "CREATE USER writer@'%' IDENTIFIED BY 'writer'",
                "GRANT SELECT, INSERT, UPDATE, DELETE ON " + mysql.getDatabaseName() + ".* TO writer@'%'")) {
            database().execute(statement);
        }
        Map<String, String> properties = EngineProperties.singleDatabase(mysql, "mysql", PROJECT);
        properties.put("spring.datasource.driver-class-name", mysql.getDriverClassName());
        properties.put("spring.datasource.username", "writer");
        properties.put("spring.datasource.password", "writer");
        return properties;
    }

    /** The trigger is hidden from the writer, and what it deletes from the MyISAM table would not come back. */
    @Test
    void aTableWhoseTriggersTheUserCannotSeeIsRefusedAndNothingIsLost() {
        database().execute("INSERT INTO plain VALUES (1, 'p'), (2, 'q')");
        database().execute("CREATE TRIGGER gone AFTER DELETE ON plain FOR EACH ROW DELETE FROM isam WHERE id = OLD.id");
        for (String prefer : List.of("tx=rollback", "max-affected=1")) {
            HttpAnswer deleted = send("DELETE", "plain?id=gt.0", prefer, null);
            assertThat(labels("isam")).as(deleted.status() + deleted.body()).containsExactlyInAnyOrder("a", "b");
            assertThat(deleted.status()).as(deleted.body()).isEqualTo(400);
            assertThat(deleted.body()).contains("TRIGGER");
        }
        assertThat(labels("plain")).containsExactlyInAnyOrder("p", "q");
        assertThat(send("PATCH", "plain?id=eq.1", "return=minimal", "{\"label\":\"x\"}").status()).isLessThan(300);
    }

    /** With every table on InnoDB nothing a hidden trigger writes could stay, so the same user is served as before. */
    @Test
    void whereEveryTableCanUndoTheSameUserIsTriedAsBefore() {
        database().execute("ALTER TABLE isam ENGINE = InnoDB");
        try {
            HttpAnswer tried = send("POST", "plain", "tx=rollback", "{\"id\":7,\"label\":\"t\"}");
            assertThat(tried.status()).as(tried.body()).isEqualTo(201);
            assertThat(labels("plain")).doesNotContain("t");
        } finally {
            database().execute("ALTER TABLE isam ENGINE = MyISAM");
        }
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
