package io.github.excalibase.mongodb;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.FieldType;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.Rule;
import io.github.excalibase.rls.RuleOperator;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A policy written in the rule model whose value on a true/false field is not a true/false word, against a real
 * MongoDB: the engine starts and names the policy in a warning, the action that policy guards reaches no document for
 * the callers it applies to, whether it allows or denies, negates or lists, and everything else keeps working.
 */
class DocumentTrueFalseRuleValueEngineTest {

    private static final Backend BACKEND = Backend.MONGO;
    private static final String DATABASE = "t_documenttruefalserulevalueenginetest";
    private static final String ORDERS = "orders";
    private static final String ITEMS = "items";
    private static final String PAID = "paid";
    private static final String STATUS = "status";
    private static final String HELD = "held";
    private static final String FINE = "fine";
    private static final String TOUCHED = "touched";
    private static final String EVERY = "total=gte.0";
    private static final String WORD = "maybe";
    private static final String BAD_POLICY = "orders-held";

    /** The ways a rule can carry the value: allowed or denied, plain, negated or in a list. */
    enum Shape {
        ALLOW_EQUAL(PolicyEffect.ALLOW, RuleOperator.EQ, WORD),
        ALLOW_NOT_EQUAL(PolicyEffect.ALLOW, RuleOperator.NEQ, WORD),
        ALLOW_IN_LIST(PolicyEffect.ALLOW, RuleOperator.IN, "false," + WORD),
        ALLOW_NOT_IN_LIST(PolicyEffect.ALLOW, RuleOperator.NOT_IN, "true," + WORD),
        DENY_EQUAL(PolicyEffect.DENY, RuleOperator.EQ, WORD),
        DENY_NOT_EQUAL(PolicyEffect.DENY, RuleOperator.NEQ, WORD),
        DENY_NOT_IN_LIST(PolicyEffect.DENY, RuleOperator.NOT_IN, "true," + WORD);

        final PolicyEffect effect;
        final RuleOperator operator;
        final String value;

        Shape(PolicyEffect effect, RuleOperator operator, String value) {
            this.effect = effect;
            this.operator = operator;
            this.value = value;
        }
    }

    private MongoQueryEngine engine;
    private final ListAppender<ILoggingEvent> warnings = new ListAppender<>();

    @AfterEach
    void close() {
        ((Logger) LoggerFactory.getLogger(RowSecurity.class)).detachAppender(warnings);
        if (engine != null) {
            engine.close();
        }
    }

    private static CollectionDef items() {
        return new CollectionDef(ITEMS, FieldKind.OBJECT_ID, new LinkedHashMap<>(Map.of("name", FieldKind.STRING)));
    }

    private static Policy policy(String name, String resource, PolicyEffect effect, String role, Rule rule) {
        return new Policy(name, name, resource, effect, Operation.ALL, LogicOperator.AND, 0, true, List.of(rule),
                List.of(Assignment.role(role)));
    }

    /**
     * Role {@code held} may read, change and remove orders that have a status, under the policy being tried; role
     * {@code fine} may do the same to paid orders. Both may read every item.
     */
    private QueryEngine engine(Shape shape) {
        return engine(shape, List.of());
    }

