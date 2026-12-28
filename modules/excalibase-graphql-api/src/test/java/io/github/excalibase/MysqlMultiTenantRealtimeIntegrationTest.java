package io.github.excalibase;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.config.datasource.TestPki;
import io.github.excalibase.schema.WatchedMysqlSchemaManager;
import io.github.excalibase.support.ChangeSubscriber;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.StubControlPlane;
import io.github.excalibase.support.WsClient;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.images.builder.Transferable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two MySQL projects served by one engine, each from its own database over verified TLS, both with realtime on
 * (changes routed by the project in the NATS subject). Whatever one tenant's database does, the other's subscribers
 * hear nothing of it: not for the same table, not for the same row id, not for the same user id, and not with the
 * other tenant's token. Each tenant's own permissions still apply to every change it does deliver.
 * <p>
 * No change watcher runs for a MySQL project yet, so the engine refuses these subscriptions
 * ({@link MysqlPlatformSubscriptionRefusalIntegrationTest}). This test stands one in, to keep what lies behind the
 * refusal proven for the day it goes.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MysqlMultiTenantRealtimeIntegrationTest extends EngineIntegrationTest {

    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String BOB = "22222222-2222-2222-2222-222222222222";
    private static final String TENANT_A = "proj_rtmyslqa12345";
    private static final String TENANT_B = "proj_rtmyslqb12345";
    private static final String ROLE = "app_authenticated";
    private static final String NOTES_CHANGES = "testNotesChanges";
    private static final String CLIENT_ROLE = "excalibase_app";

    private static final Path PKI_DIR = createPkiDir();
    private static final TestPki PKI = generatePki();

    static final MySQLContainer<?> tenantA = tenantDatabase();
    static final MySQLContainer<?> tenantB = tenantDatabase();

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ECPrivateKey PRIVATE_KEY;
    private static final StubControlPlane CONTROL_PLANE;

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            PRIVATE_KEY = (ECPrivateKey) keys.getPrivate();
            String jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keys.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("test-key").build()).toString();
            CONTROL_PLANE = new StubControlPlane().serveJson("/.well-known/jwks.json", jwks);
            for (String project : List.of(TENANT_A, TENANT_B)) {
                CONTROL_PLANE.serveJson("/api/provision/" + project + "/permissions/", () -> permissions(project));
            }
        } catch (Exception e) {
            throw new IllegalStateException("control plane stub failed to start", e);
        }
    }

    private static MySQLContainer<?> tenantDatabase() {
        return new MySQLContainer<>("mysql:8.4")
                .withInitScript("init-mysql-realtime.sql")
                .withCopyToContainer(Transferable.of(PKI.serverCertificate), "/tls/server.crt")
                .withCopyToContainer(Transferable.of(PKI.serverKey), "/tls/server.key")
                .withCommand("--ssl-cert=/tls/server.crt", "--ssl-key=/tls/server.key", "--gtid-mode=ON",
                        "--enforce-gtid-consistency=ON");
    }

    private static Path createPkiDir() {
        try {
            return Files.createTempDirectory("mysql-rt-pki");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static TestPki generatePki() {
        try {
            return TestPki.generate(PKI_DIR, CLIENT_ROLE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Both tenants file the same permissions: any leak between them is the routing's, never a rule's. */
    private static String permissions(String project) {
        return PermissionDocs.document(project, PermissionDocs.entry("test.notes", ROLE,
                PermissionDocs.select(PermissionDocs.OWNED, "[\"id\",\"owner_id\",\"title\"]")));
    }

    private static String credentialRecord(MySQLContainer<?> database) {
        try {
            return MAPPER.writeValueAsString(Map.of("engine", "mysql", "tls", "required",
                    "host", database.getHost(), "port", String.valueOf(database.getFirstMappedPort()),
                    "database", database.getDatabaseName(), "username", database.getUsername(),
                    "password", database.getPassword(), "sslrootcert", PKI.caCertificate));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() throws IOException {
        CONTROL_PLANE.close();
        try (Stream<Path> paths = Files.walk(PKI_DIR)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Override
    public Map<String, String> getProperties() {
        tenantA.start();
        tenantB.start();
        CONTROL_PLANE.serveJson("/api/vault/secrets/projects/" + TENANT_A + "/credentials/excalibase_app", credentialRecord(tenantA));
        CONTROL_PLANE.serveJson("/api/vault/secrets/projects/" + TENANT_B + "/credentials/excalibase_app", credentialRecord(tenantB));
        CONTROL_PLANE.start();
        String api = CONTROL_PLANE.url("/api");
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("management.health.db.enabled", "false");
        properties.put("app.cors.provisioning-url", api);
        properties.put("app.database-type", "mysql");
        properties.put(WatchedMysqlSchemaManager.PROPERTY, "true");
        properties.put("app.nats.enabled", "true");
        properties.put("app.nats.tenant-in-subject", "true");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", CONTROL_PLANE.url("/.well-known/jwks.json"));
        properties.put("app.security.multi-tenant.provisioning-url", api);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat");
        properties.put("app.tenant-db.sslmode", "disable");
        properties.put("app.security.rls.policy-url", api);
        properties.put("app.security.rls.policy-pat", "test-pat");
        return new HashMap<>(properties);
    }

    @Inject
    private SubscriptionService subscriptionService;

    private final List<ChangeSubscriber> subscribers = new ArrayList<>();

    @AfterEach
    void closeSubscribers() {
        subscribers.forEach(ChangeSubscriber::close);
    }

    private ChangeSubscriber subscribe(String project, String userId) throws Exception {
        ChangeSubscriber subscriber = ChangeSubscriber.open(server.getPort(), project, jwt(project, userId), NOTES_CHANGES);
        subscribers.add(subscriber);
        return subscriber;
    }

    /**
     * The change as the watcher publishes it under the project's subject: the project is the tenant. A row of an
     * INSERT exists in that tenant's database by then, and MySQL's collation decides a string filter there.
     */
    private void publish(String project, String type, int id, String owner, String title) throws SQLException {
        if ("INSERT".equals(type)) {
            insert(project.equals(TENANT_A) ? tenantA : tenantB, id, owner, title);
        }
        String row = "{\"id\": " + id + ", \"owner_id\": \"" + owner + "\", \"title\": \"" + title + "\"}";
        subscriptionService.publish(project, new CDCEvent(type, "test", "notes", row, System.currentTimeMillis()));
    }

    private static void insert(MySQLContainer<?> database, int id, String owner, String title) throws SQLException {
        try (Connection connection = database.createConnection("");
             PreparedStatement statement = connection.prepareStatement("INSERT INTO notes VALUES (?, ?, ?)")) {
            statement.setInt(1, id);
            statement.setString(2, owner);
            statement.setString(3, title);
            statement.executeUpdate();
        }
    }

    private static void setGlobal(MySQLContainer<?> database, String variable, String value) throws SQLException {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), "root", database.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("SET GLOBAL " + variable + " = '" + value + "'");
        }
    }

    @Test
    @Order(1)
    void aTenantWhoseBinlogCarriesNoRowsIsRefused_andTheOtherTenantIsNot() throws Exception {
        setGlobal(tenantB, "binlog_format", "STATEMENT");
        try {
            try (ChangeSubscriber refused = subscribe(TENANT_B, ALICE)) {
                assertThat(refused.refusal()).contains("realtime_unavailable").doesNotContain("binlog_format");
            }
            ChangeSubscriber served = subscribe(TENANT_A, ALICE);
            publish(TENANT_A, "INSERT", 1, ALICE, "a fine tenant");
            assertThat(served.nextChange().get("data").get("title").asText()).isEqualTo("a fine tenant");
        } finally {
            setGlobal(tenantB, "binlog_format", "ROW");
        }
    }

    @Test
    @Order(2)
    void afterTheFix_theRefusedTenantIsServedAtOnce() throws Exception {
        ChangeSubscriber subscriber = subscribe(TENANT_B, ALICE);

        publish(TENANT_B, "INSERT", 2, ALICE, "fixed");

        assertThat(subscriber.nextChange().get("data").get("title").asText()).isEqualTo("fixed");
    }

    @Test
    @Order(3)
    void theSameTableRowAndUser_hearsOnlyItsOwnTenantsChanges() throws Exception {
        ChangeSubscriber inA = subscribe(TENANT_A, ALICE);
        ChangeSubscriber inB = subscribe(TENANT_B, ALICE);

        publish(TENANT_A, "INSERT", 7, ALICE, "only tenant a");
        publish(TENANT_B, "INSERT", 7, ALICE, "only tenant b");
        publish(TENANT_A, "DELETE", 8, ALICE, "a deleted");
        publish(TENANT_B, "INSERT", 9, ALICE, "b second");

        assertThat(inA.nextChange().get("data").get("title").asText()).isEqualTo("only tenant a");
        assertThat(inA.nextChange().get("data").get("title").asText()).as("A heard its own delete next").isEqualTo("a deleted");
        assertThat(inB.nextChange().get("data").get("title").asText()).isEqualTo("only tenant b");
        assertThat(inB.nextChange().get("data").get("title").asText()).as("B never heard A's delete").isEqualTo("b second");
    }

    @Test
    @Order(4)
    void aTenantsOwnPermissionsStillApplyToEveryChangeItDelivers() throws Exception {
        ChangeSubscriber alice = subscribe(TENANT_A, ALICE);
        ChangeSubscriber bob = subscribe(TENANT_A, BOB);

        publish(TENANT_A, "INSERT", 11, BOB, "bob's");
        publish(TENANT_A, "INSERT", 12, ALICE, "alice's");

        assertThat(alice.nextChange().get("data").get("id").asInt()).as("Alice never saw Bob's row").isEqualTo(12);
        assertThat(bob.nextChange().get("data").get("id").asInt()).isEqualTo(11);
    }

    @Test
    @Order(5)
    void aTokenOfOneTenantHearsNothingOfAnother() throws Exception {
        String tokenOfA = jwt(TENANT_A, ALICE);
        try (WsClient intruder = WsClient.open(URI.create("ws://localhost:" + server.getPort() + "/" + TENANT_B + "/graphql"),
                null, List.of("graphql-transport-ws"))) {
            intruder.sendJson(Map.of("type", "connection_init", "payload", Map.of("Authorization", "Bearer " + tokenOfA)));
            intruder.sendJson(Map.of("type", "subscribe", "id", "sub", "payload",
                    Map.of("query", "subscription { " + NOTES_CHANGES + " { operation table data } }")));
            publish(TENANT_B, "INSERT", 31, ALICE, "tenant b's own");

            await().atMost(Duration.ofSeconds(10)).until(() -> !intruder.isOpen());
            assertThat(intruder.closeCode()).as("the engine closed the session with its refusal").isNotNull();
            assertThat(intruder.poll(Duration.ofSeconds(1))).as("the only frame is the refusal").contains("connection_error")
                    .contains("Project not found").doesNotContain("aud_mismatch").doesNotContain("connection_ack").doesNotContain("next");
            assertThat(intruder.poll(Duration.ofSeconds(1))).as("and no change follows it").isNull();
        }
    }

    @Test
    @Order(6)
    void aChangeOfAnUnroutedTenantReachesNoSubscriber() throws Exception {
        ChangeSubscriber inA = subscribe(TENANT_A, ALICE);

        publish("proj_nobody12345", "INSERT", 21, ALICE, "lost");
        subscriptionService.publish(null, new CDCEvent("INSERT", "test", "notes",
                "{\"id\": 22, \"owner_id\": \"" + ALICE + "\", \"title\": \"untenanted\"}", System.currentTimeMillis()));
        publish(TENANT_A, "INSERT", 23, ALICE, "mine");

        assertThat(inA.nextChange().get("data").get("id").asInt()).isEqualTo(23);
    }

    private static String jwt(String project, String userId) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId)
                .claim("projectId", project)
                .audience("excalibase:" + project)
                .claim("role", ROLE)
                .issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(PRIVATE_KEY));
        return signed.serialize();
    }
}
