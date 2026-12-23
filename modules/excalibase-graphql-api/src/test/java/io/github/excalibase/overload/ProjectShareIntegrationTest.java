package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.PermissionDocs;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One busy project must not take the server from the others (EXC-1194). The busy project's database stops answering
 * (its table is locked), so its requests pile up; the calm project, on its own database, is still served.
 */
class ProjectShareIntegrationTest extends EngineIntegrationTest {

    private static final String BUSY = "proj_busy12345";
    private static final String CALM = "proj_calm12345";
    private static final int CPUS = Runtime.getRuntime().availableProcessors();
    private static final int PER_CPU = 8;
    private static final int BOUND = CPUS * PER_CPU;
    private static final String ROWS = "\"data\":{\"tenantProducts\":[{";

    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-tenant-a.sql");
    private static HttpServer provisioning;

    private final HttpClient client = HttpClient.newHttpClient();

    @Override
    public Map<String, String> getProperties() {
        database.start();
        startProvisioning();
        String api = "http://localhost:" + provisioning.getAddress().getPort() + "/api";
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("app.database-type", "postgres");
        properties.put("app.schemas", "tenant");
        // Requests carry no token: the permission document grants the anon role the table.
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", api + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", api);
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.multi-tenant.provisioning-url", api);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat");
        properties.put("app.tenant-db.sslmode", "disable");
        properties.put("app.overload.max-connections-per-cpu", Integer.toString(PER_CPU));
        return properties;
    }

    /** Each project has a database of its own in one server, so locking one leaves the other answering. */
    private static void startProvisioning() {
        try {
            try (Connection connection = connect(database.getJdbcUrl()); Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE calm TEMPLATE " + database.getDatabaseName());
            }
            provisioning = HttpServer.create(new InetSocketAddress(0), 0);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        serveKeys();
        serveCredentials(BUSY, database.getDatabaseName());
        serveCredentials(CALM, "calm");
        for (String project : List.of(BUSY, CALM)) {
            PermissionDocs.serve(provisioning, project, () -> PermissionDocs.document(project,
                    PermissionDocs.entry("tenant.products", "anon", PermissionDocs.everything())));
        }
        provisioning.start();
    }

    /** The engine reads the key set at start-up; no request in this test carries a token. */
    private static void serveKeys() {
        try {
            byte[] keys = new JWKSet(new ECKeyGenerator(Curve.P_256).keyID("test-key").generate()).toString()
                    .getBytes(StandardCharsets.UTF_8);
            provisioning.createContext("/api/.well-known/jwks.json", exchange -> {
                exchange.sendResponseHeaders(200, keys.length);
                exchange.getResponseBody().write(keys);
                exchange.close();
            });
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void serveCredentials(String project, String name) {
        byte[] body = String.format("{\"host\":\"%s\",\"port\":\"%s\",\"database\":\"%s\",\"username\":\"%s\",\"password\":\"%s\"}",
                database.getHost(), database.getFirstMappedPort(), name, database.getUsername(), database.getPassword())
                .getBytes(StandardCharsets.UTF_8);
        provisioning.createContext("/api/vault/secrets/projects/" + project + "/credentials/excalibase_app", exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, database.getUsername(), database.getPassword());
    }

    @AfterAll
    static void stop() {
        provisioning.stop(0);
    }

    private HttpRequest query(String project) {
        return HttpRequest.newBuilder(URI.create(server.getURL() + "/" + project + "/graphql"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"{ tenantProducts { id } }\"}"))
                .build();
    }

    private HttpResponse<String> ask(String project) throws IOException, InterruptedException {
        return client.send(query(project), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("a project whose database hangs is held to its share; another project is still served")
    void hangingDatabase_doesNotTakeTheServer() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        assertThat(ask(CALM).body()).contains(ROWS);
        List<CompletableFuture<HttpResponse<String>>> stuck = new ArrayList<>();
        try (Connection lock = connect(database.getJdbcUrl()); Statement statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE tenant.products IN ACCESS EXCLUSIVE MODE");

            for (int i = 0; i < BOUND * 2; i++) {
                stuck.add(client.sendAsync(query(BUSY), HttpResponse.BodyHandlers.ofString()));
            }
            Awaitility.await().atMost(Duration.ofSeconds(8))
                    .until(() -> stuck.stream().filter(CompletableFuture::isDone).count() >= BOUND);

            for (int i = 0; i < 20; i++) {
                long start = System.nanoTime();
                assertThat(ask(CALM).statusCode()).isEqualTo(200);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            }
            HttpResponse<String> refused = ask(BUSY);
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Retry-After")).isPresent();
            assertThat(refused.body()).contains("PROJECT_OVER_SHARE");
            lock.rollback();
        }
        for (CompletableFuture<HttpResponse<String>> response : stuck) {
            // 503: the first burst is larger than the connection bound itself, which answers for its own excess.
            assertThat(response.get().statusCode()).isIn(200, 429, 503);
        }
    }

    @Test
    @DisplayName("slow bodies to a project, chunked ones too, do not take its share; dropping them leaves nothing behind")
    void slowBodies_doNotUseTheShare() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        URI engine = server.getURL().toURI();
        List<Socket> slow = new ArrayList<>();
        try {
            // more than the project's share of the bound, short of the bound itself
            for (int i = 0; i < BOUND * 85 / 100; i++) {
                Socket socket = new Socket(engine.getHost(), engine.getPort());
                slow.add(socket);
                String framing = i % 2 == 0 ? "Content-Length: 100\r\n\r\n{\"que" : "Transfer-Encoding: chunked\r\n\r\n5\r\n{\"que\r\n";
                socket.getOutputStream().write(("POST /" + BUSY + "/graphql HTTP/1.1\r\nHost: localhost\r\n"
                        + "Content-Type: application/json\r\n" + framing).getBytes(StandardCharsets.US_ASCII));
            }
            for (int i = 0; i < 10; i++) {
                assertThat(ask(BUSY).body()).contains(ROWS);
            }
        } finally {
            for (Socket socket : slow) {
                socket.close();
            }
        }
        assertThat(ask(BUSY).body()).contains(ROWS);
    }
}
