package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceHmacTest {

    // EXC-11: these cases predate audience binding and exercise signature,
    // algorithm, issuer and claim-extraction behaviour, so they opt out of
    // the audience requirement. JwtServiceAudienceTest covers it directly.

    private static final String SECRET = "this-secret-must-be-at-least-32-chars-long";
    private static final String SECRET2 = "a-different-32-char-secret-for-tests-xyz";

    private String signHmac(String secret, JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(secret.getBytes()));
        return jwt.serialize();
    }

    @Test
    @DisplayName("a refusal names no class, though a WebSocket handshake answers its words")
    void refusalsNameNoClass() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet numberForText = new JWTClaimsSet.Builder()
                .subject("42")
                .claim("projectId", 5)
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build();

        for (String token : java.util.List.of(signHmac(SECRET, numberForText), "not-a-token", "e30.e30.e30",
                "eyJhbGciOjF9.e30.e30", "W10.e30.e30")) {
            assertThatThrownBy(() -> svc.verify(token))
                    .isInstanceOf(JwtVerificationException.class)
                    .satisfies(refused -> assertThat(refused.getMessage())
                            .doesNotContainPattern("java\\.|Exception|\\bclass |com\\.|\\.java"));
        }
    }

    @Test
    @DisplayName("HMAC constructor rejects a short secret")
    void hmacCtor_shortSecret_throws() {
        assertThatThrownBy(() -> new JwtService("too-short"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 characters");
    }

    @Test
    @DisplayName("HMAC constructor rejects a null secret")
    void hmacCtor_nullSecret_throws() {
        assertThatThrownBy(() -> new JwtService((String) null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("HMAC-signed token with valid signature verifies successfully")
    void hmac_validToken_verifies() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("42")
                .claim("email", "user@example.com")
                .claim("projectId", "p1")
                .claim("role", "admin")
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build();
        String token = signHmac(SECRET, claims);

        JwtClaims result = svc.verify(token);

        assertThat(result.userId()).isEqualTo("42");
        assertThat(result.email()).isEqualTo("user@example.com");
        assertThat(result.role()).isEqualTo("admin");
    }

    @Test
    @DisplayName("HMAC token signed with a different secret fails signature verification")
    void hmac_wrongSecret_throws() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("user@example.com")
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build();
        String token = signHmac(SECRET2, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("signature verification failed");
    }

    @Test
    @DisplayName("token without exp claim fails verification for regular users")
    void tokenMissingExp_throws() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("1")
                .build();
        String token = signHmac(SECRET, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("missing required 'exp'");
    }

    @Test
    @DisplayName("an api-key scoped token without exp is refused like any other")
    void apiKeyToken_noExp_isRefused() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("7")
                .claim("scope", "api-key")
                .claim("keyId", 99L)
                .claim("role", "anon")
                .build();
        String token = signHmac(SECRET, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("missing required 'exp'");
    }

    @Test
    @DisplayName("expired token fails verification")
    void expiredToken_throws() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("1")
                .expirationTime(Date.from(Instant.now().minusSeconds(10)))
                .build();
        String token = signHmac(SECRET, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("expired");
    }

    @Test
    @DisplayName("not-yet-valid (nbf in future) token fails verification")
    void notBeforeInFuture_throws() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("1")
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .notBeforeTime(Date.from(Instant.now().plusSeconds(600)))
                .build();
        String token = signHmac(SECRET, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("not yet valid");
    }

    @Test
    @DisplayName("token without userId falls back to sub claim")
    void noUserIdClaim_fallsBackToSub() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("subject-fallback")
                .claim("role", "user")
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build();
        String token = signHmac(SECRET, claims);

        JwtClaims result = svc.verify(token);

        assertThat(result.userId()).isEqualTo("subject-fallback");
    }

    @Test
    @DisplayName("token with neither userId nor sub throws")
    void noSub_throws() throws Exception {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build();
        String token = signHmac(SECRET, claims);

        assertThatThrownBy(() -> svc.verify(token))
                .isInstanceOf(JwtVerificationException.class)
                .hasMessageContaining("Missing required claim: sub");
    }

    @Test
    @DisplayName("malformed token string throws JwtVerificationException")
    void malformedToken_throws() {
        JwtService svc = new JwtService(SECRET).requireAudience(false, null);

        assertThatThrownBy(() -> svc.verify("not-a-real-jwt"))
                .isInstanceOf(JwtVerificationException.class);
    }
}
