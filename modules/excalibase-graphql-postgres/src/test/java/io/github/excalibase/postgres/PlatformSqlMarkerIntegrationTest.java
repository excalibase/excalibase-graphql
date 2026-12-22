package io.github.excalibase.postgres;

import com.zaxxer.hikari.HikariDataSource;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.spi.PlatformSql;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine's catalog reads reach {@code pg_stat_statements} with the platform marker (EXC-1133), on the oldest
 * and the newest Postgres we run: 18 cuts a comment in front of a statement, so the marker sits after the first
 * keyword. A customer's own statement through the same role carries no marker and stays unmarked.
 */
class PlatformSqlMarkerIntegrationTest {

    private static final String CUSTOMER_STATEMENT = "SELECT count(*) FROM marker_test.orders";

    @ParameterizedTest(name = "postgres:{0}")
    @ValueSource(strings = {"16-alpine", "18-alpine"})
    void everyCatalogReadOfTheLoaderIsMarkedAndTheCustomersIsNot(String image) {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:" + image)
                .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");
             HikariDataSource dataSource = new HikariDataSource()) {
            postgres.start();
            dataSource.setJdbcUrl(postgres.getJdbcUrl());
            dataSource.setUsername(postgres.getUsername());
            dataSource.setPassword(postgres.getPassword());
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE EXTENSION pg_stat_statements");
            jdbc.execute("CREATE SCHEMA marker_test");
            jdbc.execute("CREATE TYPE marker_test.mood AS ENUM ('sad', 'ok')");
            jdbc.execute("CREATE TABLE marker_test.users (id int PRIMARY KEY, mood marker_test.mood)");
            jdbc.execute("CREATE TABLE marker_test.orders (id int PRIMARY KEY, user_id int REFERENCES marker_test.users)");
            jdbc.execute("CREATE VIEW marker_test.v AS SELECT id FROM marker_test.users");
            jdbc.execute("CREATE MATERIALIZED VIEW marker_test.mv AS SELECT id FROM marker_test.users");
            jdbc.execute("CREATE FUNCTION marker_test.f(x int) RETURNS int LANGUAGE sql AS 'select x'");
            jdbc.execute("SELECT pg_stat_statements_reset()");

            PostgresSchemaLoader loader = new PostgresSchemaLoader();
            loader.fingerprint(jdbc);
            loader.loadAll(jdbc, List.of("marker_test"), new java.util.HashMap<>());
            perSchemaReads(loader, jdbc);
            jdbc.queryForObject(CUSTOMER_STATEMENT, Long.class);

            List<Map<String, Object>> engineReads = jdbc.queryForList(
                    "SELECT query FROM pg_stat_statements WHERE query ~ '(pg_catalog|information_schema|pg_class|pg_proc|pg_namespace)'"
                            + " AND query !~ 'pg_stat_statements' AND query !~ '^(CREATE|DROP)'");
            assertThat(engineReads).as("the loader's catalog reads were recorded").hasSizeGreaterThanOrEqualTo(10);
            for (Map<String, Object> row : engineReads) {
                String text = (String) row.get("query");
                assertThat(text.indexOf(PlatformSql.MARKER)).as(text).isBetween(0, 64);
            }
            String customer = jdbc.queryForObject(
                    "SELECT query FROM pg_stat_statements WHERE query LIKE '%marker_test.orders' AND query LIKE 'SELECT count%'",
                    String.class);
            assertThat(customer).doesNotContain(PlatformSql.MARKER);
        }
    }

    /** The per-schema reads the bulk path replaces; the default loader still runs them for the fallback. */
    private static void perSchemaReads(PostgresSchemaLoader loader, JdbcTemplate jdbc) {
        SchemaInfo info = new SchemaInfo();
        loader.loadColumns(jdbc, "marker_test", info);
        loader.loadPrimaryKeys(jdbc, "marker_test", info);
        loader.loadForeignKeys(jdbc, "marker_test", info);
        loader.loadViews(jdbc, "marker_test", info);
        loader.loadEnums(jdbc, "marker_test", info);
        loader.loadCompositeTypes(jdbc, "marker_test", info);
        loader.loadComputedFields(jdbc, "marker_test", info);
        loader.loadFunctions(jdbc, "marker_test", info);
    }
}
