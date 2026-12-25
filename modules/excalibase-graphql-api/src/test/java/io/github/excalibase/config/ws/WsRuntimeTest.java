package io.github.excalibase.config.ws;

import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.security.JwtClaims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import io.github.excalibase.rls.PolicyChangeSubscriber;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.ArrayList;
import java.nio.charset.StandardCharsets;

class WsRuntimeTest {

    private WsRuntime runtime;

    @AfterEach
    void stop() {
        if (runtime != null) {
            runtime.stop();
        }
    }

    private static WsLimits limits(int perProject, int perClient, Duration initTimeout) {
        return new WsLimits(initTimeout, perProject, perClient, 3, 5, 4, Duration.ofSeconds(1));
    }

    private WsRuntime runtime(WsLimits limits) {
        runtime = new WsRuntime(limits, Runnable::run);
        return runtime;
    }

    private static WsSession session(String project, String client) throws Exception {
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, project);
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, client);
        when(session.getAttributes()).thenReturn(attributes);
        return session;
    }

    @Test
    @DisplayName("a project cannot hold more sockets than its cap, and a closed one frees its place")
    void projectCap() throws Exception {
        WsRuntime rt = runtime(limits(2, 100, Duration.ofSeconds(10)));
        WsSession first = session("p1", "10.0.0.1");
        WsSession second = session("p1", "10.0.0.2");
        assertThat(rt.admit(first)).isTrue();
        assertThat(rt.admit(second)).isTrue();
        assertThat(rt.admit(session("p1", "10.0.0.3"))).isFalse();
        assertThat(rt.admit(session("p2", "10.0.0.3"))).isTrue();
        rt.release(first);
        assertThat(rt.admit(session("p1", "10.0.0.4"))).isTrue();
    }

    @Test
    @DisplayName("one client address cannot hold more sockets than its cap, across projects")
    void clientCap() throws Exception {
        WsRuntime rt = runtime(limits(100, 2, Duration.ofSeconds(10)));
        assertThat(rt.admit(session("p1", "9.9.9.9"))).isTrue();
        assertThat(rt.admit(session("p2", "9.9.9.9"))).isTrue();
        assertThat(rt.admit(session("p3", "9.9.9.9"))).isFalse();
        assertThat(rt.admit(session("p3", "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("a refused socket leaves no count behind and releasing twice counts once")
    void refusedAndDoubleRelease() throws Exception {
        WsRuntime rt = runtime(limits(1, 1, Duration.ofSeconds(10)));
        WsSession admitted = session("p1", "1.1.1.1");
        assertThat(rt.admit(admitted)).isTrue();
        WsSession refused = session("p1", "2.2.2.2");
        assertThat(rt.admit(refused)).isFalse();
        rt.release(refused);
        rt.release(admitted);
        rt.release(admitted);
        assertThat(rt.admit(session("p1", "1.1.1.1"))).isTrue();
    }

    @Test
    @DisplayName("a session that sends no connection_init is closed with 4408")
    void initTimeout() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofMillis(100)));
        WsSession idle = session("p1", "1.1.1.1");
        rt.expectInit(idle);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                verify(idle).close(new CloseStatus(4408, "connection_init_timeout")));
    }

    @Test
    @DisplayName("a session that initialised in time stays open")
    void initialisedStaysOpen() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofMillis(100)));
        WsSession active = session("p1", "1.1.1.1");
        rt.expectInit(active);
        rt.initialised(active);
        Thread.sleep(400);
        verify(active, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a session is closed with 4401 when its token expires")
    void closesAtTokenExpiry() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession live = session("p1", "1.1.1.1");
        live.getAttributes().put(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY, claimsExpiringIn(300));
        rt.closeAtExpiry(live);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                verify(live).close(new CloseStatus(4401, "token_expired")));
    }

    @Test
    @DisplayName("a token with no exp, or one far away, does not close the session")
    void noExpiryNoClose() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession keyed = session("p1", "1.1.1.1");
        keyed.getAttributes().put(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY,
                new JwtClaims("u", "p1", "acme", "d", "", "svc", "e", "api-key", 1L, Map.of()));
        rt.closeAtExpiry(keyed);
        WsSession later = session("p1", "1.1.1.2");
        later.getAttributes().put(GraphQLWebSocketHandler.SESSION_CLAIMS_KEY, claimsExpiringIn(3_600_000));
        rt.closeAtExpiry(later);
        Thread.sleep(300);
        verify(keyed, never()).close(any(CloseStatus.class));
        verify(later, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("evicting a project closes its sessions with 1012 and leaves other projects alone")
    void evictClosesProjectSessions() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession mine = session("p1", "1.1.1.1");
        WsSession other = session("p2", "1.1.1.1");
        rt.admit(mine);
        rt.admit(other);
        rt.closeForPermissionChange("p1");
        verify(mine).close(new CloseStatus(1012, "permissions_changed"));
        verify(other, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a project that stopped being served has every socket closed as unavailable, others untouched")
    void closeProjectUnavailable_closesEverySocketOfTheProject() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession first = session("p1", "1.1.1.1");
        WsSession second = session("p1", "2.2.2.2");
        WsSession other = session("p2", "1.1.1.1");
        rt.admit(first);
        rt.admit(second);
        rt.admit(other);

        rt.closeProjectUnavailable("p1");

        verify(first).close(new CloseStatus(4503, "project_unavailable"));
        verify(second).close(new CloseStatus(4503, "project_unavailable"));
        verify(other, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a suspension event closes the open sockets of the suspended project, whatever permissions they hold")
    void aSuspensionEvent_closesAnOpenSubscriptionsSocket() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession subscribed = session("p1", "1.1.1.1");
        WsSession otherProject = session("p2", "1.1.1.1");
        rt.admit(subscribed);
        rt.admit(otherProject);
        assertThat(rt.openedUnder(subscribed, 5, rt.permissionGeneration(subscribed))).isTrue();
        var subscriber = new PolicyChangeSubscriber(List.of(), List.of(), null, rt,
                new PolicyChangeSubscriber.NatsSettings(false, "nats://localhost:4222", "", "", ""),
                () -> { });

        subscriber.evictFor("policies.p1.changed",
                "{\"projectId\":\"p1\",\"kind\":\"suspension\",\"op\":\"update\"}".getBytes(StandardCharsets.UTF_8));

        verify(subscribed).close(new CloseStatus(4503, "project_unavailable"));
        verify(otherProject, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("subscriptions are capped per project and the cap is given back on dispose")
    void projectSubscriptionCap() throws Exception {
        WsRuntime rt = runtime(new WsLimits(Duration.ofSeconds(10), 10, 10, 3, 2, 4, Duration.ofSeconds(1)));
        WsSession session = session("p1", "1.1.1.1");
        assertThat(rt.reserveSubscription(session)).isTrue();
        var first = rt.counted(session, () -> { });
        assertThat(rt.reserveSubscription(session)).isTrue();
        assertThat(rt.reserveSubscription(session)).isFalse();
        first.dispose();
        first.dispose();
        assertThat(rt.reserveSubscription(session)).isTrue();
        assertThat(rt.reserveSubscription(session)).isFalse();
    }

    private static JwtClaims claimsExpiringIn(long millis) {
        return new JwtClaims("u", "p1", "acme", "d", "", "user", "e", "authenticated", 0L,
                Map.of("exp", new Date(System.currentTimeMillis() + millis)));
    }

    @Test
    @DisplayName("the limits are shares of the connection bound and never below one")
    void limitsFollowTheCpus() {
        WsLimits sixteen = WsLimits.of(2, 256, 25, 5, 10, 20, 250, 256, 10);
        assertThat(sixteen.maxPerProject()).isEqualTo(128);
        assertThat(sixteen.maxPerClient()).isEqualTo(25);
        assertThat(sixteen.maxSubscriptionsPerProject()).isEqualTo(500);
        assertThat(WsLimits.of(1, 1, 1, 1, 0, 0, 0, 0, 0).maxPerClient()).isEqualTo(1);
    }

    @Test
    void projectsWithSockets_listsOnlyProjectsWithAnOpenSocket() throws Exception {
        WsRuntime wsRuntime = runtime(limits(5, 5, Duration.ofSeconds(5)));
        WsSession opened = session("proj-open", "10.0.0.1");
        wsRuntime.admit(opened);

        assertThat(wsRuntime.projectsWithSockets()).containsExactly("proj-open");

        wsRuntime.release(opened);

        assertThat(wsRuntime.projectsWithSockets()).isEmpty();
    }

    @Test
    @DisplayName("on stop, changes already queued for a session are sent before its close")
    void queuedChangesGoBeforeTheRestartClose() throws Exception {
        List<Runnable> delivery = new java.util.ArrayList<>();
        runtime = new WsRuntime(limits(10, 10, Duration.ofSeconds(10)), delivery::add);
        WsSession socket = session("p1", "10.0.0.1");
        List<String> wire = new java.util.concurrent.CopyOnWriteArrayList<>();
        org.mockito.Mockito.doAnswer(call -> wire.add("close " + call.<CloseStatus>getArgument(0).code()))
                .when(socket).close(any());
        assertThat(runtime.admit(socket)).isTrue();
        runtime.outbox(socket).submit(() -> wire.add("change 1"));
        runtime.outbox(socket).submit(() -> wire.add("change 2"));

        runtime.closeForRestart(Duration.ZERO, Duration.ofSeconds(30));
        await().pollDelay(Duration.ofMillis(200)).until(() -> true);
        assertThat(wire).isEmpty();
        List.copyOf(delivery).forEach(Runnable::run);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(
                () -> assertThat(wire).containsExactly("change 1", "change 2", "close 1012"));
    }

    @Test
    @DisplayName("on stop, a session whose queue is never delivered is closed all the same")
    void stuckQueueIsClosedAllTheSame() throws Exception {
        runtime = new WsRuntime(limits(10, 10, Duration.ofSeconds(10)), work -> { });
        WsSession socket = session("p1", "10.0.0.1");
        runtime.admit(socket);
        runtime.outbox(socket).submit(() -> { });

        runtime.closeForRestart(Duration.ZERO, Duration.ofMillis(100));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(
                () -> verify(socket).close(WsClose.SERVER_RESTARTING));
    }

    @Test
    @DisplayName("a stopping engine takes no new socket and says it is restarting")
    void noNewSocketWhileStopping() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));

        var stopped = rt.closeForRestart(Duration.ZERO, Duration.ofMillis(100));

        assertThat(rt.admit(session("p1", "10.0.0.1"))).isFalse();
        assertThat(rt.refusal()).isEqualTo(WsClose.SERVER_RESTARTING);
        assertThat(stopped.toCompletableFuture()).isDone();
    }

    @Test
    @DisplayName("the stop is complete as soon as the last socket has gone")
    void stopCompletesWhenTheSocketsAreGone() throws Exception {
        WsRuntime rt = runtime(limits(10, 10, Duration.ofSeconds(10)));
        WsSession socket = session("p1", "10.0.0.1");
        rt.admit(socket);

        var stopped = rt.closeForRestart(Duration.ofSeconds(20), Duration.ofSeconds(20)).toCompletableFuture();
        assertThat(stopped).isNotDone();
        rt.release(socket);

        assertThat(stopped).isDone();
    }

    private List<WsSession> admitted(WsRuntime rt, String project, int count) throws Exception {
        List<WsSession> sessions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            WsSession session = session(project, "10.0.0." + i);
            assertThat(rt.admit(session)).isTrue();
            sessions.add(session);
        }
        return sessions;
    }

    /** Records when each session was closed for missed changes, in milliseconds from now. */
    private static List<Long> closeTimes(List<WsSession> sessions) throws Exception {
        List<Long> times = new CopyOnWriteArrayList<>();
        long start = System.nanoTime();
        for (WsSession session : sessions) {
            doAnswer(call -> times.add((System.nanoTime() - start) / 1_000_000))
                    .when(session).close(WsClose.CHANGES_MISSED);
        }
        return times;
    }

    @Test
    @DisplayName("missed changes close that project's sockets over a few seconds and leave the others open")
    void missedChangesCloseOneProjectSpread() throws Exception {
        WsRuntime rt = runtime(limits(1000, 1000, Duration.ofSeconds(10)));
        rt.missedChangesPace(Duration.ofSeconds(2), Duration.ofSeconds(30));
        List<WsSession> mine = admitted(rt, "p1", 300);
        List<WsSession> others = admitted(rt, "p2", 3);
        List<Long> times = closeTimes(mine);

        rt.closeForMissedChanges("p1");

        await().atMost(Duration.ofSeconds(10)).until(() -> times.size() == 300);
        List<Long> sorted = times.stream().sorted().toList();
        assertThat(sorted.get(75)).as("a quarter of the way").isGreaterThan(300);
        assertThat(sorted.get(299)).as("the last").isGreaterThan(1500);
        for (WsSession other : others) {
            verify(other, never()).close(any(CloseStatus.class));
        }
    }

    @Test
    @DisplayName("changes missed again and again close a project's sockets once per interval, and the last one counts")
    void missedChangesAreNotAStorm() throws Exception {
        WsRuntime rt = runtime(limits(1000, 1000, Duration.ofSeconds(10)));
        rt.missedChangesPace(Duration.ZERO, Duration.ofSeconds(2));
        List<Long> first = closeTimes(admitted(rt, "p1", 1));
        rt.closeForMissedChanges("p1");
        await().atMost(Duration.ofSeconds(5)).until(() -> first.size() == 1);

        List<Long> later = closeTimes(admitted(rt, "p1", 1));
        rt.closeForMissedChanges("p1");
        rt.closeForMissedChanges("p1");
        rt.closeForMissedChanges("p1");

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(later::isEmpty);
        // Not dropped: the second gap is as real as the first.
        await().atMost(Duration.ofSeconds(5)).until(() -> later.size() == 1);
        assertThat(later.getFirst()).isGreaterThan(1500);
    }

    @Test
    @DisplayName("changes missed by the engine itself close every project's sockets")
    void missedChangesForEveryProject() throws Exception {
        WsRuntime rt = runtime(limits(10, 100, Duration.ofSeconds(10)));
        rt.missedChangesPace(Duration.ZERO, Duration.ofSeconds(30));
        List<WsSession> sessions = new ArrayList<>(admitted(rt, "p1", 2));
        sessions.addAll(admitted(rt, "p2", 2));
        List<Long> times = closeTimes(sessions);

        rt.closeForMissedChanges(null);

        await().atMost(Duration.ofSeconds(5)).until(() -> times.size() == 4);
    }
}

