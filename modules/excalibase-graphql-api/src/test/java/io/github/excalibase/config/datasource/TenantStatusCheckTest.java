package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.time.ZoneId;

/**
 * EXC-845: a project's standing is checked against the vault every minute, so a suspension whose event was lost
 * is refused within a minute instead of thirty. A check that finds nothing changed keeps the open pool, and a
 * NATS reconnect only marks every project for the next check: it never closes a pool.
 */
class TenantStatusCheckTest {

    private static final String ORG = "duc-corp";
    private static final String PROJECT = "app-a";
    private static final Duration STATUS_TTL = Duration.ofMinutes(1);
    private static final Duration GRACE = Duration.ofSeconds(90);
    private static final VaultCredentials CREDS = new VaultCredentials("localhost", "5432", "app_db", "excalibase_app", "secret");
    private static final VaultCredentials ROTATED = new VaultCredentials("localhost", "5432", "app_db", "excalibase_app", "rotated");

    private final VaultCredentialService vault = mock(VaultCredentialService.class);
    private final MovableClock clock = new MovableClock();
    private final List<HikariDataSource> built = new ArrayList<>();
    private final List<String> closedOn = new CopyOnWriteArrayList<>();
    private DynamicDataSourceManager manager;

    /** A pool that never dials, and says which thread closed it. */
    private final class LazyPool extends HikariDataSource {
        LazyPool() {
            super(lazyConfig());
        }

        @Override
        public void close() {
            closedOn.add(Thread.currentThread().getName());
            super.close();
        }
    }

