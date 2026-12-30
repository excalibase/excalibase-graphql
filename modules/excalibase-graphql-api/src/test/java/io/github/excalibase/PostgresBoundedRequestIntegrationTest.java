package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

class PostgresBoundedRequestIntegrationTest extends BoundedRequestContract {

    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine");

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
        return EngineProperties.postgres(database, PROJECT);
    }

    @Override
    String rootField() {
        return "publicBounded";
    }

    @Override
    String typeName() {
        return "PublicBounded";
    }
}
