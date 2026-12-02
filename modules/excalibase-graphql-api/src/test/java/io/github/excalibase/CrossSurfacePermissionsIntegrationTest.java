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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.excalibase.PermissionDocs.OWNED;
import static io.github.excalibase.PermissionDocs.entry;
import static io.github.excalibase.PermissionDocs.insert;
import static io.github.excalibase.PermissionDocs.select;
import static io.github.excalibase.PermissionDocs.update;
import static io.github.excalibase.support.Expect.content;
import static io.github.excalibase.support.Expect.jsonPath;
import static io.github.excalibase.support.Expect.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * One permission document, every surface (EXC-730): a rule that holds on GraphQL must hold on REST, and
 * the other way round. Each test states a rule once and drives it through both doors, so a surface that
 * forgets the rule turns the test red even when the other one still enforces it.
 */
class CrossSurfacePermissionsIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-cross-surface";
    private static final String ROLE = "user";
    private static final String CALLER = "u-1";
    private static final String COLUMNS = "[\"id\",\"owner_id\",\"title\"]";
    private static final String NOTES = "public.notes";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicReference<String> PERMISSIONS = new AtomicReference<>();
    private static final AtomicLong VERSION = new AtomicLong();

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-cross-surface.sql");

    static ECPrivateKey privateKey;
    static HttpServer mockVault;
    static int mockVaultPort;

    static {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keyPair = gen.generateKeyPair();
            privateKey = (ECPrivateKey) keyPair.getPrivate();
            mockVault = HttpServer.create(new InetSocketAddress(0), 0);
            mockVaultPort = mockVault.getAddress().getPort();
            String jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keyPair.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("k1").build()).toString();
            mockVault.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] payload = jwks.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
                exchange.getResponseBody().close();
            });
            PermissionDocs.serve(mockVault, PROJECT, PERMISSIONS::get);
            mockVault.start();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to set up mock vault", e);
        }
    }

    @AfterAll
    static void teardown() {
        if (mockVault != null) mockVault.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", postgres.getJdbcUrl());
        properties.put("spring.datasource.username", postgres.getUsername());
        properties.put("spring.datasource.password", postgres.getPassword());
        properties.put("app.database-type", "postgres");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.auth.jwks-url", "http://localhost:" + mockVaultPort + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", "http://localhost:" + mockVaultPort + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.rls.policy-ttl-ms", "0");
        return properties;
    }

    private static void permit(String... entries) {
        PERMISSIONS.set(PermissionDocs.document(PROJECT, VERSION.incrementAndGet(), entries));
    }

    @BeforeEach
    void noPermissions() throws SQLException {
        permit();
        try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            db.createStatement().execute("DELETE FROM notes WHERE id > 2");
            db.createStatement().execute("UPDATE notes SET title = 'mine' WHERE id = 1");
            db.createStatement().execute("UPDATE notes SET title = 'theirs' WHERE id = 2");
        }
    }

    private String jwt(String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(CALLER).claim("userId", CALLER).claim("projectId", PROJECT).claim("role", role).claim("scope", "authenticated")
                .audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z"))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(privateKey));
        return signed.serialize();
    }

    private HttpAnswer graphql(String query) throws Exception {
        return http.post("/" + PROJECT + "/graphql", MAPPER.writeValueAsString(Map.of("query", query)),
                "Authorization", "Bearer " + jwt(ROLE), "Content-Type", "application/json");
    }

    private HttpAnswer anonymousGraphql(String query) throws Exception {
        return http.post("/" + PROJECT + "/graphql", MAPPER.writeValueAsString(Map.of("query", query)),
                "Content-Type", "application/json");
    }

    private HttpAnswer rest(String path) throws Exception {
        return http.get("/" + PROJECT + "/api/v1/" + path, "Authorization", "Bearer " + jwt(ROLE), "Accept-Profile", "public");
    }

    private HttpAnswer anonymousRest(String path) {
        return http.get("/" + PROJECT + "/api/v1/" + path, "Accept-Profile", "public");
    }

    private HttpAnswer restWrite(String method, String path, String body) throws Exception {
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Authorization", "Bearer " + jwt(ROLE),
                "Content-Profile", "public", "Content-Type", "application/json", "Prefer", "return=representation");
    }

    private String stored(String column, int id) throws SQLException {
        try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             ResultSet row = db.createStatement().executeQuery("SELECT " + column + " FROM notes WHERE id = " + id)) {
            return row.next() ? row.getString(1) : null;
        }
    }

    private void ownNotesOnly() {
        permit(entry(NOTES, ROLE, select(OWNED, COLUMNS),
                insert(OWNED, COLUMNS, "{}"),
                update(OWNED, OWNED, "[\"title\"]", "{}"),
                PermissionDocs.delete(OWNED)));
    }

    @Test
    void aRowFilter_holdsOnEverySelectShape() throws Exception {
        ownNotesOnly();

        graphql("{ publicNotes { id } }").expect(jsonPath("$.data.publicNotes.length()").value(1));
        graphql("{ publicNotes(where: { id: { eq: 2 } }) { id } }").expect(jsonPath("$.data.publicNotes.length()").value(0));
        graphql("{ publicNotesConnection(first: 10) { edges { node { id } } } }")
                .expect(jsonPath("$.data.publicNotesConnection.edges.length()").value(1));
        rest("notes").expect(jsonPath("$.data.length()").value(1));
        rest("notes?id=eq.2").expect(jsonPath("$.data.length()").value(0));
        rest("notes?id=in.(1,2)").expect(jsonPath("$.data.length()").value(1));
        rest("notes?or=(id.eq.2,id.eq.1)").expect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void aHiddenColumn_cannotBeReadFilteredOrOrderedByOnEitherSurface() throws Exception {
        ownNotesOnly();

        graphql("{ publicNotes { id secret } }").expect(jsonPath("$.errors[0].message", containsString("secret")));
        graphql("{ publicNotes(where: { secret: { eq: \"my-secret\" } }) { id } }")
                .expect(jsonPath("$.errors[0].message", containsString("secret")));
        graphql("{ publicNotes(orderBy: { secret: ASC }) { id } }")
                .expect(jsonPath("$.errors[0].message", containsString("secret")));
        rest("notes?select=id,secret").expect(status().isBadRequest());
        rest("notes?secret=eq.my-secret").expect(status().isBadRequest());
        rest("notes?order=secret.asc").expect(status().isBadRequest());
        rest("notes").expect(content().string(not(containsString("my-secret"))));
    }

    @Test
    void anUpdateAndADelete_reachOnlyTheCallersRowsOnEverySurface() throws Exception {
        ownNotesOnly();

        graphql("mutation { updatePublicNotes(where: { id: { eq: 2 } }, input: { title: \"pwned\" }) { id } }")
                .expect(jsonPath("$.data.updatePublicNotes.length()").value(0));
        restWrite("PATCH", "notes?id=eq.2", "{\"title\":\"pwned\"}").expect(jsonPath("$.data.length()").value(0));
        graphql("mutation { deletePublicNotes(where: { id: { eq: 2 } }) { id } }")
                .expect(jsonPath("$.data.deletePublicNotes.length()").value(0));
        restWrite("DELETE", "notes?id=eq.2", null).expect(jsonPath("$.data.length()").value(0));
        assertThat(stored("title", 2)).isEqualTo("theirs");

        graphql("mutation { updatePublicNotes(where: { id: { eq: 1 } }, input: { title: \"via graphql\" }) { id } }")
                .expect(jsonPath("$.data.updatePublicNotes.length()").value(1));
        assertThat(stored("title", 1)).isEqualTo("via graphql");
        restWrite("PATCH", "notes?id=eq.1", "{\"title\":\"via rest\"}").expect(jsonPath("$.data.length()").value(1));
        assertThat(stored("title", 1)).isEqualTo("via rest");
    }

    @Test
    void aColumnOutsideTheUpdateList_isRefusedOnEverySurface() throws Exception {
        ownNotesOnly();

        graphql("mutation { updatePublicNotes(where: { id: { eq: 1 } }, input: { owner_id: \"u-2\" }) { id } }")
                .expect(jsonPath("$.errors[0].message", containsString("owner_id")));
        assertThat(restWrite("PATCH", "notes?id=eq.1", "{\"owner_id\":\"u-2\"}").status()).isGreaterThanOrEqualTo(400);
        assertThat(stored("owner_id", 1)).isEqualTo("u-1");
    }

    @Test
    void anInsertForSomeoneElse_failsTheCheckOnEverySurface() throws Exception {
        ownNotesOnly();

        HttpAnswer viaGraphql = graphql("mutation { createPublicNotes(input: { id: 10, owner_id: \"u-2\", title: \"forged\" }) { id } }");
        assertThat(viaGraphql.body()).contains("errors");
        HttpAnswer viaRest = restWrite("POST", "notes", "{\"id\":11,\"owner_id\":\"u-2\",\"title\":\"forged\"}");
        assertThat(viaRest.status()).isGreaterThanOrEqualTo(400);
        assertThat(stored("title", 10)).isNull();
        assertThat(stored("title", 11)).isNull();
    }

    @Test
    void aCallerWithNoPermissions_seesNothingOnEverySurface() throws Exception {
        graphql("{ publicNotes { id } }").expect(jsonPath("$.errors[0].message", containsString("publicNotes")));
        rest("notes").expect(status().isNotFound());
        anonymousGraphql("{ publicNotes { id } }").expect(jsonPath("$.errors[0].message", containsString("publicNotes")));
        anonymousRest("notes").expect(status().isNotFound());
    }
}
