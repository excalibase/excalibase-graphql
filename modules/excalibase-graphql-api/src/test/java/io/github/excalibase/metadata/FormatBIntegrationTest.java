package io.github.excalibase.metadata;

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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The same rules in the list format, in format B as YAML and in format B as JSON give the same answers from a real
 * Postgres: the rows a user sees, the column that is hidden, and the table that does not exist for the role. A
 * mistyped key in format B is refused and the rules already served stay.
 */
class FormatBIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-format-b";
    private static final String ROLE = "user";
    private static final String USER = "alice";
    private static final String NOTHING = "{}\n";

    private static final String LIST_FORMAT = """
            format: 1
            projectId: proj-format-b
            tables:
              - table: public.orders
                role: user
                select:
                  filter: { customer: { _eq: X-Excalibase-User-Id } }
                  columns: [id, customer]
            """;
    private static final String B_YAML = """
            orders:
              user:
                select: { where: { customer: $user }, columns: [id, customer] }
            """;
    private static final String B_JSON = """
            { "orders": { "user": { "select": { "where": { "customer": "$user" }, "columns": ["id", "customer"] } } } }
            """;
    private static final String B_TYPO = """
            orders:
              user:
                selct: { where: { customer: $user }, columns: [id, customer] }
            """;

    private static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-exposure.sql");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FILE = newFile();

    private static ECPrivateKey privateKey;
    private static HttpServer jwks;

    static {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keyPair = gen.generateKeyPair();
            privateKey = (ECPrivateKey) keyPair.getPrivate();
            String keys = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keyPair.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("test-key").build()).toString();
            jwks = HttpServer.create(new InetSocketAddress(0), 0);
            jwks.createContext("/.well-known/jwks.json", exchange -> {
                byte[] payload = keys.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
                exchange.close();
            });
            jwks.start();
        } catch (Exception e) {
            throw new IllegalStateException("cannot set up the JWKS stub", e);
        }
    }

    private static Path newFile() {
        try {
            Path file = Files.createTempDirectory("format-b-it").resolve("permissions.yaml");
            Files.writeString(file, NOTHING);
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        jwks.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", postgres.getJdbcUrl());
        properties.put("spring.datasource.username", postgres.getUsername());
        properties.put("spring.datasource.password", postgres.getPassword());
        properties.put("app.database-type", "postgres");
        properties.put("app.max-rows", "30");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.auth.jwks-url", "http://localhost:" + jwks.getAddress().getPort()
                + "/.well-known/jwks.json");
        properties.put("metadata.source", "file");
        properties.put("metadata.file.path", FILE.toString());
        properties.put("metadata.file.poll-interval-ms", "50");
        return properties;
    }

    private String jwt() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject(USER).claim("userId", USER)
                .claim("projectId", PROJECT).claim("role", ROLE).claim("scope", "authenticated")
                .audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z"))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(privateKey));
        return signed.serialize();
    }

    private String answer(String query) throws Exception {
        return http.post("/" + PROJECT + "/graphql", MAPPER.writeValueAsString(Map.of("query", query)),
                "Authorization", "Bearer " + jwt(), "Content-Type", "application/json").body();
    }

    private boolean ordersAreServed() throws Exception {
        return !answer("{ publicOrders { id } }").contains("Unknown field");
    }

    /** What a user sees under whatever rules are served now: rows, a hidden column, an absent table. */
    private String observations() throws Exception {
        return answer("{ publicOrders { id customer } }") + "|" + answer("{ publicOrders { total } }")
                + "|" + answer("{ publicSecrets { id } }");
    }

    private String observedUnder(String rules) throws Exception {
        Files.writeString(FILE, NOTHING);
        await().atMost(Duration.ofSeconds(10)).until(() -> !ordersAreServed());
        Files.writeString(FILE, rules);
        await().atMost(Duration.ofSeconds(10)).until(this::ordersAreServed);
        return observations();
    }

    @Test
    void theSameRules_inEveryFormat_giveTheSameAnswers() throws Exception {
        String listFormat = observedUnder(LIST_FORMAT);
        String yaml = observedUnder(B_YAML);
        String json = observedUnder(B_JSON);

        assertThat(listFormat).contains("alice").doesNotContain("bob").contains("Unknown field");
        assertThat(yaml).isEqualTo(listFormat);
        assertThat(json).isEqualTo(listFormat);
    }

    @Test
    void aMistypedKey_isRefused_andTheRulesAlreadyServedStay() throws Exception {
        String served = observedUnder(B_YAML);

        Files.writeString(FILE, B_TYPO);
        await().during(Duration.ofMillis(800)).atMost(Duration.ofSeconds(5)).until(this::ordersAreServed);

        assertThat(observations()).isEqualTo(served);
    }

    @Test
    void anEmptyRulesFile_denies_everything() throws Exception {
        observedUnder(B_YAML);
        Files.writeString(FILE, NOTHING);
        await().atMost(Duration.ofSeconds(10)).until(() -> !ordersAreServed());

        assertThat(answer("{ publicOrders { id } }")).contains("Unknown field");
    }
}
