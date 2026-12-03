package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** EXC-17: a retired or compromised signing key is refused within seconds of auth publishing the new key set. */
class JwtServiceKeyRotationTest {

    private static final Duration JWKS_TTL = Duration.ofSeconds(1);
    private static final String USER_ID = "1";

    private record TestKey(String kid, ECPrivateKey privateKey, ECPublicKey publicKey) {
    }

    private HttpServer jwksServer;
    private final AtomicReference<String> published = new AtomicReference<>();
    private TestKey oldKey;
    private TestKey newKey;

    private static TestKey newKey(String kid) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        return new TestKey(kid, (ECPrivateKey) pair.getPrivate(), (ECPublicKey) pair.getPublic());
    }

    private static String jwks(TestKey... keys) {
        ECKey[] ecKeys = new ECKey[keys.length];
        for (int i = 0; i < keys.length; i++) {
            ecKeys[i] = new ECKey.Builder(Curve.P_256, keys[i].publicKey()).keyUse(KeyUse.SIGNATURE)
                    .keyID(keys[i].kid()).build();
        }
        return new JWKSet(List.of(ecKeys)).toString();
    }

    @BeforeEach
    void startJwksServer() throws Exception {
        oldKey = newKey("old-kid");
        newKey = newKey("new-kid");
        published.set(jwks(oldKey));
        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/.well-known/jwks.json", exchange -> {
            byte[] body = published.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jwksServer.start();
    }

    @AfterEach
    void stopJwksServer() {
        jwksServer.stop(0);
    }

    private JwtService service() {
        String url = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/.well-known/jwks.json";
        return new JwtService(url, JWKS_TTL, Duration.ofMillis(200)).requireAudience(false, null);
    }

    private static String token(TestKey key) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject(USER_ID).claim("projectId", "p").claim("role", "user")
                .issuer("excalibase").issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.kid()).build(), claims);
        signed.sign(new ECDSASigner(key.privateKey()));
        return signed.serialize();
    }

    @Test
    void aRetiredKeyIsRefusedWithinSecondsOfTheNewKeySetBeingPublished() throws Exception {
        JwtService service = service();
        String fromOldKey = token(oldKey);
        assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID);

        published.set(jwks(newKey));

        ThrowingCallable verifyOldKey = () -> service.verify(fromOldKey);
        await().atMost(5, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> assertThatThrownBy(verifyOldKey).isInstanceOf(JwtVerificationException.class));
    }

    @Test
    void aPromotedKeyIsAcceptedOnTheFirstTokenThatNamesIt() throws Exception {
        JwtService service = service();
        published.set(jwks(newKey, oldKey));
        String fromNewKey = token(newKey);
        String fromOldKey = token(oldKey);

        await().atMost(5, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS).ignoreExceptions()
                .untilAsserted(() -> assertThat(service.verify(fromNewKey).userId()).isEqualTo(USER_ID));
        assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID);
    }

    @Test
    void theKeysHeldKeepVerifyingWhileTheAuthServiceIsDown() throws Exception {
        JwtService service = service();
        String fromOldKey = token(oldKey);
        jwksServer.stop(0);

        await().during(JWKS_TTL.plusSeconds(1)).atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID));
    }

    /** A token naming a key id nobody publishes is checked against the published keys: a published key's signature still counts. */
    @Test
    void anUnknownKeyIdFallsBackToThePublishedKeysAndAStrangersSignatureStillFails() throws Exception {
        JwtService service = service();
        TestKey stranger = newKey("old-kid");
        String signedByAPublishedKeyUnderAGhostKid = token(new TestKey("ghost-kid", oldKey.privateKey(), oldKey.publicKey()));
        String signedByAStrangerUnderAPublishedKid = token(stranger);
        String signedByAStrangerUnderAGhostKid = token(new TestKey("ghost-kid", stranger.privateKey(), stranger.publicKey()));

        assertThat(service.verify(signedByAPublishedKeyUnderAGhostKid).userId()).isEqualTo(USER_ID);
        assertThatThrownBy(() -> service.verify(signedByAStrangerUnderAPublishedKid)).isInstanceOf(JwtVerificationException.class);
        assertThatThrownBy(() -> service.verify(signedByAStrangerUnderAGhostKid)).isInstanceOf(JwtVerificationException.class);
    }

    /** Pinned through the service itself: keys the engine cannot refresh for the bound are refused, every token. */
    @Test
    void everyTokenIsRefusedOnceTheKeysPassTheBoundWithAuthUnreachable() throws Exception {
        long[] now = {0};
        String url = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/.well-known/jwks.json";
        JwtService service = new JwtService(url, JWKS_TTL, Duration.ofMillis(200), () -> now[0]).requireAudience(false, null);
        String fromOldKey = token(oldKey);
        assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID);
        jwksServer.stop(0);

        now[0] = JwtService.KEYS_MAX_STALE.toMillis() - 1_000;
        assertThat(service.verify(fromOldKey).userId()).as("inside the bound the held keys verify").isEqualTo(USER_ID);

        now[0] = JwtService.KEYS_MAX_STALE.toMillis() + 1;
        ThrowingCallable verifyOldKey = () -> service.verify(fromOldKey);
        assertThatThrownBy(verifyOldKey).isInstanceOf(JwtVerificationException.class);
    }
}
