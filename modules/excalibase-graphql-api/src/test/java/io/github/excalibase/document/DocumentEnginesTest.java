package io.github.excalibase.document;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.NoPermissionSource;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.spi.DocumentCollection;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The document engine's start-up refusals and its follow of the permission document, with no database behind it. */
class DocumentEnginesTest {

    private static final String PROJECT = "p1";
    private static final String QUERY = "{ __typename }";
    private static Path collections;

    @BeforeAll
    static void declare() throws IOException {
        collections = Files.createTempFile("collections", ".yaml");
        Files.writeString(collections, "collections:\n  - name: orders\n    fields:\n      owner: string\n");
    }

    private static PermissionSet document(long version, BoolExp filter) {
        var select = new SelectPermission(filter, ColumnSet.ALL, null, false);
        return new PermissionSet(PROJECT, version, List.of(new TablePermissions("app.orders", "user", Optional.of(select),
                Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of());
    }

    private static PermissionProvider serving(AtomicReference<PermissionSet> held) {
        return new PermissionProvider() {
            @Override public PermissionSet permissionsFor(String projectId) { return held.get(); }
            @Override public void evict(String projectId) { /* nothing is cached */ }
        };
    }

    private static DocumentEngines engines(PermissionProvider permissions, String projectId, String collectionsFile) {
        return new DocumentEngines("mongodb", "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100", "app",
                collectionsFile, 1000, 30, projectId, permissions, "");
    }

    private static Principal user() {
        return new Principal("user", false, null, Map.of());
    }

    @Test
    void withoutAPermissionSourceItRefusesToStart() {
        String file = collections.toString();
        PermissionProvider none = new NoPermissionSource();

        assertThatThrownBy(() -> engines(null, PROJECT, file))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("permission document");
        assertThatThrownBy(() -> engines(none, PROJECT, file))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("permission document");
    }

    @Test
    void withoutAProjectOrCollectionsItRefusesToStart() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));

        PermissionProvider provider = serving(held);
        String file = collections.toString();

        assertThatThrownBy(() -> engines(provider, "", file))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("app.project-id");
        assertThatThrownBy(() -> engines(provider, PROJECT, ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("collections");
    }

    @Test
    void aDocumentWithARuleItCannotEnforceStopsTheStart() {
        var unsupported = new BoolExp.Not(new ColumnCompare("owner", ComparisonOperator.EQ, new Literal("x")));
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, unsupported));
        DocumentEngines refused = engines(serving(held), PROJECT, collections.toString());

        assertThatThrownBy(refused::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("_not");
    }

