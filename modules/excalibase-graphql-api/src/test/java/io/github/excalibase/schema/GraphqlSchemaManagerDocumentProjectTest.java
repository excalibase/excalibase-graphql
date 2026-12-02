package io.github.excalibase.schema;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.security.Principal;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A document project has no SQL pool: reflecting it or probing it is refused with a typed answer, never a null pool. */
class GraphqlSchemaManagerDocumentProjectTest {

    private static final String ORG = "acme";
    private static final String PROJECT = "proj-doc";

    private static final String SQL_PROJECT = "proj-sql";

    private final DynamicDataSourceManager pools = mock(DynamicDataSourceManager.class);

    private static TenantDatabase documentDatabase() {
        VaultCredentials credentials = new VaultCredentials("gw", "10260", "app", "u", "p", null, DatabaseEngine.DOCUMENTDB,
                "CA", "[{\"name\":\"orders\"}]");
        return TenantDatabase.ofDocument(PROJECT, credentials);
    }

    private GraphqlSchemaManager managerOverDocumentProject() {
        when(pools.getDatabase(ORG, PROJECT)).thenReturn(documentDatabase());
        when(pools.getDatabase(null, PROJECT)).thenReturn(documentDatabase());
        when(pools.getDatabase(null, SQL_PROJECT)).thenReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES));
        when(pools.getDatabase(ORG, SQL_PROJECT)).thenReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES));
        return new GraphqlSchemaManager(null, 30, "postgres", GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "",
                null, pools, null, false);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static Principal service() {
        return new Principal(Principal.SERVICE, true, null, Map.of());
    }

    @Test
    void aRequestDecidedAsDocuments_getsNoPlan_andIsNeverReflectedAsSql() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        TenantContext.setTenantId(PROJECT);
        MutablePropagatedContext request = MutablePropagatedContext.of(PropagatedContext.empty());
        request.add(new RequestDatabase(PROJECT, documentDatabase()));
        clearInvocations(pools);

        assertThat(manager.planFor(service(), request)).isNull();
        verifyNoInteractions(pools);
    }

    @Test
    void realtimeOnADocumentProject_isRefused_namingTheProjectsEngineNotTheConfiguredOne() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        Principal service = service();

        assertThatThrownBy(() -> manager.realtime(null, PROJECT, service, "orders"))
                .isInstanceOf(SurfaceNotServedException.class)
                .hasMessage("Realtime is not served for documentdb databases yet");
    }

    @Test
    void realtimeOnASqlProject_isNotRefusedAsADocumentOne() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        Principal service = service();

        assertThatThrownBy(() -> manager.realtime(null, SQL_PROJECT, service, "orders"))
                .isNotInstanceOf(SurfaceNotServedException.class);
    }

    @Test
    void testingADraftOnADocumentProject_isRefused() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        TenantContext.setTenantId(PROJECT);
        DocumentValidation.Draft draft = new DocumentValidation.Draft(null, List.of());
        MutablePropagatedContext request = MutablePropagatedContext.of(PropagatedContext.empty());

        Principal service = service();

        assertThatThrownBy(() -> manager.planForDraft(service, draft, request))
                .isInstanceOf(SurfaceNotServedException.class).hasMessage("Testing a draft is not served for documentdb databases yet");
    }

    @Test
    void theSqlSurfacesOfADocumentProject_functionsIncluded_areRefusedNamingItsEngine() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        TenantContext.setTenantId(PROJECT);
        Principal service = service();

        assertThatThrownBy(() -> manager.resolveFunctions(service))
                .isInstanceOf(SurfaceNotServedException.class).hasMessage("This surface is not served for documentdb databases yet");
        assertThatThrownBy(() -> manager.resolveSchemaInfo(service))
                .isInstanceOf(SurfaceNotServedException.class).hasMessage("This surface is not served for documentdb databases yet");
    }

    @Test
    void reflectingADocumentProject_isRefusedAsNotServed() {
        GraphqlSchemaManager manager = managerOverDocumentProject();

        assertThatThrownBy(() -> manager.reflectTenant(ORG, PROJECT)).isInstanceOf(SurfaceNotServedException.class);
    }

    @Test
    void probingADocumentProject_isRefusedAsNotServed() {
        GraphqlSchemaManager manager = managerOverDocumentProject();
        var probes = manager.tenantProbes(ORG, PROJECT);

        assertThatThrownBy(() -> probes.exists("SELECT 1", Map.of())).isInstanceOf(SurfaceNotServedException.class);
    }
}
