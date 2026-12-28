package io.github.excalibase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TestPki;
import io.github.excalibase.support.ChangeSubscriber;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.StubControlPlane;
import io.github.excalibase.support.WsClient;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * An engine whose databases come from a control plane, with realtime on. No change watcher runs for a MySQL project
 * there, so a subscription on one is refused at once instead of staying silent; a Postgres project beside it keeps
 * live updates.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MysqlPlatformSubscriptionRefusalIntegrationTest extends EngineIntegrationTest {

    private static final String REFUSAL = "realtime_unavailable: live updates are not available for MySQL yet; "
            + "ask the REST API regularly instead.";
    private static final String MYSQL_PROJECT = "proj_rfmysql12345";
    private static final String POSTGRES_PROJECT = "proj_rfpgres12345";
    /** A MySQL project whose record the control plane cannot give until the test says so. */
    private static final String UNREADABLE_PROJECT = "proj_rfdown123456";
    /** A Postgres project whose database falls asleep in the test. */
    private static final String SLEEPING_PROJECT = "proj_rfsleep12345";
    private static final String ROLE = "app_authenticated";

    private static final Path PKI_DIR = createPkiDir();
    private static final TestPki PKI = generatePki();
    private static final AtomicBoolean RECORD_READABLE = new AtomicBoolean();
    private static final AtomicBoolean ASLEEP = new AtomicBoolean();
    private static final AtomicBoolean WAKE_ASKED = new AtomicBoolean();

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withInitScript("init-mysql-realtime.sql")
            .withCopyToContainer(Transferable.of(PKI.serverCertificate), "/tls/server.crt")
            .withCopyToContainer(Transferable.of(PKI.serverKey), "/tls/server.key")
            .withCommand("--ssl-cert=/tls/server.crt", "--ssl-key=/tls/server.key");

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-tenant-a.sql");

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
            for (String project : List.of(MYSQL_PROJECT, UNREADABLE_PROJECT)) {
                CONTROL_PLANE.serveJson("/api/provision/" + project + "/permissions/",
                        () -> PermissionDocs.document(project, PermissionDocs.entry("test.notes", ROLE,
                                PermissionDocs.everything())));
            }
            for (String project : List.of(POSTGRES_PROJECT, SLEEPING_PROJECT)) {
                CONTROL_PLANE.serveJson("/api/provision/" + project + "/permissions/",
                        () -> PermissionDocs.document(project, PermissionDocs.entry("tenant.products", ROLE,
                                PermissionDocs.everything())));
            }
            CONTROL_PLANE.serve("/api/provision/" + SLEEPING_PROJECT + "/wake", () -> {
                WAKE_ASKED.set(true);
                return new StubControlPlane.Answer(202, "{\"state\":\"waking\"}");
            });
        } catch (Exception e) {
            throw new IllegalStateException("control plane stub failed to start", e);
        }
    }

    private static Path createPkiDir() {
        try {
            return Files.createTempDirectory("mysql-refusal-pki");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static TestPki generatePki() {
        try {
            return TestPki.generate(PKI_DIR, "excalibase_app");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String json(Map<String, String> record) {
        try {
            return MAPPER.writeValueAsString(record);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String mysqlRecord() {
        return json(Map.of("engine", "mysql", "tls", "required",
                "host", mysql.getHost(), "port", String.valueOf(mysql.getFirstMappedPort()),
                "database", mysql.getDatabaseName(), "username", mysql.getUsername(),
                "password", mysql.getPassword(), "sslrootcert", PKI.caCertificate));
    }

    private static String postgresRecord(int port) {
        return json(Map.of("host", postgres.getHost(), "port", String.valueOf(port),
                "database", postgres.getDatabaseName(), "username", postgres.getUsername(),
                "password", postgres.getPassword()));
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String credentialPath(String project) {
        return "/api/vault/secrets/projects/" + project + "/credentials/excalibase_app";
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
        mysql.start();
        postgres.start();
        CONTROL_PLANE.serveJson(credentialPath(MYSQL_PROJECT), mysqlRecord());
        CONTROL_PLANE.serveJson(credentialPath(POSTGRES_PROJECT), postgresRecord(postgres.getFirstMappedPort()));
        int nobodyListens = freePort();
        CONTROL_PLANE.serve(credentialPath(SLEEPING_PROJECT), () -> new StubControlPlane.Answer(200,
                postgresRecord(ASLEEP.get() ? nobodyListens : postgres.getFirstMappedPort())));
        CONTROL_PLANE.serve(credentialPath(UNREADABLE_PROJECT), () -> RECORD_READABLE.get()
                ? new StubControlPlane.Answer(200, mysqlRecord()) : new StubControlPlane.Answer(500, "{}"));
        CONTROL_PLANE.start();
        String api = CONTROL_PLANE.url("/api");
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("management.health.db.enabled", "false");
        properties.put("app.cors.provisioning-url", api);
        properties.put("app.nats.enabled", "true");
        properties.put("app.nats.tenant-in-subject", "true");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", CONTROL_PLANE.url("/.well-known/jwks.json"));
        properties.put("app.security.multi-tenant.provisioning-url", api);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat");
        properties.put("app.tenant-db.sslmode", "disable");
        properties.put("app.security.rls.policy-url", api);
        properties.put("app.security.rls.policy-pat", "test-pat");
        return properties;
    }

    @Inject
    private SubscriptionService subscriptionService;

    @Inject
    private DynamicDataSourceManager databases;

    private WsClient graphqlSocket(String project, String token) throws Exception {
        WsClient socket = WsClient.open(URI.create("ws://localhost:" + server.getPort() + "/" + project + "/graphql"),
                null, List.of("graphql-transport-ws"));
        socket.sendJson(Map.of("type", "connection_init", "payload", Map.of("Authorization", "Bearer " + token)));
        return socket;
    }

    private static void subscribe(WsClient socket, String id, String field) throws Exception {
        socket.sendJson(Map.of("type", "subscribe", "id", id, "payload",
                Map.of("query", "subscription { " + field + " { operation table data } }")));
    }

    private static void assertRefused(WsClient socket, String id) throws Exception {
        JsonNode error = socket.await("error");
        assertThat(error.get("id").asText()).isEqualTo(id);
        assertThat(error.get("payload").get("message").asText()).isEqualTo(REFUSAL);
    }

    @Test
    @Order(1)
    void theFirstAndEveryLaterSubscriptionIsRefusedWithTheWayOn() throws Exception {
        try (WsClient socket = graphqlSocket(MYSQL_PROJECT, jwt(MYSQL_PROJECT, ROLE))) {
            socket.await("connection_ack");
            subscribe(socket, "one", "testNotesChanges");
            assertRefused(socket, "one");
            subscribe(socket, "two", "noSuchTableChanges");
            assertRefused(socket, "two");
            subscribe(socket, "one", "testNotesChanges");
            assertRefused(socket, "one");

            socket.sendJson(Map.of("type", "ping"));
            socket.await("pong");
            assertThat(socket.isOpen()).isTrue();
        }
    }

    @Test
    @Order(2)
    void theRestWebSocketGivesTheSameSentence() throws Exception {
        try (WsClient socket = WsClient.open(URI.create("ws://localhost:" + server.getPort() + "/" + MYSQL_PROJECT
                + "/api/v1/realtime"), null, List.of())) {
            socket.sendJson(Map.of("type", "connection_init", "payload",
                    Map.of("Authorization", "Bearer " + jwt(MYSQL_PROJECT, ROLE))));
            socket.await("connection_ack");
            socket.sendJson(Map.of("type", "subscribe", "id", "r1", "collection", "notes", "schema", "test"));

            assertThat(socket.await("error").get("message").asText()).isEqualTo(REFUSAL);
        }
    }

    @Test
    @Order(3)
    void aThousandRefusedSubscriptionsOnOneConnectionKeepNoSlot() throws Exception {
        try (WsClient socket = graphqlSocket(MYSQL_PROJECT, jwt(MYSQL_PROJECT, ROLE))) {
            socket.await("connection_ack");
            for (int i = 0; i < 1000; i++) {
                subscribe(socket, "s" + i, "testNotesChanges");
                assertRefused(socket, "s" + i);
            }
            assertThat(socket.isOpen()).isTrue();
        }
    }

    @Test
    @Order(4)
    void theProjectsQueriesStillAnswerAndItsSchemaOffersNoSubscription() throws Exception {
        String token = jwt(MYSQL_PROJECT, ROLE);
        HttpAnswer data = query(MYSQL_PROJECT, token, "{ testNotes { id } }");
        JsonNode schema = MAPPER.readTree(query(MYSQL_PROJECT, token, "{ __schema { subscriptionType { name } "
                + "queryType { name } } }").body());

        assertThat(MAPPER.readTree(data.body()).get("data").get("testNotes").isArray()).isTrue();
        assertThat(schema.get("data").get("__schema").get("queryType").get("name").asText()).isEqualTo("Query");
        assertThat(schema.get("data").get("__schema").hasNonNull("subscriptionType")).isFalse();
    }

    @Test
    @Order(5)
    void aPostgresProjectOnTheSameEngineKeepsLiveUpdates() throws Exception {
        String token = jwt(POSTGRES_PROJECT, ROLE);
        JsonNode schema = MAPPER.readTree(query(POSTGRES_PROJECT, token, "{ __schema { subscriptionType { name } } }")
                .body());
        assertThat(schema.get("data").get("__schema").get("subscriptionType").get("name").asText())
                .isEqualTo("Subscription");

        try (ChangeSubscriber subscriber = ChangeSubscriber.open(server.getPort(), POSTGRES_PROJECT, token,
                "tenantProductsChanges")) {
            subscriptionService.publish(POSTGRES_PROJECT, new CDCEvent("INSERT", "tenant", "products",
                    "{\"id\": 90, \"name\": \"live\", \"price\": 1.00}", System.currentTimeMillis()));

            assertThat(subscriber.nextChange().get("data").get("name").asText()).isEqualTo("live");
        }
    }

    @Test
    @Order(6)
    void aCallerWithoutRightsIsNotToldWhatTheDatabaseIs() throws Exception {
        try (WsClient socket = graphqlSocket(MYSQL_PROJECT, jwt(POSTGRES_PROJECT, ROLE))) {
            await().atMost(Duration.ofSeconds(10)).until(() -> !socket.isOpen());

            assertThat(socket.poll(Duration.ofSeconds(1))).contains("connection_error").doesNotContain("MySQL");
        }
    }

    /** A role with no permission on any table gets the same answer for every name: no table is looked up. */
    @Test
    @Order(7)
    void aRoleWithNoTableGetsTheSameSentenceForAnyName() throws Exception {
        try (WsClient socket = graphqlSocket(MYSQL_PROJECT, jwt(MYSQL_PROJECT, "stranger"))) {
            socket.await("connection_ack");
            subscribe(socket, "real", "testNotesChanges");
            assertRefused(socket, "real");
            subscribe(socket, "made-up", "noSuchTableChanges");
            assertRefused(socket, "made-up");
        }
    }

    /**
     * The record is asked for again after it left the engine (here by eviction) and the control plane does not answer:
     * nothing is known about the database, so the answer is "try again", at sign-in and on an open socket alike.
     */
    @Test
    @Order(8)
    void whileTheRecordCannotBeReadItIsTryAgain_andThenTheSentence() throws Exception {
        String token = jwt(UNREADABLE_PROJECT, ROLE);
        assertThatThrownBy(() -> graphqlSocket(UNREADABLE_PROJECT, token))
                .satisfies(failure -> assertThat(WsClient.refusedStatus(failure)).isGreaterThanOrEqualTo(500));

        RECORD_READABLE.set(true);
        try (WsClient socket = graphqlSocket(UNREADABLE_PROJECT, token)) {
            socket.await("connection_ack");
            RECORD_READABLE.set(false);
            databases.evict(UNREADABLE_PROJECT);
            subscribe(socket, "down", "testNotesChanges");

            assertThat(socket.await("error").get("payload").get("message").asText()).isEqualTo("project_unavailable");
            await().atMost(Duration.ofSeconds(10)).until(() -> !socket.isOpen());
        }

        RECORD_READABLE.set(true);
        try (WsClient socket = graphqlSocket(UNREADABLE_PROJECT, token)) {
            socket.await("connection_ack");
            subscribe(socket, "up", "testNotesChanges");

            assertRefused(socket, "up");
        }
    }

    /** The engine has dropped the project's pool while a socket is open, and the database sleeps: it is woken. */
    @Test
    @Order(9)
    void aDatabaseBeingWokenAnswersAndClosesTheOpenSocket() throws Exception {
        try (WsClient socket = graphqlSocket(SLEEPING_PROJECT, jwt(SLEEPING_PROJECT, ROLE))) {
            socket.await("connection_ack");
            ASLEEP.set(true);
            databases.evict(SLEEPING_PROJECT);
            subscribe(socket, "asleep", "tenantProductsChanges");

            assertThat(socket.await("error").get("payload").get("message").asText()).isEqualTo("database_waking");
            await().atMost(Duration.ofSeconds(10)).until(() -> !socket.isOpen());
            assertThat(WAKE_ASKED).isTrue();
        }
    }

    private HttpAnswer query(String project, String token, String graphql) throws Exception {
        return http.post("/" + project + "/graphql", MAPPER.writeValueAsString(Map.of("query", graphql)),
                "Authorization", "Bearer " + token, "Content-Type", "application/json");
    }

    private static String jwt(String project, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("11111111-1111-1111-1111-111111111111")
                .claim("projectId", project)
                .audience("excalibase:" + project)
                .claim("role", role)
                .issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(PRIVATE_KEY));
        return signed.serialize();
    }
}
