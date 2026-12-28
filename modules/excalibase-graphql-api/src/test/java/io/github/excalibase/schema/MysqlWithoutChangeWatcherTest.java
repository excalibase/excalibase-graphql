package io.github.excalibase.schema;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.security.Principal;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.service.VaultCredentialService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** A MySQL database that came from a control plane has no change watcher: its subscriptions are refused. */
class MysqlWithoutChangeWatcherTest {

    private static final String PROJECT = "proj_mysql01";

    private final DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
    private final GraphqlSchemaManager manager =
            new GraphqlSchemaManager(null, 30, "postgres", 15, 30, "", null, databases, null, false);

    private void subscribe() {
        manager.realtime(null, PROJECT, Principal.anonymous(), "shop.notes");
    }

    /** The database is not read at all: the refusal comes from the project's record alone. */
    @Test
    void theRefusalNeedsNothingButTheProjectsRecord() {
        DataSource pool = mock(DataSource.class);
        when(databases.getDatabase(null, PROJECT)).thenReturn(new TenantDatabase(pool, DatabaseEngine.MYSQL));

        assertThatThrownBy(this::subscribe).isInstanceOf(SubscriptionsUnsupportedException.class)
                .hasMessage("realtime_unavailable: live updates are not available for MySQL yet; "
                        + "ask the REST API regularly instead.");

        verifyNoMoreInteractions(pool);
    }

    @Test
    void aRecordThatCannotBeReadIsNotTakenForMysql() {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new VaultCredentialException("no answer"));

        assertThatThrownBy(this::subscribe).isInstanceOf(VaultCredentialException.class);

        verify(databases).getDatabase(null, PROJECT);
    }

    /** A control plane that takes the call and never answers: the call gives up, and that is not a refusal of MySQL. */
    @Test
    void aControlPlaneThatNeverAnswersIsNotTakenForMysql() throws IOException {
        try (ServerSocket silent = new ServerSocket(0)) {
            DynamicDataSourceManager unanswered = new DynamicDataSourceManager(new VaultCredentialService(
                    "http://localhost:" + silent.getLocalPort() + "/api", "test-pat"), credentials -> null);
            GraphqlSchemaManager served =
                    new GraphqlSchemaManager(null, 30, "postgres", 15, 30, "", null, unanswered, null, false);
            Principal caller = Principal.anonymous();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                        assertThatThrownBy(() -> served.realtime(null, PROJECT, caller, "shop.notes"))
                                .isInstanceOf(VaultCredentialException.class));
            } finally {
                unanswered.destroy();
            }
        }
    }
}
