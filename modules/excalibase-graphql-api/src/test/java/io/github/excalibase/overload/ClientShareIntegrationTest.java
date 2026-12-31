package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.excalibase.support.EngineIntegrationTest;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** One greedy client on a real server, and the others beside it. */
class ClientShareIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "test-proj";
    private static final int PLACES = Runtime.getRuntime().availableProcessors() * 8;
    private static final String SLOW_CALL = "GET /" + PROJECT + "/slow HTTP/1.1\r\nConnection: close\r\n";

    @Inject
    MeterRegistry meters;

    @Override
    public Map<String, String> getProperties() {
        return Map.ofEntries(
                Map.entry("spring.datasource.url", "jdbc:postgresql://localhost:59999/nonexistent"),
                Map.entry("spring.datasource.username", "fake"),
                Map.entry("spring.datasource.password", "fake"),
                Map.entry("app.project-id", PROJECT),
                Map.entry("app.security.jwt-enabled", "false"),
                Map.entry("management.health.db.enabled", "false"),
                Map.entry("app.security.insecure-dev-mode", "true"),
                Map.entry("app.database-type", "postgres"),
                Map.entry("app.overload.max-connections-per-cpu", "8"),
                Map.entry("app.overload.admission-wait-ms", "100"),
                Map.entry("micronaut.server.port", "-1"),
                Map.entry("test.slow-endpoint", "true"));
    }

    private double placesTaken() {
        return meters.get("tomcat.connections.current").gauge().value();
    }

    /** Calls a case before this one left unanswered would take the places the greedy client is to take. */
    @BeforeEach
    void startsOnAnEmptyServer() {
        await().atMost(Duration.ofSeconds(60)).until(() -> placesTaken() == 0);
    }

    private double refusedForShare() {
        FunctionCounter counter = meters.find("excalibase.connections.client.over.share").functionCounter();
        return counter == null ? 0 : counter.count();
    }

    private Socket send(String forwarded, String request) throws IOException {
        Socket socket = new Socket("localhost", server.getPort());
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write((request + "Host: localhost\r\nX-Forwarded-For: " + forwarded + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    private static String status(Socket socket) throws IOException {
        return new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
    }

    /**
     * The others come once the client holds its share and what it was refused is closed, not while it still connects.
     * Without a share that never happens: the wait ends and the others show what that costs them.
     */
    private void untilTheGreedyOneIsStopped(double refusedBefore) {
        long end = System.nanoTime() + Duration.ofMillis(1800).toNanos();
        await().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(20)).until(() -> System.nanoTime() >= end
                || refusedForShare() - refusedBefore >= PLACES / 2 && placesTaken() < PLACES / 2);
    }

    private void assertOthersAreServed() throws IOException {
        for (int i = 0; i < PLACES / 4; i++) {
            try (Socket other = send("198.51.100." + i, SLOW_CALL)) {
                assertThat(status(other)).isEqualTo("HTTP/1.1 200");
            }
        }
    }

    private static void close(List<Socket> sockets) throws IOException {
        for (Socket socket : sockets) {
            socket.close();
        }
    }

    @Test
    @DisplayName("a client that never finishes its requests leaves the server to the others, and is served again afterwards")
    void aClientThatHoldsAllItCanLeavesRoomForOthers() throws IOException {
        String unfinished = "POST /" + PROJECT + "/slow/upload HTTP/1.1\r\nContent-Length: 5000\r\n";
        double refusedBefore = refusedForShare();
        List<Socket> held = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            Socket socket = send("203.0.113.9", unfinished);
            socket.getOutputStream().write('{');
            held.add(socket);
        }
        untilTheGreedyOneIsStopped(refusedBefore);

        assertOthersAreServed();

        close(held);
        await().untilAsserted(() -> {
            try (Socket again = send("203.0.113.9", SLOW_CALL)) {
                assertThat(status(again)).isEqualTo("HTTP/1.1 200");
            }
        });
    }

    @Test
    @DisplayName("calls that are not answered leave room for others, whatever their sender writes into the header")
    void unansweredCallsLeaveRoomForOthers() throws IOException {
        String call = "GET /" + PROJECT + "/slow/long HTTP/1.1\r\nConnection: close\r\n";
        double refusedBefore = refusedForShare();
        List<Socket> held = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            held.add(send("192.0.2." + i % 250 + ", 203.0.113.9", call));
        }
        untilTheGreedyOneIsStopped(refusedBefore);

        assertOthersAreServed();

        close(held);
    }

    @Test
    @DisplayName("an office's calls find places just after a burst that left every connection open and idle")
    void anOfficeIsServedJustAfterABurst() throws IOException {
        List<Socket> idle = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            // any answered call leaves its connection open and idle
            Socket socket = send("203.0.113.9", "GET /nothing-here HTTP/1.1\r\n");
            assertThat(status(socket)).isEqualTo("HTTP/1.1 404");
            idle.add(socket);
        }
        // longer than the half second after which a connection counts as quiet
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(6))
                .until(() -> idle.stream().noneMatch(Socket::isClosed));

        List<Socket> office = new ArrayList<>();
        for (int i = 0; i < PLACES / 3; i++) {
            office.add(send("10.1.0.1", SLOW_CALL));
        }

        for (Socket caller : office) {
            assertThat(status(caller)).isEqualTo("HTTP/1.1 200");
        }
        close(office);
        close(idle);
    }
}
