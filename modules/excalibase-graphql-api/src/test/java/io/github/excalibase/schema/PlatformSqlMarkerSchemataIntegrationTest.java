package io.github.excalibase.schema;

import io.github.excalibase.spi.PlatformSql;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The schema list the engine reads on every reflection reaches {@code pg_stat_statements} marked (EXC-1133). */
class PlatformSqlMarkerSchemataIntegrationTest {

    @Test
    void theSchemaListReadCarriesTheMarkerOnPostgres18() {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine")
                .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")) {
            postgres.start();
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
            jdbc.execute("CREATE EXTENSION pg_stat_statements");
            jdbc.execute("CREATE SCHEMA shop");
            jdbc.execute("SELECT pg_stat_statements_reset()");
            GraphqlSchemaManager manager = new GraphqlSchemaManager(jdbc, 30, "postgres",
                    GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, null, false);

            assertThat(manager.discoverSchemas(jdbc)).contains("shop");

            List<String> statements = jdbc.queryForList(
                    "SELECT query FROM pg_stat_statements WHERE query LIKE '%information_schema.schemata%'", String.class);
            assertThat(statements).as("the schema list read was recorded").isNotEmpty();
            for (String text : statements) {
                assertThat(text.indexOf(PlatformSql.MARKER)).as(text).isBetween(0, 64);
            }
        }
    }
}
