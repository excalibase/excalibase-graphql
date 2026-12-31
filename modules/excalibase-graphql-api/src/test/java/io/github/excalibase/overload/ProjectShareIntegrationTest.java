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
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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

    /** What an earlier test left waiting on the locked table has given its places and its connections back. */
    @BeforeEach
    void nothingInFlight() {
        ProjectShare share = server.getApplicationContext().getBean(ProjectShare.class);
        ConnectionGate gate = server.getApplicationContext().getBean(ConnectionGate.class);
        // a few stay open between requests: the test's own HTTP client keeps them
        Awaitility.await().atMost(Duration.ofSeconds(60))
                .until(() -> share.inFlight() == 0 && gate.open() <= BOUND / 16);
    }

    /** A site's server and other customers' servers can reach the engine from one address. */
    private static final String SHARED_ADDRESS = "198.51.100.7";

    /** Another visitor for each number. */
    private static String visitor(int i) {
        return "10.9." + i / 250 + "." + i % 250;
    }

    private HttpRequest query(String project) {
        return query(project, SHARED_ADDRESS);
    }

    private HttpRequest query(String project, String address) {
        return HttpRequest.newBuilder(URI.create(server.getURL() + "/" + project + "/graphql"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", address)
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
                stuck.add(client.sendAsync(query(BUSY, visitor(i)), HttpResponse.BodyHandlers.ofString()));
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
    @DisplayName("a project whose database hangs leaves places for another project whose calls come from the same address")
    void hangingDatabase_doesNotShutOutItsAddress() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        assertThat(ask(CALM).body()).contains(ROWS);
        List<CompletableFuture<HttpResponse<String>>> stuck = new ArrayList<>();
        try (Connection lock = connect(database.getJdbcUrl()); Statement statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE tenant.products IN ACCESS EXCLUSIVE MODE");
            for (int i = 0; i < BOUND; i++) {
                stuck.add(client.sendAsync(query(BUSY), HttpResponse.BodyHandlers.ofString()));
            }
            // each call waits for the locked table or is refused, before anything is asked of the other project
            ProjectShare share = server.getApplicationContext().getBean(ProjectShare.class);
            Awaitility.await().atMost(Duration.ofSeconds(8)).until(
                    () -> share.inFlight() + stuck.stream().filter(CompletableFuture::isDone).count() >= BOUND * 9 / 10);

            for (int i = 0; i < 20; i++) {
                assertThat(askOnANewConnection(CALM)).isEqualTo(200);
            }
            assertThat(ask(BUSY).statusCode()).isEqualTo(429);
            lock.rollback();
        }
        for (CompletableFuture<HttpResponse<String>> response : stuck) {
            response.get();
        }
        assertThat(ask(BUSY).body()).contains(ROWS);
    }

    @Test
    @DisplayName("slow bodies to a project, chunked ones too, do not take its share; dropping them leaves nothing behind")
    void slowBodies_doNotUseTheShare() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        try (Connections connections = new Connections(server.getURL().toURI())) {
            // more than the project's share of the bound, short of the bound itself
            for (int i = 0; i < BOUND * 85 / 100; i++) {
                String framing = i % 2 == 0 ? "Content-Length: 100\r\n\r\n{\"que"
                        : "Transfer-Encoding: chunked\r\n\r\n5\r\n{\"que\r\n";
                connections.open().send("POST /" + BUSY + "/graphql HTTP/1.1\r\nHost: localhost\r\n"
                        + "X-Forwarded-For: " + visitor(i) + "\r\n"
                        + "Content-Type: application/json\r\n" + framing);
            }
            for (int i = 0; i < 10; i++) {
                assertThat(ask(BUSY).body()).contains(ROWS);
            }
        }
        assertThat(ask(BUSY).body()).contains(ROWS);
    }

    private static final String QUERY = "{\"query\":\"{ tenantProducts { id } }\"}";

    /** A request answered at once: there is no such table. */
    private static String cheap(String project) {
        return "GET /" + project + "/api/v1/nothing HTTP/1.1\r\nHost: localhost\r\n\r\n";
    }

    /** A request that is never counted against a share. */
    private static String preflight(String project) {
        return "OPTIONS /" + project + "/graphql HTTP/1.1\r\nHost: localhost\r\nOrigin: http://app.example\r\n"
                + "Access-Control-Request-Method: POST\r\n\r\n";
    }

    private static String slow(String project) {
        return slow(project, SHARED_ADDRESS);
    }

    private static String slow(String project, String address) {
        return "POST /" + project + "/graphql HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                + "X-Forwarded-For: " + address + "\r\n"
                + "Content-Length: " + QUERY.length() + "\r\n\r\n" + QUERY;
    }

    @Test
    @DisplayName("a request holds a place for its own project only: one ahead of it on the connection keeps none")
    void aRequestAheadHoldsNoPlaceForItsProject() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        assertThat(ask(CALM).body()).contains(ROWS);
        try (Connection lock = connect(database.getJdbcUrl()); Statement statement = lock.createStatement();
                Connections connections = new Connections(server.getURL().toURI())) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE tenant.products IN ACCESS EXCLUSIVE MODE");
            // all sent before any answer is read: the held requests only wait until their database gives up
            for (Client connection : connections.openAndSend(BOUND * 80 / 100, i -> cheap(CALM) + slow(BUSY, visitor(i)))) {
                connection.reply();
            }

            for (int i = 0; i < 10; i++) {
                assertThat(ask(CALM).statusCode()).isEqualTo(200);
            }
            lock.rollback();
        }
    }

    @Test
    @DisplayName("a request behind another on its connection is held to the share like any other")
    void aRequestBehindAnotherIsRefusedOverTheShare() throws Exception {
        assertThat(ask(BUSY).body()).contains(ROWS);
        assertThat(ask(CALM).body()).contains(ROWS);
        int sent = BOUND * 90 / 100;
        try (Connection lock = connect(database.getJdbcUrl()); Statement statement = lock.createStatement();
                Connections connections = new Connections(server.getURL().toURI())) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE tenant.products IN ACCESS EXCLUSIVE MODE");
            List<Client> waiting = connections.openAndSend(sent, i -> preflight(BUSY) + slow(BUSY, visitor(i)));
            for (Client connection : waiting) {
                connection.reply();
            }

            Awaitility.await().atMost(Duration.ofSeconds(20))
                    .until(() -> waiting.stream().filter(Client::answered).count() >= sent - BOUND * 3L / 4);
            Reply refused = waiting.stream().filter(Client::answered).findFirst().orElseThrow().reply();
            assertThat(refused.body()).contains("PROJECT_OVER_SHARE");
            assertThat(refused.status()).isEqualTo(429);
            assertThat(ask(CALM).statusCode()).isEqualTo(200);
            lock.rollback();
        }
    }

    @Test
    @DisplayName("requests sent together on one connection are answered in turn")
    void requestsSentTogetherAreAnsweredInTurn() throws Exception {
        assertThat(ask(CALM).body()).contains(ROWS);
        try (Connections connections = new Connections(server.getURL().toURI())) {
            Client connection = connections.open();

            connection.send(slow(CALM) + cheap(BUSY) + slow(BUSY));

            assertThat(connection.reply().body()).contains(ROWS);
            assertThat(connection.reply().status()).isEqualTo(404);
            assertThat(connection.reply().body()).contains(ROWS);
        }
    }

    @Test
    @DisplayName("a WebSocket upgrade sent behind a request on its connection is still switched")
    void upgradeBehindARequest() throws Exception {
        assertThat(ask(CALM).body()).contains(ROWS);
        try (Connections connections = new Connections(server.getURL().toURI())) {
            Client connection = connections.open();

            connection.send(slow(CALM) + "GET /" + CALM + "/graphql HTTP/1.1\r\nHost: localhost\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: "
                    + Base64.getEncoder().encodeToString(new byte[16]) + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: graphql-transport-ws\r\n\r\n");

            assertThat(connection.reply().status()).isEqualTo(200);
            assertThat(connection.reply().status()).isEqualTo(101);
        }
    }

    /** A new visitor: a connection already open would get through however full the server is. */
    private int askOnANewConnection(String project) throws IOException, InterruptedException {
        try (HttpClient visitor = HttpClient.newHttpClient()) {
            return visitor.send(query(project), HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    private record Reply(int status, String body) {
    }

    /** One connection written byte for byte, so several requests can leave in one packet. */
    private record Client(Socket socket, InputStream in) {

        void send(String bytes) throws IOException {
            socket.getOutputStream().write(bytes.getBytes(StandardCharsets.US_ASCII));
        }

        boolean answered() {
            try {
                return in.available() > 0;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        Reply reply() throws IOException {
            int status = Integer.parseInt(line().split(" ")[1]);
            int length = 0;
            boolean chunked = false;
            for (String header = line(); !header.isEmpty(); header = line()) {
                String lower = header.toLowerCase(Locale.ROOT);
                if (lower.startsWith("content-length:")) {
                    length = Integer.parseInt(lower.substring("content-length:".length()).strip());
                }
                chunked |= lower.startsWith("transfer-encoding:") && lower.contains("chunked");
            }
            if (!chunked) {
                return new Reply(status, new String(in.readNBytes(length), StandardCharsets.UTF_8));
            }
            StringBuilder body = new StringBuilder();
            for (int size = Integer.parseInt(line(), 16); size > 0; size = Integer.parseInt(line(), 16)) {
                body.append(new String(in.readNBytes(size), StandardCharsets.UTF_8));
                line();
            }
            line();
            return new Reply(status, body.toString());
        }

        private String line() throws IOException {
            StringBuilder line = new StringBuilder();
            for (int next = in.read(); next != '\n'; next = in.read()) {
                if (next < 0) {
                    throw new IOException("closed before an answer");
                }
                if (next != '\r') {
                    line.append((char) next);
                }
            }
            return line.toString();
        }
    }

    private static final class Connections implements AutoCloseable {

        private final URI engine;
        private final List<Socket> sockets = new ArrayList<>();

        private Connections(URI engine) {
            this.engine = engine;
        }

        Client open() throws IOException {
            Socket socket = new Socket(engine.getHost(), engine.getPort());
            sockets.add(socket);
            socket.setSoTimeout(30_000);
            return new Client(socket, new BufferedInputStream(socket.getInputStream()));
        }

        List<Client> openAndSend(int count, IntFunction<String> bytes) throws IOException {
            List<Client> clients = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Client client = open();
                client.send(bytes.apply(i));
                clients.add(client);
            }
            return clients;
        }

        @Override
        public void close() throws IOException {
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }
}
