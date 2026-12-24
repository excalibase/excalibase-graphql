package io.github.excalibase.config.ws;

import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.RevokedKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An open socket does not outlive the API key its token was made with (EXC-1221). */
class RevokedKeySocketsTest {

    private final WsRuntime runtime = WsRuntime.inline();
    private final RevokedKeys keys = mock(RevokedKeys.class);

    private WsSession socket(long keyId) {
        JwtClaims claims = new JwtClaims(null, "p1", "acme", null, "", "anon", null, "public", keyId, Map.of());
        when(keys.revoked(claims)).thenReturn(keyId == 7);
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s" + keyId);
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "p1");
        attributes.put(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY, claims);
        when(session.getAttributes()).thenReturn(attributes);
        runtime.admit(session);
        return session;
    }

    @Test
    @DisplayName("a revoked key's socket closes as an expired token does, so the SDK signs in again")
    void closesAsExpired() throws java.io.IOException {
        WsSession revoked = socket(7);
        WsSession live = socket(8);

        runtime.closeRevokedKeySockets(keys);

        verify(revoked).close(WsClose.TOKEN_EXPIRED);
        verify(live, never()).close(any());
    }
}
