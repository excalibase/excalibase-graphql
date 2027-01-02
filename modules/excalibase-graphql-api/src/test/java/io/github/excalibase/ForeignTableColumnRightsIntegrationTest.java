package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** An engine login that holds rights on some columns only may not name ctid; its writes that need none go on. */
class ForeignTableColumnRightsIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-fdw-rights";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-foreign-writes.sql");

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        database().execute("CREATE ROLE \"narrow-app\" LOGIN PASSWORD 'narrow-app'");
        database().execute("CREATE USER MAPPING FOR \"narrow-app\" SERVER far_server OPTIONS (user 'test', password_required 'false')");
        database().execute("GRANT USAGE ON SCHEMA near TO \"narrow-app\"");
        database().execute("GRANT SELECT (id, region, note, kind), UPDATE (note), DELETE ON near.ev, near.plain, near.seen_plain TO \"narrow-app\"");
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        properties.put("app.schemas", "near");
        properties.replaceAll((name, value) -> name.endsWith("datasource.username") || name.endsWith("datasource.password")
                || name.endsWith("default.username") || name.endsWith("default.password") ? "narrow-app" : value);
        return properties;
    }

    @BeforeEach
    void rows() {
        for (String table : new String[] {"far.ev", "far.plain"}) {
            database().execute("TRUNCATE " + table);
            database().execute("INSERT INTO " + table + " (id, region, note) VALUES (1,'a','old'),(2,'b','old'),(3,'c','old')");
        }
    }

    @Test
    void aPlainFilterStillWrites() {
        for (String table : new String[] {"ev", "plain"}) {
            HttpAnswer changed = patch(table + "?id=eq.1");
            assertThat(changed.status()).as(changed.body()).isLessThan(300);
            assertThat(notes("far." + table)).isEqualTo("1NEW 2old 3old");
        }
    }

    @Test
    void aWriteByPlaceThatCannotBeLookedUpWritesNothing() {
        for (String table : new String[] {"ev", "plain"}) {
            HttpAnswer refused = patch(table + "?id=eq.1&kind=eq.open");
            assertThat(refused.status()).as(refused.body()).isGreaterThanOrEqualTo(400);
            System.out.println("NARROW " + table + " " + refused.status() + " " + refused.body());
            assertThat(notes("far." + table)).isEqualTo("1old 2old 3old");
        }
    }

    @Test
    void aViewOverATableTheLoginMayNotReadIsRefused() {
        HttpAnswer refused = patch("seen_plain?id=eq.1&kind=eq.open");
        assertThat(refused.status()).as(refused.body()).isEqualTo(400);
        assertThat(refused.body()).contains("foreign table", "SELECT");
        assertThat(notes("far.plain")).isEqualTo("1old 2old 3old");
        assertThat(patch("seen_plain?id=eq.1").status()).isLessThan(300);
        assertThat(notes("far.plain")).isEqualTo("1NEW 2old 3old");
    }

    private HttpAnswer patch(String path) {
        return http.send("PATCH", "/" + PROJECT + "/api/v1/" + path, "{\"note\":\"NEW\"}", "Accept-Profile", "near",
                "Content-Profile", "near", "Prefer", "return=minimal", "Content-Type", "application/json");
    }

    private static String notes(String table) {
        return database().queryForObject("SELECT string_agg(id || note, ' ' ORDER BY id) FROM " + table, String.class);
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
