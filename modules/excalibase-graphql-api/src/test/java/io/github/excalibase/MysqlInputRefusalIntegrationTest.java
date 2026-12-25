package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link InputRefusalContract} on Mysql. */
class MysqlInputRefusalIntegrationTest extends InputRefusalContract {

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
    String field() {
        return "testInputRows";
    }

    @ParameterizedTest
    @ValueSource(strings = {"id=eq.4294967298", "id=gt.3000000000", "small=eq.40000"})
    @DisplayName("MySQL compares past the column's range itself: no rows, no error")
    void filterOutOfRangeMatchesNothing(String filter) {
        var answer = http.get(REST + "input_rows?" + filter);

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.json().get("data")).isEmpty();
    }
}
