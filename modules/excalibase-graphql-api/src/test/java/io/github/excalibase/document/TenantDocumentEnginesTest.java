package io.github.excalibase.document;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.DynamicDataSourceManager.DocumentRelease;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.github.excalibase.spi.QueryEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Each project's document engine is built from that project's record and permissions only, and closed when they go. */
class TenantDocumentEnginesTest {

    private static final String PROJECT_A = "proj_a";
    private static final String PROJECT_B = "proj_b";
    private static final String COLLECTIONS_A = "[{\"name\":\"orders\"}]";
    private static final String COLLECTIONS_B = "[{\"name\":\"invoices\"}]";
    private static final String HOST_A = "a-gateway.ns-a.svc";
    private static final String HOST_B = "b-gateway.ns-b.svc";
    private static final Duration LONG_GRACE = Duration.ofHours(1);

    private final DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
    private final PermissionProvider permissions = mock(PermissionProvider.class);
    private final List<Built> built = new CopyOnWriteArrayList<>();
    private final List<String> trusted = new CopyOnWriteArrayList<>();
    private TenantDocumentEngines engines;
    private Consumer<DocumentRelease> releases;

    /** One engine the fake builder made, with the settings it was made from. */
    private record Built(String type, Map<String, Object> settings, QueryEngine engine) {
    }

    private static TenantDatabase database(String project, String host, String collections, String password) {
        return TenantDatabase.ofDocument(project, new VaultCredentials(host, "10260", project + "_db", "engine", password,
                null, DatabaseEngine.DOCUMENTDB, "CA-" + project, collections));
    }

    private static PermissionSet permissionsOf(String project, long version) {
        return new PermissionSet(project, version, List.of(), List.of(), List.of());
    }

    @BeforeEach
    void setUp() {
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(database(PROJECT_A, HOST_A, COLLECTIONS_A, "pw-a"));
        when(databases.getDatabase(null, PROJECT_B)).thenReturn(database(PROJECT_B, HOST_B, COLLECTIONS_B, "pw-b"));
        when(permissions.permissionsFor(PROJECT_A)).thenReturn(permissionsOf(PROJECT_A, 1));
        when(permissions.permissionsFor(PROJECT_B)).thenReturn(permissionsOf(PROJECT_B, 1));
        engines = engines(Duration.ofMillis(20));
    }

    @AfterEach
    void tearDown() {
        engines.close();
    }

    private TenantDocumentEngines engines(Duration grace) {
        TenantDocumentEngines made = new TenantDocumentEngines(databases, permissions, (type, settings) -> {
            QueryEngine engine = mock(QueryEngine.class);
            built.add(new Built(type, settings, engine));
            return engine;
        }, pem -> {
            trusted.add(pem);
            return mock(SSLContext.class);
        }, new TenantDocumentEngines.Limits(5_000, 30), grace);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<DocumentRelease>> listener = ArgumentCaptor.forClass(Consumer.class);
        verify(databases, atLeastOnce()).onDocumentReleased(listener.capture());
        releases = listener.getValue();
        return made;
    }

    private Built builtFor(QueryEngine engine) {
        return built.stream().filter(entry -> entry.engine() == engine).findFirst().orElseThrow();
    }

    @Test
    void twoProjects_getTwoEngines_eachFromItsOwnRecordAndPermissions() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        QueryEngine engineB = engines.engineFor(PROJECT_B);

