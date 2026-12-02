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

        try (PropagatedContext.Scope ignored = decided.propagate()) {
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

        try (PropagatedContext.Scope ignored = decided.propagate()) {
            routing.getConnection();
        }
        verify(own).getConnection();
    }
}
