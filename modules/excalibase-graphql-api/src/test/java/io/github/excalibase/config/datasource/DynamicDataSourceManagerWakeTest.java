package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.pool.HikariPool;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A project's first request meets a serverless database that sleeps: no pool can open until it is woken. */
class DynamicDataSourceManagerWakeTest {

    private static final VaultCredentials CREDS = new VaultCredentials("db.local", "5432", "app", "excalibase_app", "secret");

    private final VaultCredentialService vault = mock(VaultCredentialService.class);
    private final DataSource pool = mock(DataSource.class);
    private final AtomicInteger opens = new AtomicInteger();
    private final List<String> asked = new ArrayList<>();

    private DynamicDataSourceManager managerWhoseFirstOpenFails(WakeOutcome outcome) {
        when(vault.fetchCredentials("org", "proj-a")).thenReturn(CREDS);
        DynamicDataSourceManager manager = new DynamicDataSourceManager(vault, creds -> {
            if (opens.incrementAndGet() == 1) {
                throw new HikariPool.PoolInitializationException(new java.sql.SQLException("refused"));
            }
            return pool;
        });
        manager.useSleepingDatabases(new SleepingDatabases(project -> {
            asked.add(project);
            return outcome;
        }, Clock.systemUTC()));
        return manager;
    }

    @Test
    @DisplayName("a pool that cannot open because the database slept opens once provisioning has woken it")
    void aWokenDatabase_opensItsPool() {
        DynamicDataSourceManager manager = managerWhoseFirstOpenFails(WakeOutcome.AWAKE);

        assertThat(manager.getDataSource("org", "proj-a")).isSameAs(pool);
        assertThat(asked).containsExactly("proj-a");
        assertThat(opens).hasValue(2);
    }

    @Test
    @DisplayName("a database still waking answers 'database is waking', and no second pool is opened meanwhile")
    void aWakingDatabase_answersWaking() {
        DynamicDataSourceManager manager = managerWhoseFirstOpenFails(WakeOutcome.WAKING);

        assertThatThrownBy(() -> manager.getDataSource("org", "proj-a")).isInstanceOf(DatabaseWakingException.class);
        assertThatThrownBy(() -> manager.getDataSource("org", "proj-a")).isInstanceOf(DatabaseWakingException.class);
        assertThat(opens).hasValue(1);
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("a database that is not asleep is unreachable as before, in words naming no host")
    void aDatabaseNotAsleep_staysUnreachable() {
        DynamicDataSourceManager manager = managerWhoseFirstOpenFails(WakeOutcome.NOT_ASLEEP);

        assertThatThrownBy(() -> manager.getDataSource("org", "proj-a")).isInstanceOf(TenantDatabaseUnreachableException.class)
                .hasMessageNotContaining("db.local");
        assertThat(opens).hasValue(1);
    }

    @Test
    @DisplayName("control: a pool that opens the first time asks provisioning nothing")
    void aPoolThatOpens_asksNothing() {
        when(vault.fetchCredentials("org", "proj-a")).thenReturn(CREDS);
        DynamicDataSourceManager manager = new DynamicDataSourceManager(vault, creds -> pool);
        manager.useSleepingDatabases(new SleepingDatabases(project -> {
            asked.add(project);
            return WakeOutcome.AWAKE;
        }, Clock.systemUTC()));

        assertThat(manager.getDataSource("org", "proj-a")).isSameAs(pool);
        assertThat(asked).isEmpty();
    }
}
