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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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

    private WsSession openSocket(String project) throws Exception {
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
}
