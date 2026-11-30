package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.mongodb.client.model.Filters.eq;
import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.ownedByCaller;
import static io.github.excalibase.mongodb.WriteDocuments.select;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;

/** Writes against a real database: the permission document decides which documents a role may create, change or remove. */
class DocumentWritesEngineTest extends AbstractEngineTest {

    private static final String USER = "user";
    private static final String STATUS = "status";
    private static final String OWNER = "owner";
    private static final String ERRORS = "errors";
    private static final String SHIPPED = "shipped";
    private static final String TOTAL = "total";
    private static final String ORDERS = "orders";
    private static final String CLOSED = "closed";
    private static final String CREATE_ORDERS = "createOrders";
    private static final String UPDATE_ORDERS = "updateOrders";
    private static final String DELETE_ORDERS = "deleteOrders";
    private static final String DELETE_PREFIX = "mutation { deleteOrders(id: \"";

    @Override
    Backend backend() {
        return Backend.MONGO;
    }

    private QueryEngine engineForUsers() {
        var permissions = WriteDocuments.document(table(database(), USER, select(ownedByCaller()),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)),
                        Map.of(OWNER, new SessionVariable(WriteDocuments.USER_ID_VARIABLE))),
                update(ownedByCaller(), new ColumnCompare(STATUS, ComparisonOperator.NEQ, new Literal(SHIPPED)),
                        ColumnSet.of(List.of(STATUS, TOTAL, "paid")), Map.of()),
                new DeletePermission(ownedByCaller())));
        return engineWith(Map.of("permissions", permissions));
    }

    private static UserContext user(String id) {
        return WriteDocuments.caller(USER, id);
    }

    private static UserContext service() {
        return WriteDocuments.caller("service", null, true);
    }

    private Document stored(String id) {
        try (var client = backend().client()) {
            return client.getDatabase(database()).getCollection(ORDERS).find(eq("_id", new ObjectId(id))).first();
        }
    }

    private long count() {
        try (var client = backend().client()) {
            return client.getDatabase(database()).getCollection(ORDERS).countDocuments();
        }
    }

    private static String updateMutation(String id, String fields) {
        return "mutation { updateOrders(id: \"" + id + "\", input: {" + fields + "}) { id status owner } }";
    }

    @Test
    void aUserInsertsADocumentThatIsTheirsWhateverTheyWouldHaveClaimed() {
        QueryEngine engine = engineForUsers();

        var response = engine.execute("mutation { createOrders(input: {status: \"new\", total: 5}) { id owner status } }",
                Map.of(), user("u7"));

        assertThat(error(response)).isNull();
        Map<String, Object> created = one(response, CREATE_ORDERS);
        assertThat(created).containsEntry(OWNER, "u7");
        Document row = stored((String) created.get("id"));
        assertThat(row.getString(OWNER)).isEqualTo("u7");
        assertThat(row.getInteger(TOTAL)).isEqualTo(5);
        assertThat(count()).isEqualTo(6);
    }

    @Test
    void aUserUpdatesOwnDocumentsAndCannotReachSomeoneElses() {
        QueryEngine engine = engineForUsers();

        var own = engine.execute(updateMutation(ID_1, "status: \"" + CLOSED + "\""), Map.of(), user("u1"));
        var theirs = engine.execute(updateMutation(ID_3, "status: \"" + CLOSED + "\""), Map.of(), user("u1"));

        assertThat(error(own)).isNull();
        assertThat(one(own, UPDATE_ORDERS)).containsEntry(STATUS, CLOSED);
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo(CLOSED);
        assertThat(error(theirs)).isNull();
        assertThat(one(theirs, UPDATE_ORDERS)).isNull();
        assertThat(stored(ID_3).getString(STATUS)).isEqualTo("open");
    }

    @Test
    void anUpdateThatWouldLeaveTheDocumentFailingItsCheckChangesNothing() {
        QueryEngine engine = engineForUsers();

        var response = engine.execute(updateMutation(ID_1, "status: \"" + SHIPPED + "\""), Map.of(), user("u1"));

        assertThat(String.valueOf(response.get(ERRORS))).contains("permission_check_failed");
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo("open");
    }

    @Test
    void aUserDeletesOwnDocumentsAndCannotRemoveSomeoneElses() {
        QueryEngine engine = engineForUsers();

        var theirs = engine.execute(DELETE_PREFIX + ID_3 + "\") { id } }", Map.of(), user("u1"));
        var own = engine.execute(DELETE_PREFIX + ID_1 + "\") { id owner } }", Map.of(), user("u1"));

        assertThat(one(theirs, DELETE_ORDERS)).isNull();
        assertThat(stored(ID_3)).isNotNull();
        assertThat(one(own, DELETE_ORDERS)).containsEntry(OWNER, "u1");
        assertThat(stored(ID_1)).isNull();
    }

    @Test
    void aValueThatLooksLikeAnOperatorIsStoredAndReadBackAsText() {
        QueryEngine engine = engineForUsers();

        engine.execute("mutation { createOrders(input: {status: \"$where\"}) { id } }", Map.of(), user("u1"));
        var found = engine.execute("{ orders(where: {status: {eq: \"$where\"}}) { owner status } }", Map.of(), user("u1"));

        assertThat(rows(found, ORDERS)).extracting(row -> row.get(STATUS)).containsOnly("$where");
        assertThat(count()).isEqualTo(6);
    }

    @Test
    void aDocumentWithAnIdThatExistsIsNotOverwritten() {
        var permissions = WriteDocuments.document(table(database(), USER, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.ALL, Map.of()), null, null));
        QueryEngine engine = engineWith(Map.of("permissions", permissions));

        var response = engine.execute("mutation { createOrders(input: {id: \"" + ID_1 + "\", status: \"x\"}) { id } }",
                Map.of(), user("u1"));

        assertThat(error(response)).contains("write was refused");
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo("open");
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void theServiceRoleReadsAndWritesEveryDeclaredFieldOfEveryDocument() {
        QueryEngine engine = engineForUsers();

        var read = engine.execute("{ orders { id secret } }", Map.of(), service());
        var changed = engine.execute(updateMutation(ID_3, "status: \"" + CLOSED + "\""), Map.of(), service());
        var sparse = engine.execute(updateMutation(ID_5, "status: \"added\""), Map.of(), service());
        var created = engine.execute("mutation { createOrders(input: {owner: \"anyone\", secret: \"s\"}) { id owner secret } }",
                Map.of(), service());
        var removed = engine.execute(DELETE_PREFIX + ID_4 + "\") { id } }", Map.of(), service());

        assertThat(rows(read, ORDERS)).hasSize(5);
        assertThat(one(changed, UPDATE_ORDERS)).containsEntry(STATUS, CLOSED);
        assertThat(one(sparse, UPDATE_ORDERS)).containsEntry(STATUS, "added");
        assertThat(one(created, CREATE_ORDERS)).containsEntry(OWNER, "anyone").containsEntry("secret", "s");
        assertThat(one(removed, DELETE_ORDERS)).isNotNull();
        assertThat(stored(ID_4)).isNull();
        assertThat(error(engine.execute("mutation { createOrders(input: {notDeclared: 1}) { id } }", Map.of(), service()))).isNotNull();
    }

    @Test
    void aStoredArrayInADeclaredFieldIsComparedAsAValueByTheStaleReadGuard() {
        QueryEngine engine = engineForUsers();
        try (var client = backend().client()) {
            client.getDatabase(database()).getCollection("orders")
                    .updateOne(eq("_id", new ObjectId(ID_3)), new Document("$set", new Document(STATUS, List.of("a", "b"))));
        }

        var response = engine.execute(updateMutation(ID_3, "total: 7"), Map.of(), service());

        assertThat(error(response)).isNull();
        assertThat(stored(ID_3).getInteger("total")).isEqualTo(7);
    }

    @Test
    void aRoleWithNoPermissionDoesNotSeeTheCollectionInItsSchema() {
        QueryEngine engine = engineForUsers();
        UserContext stranger = WriteDocuments.caller("stranger", "u1");

        var query = engine.execute("{ __type(name: \"Query\") { fields { name } } }", Map.of(), stranger);

        assertThat(String.valueOf(query)).doesNotContain(ORDERS);
        assertThat(error(engine.execute("{ orders { id } }", Map.of(), stranger))).isNotNull();
    }
}
