package io.github.excalibase.document;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.schema.TenantEngineNotServedException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import io.micronaut.core.propagation.PropagatedContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The multi-tenant document gateway: each project is answered by its own engine, a SQL project is never one it serves,
 * and every refusal is a fixed answer that names no host, no login and no other project.
 */
class TenantDocumentGatewayTest {

    private static final String PROJECT_A = "proj_a";
    private static final String PROJECT_B = "proj_b";
    private static final String SQL_PROJECT = "proj_sql";
    private static final String HOST_B = "b-gateway.ns-b.svc";
    private static final String QUERY = "{ orders { id } }";
    private static final DocumentRestRequest LIST = new DocumentRestRequest(DocumentRestRequest.Method.GET, "orders",
            Map.of(), null, false);

    private final DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
    private final PermissionProvider permissions = mock(PermissionProvider.class);
    private final List<Map<String, Object>> builtFrom = new CopyOnWriteArrayList<>();
    private final QueryEngine engineA = engine("from-a");
    private final QueryEngine engineB = engine("from-b");
    private TenantDocumentGateway gateway;

    private static QueryEngine engine(String marker) {
        QueryEngine engine = mock(QueryEngine.class);
        when(engine.execute(anyString(), anyMap(), any())).thenReturn(Map.of("data", Map.of("from", marker)));
        when(engine.rest(any(), any())).thenReturn(new DocumentRestResponse(200, List.of(marker)));
        return engine;
    }

    private static TenantDatabase document(String project, String host) {
        return TenantDatabase.ofDocument(project, new VaultCredentials(host, "10260", project + "_db", "engine_" + project,
                "pw-" + project, null, DatabaseEngine.DOCUMENTDB, "CA-" + project, "[{\"name\":\"orders\"}]"));
    }

