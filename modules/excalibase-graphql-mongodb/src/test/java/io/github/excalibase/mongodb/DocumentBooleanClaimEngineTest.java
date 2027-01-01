package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.select;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A permission on a true/false field that compares it with a session variable, against a real MongoDB: the
 * variable reads true and false as the SQL databases read it, and a value that is neither reaches no document and
 * stores none, whatever the rule does with it.
 */
class DocumentBooleanClaimEngineTest extends AbstractEngineTest {

    private static final String PAID = "paid";
    private static final String STATUS = "status";
    private static final String TOTAL = "total";
    private static final String ORDERS = "orders";
    private static final String VARIABLE = "x-excalibase-paid";
    private static final String SAME = "same";
    private static final String OTHER = "other";
    private static final String TOUCHED = "touched";
    private static final String EVERY = "total=gte.0";
    private static final String INVALID = "invalid_session_variable";
    private static final List<String> PAID_IDS = List.of(ID_1, ID_3);
    private static final List<String> UNPAID_IDS = List.of(ID_2, ID_4);
    private static final List<String> ALL_IDS = List.of(ID_1, ID_2, ID_3, ID_4, ID_5);

    @Override
    Backend backend() {
        return Backend.MONGO;
    }

    /** What a login may carry: text, or a JSON number or true/false the engine hands on as text. */
    static Stream<Object> trueValues() {
        return Stream.of("true", "1", "t", "yes", "y", "on", "TRUE", " Yes ", 1, true);
    }

    static Stream<Object> falseValues() {
        return Stream.of("false", "0", "f", "no", "n", "off", 0, false);
    }

    static Stream<Object> otherValues() {
        return Stream.of("", " ", "2", "-1", "10", "1.0", "abc", "tr", "nope", "{\"1\"}", "null", 2, 1.0);
    }

    /** The documents as the database held them when the engine started, by id. */
    private Map<String, String> seeded;

    /** {@code same}: the field equals the variable; {@code other}: it differs. Both may read, change, remove and insert. */
    private QueryEngine engine() {
        QueryEngine engine = engineWith(Map.of("permissions", WriteDocuments.document(
                role(SAME, ComparisonOperator.EQ), role(OTHER, ComparisonOperator.NEQ))));
        seeded = stored();
        return engine;
    }

    private QueryEngine engine(List<Policy> policies) {
        QueryEngine engine = engine(policies, List.of(), List.of());
        seeded = stored();
        return engine;
    }

