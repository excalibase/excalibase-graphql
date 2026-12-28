package io.github.excalibase.config.ws;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.RevokedKeys;
import io.github.excalibase.security.TokenFileSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A socket cannot connect with an ended sign-in, and an open one closes within ten seconds of the list naming it. */
class EndedSessionSocketsCloseTest {

    private static final String SECRET = "a-test-secret-a-test-secret-a-test-000";
    private static final String ENDED = "3f1c6f0a-1b2d-4c55-9a11-0d6b2f7e9c01";
    private static final String OTHER = "8a0e2b4c-77d1-4f0e-b2aa-5c9d1e3f4a02";

    private final WsRuntime runtime = WsRuntime.inline();
    private final JwtService service = new JwtService(SECRET).requireAudience(false, null);
    private FakeControlPlane platform;

    @BeforeEach
    void follow() throws Exception {
        platform = new FakeControlPlane();
        list("[]");
        RevokedKeys keys = new RevokedKeys(platform.url(), new TokenFileSource(null, "svc"),
                System::currentTimeMillis, new SimpleMeterRegistry());
        service.revokedKeys(keys);
        keys.start();
    }

    @AfterEach
    void stop() {
        service.close();
        platform.close();
    }

    private void list(String sessions) {
        platform.answers(200, "{\"keys\":[],\"sessions\":" + sessions + "}");
    }

    private static String bearer(String sessionId) throws Exception {
        SignedJWT signed = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .subject("42")
                .claim("projectId", "p1")
                .claim("role", "user")
                .claim("session_id", sessionId)
                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                .build());
        signed.sign(new MACSigner(SECRET));
        return "Bearer " + signed.serialize();
    }

    private static Map<String, Object> attributes() {
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "p1");
        return attributes;
    }

    private WsSession open(String id, String sessionId) throws Exception {
        Map<String, Object> attributes = attributes();
        WsSessionAuth.onConnectionInit(service, true, Map.of("Authorization", bearer(sessionId)), attributes);
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(attributes);
        assertThat(runtime.admit(session)).isTrue();
        return session;
    }

    @Test
    @DisplayName("only the ended sign-in's open socket closes, in under ten seconds, and it cannot connect again")
    void onlyTheEndedSignInsSocketCloses() throws Exception {
        WsSession ended = open("ended", ENDED);
        WsSession other = open("other", OTHER);
        runtime.watchRevokedKeys(service);

        list("[\"" + ENDED + "\"]");

        verify(ended, timeout(10_000)).close(WsClose.TOKEN_EXPIRED);
        verify(other, never()).close(any());
        String old = bearer(ENDED);
        Map<String, Object> payload = Map.of("Authorization", old);
        Map<String, Object> fresh = attributes();
        Map<String, String> noQuery = Map.of();
        assertThatThrownBy(() -> WsSessionAuth.onConnectionInit(service, true, payload, fresh))
                .isInstanceOf(WsSessionAuth.Failure.class);
        assertThatThrownBy(() -> WsSessionAuth.onHandshake(service, old, noQuery, "p1", fresh))
                .isInstanceOf(WsSessionAuth.Failure.class);
    }

    @Test
    @DisplayName("a platform that stops answering leaves the ended sign-in refused")
    void aSilentPlatformKeepsTheSessions() throws Exception {
        list("[\"" + ENDED + "\"]");
        WsSession ended = open("ended", OTHER);
        String old = bearer(ENDED);
        Map<String, Object> payload = Map.of("Authorization", old);
        Map<String, Object> fresh = attributes();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                assertThatThrownBy(() -> WsSessionAuth.onConnectionInit(service, true, payload, fresh))
                        .isInstanceOf(WsSessionAuth.Failure.class));
        int asked = platform.asked();
        platform.silent();

        // one read hangs past its four seconds, and the next begins
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(25))
                .until(() -> platform.asked() >= asked + 2);

        assertThatThrownBy(() -> WsSessionAuth.onConnectionInit(service, true, payload, fresh))
                .isInstanceOf(WsSessionAuth.Failure.class);
        verify(ended, never()).close(any());
    }
}
