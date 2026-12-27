package io.github.excalibase.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.http.FakeControlPlane;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A silent control plane changes nothing about which keys are refused. */
class SilentControlPlaneKeysTest {

    private static final Instant REVOKED = Instant.parse("2026-12-24T10:00:00Z");
    private static final String LIST =
            "{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"2026-12-24T10:00:00Z\"}]}";

    @Test
    @DisplayName("a revoked key stays refused while the read of the list is never answered")
    void revokedKey_staysRefused() throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane();
             RevokedKeys keys = new RevokedKeys(controlPlane.url(), new TokenFileSource(null, "svc"),
                     REVOKED::toEpochMilli, new SimpleMeterRegistry())) {
            controlPlane.answers(200, LIST);
            keys.refresh();
            controlPlane.silent();

            keys.refresh();

            assertThat(keys.revoked("p1", 4, REVOKED.minusSeconds(60))).isTrue();
        }
    }

    @Test
    @DisplayName("a key signed with the wrong secret is refused without asking the control plane")
    void wrongKey_isRefused() throws JOSEException {
        SignedJWT token = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .claim("projectId", "p1").expirationTime(Date.from(Instant.now().plusSeconds(60))).build());
        token.sign(new MACSigner("another-secret-another-secret-another"));
        JwtService service = new JwtService("the-right-secret-the-right-secret-000");

        String serialized = token.serialize();

        assertThatThrownBy(() -> service.verify(serialized, "p1"))
                .isInstanceOf(JwtVerificationException.class);
    }
}
