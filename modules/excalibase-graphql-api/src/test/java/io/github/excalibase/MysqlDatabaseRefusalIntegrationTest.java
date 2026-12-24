package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.testcontainers.containers.MySQLContainer;

/** {@link DatabaseRefusalContract} on MySQL. */
class MysqlDatabaseRefusalIntegrationTest extends DatabaseRefusalContract {

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Override
    public Map<String, String> getProperties() {
        return withoutPoll(EngineProperties.mysql(mysql, "test-proj"));
    }

    @Override
    void execute(String sql) {
        executeAs(mysql.getUsername(), sql);
    }

    private void executeAs(String user, String sql) {
        try (Connection connection = DriverManager.getConnection(mysql.getJdbcUrl(), user,
                mysql.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(sql, failure);
        }
    }

    @Override
    String unknownColumnCode() {
        return "1054";
    }

    @Override
    String unknownTableCode() {
        return "1146";
    }

    @Override
    String badSearchCode() {
        return "1064";
    }

    @Override
    String badSearch() {
        return "%2B-";
    }

    @Override
    String schemaField(String type) {
        return "test" + type;
    }

    @Override
    void createAuditTrigger(String table, String audit) {
        // With the binary log on, only root may create a trigger.
        executeAs("root", "CREATE TRIGGER " + table + "_audit AFTER INSERT ON " + table
                + " FOR EACH ROW INSERT INTO " + audit + " VALUES (NEW.id)");
    }

    @Override
    void dropForeignKey(String table, String constraint) {
        execute("ALTER TABLE " + table + " DROP FOREIGN KEY " + constraint);
    }

    @Override
    void createSearchableTable(String table) {
        execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, label VARCHAR(80), FULLTEXT KEY (label))");
    }
}