    private static HikariConfig lazyConfig() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/none");
        config.setUsername("u");
        config.setPassword("p");
        config.setInitializationFailTimeout(-1);
        return config;
    }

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

    @BeforeEach
    void wire() {
        manager = new DynamicDataSourceManager(vault, creds -> {
            LazyPool pool = new LazyPool();
            built.add(pool);
            return pool;
        }, Duration.ofHours(1), GRACE, type -> { }, clock, STATUS_TTL);
        when(vault.fetchCredentials(ORG, PROJECT)).thenReturn(CREDS);
    }

    @AfterEach
    void stop() {
        manager.destroy();
    }

    @Test
    @DisplayName("inside the status TTL the pool is served with no vault read")
    void insideTheTtl_noVaultRead() {
        DataSource first = manager.getDataSource(ORG, PROJECT);
        clock.advance(Duration.ofSeconds(59));

        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        verify(vault, times(1)).fetchCredentials(ORG, PROJECT);
    }

    @Test
    @DisplayName("after the TTL an unchanged record keeps the open pool: one vault read, no new pool")
    void afterTheTtl_unchangedRecordKeepsThePool() {
        DataSource first = manager.getDataSource(ORG, PROJECT);
        clock.advance(Duration.ofSeconds(61));

        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        verify(vault, times(2)).fetchCredentials(ORG, PROJECT);
        assertThat(built).hasSize(1);
        assertThat(built.getFirst().isClosed()).isFalse();
    }

    @Test
    @DisplayName("after the TTL a rotated record builds a new pool and retires the old one with the grace period")
    void afterTheTtl_rotatedRecordRetiresTheOldPoolWithGrace() {
        DataSource first = manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenReturn(ROTATED);
        clock.advance(Duration.ofSeconds(61));

        DataSource second = manager.getDataSource(ORG, PROJECT);

        assertThat(second).isNotSameAs(first);
        assertThat(built).hasSize(2);
        assertThat(built.getFirst().isClosed()).as("queries may still run on the old pool").isFalse();
    }

    @Test
    @DisplayName("after the TTL a vault 404 (suspended) evicts the pool, closes it at once, and refuses the project")
    void afterTheTtl_notFoundEvictsAndRefuses() {
        manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(new UnknownProjectException(PROJECT));
        clock.advance(Duration.ofSeconds(61));

        assertThatThrownBy(() -> manager.getDataSource(ORG, PROJECT)).isInstanceOf(UnknownProjectException.class);

        assertThat(manager.isCached(PROJECT)).isFalse();
        await().atMost(Duration.ofSeconds(5)).until(() -> built.getFirst().isClosed());
    }

    @Test
    @DisplayName("a 404, 423 or 409 found by the re-check tells the listener the project is unavailable")
    void anAnswerAboutTheProject_tellsTheListener() {
        List<String> told = new CopyOnWriteArrayList<>();
        manager.onProjectUnavailable(told::add);
        manager.getDataSource(ORG, PROJECT);
        for (RuntimeException answer : List.of(new UnknownProjectException(PROJECT), new ProjectPausedException(PROJECT),
                new ProjectWithoutDatabaseException(PROJECT))) {
            when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(answer);
            clock.advance(Duration.ofSeconds(61));
            assertThatThrownBy(() -> manager.getDataSource(ORG, PROJECT)).isSameAs(answer);
            doReturn(CREDS).when(vault).fetchCredentials(ORG, PROJECT);
            manager.getDataSource(ORG, PROJECT);
        }
        assertThat(told).containsExactly(PROJECT, PROJECT, PROJECT);
    }

    @Test
    @DisplayName("an outage does not tell the listener")
    void anOutage_doesNotTellTheListener() {
        List<String> told = new CopyOnWriteArrayList<>();
        manager.onProjectUnavailable(told::add);
        manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(new VaultCredentialException("down"));
        clock.advance(Duration.ofSeconds(61));
        manager.getDataSource(ORG, PROJECT);

        assertThat(told).isEmpty();
    }

    @Test
    @DisplayName("an evicted project leaves no check lock behind")
    void evict_dropsTheCheckLock() {
        manager.getDataSource(ORG, PROJECT);
        clock.advance(Duration.ofSeconds(61));
        manager.getDataSource(ORG, PROJECT);
        assertThat(manager.checkLockCount()).isEqualTo(1);

        manager.evict(PROJECT);
        assertThat(manager.checkLockCount()).isZero();

        manager.getDataSource(ORG, PROJECT);
        clock.advance(Duration.ofSeconds(61));
        manager.getDataSource(ORG, PROJECT);
        manager.evictNow(PROJECT);
        assertThat(manager.checkLockCount()).isZero();
    }

    @Test
    @DisplayName("a paused answer (423) also evicts the pool")
    void afterTheTtl_pausedEvictsToo() {
        manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(new ProjectPausedException(PROJECT));
        clock.advance(Duration.ofSeconds(61));

        assertThatThrownBy(() -> manager.getDataSource(ORG, PROJECT)).isInstanceOf(ProjectPausedException.class);
        assertThat(manager.isCached(PROJECT)).isFalse();
    }

    @Test
    @DisplayName("a vault that cannot be reached keeps the pool for ten minutes since the last good check, then refuses")
    void aVaultOutage_servesTheLastGoodPoolForTenMinutesOnly() {
        DataSource first = manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(new VaultCredentialException("vault is restarting"));

        clock.advance(Duration.ofMinutes(2));
        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        clock.advance(Duration.ofMinutes(7));
        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);

        clock.advance(Duration.ofMinutes(2));
        assertThatThrownBy(() -> manager.getDataSource(ORG, PROJECT)).isInstanceOf(VaultCredentialException.class);
        assertThat(manager.isCached(PROJECT)).isFalse();
    }

    @Test
    @DisplayName("a reconnect marks every project for a check and closes no pool")
    void recheckAll_marksEveryProjectAndNeverClosesAPool() {
        DataSource first = manager.getDataSource(ORG, PROJECT);

        manager.recheckAll();

        assertThat(built.getFirst().isClosed()).isFalse();
        assertThat(manager.isCached(PROJECT)).isTrue();
        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        verify(vault, times(2)).fetchCredentials(ORG, PROJECT);
        assertThat(manager.getDataSource(ORG, PROJECT)).isSameAs(first);
        verify(vault, times(2)).fetchCredentials(ORG, PROJECT);
        assertThat(built.getFirst().isClosed()).isFalse();
    }

    @Test
    @DisplayName("a project marked by a reconnect that is now suspended is refused on its next request")
    void recheckAll_thenSuspended_isRefused() {
        manager.getDataSource(ORG, PROJECT);
        when(vault.fetchCredentials(ORG, PROJECT)).thenThrow(new UnknownProjectException(PROJECT));

        manager.recheckAll();

        assertThatThrownBy(() -> manager.getDataSource(ORG, PROJECT)).isInstanceOf(UnknownProjectException.class);
    }

    @Test
    @DisplayName("evict (a credential event) retires the pool: it is closed after the grace period, not at once")
    void evict_retiresWithGrace() {
        DynamicDataSourceManager graceful = new DynamicDataSourceManager(vault, creds -> {
            LazyPool pool = new LazyPool();
            built.add(pool);
            return pool;
        }, Duration.ofHours(1), Duration.ofSeconds(1), type -> { }, clock, STATUS_TTL);
        graceful.getDataSource(ORG, PROJECT);

        graceful.evict(PROJECT);

        assertThat(graceful.isCached(PROJECT)).isFalse();
        assertThat(built.getFirst().isClosed()).as("a running query would be cut").isFalse();
        await().atMost(Duration.ofSeconds(5)).until(() -> built.getFirst().isClosed());
        graceful.destroy();
    }

    @Test
    @DisplayName("evictNow (a suspension) closes the pool at once, and not on the calling thread")
    void evictNow_closesAtOnceOffTheCallingThread() {
        manager.getDataSource(ORG, PROJECT);
        String caller = Thread.currentThread().getName();

        manager.evictNow(PROJECT);

        assertThat(manager.isCached(PROJECT)).isFalse();
        await().atMost(Duration.ofSeconds(5)).until(() -> built.getFirst().isClosed());
        assertThat(closedOn).isNotEmpty().doesNotContain(caller);
    }

    @Test
    @DisplayName("evict forgets the project's check, so the next request builds from a fresh read")
    void evict_forgetsTheCheck() {
        manager.getDataSource(ORG, PROJECT);
        manager.evict(PROJECT);
        manager.getDataSource(ORG, PROJECT);

        verify(vault, times(2)).fetchCredentials(ORG, PROJECT);
        verify(vault, never()).fetchCredentials(ORG, "other");
    }
}
