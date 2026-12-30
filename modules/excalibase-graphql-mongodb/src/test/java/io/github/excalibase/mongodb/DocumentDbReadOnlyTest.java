package io.github.excalibase.mongodb;

import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A DocumentDB that takes no writes, as with a full disk (EXC-1046). Its gateway answers MongoDB's NotWritablePrimary,
 * which a change of primary answers too, so the engine says only what is true of both: not now, try again.
 */
class DocumentDbReadOnlyTest extends AbstractEngineTest {

    private static final Backend SERVER = Backend.ownDocumentDb();
    private static final String ORDERS = "orders";
    private static final String CODE = "database_not_writable";

    @Override
    Backend backend() {
        return SERVER;
    }

    @AfterEach
    void writable() {
        SERVER.readOnly(false);
    }

    private static UserContext service() {
        return WriteDocuments.caller("service", null, true);
    }

    private QueryEngine readOnlyEngine() {
        QueryEngine engine = engineWith(Map.of("openCollections", List.of(ORDERS)));
        SERVER.readOnly(true);
        return engine;
    }

    private static DocumentRestResponse call(QueryEngine engine, Method method, Map<String, List<String>> params, Object body) {
        return engine.rest(new DocumentRestRequest(method, ORDERS, params, body, true), service());
    }

    private static void assertNotWritable(DocumentRestResponse response) {
        assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(503);
        assertThat(response.retryAfterSeconds()).isPositive();
        assertThat(response.body()).isInstanceOfSatisfying(Map.class, body -> {
            assertThat(body).containsEntry("code", CODE);
            assertThat(String.valueOf(body.get("message"))).contains("not accepting writes");
        });
    }

    @Test
    void everyRestWriteIsA503ThatSaysTryAgain() {
        QueryEngine engine = readOnlyEngine();
        Map<String, List<String>> byId = Map.of("id", List.of("eq." + ID_1));
        Map<String, List<String>> byFilter = Map.of("status", List.of("eq.open"));
        Map<String, Object> change = Map.of("total", 7);

        assertNotWritable(call(engine, Method.POST, Map.of(), Map.of("total", 1)));
        assertNotWritable(call(engine, Method.POST, Map.of(), List.of(Map.of("total", 1), Map.of("total", 2))));
        assertNotWritable(call(engine, Method.PATCH, byId, change));
        assertNotWritable(call(engine, Method.PATCH, byFilter, change));
        assertNotWritable(call(engine, Method.DELETE, byId, null));
        assertNotWritable(call(engine, Method.DELETE, byFilter, null));
        assertThat(call(engine, Method.GET, Map.of(), null).status()).isEqualTo(200);
    }

    @Test
    void aWriteWithAPreferenceItCannotKeepIsRefusedWithoutDocumentDbBeingWritten() {
        QueryEngine engine = readOnlyEngine();
        Map<String, List<String>> byId = Map.of("id", List.of("eq." + ID_1));
        Map<String, List<String>> byFilter = Map.of("status", List.of("eq.open"));
        for (var request : List.of(
                new DocumentRestRequest(Method.POST, ORDERS, Map.of(), Map.of("total", 1), true, "tx=rollback"),
                new DocumentRestRequest(Method.PATCH, ORDERS, byId, Map.of("total", 7), true, "max-affected"),
                new DocumentRestRequest(Method.DELETE, ORDERS, byFilter, null, true, "tx=rollback"))) {
            DocumentRestResponse response = engine.rest(request, service());

            assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(400);
            assertThat(String.valueOf(response.body())).contains("not supported on a document database");
        }
    }

    @Test
    void everyGraphqlMutationCarriesTheCodeAndAQueryIsAnswered() {
        QueryEngine engine = readOnlyEngine();
        for (String mutation : List.of("createOrders(input: {total: 1}) { id }",
                "updateOrders(id: \"" + ID_1 + "\", input: {total: 7}) { id }", "deleteOrders(id: \"" + ID_1 + "\") { id }")) {
            Map<String, Object> response = engine.execute("mutation { " + mutation + " }", Map.of(), service());

            assertThat(String.valueOf(response.get("errors"))).contains("code=" + CODE).contains("not accepting writes");
        }
        assertThat(rows(engine.execute("{ orders { id } }", Map.of(), service()), ORDERS)).isNotEmpty();
    }

    @Test
    void writesAreAnsweredAgainOnceTheDatabaseTakesThem() {
        QueryEngine engine = readOnlyEngine();
        SERVER.readOnly(false);

        assertThat(call(engine, Method.POST, Map.of(), Map.of("total", 1)).status()).isEqualTo(201);
    }
}
