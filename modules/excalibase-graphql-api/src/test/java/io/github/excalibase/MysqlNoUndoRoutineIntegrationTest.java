package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A trigger that calls one of the database's routines: what the routine writes cannot be seen, so the table counts as
 * one without transactions while the server holds such a table, and as an ordinary one while it holds none. MySQL's
 * own tables never count. Each test leaves the server as it found it, so their order does not matter.
 */
class MysqlNoUndoRoutineIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-routine";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withUsername("root")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(512L * 1024 * 1024));

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.singleDatabase(mysql, "mysql", PROJECT);
        properties.put("spring.datasource.driver-class-name", mysql.getDriverClassName());
        properties.put("app.cache.schema-poll-seconds", "0");
        JdbcTemplate database = database();
        database.execute("CREATE TABLE tally (id INT PRIMARY KEY, n INT NOT NULL) ENGINE = InnoDB");
        database.execute("INSERT INTO tally VALUES (1, 0)");
        database.execute("CREATE PROCEDURE bump() UPDATE tally SET n = n + 1 WHERE id = 1");
        database.execute("CREATE TABLE counted (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB");
        database.execute("CREATE TRIGGER counted_bump AFTER INSERT ON counted FOR EACH ROW CALL bump()");
        return properties;
    }

    @BeforeAll
    void noTableWithoutTransactions() {
        assertThat(database().queryForObject("SELECT count(*) FROM information_schema.tables t"
                + " JOIN information_schema.engines e ON e.engine = t.engine WHERE e.transactions <> 'YES'"
                + " AND t.table_schema NOT IN ('information_schema', 'performance_schema', 'mysql', 'sys')",
                Integer.class)).isZero();
    }

    @Test
    void aTriggerCallingARoutineStillWritesWhenNoTableCannotUndo() {
        HttpAnswer tried = rest("{\"id\":1,\"label\":\"tried\"}");
        assertThat(tried.status()).as(tried.body()).isEqualTo(201);
        assertThat(database().queryForObject("SELECT count(*) FROM counted", Integer.class)).isZero();
        assertThat(database().queryForObject("SELECT n FROM tally", Integer.class)).isZero();
    }

    @Test
    void aTriggerCallingARoutineIsRefusedBesideAMemoryTable() {
        database().execute("CREATE TABLE sess (id INT PRIMARY KEY) ENGINE = MEMORY");
        try {
            HttpAnswer tried = rest("{\"id\":2,\"label\":\"tried\"}");
            assertThat(tried.status()).as(tried.body()).isEqualTo(400);
            assertThat(tried.body()).contains("counted").contains("InnoDB");
            assertThat(database().queryForObject("SELECT count(*) FROM counted", Integer.class)).isZero();
        } finally {
            database().execute("DROP TABLE sess");
        }
    }

    private HttpAnswer rest(String body) {
        return http.send("POST", "/" + PROJECT + "/api/v1/counted", body, "Prefer", "tx=rollback",
                "Content-Type", "application/json");
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(),
                mysql.getPassword()));
    }
}
