package io.github.excalibase;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** The limit is on answers: reading a schema whose description is far larger than it must still work. */
class LargeSchemaAnswerLimitIntegrationTest extends EngineIntegrationTest {

    private static final int TABLES = 60;
    private static final int COLUMNS = 30;

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()));
        String columns = IntStream.range(0, COLUMNS).mapToObj(c -> "a_rather_long_column_name_" + c + " TEXT")
                .collect(Collectors.joining(", "));
        for (int table = 0; table < TABLES; table++) {
            jdbc.execute("CREATE TABLE wide_" + table + " (id INT PRIMARY KEY, " + columns + ")");
        }
        Map<String, String> properties = EngineProperties.postgres(postgres, "test-proj");
        properties.put("app.max-answer-bytes", "65536");
        return properties;
    }

    @Test
    void aSchemaFarLargerThanTheLimit_isStillRead() {
        HttpAnswer answer = http.get("/test-proj/api/v1/wide_" + (TABLES - 1));

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
    }
}
