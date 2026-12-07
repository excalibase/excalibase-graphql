package io.github.excalibase.config.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.ws.WsSession.TextMessage;
import io.github.excalibase.document.TenantDocumentGateway;
import io.github.excalibase.document.TenantDocumentTestGateways;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.github.excalibase.spi.QueryEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One multi-tenant engine serving two DocumentDB projects that even share a database and collection name: a change
 * of project A reaches only A's subscriber, each project is judged by its own engine, and a project that is not a
 * DocumentDB one, or an engine with realtime off, never opens a subscription.
 */
class TenantDocumentRealtimeTest {

    private static final String PROJECT_A = "proj_a";
    private static final String PROJECT_B = "proj_b";
    private static final String SQL_PROJECT = "proj_sql";
    private static final String MONGO_PROJECT = "proj_mongo";
    private static final String DATABASE = "app";
    private static final String SUBSCRIBE = "{\"type\":\"subscribe\",\"id\":\"s1\",\"collection\":\"orders\"}";

    private final ObjectMapper mapper = new ObjectMapper();
    private final WsRuntime runtime = WsRuntime.inline();
    private final SubscriptionService subscriptions = new SubscriptionService();
    private final DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
    private final PermissionProvider permissions = mock(PermissionProvider.class);
    private final AtomicInteger builds = new AtomicInteger();
    private final Map<String, AtomicLong> versions = new ConcurrentHashMap<>();
    private TenantDocumentGateway gateway;
    private GraphqlSchemaManager manager;

    private static TenantDatabase document(String project, DatabaseEngine engine) {
        return TenantDatabase.ofDocument(project, new VaultCredentials("host-" + project, "10260", DATABASE,
                "engine_" + project, "pw", null, engine, "CA", "[{\"name\":\"orders\"}]"));
    }

    /** An engine whose rule marks every row it lets through with the project it belongs to. */
    private static QueryEngine engineOf(String project) {
        QueryEngine engine = mock(QueryEngine.class);
        ChangeFilter marked = (type, row, probes) -> {
            Map<String, Object> visible = new HashMap<>(row);
            visible.put("judgedBy", project);
            return Optional.of(visible);
        };
        when(engine.changes(anyString(), any())).thenReturn(Optional.of(marked));
        return engine;
    }

