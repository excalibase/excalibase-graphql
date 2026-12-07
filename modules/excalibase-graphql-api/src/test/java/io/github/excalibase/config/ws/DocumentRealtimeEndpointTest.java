package io.github.excalibase.config.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.ws.WsSession.TextMessage;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.observability.requests.RequestMetrics;
import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code /api/v1/realtime} on a document database: the collection by its own name, under the database or no schema. */
class DocumentRealtimeEndpointTest {

    private static final String PROJECT = "p1";
    private static final String ORDERS = "orderItems";

    private final ObjectMapper mapper = new ObjectMapper();
    private final WsRuntime runtime = WsRuntime.inline();
    private final SubscriptionService subscriptions = new SubscriptionService();
    private DocumentEngines engines;
    private RealtimeWebSocketHandler handler;

    @BeforeEach
    void serve() throws Exception {
        Path collections = Files.createTempFile("collections", ".yaml");
        Files.writeString(collections, """
                collections:
                  - name: orderItems
                    fields:
                      owner: string
                      secret: string
                """);
        var own = new BoolExp.ColumnCompare("owner", ComparisonOperator.EQ, new Literal("alice"));
        var select = new SelectPermission(own, ColumnSet.of(List.of("id", "owner")), null, false);
        PermissionSet document = new PermissionSet(PROJECT, 3, List.of(new TablePermissions("app.orderItems", "user",
                Optional.of(select), Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of());
        PermissionProvider permissions = new PermissionProvider() {
            @Override public PermissionSet permissionsFor(String projectId) { return document; }
            @Override public void evict(String projectId) { /* nothing is cached */ }
        };
        engines = new DocumentEngines("documentdb", "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100", "app",
                collections.toString(), 1000, 30, PROJECT, permissions, "");
        GraphqlSchemaManager manager = new GraphqlSchemaManager(null, 30, "documentdb",
                GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, null, new JwtEnabledSetting("true"), false);
        manager.serveDocuments(engines);
        handler = new RealtimeWebSocketHandler(subscriptions, mapper, (JwtService) null, new WebSocketHeartbeat(0), manager,
                (RequestMetrics) null, runtime);
        handler.natsEnabled(true);
    }

    @AfterEach
    void stop() {
        engines.close();
        runtime.stop();
    }

    private List<String> subscribed(Map<String, Object> subscribe) throws Exception {
        List<String> sent = new CopyOnWriteArrayList<>();
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(WsRuntime.INITIALISED_KEY, Boolean.TRUE);
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, PROJECT);
        attributes.put(GraphQLWebSocketHandler.SESSION_TENANT_KEY, PROJECT);
        attributes.put(GraphQLWebSocketHandler.SESSION_PRINCIPAL_KEY, new Principal("user", false, null, Map.of()));
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, "1.1.1.1");
        when(session.getAttributes()).thenReturn(attributes);
        doAnswer(call -> sent.add(((TextMessage) call.getArgument(0)).getPayload())).when(session).sendMessage(any(TextMessage.class));
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(mapper.writeValueAsString(subscribe)));
        return sent;
    }

    private static CDCEvent insert(String owner) {
        return new CDCEvent("INSERT", "app", ORDERS, "{\"_id\":{\"$oid\":\"65a000000000000000000001\"},\"owner\":\""
                + owner + "\",\"secret\":\"s3cret\"}", 1_767_225_600_000L, CDCEvent.DOCUMENT_KIND);
    }

    private List<String> delivered(Map<String, Object> subscribe) throws Exception {
        List<String> sent = subscribed(subscribe);
        subscriptions.publish(PROJECT, insert("alice"));
        subscriptions.publish(PROJECT, insert("bob"));
        return sent.stream().filter(message -> message.contains("\"next\"")).toList();
    }

    @Test
    void aCollectionWithNoSchemaIsTheServedDatabasesCollection() throws Exception {
        List<String> next = delivered(Map.of("type", "subscribe", "id", "s1", "collection", ORDERS));

        assertThat(next).hasSize(1);
        assertThat(next.getFirst()).contains("alice").doesNotContain("s3cret");
    }

    @Test
    void aCollectionUnderTheDatabaseNameIsServedToo() throws Exception {
        List<String> next = delivered(Map.of("type", "subscribe", "id", "s1", "collection", ORDERS, "schema", "app"));

        assertThat(next).hasSize(1);
        assertThat(next.getFirst()).contains("alice").doesNotContain("s3cret");
    }

    @Test
    void aCollectionUnderAnotherSchemaIsUnknown() throws Exception {
        List<String> sent = subscribed(Map.of("type", "subscribe", "id", "s1", "collection", ORDERS, "schema", "public"));
        subscriptions.publish(PROJECT, new CDCEvent("INSERT", "public", ORDERS, "{\"owner\":\"alice\"}", 1L, CDCEvent.DOCUMENT_KIND));

        assertThat(sent).anyMatch(message -> message.contains("Unknown collection"))
                .noneMatch(message -> message.contains("\"next\""));
    }
}
