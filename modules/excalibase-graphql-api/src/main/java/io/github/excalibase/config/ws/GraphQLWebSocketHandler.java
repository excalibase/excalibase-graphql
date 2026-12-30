package io.github.excalibase.config.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.compiler.RequestedOperation;
import io.github.excalibase.schema.NamingUtils;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.cdc.TableRef;
import io.github.excalibase.observability.requests.RequestMetrics;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.JwtService;
import io.github.excalibase.security.Principal;
import graphql.GraphQLException;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micronaut.context.annotation.Value;
import io.github.excalibase.config.JwtEnabledSetting;
import jakarta.inject.Inject;
import io.micronaut.core.annotation.Nullable;
import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.config.ws.WsSession.TextMessage;
import jakarta.inject.Singleton;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GraphQL over WebSocket handler (graphql-transport-ws protocol) for subscriptions.
 * <p>
 * Does NOT use GraphQL-Java execution -- parses the subscription query to extract the
 * table name, subscribes to the SubscriptionService Reactor sink, and forwards CDC
 * events as "next" messages.
 * </p>
 */
@Singleton
public class GraphQLWebSocketHandler extends TextWsHandler {

    private static final Logger log = LoggerFactory.getLogger(GraphQLWebSocketHandler.class);
    private static final String PAYLOAD = "payload";
    private static final String CHANGES = "Changes";
    static final String SESSION_TENANT_KEY = "excalibase.tenantId";
    /** Verified JWT claims for the session — used by realtime column masking. */
    static final String SESSION_CLAIMS_KEY = "excalibase.jwtClaims";
    /** Project from the URL path — authoritative for RLS (mirrors the HTTP filter). */
    static final String SESSION_PROJECT_KEY = "excalibase.projectId";
    /** The {@link Principal} the session runs as, resolved at the handshake and at connection_init. */
    static final String SESSION_PRINCIPAL_KEY = "excalibase.principal";

    private final SubscriptionService subscriptionService;
    private final ObjectMapper objectMapper;
    private final ObjectReader changeReader;
    private final ObjectMapper changeWriter;
    private final JwtService jwtService;
    private final AccessPlans accessPlans;

    private boolean jwtEnabled;

    /** The parsed setting, the same answer the authentication filter and the schema manager use. */
    @Inject
    void jwtEnabled(JwtEnabledSetting setting) {
        this.jwtEnabled = setting.enabled();
    }

    /**
     * When true, the WS handler REQUIRES a valid JWT on every connection and
     * rejects unauthenticated {@code connection_init}. Gated on the same flag
     * that enables tenant-in-subject parsing, because multi-tenant routing is
     * meaningless without an authenticated tenant claim. When false, auth is
     * verified if present and passes through otherwise — matching the HTTP
     * {@code JwtAuthFilter}'s permissive semantics for legacy single-tenant stacks.
     */
    @Value("${app.nats.tenant-in-subject:false}")
    private boolean wsAuthRequired;

    /** Changes arrive over NATS; without it a subscription is refused, never accepted to deliver nothing. */
    @Value("${app.nats.enabled:false}")
    private boolean natsEnabled;

    /** For tests that build the handler the way the container does, then turn realtime on. */
    void natsEnabled(boolean enabled) {
        this.natsEnabled = enabled;
    }

    // sessionId -> (subscriptionId -> Disposable)
    private final Map<String, Map<String, Disposable>> sessionSubscriptions = new ConcurrentHashMap<>();
    private final WebSocketHeartbeat heartbeat;
    private final RealtimeMetering metering;
    private final ParsedQueries parsedQueries;
    private final WsRuntime runtime;

    /** For tests of one handler: no caps in the way, delivery on the publishing thread. */
    GraphQLWebSocketHandler(SubscriptionService subscriptionService, ObjectMapper objectMapper,
                            @Nullable JwtService jwtService, WebSocketHeartbeat heartbeat,
                            @Nullable AccessPlans accessPlans, @Nullable RequestMetrics requestMetrics,
                            ParsedQueries parsedQueries) {
        this(subscriptionService, objectMapper, jwtService, heartbeat, accessPlans, requestMetrics, parsedQueries,
                WsRuntime.inline());
        this.natsEnabled = true;
    }