        assertThat(engineA).isNotSameAs(engineB);
        Map<String, Object> settingsA = builtFor(engineA).settings();
        Map<String, Object> settingsB = builtFor(engineB).settings();
        assertThat(settingsA).containsEntry("host", HOST_A).containsEntry("database", "proj_a_db")
                .containsEntry("password", "pw-a").containsEntry("permissions", permissionsOf(PROJECT_A, 1))
                .containsEntry("collections", List.of(Map.of("name", "orders")));
        assertThat(settingsB).containsEntry("host", HOST_B).containsEntry("database", "proj_b_db")
                .containsEntry("permissions", permissionsOf(PROJECT_B, 1))
                .containsEntry("collections", List.of(Map.of("name", "invoices")));
        assertThat(builtFor(engineA).type()).isEqualTo("documentdb");
        assertThat(trusted).containsExactly("CA-proj_a", "CA-proj_b");
        assertThat(engines.engineFor(PROJECT_A)).isSameAs(engineA);
        assertThat(built).hasSize(2);
    }

    @Test
    void servingOneProject_neverDisturbsAnothersEngine() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        engines.engineFor(PROJECT_B);
        engines.engineFor(PROJECT_B);

        assertThat(engines.engineFor(PROJECT_A)).as("A keeps its own engine whatever B does").isSameAs(engineA);
        assertThat(built).as("one build per project").hasSize(2);
        verify(engineA, never()).close();
    }

    @Test
    void theSettings_areAnAllowlist_withNoUriAndNoHandWrittenRules() {
        Map<String, Object> settings = builtFor(engines.engineFor(PROJECT_A)).settings();

        assertThat(settings.keySet()).containsExactlyInAnyOrder("host", "port", "username", "password", "database",
                "collections", "sslContext", "permissions", "maxTimeMs", "maxRows",
                "maxAnswerBytes");
    }

    @Test
    void anIdThatDiffersOnlyByCaseOrSpace_isAnotherProject_neverAnotherProjectsEngine() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        when(databases.getDatabase(null, "PROJ_A")).thenReturn(database("PROJ_A", HOST_B, COLLECTIONS_B, "pw-upper"));
        when(permissions.permissionsFor("PROJ_A")).thenReturn(permissionsOf("PROJ_A", 1));

        QueryEngine upper = engines.engineFor("PROJ_A");

        assertThat(upper).isNotSameAs(engineA);
        assertThat(builtFor(upper).settings()).containsEntry("password", "pw-upper");
        verify(engineA, never()).close();
        for (String crafted : List.of("proj_a ", "proj_a/../proj_b", "proj_a%2Fx", "", "proj%2e%2e")) {
            assertThatThrownBy(() -> engines.engineFor(crafted)).isInstanceOf(UnknownProjectException.class);
        }
        verify(databases, never()).getDatabase(null, "proj_a ");
        assertThat(engines.engineFor(PROJECT_A)).isSameAs(engineA);
    }

    @Test
    void permissionsOfAnotherProject_areRefused() {
        when(permissions.permissionsFor(PROJECT_A)).thenReturn(permissionsOf(PROJECT_B, 1));

        assertThatThrownBy(() -> engines.engineFor(PROJECT_A)).isInstanceOf(PermissionsUnavailableException.class);
        assertThat(built).isEmpty();
    }

    @Test
    void aSqlProject_isNotServedHere() {
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(new TenantDatabase(mock(DataSource.class),
                DatabaseEngine.POSTGRES));

        assertThatThrownBy(() -> engines.engineFor(PROJECT_A)).isInstanceOf(SurfaceNotServedException.class);
        assertThat(built).isEmpty();
    }

    @Test
    void aChangedRecord_buildsANewEngine_andClosesTheOldOneAfterTheGrace() {
        QueryEngine first = engines.engineFor(PROJECT_A);
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(database(PROJECT_A, HOST_A, COLLECTIONS_A, "rotated"));

        QueryEngine second = engines.engineFor(PROJECT_A);

        assertThat(second).isNotSameAs(first);
        assertThat(builtFor(second).settings()).containsEntry("password", "rotated");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(first).close());
        verify(second, never()).close();
    }

    @Test
    void aNewPermissionVersion_buildsANewEngine_andClosesTheOldOne() {
        QueryEngine first = engines.engineFor(PROJECT_A);
        when(permissions.permissionsFor(PROJECT_A)).thenReturn(permissionsOf(PROJECT_A, 2));

        QueryEngine second = engines.engineFor(PROJECT_A);

        assertThat(second).isNotSameAs(first);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(first).close());
    }

    @Test
    void aReleasedRecord_closesItsEngine_andOnlyThatProjects() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        QueryEngine engineB = engines.engineFor(PROJECT_B);

        releases.accept(new DocumentRelease(PROJECT_A, databases.getDatabase(null, PROJECT_A).document(), false));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(engineA).close());
        verify(engineB, never()).close();
        assertThat(engines.engineFor(PROJECT_A)).isNotSameAs(engineA);
    }

    @Test
    void aStaleRelease_neverClosesTheCurrentEngine() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        VaultCredentials older = database(PROJECT_A, HOST_A, COLLECTIONS_A, "older").document();

        releases.accept(new DocumentRelease(PROJECT_A, older, true));
        releases.accept(new DocumentRelease(PROJECT_B, databases.getDatabase(null, PROJECT_A).document(), true));

        verify(engineA, never()).close();
        assertThat(engines.engineFor(PROJECT_A)).isSameAs(engineA);
    }

    @Test
    void aSuspension_closesAtOnce_evenAfterAnEvictionStartedTheGrace() {
        engines.close();
        engines = engines(LONG_GRACE);
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        VaultCredentials credentials = databases.getDatabase(null, PROJECT_A).document();

        releases.accept(new DocumentRelease(PROJECT_A, credentials, false));
        verify(engineA, never()).close();
        releases.accept(new DocumentRelease(PROJECT_A, credentials, true));
        releases.accept(new DocumentRelease(PROJECT_A, credentials, true));

        verify(engineA).close();
    }

    @Test
    void anotherProjectsSuspension_neverClosesAProjectsRetiringEngine() {
        engines.close();
        engines = engines(LONG_GRACE);
        QueryEngine retiring = engines.engineFor(PROJECT_A);
        VaultCredentials oldRecord = databases.getDatabase(null, PROJECT_A).document();
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(database(PROJECT_A, HOST_A, COLLECTIONS_A, "rotated"));
        engines.engineFor(PROJECT_A);

        releases.accept(new DocumentRelease(PROJECT_B, oldRecord, true));
        verify(retiring, never()).close();
        releases.accept(new DocumentRelease(PROJECT_A, oldRecord, true));

        verify(retiring).close();
    }

    @Test
    void aRecordReplacedWhileBuilding_discardsTheBuiltEngine() {
        TenantDatabase before = database(PROJECT_A, HOST_A, COLLECTIONS_A, "before");
        TenantDatabase after = database(PROJECT_A, HOST_A, COLLECTIONS_A, "after");
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(before, after);

        QueryEngine served = engines.engineFor(PROJECT_A);

        assertThat(builtFor(served).settings()).containsEntry("password", "after");
        QueryEngine discarded = built.getFirst().engine();
        assertThat(builtFor(discarded).settings()).containsEntry("password", "before");
        verify(discarded).close();
    }

    @Test
    void aSuspensionWhileTheBuiltEngineIsPublished_closesIt() {
        TenantDatabase tenantRecord = database(PROJECT_A, HOST_A, COLLECTIONS_A, "pw-a");
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(tenantRecord).thenAnswer(invocation -> {
            releases.accept(new DocumentRelease(PROJECT_A, tenantRecord.document(), true));
            return tenantRecord;
        });

        QueryEngine served = engines.engineFor(PROJECT_A);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(served).close());
    }

    @Test
    void aProjectGoneWhileBuilding_neverLeavesTheClosedEngineToBeServed() {
        TenantDatabase tenantRecord = database(PROJECT_A, HOST_A, COLLECTIONS_A, "pw-a");
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(tenantRecord)
                .thenThrow(new UnknownProjectException(PROJECT_A)).thenReturn(tenantRecord);
        assertThatThrownBy(() -> engines.engineFor(PROJECT_A)).isInstanceOf(UnknownProjectException.class);
        QueryEngine discarded = built.getFirst().engine();

        QueryEngine served = engines.engineFor(PROJECT_A);

        verify(discarded).close();
        assertThat(served).isNotSameAs(discarded);
    }

    @Test
    void concurrentFirstRequests_buildOneEnginePerProject() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<QueryEngine>> answers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            String project = i % 2 == 0 ? PROJECT_A : PROJECT_B;
            answers.add(pool.submit(() -> {
                start.await();
                return engines.engineFor(project);
            }));
        }
        start.countDown();
        for (Future<QueryEngine> answer : answers) {
            answer.get(5, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(built).hasSize(2);
    }

    @Test
    void aBuildThatFails_isA503NamingNoHost_andCachesNothing() {
        TenantDocumentEngines failing = new TenantDocumentEngines(databases, permissions, (type, settings) -> {
            throw new IllegalArgumentException("cannot reach " + HOST_A + ":10260");
        }, pem -> mock(SSLContext.class), new TenantDocumentEngines.Limits(5_000, 30), Duration.ofMillis(20));

        assertThatThrownBy(() -> failing.engineFor(PROJECT_A)).isInstanceOf(TenantDatabaseUnreachableException.class)
                .hasMessageNotContaining(HOST_A).hasMessageNotContaining(PROJECT_B);
        failing.close();
    }

    @Test
    void closing_closesEveryEngine() {
        QueryEngine engineA = engines.engineFor(PROJECT_A);
        QueryEngine engineB = engines.engineFor(PROJECT_B);

        engines.close();

        verify(engineA).close();
        verify(engineB).close();
    }

    @Test
    void anUnknownProject_buildsNothing() {
        when(databases.getDatabase(null, "proj_gone")).thenThrow(new UnknownProjectException("proj_gone"));

        assertThatThrownBy(() -> engines.engineFor("proj_gone")).isInstanceOf(UnknownProjectException.class);
        verify(permissions, never()).permissionsFor(anyString());
        assertThat(built).isEmpty();
        verify(databases, never()).getDataSource(any(), any());
    }

    @Test
    void aDecidedRecordOfAnotherProject_isRefused_andBuildsNoEngine() {
        TenantDatabase ofB = database(PROJECT_B, HOST_B, COLLECTIONS_B, "pw-b");

        assertThatThrownBy(() -> engines.engineFor(PROJECT_A, ofB)).isInstanceOf(UnknownProjectException.class);
        assertThat(built).isEmpty();
    }

    @Test
    void aStaleDecidedRecord_buildsAtMostOneEngine_thenIsA503() {
        TenantDatabase decided = database(PROJECT_A, HOST_A, COLLECTIONS_A, "decided");
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(database(PROJECT_A, HOST_A, COLLECTIONS_A, "newer"));

        assertThatThrownBy(() -> engines.engineFor(PROJECT_A, decided))
                .isInstanceOf(TenantDatabaseUnreachableException.class);
        assertThat(built).hasSize(1);
        verify(built.getFirst().engine()).close();
    }

    @Test
    void aDatabaseNameWithADot_isNeverBuiltIntoAnEngine() {
        VaultCredentials dotted = new VaultCredentials(HOST_A, "10260", "a.b", "engine", "pw", null,
                DatabaseEngine.DOCUMENTDB, "CA-dotted", COLLECTIONS_A);
        when(databases.getDatabase(null, PROJECT_A)).thenReturn(TenantDatabase.ofDocument(PROJECT_A, dotted));

        assertThatThrownBy(() -> engines.engineFor(PROJECT_A)).isInstanceOf(TenantDatabaseUnreachableException.class)
                .hasRootCauseMessage("The document database \"a.b\" has a dot in its name: its changes could not be told from another collection's");
        assertThat(built).isEmpty();
    }
}