    private TablePermissions role(String name, ComparisonOperator operator) {
        BoolExp rule = new ColumnCompare(PAID, operator, new SessionVariable(VARIABLE));
        return table(database(), name, select(rule),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of(PAID, new SessionVariable(VARIABLE))),
                update(rule, BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of()),
                new DeletePermission(rule));
    }

    /** The variable as the request carries it: numbers and true/false become their text, as in a signed-in request. */
    private static UserContext caller(String role, Object value) {
        return typedCaller(role, String.valueOf(value));
    }

    /** A caller whose variable is handed over as the value itself, not as text. */
    private static UserContext typedCaller(String role, Object value) {
        return new UserContext() {
            @Override public String userId() { return "u1"; }
            @Override public String tenantId() { return null; }
            @Override public Set<String> roles() { return Set.of(role); }
            @Override public Set<String> groupIds() { return Set.of(); }
            @Override public Object resolveVariable(String name) { return VARIABLE.equals(name) ? value : null; }
        };
    }

    private static DocumentRestResponse call(QueryEngine engine, UserContext who, Method method, String query,
                                             Object body) {
        Map<String, List<String>> params = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            int cut = query.indexOf('=');
            params.put(query.substring(0, cut), List.of(query.substring(cut + 1)));
        }
        return engine.rest(new DocumentRestRequest(method, ORDERS, params, body, false), who);
    }

    @SuppressWarnings("unchecked")
    private static List<String> readIds(QueryEngine engine, UserContext who) {
        DocumentRestResponse response = call(engine, who, Method.GET, EVERY, null);
        if (response.status() != 200) {
            return List.of();
        }
        return ((List<Map<String, Object>>) response.body()).stream().map(row -> String.valueOf(row.get("id"))).sorted().toList();
    }

    /** Every stored document by id, as the database holds it now. */
    private Map<String, String> stored() {
        Map<String, String> byId = new LinkedHashMap<>();
        try (var client = backend().client()) {
            for (Document document : client.getDatabase(database()).getCollection(ORDERS).find()) {
                byId.put(document.getObjectId("_id").toHexString(), document.toJson());
            }
        }
        return byId;
    }

    private List<String> changedIds(Map<String, String> after) {
        List<String> changed = new ArrayList<>();
        seeded.forEach((id, before) -> {
            if (!before.equals(after.get(id))) {
                changed.add(id);
            }
        });
        return changed;
    }

    private void assertUntouched() {
        assertThat(stored()).isEqualTo(seeded);
    }

    @ParameterizedTest
    @MethodSource("trueValues")
    void aTrueWordReadsTheTrueDocuments(Object value) {
        QueryEngine engine = engine();

        assertThat(readIds(engine, caller(SAME, value))).containsExactlyElementsOf(PAID_IDS);
        assertThat(readIds(engine, caller(OTHER, value))).containsExactlyElementsOf(UNPAID_IDS);
        assertUntouched();
    }

    @ParameterizedTest
    @MethodSource("falseValues")
    void aFalseWordReadsTheFalseDocuments(Object value) {
        QueryEngine engine = engine();

        assertThat(readIds(engine, caller(SAME, value))).containsExactlyElementsOf(UNPAID_IDS);
        assertThat(readIds(engine, caller(OTHER, value))).containsExactlyElementsOf(PAID_IDS);
    }

    @ParameterizedTest
    @MethodSource("trueValues")
    void aTrueWordUpdatesOnlyTheTrueDocuments(Object value) {
        QueryEngine engine = engine();

        call(engine, caller(SAME, value), Method.PATCH, EVERY, Map.of(STATUS, TOUCHED));

        Map<String, String> after = stored();
        assertThat(changedIds(after)).containsExactlyElementsOf(PAID_IDS);
        PAID_IDS.forEach(id -> assertThat(Document.parse(after.get(id)).getString(STATUS)).isEqualTo(TOUCHED));
        assertThat(after).hasSize(5);
    }

    @ParameterizedTest
    @MethodSource("trueValues")
    void aTrueWordRemovesOnlyTheTrueDocuments(Object value) {
        QueryEngine engine = engine();

        call(engine, caller(SAME, value), Method.DELETE, EVERY, null);

        Map<String, String> after = stored();
        assertThat(after.keySet()).containsExactlyInAnyOrder(ID_2, ID_4, ID_5);
        assertThat(changedIds(after)).containsExactlyElementsOf(PAID_IDS);
    }

    @ParameterizedTest
    @MethodSource("trueValues")
    void aTrueWordIsStoredAsTrueByThePreset(Object value) {
        QueryEngine engine = engine();

        var response = engine.execute("mutation { createOrders(input: {status: \"new\", total: 7}) { id } }",
                Map.of(), caller(SAME, value));

        assertThat(error(response)).isNull();
        Map<String, String> after = stored();
        assertThat(after).hasSize(6);
        assertThat(changedIds(after)).isEmpty();
        Document created = after.values().stream().map(Document::parse)
                .filter(d -> "new".equals(d.getString(STATUS))).findFirst().orElseThrow();
        assertThat(created.get(PAID)).isEqualTo(true);
    }

    @ParameterizedTest
    @MethodSource("otherValues")
    void aValueThatIsNotTrueOrFalseReachesNoDocument(Object value) {
        QueryEngine engine = engine();

        assertThat(readIds(engine, caller(SAME, value))).isEmpty();
        assertThat(readIds(engine, caller(OTHER, value))).isEmpty();
        assertUntouched();
    }

    @ParameterizedTest
    @MethodSource("otherValues")
    void aValueThatIsNotTrueOrFalseChangesAndRemovesNothing(Object value) {
        QueryEngine engine = engine();

        for (String role : List.of(SAME, OTHER)) {
            call(engine, caller(role, value), Method.PATCH, EVERY, Map.of(STATUS, TOUCHED));
            call(engine, caller(role, value), Method.DELETE, EVERY, null);
            engine.execute("mutation { updateOrders(id: \"" + ID_1 + "\", input: {status: \"touched\"}) { id } }",
                    Map.of(), caller(role, value));
            engine.execute("mutation { deleteOrders(id: \"" + ID_2 + "\") { id } }", Map.of(), caller(role, value));
        }

        assertUntouched();
    }

    @ParameterizedTest
    @MethodSource("otherValues")
    void aValueThatIsNotTrueOrFalseIsNeverStoredByThePreset(Object value) {
        QueryEngine engine = engine();

        var response = engine.execute("mutation { createOrders(input: {status: \"new\", total: 7}) { id } }",
                Map.of(), caller(SAME, value));

        assertThat(error(response)).isNotNull();
        assertUntouched();
    }

    @ParameterizedTest
    @MethodSource("otherValues")
    void aValueThatIsNotTrueOrFalseReachesNoDocumentUnderANegatedRule(Object value) {
        Rule notIn = new Rule(PAID, FieldType.BOOLEAN, RuleOperator.NOT_IN, "{{" + VARIABLE + "}}");
        Rule equal = new Rule(PAID, FieldType.BOOLEAN, RuleOperator.EQ, "{{" + VARIABLE + "}}");
        Rule any = new Rule("status", FieldType.STRING, RuleOperator.IS_NOT_NULL, null);
        QueryEngine engine = engine(List.of(
                policy("allow-not-in", PolicyEffect.ALLOW, notIn),
                policy("allow-any", PolicyEffect.ALLOW, any),
                policy("deny-equal", PolicyEffect.DENY, equal)));

        var response = engine.execute("{ orders { id } }", Map.of(), typedCaller(SAME, String.valueOf(value)));

        assertThat(rows(response, ORDERS)).isNullOrEmpty();
        assertUntouched();
    }

    @Test
    void aTrueWordUnderANegatedRuleReadsTheFalseDocuments() {
        Rule notIn = new Rule(PAID, FieldType.BOOLEAN, RuleOperator.NOT_IN, "{{" + VARIABLE + "}}");
        Rule equal = new Rule(PAID, FieldType.BOOLEAN, RuleOperator.EQ, "{{" + VARIABLE + "}}");
        Rule any = new Rule("status", FieldType.STRING, RuleOperator.IS_NOT_NULL, null);
        QueryEngine onlyNotIn = engine(List.of(policy("allow-not-in", PolicyEffect.ALLOW, notIn)));
        var notInRows = rows(onlyNotIn.execute("{ orders { id } }", Map.of(), typedCaller(SAME, "1")), ORDERS);
        QueryEngine denied = engine(List.of(policy("allow-any", PolicyEffect.ALLOW, any),
                policy("deny-equal", PolicyEffect.DENY, equal)));
        var deniedRows = rows(denied.execute("{ orders { id } }", Map.of(), typedCaller(SAME, "yes")), ORDERS);

        assertThat(notInRows).extracting(row -> row.get("id")).containsExactlyInAnyOrderElementsOf(UNPAID_IDS);
        assertThat(deniedRows).extracting(row -> row.get("id")).containsExactlyInAnyOrderElementsOf(UNPAID_IDS);
    }

    @Test
    void aNumberHandedOverAsANumberReadsAsTheSqlDatabasesReadIt() {
        QueryEngine engine = engine();

        assertThat(readIds(engine, typedCaller(SAME, 1))).containsExactlyElementsOf(PAID_IDS);
        assertThat(readIds(engine, typedCaller(SAME, 1L))).containsExactlyElementsOf(PAID_IDS);
        assertThat(readIds(engine, typedCaller(SAME, 0))).containsExactlyElementsOf(UNPAID_IDS);
        assertThat(readIds(engine, typedCaller(SAME, Boolean.TRUE))).containsExactlyElementsOf(PAID_IDS);
        assertThat(readIds(engine, typedCaller(SAME, 2))).isEmpty();
        assertThat(readIds(engine, typedCaller(OTHER, 2))).isEmpty();
        assertThat(readIds(engine, typedCaller(OTHER, 1.0))).isEmpty();
        assertUntouched();
    }

    @Test
    void aValueThatIsNotTrueOrFalseIsAnsweredAsTheSqlDatabasesAnswerIt() {
        QueryEngine engine = engine();
        UserContext who = caller(SAME, "not-a-word");

        DocumentRestResponse read = call(engine, who, Method.GET, EVERY, null);
        DocumentRestResponse changed = call(engine, who, Method.PATCH, EVERY, Map.of(STATUS, TOUCHED));
        var query = engine.execute("{ orders { id } }", Map.of(), who);
        var created = engine.execute("mutation { createOrders(input: {status: \"new\", total: 7}) { id } }", Map.of(), who);

        for (DocumentRestResponse response : List.of(read, changed)) {
            assertThat(response.status()).isEqualTo(400);
            assertThat(response.body()).isInstanceOfSatisfying(Map.class, body -> {
                assertThat(body).containsEntry("code", INVALID);
                assertThat(body.toString()).contains(VARIABLE).doesNotContain("not-a-word");
            });
        }
        for (Map<String, Object> response : List.of(query, created)) {
            assertThat(String.valueOf(response.get("errors"))).contains(INVALID).contains(VARIABLE).doesNotContain("not-a-word");
        }
        assertUntouched();
    }

    private static Policy policy(String name, PolicyEffect effect, Rule rule) {
        return new Policy(name, name, ORDERS, effect, Set.of(Operation.SELECT), LogicOperator.AND, 0, true,
                List.of(rule), List.of(io.github.excalibase.rls.Assignment.all()));
    }
}
