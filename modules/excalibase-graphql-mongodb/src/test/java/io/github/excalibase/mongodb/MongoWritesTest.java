package io.github.excalibase.mongodb;

import com.mongodb.MongoSocketOpenException;
import com.mongodb.MongoSocketReadException;
import com.mongodb.MongoSocketReadTimeoutException;
import com.mongodb.MongoSocketWriteException;
import com.mongodb.ServerAddress;
import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.excalibase.mongodb.WriteDocuments.document;
import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.ownedByCaller;
import static io.github.excalibase.mongodb.WriteDocuments.select;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** What the engine sends the database for a write, and what it refuses to send, with no database behind it. */
@SuppressWarnings("unchecked")
class MongoWritesTest {

    private static final String DB = "app";
    private static final String USER = "user";
    private static final String ID = "65f0c0ffee0000000000a001";
    private static final String STATUS = "status";
    private static final String OWNER = "owner";
    private static final String TOTAL = "total";
    private static final String SECRET = "secret";
    private static final String ORDERS = "orders";
    private static final String CREATE_ORDERS = "createOrders";
    private static final String UPDATE_ORDERS = "updateOrders";
    private static final String DELETE_ORDERS = "deleteOrders";
    private static final String OPERATOR_TEXT = "$where";
    private static final String TYPE = "__type";
    private static final String ORDERS_QUERY = "{ orders { id } }";
    private static final String UPDATE_PREFIX = "mutation { updateOrders(id: \"" + ID + "\", input: {";
    private static final String DATA = "data";
    private static final String ERRORS = "errors";
    private static final String SHIPPED = "shipped";
    private static final String CODE = "permission_check_failed";
    private static final String CREATE = "mutation { createOrders(input: {status: \"open\", total: 5}) { id owner status } }";
    private static final String UPDATE = UPDATE_PREFIX + "status: \"closed\"}) { id status } }";
    private static final String DELETE = "mutation { deleteOrders(id: \"" + ID + "\") { id owner } }";
    private static final String MUTATION_FIELDS = "{ __type(name: \"Mutation\") { fields { name } } }";
    private static final String QUERY_FIELDS = "{ __type(name: \"Query\") { fields { name } } }";

    private static final ColumnCompare NOT_SHIPPED = new ColumnCompare(STATUS, ComparisonOperator.NEQ, new Literal(SHIPPED));

