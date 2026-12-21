package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static io.github.excalibase.support.Expect.jsonPath;
import static io.github.excalibase.support.Expect.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;

/**
 * EXC-1068: one permission the engine cannot read (an update with no check) used to refuse the project's
 * whole document, so every call of every role answered 503 permissions_unavailable. Now only that rule is
 * denied; every other table and role is served, over real HTTP.
 */
class OneBrokenRuleIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-broken-rule";
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String USER = "user";
    private static final String VIEWER = "viewer";
    private static final String ALL = "\"*\"";
    private static final String DOCS_QUERY = "{ rlsDemoDocs { id } }";
    private static final String UPDATE_WITHOUT_CHECK =
            "\"update\":{\"filter\":" + PermissionDocs.OWNED + ",\"columns\":[\"title\"]}";

    /** The document the platform could store before the fix: a user's update on notes has no check. */
    private static final String PERMISSIONS = PermissionDocs.document(PROJECT,
            PermissionDocs.entry("rls_demo.notes", USER, PermissionDocs.select(PermissionDocs.OWNED, ALL),
                    UPDATE_WITHOUT_CHECK),
            PermissionDocs.entry("rls_demo.docs", USER, PermissionDocs.select(PermissionDocs.OWNED, ALL)),
            PermissionDocs.entry("rls_demo.docs", VIEWER, PermissionDocs.selectAll()));

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-engine-rls.sql");

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ECPrivateKey PRIVATE_KEY;
    private static final HttpServer CONTROL_PLANE;

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keyPair = generator.generateKeyPair();
            PRIVATE_KEY = (ECPrivateKey) keyPair.getPrivate();
            String jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keyPair.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("test-key").build()).toString();
            CONTROL_PLANE = HttpServer.create(new InetSocketAddress(0), 0);
            CONTROL_PLANE.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] bytes = jwks.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            PermissionDocs.serve(CONTROL_PLANE, PROJECT, () -> PERMISSIONS);
            CONTROL_PLANE.start();
        } catch (Exception e) {
            throw new IllegalStateException("setup failed", e);
        }
    }

    @AfterAll
    static void stopControlPlane() {
        CONTROL_PLANE.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        int port = CONTROL_PLANE.getAddress().getPort();
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", postgres.getJdbcUrl());
        properties.put("spring.datasource.username", postgres.getUsername());
        properties.put("spring.datasource.password", postgres.getPassword());
        properties.put("app.database-type", "postgres");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.auth.jwks-url", "http://localhost:" + port + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", "http://localhost:" + port + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.rls.policy-ttl-ms", "0");
        return properties;
    }

    @Test
    void theProjectStillAnswers_forTheRoleWhoseRuleIsBroken() throws Exception {
        graphql(USER, DOCS_QUERY)
                .expect(status().isOk())
                .expect(jsonPath("$.data.rlsDemoDocs", hasSize(2)));
        graphql(USER, "{ rlsDemoNotes { id title } }")
                .expect(status().isOk())
                .expect(jsonPath("$.data.rlsDemoNotes", hasSize(1)));
    }

    @Test
    void anotherRoleAndAnotherTable_areServedAsWritten() throws Exception {
        graphql(VIEWER, DOCS_QUERY)
                .expect(status().isOk())
                .expect(jsonPath("$.data.rlsDemoDocs", hasSize(3)));
    }

    @Test
    void theBrokenUpdate_isDenied_andChangesNothing() throws Exception {
        HttpAnswer answer = graphql(USER, "mutation { updateRlsDemoNotes(where: { id: { eq: 1 } }, "
                + "input: { title: \"hacked\" }) { id title } }");

        assertThat(answer.json().has("errors")).as(answer.body()).isTrue();
        assertThat(answer.json().path("data").path("updateRlsDemoNotes").isMissingNode()
                || answer.json().path("data").path("updateRlsDemoNotes").isNull()).as(answer.body()).isTrue();
        graphql(USER, "{ rlsDemoNotes { title } }")
                .expect(jsonPath("$.data.rlsDemoNotes[0].title").value("alice-note"));
    }

    @Test
    void aRoleWithNoRuleAtAll_isStillRefusedNotOpened() throws Exception {
        HttpAnswer answer = graphql("stranger", DOCS_QUERY);

        assertThat(answer.json().path("data").path("rlsDemoDocs").size()).as(answer.body()).isZero();
    }

    private HttpAnswer graphql(String role, String query) throws Exception {
        return http.post("/" + PROJECT + "/graphql", MAPPER.writeValueAsString(Map.of("query", query)),
                "Authorization", "Bearer " + jwt(role), "Content-Type", "application/json");
    }

    private static String jwt(String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(ALICE).claim("projectId", PROJECT)
                .audience("excalibase:" + PROJECT)
                .claim("role", role).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(PRIVATE_KEY));
        return signed.serialize();
    }
}
