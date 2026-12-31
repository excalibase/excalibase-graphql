package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.excalibase.support.EngineIntegrationTest;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** With the shipped times: a quiet connection outlives a client's pause, and never keeps a newcomer out. */
class QuietConnectionIntegrationTest extends EngineIntegrationTest {

    private static final int CPUS = Runtime.getRuntime().availableProcessors();
    /** Longer than the half second after which a connection counts as quiet. */
    private static final Duration PAUSE = Duration.ofSeconds(6);

    @Override
    public Map<String, String> getProperties() {
        return Map.ofEntries(
                Map.entry("spring.datasource.url", "jdbc:postgresql://localhost:59999/nonexistent"),
                Map.entry("spring.datasource.username", "fake"),
                Map.entry("spring.datasource.password", "fake"),
                Map.entry("app.project-id", "test-proj"),
                Map.entry("app.security.jwt-enabled", "false"),
                Map.entry("management.health.db.enabled", "false"),
                Map.entry("app.security.insecure-dev-mode", "true"),
                Map.entry("app.database-type", "postgres"),
                Map.entry("app.overload.max-connections-per-cpu", "1"),
                Map.entry("app.overload.max-client-share-percent", "100"),
                Map.entry("micronaut.server.port", "-1"),
                Map.entry("endpoints.all.port", "-1"),
                Map.entry("test.slow-endpoint", "true"));
    }

    private Socket open() throws IOException {
        Socket socket = new Socket("localhost", server.getPort());
        socket.setSoTimeout(5000);
        return socket;
    }

    /** The status line of one request on this connection, or "" when the server has closed it. */
    private static String send(Socket socket) throws IOException {
        socket.getOutputStream().write("GET /test-proj/slow HTTP/1.1\r\nHost: localhost\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII));
        byte[] answer = new byte[4096];
        int length = 0;
        while (length < answer.length) {
            int read = socket.getInputStream().read(answer, length, answer.length - length);
            if (read < 0) {
                break;
            }
            length += read;
            if (new String(answer, 0, length, StandardCharsets.US_ASCII).endsWith("ok")) {
                break;
            }
        }
        return new String(answer, 0, length, StandardCharsets.US_ASCII).lines().findFirst().orElse("");
    }

    /** The pause under test: these clients send nothing for all of it. */
    private static void stayQuiet(List<Socket> clients) {
        await().during(PAUSE).atMost(PAUSE.plusSeconds(5))
                .until(() -> clients.stream().noneMatch(Socket::isClosed));
    }

    @Test
    @DisplayName("a client that pauses 6 seconds sends its next request on the same connection and is answered")
    void pauseOfSixSeconds_keepsTheConnection() throws Exception {
        try (Socket socket = open()) {
            assertThat(send(socket)).contains("200");
            stayQuiet(List.of(socket));
            assertThat(send(socket)).contains("200");
        }
    }

    @Test
    @DisplayName("with every place held by a quiet connection, a new client is still served")
    void everyPlaceQuiet_aNewClientIsServed() throws Exception {
        List<Socket> quiet = new ArrayList<>();
        try {
            for (int i = 0; i < CPUS; i++) {
                quiet.add(open());
                assertThat(send(quiet.get(i))).contains("200");
            }
            stayQuiet(quiet);
            try (Socket newcomer = open()) {
                assertThat(send(newcomer)).contains("200");
            }
        } finally {
            for (Socket socket : quiet) {
                socket.close();
            }
        }
    }
}