    private QueryEngine engine(Shape shape, List<Policy> checks) {
        BACKEND.seed(DATABASE, ORDERS, AbstractEngineTest.orders());
        BACKEND.seed(DATABASE, ITEMS, List.of(new Document("_id", new ObjectId()).append("name", "a"),
                new Document("_id", new ObjectId()).append("name", "b")));
        Rule anyStatus = new Rule(STATUS, FieldType.STRING, RuleOperator.IS_NOT_NULL, null);
        List<Policy> policies = new ArrayList<>(List.of(
                policy("orders-held-base", ORDERS, PolicyEffect.ALLOW, HELD, anyStatus),
                policy(BAD_POLICY, ORDERS, shape.effect, HELD, new Rule(PAID, FieldType.BOOLEAN, shape.operator, shape.value)),
                policy("orders-fine", ORDERS, PolicyEffect.ALLOW, FINE, new Rule(PAID, FieldType.BOOLEAN, RuleOperator.EQ, "true"))));
        for (String role : List.of(HELD, FINE)) {
            policies.add(policy("items-" + role, ITEMS, PolicyEffect.ALLOW, role,
                    new Rule("name", FieldType.STRING, RuleOperator.IS_NOT_NULL, null)));
        }
        List<WriteGrant> grants = new ArrayList<>();
        for (String role : List.of(HELD, FINE)) {
            grants.add(new WriteGrant(ORDERS, role, Operation.UPDATE, Set.of(STATUS), Map.of()));
            grants.add(new WriteGrant(ORDERS, role, Operation.DELETE, Set.of(), Map.of()));
            grants.add(new WriteGrant(ORDERS, role, Operation.INSERT, Set.of(STATUS, "total"), Map.of()));
        }
        Catalog catalog = Catalog.of(Fixtures.orders(), items());
        warnings.start();
        ((Logger) LoggerFactory.getLogger(RowSecurity.class)).addAppender(warnings);
        engine = new MongoQueryEngine(catalog, new RowSecurity(catalog, policies), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, new WriteRules(grants, checks, checks)),
                new DriverPipelineRunner(BACKEND.uri(), DATABASE, 10_000, BACKEND.sslContext()),
                MongoCapabilities.STANDARD, new MongoQueryEngine.Limits(30, 100));
        return engine;
    }

    private static UserContext caller(String role) {
        return WriteDocuments.caller(role, "u1");
    }

    private static DocumentRestResponse call(QueryEngine engine, String role, String collection, Method method, Object body) {
        return engine.rest(new DocumentRestRequest(method, collection, Map.of("total", List.of("gte.0")), body, false),
                caller(role));
    }

    @SuppressWarnings("unchecked")
    private static List<String> ids(QueryEngine engine, String role, String collection) {
        var params = collection.equals(ORDERS) ? Map.of("total", List.of("gte.0")) : Map.<String, List<String>>of();
        DocumentRestResponse response = engine.rest(new DocumentRestRequest(Method.GET, collection, params, null, false),
                caller(role));
        assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(200);
        return ((List<Map<String, Object>>) response.body()).stream().map(row -> String.valueOf(row.get("id"))).sorted().toList();
    }

    private static Map<String, String> stored() {
        Map<String, String> byId = new LinkedHashMap<>();
        try (var client = BACKEND.client()) {
            for (Document document : client.getDatabase(DATABASE).getCollection(ORDERS).find()) {
                byId.put(document.getObjectId("_id").toHexString(), document.toJson());
            }
        }
        return byId;
    }

    @ParameterizedTest
    @EnumSource(Shape.class)
    void theEngineStartsAndNamesThePolicyWithoutTheValue(Shape shape) {
        engine(shape);

        assertThat(warnings.list).filteredOn(event -> event.getLevel() == Level.WARN).singleElement()
                .satisfies(event -> {
                    assertThat(event.getFormattedMessage()).contains(BAD_POLICY).contains(PAID);
                    assertThat(event.getFormattedMessage()).doesNotContain(WORD);
                });
    }

    @ParameterizedTest
    @EnumSource(Shape.class)
    void theGuardedReadReturnsNoDocument(Shape shape) {
        QueryEngine engine = engine(shape);

        assertThat(ids(engine, HELD, ORDERS)).isEmpty();
        @SuppressWarnings("unchecked")
        var graphql = (Map<String, Object>) engine.execute("{ orders { id } }", Map.of(), caller(HELD)).get("data");
        assertThat((List<?>) graphql.get(ORDERS)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Shape.class)
    void theGuardedUpdateAndDeleteTouchNoDocument(Shape shape) {
        QueryEngine engine = engine(shape);
        Map<String, String> before = stored();

        call(engine, HELD, ORDERS, Method.PATCH, Map.of(STATUS, TOUCHED));
        call(engine, HELD, ORDERS, Method.DELETE, null);
        engine.execute("mutation { updateOrders(id: \"" + AbstractEngineTest.ID_1 + "\", input: {status: \"touched\"}) { id } }",
                Map.of(), caller(HELD));
        engine.execute("mutation { deleteOrders(id: \"" + AbstractEngineTest.ID_2 + "\") { id } }", Map.of(), caller(HELD));

        assertThat(stored()).isEqualTo(before);
    }

    @org.junit.jupiter.api.Test
    void aWriteCheckWithSuchAValueStoresNothing() {
        Policy check = policy("orders-held-check", ORDERS, PolicyEffect.ALLOW, HELD,
                new Rule(PAID, FieldType.BOOLEAN, RuleOperator.EQ, WORD));
        QueryEngine engine = engine(Shape.ALLOW_EQUAL, List.of(check));
        Map<String, String> before = stored();

        var inserted = engine.execute("mutation { createOrders(input: {status: \"new\", total: 7}) { id } }", Map.of(),
                caller(HELD));

        assertThat(inserted.get("errors")).isNotNull();
        assertThat(stored()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(Shape.class)
    void otherCollectionsAndOtherPoliciesKeepWorking(Shape shape) {
        QueryEngine engine = engine(shape);
        Map<String, String> before = stored();

        assertThat(ids(engine, HELD, ITEMS)).hasSize(2);
        assertThat(ids(engine, FINE, ITEMS)).hasSize(2);
        assertThat(ids(engine, FINE, ORDERS)).containsExactly(AbstractEngineTest.ID_1, AbstractEngineTest.ID_3);
        call(engine, FINE, ORDERS, Method.PATCH, Map.of(STATUS, TOUCHED));
        call(engine, FINE, ORDERS, Method.DELETE, null);

        Map<String, String> after = stored();
        assertThat(after.keySet()).containsExactlyInAnyOrder(AbstractEngineTest.ID_2, AbstractEngineTest.ID_4,
                AbstractEngineTest.ID_5);
        after.forEach((id, json) -> assertThat(json).isEqualTo(before.get(id)));
    }
}