    @BeforeEach
    void serve() {
        doAnswer(call -> {
            throw new UnknownProjectException(call.getArgument(1));
        }).when(databases).getDatabase(any(), anyString());
        doReturn(document(PROJECT_A, DatabaseEngine.DOCUMENTDB)).when(databases).getDatabase(null, PROJECT_A);
        doReturn(document(PROJECT_B, DatabaseEngine.DOCUMENTDB)).when(databases).getDatabase(null, PROJECT_B);
        doReturn(document(MONGO_PROJECT, DatabaseEngine.MONGODB)).when(databases).getDatabase(null, MONGO_PROJECT);
        doReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES)).when(databases).getDatabase(null, SQL_PROJECT);
        when(databases.retireGrace()).thenReturn(Duration.ofMillis(20));
        when(permissions.configured()).thenReturn(true);
        for (String project : List.of(PROJECT_A, PROJECT_B, MONGO_PROJECT)) {
            versions.put(project, new AtomicLong(1));
            when(permissions.permissionsFor(project)).thenAnswer(call ->
                    new PermissionSet(project, versions.get(project).get(), List.of(), List.of(), List.of()));
        }
        gateway = TenantDocumentTestGateways.of(databases, permissions, (type, settings) -> {
            builds.incrementAndGet();
            String project = String.valueOf(settings.get("username")).substring("engine_".length());
            return engineOf(project);
        });
        manager = new GraphqlSchemaManager(null, 30, "postgres", GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "",
                null, databases, permissions, new JwtEnabledSetting("true"), false);
        manager.serveTenantDocuments(gateway);
    }

    @AfterEach
    void stop() {
        gateway.close();
        runtime.stop();
    }

    private RealtimeWebSocketHandler handler(boolean natsEnabled) {
        RealtimeWebSocketHandler handler = new RealtimeWebSocketHandler(subscriptions, mapper, null,
                new WebSocketHeartbeat(0), manager, null, runtime);
        handler.natsEnabled(natsEnabled);
        return handler;
    }

    private List<String> subscribe(RealtimeWebSocketHandler handler, String project) throws Exception {
        List<String> sent = new CopyOnWriteArrayList<>();
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(WsRuntime.INITIALISED_KEY, Boolean.TRUE);
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, project);
        attributes.put(GraphQLWebSocketHandler.SESSION_TENANT_KEY, project);
        attributes.put(GraphQLWebSocketHandler.SESSION_PRINCIPAL_KEY, new Principal("user", false, null, Map.of()));
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, "1.1.1.1");
        when(session.getAttributes()).thenReturn(attributes);
        doAnswer(call -> sent.add(((TextMessage) call.getArgument(0)).getPayload())).when(session).sendMessage(any(TextMessage.class));
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(SUBSCRIBE));
        return sent;
    }

    private static CDCEvent insert(String label) {
        return new CDCEvent("INSERT", DATABASE, "orders", "{\"label\":\"" + label + "\"}", 1_767_225_600_000L,
                CDCEvent.DOCUMENT_KIND);
    }

    /** A row change of a table whose schema and name are the database and collection a document subscriber follows. */
    private static CDCEvent rowInsert(String label) {
        return new CDCEvent("INSERT", DATABASE, "orders", "{\"label\":\"" + label + "\"}", 1_767_225_600_000L);
    }

    private static List<String> next(List<String> sent) {
        return sent.stream().filter(message -> message.contains("\"next\"")).toList();
    }

    @Test
    void eachProjectsSubscriberGetsOnlyItsOwnChangeJudgedByItsOwnEngine() throws Exception {
        RealtimeWebSocketHandler handler = handler(true);
        List<String> a = subscribe(handler, PROJECT_A);
        List<String> b = subscribe(handler, PROJECT_B);

        subscriptions.publish(PROJECT_A, insert("only-a"));
        subscriptions.publish(PROJECT_B, insert("only-b"));

        assertThat(next(a)).hasSize(1).first().asString().contains("only-a").contains("\"judgedBy\":\"proj_a\"")
                .doesNotContain("only-b");
        assertThat(next(b)).hasSize(1).first().asString().contains("only-b").contains("\"judgedBy\":\"proj_b\"")
                .doesNotContain("only-a");
    }

    @Test
    void aChangeOfOneProjectNeverReachesTheOtherAndNoTenantChangeReachesEither() throws Exception {
        RealtimeWebSocketHandler handler = handler(true);
        List<String> b = subscribe(handler, PROJECT_B);

        subscriptions.publish(PROJECT_A, insert("only-a"));
        subscriptions.publish(null, insert("untenanted"));

        assertThat(next(b)).isEmpty();
    }

    @Test
    void aRowChangeOfATableNamedLikeTheCollectionNeverReachesTheDocumentSubscriber() throws Exception {
        RealtimeWebSocketHandler handler = handler(true);
        List<String> a = subscribe(handler, PROJECT_A);

        subscriptions.publish(PROJECT_A, rowInsert("a-row"));
        subscriptions.publish(PROJECT_A, insert("a-document"));

        assertThat(next(a)).hasSize(1).first().asString().contains("a-document").doesNotContain("a-row");
    }

    @Test
    void aRuleChangeOfAProjectBuildsItsEngineAnewOnTheNextSubscription() throws Exception {
        RealtimeWebSocketHandler handler = handler(true);
        List<String> before = subscribe(handler, PROJECT_A);
        versions.get(PROJECT_A).incrementAndGet();
        List<String> after = subscribe(handler, PROJECT_A);

        subscriptions.publish(PROJECT_A, insert("x"));

        assertThat(next(before)).hasSize(1);
        assertThat(next(after)).hasSize(1);
    }

    @Test
    void aProjectThatIsNotDocumentDbOpensNoSubscription() throws Exception {
        RealtimeWebSocketHandler handler = handler(true);
        List<String> mongo = subscribe(handler, MONGO_PROJECT);
        List<String> sql = subscribe(handler, SQL_PROJECT);

        subscriptions.publish(MONGO_PROJECT, insert("x"));
        subscriptions.publish(SQL_PROJECT, insert("x"));

        assertThat(mongo).anyMatch(message -> message.contains("\"error\"")).noneMatch(message -> message.contains("\"next\""));
        assertThat(sql).anyMatch(message -> message.contains("\"error\"")).noneMatch(message -> message.contains("\"next\""));
    }

    @Test
    void withRealtimeOffNoDocumentProjectOpensASubscription() throws Exception {
        List<String> a = subscribe(handler(false), PROJECT_A);

        subscriptions.publish(PROJECT_A, insert("x"));

        assertThat(a).anyMatch(message -> message.contains("realtime_unavailable")).noneMatch(message -> message.contains("\"next\""));
    }

    @Test
    void theRealtimeAccessCarriesTheProjectsCurrentPermissionVersionAndABumpRebuildsIt() {
        Principal user = new Principal("user", false, null, Map.of());
        versions.get(PROJECT_A).set(7);
        versions.get(PROJECT_B).set(41);

        long a = manager.realtime(null, PROJECT_A, user, "orders").orElseThrow().permissionsVersion();
        long b = manager.realtime(null, PROJECT_B, user, "orders").orElseThrow().permissionsVersion();
        versions.get(PROJECT_A).set(8);
        long aAfter = manager.realtime(null, PROJECT_A, user, "orders").orElseThrow().permissionsVersion();

        assertThat(List.of(a, b, aAfter)).containsExactly(7L, 41L, 8L);
        assertThat(builds.get()).isEqualTo(3);
    }
}
