package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.StubControlPlane;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static io.github.excalibase.LinkedDeleteDatabases.execute;
import static io.github.excalibase.LinkedDeleteDatabases.rows;
import static io.github.excalibase.PermissionDocs.OWNED;
import static io.github.excalibase.PermissionDocs.delete;
import static io.github.excalibase.PermissionDocs.entry;
import static io.github.excalibase.PermissionDocs.select;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * EXC-242: a role's permission rules choose which rows its request may delete. The foreign key's rule is the database's
 * own and is not filtered by them: it reaches linked rows the role can neither see nor delete.
 */
abstract class LinkedRowDeletePermissionContract extends EngineIntegrationTest {

    private static final String PROJECT = "proj-linked-delete";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ECKey KEY = generateKey();
    private StubControlPlane controlPlane;

    abstract JdbcDatabaseContainer<?> database();

    abstract String databaseType();

    abstract String schema();

    @Override
    public Map<String, String> getProperties() {
        String owned = select(OWNED, "\"*\"");
        String document = PermissionDocs.document(PROJECT,
                entry(schema() + ".oparent", "user", owned, delete(OWNED)),
                entry(schema() + ".ochild", "user", owned),
                entry(schema() + ".kparent", "user", owned, delete(OWNED)),
                entry(schema() + ".kchild", "user", owned));
        controlPlane = new StubControlPlane()
                .serveJson("/.well-known/jwks.json", new JWKSet(KEY.toPublicJWK()).toString())
                .serveJson("/api/provision/" + PROJECT + "/permissions/", document)
                .start();
        Map<String, String> properties = EngineProperties.datasource(database());
        if ("mysql".equals(databaseType())) {
            properties.put("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver");
        }
        properties.put("app.database-type", databaseType());
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", controlPlane.url("/.well-known/jwks.json"));
        properties.put("app.security.rls.policy-url", controlPlane.url("/api"));
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("endpoints.all.port", "-1");
        return properties;
    }

    @AfterAll
    void stopControlPlane() {
        controlPlane.close();
    }

    /** u-1 owns parent 1; one of its two children belongs to u-2, whom u-1 cannot see. */
    @BeforeEach
    void seed() throws SQLException {
        execute(database(), "DELETE FROM ochild", "DELETE FROM oparent", "DELETE FROM kchild", "DELETE FROM kparent",
                "INSERT INTO oparent VALUES (1, 'u-1'), (2, 'u-2')",
                "INSERT INTO ochild VALUES (10, 1, 'u-1'), (11, 1, 'u-2'), (20, 2, 'u-2')",
                "INSERT INTO kparent VALUES (1, 'u-1')",
                "INSERT INTO kchild VALUES (10, 1, 'u-2')");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCascade_deletesChildrenTheRoleCanNeitherSeeNorDelete(boolean rest) throws Exception {
        JsonNode answer = deleteById(rest, "oparent", 1);

        assertThat(answer.toString()).contains("\"id\":1").doesNotContain("errors", "u-2");
        assertThat(rows(database(), "oparent")).containsExactly("2");
        assertThat(rows(database(), "ochild")).containsExactly("20:2");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aParentTheRoleMayNotDelete_keepsItsChildren(boolean rest) throws Exception {
        JsonNode answer = deleteById(rest, "oparent", 2);

        assertThat(answer.toString()).doesNotContain("\"id\":2", "errors");
        assertThat(rows(database(), "oparent")).containsExactly("1", "2");
        assertThat(rows(database(), "ochild")).containsExactly("10:1", "11:1", "20:2");
    }

    /** Without this, the cascade test above could pass for a role that may delete the children itself. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theRoleHasNoDeleteOfItsOwnOnTheChild(boolean rest) throws Exception {
        JsonNode answer = deleteById(rest, "ochild", 10);

        assertThat(answer.has("errors") || answer.has("code")).as(answer.toString()).isTrue();
        assertThat(rows(database(), "ochild")).containsExactly("10:1", "11:1", "20:2");
    }

    /** The refusal tells the role that a linked row exists, though it cannot read it, and nothing about the row. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHiddenChild_stillRefusesTheDelete(boolean rest) throws Exception {
        JsonNode answer = deleteById(rest, "kparent", 1);

        String code = rest ? answer.path("code").asText()
                : answer.path("errors").path(0).path("extensions").path("code").asText();
        assertThat(code).as(answer.toString()).isEqualTo("foreign_key_violation");
        assertThat(answer.toString()).contains("kchild_fk").doesNotContain("u-2", "10");
        assertThat(rows(database(), "kparent")).containsExactly("1");
        assertThat(rows(database(), "kchild")).containsExactly("10:1");
    }

    private JsonNode deleteById(boolean rest, String table, int id) throws Exception {
        String authorization = "Bearer " + token();
        HttpAnswer answer;
        if (rest) {
            answer = http.delete("/" + PROJECT + "/api/v1/" + table + "?id=eq." + id, "Authorization", authorization,
                    "Content-Profile", schema(), "Prefer", "return=representation");
        } else {
            String type = Character.toUpperCase(schema().charAt(0)) + schema().substring(1)
                    + Character.toUpperCase(table.charAt(0)) + table.substring(1);
            answer = http.graphql("/" + PROJECT + "/graphql",
                    "mutation { delete" + type + "(where: { id: { eq: " + id + " } }) { id } }",
                    "Authorization", authorization);
        }
        return MAPPER.readTree(answer.body());
    }

    private static ECKey generateKey() {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID("test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String token() throws JOSEException {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("u-1").claim("projectId", PROJECT).claim("role", "user").claim("scope", "authenticated")
                .audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("test-key").build(), claims);
        signed.sign(new ECDSASigner(KEY));
        return signed.serialize();
    }
}
