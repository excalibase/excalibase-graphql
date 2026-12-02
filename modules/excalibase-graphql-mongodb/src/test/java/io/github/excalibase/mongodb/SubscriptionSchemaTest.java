package io.github.excalibase.mongodb;

import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.RuleOperator;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.mongodb.Fixtures.caller;
import static io.github.excalibase.mongodb.Fixtures.rule;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Introspection and codegen show a {@code <collection>Changes} subscription for each collection the caller may read. */
class SubscriptionSchemaTest {

    private static final String SUBSCRIPTIONS = "{ __schema { subscriptionType { fields { name } } } }";
    private static final String CHANGE_EVENT = "{ __type(name: \"ChangeEvent\") { fields { name } } }";

    private static Catalog twoCollections() {
        Map<String, FieldKind> items = new LinkedHashMap<>();
        items.put("sku", FieldKind.STRING);
        return Catalog.of(Fixtures.orders(), new CollectionDef("orderItems", FieldKind.OBJECT_ID, items));
    }

    private static MongoQueryEngine engine(Catalog catalog, List<Policy> policies) {
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, policies), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), new FakeRunner(), MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(30, 100));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(MongoQueryEngine engine, String query) {
        Map<String, Object> result = engine.execute(query, Map.of(), caller("alice"));
        assertThat(result).doesNotContainKey("errors");
        return (Map<String, Object>) result.get("data");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> subscriptionFields(MongoQueryEngine engine) {
        Map<String, Object> schema = (Map<String, Object>) data(engine, SUBSCRIPTIONS).get("__schema");
        Map<String, Object> type = (Map<String, Object>) schema.get("subscriptionType");
        return type == null ? List.of() : (List<Map<String, Object>>) type.get("fields");
    }

    @Test
    void everyReadableCollectionHasAChangesSubscriptionUnderItsOwnName() {
        MongoQueryEngine engine = engine(twoCollections(), List.of());

        assertThat(subscriptionFields(engine)).extracting(field -> field.get("name"))
                .containsExactly("ordersChanges", "orderItemsChanges");
        assertThat(data(engine, CHANGE_EVENT).get("__type")).isEqualTo(Map.of("fields", List.of(Map.of("name", "operation"),
                Map.of("name", "table"), Map.of("name", "data"), Map.of("name", "timestamp"))));
    }

    @Test
    void aCollectionTheCallerCannotReadHasNoSubscription() {
        Policy admins = new Policy("p", "p", "orders", PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND, 0, true,
                List.of(rule("status", RuleOperator.EQ, "open")), List.of(Assignment.role("admin")));

        assertThat(subscriptionFields(engine(twoCollections(), List.of(admins))))
                .extracting(field -> field.get("name")).containsExactly("orderItemsChanges");
    }

    @Test
    void aSubscriptionAskedOverHttpIsRefusedAndPointedAtTheWebsocket() {
        Map<String, Object> result = engine(twoCollections(), List.of())
                .execute("subscription { ordersChanges { operation } }", Map.of(), caller("alice"));

        assertThat(String.valueOf(result.get("errors"))).contains("websocket");
    }

    @Test
    void aCollectionNamedLikeTheChangeTypeIsRefused() {
        Catalog clash = Catalog.of(new CollectionDef("changeEvent", FieldKind.OBJECT_ID, Map.of()));

        assertThatThrownBy(() -> engine(clash, List.of())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changeEvent");
    }
}
