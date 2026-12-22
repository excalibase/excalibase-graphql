package io.github.excalibase.metadata;

import io.github.excalibase.spi.PlatformSql;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The reads and writes of the {@code db} metadata source are the engine's own statements on the customer's
 * database: they reach {@code pg_stat_statements} with the platform marker (EXC-1133), on Postgres 18 too.
 */
class PlatformSqlMarkerDocumentIntegrationTest {

    @Test
    void theDocumentReadsAndWritesCarryTheMarkerOnPostgres18() throws Exception {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine")
                .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")) {
            postgres.start();
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
            jdbc.execute("CREATE EXTENSION pg_stat_statements");
            DbSettings settings = new DbSettings(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(),
                    true, Duration.ofHours(1), Duration.ofSeconds(5), Duration.ofSeconds(10));
            DbDocumentLoader loader = new DbDocumentLoader(settings);
            assertThatThrownBy(loader::load).isInstanceOf(IOException.class);
            jdbc.execute("SELECT pg_stat_statements_reset()");

            assertThatThrownBy(loader::load).isInstanceOf(IOException.class);
            new DbDocumentWriter(loader).write("version: 1", MetadataWriter.NO_DOCUMENT);
            loader.load();

            List<String> statements = jdbc.queryForList(
                    "SELECT query FROM pg_stat_statements WHERE query ~* '(select|insert).*metadata_documents'", String.class);
            assertThat(statements).as("the document statements were recorded").hasSizeGreaterThanOrEqualTo(2);
            for (String text : statements) {
                assertThat(text.indexOf(PlatformSql.MARKER)).as(text).isBetween(0, 64);
            }
        }
    }
}
