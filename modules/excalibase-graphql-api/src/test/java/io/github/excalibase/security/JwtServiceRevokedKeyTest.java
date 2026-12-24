package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Every place a token is verified refuses one whose API key was revoked (EXC-1221). */
class JwtServiceRevokedKeyTest {

    private final KeyPair pair = keyPair();
    private final RevokedKeys keys = mock(RevokedKeys.class);
    private final JwtService service = new JwtService((ECPublicKey) pair.getPublic())
            .requireAudience(false, null)
            .revokedKeys(keys);

    private static KeyPair keyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String token(Long keyId) throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .subject("apikey")
                .claim("projectId", "proj_1")
                .claim("orgSlug", "acme")
                .claim("role", "anon")
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(600)));
        if (keyId != null) {
            claims.claim("keyId", keyId);
        }
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims.build());
        signed.sign(new ECDSASigner((ECPrivateKey) pair.getPrivate()));
        return signed.serialize();
    }

    @Test
    void aRevokedKeysTokenIsRefused() throws Exception {
        String token = token(9L);
        when(keys.revoked(argThat((JwtClaims claims) -> claims.keyId() == 9L))).thenReturn(true);

        assertThatThrownBy(() -> service.verify(token)).isInstanceOf(JwtVerificationException.class);
    }

    @Test
    @DisplayName("a verifier the metadata document supplies is held to the list too")
    void aDocumentVerifiedTokenIsRefused() {
        JwtClaims claims = new JwtClaims(null, "proj_1", "acme", null, "", "anon", null, "public", 9, Map.of());
        TokenVerifier verifier = mock(TokenVerifier.class);
        when(verifier.verify("t", null)).thenReturn(claims);
        when(keys.revoked(claims)).thenReturn(true);
        JwtService fromDocument = JwtService.documentOnly().documentVerifier(() -> verifier).revokedKeys(keys);

        assertThatThrownBy(() -> fromDocument.verify("t")).isInstanceOf(JwtVerificationException.class);
    }

    @Test
    @DisplayName("a signed-in user's token was made by no key and passes")
    void aUserTokenPasses() throws Exception {
        assertThat(service.verify(token(null)).projectId()).isEqualTo("proj_1");
    }

    @Test
    @DisplayName("closing the service ends the reading of the list, and a service without one closes too")
    void close_endsTheReading() {
        service.close();
        verify(keys).close();

        JwtService without = new JwtService((ECPublicKey) pair.getPublic());
        assertThat(without.revokedKeys()).isNull();
        without.close();
    }
}
