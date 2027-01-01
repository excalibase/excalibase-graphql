package io.github.excalibase.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionSetParser;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import io.github.excalibase.spi.SqlEngineFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A request held open across "the tables of this project changed" must not put the old tables back. */
class GraphqlSchemaManagerEvictionRaceTest {

    private static final String ORDERS = "public.orders";

    private static final class Held implements PermissionProvider {
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public PermissionSet permissionsFor(String projectId) {
            hold();
            try {
                return PermissionSetParser.parse(new ObjectMapper().readTree("{\"projectId\":\"" + projectId
                        + "\",\"version\":1,\"tables\":[{\"table\":\"public.orders\",\"role\":\"user\",\"select\":"
                        + "{\"filter\":{},\"columns\":\"*\"}}],\"functions\":[],\"functionPermissions\":[]}"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        void hold() {
            if (Thread.currentThread().getName().equals("held")) {
                inside.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        @Override
        public void evict(String projectId) {
            // nothing cached
        }
    }

    private static final class Manager extends GraphqlSchemaManager {
        volatile List<String> columns = List.of("id");
        int reflected;

        Manager(PermissionProvider provider, boolean jwt) {
            super(null, 30, "postgres", DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, provider, jwt);
        }

        Held holdBuild;

        @Override
        EngineState assemble(Reflection reflection, io.github.excalibase.access.AccessPlan plan, long version) {
            if (holdBuild != null) {
                holdBuild.hold();
            }
            return super.assemble(reflection, plan, version);
        }

        @Override
        Reflection reflect(String orgSlug, String projectId) {
            reflected++;
            SchemaInfo schema = new SchemaInfo();
            schema.setTableSchema(ORDERS, "public");
            columns.forEach(column -> schema.addColumn(ORDERS, column, "integer"));
            return new Reflection(schema, "public", "postgres", SqlEngineFactory.create("postgres"), null,
                    (sql, params) -> false);
        }
    }

    private static Principal as(String role) {
        boolean service = role.equals(Principal.SERVICE);
        return new Principal(role, service, new JwtClaims("u", "proj-1", "acme", "demo", "", role, "x", null, 0L,
                Map.of(), Set.of(role)), Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "service"})
    void requestHeldAcrossAnEviction_oldTablesAreNotServedAgain(String role) throws Exception {
        race(role, false, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "service"})
    void requestHeldAcrossAnEvictionOfAllProjects_oldTablesAreNotServedAgain(String role) throws Exception {
        race(role, true, true);
    }

    @Test
    void withoutPermissions_requestHeldWhileBuilding_oldTablesAreNotServedAgain() throws Exception {
        race("anyone", false, false);
    }

    private static void race(String role, boolean all, boolean sourced) throws Exception {
        Held held = new Held();
        Manager manager = new Manager(sourced ? held : null, sourced);
        manager.holdBuild = sourced ? null : held;
        CompletableFuture<Void> done = new CompletableFuture<>();
        new Thread(() -> {
            try {
                manager.resolveEngineState("acme", "proj-1", as(role));
                done.complete(null);
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        }, "held").start();
        assertThat(held.inside.await(10, TimeUnit.SECONDS)).isTrue();
        manager.columns = List.of("id", "added");
        if (all) {
            manager.evictAll();
        } else {
            manager.evict("proj-1");
        }
        held.release.countDown();
        done.get(10, TimeUnit.SECONDS);

        for (int i = 0; i < 3; i++) {
            assertThat(manager.resolveEngineState("acme", "proj-1", as(role)).compiler().schemaInfo().getColumns(ORDERS))
                    .contains("added");
        }
        assertThat(manager.reflected).isEqualTo(2);
    }

    @Test
    void quietProject_isBuiltOnce() {
        Manager manager = new Manager(new Held(), true);
        assertThat(manager.resolveEngineState("acme", "proj-1", as("user")))
                .isSameAs(manager.resolveEngineState("acme", "proj-1", as("user")));
        assertThat(manager.reflected).isEqualTo(1);
    }
}
