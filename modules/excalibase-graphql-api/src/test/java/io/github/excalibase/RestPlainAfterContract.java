package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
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
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.StubControlPlane;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.PermissionDocs.entry;
import static io.github.excalibase.PermissionDocs.select;
import static io.github.excalibase.PermissionDocs.selectAll;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A REST page with {@code first} and an {@code after} holding a plain value, as every {@code after} was before
 * cursors were answered: it keeps working where its answer is right. The same contract runs on each SQL database.
 */
abstract class RestPlainAfterContract extends EngineIntegrationTest {

    static final String PROJECT = "proj-paging";

    /** The tables every database gets: rows with one value shared by seven, empty values, decimals and big numbers. */
    static final List<String> FIXTURE = List.of(
            "CREATE TABLE items (id INTEGER PRIMARY KEY, project_id INTEGER NOT NULL, grp INTEGER NOT NULL, c INTEGER,"
                    + " label VARCHAR(20) NOT NULL, price DECIMAL(30,10) NOT NULL, big BIGINT NOT NULL)",
            "CREATE TABLE pairs (a INTEGER NOT NULL, b INTEGER NOT NULL, v INTEGER NOT NULL, PRIMARY KEY (a, b))",
            "CREATE VIEW item_view AS SELECT project_id, grp, c, label FROM items",
            "INSERT INTO items (id, project_id, grp, c, label, price, big) VALUES"
                    + " (1, 1, 1, 3, 'a', 12345678901234.0000000001, 9007199254740993),"
                    + " (2, 1, 5, NULL, 'b', 12345678901234.0000000002, 9007199254740992),"
                    + " (3, 1, 5, 1, 'c', 12345678901234.0000000001, 9007199254740993),"
                    + " (4, 1, 5, NULL, 'd', 2.5, 9007199254740994),"
                    + " (5, 1, 5, 3, 'e', 12345678901234.0000000002, 1),"
                    + " (6, 1, 5, 2, 'f', 0.0000000001, 9007199254740993),"
                    + " (7, 1, 5, NULL, 'g', 12345678901234.0000000001, 9007199254740992),"
                    + " (8, 1, 5, 1, 'h', 2.5, -5),"
                    + " (9, 1, 7, 2, 'i', 3, 9007199254740994),"
                    + " (10, 1, 9, 4, 'j', 12345678901234.0000000003, 0),"
                    + " (11, 2, 7, 8, 'k', 1, 2)",
            "INSERT INTO pairs (a, b, v) VALUES (1, 1, 2), (1, 2, 1), (1, 3, 2), (2, 1, 1), (2, 2, 2), (3, 1, 1)");

    private static final ECKey KEY = generateKey();
    private StubControlPlane controlPlane;

    /** The engine settings that serve the database as {@link #PROJECT}, the database started. */
    abstract Map<String, String> database();

    /** Runs one statement on the database, as its owner. */
    abstract void run(String sql) throws Exception;

    /** The schema the tables are in. */
    abstract String schema();

    /** Makes the tables a subclass pages beside the common ones, and names them. */
    List<String> moreTables() throws Exception {
        return List.of();
    }

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = database();
        List<String> entries = new ArrayList<>();
        try {
            for (String sql : FIXTURE) {
                run(sql);
            }
            for (String table : moreTables()) {
                entries.add(entry(schema() + "." + table, "reader", selectAll()));
            }
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        String noKey = "[\"project_id\",\"grp\",\"c\",\"label\",\"price\",\"big\"]";
        entries.add(entry(schema() + ".items", "reader", selectAll()));
        entries.add(entry(schema() + ".pairs", "reader", selectAll()));
        entries.add(entry(schema() + ".item_view", "reader", selectAll()));
        entries.add(entry(schema() + ".items", "nokey", select("{}", noKey)));
        entries.add(entry(schema() + ".items", "capped", select("{}", "\"*\"", 3, false)));
        entries.add(entry(schema() + ".items", "project1", select("{\"project_id\":{\"_eq\":1}}", "\"*\"")));
        controlPlane = new StubControlPlane()
                .serveJson("/.well-known/jwks.json", new JWKSet(KEY.toPublicJWK()).toString())
                .serveJson("/api/provision/" + PROJECT + "/permissions/",
                        PermissionDocs.document(PROJECT, entries.toArray(String[]::new)))
                .start();
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.insecure-dev-mode", "false");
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

    @ParameterizedTest
    @ValueSource(strings = {"asc"})
    void oldPlainAfterOnTheKey_pagesAsBefore(String direction) {
        HttpAnswer page = get("reader", "items?first=2&after=4&order=id." + direction);
        assertThat(page.status()).as(page.body()).isEqualTo(200);
        assertThat(ids(rows(page.json().get("data")))).containsExactlyElementsOf(List.of(5, 6));
        assertThat(page.json().path("pageInfo").path("hasNextPage").asBoolean()).isTrue();
    }

    HttpAnswer get(String role, String path) {
        return http.get("/" + PROJECT + "/api/v1/" + path, "Authorization", "Bearer " + token(role));
    }

    static void assertRefused(HttpAnswer answer, String sentence) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().path("message").asText()).isEqualTo(sentence);
    }

    static List<JsonNode> rows(JsonNode data) {
        List<JsonNode> rows = new ArrayList<>();
        if (data != null) data.forEach(rows::add);
        return rows;
    }

    static List<Integer> ids(List<JsonNode> rows) {
        return rows.stream().map(row -> row.path("id").asInt()).toList();
    }

    /** The values of {@code column}, as JSON, so a number answered as text compares as it was answered. */
    static List<String> values(List<JsonNode> rows, String column) {
        return rows.stream().map(row -> row.path(column).toString()).toList();
    }

    private static ECKey generateKey() {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID("paging-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String token(String role) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("u-1").claim("projectId", PROJECT).claim("role", role).claim("scope", "authenticated")
                .audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        try {
            SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("paging-key").build(), claims);
            signed.sign(new ECDSASigner(KEY));
            return signed.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
