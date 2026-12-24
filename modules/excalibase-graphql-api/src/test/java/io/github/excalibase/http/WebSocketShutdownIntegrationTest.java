package io.github.excalibase.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.RawWebSocket;
import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.server.EmbeddedServer;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An engine that stops (scale-down, update) closes every live socket with 1012 so that clients know to connect again,
 * instead of cutting the connection, which they see as 1006 (EXC-1197).
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class WebSocketShutdownIntegrationTest {

    private static final int SOCKETS_PER_ENDPOINT = 6;

    private static Map<String, Object> properties() {
        Map<String, Object> properties = new java.util.HashMap<>(EngineProperties.unreachableDatabase("test-proj"));
        properties.put("app.nats.enabled", "false");
        properties.put("app.websocket.max-per-client-percent", "100");
        properties.put("app.websocket.shutdown-spread-seconds", "2");
        return properties;
    }

    @Test
    @DisplayName("stopping the engine closes every open socket, on both endpoints, with 1012 and spread over time")
    void everyOpenSocketIsClosedWith1012() throws Exception {
        ApplicationContext context = ApplicationContext.run(properties(), "test");
        List<RawWebSocket> sockets = new ArrayList<>();
        try {
            EmbeddedServer server = context.getBean(EmbeddedServer.class).start();
            URI base = URI.create("http://localhost:" + server.getPort() + "/");
            for (int i = 0; i < SOCKETS_PER_ENDPOINT; i++) {
                sockets.add(open(base, "/test-proj/graphql", "{\"type\":\"connection_init\",\"payload\":{}}"));
                sockets.add(open(base, "/test-proj/api/v1/realtime", null));
            }
            for (int i = 0; i < sockets.size(); i += 2) {
                assertThat(sockets.get(i).readFrame().text()).isEqualTo("{\"type\":\"connection_ack\"}");
            }

            long start = System.nanoTime();
            CompletableFuture<Void> stopping = CompletableFuture.runAsync(context::stop);
            // One reader per socket: with fewer, a close is noticed only when its reader is free.
            List<CompletableFuture<Long>> closedAt = sockets.stream().map(socket -> CompletableFuture.supplyAsync(
                    () -> millisToRestartClose(socket, start), Thread::startVirtualThread)).toList();

            List<Long> times = closedAt.stream().map(CompletableFuture::join).sorted().toList();
            assertThat(times.getLast() - times.getFirst()).as("closes are spread").isGreaterThan(1000);
            assertThat(times.getLast()).isLessThan(10_000);
            stopping.get(20, TimeUnit.SECONDS);
        } finally {
            for (RawWebSocket socket : sockets) {
                socket.close();
            }
            context.close();
        }
    }

    private static RawWebSocket open(URI base, String path, String firstText) throws IOException {
        RawWebSocket socket = RawWebSocket.connect(base, path, firstText);
        assertThat(socket.handshakeAnswer()).startsWith("HTTP/1.1 101");
        return socket;
    }

    private static long millisToRestartClose(RawWebSocket socket, long start) {
        try {
            RawWebSocket.Frame frame = socket.readFrame();
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(frame.opcode()).isEqualTo(RawWebSocket.CLOSE);
            assertThat(frame.closeCode()).isEqualTo(1012);
            assertThat(frame.closeReason()).isEqualTo("server_restarting");
            socket.sendClose(1012);
            return millis;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
