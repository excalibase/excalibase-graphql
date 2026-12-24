package io.github.excalibase.security;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The engine's copy of the revoked API key list (EXC-1221). */
class RevokedKeysTest {

    private static final Instant REVOKED = Instant.parse("2026-12-24T10:00:00Z");
    private static final String LIST = "{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"2026-12-24T10:00:00.5Z\"}]}";

    private final List<String> asked = new ArrayList<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private HttpServer platform;
    private volatile int status = 200;
    private volatile String body = LIST;
    private long now = REVOKED.toEpochMilli();
    private RevokedKeys keys;

    @BeforeEach
    void serve() throws IOException {
        platform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        platform.createContext("/api/revoked-api-keys", exchange -> {
            asked.add(exchange.getRequestHeaders().getFirst("Authorization") + " "
                    + exchange.getRequestHeaders().getFirst("If-None-Match"));
            byte[] answer = status == 200 ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
            exchange.getResponseHeaders().add("ETag", "\"v1\"");
            exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        platform.start();
        keys = new RevokedKeys("http://127.0.0.1:" + platform.getAddress().getPort() + "/api",
                new TokenFileSource(null, "svc"), () -> now, meters);
    }

    @AfterEach
    void stop() {
        platform.stop(0);
        keys.close();
    }

    private static JwtClaims claims(String project, long keyId, Instant issuedAt) {
        return new JwtClaims(null, project, "acme", null, "", "anon", null, "public", keyId,
                java.util.Map.of("iat", java.util.Date.from(issuedAt)));
    }

    private boolean refused(long keyId, Instant issuedAt) {
        return keys.revoked(claims("p1", keyId, issuedAt));
    }

    @Test
    @DisplayName("before the list was read, everything is accepted")
    void noListAccepts() {
        assertThat(refused(4, REVOKED.minusSeconds(60))).isFalse();
    }

    @Test
    @DisplayName("a listed key refuses its own project's tokens issued before the revoke, and no other")
    void refusesOnlyWhatIsListed() {
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(refused(4, REVOKED.plusSeconds(20))).isTrue();
        assertThat(refused(4, REVOKED.plusSeconds(60))).isFalse();
        assertThat(refused(5, REVOKED.minusSeconds(60))).isFalse();
        assertThat(keys.revoked(claims("p2", 4, REVOKED.minusSeconds(60)))).isFalse();
        assertThat(asked).containsExactly("Bearer svc null");
    }

    @Test
    @DisplayName("an unchanged answer keeps the rows and counts as read")
    void unchanged() {
        keys.refresh();
        status = 304;
        now += 60_000;
        keys.refresh();

        assertThat(asked).last().isEqualTo("Bearer svc \"v1\"");
        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isZero();
    }

    @Test
    @DisplayName("a platform that cannot answer leaves the rows, and the list ages")
    void platformDown() {
        keys.refresh();
        now += 90_000;
        status = 503;
        keys.refresh();
        status = 200;
        body = "not json";
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isEqualTo(90);
    }

    @Test
    @DisplayName("a platform that answers 404 is a list that cannot be read, never an empty one")
    void notFoundIsNotAnEmptyList() {
        status = 404;
        now += 70_000;
        keys.refresh();
        assertThat(age()).isEqualTo(70);

        status = 200;
        keys.refresh();
        status = 404;
        now += 90_000;
        keys.refresh();
        assertThat(refused(4, REVOKED.minusSeconds(60))).isTrue();
        assertThat(age()).isEqualTo(90);
    }

    @Test
    @DisplayName("a row that left the list is forgotten")
    void rowsFallOff() {
        keys.refresh();
        body = "{\"keys\":[]}";
        keys.refresh();

        assertThat(refused(4, REVOKED.minusSeconds(60))).isFalse();
    }

    private double age() {
        return meters.get("excalibase.apikey.revoked.list.age").gauge().value();
    }
}
