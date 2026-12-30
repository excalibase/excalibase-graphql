package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.testcontainers.containers.MySQLContainer;

/** {@link NamedOperationContract} on Mysql. */
class MysqlNamedOperationIntegrationTest extends NamedOperationContract {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.mysql(database, "test-proj");
    }

    @Override
    void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(sql, failure);
        }
    }

    @Override
    String type() {
        return "TestNamedRows";
    }
}
