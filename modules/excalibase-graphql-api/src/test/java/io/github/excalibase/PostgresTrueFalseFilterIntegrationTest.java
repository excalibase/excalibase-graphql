package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.PostgreSQLContainer;

/** {@link TrueFalseFilterContract} on Postgres. */
class PostgresTrueFalseFilterIntegrationTest extends TrueFalseFilterContract {

    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(database, "test-proj");
        execute(TABLE.formatted("BOOLEAN"));
        return properties;
    }

    @Override
    String rest() {
        return "/test-proj/api/v1/flags";
    }

    @Override
    String graphqlPath() {
        return "/test-proj/graphql";
    }

    @Override
    String field() {
        return "publicFlags";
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
    List<String> rows() {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT id, note, CASE WHEN flag IS NULL THEN 'null' "
                     + "WHEN flag THEN 'true' ELSE 'false' END FROM flags ORDER BY id")) {
            List<String> rows = new ArrayList<>();
            while (result.next()) {
                rows.add(result.getString(1) + ":" + result.getString(2) + ":" + result.getString(3));
            }
            return rows;
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
