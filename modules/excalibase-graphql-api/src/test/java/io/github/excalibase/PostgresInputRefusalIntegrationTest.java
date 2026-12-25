package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link InputRefusalContract} on Postgres. */
class PostgresInputRefusalIntegrationTest extends InputRefusalContract {

    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(database, "test-proj");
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
        return "publicInputRows";
    }

    @ParameterizedTest
    @ValueSource(strings = {"id=eq.4294967298", "id=neq.4294967298", "id=gt.3000000000", "id=gte.3000000000",
            "id=lt.3000000000", "id=lte.-3000000000", "id=in.(1,4294967298)", "id=isdistinct.4294967298",
            "small=eq.40000", "id=not.eq.4294967298"})
    @DisplayName("a number outside the column's integer range is a 400 naming the range")
    void filterOutOfRange(String filter) {
        var answer = http.get(REST + "input_rows?" + filter);

        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().get("code").asText()).isEqualTo("invalid_value");
        assertThat(answer.json().get("message").asText()).contains("out of range");
        assertThat(answer.json().get("column").asText()).as(answer.body())
                .isEqualTo(filter.substring(0, filter.indexOf('=')));
        assertNoInternals(answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id=eq.4294967298", "id=lt.3000000000"})
    void writeFilteredOutOfRange_changesNothing(String filter) {
        assertThat(http.delete(REST + "input_rows?" + filter).status()).isEqualTo(400);
        assertThat(http.patchJson(REST + "input_rows?" + filter, Map.of("name", "zz")).status()).isEqualTo(400);

        assertThat(rowCount()).isEqualTo(3);
        assertThat(http.get(REST + "input_rows?name=eq.zz").json().get("data")).isEmpty();
    }

    @Test
    void cursorOutOfRange_is400() {
        var answer = http.get(REST + "input_rows?first=2&order=id.asc&after=4294967298");

        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"small=eq.2", "small=in.(2)", "id=eq.2", "big=eq.2"})
    void filterInRangeStillMatches(String filter) {
        var answer = http.get(REST + "input_rows?" + filter);

        assertThat(answer.json().get("data")).as(answer.body()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "1.5", "\"2\""})
    void atMostThatIsNoIntegerIsRefused(String atMost) {
        var answer = http.graphql(GRAPHQL,
                "mutation { deletePublicInputRowsCollection"
                        + "(filter: { id: { gt: 0 } }, atMost: " + atMost + ") { affectedCount } }");

        assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).contains("atMost");
        assertThat(rowCount()).isEqualTo(3);
    }
}
