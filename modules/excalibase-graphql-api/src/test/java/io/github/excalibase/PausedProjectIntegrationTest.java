package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.FreePort;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.github.excalibase.support.Expect.content;
import static io.github.excalibase.support.Expect.jsonPath;
import static io.github.excalibase.support.Expect.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * A project whose database is not there is answered with a 503 and a stable code on every surface, never a
 * generic 500. Provisioning hands out working-looking credentials for a paused project, so the engine sees
 * only a database that refuses connections ({@code project_unavailable}); when provisioning says the project is
 * paused (423) it is {@code project_paused}. Neither answer carries a host, a port or a driver message. (EXC-812)
 */
class PausedProjectIntegrationTest extends EngineIntegrationTest {

    private static final String UNREACHABLE = "proj_down12345";
    private static final String PAUSED = "proj_paused12345";
    private static final String MISSING = "proj_missing12345";
    private static final String RESTORING = "proj_restore12345";
    private static final String STOPPED = "proj_stopped12345";
    private static final String APP = "https://app.customer.example";
    private static final String GARBAGE = "Bearer not.a.token";
    private static final KeyPair SIGNING = signingKey();
    private static final HttpServer provisioning = startProvisioning();
    private static final ObjectMapper mapper = new ObjectMapper();

    private static HttpServer startProvisioning() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String refused = "{\"host\":\"127.0.0.1\",\"port\":\"" + FreePort.find()
                    + "\",\"database\":\"app\",\"username\":\"app\",\"password\":\"secret-pw\"}";
            server.createContext("/api/vault/secrets/projects/" + UNREACHABLE + "/credentials/excalibase_app",
                    exchange -> answer(exchange, 200, refused));
            server.createContext("/api/vault/secrets/projects/" + PAUSED + "/credentials/excalibase_app",
                    exchange -> answer(exchange, 423, "project paused"));
            server.createContext("/api/vault/secrets/projects/" + MISSING + "/credentials/excalibase_app",
                    exchange -> answer(exchange, 404, "not found"));
            server.createContext("/api/vault/secrets/projects/" + RESTORING + "/credentials/excalibase_app", exchange -> {
                exchange.getResponseHeaders().add("X-Excalibase-Project-State", "restoring");
                answer(exchange, 404, "secret not found");
            });
            server.createContext("/api/vault/secrets/projects/" + STOPPED + "/credentials/excalibase_app", exchange -> {
                exchange.getResponseHeaders().add("X-Excalibase-Project-State", "unavailable");
                answer(exchange, 404, "secret not found");
            });
            for (String down : new String[] {RESTORING, STOPPED}) {
                server.createContext("/api/projects/" + down + "/info", exchange -> {
                    exchange.getResponseHeaders().add("X-Excalibase-Project-State",
                            down.equals(STOPPED) ? "unavailable" : "restoring");
                    answer(exchange, 404, "{\"error\":\"project not found\",\"corsAllowedOrigins\":[\"" + APP + "\"]}");
                });
            }
            server.createContext("/api/projects/" + MISSING + "/info",
                    exchange -> answer(exchange, 404, "{\"error\":\"project not found\"}"));
            String jwks = jwks();
            server.createContext("/.well-known/jwks.json", exchange -> answer(exchange, 200, jwks));
            server.start();
            return server;
        } catch (Exception failure) {
            throw new IllegalStateException("provisioning stub", failure);
        }
    }

    private static KeyPair signingKey() {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** A token of {@code project}, signed by the key the stub publishes. */
    private static String tokenOf(String project) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject("42").claim("projectId", project)
                .claim("role", "user").audience("excalibase:" + project)
                .expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
        var signed = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("test-key").build(),
                claims);
        signed.sign(new ECDSASigner((ECPrivateKey) SIGNING.getPrivate()));
        return signed.serialize();
    }

    /** The key set the engine verifies tokens with. */
    private static String jwks() {
        var key = new ECKey.Builder(Curve.P_256,
                (ECPublicKey) SIGNING.getPublic())
                .keyUse(KeyUse.SIGNATURE).keyID("test-key").build();
        return new JWKSet(key).toString();
    }

    private static void answer(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterAll
    static void stop() {
        provisioning.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        String url = "http://127.0.0.1:" + provisioning.getAddress().getPort() + "/api";
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("management.health.db.enabled", "false");
        properties.put("app.cors.provisioning-url", url);
        properties.put("app.database-type", "postgres");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", "http://127.0.0.1:" + provisioning.getAddress().getPort() + "/.well-known/jwks.json");
        properties.put("app.security.multi-tenant.provisioning-url", url);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat-token");
        properties.put("app.tenant-db.sslmode", "disable");
        return properties;
    }

    private String graphql(String query) throws Exception {
        return mapper.writeValueAsString(Map.of("query", query));
    }

    @Test
    void graphql_databaseRefusesConnections_is503ProjectUnavailable() throws Exception {
        http.post("/" + UNREACHABLE + "/graphql", graphql("{ anything { id } }"), "Content-Type", "application/json")
                .expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_unavailable")))
                .expect(jsonPath("$.errors[0].message", is("Project unavailable")))
                .expect(content().string(not(containsString("127.0.0.1"))))
                .expect(content().string(not(containsString("secret-pw"))));
    }

    @Test
    void rest_databaseRefusesConnections_isTheSame503() {
        http.get("/" + UNREACHABLE + "/api/v1/things")
                .expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_unavailable")))
                .expect(content().string(not(containsString("127.0.0.1"))));
    }

    @Test
    void graphql_provisioningSaysPaused_is503ProjectPaused() throws Exception {
        http.post("/" + PAUSED + "/graphql", graphql("{ anything { id } }"), "Content-Type", "application/json",
                        "Authorization", "Bearer " + tokenOf(PAUSED))
                .expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_paused")))
                .expect(jsonPath("$.errors[0].message", is("Project paused")));
    }

    @Test
    void aPausedProjectIsNotNamedToACallerWithNoToken() throws Exception {
        http.post("/" + PAUSED + "/graphql", graphql("{ anything { id } }"), "Content-Type", "application/json")
                .expect(status().isNotFound())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_not_found")));
    }

    @Test
    void badCredentialsAreTheSame401OnAPausedProjectAndOnOneThatIsNotThere() throws Exception {
        var paused = http.post("/" + PAUSED + "/graphql", graphql("{ a { id } }"), "Content-Type", "application/json",
                "Authorization", GARBAGE);
        var missing = http.post("/" + MISSING + "/graphql", graphql("{ a { id } }"), "Content-Type", "application/json",
                "Authorization", GARBAGE);

        assertThat(paused.status()).isEqualTo(401);
        assertThat(missing.status()).isEqualTo(401);
        assertThat(missing.body()).isEqualTo(paused.body());
    }

    @Test
    void badCredentialsOnAProjectWhoseDatabaseIsDown_areTheSame401() throws Exception {
        var down = http.post("/" + UNREACHABLE + "/graphql", graphql("{ a { id } }"), "Content-Type",
                "application/json", "Authorization", GARBAGE);
        var missing = http.post("/" + MISSING + "/graphql", graphql("{ a { id } }"), "Content-Type", "application/json",
                "Authorization", GARBAGE);

        assertThat(down.status()).isEqualTo(401);
        assertThat(down.body()).isEqualTo(missing.body());
    }

    @Test
    void graphqlAndRest_duringARestore_are503WithRetryAfter_forTheProjectsOwnToken() throws Exception {
        http.post("/" + RESTORING + "/graphql", graphql("{ anything { id } }"), "Content-Type", "application/json",
                        "Authorization", "Bearer " + tokenOf(RESTORING))
                .expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_restoring")));
        var rest = http.get("/" + RESTORING + "/api/v1/things", "Authorization", "Bearer " + tokenOf(RESTORING));
        rest.expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_restoring")));
        assertThat(rest.header("Retry-After")).isEqualTo("30");
    }

    @Test
    void duringARestore_aCallerWithoutItsTokenIsToldWhatAnUnknownProjectIsTold() throws Exception {
        var anonymous = http.get("/" + RESTORING + "/api/v1/things");
        var foreign = http.get("/" + RESTORING + "/api/v1/things", "Authorization", "Bearer " + tokenOf(PAUSED));
        var missing = http.get("/" + MISSING + "/api/v1/things");

        assertThat(anonymous.status()).isEqualTo(404);
        assertThat(anonymous.body()).isEqualTo(missing.body());
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(foreign.body()).isEqualTo(missing.body());
    }

    @Test
    void aStoppedRestore_isUnavailableWithNoPromiseOfWhen() throws Exception {
        var rest = http.get("/" + STOPPED + "/api/v1/things", "Authorization", "Bearer " + tokenOf(STOPPED));

        rest.expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_unavailable")));
        assertThat(rest.header("Retry-After")).isNull();
    }

    @Test
    void aBrowserAppOnItsOwnOrigin_canReadTheAnswerOfADownProject() throws Exception {
        for (String down : new String[] {RESTORING, STOPPED}) {
            var preflight = http.raw("OPTIONS", "/" + down + "/api/v1/things", "Origin", APP,
                    "Access-Control-Request-Method", "GET", "Access-Control-Request-Headers", "authorization");
            assertThat(preflight.header("Access-Control-Allow-Origin")).as(down).isEqualTo(APP);

            var rest = http.get("/" + down + "/api/v1/things", "Origin", APP, "Authorization", "Bearer " + tokenOf(down));

            assertThat(rest.status()).as(down).isEqualTo(503);
            assertThat(rest.header("Access-Control-Allow-Origin")).as(down).isEqualTo(APP);
            // Exposed only where there is one to read: a stopped project promises no time.
            assertThat(rest.header("Access-Control-Expose-Headers")).as(down)
                    .isEqualTo(down.equals(RESTORING) ? "Content-Range, Location, Retry-After" : "Content-Range, Location");
        }
    }

    @Test
    void aForeignOrigin_orAProjectThatReadsAsGone_getsNoCorsHeader() throws Exception {
        var foreign = http.get("/" + RESTORING + "/api/v1/things", "Origin", "https://elsewhere.example",
                "Authorization", "Bearer " + tokenOf(RESTORING));
        var gone = http.get("/" + MISSING + "/api/v1/things", "Origin", APP, "Authorization", "Bearer " + tokenOf(MISSING));

        assertThat(foreign.header("Access-Control-Allow-Origin")).isNull();
        assertThat(gone.status()).isEqualTo(404);
        assertThat(gone.header("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void rest_provisioningSaysPaused_isTheSame503() throws Exception {
        http.get("/" + PAUSED + "/api/v1/things", "Authorization", "Bearer " + tokenOf(PAUSED))
                .expect(status().isServiceUnavailable())
                .expect(jsonPath("$.errors[0].extensions.code", is("project_paused")))
                .expect(jsonPath("$.errors[0].message", is("Project paused")));
    }
}
