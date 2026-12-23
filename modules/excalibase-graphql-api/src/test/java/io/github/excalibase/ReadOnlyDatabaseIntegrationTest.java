package io.github.excalibase;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/** A database whose disk guard made it read-only: writes are refused with a reason, reads go on (EXC-1046). */
class ReadOnlyDatabaseIntegrationTest extends EngineIntegrationTest {

    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-tenant-a.sql");

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(database, "test-proj");
        properties.put("app.schemas", "tenant");
        readOnlyByDefault();
        return properties;
    }

    private static void readOnlyByDefault() {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE " + database.getDatabaseName() + " SET default_transaction_read_only = on");
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private HttpAnswer send(String method, String path, String body) {
        return http.send(method, "/test-proj" + path, body, "Content-Type", "application/json");
    }

    private static final String ROW = "{\"name\":\"N\",\"price\":1}";

    @Test
    @DisplayName("REST writes, single and many, are a 409 database_read_only; a read is answered")
    void rest() {
        for (String body : new String[] {ROW, "[" + ROW + "," + ROW + "]"}) {
            HttpAnswer answer = send("POST", "/api/v1/products", body);

            assertThat(answer.status()).isEqualTo(409);
            assertThat(answer.json().get("code").asText()).isEqualTo("database_read_only");
            assertThat(answer.json().get("message").asText()).contains("read-only").contains("Reading works");
        }
        assertThat(http.send("GET", "/test-proj/api/v1/products", null).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("a GraphQL mutation carries the code in extensions; a query is answered")
    void graphql() {
        HttpAnswer refused = send("POST", "/graphql",
                "{\"query\":\"mutation { createTenantProducts(input: {name: \\\"N\\\", price: 1}) { id } }\"}");

        JsonNode json = refused.json();
        assertThat(json.at("/errors/0/extensions/code").asText()).as(json.toString()).isEqualTo("database_read_only");
        assertThat(send("POST", "/graphql", "{\"query\":\"{ tenantProducts { name } }\"}").json()
                .at("/data/tenantProducts/0/name").asText()).isNotBlank();
    }
}
