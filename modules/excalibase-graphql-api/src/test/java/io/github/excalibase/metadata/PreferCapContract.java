package io.github.excalibase.metadata;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code max-affected} counts the rows a write changes, not the rows the answer may show: a role that reads only open
 * issues may archive them, and each one it archives leaves what it can read.
 */
abstract class PreferCapContract extends EngineIntegrationTest {

    private static final String PROJECT = "proj-cap";
    private static final String ROLE_CLAIM = "https://demo/role";
    private static final String PATH = "/" + PROJECT + "/api/v1/issues";
    private static final List<String> UNTOUCHED = List.of("1:open", "2:open", "3:open");

    private final JwksStub idp = new JwksStub();

    abstract JdbcDatabaseContainer<?> database();

    abstract String databaseType();

    /** The schema the table is in, as the permission document names it. */
    abstract String schema();

    @Override
    public Map<String, String> getProperties() {
        database().start();
        sql("create table issues (id integer primary key, status varchar(20) not null)");
        Map<String, String> properties = EngineProperties.singleDatabase(database(), databaseType(), PROJECT);
        properties.put("spring.datasource.driver-class-name", database().getDriverClassName());
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.insecure-dev-mode", "false");
        properties.put("metadata.source", "file");
        properties.put("metadata.file.path", permissions().toString());
        return properties;
    }

    private Path permissions() {
        try {
            Path file = Files.createTempFile("prefer-cap", ".yaml");
            Files.writeString(file, """
                    format: 1
                    projectId: %s
                    jwt:
                      issuer: "%s"
                      jwksUrl: %s
                      audience: %s
                      claims:
                        role: %s
                    tables:
                      - table: %s.issues
                        role: user
                        select:
                          filter: {"status": {"_eq": "open"}}
                          columns: ["id", "status"]
                        update:
                          filter: {}
                          check: {}
                          columns: ["status"]
                        delete:
                          filter: {}
                    """.formatted(PROJECT, idp.issuer(), idp.jwksUrl(), JwksStub.AUDIENCE, ROLE_CLAIM, schema()));
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    void stopIssuer() {
        idp.close();
    }

    private void sql(String statement) {
        try (Connection connection = connect(); Statement run = connection.createStatement()) {
            run.execute(statement);
        } catch (SQLException e) {
            throw new IllegalStateException(statement, e);
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(database().getJdbcUrl(), database().getUsername(), database().getPassword());
    }

    private List<String> stored() {
        try (Connection connection = connect(); Statement run = connection.createStatement();
             var rows = run.executeQuery("select id, status from issues order by id")) {
            List<String> all = new ArrayList<>();
            while (rows.next()) {
                all.add(rows.getInt(1) + ":" + rows.getString(2));
            }
            return all;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void reset() {
        sql("delete from issues");
        sql("insert into issues values (1, 'open'), (2, 'open'), (3, 'open')");
    }

    private HttpAnswer send(String method, String... preferLines) {
        String token = idp.rs256(idp.claims().subject("ann").audience(JwksStub.AUDIENCE).claim(ROLE_CLAIM, "user").build());
        List<String> headers = new ArrayList<>(List.of("Authorization", "Bearer " + token, "Content-Type", "application/json"));
        for (String line : preferLines) {
            headers.addAll(List.of("Prefer", line));
        }
        String body = method.equals("DELETE") ? null : "{\"status\":\"archived\"}";
        return http.send(method, PATH + "?id=gte.0", body, headers.toArray(String[]::new));
    }

    @Test
    void rowsTheWriteTakesOutOfSightStillCountAgainstTheCap() {
        for (String method : List.of("PATCH", "PUT", "DELETE")) {
            for (String[] lines : List.of(new String[] {"return=representation, max-affected=1"},
                    new String[] {"return=representation", "max-affected=2"}, new String[] {"max-affected=2"})) {
                reset();
                HttpAnswer answer = send(method, lines);

                assertThat(stored()).as(method + " " + String.join(" | ", lines)).isEqualTo(UNTOUCHED);
                assertThat(answer.status()).as(answer.body()).isEqualTo(400);
                assertThat(answer.body()).contains("max-affected");
            }
        }
    }

    @Test
    void aCallerWithNoValidTokenIsStillTurnedAway() {
        for (String authorization : List.of("", "Bearer not-a-token")) {
            reset();
            List<String> headers = new ArrayList<>(List.of("Prefer", "tx=rollback", "Prefer", "tx=banana"));
            if (!authorization.isEmpty()) {
                headers.addAll(List.of("Authorization", authorization));
            }
            HttpAnswer answer = http.send("DELETE", PATH + "?id=gte.0", null, headers.toArray(String[]::new));

            assertThat(answer.status()).as(authorization + answer.body()).isIn(401, 404);
            assertThat(stored()).isEqualTo(UNTOUCHED);
        }
    }

    @Test
    void aWriteWithinItsCapIsSavedAndShowsOnlyWhatTheRoleMayRead() {
        reset();
        HttpAnswer updated = send("PATCH", "return=representation", "max-affected=3");
        assertThat(updated.status()).as(updated.body()).isEqualTo(200);
        assertThat(updated.body()).isEqualTo("{\"data\":[]}");
        assertThat(stored()).containsExactly("1:archived", "2:archived", "3:archived");

        reset();
        HttpAnswer deleted = send("DELETE", "return=representation", "max-affected=3");
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(200);
        assertThat(deleted.body()).contains("\"id\":1", "\"id\":3");
        assertThat(stored()).isEmpty();
    }
}