    @Inject
    public GraphQLWebSocketHandler(SubscriptionService subscriptionService,
                                   ObjectMapper objectMapper,
                                   @Nullable JwtService jwtService,
                                   WebSocketHeartbeat heartbeat,
                                   AccessPlans accessPlans,
                                   @Nullable RequestMetrics requestMetrics,
                                   ParsedQueries parsedQueries,
                                   WsRuntime runtime) {
        this.runtime = runtime;
        this.parsedQueries = parsedQueries;
        this.subscriptionService = subscriptionService;
        this.objectMapper = objectMapper;
        this.changeReader = RealtimeGate.changeReader(objectMapper);
        this.changeWriter = RealtimeGate.changeWriter(objectMapper);
        this.jwtService = jwtService;
        this.heartbeat = heartbeat;
        this.accessPlans = accessPlans;
        this.metering = new RealtimeMetering(requestMetrics);
    }

    @Override
    public void afterConnectionEstablished(WsSession session) {
        log.debug("WebSocket connection established: {}", session.getId());
        if (!runtime.admit(session)) {
            CloseStatus refusal = runtime.refusal();
            log.info("WS session {} refused: {}", session.getId(), refusal.reason());
            runtime.close(session, refusal);
            return;
        }
        sessionSubscriptions.put(session.getId(), new ConcurrentHashMap<>());
        heartbeat.register(session);
        metering.opened(session);
        runtime.expectInit(session);
        runtime.closeAtExpiry(session);
    }

    @Override
    protected void handleTextMessage(WsSession session, TextMessage message) throws Exception {
        Map<String, Object> msg = objectMapper.readValue(
                message.getPayload(), new TypeReference<>() {});
        String type = (String) msg.get("type");

        switch (type) {
            case "connection_init" -> handleConnectionInit(session, msg);
            case "ping" -> sendMessage(session, "{\"type\":\"pong\"}");
            case "subscribe" -> handleSubscribe(session, msg);
            case "complete" -> handleComplete(session, msg);
            default -> log.warn("Unknown message type: {}", type);
        }
    }

    @Override
    public void afterConnectionClosed(WsSession session, CloseStatus status) {
        log.debug("WebSocket closed for session {}: {}", session.getId(), status);
        heartbeat.unregister(session);
        metering.closed(session);
        runtime.release(session);
        Map<String, Disposable> subs = sessionSubscriptions.remove(session.getId());
        if (subs != null) {
            subs.values().forEach(disposable -> {
                try {
                    disposable.dispose();
                } catch (Exception e) {
                    log.warn("Error disposing subscription: ", e);
                }
            });
            log.debug("Disposed {} subscriptions for session {}", subs.size(), session.getId());
        }
    }

    @Override
    public List<String> getSubProtocols() {
        return List.of("graphql-transport-ws");
    }

    // -- Private handlers --

    /**
     * Resolves who the session runs as before acknowledging it; see {@link WsSessionAuth}.
     * With JWT disabled there is no authentication and no principal.
     */
    @SuppressWarnings("unchecked")
    private void handleConnectionInit(WsSession session, Map<String, Object> msg) {
        log.info("WS session {} received connection_init", session.getId());
        if (jwtEnabled) {
            Map<String, Object> payload = msg.get(PAYLOAD) instanceof Map<?, ?> map
                    ? (Map<String, Object>) map : Map.of();
            try {
                WsSessionAuth.onConnectionInit(jwtService, wsAuthRequired, payload, session.getAttributes());
            } catch (WsSessionAuth.Failure failure) {
                closeWithAuthError(session, failure.getMessage(), failure.code());
                return;
            }
            log.info("WS session {} runs as role '{}' for tenant '{}'", session.getId(),
                    principalOf(session).role(), session.getAttributes().get(SESSION_TENANT_KEY));
        }
        runtime.initialised(session);
        runtime.closeAtExpiry(session);
        sendMessage(session, "{\"type\":\"connection_ack\"}");
    }

    static Principal principalOf(WsSession session) {
        return (Principal) session.getAttributes().get(SESSION_PRINCIPAL_KEY);
    }

