package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;

/** A signing key and the verifier that trusts it, for tests that need tokens of chosen projects. */
final class ProjectTokens {

    static final String AUD_PREFIX = "excalibase:";

    private final ECPrivateKey privateKey;
    private final ECPublicKey publicKey;

    ProjectTokens() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            privateKey = (ECPrivateKey) pair.getPrivate();
            publicKey = (ECPublicKey) pair.getPublic();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    JwtService verifier(boolean requireAudience) {
        return new JwtService(publicKey).requireAudience(requireAudience, AUD_PREFIX);
    }

    /** A signed token whose {@code projectId} claim is {@code claimed} and whose audience covers {@code audience}. */
    String token(String claimed, String audience) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("42").claim("projectId", claimed)
                    .claim("role", "user").audience(AUD_PREFIX + audience)
                    .expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
            SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
            signed.sign(new ECDSASigner(privateKey));
            return signed.serialize();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    String tokenFor(String project) {
        return token(project, project);
    }
}
