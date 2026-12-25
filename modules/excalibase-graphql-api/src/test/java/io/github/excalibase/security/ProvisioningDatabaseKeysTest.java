package io.github.excalibase.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The engine asks provisioning's project info for a db- id and reads the internal key from its {@code projectId}. */
class ProvisioningDatabaseKeysTest {

    private static final String ALIAS = "db-abc";
    private static final String INFO_PATH = "/api/projects/" + ALIAS + "/info";

    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "{\"projectId\":\"proj-abc\",\"orgSlug\":\"acme\"}";
    private volatile String authorization;
    private volatile String pathAsked;
    private volatile Map<String, String> headers = Map.of();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/projects/", exchange -> {
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            pathAsked = exchange.getRequestURI().getPath();
            respond(exchange);
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        exchange.sendResponseHeaders(status, status == 200 ? bytes.length : -1);
        if (status == 200) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private ProvisioningDatabaseKeys keys() {
        return new ProvisioningDatabaseKeys("http://127.0.0.1:" + server.getAddress().getPort() + "/api/",
                new TokenFileSource(null, "service-token"));
    }

    @Test
    @DisplayName("the key is the project id of the info the platform answers for the db- id, asked with the service token")
    void readsTheKey() {
        assertThat(keys().keyOf(ALIAS)).contains("proj-abc");
        assertThat(pathAsked).isEqualTo(INFO_PATH);
        assertThat(authorization).isEqualTo("Bearer service-token");
    }

    @Test
    @DisplayName("a 404 is the platform saying there is no such database")
    void notFoundIsEmpty() {
        status = 404;

        assertThat(keys().keyOf(ALIAS)).isEmpty();
    }

    @Test
    @DisplayName("a 404 of a database that is down still names its key, so its users are not told it is gone")
    void aDownDatabaseKeepsItsKey() {
        status = 404;
        headers = Map.of("X-Excalibase-Project-State", "unavailable", "X-Excalibase-Project-Key", "proj-abc");

        assertThat(keys().keyOf(ALIAS)).contains("proj-abc");
    }

    @Test
    @DisplayName("any other status is a failure, not a miss")
    void otherStatusesFail() {
        for (int refused : new int[] {401, 403, 500, 503}) {
            status = refused;
            ProvisioningDatabaseKeys keys = keys();
            assertThatThrownBy(() -> keys.keyOf(ALIAS)).as("status " + refused)
                    .isInstanceOf(DatabaseIdLookupException.class);
        }
    }

    @Test
    @DisplayName("an answer with no project id is a failure")
    void noProjectIdFails() {
        body = "{\"orgSlug\":\"acme\"}";
        ProvisioningDatabaseKeys keys = keys();

        assertThatThrownBy(() -> keys.keyOf(ALIAS)).isInstanceOf(DatabaseIdLookupException.class);
    }

    @Test
    @DisplayName("a platform that cannot be reached is a failure")
    void unreachableFails() {
        ProvisioningDatabaseKeys unreachable = new ProvisioningDatabaseKeys("http://127.0.0.1:1/api",
                new TokenFileSource(null, "service-token"));

        assertThatThrownBy(() -> unreachable.keyOf(ALIAS)).isInstanceOf(DatabaseIdLookupException.class);
    }

    @Test
    @DisplayName("no service token is a failure, never an anonymous call")
    void noTokenFails() {
        ProvisioningDatabaseKeys noToken = new ProvisioningDatabaseKeys(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api", new TokenFileSource(null, ""));

        assertThatThrownBy(() -> noToken.keyOf(ALIAS)).isInstanceOf(DatabaseIdLookupException.class);
        assertThat(pathAsked).isNull();
    }
}
