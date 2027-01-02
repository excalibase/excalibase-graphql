package io.github.excalibase;

import com.nimbusds.jose.JOSEException;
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
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A permission rule over another table cannot be sent to the other server, so the rows of a foreign table are
 * written by their place. Such a write never reaches a row outside its condition.
 */
class ForeignTablePermissionWriteIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-fdw-permission";
    private static final String UNTOUCHED = "1old 2old 3old";
    private static final ECPrivateKey KEY;
    private static final HttpServer VAULT;

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-foreign-writes.sql");

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            KEY = (ECPrivateKey) pair.getPrivate();
            VAULT = HttpServer.create(new InetSocketAddress(0), 0);
            byte[] jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) pair.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("k1").build()).toString().getBytes(StandardCharsets.UTF_8);
            VAULT.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            String rule = "{\"_exists\":{\"_table\":\"near.kept\",\"_where\":{\"id\":{\"_eq\":1}}}}";
            String document = PermissionDocs.document(PROJECT, PermissionDocs.entry("near.ev", "user",
                    PermissionDocs.select("{}", "\"*\""), PermissionDocs.update(rule, "{}", "\"*\"", "{}"),
                    PermissionDocs.delete(rule)));
            PermissionDocs.serve(VAULT, PROJECT, () -> document);
            VAULT.start();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        String base = "http://localhost:" + VAULT.getAddress().getPort();
        properties.put("app.schemas", "near");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.insecure-dev-mode", "false");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.auth.jwks-url", base + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", base + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.rls.policy-ttl-ms", "0");
        return properties;
    }

    @Test
    void aPermissionRuleOverAnotherTableIsHeldToTheFilter() {
        database().execute("INSERT INTO near.kept (id, region, note) VALUES (1,'a','old') ON CONFLICT DO NOTHING");
        database().execute("TRUNCATE far.ev");
        database().execute("INSERT INTO far.ev (id, region, note) VALUES (1,'a','old'),(2,'b','old'),(3,'c','old')");
        assertRefused(rest("PATCH", "ev?id=eq.1", "{\"note\":\"NEW\"}"));
        assertRefused(rest("DELETE", "ev?id=eq.1", null));
        assertRefused(graphql("mutation { updateNearEv(where: {id: {eq: 1}}, input: {note: \"NEW\"}) { id } }"));
        assertRefused(graphql("mutation { deleteFromNearEvCollection(filter: {id: {eq: 1}}, atMost: 1) { id } }"));
    }

    private void assertRefused(HttpAnswer answer) {
        assertThat(database().queryForObject("SELECT string_agg(id || note, ' ' ORDER BY id) FROM far.ev", String.class))
                .as(answer.status() + " " + answer.body()).isEqualTo(UNTOUCHED);
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains("foreign table");
    }

    private HttpAnswer rest(String method, String path, String body) {
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Authorization", bearer(), "Accept-Profile",
                "near", "Content-Profile", "near", "Prefer", "return=minimal", "Content-Type", "application/json");
    }

    private HttpAnswer graphql(String query) {
        return http.postJson("/" + PROJECT + "/graphql", Map.of("query", query), "Authorization", bearer());
    }

    private static String bearer() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("u-1").claim("projectId", PROJECT).claim("role", "user")
                .claim("scope", "authenticated").audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z"))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        try {
            signed.sign(new ECDSASigner(KEY));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return "Bearer " + signed.serialize();
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