    @Test
    void aNewDocumentVersionReplacesTheEngineAndARefusedOneAnswersUnavailable() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = engines(serving(held), PROJECT, collections.toString())) {
            Principal caller = user();
            Map<String, Object> noVariables = Map.of();
            assertThat(engines.execute(PROJECT, QUERY, noVariables, caller)).containsKey("data");

            var unsupported = new BoolExp.Not(new ColumnCompare("owner", ComparisonOperator.EQ, new Literal("x")));
            held.set(document(2, unsupported));

            assertThatThrownBy(() -> engines.execute(PROJECT, QUERY, noVariables, caller))
                    .isInstanceOf(PermissionsUnavailableException.class);

            held.set(document(3, BoolExp.TRUE));
            assertThat(engines.execute(PROJECT, QUERY, noVariables, caller)).containsKey("data");
        }
    }

    @Test
    void aRequestForAnotherProjectIsRefusedNeverServedFromThisOne() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = engines(serving(held), PROJECT, collections.toString())) {
            Principal caller = user();
            Map<String, Object> noVariables = Map.of();
            assertThatThrownBy(() -> engines.execute("other", QUERY, noVariables, caller))
                    .isInstanceOf(UnknownProjectException.class);
        }
    }

    @Test
    void healthFollowsTheDatabaseTheEngineReaches() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "")) {
            CountingProvider.HEALTHY.set(true);
            assertThat(engines.healthy()).isTrue();
            CountingProvider.HEALTHY.set(false);
            assertThat(engines.healthy()).isFalse();
        } finally {
            CountingProvider.HEALTHY.set(true);
        }
    }

    @Test
    void aNewDocumentVersionRetiresTheEngineItReplaces_closingItAfterTheGracePeriod_andShutdownClosesTheLast() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        int openBefore = CountingProvider.OPEN.get();
        int builtBefore = CountingProvider.BUILT.get();
        DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "");
        engines.retireAfter(Duration.ofMillis(300));

        engines.execute(PROJECT, QUERY, Map.of(), user());
        engines.execute(PROJECT, QUERY, Map.of(), user());
        assertThat(CountingProvider.BUILT.get() - builtBefore).as("same version, one engine").isEqualTo(1);

        held.set(document(2, BoolExp.TRUE));
        engines.execute(PROJECT, QUERY, Map.of(), user());
        assertThat(CountingProvider.BUILT.get() - builtBefore).isEqualTo(2);
        assertThat(CountingProvider.OPEN.get() - openBefore)
                .as("a request still running on the replaced engine finishes on it").isEqualTo(2);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(CountingProvider.OPEN.get() - openBefore)
                .as("the replaced engine is closed once the grace period is over").isEqualTo(1));

        engines.close();
        assertThat(CountingProvider.OPEN.get() - openBefore).as("shutdown closes the last").isZero();
    }

    @Test
    void shutdown_closesAnEngineStillInItsGracePeriodToo() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        int openBefore = CountingProvider.OPEN.get();
        DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "");
        engines.retireAfter(Duration.ofHours(1));
        engines.execute(PROJECT, QUERY, Map.of(), user());
        held.set(document(2, BoolExp.TRUE));
        engines.execute(PROJECT, QUERY, Map.of(), user());

        engines.close();

        assertThat(CountingProvider.OPEN.get() - openBefore).isZero();
    }

    @Test
    void theConsoleIsToldTheCollectionsOfTheProjectItServesAndNoOthers() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "")) {
            assertThat(engines.database(PROJECT)).isEqualTo("app");
            assertThatThrownBy(() -> engines.database("other")).isInstanceOf(UnknownProjectException.class);
            assertThat(engines.serves("other")).as("another project is answered 404 by the engine, never by SQL").isTrue();
            assertThat(engines.collections(PROJECT)).extracting(DocumentCollection::name).containsExactly("orders");
            assertThatThrownBy(() -> engines.collections("other")).isInstanceOf(UnknownProjectException.class);
        }
    }

    private static DocumentRestRequest listOrders() {
        return new DocumentRestRequest(DocumentRestRequest.Method.GET, "orders", Map.of(), null, false);
    }

    @Test
    void aRestCallRunsAsTheRequestsOwnCallerOnTheEngineOfTheCurrentDocument() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "")) {
            DocumentRestResponse answer = engines.handle(PROJECT, listOrders(), new Principal("service", true, null, Map.of()));

            assertThat(answer.status()).isEqualTo(200);
            assertThat(CountingProvider.LAST_REST.get().collection()).isEqualTo("orders");
            assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isTrue();
            engines.handle(PROJECT, listOrders(), user());
            assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isFalse();
            assertThat(CountingProvider.LAST_CALLER.get().roles()).containsExactly("user");
        }
    }

    @Test
    void aRestCallForAnotherProjectIsA404AndRunsNothing() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "")) {
            CountingProvider.LAST_REST.set(null);

            DocumentRestResponse answer = engines.handle("other", listOrders(), user());

            assertThat(answer.status()).isEqualTo(404);
            assertThat(String.valueOf(answer.body())).contains("project_not_found");
            assertThat(CountingProvider.LAST_REST.get()).isNull();
        }
    }

    @Test
    void aRestCallWhilePermissionsCannotBeEnforcedIsA503AndRunsNothing() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1, BoolExp.TRUE));
        try (DocumentEngines engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                PROJECT, serving(held), "")) {
            engines.handle(PROJECT, listOrders(), user());
            CountingProvider.LAST_REST.set(null);
            PermissionProvider failing = new PermissionProvider() {
                @Override public PermissionSet permissionsFor(String projectId) {
                    throw new PermissionsUnavailableException("gone");
                }
                @Override public void evict(String projectId) { /* nothing is cached */ }
            };
            try (DocumentEngines broken = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30,
                    PROJECT, failing, "")) {
                DocumentRestResponse answer = broken.handle(PROJECT, listOrders(), user());

                assertThat(answer.status()).isEqualTo(503);
                assertThat(String.valueOf(answer.body())).contains("permissions_unavailable");
            }
            assertThat(CountingProvider.LAST_REST.get()).isNull();
        }
    }

    @Test
    void aDatabaseNameWithADot_isRefusedAtStart() {
        PermissionProvider provider = serving(new AtomicReference<>(document(1, BoolExp.TRUE)));
        String collectionsDir = collections.toString();

        assertThatThrownBy(() -> new DocumentEngines("mongodb", "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100", "a.b",
                collectionsDir, 1000, 30, PROJECT, provider, ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("a.b").hasMessageContaining("dot");
    }
}
