package io.github.excalibase.schema;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A document project has no SQL pool: reflecting it or probing it is refused with a typed answer, never a null pool. */
class GraphqlSchemaManagerDocumentProjectTest {

    private static final String ORG = "acme";
    private static final String PROJECT = "proj-doc";

    private static GraphqlSchemaManager managerOverDocumentProject() {
        DynamicDataSourceManager pools = mock(DynamicDataSourceManager.class);
        VaultCredentials credentials = new VaultCredentials("gw", "10260", "app", "u", "p", null, DatabaseEngine.DOCUMENTDB,
                "CA", "[{\"name\":\"orders\"}]");
        when(pools.getDatabase(ORG, PROJECT)).thenReturn(TenantDatabase.ofDocument(PROJECT, credentials));
        return new GraphqlSchemaManager(null, 30, "postgres", GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "",
                null, pools, null, false);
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
