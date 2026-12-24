package io.github.excalibase.config;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.ws.WsRuntime;
import io.github.excalibase.cors.ProjectCorsConfigurationSource;
import io.github.excalibase.cors.ProjectCorsProvider;
import io.github.excalibase.permissions.NoPermissionSource;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.ProvisioningPermissionProvider;
import io.github.excalibase.rls.PolicyChangeSubscriber;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.UnknownProjectCache;
import io.nats.client.ConnectionListener;
import org.junit.jupiter.api.Test;

import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.ObjLongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** The permission source is chosen by the policy URL, and its cache is dropped by the same signal as the schemas. */
class PermissionEvictionWiringTest {

    private static final String BUS = "nats://localhost:4222";
    private static final String SUBJECT = "policies.proj-abc.changed";
    private static final String PROJECT = "proj-abc";
    private static final TokenFileSource TOKEN = new TokenFileSource(null, "svc-graphql-token");

    private final DatabaseIds databaseIds = mock(DatabaseIds.class);

    @Test
    void permissionProvider_readsFromProvisioningWhenThePolicyUrlIsSet() {
        PermissionProvider provider = new AppConfig()
                .permissionProvider("http://provisioning/api", TOKEN, 30_000, 300_000, 2_000, null);

        assertThat(provider).isInstanceOf(ProvisioningPermissionProvider.class);
    }

    @Test
    void permissionProvider_withoutAPolicyUrl_hasNoSource() {
        assertThat(new AppConfig().permissionProvider("", TOKEN, 30_000, 300_000, 2_000, null))
                .isInstanceOf(NoPermissionSource.class);
        assertThat(new AppConfig().permissionProvider(null, TOKEN, 30_000, 300_000, 2_000, null))
                .isInstanceOf(NoPermissionSource.class);
    }

