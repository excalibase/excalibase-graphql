package io.github.excalibase.config.ws;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * EXC-845: change-data-capture delivery never asks the vault, so a suspension whose event was lost would leave an
 * open subscription streaming. The sweep asks about every project that has open sockets, and closes them when the
 * vault says the project is gone.
 */
class OpenSocketStatusSweeperTest {

    private static final String PROJECT = "p1";
    private static final VaultCredentials CREDS = new VaultCredentials("localhost", "5432", "app_db", "excalibase_app", "secret");
    private static final CloseStatus UNAVAILABLE = new CloseStatus(4503, "project_unavailable");
    private static final Duration PERIOD = Duration.ofSeconds(30);

    private final VaultCredentialService vault = mock(VaultCredentialService.class);
    private final MovableClock clock = new MovableClock();
    private WsRuntime runtime;
    private DynamicDataSourceManager dataSources;

    private static final class MovableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-29T12:00:00Z"));

        void advance(Duration by) {
            now.updateAndGet(current -> current.plus(by));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    private WsSession openSocket(String project) {
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, project);
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, "1.1.1.1");
        when(session.getAttributes()).thenReturn(attributes);
        runtime.admit(session);
        return session;
    }

    private OpenSocketStatusSweeper sweeper() {
        runtime = WsRuntime.inline();
        dataSources = new DynamicDataSourceManager(vault, creds -> mock(DataSource.class), Duration.ofHours(1),
                Duration.ofSeconds(90), type -> { }, clock, Duration.ofMinutes(1));
        when(vault.fetchCredentials(null, PROJECT)).thenReturn(CREDS);
        return new OpenSocketStatusSweeper(runtime, projectId -> dataSources.getDatabase(null, projectId));
    }

    @AfterEach
    void stop() {
        if (runtime != null) {
            runtime.stop();
        }
        if (dataSources != null) {
            dataSources.destroy();
        }
    }

    @Test
    @DisplayName("with no event at all, a suspended project's open subscription closes at the next sweep after the re-check is due")
    void noEvent_aSuspendedProjectsSocketClosesAfterTheRecheck() throws Exception {
        OpenSocketStatusSweeper sweeper = sweeper();
        WsSession subscribed = openSocket(PROJECT);
        dataSources.getDatabase(null, PROJECT);
        when(vault.fetchCredentials(null, PROJECT)).thenThrow(new UnknownProjectException(PROJECT));

        sweeper.sweep();
        verify(subscribed, never()).close(any(CloseStatus.class));

        clock.advance(Duration.ofSeconds(61));
        sweeper.sweep();

        verify(subscribed).close(UNAVAILABLE);
    }

    @Test
    @DisplayName("after stop no further sweep runs, scheduled or asked for")
    void afterStop_noFurtherSweepRuns() throws Exception {
        runtime = WsRuntime.inline();
        AtomicInteger checks = new AtomicInteger();
        WsSession subscribed = openSocket(PROJECT);
        OpenSocketStatusSweeper sweeper = new OpenSocketStatusSweeper(runtime, projectId -> checks.incrementAndGet())
                .start(Duration.ofMillis(20));
        await().atMost(Duration.ofSeconds(5)).until(() -> checks.get() > 0);

        sweeper.stop();
        int atStop = checks.get();
        sweeper.sweepAsync();

        await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(checks.get()).isLessThanOrEqualTo(atStop + 1));
        verify(subscribed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a project that is still served keeps its sockets")
    void aServedProjectKeepsItsSockets() throws Exception {
        OpenSocketStatusSweeper sweeper = sweeper();
        WsSession subscribed = openSocket(PROJECT);
        dataSources.getDatabase(null, PROJECT);
        clock.advance(Duration.ofSeconds(61));

        sweeper.sweep();

        verify(subscribed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a vault that cannot be reached closes nothing: that is an outage, not a suspension")
    void anOutageClosesNothing() throws Exception {
        OpenSocketStatusSweeper sweeper = sweeper();
        WsSession subscribed = openSocket(PROJECT);
        dataSources.getDatabase(null, PROJECT);
        when(vault.fetchCredentials(null, PROJECT)).thenThrow(new VaultCredentialException("vault is restarting"));
        clock.advance(Duration.ofSeconds(61));

        sweeper.sweep();

        verify(subscribed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a project nobody is connected to is not asked about")
    void aProjectWithoutSocketsIsNotChecked() {
        OpenSocketStatusSweeper sweeper = sweeper();
        dataSources.getDatabase(null, PROJECT);
        clock.advance(Duration.ofSeconds(61));
        when(vault.fetchCredentials(null, PROJECT)).thenThrow(new UnknownProjectException(PROJECT));

        sweeper.sweep();

        verify(vault, times(1)).fetchCredentials(null, PROJECT);
    }

    /** A socket holding a subscription opened under permission document {@code version}. */
    private WsSession subscribedUnder(long version) throws Exception {
        WsSession session = openSocket(PROJECT);
        assertThat(runtime.openedUnder(session, version, runtime.permissionGeneration(session))).isTrue();
        return session;
    }

    private OpenSocketStatusSweeper readingPermissions(OpenSocketStatusSweeper.PermissionsVersion permissions) {
        runtime = WsRuntime.inline();
        return new OpenSocketStatusSweeper(runtime, projectId -> { }, permissions);
    }

    @Test
    @DisplayName("a permission change whose event was lost closes the sockets opened under the older document at the next sweep")
    void aLostPermissionChangeClosesTheOlderSocketsAtTheNextSweep() throws Exception {
        AtomicReference<OptionalLong> current = new AtomicReference<>(OptionalLong.of(1));
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> current.get());
        WsSession subscribed = subscribedUnder(1);

        current.set(OptionalLong.of(2)); // changed, and nobody was told
        sweeper.sweep();

        verify(subscribed).close(WsClose.PERMISSIONS_CHANGED);
    }

    @Test
    @DisplayName("an unchanged document closes nothing, also at the first sweep of a project")
    void anUnchangedDocumentClosesNothing() throws Exception {
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> OptionalLong.of(1));
        WsSession subscribed = subscribedUnder(1);

        sweeper.sweep();
        sweeper.sweep();

        verify(subscribed, never()).close(any(CloseStatus.class));
        WsSession later = subscribedUnder(1);
        verify(later, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a document that cannot be read closes nothing: that is an outage, not a change")
    void anUnreadableDocumentClosesNothing() throws Exception {
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> OptionalLong.empty());
        WsSession subscribed = subscribedUnder(1);

        sweeper.sweep();

        verify(subscribed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("a change taken back before the sweep closes nothing")
    void aChangeTakenBackBeforeTheSweepClosesNothing() throws Exception {
        AtomicReference<OptionalLong> current = new AtomicReference<>(OptionalLong.of(1));
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> current.get());
        WsSession subscribed = subscribedUnder(1);

        current.set(OptionalLong.of(2));
        current.set(OptionalLong.of(1)); // back before anybody looked
        sweeper.sweep();

        verify(subscribed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("each project is asked once per period, at its own moment, so the asks are spread over the period")
    void eachProjectIsAskedOncePerPeriodAndTheAsksAreSpread() {
        runtime = WsRuntime.inline();
        Map<String, Integer> asked = new ConcurrentHashMap<>();
        Map<Long, Integer> perSecond = new HashMap<>();
        AtomicReference<Long> now = new AtomicReference<>(0L);
        OpenSocketStatusSweeper sweeper = new OpenSocketStatusSweeper(runtime, projectId -> {
            asked.merge(projectId, 1, Integer::sum);
            perSecond.merge(now.get() / 1000, 1, Integer::sum);
        });
        List<String> projects = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "project-" + i).toList();
        projects.forEach(this::openSocket);

        for (long t = 0; t < PERIOD.toMillis() * 2; t += 1000) {
            now.set(t);
            sweeper.sweepDue(t, PERIOD.toMillis());
        }

        assertThat(asked).hasSize(projects.size());
        assertThat(asked.values()).as("asks per project in two periods").containsOnly(2);
        assertThat(perSecond.values().stream().mapToInt(Integer::intValue).max().orElseThrow())
                .as("most asks in one second, of %d projects", projects.size()).isLessThanOrEqualTo(10);
    }

    @Test
    @DisplayName("a project whose sockets are gone is no longer asked about")
    void aProjectWithoutSocketsIsNoLongerAsked() {
        runtime = WsRuntime.inline();
        AtomicInteger checks = new AtomicInteger();
        OpenSocketStatusSweeper sweeper = new OpenSocketStatusSweeper(runtime, projectId -> checks.incrementAndGet());
        WsSession subscribed = openSocket(PROJECT);
        for (long t = 0; t < PERIOD.toMillis(); t += 1000) {
            sweeper.sweepDue(t, PERIOD.toMillis());
        }
        assertThat(checks.get()).isEqualTo(1);

        runtime.release(subscribed);
        for (long t = PERIOD.toMillis(); t < PERIOD.toMillis() * 3; t += 1000) {
            sweeper.sweepDue(t, PERIOD.toMillis());
        }
        assertThat(checks.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("a permission read that hangs holds neither the status checks nor a second read of the same project")
    void aHangingPermissionReadHoldsNeitherTheStatusChecksNorASecondRead() {
        runtime = WsRuntime.inline();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger statusChecks = new AtomicInteger();
        openSocket(PROJECT);
        OpenSocketStatusSweeper sweeper = new OpenSocketStatusSweeper(runtime, projectId -> statusChecks.incrementAndGet(),
                projectId -> {
                    reads.incrementAndGet();
                    try {
                        release.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return OptionalLong.empty();
                }).start(Duration.ofMillis(20));
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> statusChecks.get() >= 5);
            assertThat(reads.get()).as("reads started while the first one hangs").isEqualTo(1);
        } finally {
            release.countDown();
            sweeper.stop();
        }
    }

    @Test
    @DisplayName("a sweep that comes after stop reads no permissions and closes no socket, even when the document changed")
    void aSweepAfterStopReadsNoPermissionsAndClosesNothing() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> {
            reads.incrementAndGet();
            return OptionalLong.of(2);
        });
        WsSession subscribed = subscribedUnder(1);

        sweeper.start(Duration.ofHours(1)).stop();
        sweeper.sweep();
        sweeper.sweep();

        await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(reads.get()).isZero();
            verify(subscribed, never()).close(any(CloseStatus.class));
        });
    }

    @Test
    @DisplayName("a sweeper that was never started reads permissions on the caller's thread, and stops without error")
    void aSweeperNeverStartedReadsInlineAndStops() throws Exception {
        AtomicReference<String> readOn = new AtomicReference<>();
        OpenSocketStatusSweeper sweeper = readingPermissions(projectId -> {
            readOn.set(Thread.currentThread().getName());
            return OptionalLong.of(2);
        });
        WsSession subscribed = subscribedUnder(1);

        sweeper.sweep();
        assertThat(readOn.get()).isEqualTo(Thread.currentThread().getName());
        verify(subscribed).close(WsClose.PERMISSIONS_CHANGED);

        sweeper.stop();
        readOn.set(null);
        sweeper.sweepAsync();
        await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(readOn.get()).isNull());
    }
}
