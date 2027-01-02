package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.select;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A permission that compares one value with a login value that is an object or a list reaches no document, to read,
 * change or remove it, and stores none.
 */
class DocumentClaimShapeEngineTest extends AbstractEngineTest {

    private static final String ORDERS = "orders";
    private static final String STATUS = "status";
    private static final String TOTAL = "total";
    private static final String VARIABLE = "x-excalibase-team";
    private static final String ROLE = "member";
    private static final String EVERY = "total=gte.0";

    @Override
    Backend backend() {
        return Backend.MONGO;
    }

    private QueryEngine engine(String field, ComparisonOperator operator) {
        BoolExp rule = new ColumnCompare(field, operator, new SessionVariable(VARIABLE));
        TablePermissions permissions = table(database(), ROLE, select(rule),
                insert(rule, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of()),
                update(rule, rule, ColumnSet.of(List.of(STATUS)), Map.of()), new DeletePermission(rule));
        return engineWith(Map.of("permissions", WriteDocuments.document(permissions)));
    }

    private static UserContext holding(Object value) {
        return new UserContext() {
            @Override
            public String userId() {
                return "u1";
            }

            @Override
            public String tenantId() {
                return null;
            }

            @Override
            public Set<String> roles() {
                return Set.of(ROLE);
            }

            @Override
            public Set<String> groupIds() {
                return Set.of();
            }

            @Override
            public Object resolveVariable(String name) {
                return VARIABLE.equals(name) ? value : null;
            }
        };
    }

    private static DocumentRestResponse call(QueryEngine engine, UserContext caller, Method method, String query,
                                             Object body) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            int cut = query.indexOf('=');
            parameters.put(query.substring(0, cut), List.of(query.substring(cut + 1)));
        }
        return engine.rest(new DocumentRestRequest(method, ORDERS, parameters, body, false), caller);
    }

    private static int readCount(QueryEngine engine, UserContext caller) {
        DocumentRestResponse response = call(engine, caller, Method.GET, EVERY, null);
        return response.status() == 200 ? ((List<?>) response.body()).size() : 0;
    }

    private List<String> stored() {
        try (var client = backend().client()) {
            return client.getDatabase(database()).getCollection(ORDERS).find().map(Document::toJson)
                    .into(new java.util.ArrayList<>()).stream().sorted().toList();
        }
    }

    @Test
    void aWrongShapeReachesNoDocument() {
        for (String field : List.of(STATUS, TOTAL)) {
            for (ComparisonOperator operator : List.of(ComparisonOperator.EQ, ComparisonOperator.NEQ,
                    ComparisonOperator.GT)) {
                assertClosed(field, operator);
            }
        }
        assertClosed(STATUS, ComparisonOperator.NLIKE);
    }

    private void assertClosed(String field, ComparisonOperator operator) {
        QueryEngine engine = engine(field, operator);
        List<String> before = stored();
        for (Object value : List.of(Map.of("a", 1), Map.of(), List.of("a", "b"), List.of())) {
            UserContext caller = holding(value);
            assertThat(readCount(engine, caller)).as("%s %s %s", field, operator, value).isZero();
            engine.execute("mutation { createOrders(input: {status: \"new\", total: 7}) { id } }", Map.of(), caller);
            call(engine, caller, Method.PATCH, EVERY, Map.of(STATUS, "touched"));
            call(engine, caller, Method.DELETE, EVERY, null);
            assertThat(stored()).as("%s %s %s", field, operator, value).isEqualTo(before);
        }
    }

    @Test
    void aRightValueStillReaches() {
        assertThat(readCount(engine(STATUS, ComparisonOperator.EQ), holding("open"))).isEqualTo(2);
        assertThat(readCount(engine(STATUS, ComparisonOperator.NEQ), holding("open"))).isEqualTo(2);
    }

    @Test
    void aPresetStoresAListAsItsText() {
        TablePermissions permissions = table(database(), ROLE, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(TOTAL)), Map.of(STATUS, new SessionVariable(VARIABLE))),
                null, null);
        QueryEngine engine = engineWith(Map.of("permissions", WriteDocuments.document(permissions)));

        engine.execute("mutation { createOrders(input: {total: 77}) { id } }", Map.of(), holding(List.of("a", "b")));

        try (var client = backend().client()) {
            assertThat(client.getDatabase(database()).getCollection(ORDERS).find(new Document(TOTAL, 77)).first())
                    .isNotNull().extracting(document -> document.get(STATUS)).isEqualTo("{\"a\",\"b\"}");
        }
    }
}