    @Test
    void permissionProvider_refusesAWindowOrIntervalThatIsNotPositive_withOrWithoutASource() {
        AppConfig config = new AppConfig();

        assertThatThrownBy(() -> config.permissionProvider("http://provisioning/api", TOKEN, 30_000, 0, 2_000, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.security.permissions.max-stale-ms");
        assertThatThrownBy(() -> config.permissionProvider("", TOKEN, 30_000, -5, 2_000, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config.permissionProvider("", TOKEN, 30_000, 300_000, 0, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.security.permissions.retry-interval-ms");
    }

    @Test
    void policyChange_evictsThePermissionsAndTheSchemas() {
        PermissionProvider permissions = mock(PermissionProvider.class);
        GraphqlSchemaManager schemas = mock(GraphqlSchemaManager.class);
        WsRuntime webSockets = mock(WsRuntime.class);

        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(
                permissions, schemas, webSockets, null, mock(UnknownProjectCache.class), mock(ProjectCorsConfigurationSource.class), databaseIds,
                false, BUS, "", "", "");
        evictFor(subscriber, SUBJECT);

        verify(permissions).evict(PROJECT);
        verify(schemas).evict(PROJECT);
        verify(webSockets).hasSockets(PROJECT);
    }

    @Test
    void policyChange_aSuspensionAlsoDropsWhatServesTheProject() {
        DynamicDataSourceManager dataSources = mock(DynamicDataSourceManager.class);
        UnknownProjectCache unknown = mock(UnknownProjectCache.class);
        ProjectCorsConfigurationSource cors = mock(ProjectCorsConfigurationSource.class);
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(mock(PermissionProvider.class),
                mock(GraphqlSchemaManager.class), mock(WsRuntime.class), dataSources, unknown, cors, databaseIds,
                false, BUS, "", "", "");

        subscriber.evictFor(SUBJECT, "{\"kind\":\"suspension\"}".getBytes(StandardCharsets.UTF_8));

        verify(dataSources).evictNow(PROJECT);
        verify(dataSources).evict(PROJECT);
        verify(unknown).forget(PROJECT);
        verify(cors).evict(PROJECT);
    }

    @Test
    void policyChange_aCredentialRotationRetiresThePoolWithTheGraceNotAtOnce() {
        DynamicDataSourceManager dataSources = mock(DynamicDataSourceManager.class);
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(mock(PermissionProvider.class),
                mock(GraphqlSchemaManager.class), mock(WsRuntime.class), dataSources, mock(UnknownProjectCache.class),
                mock(ProjectCorsConfigurationSource.class), databaseIds, false, BUS, "", "", "");

        subscriber.evictFor(SUBJECT, "{\"kind\":\"credential\"}".getBytes(StandardCharsets.UTF_8));

        verify(dataSources).evict(PROJECT);
        verify(dataSources, never()).evictNow(PROJECT);
    }

    @Test
    void policyChange_aPermissionEditLeavesThePoolAlone() {
        DynamicDataSourceManager dataSources = mock(DynamicDataSourceManager.class);
        UnknownProjectCache unknown = mock(UnknownProjectCache.class);
        ProjectCorsConfigurationSource cors = mock(ProjectCorsConfigurationSource.class);
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(mock(PermissionProvider.class),
                mock(GraphqlSchemaManager.class), mock(WsRuntime.class), dataSources, unknown, cors, databaseIds,
                false, BUS, "", "", "");

        subscriber.evictFor(SUBJECT, "{\"kind\":\"permission\"}".getBytes(StandardCharsets.UTF_8));

        verify(dataSources, never()).evict(any());
        verify(dataSources, never()).evictNow(any());
        verifyNoInteractions(unknown);
    }

    /** A removed web address is announced as kind "project", resource "auth" (EXC-1210). */
    @Test
    void policyChange_aProjectChangeDropsTheAllowedOriginsAtOnce() {
        ProjectCorsProvider origins = mock(ProjectCorsProvider.class);
        ProjectCorsConfigurationSource cors = new ProjectCorsConfigurationSource(origins,
                ProjectCorsConfigurationSource.configFor(List.of()));
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(mock(PermissionProvider.class),
                mock(GraphqlSchemaManager.class), mock(WsRuntime.class), null, mock(UnknownProjectCache.class), cors,
                databaseIds, false, BUS, "", "", "");

        subscriber.evictFor(SUBJECT, "{\"kind\":\"project\",\"resource\":\"auth\"}".getBytes(StandardCharsets.UTF_8));

        verify(origins).markStale(PROJECT);
        verify(origins, never()).evict(PROJECT);
    }

    @Test
    void policyChange_aReconnectMarksEveryProjectForACheckAndClosesNoPool() throws ReflectiveOperationException {
        PermissionProvider permissions = mock(PermissionProvider.class);
        GraphqlSchemaManager schemas = mock(GraphqlSchemaManager.class);
        DynamicDataSourceManager dataSources = mock(DynamicDataSourceManager.class);
        UnknownProjectCache unknown = mock(UnknownProjectCache.class);
        ProjectCorsConfigurationSource cors = mock(ProjectCorsConfigurationSource.class);
        WsRuntime webSockets = mock(WsRuntime.class);
        when(webSockets.projectsWithSockets()).thenReturn(Set.of(PROJECT));
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(permissions, schemas,
                webSockets, dataSources, unknown, cors, databaseIds, false, BUS, "", "", "");

        Method connectionEvent = PolicyChangeSubscriber.class
                .getDeclaredMethod("connectionEvent", ConnectionListener.Events.class);
        connectionEvent.setAccessible(true);
        connectionEvent.invoke(subscriber, ConnectionListener.Events.RECONNECTED);

        verify(permissions).evictAll();
        verify(schemas).evictAll();
        verify(dataSources).recheckAll();
        verify(dataSources, timeout(5000)).getDatabase(null, PROJECT);
        verify(dataSources, never()).evictNow(any());
        verify(dataSources, never()).evict(any());
        verify(unknown).clear();
        verify(cors).evictAll();
        verify(databaseIds).evictAll();
    }

    @Test
    void policyChange_stoppingTheSubscriberStopsTheSocketSweep() throws ReflectiveOperationException {
        DynamicDataSourceManager dataSources = mock(DynamicDataSourceManager.class);
        WsRuntime webSockets = mock(WsRuntime.class);
        when(webSockets.projectsWithSockets()).thenReturn(Set.of(PROJECT));
        PolicyChangeSubscriber subscriber = new AppConfig().policyChangeSubscriber(mock(PermissionProvider.class),
                mock(GraphqlSchemaManager.class), webSockets, dataSources, mock(UnknownProjectCache.class),
                mock(ProjectCorsConfigurationSource.class), databaseIds, false, BUS, "", "", "");
        subscriber.stop();

        Method connectionEvent = PolicyChangeSubscriber.class
                .getDeclaredMethod("connectionEvent", ConnectionListener.Events.class);
        connectionEvent.setAccessible(true);
        connectionEvent.invoke(subscriber, ConnectionListener.Events.RECONNECTED);

        verify(dataSources, after(300).never()).getDatabase(null, PROJECT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void policyChange_registersTheProvidersRefreshNoticeWithTheSockets() {
        PermissionProvider permissions = mock(PermissionProvider.class);
        WsRuntime webSockets = mock(WsRuntime.class);

        new AppConfig().policyChangeSubscriber(permissions, mock(GraphqlSchemaManager.class), webSockets, null,
                mock(UnknownProjectCache.class), mock(ProjectCorsConfigurationSource.class), databaseIds, false,
                BUS, "", "", "");
        ArgumentCaptor<ObjLongConsumer<String>> listener = ArgumentCaptor.forClass(ObjLongConsumer.class);
        verify(permissions).onChange(listener.capture());
        listener.getValue().accept(PROJECT, 8);

        verify(webSockets).permissionsAre(PROJECT, 8);
    }

    private static void evictFor(PolicyChangeSubscriber subscriber, String subject) {
        try {
            Method evictFor = PolicyChangeSubscriber.class.getDeclaredMethod("evictFor", String.class);
            evictFor.setAccessible(true);
            evictFor.invoke(subscriber, subject);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
