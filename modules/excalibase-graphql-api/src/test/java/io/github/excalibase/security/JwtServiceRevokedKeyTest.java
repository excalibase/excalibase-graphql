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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
        when(keys.revoked(eq("proj_1"), eq(9L), any())).thenReturn(true);

        assertThatThrownBy(() -> service.verify(token)).isInstanceOf(JwtVerificationException.class);
    }

    @Test
    @DisplayName("a signed-in user's token was made by no key and passes")
    void aUserTokenPasses() throws Exception {
        assertThat(service.verify(token(null)).projectId()).isEqualTo("proj_1");
    }
}
