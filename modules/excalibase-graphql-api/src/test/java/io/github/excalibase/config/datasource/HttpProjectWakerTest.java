package io.github.excalibase.config.datasource;

import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.security.TokenFileSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HttpProjectWakerTest {

    private HttpServer server;
    private final List<String> requests = new ArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private HttpProjectWaker answering(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/provision", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                    + " auth=" + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        return new HttpProjectWaker("http://127.0.0.1:" + server.getAddress().getPort() + "/api",
                new TokenFileSource(null, "engine-token"));
    }

    @Test
    @DisplayName("it asks provisioning with the engine's own token, by project")
    void asksWithTheEnginesToken() throws IOException {
        HttpProjectWaker waker = answering(200, "{\"state\":\"awake\"}");

        assertThat(waker.wake("proj-a")).isEqualTo(WakeOutcome.AWAKE);
        assertThat(requests).containsExactly("POST /api/provision/proj-a/wake auth=Bearer engine-token");
    }

    @Test
    @DisplayName("each answer of provisioning is told apart")
    void answersAreToldApart() throws IOException {
        assertThat(answering(200, "{\"state\":\"not_asleep\"}").wake("proj-a")).isEqualTo(WakeOutcome.NOT_ASLEEP);
        stop();
        assertThat(answering(202, "{\"state\":\"waking\"}").wake("proj-a")).isEqualTo(WakeOutcome.WAKING);
    }

    @Test
    @DisplayName("a refusal, a failure or a nonsense answer is 'unavailable', never an exception")
    void failuresAreUnavailable() throws IOException {
        for (int status : new int[] {401, 403, 404, 409, 500, 502, 503}) {
            assertThat(answering(status, "{\"error\":\"x\"}").wake("proj-a")).as("status %d", status)
                    .isEqualTo(WakeOutcome.UNAVAILABLE);
            stop();
        }
        assertThat(answering(200, "not json").wake("proj-a")).isEqualTo(WakeOutcome.UNAVAILABLE);
        stop();
        assertThat(answering(200, "{\"state\":\"surprise\"}").wake("proj-a")).isEqualTo(WakeOutcome.UNAVAILABLE);
    }

    @Test
    @DisplayName("a control plane that cannot be reached is 'unavailable'")
    void unreachable_isUnavailable() {
        HttpProjectWaker waker = new HttpProjectWaker("http://127.0.0.1:1/api", new TokenFileSource(null, "t"));

        assertThat(waker.wake("proj-a")).isEqualTo(WakeOutcome.UNAVAILABLE);
    }

    @Test
    @DisplayName("a project id that could bend the path is never sent")
    void unsafeProjectIdIsNotSent() throws IOException {
        HttpProjectWaker waker = answering(200, "{\"state\":\"awake\"}");

        for (String bad : new String[] {"../x", "a/b", "a?b", "", "a b", "a%2Fb"}) {
            assertThat(waker.wake(bad)).as(bad).isEqualTo(WakeOutcome.UNAVAILABLE);
        }
        assertThat(requests).isEmpty();
    }
}
