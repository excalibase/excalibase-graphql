package io.github.excalibase.cdc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.nats.client.Dispatcher;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.JetStreamManagement;
import io.nats.client.impl.NatsJetStreamMetaData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NatsCDCServiceTest {

    private static final String DOTTED_COLLECTION = "fs.files";

    @Mock
    SubscriptionService subscriptionService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private NatsCDCService service;

    @BeforeEach
    void setUp() {
        service = new NatsCDCService(subscriptionService, objectMapper);
    }

    @Test
    @DisplayName("start does nothing and leaves running=false when nats is disabled")
    void start_disabled_isNoop() {
        Fields.set(service, "natsEnabled", false);

        service.start();

        assertThat(service.isRunning()).isFalse();
        verify(subscriptionService, never()).publish(any(), any());
    }

    @Test
    @DisplayName("stop is safe to call when start never ran")
    void stop_withNoConnection_doesNotThrow() {
        service.stop();
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    @DisplayName("stop closes the connection and marks the service stopped")
    void stop_closesConnection() throws Exception {
        Connection conn = org.mockito.Mockito.mock(Connection.class);
        Fields.set(service, "natsConnection", conn);
        Fields.set(service, "running", new java.util.concurrent.atomic.AtomicBoolean(true));

        service.stop();

        verify(conn).close();
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    @DisplayName("handleMessage publishes INSERT events via SubscriptionService (legacy null tenant)")
    void handleMessage_insertEvent_publishes() throws Exception {
        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService).publish((String) org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(event));
        verify(msg).ack();
    }

    @Test
    @DisplayName("handleMessage publishes UPDATE events")
    void handleMessage_updateEvent_publishes() throws Exception {
        CDCEvent event = new CDCEvent("UPDATE", "public", "customers", "{\"id\":1}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService).publish((String) org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(event));
    }

    @Test
    @DisplayName("handleMessage publishes DELETE events")
    void handleMessage_deleteEvent_publishes() throws Exception {
        CDCEvent event = new CDCEvent("DELETE", "public", "customers", "{\"id\":1}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService).publish((String) org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(event));
    }

    @Test
    @DisplayName("handleMessage ignores non-DML, non-DDL events (e.g. HEARTBEAT)")
    void handleMessage_heartbeat_doesNotPublish() throws Exception {
        CDCEvent event = new CDCEvent("HEARTBEAT", null, null, null, 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService, never()).publish(any(), any());
        verify(msg).ack();
    }

    @Test
    @DisplayName("a TRUNCATE is acknowledged and never reaches a subscriber, as on every database")
    void handleMessage_truncate_isAckedAndNotPublished() throws Exception {
        CDCEvent event = new CDCEvent("TRUNCATE", "shop", "orders", "{\"options\":0}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService, never()).publish(any(), any());
        verify(msg).ack();
    }

    @Test
    @DisplayName("a MySQL TRUNCATE arrives as DDL: the schema reloads, no subscriber is told")
    void handleMessage_mysqlTruncateAsDdl_reloadsButPublishesNothing() throws Exception {
        AtomicInteger reloads = new AtomicInteger();
        service.setSchemaReloadCallback(reloads::incrementAndGet);
        CDCEvent event = new CDCEvent("DDL", "shop", null, "TRUNCATE TABLE orders", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        assertThat(reloads).hasValue(1);
        verify(subscriptionService, never()).publish(any(), any());
    }

    @Test
    @DisplayName("handleMessage with DML event but null table does not publish")
    void handleMessage_dmlWithNullTable_doesNotPublish() throws Exception {
        CDCEvent event = new CDCEvent("INSERT", "public", null, "{}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService, never()).publish(any(), any());
    }

    @Test
    @DisplayName("handleMessage triggers every registered schema reload callback on DDL")
    void handleMessage_ddlEvent_invokesAllCallbacks() throws Exception {
        AtomicInteger firstCount = new AtomicInteger();
        AtomicInteger secondCount = new AtomicInteger();
        service.setSchemaReloadCallback(firstCount::incrementAndGet);
        service.setSchemaReloadCallback(secondCount::incrementAndGet);

        CDCEvent ddl = new CDCEvent("DDL", "public", null, null, 1000L);
        Message msg = mockMessage(ddl);

        invokeHandleMessage(msg);

        assertThat(firstCount).hasValue(1);
        assertThat(secondCount).hasValue(1);
        verify(subscriptionService, never()).publish(any(), any());
        verify(msg).ack();
    }

    @Test
    @DisplayName("handleMessage with DDL but no callbacks registered does not throw")
    void handleMessage_ddlEvent_noCallbacks_doesNotThrow() throws Exception {
        CDCEvent ddl = new CDCEvent("DDL", "public", null, null, 1000L);
        Message msg = mockMessage(ddl);

        invokeHandleMessage(msg);

        verify(msg).ack();
    }

    @Test
    @DisplayName("handleMessage terminates a message that can never be parsed instead of acking it")
    void handleMessage_invalidJson_terminates() throws Exception {
        Message msg = org.mockito.Mockito.mock(Message.class);
        when(msg.getData()).thenReturn("not-json".getBytes(StandardCharsets.UTF_8));
        when(msg.getSubject()).thenReturn("cdc.customers");

        invokeHandleMessage(msg);

        verify(msg).term();
        verify(msg, never()).ack();
        verify(subscriptionService, never()).publish(any(), any());
    }

    @Test
    @DisplayName("handleMessage asks for redelivery when a schema reload fails, and does not ack")
    void handleMessage_reloadFails_naksForRedelivery() throws Exception {
        service.setSchemaReloadCallback(() -> {
            throw new IllegalStateException("database unavailable");
        });
        Message msg = mockMessage(new CDCEvent("DDL", "public", null, null, 1000L));

        invokeHandleMessage(msg);

        verify(msg).nakWithDelay(any(Duration.class));
        verify(msg, never()).ack();
    }

    @Test
    @DisplayName("handleMessage acks only after the event was handed to subscribers")
    void handleMessage_acksAfterPublishing() throws Exception {
        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1000L);
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        InOrder order = inOrder(subscriptionService, msg);
        order.verify(subscriptionService).publish((String) org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(event));
        order.verify(msg).ack();
    }

    @Test
    @DisplayName("stop releases a subscription owned by a dispatcher without throwing")
    void stop_unsubscribesThroughTheDispatcher() throws Exception {
        JetStreamSubscription sub = org.mockito.Mockito.mock(JetStreamSubscription.class);
        Dispatcher dispatcher = mock(Dispatcher.class);
        Connection conn = org.mockito.Mockito.mock(Connection.class);
        Fields.set(service, "subscription", sub);
        Fields.set(service, "dispatcher", dispatcher);
        Fields.set(service, "natsConnection", conn);

        service.stop();

        verify(dispatcher).unsubscribe(sub);
        verify(sub, never()).unsubscribe();
        verify(conn).close();
    }

    // ─── Tenant parsing from subject ─────────────────────────────────────────

    @Test
    @DisplayName("handleMessage with tenant-in-subject=false publishes with null tenant (legacy)")
    void handleMessage_tenantModeOff_publishesWithNullTenant() throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", false);

        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1L);
        // tenant mode off — subject is not parsed, stub not needed
        Message msg = mockMessage(event);

        invokeHandleMessage(msg);

        verify(subscriptionService).publish((String) org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(event));
        verify(msg).ack();
    }

    @Test
    @DisplayName("handleMessage with tenant-in-subject=true extracts single-token tenant from subject")
    void handleMessage_tenantMode_singleTokenTenant() throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", true);

        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1L);
        Message msg = mockMessageWithSubject(event, "cdc.proj_abc123.public.customers");

        invokeHandleMessage(msg);

        verify(subscriptionService).publish("proj_abc123", event);
    }

    @Test
    @DisplayName("handleMessage with tenant-in-subject=true extracts multi-token tenant (e.g. org.project)")
    void handleMessage_tenantMode_multiTokenTenant() throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", true);

        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1L);
        Message msg = mockMessageWithSubject(event, "cdc.acme-corp.app-a.public.customers");

        invokeHandleMessage(msg);

        verify(subscriptionService).publish("acme-corp.app-a", event);
    }

    @Test
    @DisplayName("handleMessage with tenant-in-subject=true and no tenant tokens falls back to null tenant")
    void handleMessage_tenantMode_noTenantTokens_fallsBackToNull() throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", true);

        CDCEvent event = new CDCEvent("INSERT", "public", "customers", "{\"id\":1}", 1L);
        Message msg = mockMessageWithSubject(event, "cdc.public.customers");

        invokeHandleMessage(msg);

        // Subject has only prefix + schema + table (no tenant segment). Publish with null tenant.
        verify(subscriptionService).publish(
                (String) org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(event));
    }

    @Test
    @DisplayName("a collection name with a dot arrives under the watcher's sanitized subject and keeps its tenant")
    void handleMessage_tenantMode_sanitizedDottedCollection() throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", true);

        CDCEvent event = new CDCEvent("INSERT", "app", DOTTED_COLLECTION, "{}", 1L);
        Message msg = mockMessageWithSubject(event, "cdc.proj_abc123.app.fs_files");

        invokeHandleMessage(msg);

        verify(subscriptionService).publish("proj_abc123", event);
    }

    static Stream<Arguments> subjectsThatGiveNoTenant() {
        return Stream.of(
                Arguments.of("the sanitized suffix must match the body exactly: another collection's subject",
                        "app", DOTTED_COLLECTION, "cdc.proj_abc123.app.fs_chunks"),
                Arguments.of("the schema must start a token: a subject that only ends in the same characters",
                        "public", "customers", "cdc.proj_abc123.notpublic.customers"),
                Arguments.of("the sanitized schema must start a token too",
                        "app", DOTTED_COLLECTION, "cdc.proj_abc123.myapp.fs_files"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("subjectsThatGiveNoTenant")
    void handleMessage_tenantMode_subjectWithoutWholeTokens_givesNoTenant(
            String description, String schema, String table, String subject) throws Exception {
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "tenantInSubject", true);

        CDCEvent event = new CDCEvent("INSERT", schema, table, "{}", 1L);
        Message msg = mockMessageWithSubject(event, subject);

        invokeHandleMessage(msg);

        verify(subscriptionService).publish((String) isNull(), eq(event));
    }

    private Message mockMessageWithSubject(CDCEvent event, String subject) throws Exception {
        Message msg = org.mockito.Mockito.mock(Message.class);
        when(msg.getData()).thenReturn(objectMapper.writeValueAsBytes(event));
        when(msg.getSubject()).thenReturn(subject);
        return msg;
    }

    private Message mockMessage(CDCEvent event) throws Exception {
        Message msg = org.mockito.Mockito.mock(Message.class);
        byte[] bytes = objectMapper.writeValueAsBytes(event);
        when(msg.getData()).thenReturn(bytes);
        return msg;
    }

    private void invokeHandleMessage(Message msg) throws Exception {
        Method method = NatsCDCService.class.getDeclaredMethod("handleMessage", Message.class);
        method.setAccessible(true);
        method.invoke(service, msg);
    }

    private Message gapMessage(String subject) {
        Message msg = mock(Message.class);
        when(msg.getData()).thenReturn(
                "{\"type\":\"GAP\",\"schema\":\"_cdc\",\"table\":\"_gap\"}".getBytes(StandardCharsets.UTF_8));
        org.mockito.Mockito.lenient().when(msg.getSubject()).thenReturn(subject);
        return msg;
    }

    private void handle(Message msg) throws Exception {
        Method method = NatsCDCService.class.getDeclaredMethod("handleMessage", Message.class);
        method.setAccessible(true);
        method.invoke(service, msg);
    }

    @Test
    @DisplayName("a gap reloads the schema and then names the project whose changes were missed")
    void gap_reloadsThenTellsTheProject() throws Exception {
        Fields.set(service, "tenantInSubject", true);
        Fields.set(service, "subjectPrefix", "cdc");
        List<String> calls = new ArrayList<>();
        service.setSchemaReloadCallback(() -> calls.add("reload"));
        service.setChangesMissedCallback(project -> calls.add("missed " + project));
        Message msg = gapMessage("cdc.proj-a._cdc._gap");

        handle(msg);

        assertThat(calls).containsExactly("reload", "missed proj-a");
        verify(subscriptionService, never()).publish(any(), any());
        verify(msg).ack();
    }

    @Test
    @DisplayName("an engine serving one database takes a gap as its own")
    void gap_withoutTenants_isForEverySocket() throws Exception {
        List<String> told = new ArrayList<>();
        service.setChangesMissedCallback(told::add);

        handle(gapMessage("cdc._cdc._gap"));

        assertThat(told).containsExactly((String) null);
    }

    @Test
    @DisplayName("a gap whose subject names no project closes nobody's sockets")
    void gap_withUnreadableSubject_tellsNobody() throws Exception {
        Fields.set(service, "tenantInSubject", true);
        Fields.set(service, "subjectPrefix", "cdc");
        List<String> told = new ArrayList<>();
        service.setChangesMissedCallback(told::add);

        handle(gapMessage("cdc._cdc._gap"));

        assertThat(told).isEmpty();
    }

    private Message positioned(long streamSequence, long consumerSequence) throws Exception {
        Message msg = mock(Message.class);
        NatsJetStreamMetaData position = mock(NatsJetStreamMetaData.class);
        when(msg.isJetStream()).thenReturn(true);
        when(msg.metaData()).thenReturn(position);
        when(position.streamSequence()).thenReturn(streamSequence);
        when(position.consumerSequence()).thenReturn(consumerSequence);
        org.mockito.Mockito.lenient().when(position.timestamp()).thenReturn(storedAt);
        when(msg.getData()).thenReturn(objectMapper.writeValueAsBytes(
                new CDCEvent("INSERT", "public", "customers", "{}", 1L)));
        return msg;
    }

    /** When the server says the next {@link #positioned} change was stored. */
    private ZonedDateTime storedAt = ZonedDateTime.parse("2026-12-29T08:00:00Z");

    /** A connection whose stream keeps nothing older than {@code firstSequence}. */
    private List<String> toldWithStreamStartingAt(long firstSequence) throws Exception {
        Connection connection = mock(Connection.class);
        JetStreamManagement management = mock(JetStreamManagement.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.lenient().when(connection.jetStreamManagement()).thenReturn(management);
        org.mockito.Mockito.lenient().when(management.getStreamInfo("CDC").getStreamState().getFirstSequence())
                .thenReturn(firstSequence);
        return toldOn(connection);
    }

    private List<String> toldOn(Connection connection) {
        Fields.set(service, "natsConnection", connection);
        Fields.set(service, "streamName", "CDC");
        List<String> told = new ArrayList<>();
        service.setChangesMissedCallback(project -> told.add(String.valueOf(project)));
        return told;
    }

    /** The regular check. */
    private void check() {
        service.ensureSubscribed();
    }

    @Test
    @DisplayName("positions that follow one another report nothing")
    void positions_inOrder_reportNothing() throws Exception {
        List<String> told = toldWithStreamStartingAt(1);

        handle(positioned(1, 1));
        handle(positioned(2, 2));
        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a jump past what the stream still holds is reported once, however many jumps there were")
    void positions_droppedByTheStream_reportOnce() throws Exception {
        List<String> told = toldWithStreamStartingAt(40);

        handle(positioned(50, 1));
        handle(positioned(90, 2));
        check();
        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("messages removed from the middle of the stream are not missed changes")
    void positions_holeInAWholeStream_reportsNothing() throws Exception {
        List<String> told = toldWithStreamStartingAt(1);

        handle(positioned(7, 1));
        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a delivery lost on its way is reported")
    void positions_lostDelivery_reported() throws Exception {
        List<String> told = toldWithStreamStartingAt(1);

        handle(positioned(1, 1));
        handle(positioned(3, 3));
        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a message delivered again is not a jump")
    void positions_redelivery_reportsNothing() throws Exception {
        List<String> told = toldWithStreamStartingAt(1);

        handle(positioned(1, 1));
        handle(positioned(2, 2));
        handle(positioned(1, 3));
        handle(positioned(3, 4));
        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a stream that does not answer about a jump counts as changes missed")
    void positions_streamUnreachable_reported() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.jetStreamManagement()).thenThrow(new java.io.IOException("no answer"));
        List<String> told = toldOn(connection);

        handle(positioned(9, 1));
        check();

        assertThat(told).containsExactly("null");
    }

    private Connection subscribedOn;

    /** A stream that stored up to {@code last}, and a consumer the server still knows. */
    private JetStreamManagement subscribedToAStreamThatHolds(long last) throws Exception {
        Connection connection = mock(Connection.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        JetStreamManagement management = mock(JetStreamManagement.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.lenient().when(connection.getStatus()).thenReturn(Connection.Status.CONNECTED);
        org.mockito.Mockito.lenient().when(connection.jetStreamManagement()).thenReturn(management);
        var stream = management.getStreamInfo("CDC");
        org.mockito.Mockito.lenient().when(stream.getStreamState().getLastSequence()).thenReturn(last);
        org.mockito.Mockito.lenient().when(stream.getStreamState().getFirstSequence()).thenReturn(1L);
        org.mockito.Mockito.lenient().when(stream.getConfiguration().getReplicas()).thenReturn(1);
        org.mockito.Mockito.lenient().doReturn(null).when(connection).request(any(String.class), any(byte[].class), any(Duration.class));
        subscribedOn = connection;
        Fields.set(service, "natsConnection", connection);
        Fields.set(service, "dispatcher", mock(Dispatcher.class));
        Fields.set(service, "streamName", "CDC");
        Fields.set(service, "subjectPrefix", "cdc");
        Fields.set(service, "subscription", mock(JetStreamSubscription.class, org.mockito.Mockito.RETURNS_DEEP_STUBS));
        return management;
    }

    private List<String> told() {
        List<String> told = new ArrayList<>();
        service.setChangesMissedCallback(project -> told.add(String.valueOf(project)));
        return told;
    }

    @Test
    @DisplayName("a consumer that delivers nothing although the stream holds more is replaced and reported once")
    void silentConsumer_isReplacedAndReported() throws Exception {
        subscribedToAStreamThatHolds(5);
        List<String> told = told();

        check();
        assertThat(told).as("one check may just be early").isEmpty();
        check();
        handle(positioned(5, 1)); // the new consumer delivers
        check();
        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a stream that came back with less than was received is subscribed anew and reported once")
    void storeThatWentBack_isReplacedAndReported() throws Exception {
        subscribedToAStreamThatHolds(5);
        List<String> told = told();
        handle(positioned(9, 1));

        check();
        check();
        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a new consumer starts right after the last change the stream holds")
    void newConsumer_startsAtAnExactPosition() throws Exception {
        subscribedToAStreamThatHolds(5);
        io.nats.client.JetStream jetStream = mock(io.nats.client.JetStream.class);
        org.mockito.Mockito.lenient().doReturn(jetStream).when(subscribedOn).jetStream();
        Fields.set(service, "subscription", null);

        check();

        var options = org.mockito.ArgumentCaptor.forClass(io.nats.client.PushSubscribeOptions.class);
        org.mockito.Mockito.verify(jetStream).subscribe(org.mockito.ArgumentMatchers.eq("cdc.>"),
                org.mockito.ArgumentMatchers.any(Dispatcher.class), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(false), options.capture());
        var consumer = options.getValue().getConsumerConfiguration();
        assertThat(consumer.getDeliverPolicy()).isEqualTo(io.nats.client.api.DeliverPolicy.ByStartSequence);
        assertThat(consumer.getStartSequence()).isEqualTo(6);
    }

    @Test
    @DisplayName("a check without an answer does not count as one that saw nothing come")
    void silenceAcrossAnOutage_startsAnew() throws Exception {
        JetStreamManagement management = subscribedToAStreamThatHolds(5);
        var stream = management.getStreamInfo("CDC");
        List<String> told = told();

        check();
        org.mockito.Mockito.doThrow(new java.io.IOException("no answer")).when(management).getStreamInfo("CDC");
        check();
        org.mockito.Mockito.doReturn(stream).when(management).getStreamInfo("CDC");
        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a consumer that is behind but moves is left alone")
    void slowConsumer_isLeftAlone() throws Exception {
        subscribedToAStreamThatHolds(5);
        List<String> told = told();

        for (int i = 1; i <= 5; i++) {
            check();
            handle(positioned(i, i));
        }
        check();
        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a stream that cannot be asked is not taken for a silent consumer")
    void unansweredStream_isNotASilentConsumer() throws Exception {
        JetStreamManagement management = subscribedToAStreamThatHolds(5);
        org.mockito.Mockito.doThrow(new java.io.IOException("no answer")).when(management).getStreamInfo("CDC");
        List<String> told = told();

        check();
        check();
        check();

        assertThat(told).isEmpty();
    }

    /** What the stream holds under a number after a drop; a number not in here gets no answer. */
    private final java.util.Map<Long, Message> stored = new java.util.HashMap<>();

    /** A subscribed service whose lookups are answered from {@link #stored}. */
    private io.nats.client.JetStream lookedUpStream() throws Exception {
        subscribedToAStreamThatHolds(200);
        io.nats.client.JetStream jetStream = mock(io.nats.client.JetStream.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.lenient().doReturn(jetStream).when(subscribedOn).jetStream();
        org.mockito.Mockito.lenient().doAnswer(asked -> answerOfTheLeader(asked.getArgument(1)))
                .when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        return jetStream;
    }

    private static final String ASK_LEADER = "$JS.API.STREAM.MSG.GET.CDC";

    /** The leader's own answer: the change under exactly this number, or "no message found". */
    private Message answerOfTheLeader(byte[] question) {
        long number = Long.parseLong(new String(question).replaceAll("\\D", ""));
        Message held = stored.get(number);
        if (held == null) return null;
        String json = held.metaData().streamSequence() == number
                ? "{\"message\":{\"subject\":\"cdc.a\",\"seq\":" + number + ",\"data\":\"\",\"time\":\""
                        + held.metaData().timestamp().toInstant() + "\"}}"
                : "{\"error\":{\"code\":404,\"err_code\":10037,\"description\":\"no message found\"}}";
        Message answer = mock(Message.class);
        org.mockito.Mockito.lenient().when(answer.getData()).thenReturn(json.getBytes());
        return answer;
    }

    private void drop() {
        service.onConnectionEvent(ConnectionListener.Events.DISCONNECTED);
    }

    /** Received up to 9 before the connection dropped; under that number the stream then holds {@code found}. */
    private io.nats.client.JetStream reconnectedToAStreamWith(Message found) throws Exception {
        io.nats.client.JetStream jetStream = lookedUpStream();
        stored.put(9L, found);
        handle(positioned(9, 1));
        drop();
        return jetStream;
    }

    private Message storedUnder(long sequence, ZonedDateTime at) {
        Message msg = mock(Message.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.lenient().when(msg.metaData().streamSequence()).thenReturn(sequence);
        org.mockito.Mockito.lenient().when(msg.metaData().timestamp()).thenReturn(at);
        return msg;
    }

    private void verifyLookups(io.nats.client.JetStream jetStream, int count) throws Exception {
        verify(subscribedOn, times(count)).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
    }

    @Test
    @DisplayName("an older store that filled up again past what was received is told at the first check")
    void olderStoreFilledUpAgain_isReported() throws Exception {
        List<String> told = told();
        reconnectedToAStreamWith(storedUnder(9, storedAt.plusSeconds(7)));

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("the same store after a reconnect is looked at once and nothing is told")
    void sameStoreAfterReconnect_reportsNothing() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = reconnectedToAStreamWith(storedUnder(9, storedAt));

        check();
        handle(positioned(10, 2));
        check();

        assertThat(told).isEmpty();
        verifyLookups(jetStream, 3);
    }

    @Test
    @DisplayName("a change that is no longer stored cannot be compared and nothing is told")
    void changeGoneAfterReconnect_reportsNothing() throws Exception {
        List<String> told = told();
        reconnectedToAStreamWith(storedUnder(12, storedAt.plusSeconds(7)));

        check();

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a lookup without an answer is made again at the next check")
    void lookupWithoutAnswer_isMadeAgain() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = reconnectedToAStreamWith(null);

        check();
        assertThat(told).isEmpty();
        handle(positioned(10, 2));
        stored.put(9L, storedUnder(9, storedAt.plusSeconds(7)));
        check();

        assertThat(told).containsExactly("null");
        verifyLookups(jetStream, 2);
    }

    @ParameterizedTest(name = "another change under {0}")
    @org.junit.jupiter.params.provider.ValueSource(longs = {9, 20})
    @DisplayName("after two drops before a check the change of each is looked up")
    void twoDrops_areBothLookedUp(long another) throws Exception {
        List<String> told = told();
        lookedUpStream();
        for (long last : new long[]{9, 20}) {
            handle(positioned(last, last == 9 ? 1 : 2));
            stored.put(last, storedUnder(last, last == another ? storedAt.plusSeconds(7) : storedAt));
            drop();
        }

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("many drops without a change in between are not looked up one by one")
    void manyDrops_areFewLookups() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = reconnectedToAStreamWith(storedUnder(9, storedAt));
        for (int i = 0; i < 1000; i++) {
            drop();
        }

        check();

        assertThat(told).isEmpty();
        verifyLookups(jetStream, 2);
    }

    @ParameterizedTest(name = "the stream held {0} changes")
    @org.junit.jupiter.params.provider.ValueSource(longs = {0, 200})
    @DisplayName("an older store right after subscribing is told although nothing was received yet")
    void dropBeforeTheFirstChange_isLookedUp(long held) throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = lookedUpStream();
        ZonedDateTime lastStored = lastChangeOfTheStream(held);
        Fields.set(service, "subscription", null);
        check();
        stored.put(200L, storedUnder(200, lastStored.plusSeconds(7)));

        drop();
        check();

        assertThat(told).hasSize(held == 0 ? 0 : 1);
        verifyLookups(jetStream, held == 0 ? 0 : 1);
    }

    @Test
    @DisplayName("a delivery lost on its way to a new consumer is reported too, although its numbers start again")
    void positions_lostDeliveryAfterSubscribingAgain_reported() throws Exception {
        JetStreamManagement management = subscribedToAStreamThatHolds(5);
        List<String> told = told();
        for (int i = 1; i <= 5; i++) {
            handle(positioned(i, i));
        }
        Fields.set(service, "subscription", null);
        check();
        assertThat(told).isEmpty();

        handle(positioned(6, 1));
        handle(positioned(8, 3));
        var state = management.getStreamInfo("CDC").getStreamState();
        org.mockito.Mockito.doReturn(8L).when(state).getLastSequence();
        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop while the consumer is being made is looked up too")
    void dropWhileSubscribing_isLookedUp() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = lookedUpStream();
        ZonedDateTime lastStored = lastChangeOfTheStream(200);
        Fields.set(service, "subscription", null);
        JetStreamSubscription made = mock(JetStreamSubscription.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.doAnswer(asked -> {
            drop();
            return made;
        }).when(jetStream).subscribe(any(), any(Dispatcher.class), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(io.nats.client.PushSubscribeOptions.class));
        check();
        stored.put(200L, storedUnder(200, lastStored.plusSeconds(7)));

        check();

        assertThat(told).containsExactly("null");
    }

    /** Received up to 9 on a stream that holds up to 200, stored at {@link #storedAt}. */
    private io.nats.client.JetStream behindOnAStreamThatHolds200() throws Exception {
        io.nats.client.JetStream jetStream = lookedUpStream();
        lastChangeOfTheStream(200);
        handle(positioned(9, 1));
        return jetStream;
    }

    private void loseTheConsumer() {
        Fields.set(service, "subscription", null);
        Fields.set(service, "consumerLost", true);
    }

    private List<Long> startedAt(io.nats.client.JetStream jetStream) throws Exception {
        var options = org.mockito.ArgumentCaptor.forClass(io.nats.client.PushSubscribeOptions.class);
        verify(jetStream, org.mockito.Mockito.atLeast(0)).subscribe(eq("cdc.>"), any(Dispatcher.class), any(),
                eq(false), options.capture());
        return options.getAllValues().stream().map(o -> o.getConsumerConfiguration().getStartSequence()).toList();
    }

    @Test
    @DisplayName("a silent consumer on the same store is replaced after the last change received, and nothing is told")
    void silentConsumer_sameStore_goesOnWhereItStoppedAndTellsNothing() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(200L, storedUnder(200, storedAt));

        check();
        check();

        assertThat(startedAt(jetStream)).containsExactly(10L);
        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a lost consumer on another store starts new and tells")
    void lostConsumer_otherStore_startsNewAndTells() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        check(); // the check sees 200 stored
        stored.put(200L, storedUnder(200, storedAt.plusSeconds(7)));
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(201L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("an older store that filled up again is not gone on from: the new consumer starts new")
    void olderStoreFilledUpAgain_startsNew() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        drop();
        stored.put(9L, storedUnder(9, storedAt.plusSeconds(7)));

        check();

        assertThat(startedAt(jetStream)).containsExactly(201L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop that could not be looked up is not taken for the same store")
    void lostConsumer_unansweredDrop_isNotTrusted() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        drop();
        stored.put(200L, storedUnder(200, storedAt));
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(10L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a store that cannot be compared is gone on from, and told")
    void lostConsumer_lookupWithoutAnswer_goesOnAndTells() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        check();
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(10L);
        assertThat(told).containsExactly("null");
    }

    @ParameterizedTest(name = "the stream keeps nothing older than {0}")
    @org.junit.jupiter.params.provider.ValueSource(longs = {50, 201})
    @DisplayName("what the store dropped past the last change received is told once")
    void lostConsumer_droppedPast_isToldOnce(long first) throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        var state = subscribedOn.jetStreamManagement().getStreamInfo("CDC").getStreamState();
        org.mockito.Mockito.doReturn(first).when(state).getFirstSequence();
        if (first <= 200) {
            stored.put(200L, storedUnder(200, storedAt));
        }
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(first);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a new consumer that cannot be made at once still goes on where it stopped and still tells")
    void lostConsumer_subscribeFailsFirst_keepsWhatItFound() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        drop();
        stored.put(9L, storedUnder(9, storedAt.plusSeconds(7)));
        org.mockito.Mockito.doThrow(new java.io.IOException("no leader"))
                .doReturn(mock(JetStreamSubscription.class, org.mockito.Mockito.RETURNS_DEEP_STUBS))
                .when(jetStream).subscribe(any(), any(Dispatcher.class), any(),
                        org.mockito.ArgumentMatchers.anyBoolean(), any(io.nats.client.PushSubscribeOptions.class));

        check();
        assertThat(told).isEmpty();
        check();

        assertThat(startedAt(jetStream)).containsExactly(201L, 201L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a lost consumer that still owed a change tells, because the new one does not bring it again")
    void lostConsumer_changeNotHandledYet_tells() throws Exception {
        List<String> told = told();
        behindOnAStreamThatHolds200();
        stored.put(200L, storedUnder(200, storedAt));
        AtomicInteger reloads = new AtomicInteger();
        service.setSchemaReloadCallback(() -> {
            if (reloads.incrementAndGet() == 1) {
                throw new IllegalStateException("database away");
            }
        });
        Message ddl = positioned(10, 2);
        when(ddl.getData()).thenReturn(objectMapper.writeValueAsBytes(
                new CDCEvent("DDL", "public", "customers", "{}", 1L)));
        handle(ddl);
        check();
        loseTheConsumer();

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop is not forgotten because the stream could not be asked while replacing the consumer")
    void lostConsumer_streamUnansweredFirst_keepsTheDrop() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        drop();
        handle(positioned(10, 2)); // the other store's, delivered before the drop was looked up
        stored.put(9L, storedUnder(9, storedAt.plusSeconds(7)));
        stored.put(10L, storedUnder(10, storedAt));
        loseTheConsumer();
        JetStreamManagement management = subscribedOn.jetStreamManagement();
        var stream = management.getStreamInfo("CDC");
        org.mockito.Mockito.doThrow(new java.io.IOException("no leader")).doReturn(stream)
                .when(management).getStreamInfo("CDC");

        check();
        check();

        assertThat(startedAt(jetStream)).containsExactly(201L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("dropped past the last change received is told although the newest known change is still stored")
    void lostConsumer_droppedPastWithTheNewestStillStored_isTold() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        stored.put(200L, storedUnder(200, storedAt));
        check(); // 200 is now the newest known
        var state = subscribedOn.jetStreamManagement().getStreamInfo("CDC").getStreamState();
        org.mockito.Mockito.doReturn(50L).when(state).getFirstSequence();
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(50L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a consumer replaced after a drop that was not caught up is told, once for that drop")
    void lostConsumer_afterADropNotCaughtUp_isToldOnce() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(200L, storedUnder(200, storedAt));
        drop();
        check(); // the same store, still behind
        loseTheConsumer();
        check();
        assertThat(told).containsExactly("null");

        loseTheConsumer();
        check();

        assertThat(startedAt(jetStream)).containsExactly(10L, 10L);
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("after a drop that was caught up, a replaced consumer tells nothing")
    void lostConsumer_afterADropCaughtUp_tellsNothing() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = receivedAllThatIsStoredAfterADrop();
        check();
        loseTheConsumer();

        check();

        assertThat(startedAt(jetStream)).containsExactly(11L);
        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("a change received while the stream was being asked counts as caught up")
    void lostConsumer_caughtUpWhileTheStreamWasAsked_tellsNothing() throws Exception {
        List<String> told = told();
        behindOnAStreamThatHolds200();
        lastChangeOfTheStream(10);
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt));
        drop();
        JetStreamManagement management = subscribedOn.jetStreamManagement();
        var stream = management.getStreamInfo("CDC");
        Message next = positioned(10, 2);
        AtomicInteger asked = new AtomicInteger();
        org.mockito.Mockito.doAnswer(question -> {
            if (asked.incrementAndGet() == 1) {
                handle(next);
            }
            return stream;
        }).when(management).getStreamInfo("CDC");
        check();
        loseTheConsumer();

        check();

        assertThat(told).isEmpty();
    }

    @ParameterizedTest(name = "connected: {0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("nothing counts as caught up while the server does not answer about the consumer")
    void lostConsumer_noAnswerAboutTheConsumer_stillTells(boolean connected) throws Exception {
        List<String> told = told();
        receivedAllThatIsStoredAfterADrop();
        JetStreamSubscription subscription = mock(JetStreamSubscription.class);
        org.mockito.Mockito.lenient().when(subscription.getConsumerInfo())
                .thenThrow(new java.io.IOException("no leader"));
        Fields.set(service, "subscription", subscription);
        if (!connected) {
            org.mockito.Mockito.lenient().when(subscribedOn.getStatus()).thenReturn(Connection.Status.RECONNECTING);
        }
        check();
        org.mockito.Mockito.lenient().when(subscribedOn.getStatus()).thenReturn(Connection.Status.CONNECTED);
        loseTheConsumer();

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop that comes in during the check is not taken as caught up by it")
    void lostConsumer_dropDuringTheCheck_stillTells() throws Exception {
        List<String> told = told();
        receivedAllThatIsStoredAfterADrop();
        JetStreamManagement management = subscribedOn.jetStreamManagement();
        var stream = management.getStreamInfo("CDC");
        AtomicInteger asked = new AtomicInteger();
        org.mockito.Mockito.doAnswer(question -> {
            if (asked.incrementAndGet() == 1) {
                drop();
            }
            return stream;
        }).when(management).getStreamInfo("CDC");
        check();
        loseTheConsumer();

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop not caught up is still told when the stream does not answer the first try to replace the consumer")
    void lostConsumer_afterADropStreamUnansweredFirst_stillTells() throws Exception {
        List<String> told = told();
        behindOnAStreamThatHolds200();
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(200L, storedUnder(200, storedAt));
        drop();
        check(); // looked up: the same store, still behind
        JetStreamManagement management = subscribedOn.jetStreamManagement();
        var stream = management.getStreamInfo("CDC");
        org.mockito.Mockito.doThrow(new java.io.IOException("no leader")).doReturn(stream)
                .when(management).getStreamInfo("CDC");
        loseTheConsumer();
        check();
        assertThat(told).isEmpty();

        check();

        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("a drop that comes in while the consumer is being replaced is told at the next replacement")
    void lostConsumer_dropWhileBeingReplaced_isTold() throws Exception {
        List<String> told = told();
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(200L, storedUnder(200, storedAt));
        JetStreamSubscription made = mock(JetStreamSubscription.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.doAnswer(asked -> {
            drop();
            return made;
        }).when(jetStream).subscribe(any(), any(Dispatcher.class), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(io.nats.client.PushSubscribeOptions.class));
        loseTheConsumer();
        check();
        assertThat(told).isEmpty();
        loseTheConsumer();

        check();

        assertThat(told).containsExactly("null");
    }

    /** Received up to 9, the connection dropped, then the tenth and last stored change came. */
    private io.nats.client.JetStream receivedAllThatIsStoredAfterADrop() throws Exception {
        io.nats.client.JetStream jetStream = behindOnAStreamThatHolds200();
        lastChangeOfTheStream(10);
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt));
        drop();
        handle(positioned(10, 2));
        return jetStream;
    }

    /** The stream's last change when the service subscribes. */
    private ZonedDateTime lastChangeOfTheStream(long held) throws Exception {
        var state = subscribedOn.jetStreamManagement().getStreamInfo("CDC").getStreamState();
        org.mockito.Mockito.lenient().when(state.getLastSequence()).thenReturn(held);
        org.mockito.Mockito.lenient().when(state.getLastTime()).thenReturn(held == 0 ? null : storedAt);
        return storedAt;
    }

    @Test
    void outageWithChanges_theNextCheckDoesNotRepeatOldLookups() throws Exception {
        List<String> told = told();
        lookedUpStream();
        lastChangeOfTheStream(10);
        handle(positioned(9, 1));
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt));
        check();
        handle(positioned(10, 2));
        AtomicInteger asked = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(q -> {
            asked.incrementAndGet();
            return down.get() ? null : answerOfTheLeader(q.getArgument(1));
        }).when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        for (int i = 0; i < 720; i++) check(); // one hour
        down.set(false);
        asked.set(0);
        check();
        assertThat(asked.get()).as("the one newer change, looked up once").isEqualTo(1);
        assertThat(told).isEmpty();
    }

    @Test
    void changeLostAfterTheLastCheckDuringAnOutage_isToldOnce() throws Exception {
        List<String> told = told();
        lookedUpStream();
        lastChangeOfTheStream(10);
        handle(positioned(9, 1));
        check();
        handle(positioned(10, 2)); // younger than the last check
        org.mockito.Mockito.doReturn(null).when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        check();
        org.mockito.Mockito.doAnswer(q -> answerOfTheLeader(q.getArgument(1)))
                .when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        // the store came back without 10; another change stands there now, and 11 arrives
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt.plusSeconds(7)));
        lastChangeOfTheStream(11);
        handle(positioned(11, 3));
        for (int i = 0; i < 5; i++) check();
        assertThat(told).containsExactly("null");
    }

    @Test
    void leaderAnswersBusy_isAskedAgainAndToldOnce() throws Exception {
        List<String> told = told();
        reconnectedToAStreamWith(storedUnder(9, storedAt.plusSeconds(7)));
        Message busy = mock(Message.class);
        when(busy.getData()).thenReturn("{\"error\":{\"code\":503,\"err_code\":10008,\"description\":\"busy\"}}".getBytes());
        org.mockito.Mockito.doReturn(busy).when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        lastChangeOfTheStream(9);
        for (int i = 0; i < 3; i++) check(); // busy for longer than the one repeat
        assertThat(told).isEmpty();
        org.mockito.Mockito.doAnswer(q -> answerOfTheLeader(q.getArgument(1)))
                .when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        for (int i = 0; i < 5; i++) check();
        assertThat(told).containsExactly("null");
    }

    @Test
    void lookupsNeverReadThroughAConsumer() throws Exception {
        io.nats.client.JetStream jetStream = reconnectedToAStreamWith(storedUnder(9, storedAt));
        check();
        verify(jetStream, times(0)).subscribe(eq("cdc.>"), any(io.nats.client.PushSubscribeOptions.class));
        verifyLookups(jetStream, 1);
    }

    /** For one check the answer still holds the old tenth change. */
    private List<String> answeredLate(boolean newerSeen) throws Exception {
        List<String> told = told();
        lookedUpStream();
        handle(positioned(9, 1));
        handle(positioned(10, 2));
        lastChangeOfTheStream(10);
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt));
        check();
        drop();
        if (newerSeen) {
            handle(positioned(11, 3));
            lastChangeOfTheStream(11);
        }
        check(); // crossed off: the answer says "the same"
        stored.put(10L, storedUnder(10, storedAt.plusSeconds(7)));
        int next = 0;
        boolean replaced = false;
        for (int i = newerSeen ? 12 : 11; i < 18; i++) {
            if (!replaced && !told.isEmpty()) {
                replaced = true; // a new reader counts from one again
                next = i - 1;
            }
            handle(positioned(i, replaced ? i - next : i - 8));
            lastChangeOfTheStream(i);
            stored.put((long) i, storedUnder(i, storedAt));
            check();
        }
        return told;
    }

    @Test
    void answeredByAServerBehind_nothingNewerSeen_isToldOnce() throws Exception {
        assertThat(answeredLate(false)).containsExactly("null");
    }

    @Test
    void answeredByAServerBehind_newerChangeSeen_isToldOnce() throws Exception {
        assertThat(answeredLate(true)).containsExactly("null");
    }

    @Test
    void unansweredLookups_doNotHoldBackTheNewReader() throws Exception {
        told();
        lookedUpStream();
        AtomicInteger asked = new AtomicInteger();
        org.mockito.Mockito.doAnswer(q -> {
            asked.incrementAndGet();
            return null;
        }).when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        for (int i = 1; i <= 720; i++) { // one hour of changes
            handle(positioned(i, i));
            lastChangeOfTheStream(i);
            check();
        }
        JetStreamSubscription gone = mock(JetStreamSubscription.class);
        when(gone.getConsumerInfo()).thenReturn(null);
        Fields.set(service, "subscription", gone);
        asked.set(0);
        check();
        assertThat(asked.get()).isLessThanOrEqualTo(3);
    }

    /** Nobody answers for a while, and the first answer still holds the old change. */
    @Test
    void lookupAnsweredAfterASilence_isAskedOnceMore() throws Exception {
        List<String> told = told();
        lookedUpStream();
        lastChangeOfTheStream(9);
        handle(positioned(9, 1));
        check();
        handle(positioned(10, 2));
        lastChangeOfTheStream(10);
        org.mockito.Mockito.doReturn(null).when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        for (int i = 0; i < 4; i++) check();
        org.mockito.Mockito.doAnswer(q -> answerOfTheLeader(q.getArgument(1)))
                .when(subscribedOn).request(eq(ASK_LEADER), any(byte[].class), any(Duration.class));
        handle(positioned(11, 3)); // of the other store
        lastChangeOfTheStream(11);
        stored.put(9L, storedUnder(9, storedAt));
        stored.put(10L, storedUnder(10, storedAt));
        stored.put(11L, storedUnder(11, storedAt));
        check();
        stored.put(10L, storedUnder(10, storedAt.plusSeconds(7)));
        for (int i = 0; i < 5; i++) check();
        assertThat(told).containsExactly("null");
    }

    @Test
    @DisplayName("an engine that started on an empty stream has nothing to look up, and notices a later loss")
    void startedOnAnEmptyStream_laterLossIsStillTold() throws Exception {
        List<String> told = told();
        lookedUpStream();
        var state = subscribedOn.jetStreamManagement().getStreamInfo("CDC").getStreamState();
        org.mockito.Mockito.lenient().when(state.getLastSequence()).thenReturn(0L);
        org.mockito.Mockito.lenient().when(state.getLastTime()).thenReturn(storedAt);
        check(); // nothing was ever stored
        check(); // and at the next check still nothing

        handle(positioned(9, 1));
        lastChangeOfTheStream(9);
        stored.put(9L, storedUnder(9, storedAt));
        check();
        drop();
        stored.put(9L, storedUnder(9, storedAt.plusSeconds(7)));
        for (int i = 0; i < 3; i++) check();

        assertThat(told).containsExactly("null");
    }
}
