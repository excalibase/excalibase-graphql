package io.github.excalibase.config.ws;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.PermissionDocs;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A change subscription on a Postgres foreign table is refused with a clear answer, once the role may read the
 * table; a role that may not read it gets the answer an unknown table gets. Other tables subscribe as before.
 */
class ForeignTableSubscriptionIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-fdw";
    private static final String READER = "app_reader";
    private static final String LIMITED = "app_limited";

    private static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-foreign-table.sql");
    private static HttpServer stub;

    @Inject
    private AccessPlans accessPlans;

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
                    PermissionDocs.entry("fdw_demo.notes", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("fdw_demo.remote_notes", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("fdw_demo.parts", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("fdw_demo.note_titles", READER, PermissionDocs.selectAll()),
                    PermissionDocs.entry("fdw_demo.notes", LIMITED, PermissionDocs.selectAll()));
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

    @Test
    @DisplayName("a subscription on a foreign table the role may read is refused with a clear answer")
    void foreignTableIsRefused() {
        RealtimeGate.Opening opening = subscribe(READER, "fdw_demo.remote_notes");

        assertThat(opening.delivery()).isNull();
        assertThat(opening.unavailable()).isFalse();
        assertThat(opening.refusal()).isEqualTo("Changes cannot be followed on this table: fdw_demo.remote_notes");
    }

    @Test
    @DisplayName("a role that may not read the foreign table gets the answer an unknown table gets")
    void foreignTableTheRoleCannotReadLooksUnknown() {
        RealtimeGate.Opening hidden = subscribe(LIMITED, "fdw_demo.remote_notes");
        RealtimeGate.Opening unknown = subscribe(LIMITED, "fdw_demo.no_such_table");

        assertThat(hidden.delivery()).isNull();
        assertThat(hidden.unavailable()).isEqualTo(unknown.unavailable()).isFalse();
        assertThat(hidden.refusal()).isEqualTo("Unknown subscription: fdw_demo.remote_notes");
        assertThat(unknown.refusal()).isEqualTo("Unknown subscription: fdw_demo.no_such_table");
    }

    @Test
    @DisplayName("a plain table, a partitioned table and a view still subscribe")
    void otherTablesStillSubscribe() {
        for (String table : new String[]{"fdw_demo.notes", "fdw_demo.parts", "fdw_demo.note_titles"}) {
            RealtimeGate.Opening opening = subscribe(READER, table);

            assertThat(opening.refusal()).as(table).isNull();
            assertThat(opening.delivery()).as(table).isNotNull();
        }
        assertThat(subscribe(LIMITED, "fdw_demo.notes").delivery()).isNotNull();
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
