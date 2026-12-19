package io.github.excalibase.config.datasource;

import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.micronaut.core.propagation.PropagatedContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DynamicRoutingDataSourceTest {

    private static final String DOC_PROJECT = "proj-doc";

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private static DataSource answering(Connection connection) throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        return dataSource;
    }

    @Test
    @DisplayName("a project routes to its own database even when the caller carries no org")
    void anonymousCaller_routesToTheTenantDatabase() throws Exception {
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        Connection connection = mock(Connection.class);
        DataSource tenant = answering(connection);
        when(manager.getDataSource(null, "proj-a")).thenReturn(tenant);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(manager, null);

        TenantContext.setTenantId("proj-a");

        assertThat(routing.getConnection()).isSameAs(connection);
    }

    @Test
    @DisplayName("without a tenant the configured database answers")
    void noTenant_usesTheDefaultDatabase() throws Exception {
        Connection connection = mock(Connection.class);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(null, answering(connection));

        assertThat(routing.getConnection()).isSameAs(connection);
    }

    @Test
    @DisplayName("a tenant with no database manager falls back to the configured database")
    void tenantWithoutManager_usesTheDefaultDatabase() throws Exception {
        Connection connection = mock(Connection.class);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(null, answering(connection));

        TenantContext.setTenantId("proj-a");

        assertThat(routing.getConnection()).isSameAs(connection);
    }

    @Test
    @DisplayName("multi-tenant mode refuses a connection that names no project")
    void noDefaultAndNoTenant_refuses() {
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(mock(DynamicDataSourceManager.class), null);

        assertThatThrownBy(routing::getConnection).isInstanceOf(SQLException.class)
                .hasMessageContaining("No default datasource configured");
        assertThatThrownBy(() -> routing.getConnection("user", "pw")).isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("a document project's request on the SQL pool is refused with a typed 501, not routed to a null pool")
    void documentProject_isRefusedOnTheSqlRoute() {
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        VaultCredentials credentials = new VaultCredentials("gw", "10260", "app", "u", "p", null, DatabaseEngine.DOCUMENTDB,
                "CA", "[{\"name\":\"orders\"}]");
        when(manager.getDataSource(null, DOC_PROJECT)).thenCallRealMethod();
        when(manager.getDatabase(null, DOC_PROJECT)).thenReturn(TenantDatabase.ofDocument(DOC_PROJECT, credentials));
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(manager, null);

        TenantContext.setTenantId(DOC_PROJECT);

        assertThatThrownBy(routing::getConnection).isInstanceOf(SurfaceNotServedException.class);
    }

    @Test
    @DisplayName("a request decided as documents never reaches a SQL pool, even once the project's record has become SQL")
    void aRequestDecidedAsDocuments_isRefused_whateverTheRecordSaysNow() throws Exception {
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        VaultCredentials credentials = new VaultCredentials("gw", "10260", "app", "u", "p", null, DatabaseEngine.DOCUMENTDB,
                "CA", "[{\"name\":\"orders\"}]");
        DataSource nowSql = mock(DataSource.class);
        when(manager.getDataSource(null, DOC_PROJECT)).thenReturn(nowSql);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(manager, null);
        TenantContext.setTenantId(DOC_PROJECT);
        PropagatedContext decided = PropagatedContext.empty()
                .plus(new RequestDatabase(DOC_PROJECT, TenantDatabase.ofDocument(DOC_PROJECT, credentials)));

        try (var _ = decided.propagate()) {
            assertThatThrownBy(routing::getConnection).isInstanceOf(SurfaceNotServedException.class);
        }
        verify(nowSql, never()).getConnection();
    }

    @Test
    @DisplayName("a request decided as SQL for another project does not decide this one")
    void aDecisionForAnotherProject_isNotThisProjects() throws Exception {
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        VaultCredentials credentials = new VaultCredentials("gw", "10260", "app", "u", "p", null, DatabaseEngine.DOCUMENTDB,
                "CA", "[{\"name\":\"orders\"}]");
        DataSource own = mock(DataSource.class);
        when(manager.getDataSource(null, "proj-sql")).thenReturn(own);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(manager, null);
        TenantContext.setTenantId("proj-sql");
        PropagatedContext decided = PropagatedContext.empty()
                .plus(new RequestDatabase(DOC_PROJECT, TenantDatabase.ofDocument(DOC_PROJECT, credentials)));

        try (var _ = decided.propagate()) {
            routing.getConnection();
        }
        verify(own).getConnection();
    }

    // A serverless database that sleeps: the engine reaches it past the waker, so it asks provisioning to wake it.

    private static final String SLEEPER = "proj-sleeper";

    private SleepingDatabases sleepingAnswering(java.util.List<String> asked, WakeOutcome outcome) {
        return new SleepingDatabases(project -> {
            asked.add(project);
            return outcome;
        }, java.time.Clock.systemUTC());
    }

    private DataSource refusingThenAnswering(Connection connection) throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new java.sql.SQLTransientConnectionException("pool - Connection is not available"))
                .thenReturn(connection);
        return dataSource;
    }

    private DynamicRoutingDataSource routingTo(DataSource tenant, SleepingDatabases sleeping) {
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        when(manager.getDataSource(null, SLEEPER)).thenReturn(tenant);
        TenantContext.setTenantId(SLEEPER);
        return new DynamicRoutingDataSource(manager, null, sleeping);
    }

    @Test
    @DisplayName("a connection refused by a database that provisioning woke is tried once more, and the request goes through")
    void aWokenDatabase_isRetriedOnce() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        Connection connection = mock(Connection.class);
        DynamicRoutingDataSource routing = routingTo(refusingThenAnswering(connection), sleepingAnswering(asked, WakeOutcome.AWAKE));

        assertThat(routing.getConnection()).isSameAs(connection);
        assertThat(asked).containsExactly(SLEEPER);
    }

    @Test
    @DisplayName("a database still waking answers 'database is waking' and the next request fails at once, without a connection attempt")
    void aWakingDatabase_refusesAtOnceUntilTheWaitIsOver() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        DataSource tenant = refusingThenAnswering(mock(Connection.class));
        DynamicRoutingDataSource routing = routingTo(tenant, sleepingAnswering(asked, WakeOutcome.WAKING));

        assertThatThrownBy(routing::getConnection).isInstanceOf(DatabaseWakingException.class);
        assertThatThrownBy(routing::getConnection).isInstanceOf(DatabaseWakingException.class);

        verify(tenant, org.mockito.Mockito.times(1)).getConnection();
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("a database that is not asleep keeps its own connection error")
    void aDatabaseNotAsleep_keepsItsError() throws Exception {
        DataSource tenant = refusingThenAnswering(mock(Connection.class));
        DynamicRoutingDataSource routing = routingTo(tenant, sleepingAnswering(new java.util.ArrayList<>(), WakeOutcome.NOT_ASLEEP));

        assertThatThrownBy(routing::getConnection).isInstanceOf(java.sql.SQLTransientConnectionException.class);
        verify(tenant, org.mockito.Mockito.times(1)).getConnection();
    }

    @Test
    @DisplayName("control: a connection that works never asks provisioning anything")
    void aWorkingConnection_asksNothing() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        Connection connection = mock(Connection.class);
        DynamicRoutingDataSource routing = routingTo(answering(connection), sleepingAnswering(asked, WakeOutcome.AWAKE));

        assertThat(routing.getConnection()).isSameAs(connection);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("a refused login or a bad request is not a sleeping database: nothing is woken")
    void aLoginFailure_wakesNothing() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        DataSource tenant = mock(DataSource.class);
        when(tenant.getConnection()).thenThrow(new SQLException("password authentication failed", "28P01"));
        DynamicRoutingDataSource routing = routingTo(tenant, sleepingAnswering(asked, WakeOutcome.AWAKE));

        assertThatThrownBy(routing::getConnection).isInstanceOf(SQLException.class).hasMessageContaining("password");
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("the configured single database is never woken: only a project's own database sleeps")
    void theConfiguredDatabase_isNeverWoken() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        DataSource configured = mock(DataSource.class);
        when(configured.getConnection()).thenThrow(new java.sql.SQLTransientConnectionException("down"));
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(null, configured, sleepingAnswering(asked, WakeOutcome.AWAKE));

        assertThatThrownBy(routing::getConnection).isInstanceOf(java.sql.SQLTransientConnectionException.class);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("a quiet pool whose database refuses the dial wakes it first, then connects once: it never waits out the pool's bound")
    void aRefusedDial_wakesBeforeThePoolIsAsked() throws Exception {
        java.util.List<String> order = new java.util.ArrayList<>();
        Connection connection = mock(Connection.class);
        DataSource tenant = mock(DataSource.class);
        when(tenant.getConnection()).thenAnswer(call -> {
            order.add("pool");
            return connection;
        });
        SleepingDatabases sleeping = new SleepingDatabases(project -> {
            order.add("wake");
            return WakeOutcome.AWAKE;
        }, (host, port) -> true, java.time.Clock.systemUTC());
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        when(manager.getDataSource(null, SLEEPER)).thenReturn(tenant);
        when(manager.dialTarget(SLEEPER)).thenReturn(java.util.Optional.of(new DialTarget("db", 5432)));
        TenantContext.setTenantId(SLEEPER);

        assertThat(new DynamicRoutingDataSource(manager, null, sleeping).getConnection()).isSameAs(connection);
        assertThat(order).containsExactly("wake", "pool");
    }

    @Test
    @DisplayName("a connection handed out marks the project served, so the next one does not dial")
    void aServedConnection_isRemembered() throws Exception {
        java.util.List<String> dials = new java.util.ArrayList<>();
        SleepingDatabases sleeping = new SleepingDatabases(project -> WakeOutcome.AWAKE, (host, port) -> {
            dials.add(host);
            return false;
        }, java.time.Clock.systemUTC());
        DataSource tenant = answering(mock(Connection.class));
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        when(manager.getDataSource(null, SLEEPER)).thenReturn(tenant);
        when(manager.dialTarget(SLEEPER)).thenReturn(java.util.Optional.of(new DialTarget("db", 5432)));
        TenantContext.setTenantId(SLEEPER);
        DynamicRoutingDataSource routing = new DynamicRoutingDataSource(manager, null, sleeping);

        routing.getConnection();
        routing.getConnection();

        assertThat(dials).hasSize(1);
    }
}