    /** A user who owns what they read, may insert (owner preset), change status and total of their own unshipped orders. */
    private static TablePermissions owner() {
        return table(DB, USER, select(ownedByCaller()),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(OWNER, STATUS, TOTAL)),
                        Map.of(OWNER, new SessionVariable(WriteDocuments.USER_ID_VARIABLE))),
                update(ownedByCaller(), NOT_SHIPPED, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of()),
                new DeletePermission(ownedByCaller()));
    }

    private static MongoQueryEngine engine(FakeRunner runner, TablePermissions... tables) {
        Catalog catalog = Fixtures.catalog();
        var translation = PermissionTranslator.translate(document(tables), DB, catalog);
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, translation.policies()),
                new ColumnSecurity(catalog, translation.columnPolicies()), new WriteSecurity(catalog, translation.writes()),
                runner, MongoCapabilities.STANDARD, new MongoQueryEngine.Limits(30, 100));
    }

    private static Document stored(String owner, String status) {
        return new Document("_id", new ObjectId(ID)).append(OWNER, owner).append(STATUS, status).append(TOTAL, 10);
    }

    private static UserContext user(String id) {
        return WriteDocuments.caller(USER, id);
    }

    private static Map<String, Object> field(Map<String, Object> response, String name) {
        return (Map<String, Object>) ((Map<String, Object>) response.get(DATA)).get(name);
    }

    private static String code(Map<String, Object> response) {
        Map<String, Object> error = ((List<Map<String, Object>>) response.get(ERRORS)).getFirst();
        return String.valueOf(((Map<String, Object>) error.get("extensions")).get("code"));
    }

    private static List<String> names(Map<String, Object> response) {
        Map<String, Object> type = (Map<String, Object>) ((Map<String, Object>) response.get(DATA)).get(TYPE);
        return type == null ? List.of() : ((List<Map<String, Object>>) type.get("fields")).stream()
                .map(f -> String.valueOf(f.get("name"))).toList();
    }

    @Test
    void anInsertStoresThePresetOwnerTheCallerCouldNotChoose() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));

        var response = engine(runner, owner()).execute(CREATE, Map.of(), user("u1"));

        assertThat(runner.inserted).singleElement().satisfies(document -> {
            assertThat(document).containsEntry(OWNER, "u1");
            assertThat(document).containsEntry(STATUS, "open");
            assertThat(document.get("_id")).isInstanceOf(ObjectId.class);
        });
        assertThat(field(response, CREATE_ORDERS)).containsEntry("id", ID);
    }

    @Test
    void aClientCannotSendAFieldTheEngineFillsItself() {
        FakeRunner runner = new FakeRunner();
        String forged = "mutation { createOrders(input: {owner: \"evil\", status: \"open\"}) { id } }";

        var response = engine(runner, owner()).execute(forged, Map.of(), user("u1"));

        assertThat(response.get(ERRORS)).isNotNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anInsertThatFailsItsCheckIsRefusedWithTheStableCodeAndStoresNothing() {
        var onlyOpen = table(DB, USER, select(BoolExp.TRUE),
                insert(new ColumnCompare(STATUS, ComparisonOperator.EQ, new Literal("open")), ColumnSet.ALL, Map.of()), null, null);
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, onlyOpen).execute(
                "mutation { createOrders(input: {status: \"closed\"}) { id } }", Map.of(), user("u1"));

        assertThat(code(response)).isEqualTo(CODE);
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void aCheckOnAFieldTheInsertLeavesOutDoesNotPass() {
        var onlyOpen = table(DB, USER, select(BoolExp.TRUE),
                insert(new ColumnCompare(STATUS, ComparisonOperator.EQ, new Literal("open")), ColumnSet.ALL, Map.of()), null, null);
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, onlyOpen).execute(
                "mutation { createOrders(input: {total: 3}) { id } }", Map.of(), user("u1"));

        assertThat(code(response)).isEqualTo(CODE);
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anUpdateIsChosenByTheFilterAndWritesOnlyWhatTheDocumentStillIs() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));

        var response = engine(runner, owner()).execute(UPDATE, Map.of(), user("u1"));

        Document firstStage = runner.pipelines.getFirst().getFirst();
        assertThat(firstStage.toJson()).contains("\"owner\"").contains("u1");
        assertThat(runner.updateSets).containsExactly(new Document(STATUS, "closed"));
        assertThat(runner.updateFilters).singleElement().satisfies(filter -> {
            assertThat(filter.toJson()).contains("u1").contains("\"open\"");
            assertThat(filter.toJson()).contains(ID);
        });
        assertThat(field(response, UPDATE_ORDERS)).containsEntry(STATUS, "open");
    }

    @Test
    void theUpdateAndDeleteFiltersAreTheirOwnNotJustTheSelectFilter() {
        var openOnly = new ColumnCompare(STATUS, ComparisonOperator.EQ, new Literal("open"));
        var narrowWrites = table(DB, USER, select(BoolExp.TRUE), null,
                update(openOnly, BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of()), new DeletePermission(openOnly));
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));
        runner.removed = Optional.of(stored("u1", "open"));
        MongoQueryEngine engine = engine(runner, narrowWrites);

        engine.execute(UPDATE, Map.of(), user("u1"));
        engine.execute(DELETE, Map.of(), user("u1"));

        assertThat(runner.pipelines.getFirst().getFirst().toJson()).contains("open");
        assertThat(runner.deleteFilters.getFirst().toJson()).contains("open");
    }

    @Test
    void aDeleteByFilterRemovesEachDocumentOnlyWhileItStillMatchesTheRequestFilter() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));
        runner.removed = Optional.of(stored("u1", "open"));
        var request = new DocumentRestRequest(Method.DELETE,
                ORDERS, Map.of(STATUS, List.of("eq.open")), null, false);

        engine(runner, owner()).rest(request, user("u1"));

        assertThat(runner.deleteFilters).singleElement().satisfies(filter -> assertThat(filter.toJson())
                .contains("u1").contains(ID).contains(STATUS).contains("open"));
    }

    private static final String HIDDEN_HOST = "gw.ns-b.svc";
    private static final String UNSURE =
            "The change may or may not have been applied. Reload and check before doing it again.";

    private static FakeRunner losing(RuntimeException failure) {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));
        runner.lost = failure;
        return runner;
    }

    private static List<RuntimeException> noAnswer() {
        var address = new ServerAddress(HIDDEN_HOST, 10260);
        return List.of(new MongoSocketReadException("Prematurely reached end of stream", address),
                new MongoSocketReadTimeoutException("Timeout while receiving message", address, null),
                new MongoSocketWriteException("Exception sending message", address, null));
    }

    @Test
    void aWriteThatGotNoAnswer_saysItMayHaveBeenApplied() {
        for (RuntimeException failure : noAnswer()) {
            for (String mutation : List.of(CREATE, UPDATE, DELETE)) {
                var response = engine(losing(failure), owner()).execute(mutation, Map.of(), user("u1"));

                assertThat(response.toString()).as(mutation).contains(UNSURE).contains("project_unavailable")
                        .doesNotContain(HIDDEN_HOST);
            }
        }
    }

    @Test
    void aRestWriteThatGotNoAnswer_saysItMayHaveBeenApplied() {
        var post = new DocumentRestRequest(Method.POST, ORDERS, Map.of(), Map.of(STATUS, "open"), false);
        var delete = new DocumentRestRequest(Method.DELETE, ORDERS, Map.of(STATUS, List.of("eq.open")), null, false);
        for (DocumentRestRequest request : List.of(post, delete)) {
            var response = engine(losing(noAnswer().getFirst()), owner()).rest(request, user("u1"));

            assertThat(response.status()).isEqualTo(503);
            assertThat(String.valueOf(response.body())).as(request.method().name()).contains(UNSURE);
        }
    }

    @Test
    void aWriteThatNeverLeft_isOnlyTheProjectUnavailable() {
        var unsent = new MongoSocketOpenException("Exception opening socket", new ServerAddress(HIDDEN_HOST, 10260));

        var response = engine(losing(unsent), owner()).execute(CREATE, Map.of(), user("u1"));

        assertThat(response.toString()).contains("Project unavailable").doesNotContain(UNSURE);
    }

    /** The bulk forms write one document at a time, so an outage between two leaves the earlier ones written. */
    @Test
    void aBulkWriteThatStoppedPartWay_saysItMayHaveBeenApplied() {
        var patch = new DocumentRestRequest(Method.PATCH, ORDERS, Map.of(STATUS, List.of("eq.open")),
                Map.of(STATUS, "closed"), false);
        var delete = new DocumentRestRequest(Method.DELETE, ORDERS, Map.of(STATUS, List.of("eq.open")), null, false);
        for (DocumentRestRequest request : List.of(patch, delete)) {
            FakeRunner runner = losing(
                    new MongoSocketOpenException("Exception opening socket", new ServerAddress(HIDDEN_HOST, 10260)));
            runner.found = List.of(stored("u1", "open"), stored("u1", "open"));
            runner.removed = Optional.of(stored("u1", "open"));
            runner.answered = 1;

            var response = engine(runner, owner()).rest(request, user("u1"));

            assertThat(response.status()).as(request.method().name()).isEqualTo(503);
            assertThat(String.valueOf(response.body())).as(request.method().name()).contains(UNSURE)
                    .doesNotContain(HIDDEN_HOST);
        }
    }

    @Test
    void aBulkWriteThatStoppedBeforeTheFirst_isOnlyTheProjectUnavailable() {
        var delete = new DocumentRestRequest(Method.DELETE, ORDERS, Map.of(STATUS, List.of("eq.open")), null, false);
        FakeRunner runner = losing(
                new MongoSocketOpenException("Exception opening socket", new ServerAddress(HIDDEN_HOST, 10260)));

        var response = engine(runner, owner()).rest(delete, user("u1"));

        assertThat(String.valueOf(response.body())).contains("Project unavailable").doesNotContain(UNSURE);
    }

    @Test
    void theStaleReadGuardComparesEachValueWithEqSoDollarKeysAreNotOperators() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open").append("secret", new Document("$gt", "")));

        engine(runner, owner()).execute(UPDATE, Map.of(), WriteDocuments.caller("service", null, true));

        assertThat(runner.updateFilters.getFirst().toJson()).contains("\"secret\": {\"$eq\": {\"$gt\": \"\"}}");
    }

    @Test
    void anUpdateWhoseResultFailsTheCheckWritesNothing() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));

        var response = engine(runner, owner()).execute(
                UPDATE_PREFIX + "status: \"shipped\"}) { id } }", Map.of(), user("u1"));

        assertThat(code(response)).isEqualTo(CODE);
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anUpdateOfADocumentTheFilterDoesNotReachAnswersNullAndWritesNothing() {
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, owner()).execute(UPDATE, Map.of(), user("u1"));

        assertThat(response.get(ERRORS)).isNull();
        assertThat(field(response, UPDATE_ORDERS)).isNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anUpdateThatLostARaceIsRefusedNotWrittenOnAStaleCheck() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));
        runner.matched = 0;

        var response = engine(runner, owner()).execute(UPDATE, Map.of(), user("u1"));

        assertThat(String.valueOf(response.get(ERRORS))).contains("changed while it was being updated");
    }

    @Test
    void aDeleteIsChosenByTheFilterAndAnswersTheRemovedDocument() {
        FakeRunner runner = new FakeRunner();
        runner.removed = Optional.of(stored("u1", "open"));

        var response = engine(runner, owner()).execute(DELETE, Map.of(), user("u1"));

        assertThat(runner.deleteFilters).singleElement().satisfies(filter -> assertThat(filter.toJson()).contains("u1").contains(ID));
        assertThat(field(response, DELETE_ORDERS)).containsEntry(OWNER, "u1");
    }

    @Test
    void aDeleteOfADocumentTheFilterDoesNotReachAnswersNull() {
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, owner()).execute(DELETE, Map.of(), user("u1"));

        assertThat(response.get(ERRORS)).isNull();
        assertThat(field(response, DELETE_ORDERS)).isNull();
    }

    @Test
    void aRoleWithoutTheGrantHasNoSuchMutationAndNothingIsWritten() {
        var readOnly = table(DB, "reader", select(BoolExp.TRUE), null, null, null);
        FakeRunner runner = new FakeRunner();
        MongoQueryEngine engine = engine(runner, owner(), readOnly);
        UserContext reader = WriteDocuments.caller("reader", "u1");

        assertThat(engine.execute(DELETE, Map.of(), reader).get(ERRORS)).isNotNull();
        assertThat(engine.execute(CREATE, Map.of(), reader).get(ERRORS)).isNotNull();
        assertThat(engine.execute(UPDATE, Map.of(), reader).get(ERRORS)).isNotNull();
        assertThat(names(engine.execute(MUTATION_FIELDS, Map.of(), reader))).isEmpty();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void aDeleteNeedsTheRoleToBeAbleToReadToo() {
        var deleteOnly = table(DB, "janitor", null, null, null, new DeletePermission(BoolExp.TRUE));
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, deleteOnly).execute(DELETE, Map.of(), WriteDocuments.caller("janitor", "u1"));

        assertThat(response.get(ERRORS)).isNotNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anOperatorLookingValueIsOnlyStoredAsText() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));
        MongoQueryEngine engine = engine(runner, owner());

        engine.execute("mutation { createOrders(input: {status: \"$where\"}) { id } }", Map.of(), user("u1"));
        engine.execute(UPDATE_PREFIX + "status: \"$function\"}) { id } }", Map.of(), user("u1"));

        assertThat(runner.inserted.getFirst()).containsEntry(STATUS, OPERATOR_TEXT);
        assertThat(runner.updateSets.getFirst()).containsEntry(STATUS, "$function");
        assertThat(runner.inserted.getFirst().keySet()).noneMatch(key -> key.startsWith("$"));
        assertThat(runner.updateSets.getFirst().keySet()).noneMatch(key -> key.startsWith("$"));
    }

    @Test
    void aFieldNameThatIsAMongoOperatorIsRefusedBeforeAnythingIsWritten() {
        FakeRunner runner = new FakeRunner();
        String mutation = "mutation ($input: OrdersCreateInput!) { createOrders(input: $input) { id } }";
        MongoQueryEngine engine = engine(runner, owner());

        for (String name : List.of(OPERATOR_TEXT, "$set", "owner.x", "_id", "__proto__")) {
            var response = engine.execute(mutation, Map.of("input", Map.of(name, "x")), user("u1"));
            assertThat(response.get(ERRORS)).as(name).isNotNull();
        }
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void aWrongTypedValueIsRefusedAndNothingIsWritten() {
        FakeRunner runner = new FakeRunner();

        var response = engine(runner, owner()).execute(
                "mutation { createOrders(input: {total: \"many\"}) { id } }", Map.of(), user("u1"));

        assertThat(response.get(ERRORS)).isNotNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void theWriterItselfRefusesAFieldOutsideTheGrantEvenIfTheSchemaLetItThrough() {
        Catalog catalog = Fixtures.catalog();
        var translation = PermissionTranslator.translate(document(owner()), DB, catalog);
        FakeRunner runner = new FakeRunner();
        MongoWrites writes = new MongoWrites(new RowSecurity(catalog, translation.policies()),
                new WriteSecurity(catalog, translation.writes()), runner);
        CollectionDef orders = Fixtures.orders();
        UserContext caller = user("u1");
        Map<String, Object> forged = Map.of(OWNER, "evil");
        Map<String, Object> operator = Map.of(OPERATOR_TEXT, "x");
        Map<String, Object> secret = Map.of(SECRET, "x");
        Map<String, Object> idChange = Map.of("id", ID);

        assertThat(catchThrowable(() -> writes.insert(orders, caller, forged))).isInstanceOf(RequestException.class);
        assertThat(catchThrowable(() -> writes.insert(orders, caller, operator))).isInstanceOf(RequestException.class);
        assertThat(catchThrowable(() -> writes.update(orders, caller, ID, secret))).isInstanceOf(RequestException.class);
        assertThat(catchThrowable(() -> writes.update(orders, caller, ID, idChange))).isInstanceOf(RequestException.class);
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void anUpdateWithNothingToSetIsRefused() {
        var onlyPreset = table(DB, USER, select(BoolExp.TRUE), null,
                update(BoolExp.TRUE, BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of(STATUS, new Literal("fixed"))), null);
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u1", "open"));

        var response = engine(runner, onlyPreset).execute(
                UPDATE_PREFIX + "}) { id } }", Map.of(), user("u1"));

        assertThat(response.get(ERRORS)).isNotNull();
    }

    @Test
    void theServiceRoleWritesWithNoFilterNoCheckAndNoPreset() {
        FakeRunner runner = new FakeRunner();
        runner.found = List.of(stored("u9", SHIPPED));
        runner.removed = Optional.of(stored("u9", SHIPPED));
        MongoQueryEngine engine = engine(runner, owner());
        UserContext service = WriteDocuments.caller("service", null, true);

        engine.execute("mutation { createOrders(input: {owner: \"anyone\", secret: \"s\", status: \"shipped\"}) { id } }", Map.of(), service);
        engine.execute(UPDATE_PREFIX + "status: \"closed\"}) { id } }", Map.of(), service);
        engine.execute(DELETE, Map.of(), service);

        assertThat(runner.inserted.getFirst()).containsEntry(OWNER, "anyone");
        assertThat(runner.inserted.getFirst()).containsEntry(SECRET, "s");
        assertThat(runner.pipelines.getFirst().getFirst()).containsEntry("$match", new Document());
        assertThat(runner.deleteFilters.getFirst().toJson()).doesNotContain("owner");
        assertThat(runner.updateSets).hasSize(1);
    }

    @Test
    void theServiceRoleStillCannotWriteWhatTheCollectionDoesNotDeclare() {
        FakeRunner runner = new FakeRunner();
        UserContext service = WriteDocuments.caller("service", null, true);

        var response = engine(runner, owner()).execute(
                "mutation { createOrders(input: {notDeclared: \"x\"}) { id } }", Map.of(), service);

        assertThat(response.get(ERRORS)).isNotNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void aRoleWithNoPermissionSeesNoCollectionNameInItsSchema() {
        FakeRunner runner = new FakeRunner();
        MongoQueryEngine engine = engine(runner, owner());
        UserContext stranger = WriteDocuments.caller("stranger", "u1");

        assertThat(names(engine.execute(QUERY_FIELDS, Map.of(), stranger))).doesNotContain(ORDERS, "ordersById");
        assertThat(field(engine.execute("{ __type(name: \"Orders\") { name } }", Map.of(), stranger), TYPE)).isNull();
        assertThat(field(engine.execute("{ __type(name: \"OrdersWhere\") { name } }", Map.of(), stranger), TYPE)).isNull();
        assertThat(engine.execute(ORDERS_QUERY, Map.of(), stranger).get(ERRORS)).isNotNull();
        assertThat(String.valueOf(engine.execute(ORDERS_QUERY, Map.of(), stranger).get(ERRORS)))
                .doesNotContain(SECRET).doesNotContain(TOTAL);
    }

    @Test
    void aRoleSeesTheCollectionsItMayReadAndTheMutationsItHolds() {
        MongoQueryEngine engine = engine(new FakeRunner(), owner());

        assertThat(names(engine.execute(QUERY_FIELDS, Map.of(), user("u1")))).contains(ORDERS, "ordersById");
        assertThat(names(engine.execute(MUTATION_FIELDS, Map.of(), user("u1"))))
                .containsExactlyInAnyOrder(CREATE_ORDERS, UPDATE_ORDERS, DELETE_ORDERS);
    }

    @Test
    void aFieldTheRoleMayNotReadIsNotInItsTypesWhereOrOrderBy() {
        var narrow = table(DB, USER, new SelectPermission(BoolExp.TRUE,
                ColumnSet.of(List.of("id", OWNER)), null, false), null, null, null);
        MongoQueryEngine engine = engine(new FakeRunner(), narrow);
        String shown = String.valueOf(engine.execute("{ __type(name: \"Orders\") { fields { name } } }", Map.of(), user("u1")))
                + engine.execute("{ __type(name: \"OrdersWhere\") { inputFields { name } } }", Map.of(), user("u1"))
                + engine.execute("{ __type(name: \"OrdersField\") { enumValues { name } } }", Map.of(), user("u1"));

        assertThat(shown).contains("owner").doesNotContain(SECRET).doesNotContain("status").doesNotContain(TOTAL);
    }

    @Test
    void aRoleThatMayOnlyInsertGetsACountAndNoQueryField() {
        var form = table(DB, "form", null, insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of()), null, null);
        FakeRunner runner = new FakeRunner();
        MongoQueryEngine engine = engine(runner, form);
        UserContext visitor = WriteDocuments.caller("form", null);

        var created = engine.execute("mutation { createOrders(input: {status: \"hi\"}) { affected_rows } }", Map.of(), visitor);

        assertThat(field(created, CREATE_ORDERS)).containsEntry("affected_rows", 1);
        assertThat(runner.inserted).hasSize(1);
        assertThat(names(engine.execute(QUERY_FIELDS, Map.of(), visitor))).doesNotContain(ORDERS);
        assertThat(engine.execute(ORDERS_QUERY, Map.of(), visitor).get(ERRORS)).isNotNull();
        assertThat(engine.execute("mutation { createOrders(input: {status: \"hi\"}) { id } }", Map.of(), visitor).get(ERRORS)).isNotNull();
    }

    @Test
    void aCallerHoldingTwoGrantsForTheSameOperationGetsNeitherRatherThanAGuess() {
        var wide = table(DB, "a", select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.ALL, Map.of()), null, null);
        var narrow = table(DB, "b", select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of()), null, null);
        FakeRunner runner = new FakeRunner();
        MongoQueryEngine engine = engine(runner, wide, narrow);
        UserContext both = WriteDocuments.caller(Set.of("a", "b"), "u1", false);

        var response = engine.execute("mutation { createOrders(input: {status: \"x\"}) { id } }", Map.of(), both);

        assertThat(response.get(ERRORS)).isNotNull();
        assertThat(runner.wrote()).isFalse();
    }

    @Test
    void twoRolesWithDifferentGrantsAreServedTheirOwnSchema() {
        var statusOnly = table(DB, "editor", select(BoolExp.TRUE), null,
                update(BoolExp.TRUE, BoolExp.TRUE, ColumnSet.of(List.of(STATUS)), Map.of()), null);
        MongoQueryEngine engine = engine(new FakeRunner(), owner(), statusOnly);
        String input = "{ __type(name: \"OrdersUpdateInput\") { inputFields { name } } }";

        assertThat(String.valueOf(engine.execute(input, Map.of(), WriteDocuments.caller("editor", "u1")))).doesNotContain(TOTAL);
        assertThat(String.valueOf(engine.execute(input, Map.of(), user("u1")))).contains(TOTAL);
    }
}
