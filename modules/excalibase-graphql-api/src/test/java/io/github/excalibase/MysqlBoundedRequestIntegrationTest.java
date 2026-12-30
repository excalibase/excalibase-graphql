package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

class MysqlBoundedRequestIntegrationTest extends BoundedRequestContract {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    @Override
    public Map<String, String> getProperties() {
        database.start();
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE bounded (id integer PRIMARY KEY, name varchar(20))");
            statement.execute("INSERT INTO bounded VALUES (1, 'seeded')");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return EngineProperties.mysql(database, PROJECT);
    }

    @Override
    String rootField() {
        return "testBounded";
    }

    @Override
    String typeName() {
        return "TestBounded";
    }
}
