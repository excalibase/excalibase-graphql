package io.github.excalibase.config.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.parser.Parser;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.ws.WsSession.TextMessage;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A GraphQL subscription on a document database, from the websocket to the delivered change: the field names the
 * collection as declared, each change is judged by the subscriber's select rule, and only the project's own changes
 * reach it.
 */
class DocumentSubscriptionTest {

    private static final String PROJECT = "p1";
    private static final String OTHER_PROJECT = "p2";
    private static final String SUBSCRIBE = "{\"type\":\"subscribe\",\"id\":\"a\",\"payload\":"
            + "{\"query\":\"subscription { orderItemsChanges { operation data } }\"}}";

    private final ObjectMapper mapper = new ObjectMapper();
    private final WsRuntime runtime = WsRuntime.inline();
    private final SubscriptionService subscriptions = new SubscriptionService();
    private DocumentEngines engines;
    private GraphqlSchemaManager manager;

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
        manager = new GraphqlSchemaManager(null, 30, "documentdb", GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "",
                null, null, null, new JwtEnabledSetting("true"), false);
        manager.serveDocuments(engines);
    }

    @AfterEach
    void stop() {
        engines.close();
        runtime.stop();
    }

    private GraphQLWebSocketHandler handler(AccessPlans plans) {
        GraphQLWebSocketHandler handler = new GraphQLWebSocketHandler(subscriptions, mapper, null,
                new WebSocketHeartbeat(0), plans, null, new ParsedQueries(1_000, Parser::parse), runtime);
        handler.natsEnabled(true);
        return handler;
    }

    private static WsSession socket(String project) {
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, project);
        attributes.put(GraphQLWebSocketHandler.SESSION_TENANT_KEY, project);
        attributes.put(GraphQLWebSocketHandler.SESSION_PRINCIPAL_KEY, new Principal("user", false, null, Map.of()));
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, "1.1.1.1");
        when(session.getAttributes()).thenReturn(attributes);
        return session;
    }

    private WsSession subscribed(AccessPlans plans, String project) throws Exception {
        GraphQLWebSocketHandler handler = handler(plans);
        WsSession session = socket(project);
        handler.afterConnectionEstablished(session);
        runtime.initialised(session);
        handler.handleTextMessage(session, new TextMessage(SUBSCRIBE));
        return session;
    }

    private static List<String> sent(WsSession session) throws Exception {
        ArgumentCaptor<TextMessage> messages = ArgumentCaptor.forClass(TextMessage.class);
        verify(session, atLeast(0)).sendMessage(messages.capture());
        return messages.getAllValues().stream().map(TextMessage::getPayload).toList();
    }

    private static CDCEvent insert(String owner) {
        return new CDCEvent("INSERT", "app", "orderItems", "{\"_id\":{\"$oid\":\"65a000000000000000000001\"},\"owner\":\""
                + owner + "\",\"secret\":\"s3cret\"}", 1_767_225_600_000L, CDCEvent.DOCUMENT_KIND);
    }

    @Test
    void theFieldNamesTheCollectionAsDeclaredNeverItsSnakeCase() throws Exception {
        AccessPlans plans = mock(AccessPlans.class);
        when(plans.documentProject(PROJECT)).thenReturn(true);

        subscribed(plans, PROJECT);

        verify(plans).realtime(any(), eq(PROJECT), any(), eq("orderItems"));
    }

    @Test
    void aSqlTableIsStillNamedByItsSnakeCase() throws Exception {
        AccessPlans plans = mock(AccessPlans.class);

        subscribed(plans, PROJECT);

        verify(plans).realtime(any(), eq(PROJECT), any(), eq("order_items"));
    }

    @Test
    void aChangeTheRuleKeepsIsDeliveredWithTheRolesFieldsOnly() throws Exception {
        WsSession session = subscribed(manager, PROJECT);

        subscriptions.publish(PROJECT, insert("alice"));
        subscriptions.publish(PROJECT, insert("bob"));

        List<String> next = sent(session).stream().filter(message -> message.contains("\"next\"")).toList();
        assertThat(next).hasSize(1);
        assertThat(next.getFirst()).contains("\"owner\":\"alice\"").contains("65a000000000000000000001")
                .doesNotContain("s3cret").doesNotContain("bob");
    }

    @Test
    void aRowChangeOfATableNamedLikeTheCollectionIsNeverDelivered() throws Exception {
        WsSession session = subscribed(manager, PROJECT);

        subscriptions.publish(PROJECT, new CDCEvent("INSERT", "app", "orderItems",
                "{\"_id\":{\"$oid\":\"65a000000000000000000002\"},\"owner\":\"alice\",\"from\":\"a-row\"}", 1L));

        assertThat(sent(session)).noneMatch(message -> message.contains("\"next\""));
    }

    @Test
    void aChangeUnderAnotherProjectIsNeverDelivered() throws Exception {
        WsSession session = subscribed(manager, PROJECT);

        subscriptions.publish(OTHER_PROJECT, insert("alice"));
        subscriptions.publish(null, insert("alice"));

        assertThat(sent(session)).noneMatch(message -> message.contains("\"next\""));
    }

    @Test
    void aSubscriptionOnAnotherProjectIsRefused() throws Exception {
        WsSession session = subscribed(manager, OTHER_PROJECT);

        subscriptions.publish(OTHER_PROJECT, insert("alice"));

        assertThat(sent(session)).anyMatch(message -> message.contains("\"error\"") && message.contains("Unknown subscription"))
                .noneMatch(message -> message.contains("\"next\""));
    }
}
