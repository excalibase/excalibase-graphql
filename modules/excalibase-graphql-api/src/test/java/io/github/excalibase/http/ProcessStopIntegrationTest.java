package io.github.excalibase.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.ExcalibaseGraphqlApplication;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.FreePort;
import io.github.excalibase.support.RawWebSocket;
import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The engine as it runs: its own process, stopped with SIGTERM as a container is. Stopping the application context
 * from a test takes another path through the framework than the process's shutdown hook does (EXC-1197). Only the
 * socket test fails with the framework's own hook; the other three hold what a change of the way the engine stops
 * must not lose.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ProcessStopIntegrationTest {

    /** 128 + SIGTERM: what a JVM that ran its shutdown hooks exits with. */
    private static final int TERMINATED = 143;
    /** The graceful stop's 30 seconds and a margin, inside the 45 a pod is given less the 5 of its preStop. */
    private static final int STOP_LIMIT_SECONDS = 38;

    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-tenant-a.sql");

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    @DisplayName("kept: after SIGTERM, even twice, the request in flight is answered, nothing new is served, the process ends")
    void requestInFlightIsAnsweredThenTheProcessEnds(@TempDir Path directory) throws Exception {
        Map<String, String> properties = EngineProperties.postgres(database, "test-proj");
        properties.put("app.schemas", "tenant");
        int port = FreePort.find();
        int management = FreePort.find();
        properties.put("endpoints.all.port", Integer.toString(management));
        Process engine = start(port, directory.resolve("engine.log").toFile(), properties);
        try (Connection lock = connect()) {
            awaitListening(port);
            assertThat(client.send(query(port), BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            lockProducts(lock);
            CompletableFuture<HttpResponse<String>> slow = client.sendAsync(query(port), BodyHandlers.ofString());
            awaitBlockedQuery();

            engine.toHandle().destroy();

            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !serves(port) && !ready(management));
            engine.toHandle().destroy();
            lock.rollback();
            HttpResponse<String> answer = slow.get(20, TimeUnit.SECONDS);
            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(answer.body()).contains("Widget A");
            assertExits(engine, STOP_LIMIT_SECONDS);
        } finally {
            engine.destroyForcibly();
        }
    }

    @Test
    @DisplayName("kept: a request that never finishes does not keep the process alive past the graceful stop")
    void stuckRequestDoesNotHoldTheProcess(@TempDir Path directory) throws Exception {
        Map<String, String> properties = EngineProperties.postgres(database, "test-proj");
        properties.put("app.schemas", "tenant");
        int port = FreePort.find();
        Process engine = start(port, directory.resolve("engine.log").toFile(), properties);
        try (Connection lock = connect()) {
            awaitListening(port);
            lockProducts(lock);
            client.sendAsync(query(port), BodyHandlers.ofString());
            awaitBlockedQuery();

            engine.toHandle().destroy();

            assertExits(engine, STOP_LIMIT_SECONDS);
            lock.rollback();
        } finally {
            engine.destroyForcibly();
        }
    }

    @Test
    @DisplayName("kept: SIGTERM while the engine is still starting ends it")
    void stopDuringStartUp(@TempDir Path directory) throws Exception {
        File log = directory.resolve("engine.log").toFile();
        int port = FreePort.find();
        Process engine = start(port, log, EngineProperties.unreachableDatabase("test-proj"));
        try {
            Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> log.length() > 0);
            assertThat(listens(port)).as("still starting").isFalse();

            engine.toHandle().destroy();

            assertExits(engine, 15);
        } finally {
            engine.destroyForcibly();
        }
    }

    @Test
    @DisplayName("SIGTERM closes a live socket with 1012")
    void sigtermClosesLiveSocketsWith1012(@TempDir Path directory) throws Exception {
        int port = FreePort.find();
        File log = directory.resolve("engine.log").toFile();
        Process engine = start(port, log, EngineProperties.unreachableDatabase("test-proj"));
        try {
            awaitListening(port);
            try (RawWebSocket socket = RawWebSocket.connect(URI.create("http://localhost:" + port + "/"),
                    "/test-proj/graphql", "{\"type\":\"connection_init\",\"payload\":{}}")) {
                assertThat(socket.handshakeAnswer()).startsWith("HTTP/1.1 101");
                assertThat(socket.readFrame().text()).isEqualTo("{\"type\":\"connection_ack\"}");

                engine.destroy();

                RawWebSocket.Frame frame = socket.readFrame();
                assertThat(frame.opcode()).isEqualTo(RawWebSocket.CLOSE);
                assertThat(frame.closeCode()).isEqualTo(1012);
                socket.sendClose(1012);
            }
            assertExits(engine, STOP_LIMIT_SECONDS);
        } finally {
            engine.destroyForcibly();
        }
    }

    private static Process start(int port, File log, Map<String, String> properties) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path")));
        properties.put("micronaut.server.port", Integer.toString(port));
        properties.put("app.nats.enabled", "false");
        properties.forEach((key, value) -> command.add("-D" + key + "=" + value));
        command.add(ExcalibaseGraphqlApplication.class.getName());
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
    }

    private static void assertExits(Process engine, int seconds) throws InterruptedException {
        assertThat(engine.waitFor(seconds, TimeUnit.SECONDS)).as("the process ends").isTrue();
        assertThat(engine.exitValue()).isEqualTo(TERMINATED);
    }

    private static void awaitListening(int port) {
        Awaitility.await().atMost(Duration.ofSeconds(90)).until(() -> listens(port));
    }

    private static boolean listens(int port) {
        try (Socket _ = new Socket("localhost", port)) {
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    private static HttpRequest query(int port) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/test-proj/graphql"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"{ tenantProducts { name } }\"}"))
                .build();
    }

    /** A new client each time: a connection kept from before the stop is not a new request's way in. */
    private static boolean serves(int port) throws InterruptedException {
        return status(URI.create("http://localhost:" + port + "/test-proj/api/v1/nothing")) != 503;
    }

    private static boolean ready(int management) throws InterruptedException {
        return status(URI.create("http://localhost:" + management + "/actuator/health/readiness")) == 200;
    }

    private static int status(URI uri) throws InterruptedException {
        try (HttpClient fresh = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).build();
            return fresh.send(request, BodyHandlers.discarding()).statusCode();
        } catch (IOException _) {
            return 503;
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
    }

    private static void lockProducts(Connection lock) throws SQLException {
        lock.setAutoCommit(false);
        try (Statement statement = lock.createStatement()) {
            statement.execute("LOCK TABLE tenant.products IN ACCESS EXCLUSIVE MODE");
        }
    }

    private static void awaitBlockedQuery() {
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> {
            try (Connection connection = connect(); Statement statement = connection.createStatement();
                 ResultSet waiting = statement.executeQuery(
                         "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")) {
                waiting.next();
                return waiting.getInt(1) > 0;
            }
        });
    }
}
