package io.github.excalibase.config.ws;

import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.config.ws.WsSession.TextMessage;
import io.github.excalibase.compiler.ParsedQueries;
import graphql.parser.Parser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.TableRef;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.observability.requests.RequestMetrics;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.StubbedSchemaManager;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the GraphQL-over-WebSocket handler delivers per subscriber (audit C2): only tables the role can
 * select, only rows its select filter passes, only its select columns — decided by its access plan,
 * as on the query and REST paths.
 */
class GraphQLWebSocketHandlerTest {

    private static final String ROLE = "app_authenticated";
    private static final String OWNED = "{\"owner_id\":{\"_eq\":\"X-Excalibase-User-Id\"}}";

    private SubscriptionService subscriptionService;
    private ObjectMapper mapper;
    private final List<String> probes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        subscriptionService = new SubscriptionService();
        mapper = new ObjectMapper();
    }


    private static SchemaInfo schema() {
        SchemaInfo schema = new SchemaInfo();
        for (String table : List.of("public.notes", "public.things", "public.orgs")) {
            schema.setTableSchema(table, "public");
            schema.addColumn(table, "id", "integer");
            schema.addPrimaryKey(table, "id");
        }
        schema.addColumn("public.notes", "owner_id", "text");
        schema.addColumn("public.notes", "secret", "text");
        schema.addColumn("public.notes", "org_id", "integer");
        schema.addColumn("public.things", "secret", "text");
        schema.addColumn("public.things", "name", "text");
        schema.addColumn("public.things", "made_at", "timestamp with time zone");
        schema.addColumn("public.things", "seen_at", "timestamp without time zone");
        schema.addColumn("public.orgs", "name", "text");
        schema.addForeignKey("public.notes", "org_id", "public.orgs", "id");
        return schema;
    }

    private static String entry(String table, String select) {
        return "{\"table\":\"" + table + "\",\"role\":\"" + ROLE + "\",\"select\":" + select + "}";
    }

    private GraphQLWebSocketHandler handler(String... tableEntries) {
        AccessPlans plans = StubbedSchemaManager.withDocument(schema(),
                StubbedSchemaManager.document("p1", tableEntries), (sql, params) -> probes.add(sql));
        return new GraphQLWebSocketHandler(subscriptionService, mapper,
                (JwtService) null, new WebSocketHeartbeat(0), plans,
                (RequestMetrics) null, new ParsedQueries(1_000_000, Parser::parse));
    }

    private WsSession session(List<String> sink, String projectId, JwtClaims claims) throws Exception {
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("gql-session-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attrs = new ConcurrentHashMap<>();
        if (projectId != null) {
            attrs.put(GraphQLWebSocketHandler.SESSION_TENANT_KEY, projectId);
            // The handshake interceptor sets the path project; the plan is that project's.
            attrs.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, projectId);
        }
        if (claims != null) {
            attrs.put(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY, claims);
            attrs.put(GraphQLWebSocketHandler.SESSION_PRINCIPAL_KEY, principalOf(claims));
        }
        attrs.put(WsRuntime.INITIALISED_KEY, Boolean.TRUE);
        when(session.getAttributes()).thenReturn(attrs);
        doAnswer(invocation -> {
            TextMessage msg = invocation.getArgument(0);
            if (!msg.getPayload().contains("connection_ack")) {
                sink.add(msg.getPayload());
            }
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        return session;
    }

    private static JwtClaims user(String userId) {
        return new JwtClaims(userId, "p1", "acme", "demo", "", ROLE, "u@x.com", "authenticated", 0L,
                Map.of(), null);
    }

    private static Principal principalOf(JwtClaims claims) {
        return Principal.SERVICE.equals(claims.role())
                ? new Principal(Principal.SERVICE, true, claims, Map.of())
                : new Principal(claims.role(), false, claims, Map.of());
    }

    private static final String TWO_SUBSCRIPTIONS =
            "subscription A { thingsChanges { table data } } subscription B { notesChanges { table data } }";

    private void subscribeNamed(GraphQLWebSocketHandler handler, WsSession session, Object operationName)
            throws Exception {
        Map<String, Object> payload = new java.util.HashMap<>();
        payload.put("query", TWO_SUBSCRIPTIONS);
        payload.put("operationName", operationName);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"connection_init\"}"));
        handler.handleTextMessage(session, new TextMessage(mapper.writeValueAsString(
                Map.of("type", "subscribe", "id", "s1", "payload", payload))));
    }

    @Test
    @DisplayName("the named subscription is the one that delivers, not the first in the document")
    void theNamedSubscriptionIsOpened() throws Exception {
        List<String> sink = new ArrayList<>();
        WsSession session = session(sink, "p1", user("u1"));
        subscribeNamed(handler(entry("public.things", "{\"filter\":{},\"columns\":\"*\"}"),
                entry("public.notes", "{\"filter\":{},\"columns\":\"*\"}")), session, "B");

        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "things", "{\"id\":1}", 0L));
        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "notes", "{\"id\":2}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sink.isEmpty());
        assertThat(sink).singleElement().asString().contains("notesChanges").doesNotContain("thingsChanges");
    }

    @Test
    void subscriptionsWithoutAName_orWithAWrongOne_areRefused() throws Exception {
        for (Object name : new Object[] {null, "C", 7}) {
            List<String> sink = new ArrayList<>();
            WsSession session = session(sink, "p1", user("u1"));

            subscribeNamed(handler(entry("public.things", "{\"filter\":{},\"columns\":\"*\"}")), session, name);

            assertThat(sink).as("name " + name).singleElement().asString().contains("\"error\"")
                    .containsIgnoringCase("operation");
            assertThat(sink.getFirst()).doesNotContain("Could not extract");
        }
    }

    @Test
    @DisplayName("fragments of either subscription, or a cycle in the other, do not keep the named one from opening")
    void theNamedSubscriptionOpensBesideFragments() throws Exception {
        String document = "subscription A { thingsChanges { ...F } } subscription B { notesChanges { ...G } } "
                + "fragment F on Things { ...H } fragment H on Things { ...F } fragment G on Notes { table data }";
        List<String> sink = new ArrayList<>();
        WsSession session = session(sink, "p1", user("u1"));
        GraphQLWebSocketHandler handler = handler(entry("public.notes", "{\"filter\":{},\"columns\":\"*\"}"));
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"connection_init\"}"));
        handler.handleTextMessage(session, new TextMessage(mapper.writeValueAsString(Map.of("type", "subscribe",
                "id", "s1", "payload", Map.of("query", document, "operationName", "B")))));

        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "notes", "{\"id\":2}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sink.isEmpty());
        assertThat(sink).singleElement().asString().contains("notesChanges").doesNotContain("\"error\"");
    }

    private void subscribe(GraphQLWebSocketHandler handler, WsSession session, String field) throws Exception {
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"connection_init\"}"));
        handler.handleTextMessage(session, new TextMessage(mapper.writeValueAsString(Map.of(
                "type", "subscribe", "id", "s1",
                "payload", Map.of("query", "subscription { " + field + " { operation table data timestamp } }")))));
    }

    /** The "data" object embedded in a graphql-transport-ws "next" message. */
    private JsonNode deliveredData(String raw) throws Exception {
        // payload.data.<field>.data
        JsonNode fieldNode = mapper.readTree(raw).get("payload").get("data").elements().next();
        return fieldNode.get("data");
    }

    @Test
    @DisplayName("the select filter delivers only the subscriber's rows over GraphQL WS")
    void rowFilter_deliversOnlyOwnRows() throws Exception {
        var handler = handler(entry("public.notes", "{\"filter\":" + OWNED + ",\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "notesChanges");

        subscriptionService.publish("p1", new CDCEvent(
                "INSERT", "public", "notes", "{\"id\":1,\"owner_id\":\"u-2\"}", 0L));
        subscriptionService.publish("p1", new CDCEvent(
                "INSERT", "public", "notes", "{\"id\":2,\"owner_id\":\"u-1\"}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(sent).hasSize(1);
        assertThat(deliveredData(sent.getFirst()).get("id").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("only the select columns reach the GraphQL WS payload")
    void columns_onlyTheSelectColumnsAreDelivered() throws Exception {
        var handler = handler(entry("public.things", "{\"filter\":{},\"columns\":[\"id\",\"name\"]}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "thingsChanges");

        subscriptionService.publish("p1", new CDCEvent(
                "INSERT", "public", "things", "{\"id\":1,\"secret\":\"x\",\"name\":\"n\"}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        JsonNode data = deliveredData(sent.getFirst());
        assertThat(data.has("secret")).isFalse();
        assertThat(data.get("name").asText()).isEqualTo("n");
        assertThat(data.get("id").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("a table the role cannot select is refused at subscribe")
    void unselectableTable_isRefused() throws Exception {
        var handler = handler(entry("public.notes", "{\"filter\":{},\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "thingsChanges");

        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "things", "{\"id\":1}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(sent).hasSize(1);
        assertThat(mapper.readTree(sent.getFirst()).get("type").asText()).isEqualTo("error");
    }

    @Test
    @DisplayName("a service session sees every row and column")
    void serviceSession_seesEverything() throws Exception {
        var handler = handler(entry("public.things", "{\"filter\":{},\"columns\":[\"id\"]}"));
        var sent = new ArrayList<String>();
        var service = new JwtClaims("svc", "p1", "acme", "demo", "", "service", "apikey:1", "service", 1L);
        var session = session(sent, "p1", service);
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "thingsChanges");

        subscriptionService.publish("p1", new CDCEvent(
                "INSERT", "public", "things", "{\"id\":1,\"owner_id\":\"someone\",\"secret\":\"x\"}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(deliveredData(sent.getFirst()).get("secret").asText()).isEqualTo("x");
    }

    @Test
    @DisplayName("an UPDATE is judged on its old and new images, and each image is projected")
    void update_judgedPerImageAndProjected() throws Exception {
        var handler = handler(entry("public.notes",
                "{\"filter\":" + OWNED + ",\"columns\":[\"id\",\"owner_id\"]}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "notesChanges");

        subscriptionService.publish("p1", new CDCEvent("UPDATE", "public", "notes",
                "{\"old\":{\"id\":1,\"owner_id\":\"u-2\",\"secret\":\"x\"},"
                        + "\"new\":{\"id\":1,\"owner_id\":\"u-2\",\"secret\":\"y\"}}", 0L));
        subscriptionService.publish("p1", new CDCEvent("UPDATE", "public", "notes",
                "{\"old\":{\"id\":2,\"owner_id\":\"u-1\",\"secret\":\"x\"},"
                        + "\"new\":{\"id\":2,\"owner_id\":\"u-1\",\"secret\":\"y\"}}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(sent).hasSize(1);
        JsonNode data = deliveredData(sent.getFirst());
        assertThat(data.get("new").get("id").asInt()).isEqualTo(2);
        assertThat(data.get("new").has("secret")).isFalse();
        assertThat(data.get("old").has("secret")).isFalse();
    }

    @Test
    @DisplayName("a relationship filter asks the database for a row that exists, never for a deleted one")
    void relationshipFilter_probesForExistingRowsOnly() throws Exception {
        var handler = handler(entry("public.notes",
                "{\"filter\":{\"publicOrgId\":{\"name\":{\"_eq\":\"acme\"}}},\"columns\":\"*\"}"),
                entry("public.orgs", "{\"filter\":{},\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "notesChanges");

        subscriptionService.publish("p1", new CDCEvent("DELETE", "public", "notes", "{\"id\":3,\"org_id\":1}", 0L));
        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "notes", "{\"id\":4,\"org_id\":1}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(sent).hasSize(1);
        assertThat(deliveredData(sent.getFirst()).get("id").asInt()).isEqualTo(4);
        assertThat(probes).hasSize(1);
    }

    @Test
    @DisplayName("a session without a project is refused and is given no events")
    void noProject_isRefused() throws Exception {
        var handler = handler();
        var sent = new ArrayList<String>();
        var session = session(sent, null, null);
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "widgetChanges");

        subscriptionService.publish(null, new CDCEvent(
                "INSERT", null, "widget", "{\"id\":7}", 0L));

        assertThat(subscriptionService.hasSubscribers(null, new TableRef(null, "widget"))).isFalse();
        assertThat(sent).noneMatch(message -> message.contains("\"next\""));
    }

    @Test
    @DisplayName("the schema-prefixed field and the bare one both deliver the table's changes")
    void prefixedAndBareFieldNames_bothDeliver() throws Exception {
        var handler = handler(entry("public.things", "{\"filter\":{},\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "publicThingsChanges");

        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "things", "{\"id\":5}", 0L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(deliveredData(sent.getFirst()).get("id").asInt()).isEqualTo(5);
    }

    @Test
    @DisplayName("a field that names no table is refused, never silently subscribed")
    void anUnknownField_isRefused() throws Exception {
        var handler = handler(entry("public.things", "{\"filter\":{},\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "thingyChanges");

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        assertThat(mapper.readTree(sent.getFirst()).get("type").asText()).isEqualTo("error");
    }

    @Test
    @DisplayName("times read like REST: the change's timestamp in ISO-8601, timestamp columns as row_to_json writes them")
    void timestamps_matchTheRestFormat() throws Exception {
        var handler = handler(entry("public.things", "{\"filter\":{},\"columns\":\"*\"}"));
        var sent = new ArrayList<String>();
        var session = session(sent, "p1", user("u-1"));
        handler.afterConnectionEstablished(session);
        subscribe(handler, session, "thingsChanges");

        subscriptionService.publish("p1", new CDCEvent("INSERT", "public", "things",
                "{\"id\":1,\"name\":\"2026-10-07 10:00:00+00\",\"made_at\":\"2026-10-07 10:00:00.123+00\","
                        + "\"seen_at\":\"2026-10-07 10:00:00\"}", 1_791_367_200_000L));

        await().atMost(Duration.ofSeconds(2)).until(() -> !sent.isEmpty());
        JsonNode change = mapper.readTree(sent.getFirst()).get("payload").get("data").get("thingsChanges");
        assertThat(change.get("timestamp").asText()).isEqualTo("2026-10-07T10:00:00Z");
        assertThat(change.get("data").get("made_at").asText()).isEqualTo("2026-10-07T10:00:00.123+00:00");
        assertThat(change.get("data").get("seen_at").asText()).isEqualTo("2026-10-07T10:00:00");
        assertThat(change.get("data").get("name").asText()).isEqualTo("2026-10-07 10:00:00+00");
    }
}
