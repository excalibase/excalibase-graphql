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
import org.testcontainers.containers.MySQLContainer;

/** {@link TrueFalseFilterContract} on MySQL, whose true/false column is a tinyint(1). */
class MysqlTrueFalseFilterIntegrationTest extends TrueFalseFilterContract {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.mysql(database, "test-proj");
        execute(TABLE.formatted("TINYINT(1)"));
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
        return "testFlags";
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
                     + "WHEN flag = 1 THEN 'true' WHEN flag = 0 THEN 'false' ELSE CONCAT('other:', flag) END FROM flags ORDER BY id")) {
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