    @BeforeEach
    void setUp() {
        doAnswer(call -> {
            throw new UnknownProjectException(call.getArgument(1));
        }).when(databases).getDatabase(any(), anyString());
        doReturn(document(PROJECT_A, "a-gateway.ns-a.svc")).when(databases).getDatabase(null, PROJECT_A);
        doReturn(document(PROJECT_B, HOST_B)).when(databases).getDatabase(null, PROJECT_B);
        doReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES)).when(databases).getDatabase(null, SQL_PROJECT);
        when(databases.retireGrace()).thenReturn(Duration.ofMillis(20));
        when(permissions.configured()).thenReturn(true);
        when(permissions.permissionsFor(PROJECT_A)).thenReturn(new PermissionSet(PROJECT_A, 1, List.of(), List.of(), List.of()));
        when(permissions.permissionsFor(PROJECT_B)).thenReturn(new PermissionSet(PROJECT_B, 1, List.of(), List.of(), List.of()));
        gateway = new TenantDocumentGateway(databases, permissions, (type, settings) -> {
            builtFrom.add(settings);
            return PROJECT_A.equals(String.valueOf(settings.get("database")).replace("_db", "")) ? engineA : engineB;
        }, pem -> mock(SSLContext.class), new TenantDocumentEngines.Limits(5_000, 30), "postgres");
    }

    @AfterEach
    void tearDown() {
        gateway.close();
    }

    private static Principal user() {
        return new Principal("user", false, null, Map.of());
    }

    @Test
    void servesDocumentProjects_andNeverASqlOne() {
        assertThat(gateway.serves(PROJECT_A)).isTrue();
        assertThat(gateway.serves(PROJECT_B)).isTrue();
        assertThat(gateway.serves(SQL_PROJECT)).isFalse();
    }

    @Test
    void eachProject_isAnsweredByItsOwnEngine_withItsOwnIdAsTheCaller() {
        Map<String, Object> fromA = gateway.execute(PROJECT_A, QUERY, Map.of(), user());
        DocumentRestResponse fromB = gateway.handle(PROJECT_B, LIST, user());

        assertThat(fromA).isEqualTo(Map.of("data", Map.of("from", "from-a")));
        assertThat(fromB.body()).isEqualTo(List.of("from-b"));
        verify(engineA, never()).rest(any(), any());
        verify(engineB, never()).execute(anyString(), anyMap(), any());
        assertThat(gateway.database(PROJECT_B)).isEqualTo("proj_b_db");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROJ_A", "proj_a ", "proj_a/../proj_b", "proj_a%2Fproj_b", "", "proj_a\u0000"})
    void anIdThatIsNotExactlyAProject_isRefused_andBuildsNothing(String crafted) {
        DocumentRestResponse answer = gateway.handle(crafted, LIST, user());

        assertThat(answer.status()).isEqualTo(404);
        Principal user = user();
        assertThatThrownBy(() -> gateway.execute(crafted, QUERY, Map.of(), user))
                .isInstanceOf(UnknownProjectException.class);
        assertThat(builtFrom).isEmpty();
    }

    @Test
    void aSqlProject_isRefusedAsNotServed_neverBuiltAsDocuments() {
        DocumentRestResponse answer = gateway.handle(SQL_PROJECT, LIST, user());

        assertThat(answer.status()).isEqualTo(501);
        assertThat(String.valueOf(answer.body())).contains(SurfaceNotServedException.CODE);
        assertThat(builtFrom).isEmpty();
    }

    @Test
    void theRecordTheRequestWasDecidedOn_isTheOneUsed_andTheProjectIsNotLookedUpAgain() {
        TenantDatabase decided = document(PROJECT_A, "a-gateway.ns-a.svc");
        doReturn(decided).when(databases).getDatabase(null, PROJECT_A);
        PropagatedContext request = PropagatedContext.empty().plus(new RequestDatabase(PROJECT_A, decided));

        try (var _ = request.propagate()) {
            assertThat(gateway.serves(PROJECT_A)).isTrue();
        }

        verify(databases, never()).getDatabase(null, PROJECT_A);
    }

    @Test
    void aRequestDecidedAsDocuments_whoseRecordBecameSql_isRefused_neverServedFromSql() {
        TenantDatabase decided = document(PROJECT_A, "a-gateway.ns-a.svc");
        doReturn(new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES)).when(databases).getDatabase(null, PROJECT_A);
        PropagatedContext request = PropagatedContext.empty().plus(new RequestDatabase(PROJECT_A, decided));

        try (var _ = request.propagate()) {
            assertThat(gateway.serves(PROJECT_A)).as("decided as documents, it stays on the document path").isTrue();
            DocumentRestResponse answer = gateway.handle(PROJECT_A, LIST, user());
            assertThat(answer.status()).isEqualTo(503);
        }
    }

    @Test
    void anUnknownProject_is404_aPausedOne503Paused() {
        doThrow(new UnknownProjectException("proj_gone")).when(databases).getDatabase(null, "proj_gone");
        doThrow(new ProjectPausedException("proj_paused")).when(databases).getDatabase(null, "proj_paused");

        assertThat(gateway.serves("proj_gone")).as("its refusal is the gateway's to answer").isTrue();
        assertThat(gateway.handle("proj_gone", LIST, user()).status()).isEqualTo(404);
        DocumentRestResponse paused = gateway.handle("proj_paused", LIST, user());
        assertThat(paused.status()).isEqualTo(503);
        assertThat(String.valueOf(paused.body())).contains("project_paused");
    }

    @Test
    void aProjectBeingRestored_is503Restoring_withWhenToRetry() {
        doThrow(ProjectPausedException.restoring("proj_back")).when(databases).getDatabase(null, "proj_back");

        DocumentRestResponse answer = gateway.handle("proj_back", LIST, user());

        assertThat(answer.status()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_restoring");
        assertThat(answer.retryAfterSeconds()).isEqualTo(30);
    }

    @Test
    void aBuildWithoutTheDocumentPlugin_isA503InFixedWords() {
        doThrow(new TenantEngineNotServedException("proj_slim", new IllegalArgumentException("no plugin for mongodb")))
                .when(databases).getDatabase(null, "proj_slim");

        DocumentRestResponse answer = gateway.handle("proj_slim", LIST, user());

        assertThat(answer.status()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_unavailable").doesNotContain("plugin");
    }

    @Test
    void anEngineThatCannotBeBuilt_isA503InFixedWords_namingNoHostLoginOrOtherProject() {
        TenantDocumentGateway failing = new TenantDocumentGateway(databases, permissions, (type, settings) -> {
            throw new IllegalArgumentException("cannot reach " + HOST_B + ":10260 as engine_proj_b for proj_b");
        }, pem -> mock(SSLContext.class), new TenantDocumentEngines.Limits(5_000, 30), "postgres");
        try (failing) {
            DocumentRestResponse answer = failing.handle(PROJECT_A, LIST, user());

            assertThat(answer.status()).isEqualTo(503);
            assertThat(String.valueOf(answer.body())).contains("project_unavailable").doesNotContain(HOST_B)
                    .doesNotContain("engine_").doesNotContain(PROJECT_B).doesNotContain("10260");
            Principal user = user();
            assertThatThrownBy(() -> failing.execute(PROJECT_A, QUERY, Map.of(), user))
                    .isInstanceOf(TenantDatabaseUnreachableException.class).hasMessageNotContaining(HOST_B);
        }
    }

    @Test
    void withNoPermissionSource_aDocumentProjectIsRefused503_neverServedOpen() {
        PermissionProvider none = mock(PermissionProvider.class);
        when(none.configured()).thenReturn(false);
        TenantDocumentGateway unsourced = new TenantDocumentGateway(databases, none, (type, settings) -> engineA,
                pem -> mock(SSLContext.class), new TenantDocumentEngines.Limits(5_000, 30), "postgres");
        try (unsourced) {
            DocumentRestResponse answer = unsourced.handle(PROJECT_A, LIST, user());

            assertThat(answer.status()).isEqualTo(503);
            assertThat(String.valueOf(answer.body())).contains("permissions_unavailable");
            verify(none, never()).permissionsFor(anyString());
        }
    }

    @Test
    void aDocumentDatabaseTypeBesideTheProvisioningUrl_refusesToStart_soTheTwoGatewaysNeverMeet() {
        TenantDocumentEngines.Limits limits = new TenantDocumentEngines.Limits(5_000, 30);
        SSLContext trust = mock(SSLContext.class);
        assertThatThrownBy(() -> new TenantDocumentGateway(databases, permissions, (type, settings) -> engineA,
                pem -> trust, limits, "MongoDB"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("per-project");
    }
}
