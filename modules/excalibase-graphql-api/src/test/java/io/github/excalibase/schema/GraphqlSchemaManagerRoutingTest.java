package io.github.excalibase.schema;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.service.DatabaseEngine;

import javax.sql.DataSource;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import io.github.excalibase.spi.SqlEngineFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * With tenant routing wired, a project is served from its own database and
 * nothing else; the configured database is never a stand-in for a project.
 */
class GraphqlSchemaManagerRoutingTest {

    private static final class RecordingManager extends GraphqlSchemaManager {
        private final List<String> tenantBuilds = new ArrayList<>();

        private RecordingManager(DynamicDataSourceManager dataSourceManager) {
            super(null, 30, "postgres", DEFAULT_MAX_QUERY_DEPTH, 30, "", null, dataSourceManager, null, false);
        }

        @Override
        Reflection reflectTenant(String orgSlug, String projectId) {
            tenantBuilds.add(projectId);
            return new Reflection(new SchemaInfo(), "schema_of_" + projectId, "postgres",
                    SqlEngineFactory.create("postgres"), null, (sql, params) -> false);
        }
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("an anonymous caller (no org) on a tenant deployment is served the tenant's database")
    void anonymousCaller_isServedTheTenantDatabase() {
        RecordingManager manager = new RecordingManager(mock(DynamicDataSourceManager.class));

        manager.resolveEngineState(null, "proj-a", Principal.anonymous());

        assertThat(manager.tenantBuilds).containsExactly("proj-a");
    }

    @Test
    @DisplayName("a token's project never stands in for the path's")
    void tokenProject_isNotAFallbackForThePath() {
        RecordingManager manager = new RecordingManager(mock(DynamicDataSourceManager.class));

        manager.resolveEngineState(new Principal("user", false,
                JwtClaims.of("u-1", "proj-from-token", "acme", "demo", "user", "u@x.com"), Map.of()));

        assertThat(manager.tenantBuilds).isEmpty();
    }

    @Test
    @DisplayName("the default schema is the path project's own, not the unscoped database's")
    void defaultSchema_isThePathProjects() {
        DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
        when(databases.getDatabase(null, "proj-a")).thenReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES));
        RecordingManager manager = new RecordingManager(databases);
        TenantContext.setTenantId("proj-a");

        assertThat(manager.resolveDefaultSchema(null)).isEqualTo("schema_of_proj-a");
    }
}
