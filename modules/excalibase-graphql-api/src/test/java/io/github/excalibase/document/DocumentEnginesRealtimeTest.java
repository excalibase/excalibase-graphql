package io.github.excalibase.document;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Realtime on a document database: the subscription's rule comes from the engine of the document now served. */
class DocumentEnginesRealtimeTest {

    private static final String PROJECT = "p1";
    private static final String ORDERS = "orders";
    private static Path collections;

    @BeforeAll
    static void declare() throws IOException {
        collections = Files.createTempFile("collections", ".yaml");
        Files.writeString(collections, "collections:\n  - name: orders\n    fields:\n      owner: string\n");
    }

    private static PermissionSet document(long version) {
        var select = new SelectPermission(BoolExp.TRUE, ColumnSet.ALL, null, false);
        return new PermissionSet(PROJECT, version, List.of(new TablePermissions("app.orders", "user", Optional.of(select),
                Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of());
    }

    private static PermissionProvider serving(AtomicReference<PermissionSet> held) {
        return new PermissionProvider() {
            @Override public PermissionSet permissionsFor(String projectId) { return held.get(); }
            @Override public void evict(String projectId) { /* nothing is cached */ }
        };
    }

    private static DocumentEngines engines(AtomicReference<PermissionSet> held, String database) {
        return new DocumentEngines("mongodb", "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100", database,
                collections.toString(), 1000, 30, PROJECT, serving(held), "");
    }

    private static Principal user() {
        return new Principal("user", false, null, Map.of());
    }

    @Test
    void aRoleThatMayReadTheCollectionIsGivenItsChangesUnderTheDocumentVersion() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(4));
        try (DocumentEngines engines = engines(held, "app")) {
            Optional<DocumentEngines.Changes> changes = engines.changes(PROJECT, ORDERS, user());

            assertThat(changes).isPresent();
            assertThat(changes.get().permissionsVersion()).isEqualTo(4);
            assertThat(changes.get().sinkKey()).isEqualTo("app.orders");
        }
    }

    @Test
    void aRoleTheDocumentGivesNothingAndAnUnknownCollectionHaveNoChanges() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1));
        try (DocumentEngines engines = engines(held, "app")) {
            assertThat(engines.changes(PROJECT, ORDERS, Principal.anonymous())).isEmpty();
            assertThat(engines.changes(PROJECT, "customers", user())).isEmpty();
            assertThat(engines.changes(PROJECT, "Orders", user())).as("names are exact").isEmpty();
        }
    }

    @Test
    void aSubscriptionForAnotherProjectIsRefusedNeverServedFromThisOne() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1));
        try (DocumentEngines engines = engines(held, "app")) {
            assertThat(engines.changes("other", ORDERS, user())).isEmpty();
            assertThat(engines.changes(null, ORDERS, user())).isEmpty();
        }
    }

    @Test
    void aDatabaseNamedLikeAReservedSchemaIsRefusedAtStart() {
        AtomicReference<PermissionSet> held = new AtomicReference<>(document(1));
        PermissionProvider provider = serving(held);
        String file = collections.toString();

        assertThatThrownBy(() -> engines(held, "auth")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reserved");
        assertThatThrownBy(() -> new DocumentEngines("mongodb", "mongodb://127.0.0.1:1", "billing", file, 1000, 30, PROJECT,
                provider, "billing")).isInstanceOf(IllegalStateException.class).hasMessageContaining("reserved");
    }

    private static boolean sent(DocumentEngines engines, Object claim) {
        JwtClaims claims = new JwtClaims("u-1", PROJECT, null, null, "", "user", null, "authenticated", 0L,
                Map.of("team", claim), null);
        return engines.changes(PROJECT, ORDERS, new Principal("user", false, claims, Map.of())).orElseThrow()
                .filter().render("INSERT", Map.of("_id", "1", "owner", "b"), null).isPresent();
    }

    @Test
    void aLoginValueOfAnotherShapeIsSentNoChange() {
        BoolExp others = new BoolExp.ColumnCompare("owner", ComparisonOperator.NEQ, new SessionVariable("x-excalibase-team"));
        var select = new SelectPermission(others, ColumnSet.ALL, null, false);
        var held = new AtomicReference<>(new PermissionSet(PROJECT, 1, List.of(new TablePermissions("app.orders", "user",
                Optional.of(select), Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of()));
        try (DocumentEngines engines = engines(held, "app")) {
            assertThat(sent(engines, "a")).as("one value, as before").isTrue();
            for (Object value : List.of(Map.of("a", 1), List.of("a", "x"), List.of())) {
                assertThat(sent(engines, value)).as("with %s", value).isFalse();
            }
        }
    }
}
