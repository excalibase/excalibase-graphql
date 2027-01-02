package io.github.excalibase.config.ws;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.PermissionDocs;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A change subscription on a table whose live updates are not turned on (it is not in the publication the
 * changes are read from) is refused with a clear answer instead of staying silent.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveUpdatesOffSubscriptionIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-live";
    private static final String READER = "app_reader";
    private static final String LIMITED = "app_limited";
    private static final String OFF = "Live updates are not turned on for this table: ";
    private static final String PLATFORM_LIST = "CREATE PUBLICATION cdc_watcher_pub FOR TABLE live_demo.live";

    private static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-live-updates-off.sql");
    private static HttpServer stub;
    private static boolean stopped;

    @Inject
    private AccessPlans accessPlans;

    @Inject
    private GraphqlSchemaManager schemas;

    @AfterAll
    static void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        try {
            stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String jwks = jwks();
            stub.createContext("/.well-known/jwks.json", exchange -> answer(exchange, jwks));
            String document = PermissionDocs.document(PROJECT,
                    PermissionDocs.entry("live_demo.live", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("live_demo.orders", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("live_demo.later", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("live_demo.parts", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("live_demo.live", LIMITED, PermissionDocs.selectAll()));
            PermissionDocs.serve(stub, PROJECT, () -> document);
            stub.start();
        } catch (Exception failure) {
            throw new IllegalStateException("stub setup failed", failure);
        }
        String base = "http://127.0.0.1:" + stub.getAddress().getPort();
        Map<String, String> properties = EngineProperties.isolated();
        properties.putAll(EngineProperties.datasource(postgres));
        properties.put("app.database-type", "postgres");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", base + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", base + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        return properties;
    }

    /** The database's publications become exactly these, and the engine reads its catalog again. */
    private void published(String... statements) throws SQLException {
        sql("DROP PUBLICATION IF EXISTS cdc_watcher_pub", "DROP PUBLICATION IF EXISTS own_pub");
        sql(statements);
        schemas.evict(PROJECT);
        schemas.reload();
    }

    private static void sql(String... statements) throws SQLException {
        try (Connection connection = postgres.createConnection("");
                Statement statement = connection.createStatement()) {
            for (String one : statements) {
                statement.execute(one);
            }
        }
    }

    private RealtimeGate.Opening subscribe(String role, String table) {
        JwtClaims claims = new JwtClaims("user-1", PROJECT, null, null, "", role, null, "authenticated", 0L,
                Map.of(), null);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, PROJECT);
        attributes.put(GraphQLWebSocketHandler.SESSION_PRINCIPAL_KEY, new Principal(role, false, claims, Map.of()));
        WsSession session = mock(WsSession.class);
        when(session.getAttributes()).thenReturn(attributes);
        return RealtimeGate.open(accessPlans, session, table, true);
    }

    private void assertAccepted(String table) {
        RealtimeGate.Opening opening = subscribe(READER, table);

        assertThat(opening.refusal()).as(table).isNull();
        assertThat(opening.delivery()).as(table).isNotNull();
    }

    private void assertRefused(String table, String refusal) {
        RealtimeGate.Opening opening = subscribe(READER, table);

        assertThat(opening.delivery()).as(table).isNull();
        assertThat(opening.unavailable()).as(table).isFalse();
        assertThat(opening.refusal()).isEqualTo(refusal);
    }

    @Test
    @Order(1)
    @DisplayName("a table with live updates off is refused with a clear answer, one with them on is accepted")
    void tableWithLiveUpdatesOff_isRefused() throws SQLException {
        published(PLATFORM_LIST);

        assertRefused("live_demo.orders", OFF + "live_demo.orders");
        assertAccepted("live_demo.live");
    }

    @Test
    @Order(2)
    @DisplayName("a partitioned table that is not published is refused, its part that is published is not")
    void partitionedTable_isRefused() throws SQLException {
        published(PLATFORM_LIST + ", live_demo.parts_low");

        assertRefused("live_demo.parts", "Changes cannot be followed on this table: live_demo.parts");
    }

    @Test
    @Order(3)
    @DisplayName("live updates turned on after the catalog was read are seen at once")
    void turnedOnAMomentAgo_isAccepted() throws SQLException {
        published(PLATFORM_LIST);
        assertRefused("live_demo.later", OFF + "live_demo.later");

        sql("ALTER PUBLICATION cdc_watcher_pub ADD TABLE live_demo.later");

        assertAccepted("live_demo.later");
    }

    @Test
    @Order(4)
    @DisplayName("a publication of one's own that sends every table, or lists this one, is accepted")
    void everyTablePublished_isAccepted() throws SQLException {
        published("CREATE PUBLICATION own_pub FOR ALL TABLES");
        for (String table : List.of("live_demo.orders", "live_demo.live")) {
            assertAccepted(table);
        }

        published("CREATE PUBLICATION own_pub FOR TABLE live_demo.orders");
        assertAccepted("live_demo.orders");
        assertRefused("live_demo.later", OFF + "live_demo.later");
    }

    @Test
    @Order(5)
    @DisplayName("beside the platform's publication another one does not count")
    void anotherPublicationBesideThePlatforms_doesNotCount() throws SQLException {
        published(PLATFORM_LIST, "CREATE PUBLICATION own_pub FOR TABLE live_demo.orders");

        assertRefused("live_demo.orders", OFF + "live_demo.orders");
    }

    @Test
    @Order(6)
    @DisplayName("a database with no publication is judged as before")
    void noPublication_isAccepted() throws SQLException {
        published();

        assertAccepted("live_demo.orders");
        assertAccepted("live_demo.parts");
    }

    @Test
    @Order(7)
    @DisplayName("a role that may not read the table gets the answer an unknown table gets")
    void hiddenTable_looksUnknown() throws SQLException {
        published(PLATFORM_LIST);

        assertThat(subscribe(LIMITED, "live_demo.orders").refusal()).isEqualTo("Unknown subscription: live_demo.orders");
        assertThat(subscribe(LIMITED, "live_demo.nothing").refusal()).isEqualTo("Unknown subscription: live_demo.nothing");
    }

    @Test
    @Order(8)
    @DisplayName("with the database stopped a table with live updates on is still accepted at once")
    void databaseGone_liveTableStillAccepted() throws SQLException {
        published(PLATFORM_LIST);
        assertAccepted("live_demo.live");

        stopDatabase();

        assertAccepted("live_demo.live");
    }

    @Test
    @Order(9)
    @DisplayName("with the database stopped a table read as off is asked to come back, not refused for good")
    void databaseGone_offTableIsAskedToComeBack() {
        stopDatabase();

        RealtimeGate.Opening opening = subscribe(READER, "live_demo.orders");

        assertThat(opening.delivery()).isNull();
        assertThat(opening.unavailable()).isTrue();
        assertThat(opening.refusal()).isEqualTo("project_unavailable");
    }

    private static void stopDatabase() {
        if (!stopped) {
            postgres.getDockerClient().stopContainerCmd(postgres.getContainerId()).exec();
            stopped = true;
        }
    }

    private static String jwks() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        ECKey key = new ECKey.Builder(Curve.P_256, (ECPublicKey) generator.generateKeyPair().getPublic())
                .keyUse(KeyUse.SIGNATURE).keyID("test-key").build();
        return new JWKSet(key).toString();
    }

    private static void answer(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
