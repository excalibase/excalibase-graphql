package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link DatabaseRefusalContract} on Postgres. */
class PostgresDatabaseRefusalIntegrationTest extends DatabaseRefusalContract {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    public Map<String, String> getProperties() {
        return withoutPoll(EngineProperties.postgres(postgres, "test-proj"));
    }

    @Override
    void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(sql, failure);
        }
    }

    @Override
    String unknownColumnCode() {
        return "42703";
    }

    @Override
    String unknownTableCode() {
        return "42P01";
    }

    @Override
    String badSearchCode() {
        return "42601";
    }

    @Override
    String badSearch() {
        return "two%20words";
    }

    @Override
    String schemaField(String type) {
        return "public" + type;
    }

    @Override
    void createSearchableTable(String table) {
        execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, label TEXT)");
    }

    @Override
    void dropForeignKey(String table, String constraint) {
        execute("ALTER TABLE " + table + " DROP CONSTRAINT " + constraint);
    }

    @Override
    void createAuditTrigger(String table, String audit) {
        execute("CREATE FUNCTION " + table + "_audit() RETURNS trigger LANGUAGE plpgsql AS "
                + "'BEGIN INSERT INTO " + audit + " VALUES (NEW.id); RETURN NEW; END'");
        execute("CREATE TRIGGER " + table + "_audit AFTER INSERT ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION " + table + "_audit()");
    }

    @Test
    @DisplayName("an operator that does not fit the column names nothing missing: 500 as before")
    void noSuchOperator() {
        execute("CREATE TABLE refusal_operators (id INT PRIMARY KEY)");
        loadSchema();

        var answer = http.get("/test-proj/api/v1/refusal_operators?id=match.1");

        assertThat(answer.status()).as(answer.body()).isEqualTo(500);
    }
}
