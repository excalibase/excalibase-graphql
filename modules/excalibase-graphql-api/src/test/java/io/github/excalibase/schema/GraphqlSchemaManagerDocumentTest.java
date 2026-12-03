package io.github.excalibase.schema;

import io.github.excalibase.document.CountingProvider;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.security.Principal;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A document database has no SQL schema, and deciding that must cost nothing on the requests of every database. */
class GraphqlSchemaManagerDocumentTest {

    private static GraphqlSchemaManager manager() {
        return new GraphqlSchemaManager(null, 30, CountingProvider.TYPE, GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30,
                "", null, null, null, true, false);
    }

    @Test
    void whetherTheDatabaseIsADocumentDatabaseIsDecidedOnceNotOnEveryRequest() {
        GraphqlSchemaManager manager = manager();
        int scansBefore = CountingProvider.INSTANTIATED.get();

        for (int request = 0; request < 50; request++) {
            assertThat(manager.documentMode()).isTrue();
            assertThat(manager.planFor(new Principal("user", false, null, Map.of()), null)).isNull();
        }

        assertThat(CountingProvider.INSTANTIATED.get()).isEqualTo(scansBefore);
    }

    @Test
    void realtimeIsNotServedForADocumentDatabaseWithNoEngine() {
        GraphqlSchemaManager manager = manager();
        Principal user = new Principal("user", false, null, Map.of());

        assertThatThrownBy(() -> manager.realtime(null, "p1", user, "orders"))
                .isInstanceOf(SurfaceNotServedException.class);
    }

    @Test
    void aRealMongoDbServerHasNoChangeSourceSoItsRealtimeIsRefusedByName() throws IOException {
        GraphqlSchemaManager manager = new GraphqlSchemaManager(null, 30, "mongodb", GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH,
                30, "", null, null, null, true, false);
        Principal user = new Principal("user", false, null, Map.of());
        try (DocumentEngines engines = documentEngines("mongodb")) {
            manager.serveDocuments(engines);

            assertThatThrownBy(() -> manager.realtime(null, "p1", user, "orderItems"))
                    .isInstanceOf(SurfaceNotServedException.class).hasMessageContaining("mongodb");
        }
    }

    private static DocumentEngines documentEngines(String type) throws IOException {
        Path collections = Files.createTempFile("collections", ".yaml");
        Files.writeString(collections, "collections:\n  - name: orderItems\n    fields:\n      sku: string\n");
        var select = new SelectPermission(BoolExp.TRUE, ColumnSet.ALL, null, false);
        PermissionSet document = new PermissionSet("p1", 7, List.of(new TablePermissions("app.orderItems", "user",
                Optional.of(select), Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of());
        PermissionProvider permissions = new PermissionProvider() {
            @Override public PermissionSet permissionsFor(String projectId) { return document; }
            @Override public void evict(String projectId) { /* nothing is cached */ }
        };
        return new DocumentEngines(type, "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100", "app",
                collections.toString(), 1000, 30, "p1", permissions, "");
    }

    @Test
    void aSubscriptionIsJudgedByTheDocumentEngineOfTheProjectItNames() throws IOException {
        GraphqlSchemaManager manager = new GraphqlSchemaManager(null, 30, "documentdb",
                GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, null, true, false);
        Principal user = new Principal("user", false, null, Map.of());
        try (DocumentEngines engines = documentEngines("documentdb")) {
            manager.serveDocuments(engines);

            AccessPlans.RealtimeAccess access = manager.realtime(null, "p1", user, "orderItems").orElseThrow();

            assertThat(access.table()).isEqualTo("app.orderItems");
            assertThat(access.permissionsVersion()).isEqualTo(7);
            assertThat(access.view().getTableNames()).isEmpty();
            assertThat(manager.realtime(null, "p1", user, "app.orderItems")).as("database.collection").isPresent();
            assertThat(manager.realtime(null, "p1", user, "order_items")).as("never snake_cased").isEmpty();
            assertThat(manager.realtime(null, "other", user, "orderItems")).as("another project").isEmpty();
            assertThat(manager.realtime(null, "p1", user, "public.orderItems")).as("another database").isEmpty();
            assertThat(manager.realtime(null, "p1", Principal.anonymous(), "orderItems")).as("no select").isEmpty();
            assertThat(manager.documentMode()).isTrue();
        }
    }
}
