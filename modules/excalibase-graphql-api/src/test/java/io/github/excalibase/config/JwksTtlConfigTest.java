package io.github.excalibase.config;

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
import io.github.excalibase.metadata.EngineAuth;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.JwtVerificationException;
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

/** EXC-17: the JWKS lifetime the engine boots with is read in seconds and decides when a retired key goes. */
class JwksTtlConfigTest {

    private static final String USER_ID = "1";
    private static final int TTL_SECONDS = 11;

    private record TestKey(String kid, ECPrivateKey privateKey, ECPublicKey publicKey) {
    }

    private final AtomicReference<String> published = new AtomicReference<>();
    private HttpServer jwksServer;
    private TestKey oldKey;
    private TestKey newKey;

    private static TestKey key(String kid) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        return new TestKey(kid, (ECPrivateKey) pair.getPrivate(), (ECPublicKey) pair.getPublic());
    }

    private static String jwks(TestKey key) {
        ECKey ecKey = new ECKey.Builder(Curve.P_256, key.publicKey()).keyUse(KeyUse.SIGNATURE).keyID(key.kid()).build();
        return new JWKSet(List.of(ecKey)).toString();
    }

    @BeforeEach
    void startJwksServer() throws Exception {
        oldKey = key("old-kid");
        newKey = key("new-kid");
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

    private static String token(TestKey key) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject(USER_ID).claim("projectId", "p").claim("role", "user")
                .issuer("excalibase").issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.kid()).build(), claims);
        signed.sign(new ECDSASigner(key.privateKey()));
        return signed.serialize();
    }

    private SecurityProperties security() {
        String url = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/.well-known/jwks.json";
        return new SecurityProperties(true, new SecurityProperties.Auth(url, "", null, false, null), null);
    }

    @Test
    void theConfiguredTtlInSecondsDecidesWhenAConfigBuiltServiceDropsARetiredKey() throws Exception {
        JwtService service = new AppConfig().jwtService(security(), TTL_SECONDS, null, EngineAuth.NONE, "");
        String fromOldKey = token(oldKey);
        assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID);

        published.set(jwks(newKey));

        await().during(Duration.ofSeconds(5)).atMost(8, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(service.verify(fromOldKey).userId()).isEqualTo(USER_ID));
        ThrowingCallable verifyOldKey = () -> service.verify(fromOldKey);
        await().atMost(15, TimeUnit.SECONDS).pollInterval(250, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> assertThatThrownBy(verifyOldKey).isInstanceOf(JwtVerificationException.class));
    }

    @Test
    void theRetiredMinutesSettingIsRefusedAtBootWithTheNewName() {
        SecurityProperties security = security();
        AppConfig config = new AppConfig();

        assertThatThrownBy(() -> config.jwtService(security, 30, null, EngineAuth.NONE, "5"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jwks-ttl-minutes")
                .hasMessageContaining("jwks-ttl-seconds");
    }
}