    private void closeWithAuthError(WsSession session, String reason, String category) {
        log.info("WS session {} refused: {}", session.getId(), category);
        try {
            sendMessage(session, objectMapper.writeValueAsString(Map.of(
                    "type", "connection_error",
                    PAYLOAD, Map.of("message", reason)
            )));
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize connection_error", e);
        }
        try {
            session.close(CloseStatus.POLICY_VIOLATION.withReason(reason));
        } catch (IOException e) {
            log.warn("Error closing unauthenticated session", e);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleSubscribe(WsSession session, Map<String, Object> msg) {
        if (!runtime.isInitialised(session)) {
            runtime.close(session, WsClose.UNAUTHORIZED);
            return;
        }
        String id = (String) msg.get("id");
        Map<String, Object> payloadMap = (Map<String, Object>) msg.get(PAYLOAD);
        String query = (String) payloadMap.get("query");

        Map<String, Disposable> sessionSubs = sessionSubscriptions.get(session.getId());
        if (sessionSubs == null) {
            sendError(session, id, "Session not properly initialized");
            return;
        }

        // Cancel existing subscription with same ID
        Disposable existing = sessionSubs.remove(id);
        if (existing != null) {
            existing.dispose();
        }

        // Extract table name and field name from subscription query
        String[] extracted;
        try {
            extracted = extractTableAndFieldFromSubscription(query, payloadMap.get("operationName"));
        } catch (OperationNotChosen refused) {
            sendError(session, id, refused.getMessage());
            return;
        }
        if (extracted.length == 0) {
            sendError(session, id, "Could not extract table name from subscription query");
            return;
        }
        String fieldName = extracted[1];
        // a document collection is named as declared; a SQL table by the snake_case of its field
        boolean documents = documentProject(session);
        String tableName = documents ? fieldName.substring(0, fieldName.length() - CHANGES.length()) : extracted[0];

        long generation = runtime.permissionGeneration(session);
        RealtimeGate.Opening opening = RealtimeGate.open(accessPlans, session, tableName, natsEnabled);
        if (opening.delivery() == null) {
            sendError(session, id, opening.refusal());
            if (opening.unavailable()) {
                closeUnavailable(session);
            }
            return;
        }
        RealtimeGate.Delivery delivery = opening.delivery();
        if (!runtime.openedUnder(session, delivery.permissionsVersion(), generation)) {
            return;
        }

        if (runtime.atSessionCap(sessionSubs.size())) {
            sendError(session, id, "Too many subscriptions on this connection");
            return;
        }
        if (!runtime.reserveSubscription(session)) {
            sendError(session, id, "Too many subscriptions for this project");
            return;
        }

        String tenantId = RealtimeGate.sinkTenant(session, wsAuthRequired);
        log.info("Starting subscription '{}' for tenant '{}' table '{}' (field: '{}'), session {}",
                id, tenantId, tableName, fieldName, session.getId());

        // Changes are published under schema.table: subscribe to the table the field resolved to, so a
        // bare field name of the default schema receives them too. Delivery runs off the publishing thread.
        Disposable disposable;
        try {
            SessionOutbox outbox = runtime.outbox(session);
            Flux<CDCEvent> changes = changesOf(documents, tenantId, sinkKeys(delivery, tableName));
            disposable = runtime.counted(session,
                    changes.subscribe(event -> outbox.submit(() -> forward(session, id, fieldName, delivery, event))));
        } catch (RuntimeException failure) {
            runtime.cancelReservation(session);
            throw failure;
        }

        sessionSubs.put(id, disposable);
        // A close that ran during the subscribe has already emptied and unregistered the map: this one is
        // nobody's, so it is disposed here, which also gives its project slot back.
        if (sessionSubscriptions.get(session.getId()) != sessionSubs) {
            disposable.dispose();
        }
    }

    private boolean documentProject(WsSession session) {
        return accessPlans != null
                && accessPlans.documentProject((String) session.getAttributes().get(SESSION_PROJECT_KEY));
    }

    /** The changes of every key, from the document sinks for a document project and the row sinks otherwise. */
    private Flux<CDCEvent> changesOf(boolean documents, String tenantId, List<TableRef> keys) {
        return Flux.merge(keys.stream()
                .map(key -> documents ? subscriptionService.subscribeDocuments(tenantId, key)
                        : subscriptionService.subscribe(tenantId, key)).toList());
    }

    /**
     * The sinks a subscription listens on. A planned table has one, its own pair. With no plan the
     * field name is all there is: it can read {@code schema_table} or be a bare table, so both are tried.
     */
    private static List<TableRef> sinkKeys(RealtimeGate.Delivery delivery, String tableName) {
        if (delivery.access() != null) {
            return List.of(delivery.access().tableRef());
        }
        String qualified = tableName.replaceFirst("_", ".");
        return qualified.equals(tableName) ? List.of(TableRef.parse(tableName))
                : List.of(TableRef.parse(tableName), TableRef.parse(qualified));
    }

    /** Sends one change, only as far as the subscriber's role may read it. */
    private void forward(WsSession session, String id, String fieldName, RealtimeGate.Delivery delivery,
                         CDCEvent event) {
        if (!delivery.isFor(event)) {
            return;
        }
        Optional<Object> data = delivery.renderForGraphql(event, parseEventData(event.data()));
        if (data.isEmpty()) {
            return;
        }
        Map<String, Object> changeData = Map.of(
                "operation", event.type(),
                "table", event.table(),
                "data", data.get(),
                "timestamp", Instant.ofEpochMilli(event.timestamp()).toString()
        );
        Map<String, Object> nextMsg = Map.of(
                "type", "next",
                "id", id,
                PAYLOAD, Map.of("data", Map.of(fieldName, changeData))
        );
        try {
            if (sendMessage(session, changeWriter.writeValueAsString(nextMsg))) {
                metering.delivered(session);
            }
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize CDC event for subscription {}: ", id, e);
        }
    }

    private Object parseEventData(String data) {
        if (data == null || data.isBlank()) return "";
        try {
            return changeReader.readValue(data);
        } catch (Exception _) {
            return data;
        }
    }

    /** The permissions could not be read: the session is closed like any other request is refused. */
    private void closeUnavailable(WsSession session) {
        try {
            session.close(CloseStatus.SERVICE_OVERLOAD.withReason(PermissionsUnavailableException.CODE));
        } catch (IOException e) {
            log.warn("Error closing session {}", session.getId(), e);
        }
    }

    private void handleComplete(WsSession session, Map<String, Object> msg) {
        String id = (String) msg.get("id");
        Map<String, Disposable> sessionSubs = sessionSubscriptions.get(session.getId());
        if (sessionSubs != null) {
            Disposable disposable = sessionSubs.remove(id);
            if (disposable != null) {
                disposable.dispose();
                log.debug("Cancelled subscription {} for session {}", id, session.getId());
            }
        }
    }

    /**
     * Extract table name (snake_case) and field name from a subscription query.
     * E.g., "subscription { customerChanges { operation table data } }" -> ["customer", "customerChanges"]
     * E.g., "subscription { orderItemsChanges { ... } }" -> ["order_items", "orderItemsChanges"]
     *
     * @return [tableName, fieldName], empty if parsing fails
     * @throws OperationNotChosen the request's operationName picks no one operation
     */
    String[] extractTableAndFieldFromSubscription(String query, Object operationName) {
        try {
            Document doc = chosen(parsedQueries.parse(query), operationName);
            List<OperationDefinition> ops = doc.getDefinitionsOfType(OperationDefinition.class);
            if (ops.isEmpty()) {
                return new String[0];
            }
            OperationDefinition op = ops.getFirst();
            for (Selection<?> sel : op.getSelectionSet().getSelections()) {
                if (sel instanceof Field field) {
                    String name = field.getName(); // e.g., "customerChanges"
                    if (name.endsWith(CHANGES)) {
                        String tablePart = name.substring(0, name.length() - CHANGES.length());
                        // camelCase -> snake_case (e.g., "testSchemaCustomer" -> "test_schema.customer")
                        String snakeName = NamingUtils.camelToSnakeCase(tablePart);
                        // Convert underscore-joined schema_table to dot-separated schema.table
                        // by checking if it matches a compound key pattern (contains underscore that represents schema separator)
                        // Simple approach: use the snake_case name as-is (becomes sink key)
                        return new String[]{snakeName, name};
                    }
                }
            }
        } catch (OperationNotChosen refused) {
            throw refused;
        } catch (Exception e) {
            // The query is client input: its size and the parser's reason are enough to diagnose.
            log.warn("Failed to parse a subscription query of {} characters: {}",
                    query == null ? 0 : query.length(), e.getClass().getSimpleName());
        }
        return new String[0];
    }

    private static Document chosen(Document document, Object operationName) {
        try {
            return RequestedOperation.of(document, RequestedOperation.name(operationName));
        } catch (GraphQLException | IllegalArgumentException refused) {
            throw new OperationNotChosen(refused.getMessage());
        }
    }

    /** The message names the request's own mistake, so the subscriber is told it. */
    static final class OperationNotChosen extends RuntimeException {
        OperationNotChosen(String message) {
            super(message);
        }
    }

    private void sendError(WsSession session, String id, String message) {
        try {
            String json = objectMapper.writeValueAsString(Map.of(
                    "type", "error",
                    "id", id,
                    PAYLOAD, Map.of("message", message)
            ));
            sendMessage(session, json);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize error message: ", e);
        }
    }

    /** True when the message went out. */
    private boolean sendMessage(WsSession session, String message) {
        try {
            // Serialise on the session send lock: subscription results fan out from
            // multiple Reactor threads onto one session, and the heartbeat pings on
            // another — a raw WsSession is not safe for concurrent sends.
            synchronized (WsSession.lockOf(session)) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(message));
                    return true;
                }
                log.warn("Attempted to send message to closed session {}", session.getId());
                return false;
            }
        } catch (IOException e) {
            log.error("Failed to send WebSocket message to session {}: ", session.getId(), e);
            return false;
        }
    }
}
