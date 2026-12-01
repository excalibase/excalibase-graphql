package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.mongodb.client.model.Filters.eq;
import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.ownedByCaller;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * REST for documents against a real MongoDB: the same permission document as GraphQL decides what each role reads,
 * writes and sees of the schema, and a filter the field type does not have is refused, never ignored.
 */
class DocumentRestEngineTest extends AbstractEngineTest {

    private static final String USER = "user";
    private static final String READER = "reader";
    private static final String DROPBOX = "dropbox";
    private static final String ORDERS = "orders";
    private static final String OWNER = "owner";
    private static final String STATUS = "status";
    private static final String TOTAL = "total";
    private static final String SECRET = "secret";
    private static final String CODE = "code";
    private static final String ID = "id";
    private static final String BAD_REQUEST = "bad_request";
    private static final String NOT_FOUND = "not_found";
    private static final String SHIPPED = "shipped";
    private static final String ID_EQ = "id=eq.";
    private static final String UNKNOWN_COLUMN = "Unknown column";
    private static final String DENIED = "permission_denied";
    private static final String HIDDEN_FILTER = "secret=eq.s1";
    private static final String CLOSED = "closed";

    @Override
    Backend backend() {
        return Backend.MONGO;
    }

    private QueryEngine engine() {
        List<String> visible = List.of(ID, OWNER, STATUS, TOTAL);
        var users = table(database(), USER,
                new SelectPermission(ownedByCaller(), ColumnSet.of(visible), null, false),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)),
                        Map.of(OWNER, new SessionVariable(WriteDocuments.USER_ID_VARIABLE))),
                update(ownedByCaller(), new ColumnCompare(STATUS, ComparisonOperator.NEQ, new Literal(SHIPPED)),
                        ColumnSet.of(List.of(STATUS, TOTAL)), Map.of()),
                new DeletePermission(ownedByCaller()));
        var readers = table(database(), READER,
                new SelectPermission(BoolExp.TRUE, ColumnSet.of(List.of(ID, OWNER, STATUS, TOTAL, "paid", "placedAt")), null, false),
                null, null, null);
        var dropbox = table(database(), DROPBOX, null,
                insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of()), null, null);
        return engineWith(Map.of("permissions", WriteDocuments.document(users, readers, dropbox)));
    }

    private static UserContext user(String id) {
        return WriteDocuments.caller(USER, id);
    }

    private static UserContext reader() {
        return WriteDocuments.caller(READER, "r1");
    }

    private static UserContext service() {
        return WriteDocuments.caller("service", null, true);
    }

    private static DocumentRestResponse call(QueryEngine engine, UserContext who, Method method, String query, Object body,
                                             boolean representation) {
        Map<String, List<String>> params = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            for (String pair : query.split("&")) {
                int cut = pair.indexOf('=');
                params.computeIfAbsent(cut < 0 ? pair : pair.substring(0, cut), key -> new ArrayList<>())
                        .add(cut < 0 ? "" : pair.substring(cut + 1));
            }
        }
        return engine.rest(new DocumentRestRequest(method, ORDERS, params, body, representation), who);
    }

    private static DocumentRestResponse get(QueryEngine engine, UserContext who, String query) {
        return call(engine, who, Method.GET, query, null, false);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(DocumentRestResponse response) {
        assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(200);
        return (List<Map<String, Object>>) response.body();
    }

    private static List<Object> column(DocumentRestResponse response, String field) {
        return list(response).stream().map(row -> row.get(field)).toList();
    }

    private static void assertRefused(DocumentRestResponse response, int status, String code) {
        assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(status);
        assertThat(response.body()).isInstanceOfSatisfying(Map.class, body -> assertThat(body).containsEntry(CODE, code));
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

    @Test
    void aUserListsOnlyTheirOwnDocumentsAndOnlyTheFieldsTheirRoleHas() {
        QueryEngine engine = engine();

        var rows = list(get(engine, user("u1"), ""));

        assertThat(rows).extracting(row -> row.get(ID)).containsExactlyInAnyOrder(ID_1, ID_2);
        assertThat(rows).allSatisfy(row -> assertThat(row).containsOnlyKeys(ID, OWNER, STATUS, TOTAL));
    }

    @Test
    void aFilterNarrowsWithinWhatTheRoleMayReadAndNeverWidens() {
        QueryEngine engine = engine();

        assertThat(column(get(engine, user("u1"), "status=eq.open"), ID)).containsExactly(ID_1);
        assertThat(column(get(engine, user("u1"), "owner=eq.u2"), ID)).isEmpty();
        assertThat(column(get(engine, user("u1"), "owner=neq.u1"), ID)).isEmpty();
    }

    @Test
    void aRoleWithNoPermissionOnTheCollectionDoesNotSeeItExists() {
        QueryEngine engine = engine();

        assertRefused(get(engine, WriteDocuments.caller("anon", null), ""), 404, NOT_FOUND);
        assertRefused(get(engine, WriteDocuments.caller("stranger", "u1"), ""), 404, NOT_FOUND);
        assertRefused(call(engine, WriteDocuments.caller("anon", null), Method.POST, "", Map.of(TOTAL, 1), false), 404, NOT_FOUND);
    }

    @Test
    void anUnknownCollectionIsNotFoundToEveryone() {
        QueryEngine engine = engine();

        var response = engine.rest(new DocumentRestRequest(Method.GET, "nothing", Map.of(), null, false), service());

        assertRefused(response, 404, NOT_FOUND);
    }

    @Test
    void aRoleThatCanSeeTheCollectionButNotDoAnOperationIsToldSo() {
        QueryEngine engine = engine();

        assertRefused(call(engine, reader(), Method.POST, "", Map.of(TOTAL, 1), false), 403, DENIED);
        assertRefused(call(engine, reader(), Method.DELETE, ID_EQ + ID_1, null, false), 403, DENIED);
        assertRefused(call(engine, reader(), Method.PATCH, ID_EQ + ID_1, Map.of(TOTAL, 1), false), 403, DENIED);
        assertRefused(get(engine, WriteDocuments.caller(DROPBOX, "d1"), ""), 403, DENIED);
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void aFieldThatIsHiddenFromTheRoleIsUnknownInSelectFilterAndOrder() {
        QueryEngine engine = engine();

        assertRefused(get(engine, user("u1"), "select=id,secret"), 400, BAD_REQUEST);
        assertRefused(get(engine, user("u1"), HIDDEN_FILTER), 400, BAD_REQUEST);
        assertRefused(get(engine, user("u1"), "order=secret.asc"), 400, BAD_REQUEST);
        assertThat(get(engine, user("u1"), HIDDEN_FILTER).body().toString()).contains(UNKNOWN_COLUMN);
        assertThat(get(engine, user("u1"), "order=secret.asc").body().toString()).contains(UNKNOWN_COLUMN);
        assertRefused(get(engine, reader(), "select=secret"), 400, BAD_REQUEST);
        assertThat(get(engine, user("u1"), HIDDEN_FILTER).body().toString()).doesNotContain("s1");
    }

    @Test
    void theServiceRoleSeesEveryDeclaredFieldAndEveryDocument() {
        QueryEngine engine = engine();

        var rows = list(get(engine, service(), ""));

        assertThat(rows).hasSize(5);
        assertThat(column(get(engine, service(), "select=secret&secret=eq.s3"), SECRET)).containsExactly("s3");
    }

    @Test
    void selectTakesTheFieldsAskedForAndStarMeansEveryOneTheRoleHas() {
        QueryEngine engine = engine();

        assertThat(list(get(engine, reader(), "select=id,total&limit=1")).getFirst()).containsOnlyKeys(ID, TOTAL);
        assertThat(list(get(engine, user("u1"), "select=*")).getFirst()).containsOnlyKeys(ID, OWNER, STATUS, TOTAL);
        assertRefused(get(engine, reader(), "select=owner(id)"), 400, BAD_REQUEST);
    }

    @Test
    void comparisonOperatorsFollowTheFieldType() {
        QueryEngine engine = engine();

        assertThat(column(get(engine, reader(), "total=gt.30&order=total.asc"), ID)).containsExactly(ID_4, ID_5);
        assertThat(column(get(engine, reader(), "total=gte.30&total=lt.50&order=total.asc"), ID)).containsExactly(ID_3, ID_4);
        assertThat(column(get(engine, reader(), "total=in.(10,30)&order=total.asc"), ID)).containsExactly(ID_1, ID_3);
        assertThat(column(get(engine, reader(), "status=neq.open&order=total.asc"), ID)).containsExactly(ID_2, ID_4);
        assertThat(column(get(engine, reader(), "owner=is.null"), ID)).containsExactly(ID_5);
        assertThat(column(get(engine, reader(), "owner=not.is.null&total=lte.20&order=total.asc"), ID)).containsExactly(ID_1, ID_2);
        assertThat(column(get(engine, reader(), "paid=eq.true&order=total.asc"), ID)).containsExactly(ID_1, ID_3);
        assertThat(column(get(engine, reader(), "placedAt=gte.2023-11-14T22:15:00Z&order=total.asc"), ID))
                .contains(ID_3, ID_4);
        assertThat(column(get(engine, reader(), ID_EQ + ID_3), ID)).containsExactly(ID_3);
    }

    @Test
    void anOperatorTheFieldTypeLacksIsA400NamingItNeverAnIgnoredFilter() {
        QueryEngine engine = engine();

        var response = get(engine, reader(), "paid=gt.false");

        assertRefused(response, 400, BAD_REQUEST);
        assertThat(response.body().toString()).contains("gt").contains("paid");
        assertRefused(get(engine, reader(), "id=lt." + ID_3), 400, BAD_REQUEST);
    }

    @Test
    void anOperatorTheDocumentSurfaceDoesNotHaveIsA400NamingIt() {
        QueryEngine engine = engine();

        for (String query : List.of("status=like.op*", "status=ilike.op*", "status=match.x", "status=cs.{a}", "status=fts.a",
                "status=not.eq.open", "or=(status.eq.open,total.eq.10)", "and=(total.gt.1)", "not.or=(total.eq.1)", "total=bogus.1",
                "total", "total=5")) {
            var response = get(engine, reader(), query);
            assertRefused(response, 400, BAD_REQUEST);
        }
        assertThat(get(engine, reader(), "status=like.op*").body().toString()).contains("like");
        assertThat(get(engine, reader(), "or=(total.eq.1)").body().toString()).contains("groups are not supported");
    }

    @Test
    void aValueOfTheWrongTypeIsA400() {
        QueryEngine engine = engine();

        assertRefused(get(engine, reader(), "total=eq.abc"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "paid=eq.maybe"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "placedAt=gt.yesterday"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), ID_EQ + "not-an-id"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "total=in.(1,x)"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "total=in.1,2"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "owner=is.maybe"), 400, BAD_REQUEST);
    }

    @Test
    void namesThatAreNotDeclaredColumnsNeverReachTheQueryText() {
        QueryEngine engine = engine();

        for (String name : List.of("id}{__schema", "id total", "id)", "__typename", "owner(id)")) {
            var selected = get(engine, service(), "select=" + name);
            assertRefused(selected, 400, BAD_REQUEST);
            assertThat(selected.body().toString()).contains(UNKNOWN_COLUMN);
            assertThat(get(engine, service(), "order=" + name + ".asc").body().toString()).contains(UNKNOWN_COLUMN);
            assertThat(get(engine, service(), name + "=eq.x").body().toString()).contains(UNKNOWN_COLUMN);
        }
    }

    @Test
    void aValueOfTheWrongShapeIsAPlainMessageWithNoJavaTypeNames() {
        QueryEngine engine = engine();

        var response = call(engine, user("u7"), Method.POST, "", Map.of(TOTAL, Map.of("a", 1)), true);

        assertRefused(response, 400, BAD_REQUEST);
        assertThat(response.body().toString()).contains("wrong type").doesNotContain("Map").doesNotContain("List");
        assertThat(call(engine, user("u7"), Method.POST, "", Map.of(TOTAL, List.of(1)), true).body().toString())
                .doesNotContain("List");
    }

    @Test
    void orderLimitAndOffsetPage() {
        QueryEngine engine = engine();

        assertThat(column(get(engine, reader(), "order=total.desc&limit=2"), ID)).containsExactly(ID_5, ID_4);
        assertThat(column(get(engine, reader(), "order=total.asc&limit=2&offset=2"), ID)).containsExactly(ID_3, ID_4);
        assertThat(column(get(engine, reader(), "order=status.asc,total.desc&limit=5"), ID)).hasSize(5);
        assertRefused(get(engine, reader(), "order=total.sideways"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "order=total.asc.nullsfirst"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "limit=-1"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "limit=999999"), 400, BAD_REQUEST);
        assertRefused(get(engine, reader(), "offset=x"), 400, BAD_REQUEST);
    }

    @Test
    void aValueThatLooksLikeAnOperatorIsOnlyAValue() {
        QueryEngine engine = engine();

        assertThat(column(get(engine, reader(), "status=eq.$where"), ID)).containsExactly(ID_4);
        assertThat(column(get(engine, reader(), "status=in.($where,open)&order=total.asc"), ID)).containsExactly(ID_1, ID_3, ID_4);
        assertThat(column(get(engine, reader(), "status=eq.{\"$ne\":null}"), ID)).isEmpty();
    }

    @Test
    void aUserCreatesADocumentThatIsTheirsWhateverTheyWouldHaveClaimed() {
        QueryEngine engine = engine();

        var created = call(engine, user("u7"), Method.POST, "", Map.of(STATUS, "new", TOTAL, 5), true);

        assertThat(created.status()).isEqualTo(201);
        Map<String, Object> row = list201(created).getFirst();
        assertThat(row).containsEntry(OWNER, "u7").containsEntry(TOTAL, 5);
        assertThat(stored((String) row.get(ID)).getString(OWNER)).isEqualTo("u7");
        assertThat(count()).isEqualTo(6);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list201(DocumentRestResponse response) {
        return (List<Map<String, Object>>) response.body();
    }

    @Test
    void aCreateWithoutRepresentationAnswers201WithNoBody() {
        QueryEngine engine = engine();

        var created = call(engine, user("u7"), Method.POST, "", Map.of(STATUS, "new", TOTAL, 5), false);

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body()).isNull();
        assertThat(count()).isEqualTo(6);
    }

    @Test
    void aRoleThatMayInsertButNotReadStillCreatesAndGetsNoRowsBack() {
        QueryEngine engine = engine();

        var created = call(engine, WriteDocuments.caller(DROPBOX, "d1"), Method.POST, "", Map.of(STATUS, "drop"), true);

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body()).isNull();
        assertThat(count()).isEqualTo(6);
    }

    @Test
    void aCreateThatNamesAFieldTheRoleMayNotSetOrAnUnknownOneChangesNothing() {
        QueryEngine engine = engine();

        for (String field : List.of(OWNER, SECRET, "_id", "$where", "owner.x", "nothing", ID)) {
            var response = call(engine, user("u7"), Method.POST, "", Map.of(TOTAL, 1, field, "x"), true);
            assertRefused(response, 400, BAD_REQUEST);
            assertThat(response.body().toString()).contains("cannot be set");
        }
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void aCreateBodyThatIsNotOneDocumentIsRefused() {
        QueryEngine engine = engine();

        assertRefused(call(engine, user("u7"), Method.POST, "", null, true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u7"), Method.POST, "", "text", true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u7"), Method.POST, "", Map.of(TOTAL, "five"), true), 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void aUserChangesOwnDocumentAndCannotReachSomeoneElses() {
        QueryEngine engine = engine();

        var own = call(engine, user("u1"), Method.PATCH, ID_EQ + ID_1, Map.of(STATUS, CLOSED), true);
        var theirs = call(engine, user("u1"), Method.PATCH, ID_EQ + ID_3, Map.of(STATUS, CLOSED), true);

        assertThat(own.status()).isEqualTo(200);
        assertThat(list201(own).getFirst()).containsEntry(STATUS, CLOSED);
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo(CLOSED);
        assertRefused(theirs, 404, NOT_FOUND);
        assertThat(stored(ID_3).getString(STATUS)).isEqualTo("open");
        assertThat(call(engine, user("u1"), Method.PATCH, ID_EQ + ID_2, Map.of(TOTAL, 21), false).status()).isEqualTo(204);
    }

    @Test
    void anUpdateThatWouldFailItsCheckIsA403AndChangesNothing() {
        QueryEngine engine = engine();

        var response = call(engine, user("u1"), Method.PATCH, ID_EQ + ID_1, Map.of(STATUS, SHIPPED), true);

        assertRefused(response, 403, "permission_check_failed");
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo("open");
    }

    @Test
    void anUpdateOrDeleteWithNoFilterIsRefusedAsInTheSqlDialects() {
        QueryEngine engine = engine();

        for (String query : List.of("", "limit=1", "order=total.asc", "select=id")) {
            var changed = call(engine, user("u1"), Method.PATCH, query, Map.of(TOTAL, 1), true);
            var removed = call(engine, user("u1"), Method.DELETE, query, null, true);
            assertRefused(changed, 400, BAD_REQUEST);
            assertRefused(removed, 400, BAD_REQUEST);
            assertThat(changed.body().toString()).contains("At least one filter is required");
        }
        assertRefused(call(engine, service(), Method.DELETE, "", null, false), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u1"), Method.PATCH, ID_EQ + ID_1 + "&" + ID_EQ + ID_2, Map.of(TOTAL, 1), true), 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void anUpdateThatNamesAFieldTheRoleMayNotSetIsA400() {
        QueryEngine engine = engine();

        assertRefused(call(engine, user("u1"), Method.PATCH, ID_EQ + ID_1, Map.of(OWNER, "u2"), true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u1"), Method.PATCH, ID_EQ + ID_1, Map.of(), true), 400, BAD_REQUEST);
        assertThat(stored(ID_1).getString(OWNER)).isEqualTo("u1");
    }

    @Test
    void aUserDeletesOwnDocumentAndCannotRemoveSomeoneElses() {
        QueryEngine engine = engine();

        var theirs = call(engine, user("u1"), Method.DELETE, ID_EQ + ID_3, null, true);
        var own = call(engine, user("u1"), Method.DELETE, ID_EQ + ID_1, null, true);

        assertRefused(theirs, 404, NOT_FOUND);
        assertThat(stored(ID_3)).isNotNull();
        assertThat(own.status()).isEqualTo(200);
        assertThat(list201(own).getFirst()).containsEntry(OWNER, "u1");
        assertThat(stored(ID_1)).isNull();
        assertThat(call(engine, user("u1"), Method.DELETE, ID_EQ + ID_2, null, false).status()).isEqualTo(204);
    }

    @Test
    void theServiceRoleWritesPastTheRulesButNotPastTheDeclaredFields() {
        QueryEngine engine = engine();

        var changed = call(engine, service(), Method.PATCH, ID_EQ + ID_3, Map.of(STATUS, SHIPPED, OWNER, "u9"), true);

        assertThat(changed.status()).isEqualTo(200);
        assertThat(stored(ID_3).getString(OWNER)).isEqualTo("u9");
        assertRefused(call(engine, service(), Method.PATCH, ID_EQ + ID_3, Map.of("undeclared", "x"), true), 400, BAD_REQUEST);
        assertThat(call(engine, service(), Method.DELETE, ID_EQ + ID_3, null, true).status()).isEqualTo(200);
    }

    @Test
    void aFailureInsideShowsNothingInternal() {
        QueryEngine engine = engine();

        var response = get(engine, user(null), "");

        assertThat(response.status()).isGreaterThanOrEqualTo(400);
        assertThat(response.body().toString()).doesNotContain("Exception").doesNotContain("mongodb://");
    }

    @Test
    void repeatingAnOperatorOnOneFieldIsRefusedNotMerged() {
        QueryEngine engine = engine();

        assertRefused(get(engine, reader(), "total=gt.10&total=gt.20"), 400, BAD_REQUEST);
    }

    private static List<Map<String, Object>> rowsOf(int count) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(Map.of(STATUS, "bulk", TOTAL, i));
        }
        return rows;
    }

    private void seedMany(int count) {
        List<Document> documents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            documents.add(new Document(OWNER, "u1").append(STATUS, "open").append(TOTAL, i));
        }
        bulkEngine = engineWith(documents, Map.of("permissions", WriteDocuments.document(
                table(database(), USER, new SelectPermission(ownedByCaller(), ColumnSet.of(List.of(ID, OWNER, STATUS, TOTAL)), null, false),
                        insert(BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of(OWNER, new SessionVariable(WriteDocuments.USER_ID_VARIABLE))),
                        update(ownedByCaller(), BoolExp.TRUE, ColumnSet.of(List.of(STATUS, TOTAL)), Map.of()),
                        new DeletePermission(ownedByCaller())))));
    }

    private QueryEngine bulkEngine;

    @Test
    void anArrayBodyInsertsEveryDocumentUnderTheRolePresets() {
        QueryEngine engine = engine();

        var created = call(engine, user("u7"), Method.POST, "", rowsOf(3), true);

        assertThat(created.status()).isEqualTo(201);
        assertThat(list201(created)).hasSize(3).allSatisfy(row -> assertThat(row).containsEntry(OWNER, "u7"));
        assertThat(list201(created)).extracting(row -> row.get(TOTAL)).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(count()).isEqualTo(8);
    }

    @Test
    void aBulkCreateWithoutRepresentationAnswers201WithNoBody() {
        QueryEngine engine = engine();

        var created = call(engine, user("u7"), Method.POST, "", rowsOf(2), false);

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body()).isNull();
        assertThat(count()).isEqualTo(7);
    }

    @Test
    void oneBadDocumentInABulkCreateStoresNoneOfThem() {
        QueryEngine engine = engine();
        List<Map<String, Object>> rows = new ArrayList<>(rowsOf(2));
        rows.add(Map.of(TOTAL, 1, OWNER, "someone-else"));

        assertRefused(call(engine, user("u7"), Method.POST, "", rows, true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u7"), Method.POST, "", List.of(Map.of(TOTAL, 1), Map.of(TOTAL, "five")), true), 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void aBulkBodyThatIsEmptyOrHoldsNonObjectsIsRefused() {
        QueryEngine engine = engine();

        var empty = call(engine, user("u7"), Method.POST, "", List.of(), true);
        assertRefused(empty, 400, BAD_REQUEST);
        assertThat(empty.body().toString()).contains("Empty bulk insert");
        assertRefused(call(engine, user("u7"), Method.POST, "", List.of(Map.of(TOTAL, 1), "text"), true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u7"), Method.POST, "", Arrays.asList(Map.of(TOTAL, 1), null), true), 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(5);
    }

    @Test
    void aBulkCreateOverTheRowCapIsRefusedAndStoresNothing() {
        QueryEngine engine = engine();

        var over = call(engine, service(), Method.POST, "", rowsOf(1001), false);

        assertRefused(over, 400, BAD_REQUEST);
        assertThat(over.body().toString()).contains("Bulk insert exceeds maximum of 1000");
        assertThat(count()).isEqualTo(5);
        assertThat(call(engine, service(), Method.POST, "", rowsOf(1000), false).status()).isEqualTo(201);
        assertThat(count()).isEqualTo(1005);
    }

    @Test
    void aBulkCreateThatWouldReturnMoreRowsThanAReadMayIsRefusedBeforeItWrites() {
        QueryEngine engine = engine();

        var over = call(engine, user("u7"), Method.POST, "", rowsOf(31), true);

        assertRefused(over, 400, BAD_REQUEST);
        assertThat(over.body().toString()).contains("30");
        assertThat(count()).isEqualTo(5);
        assertThat(call(engine, user("u7"), Method.POST, "", rowsOf(30), true).status()).isEqualTo(201);
        assertThat(call(engine, user("u7"), Method.POST, "", rowsOf(31), false).status()).isEqualTo(201);
    }

    @Test
    void aBulkCreateIsRefusedToARoleWithoutTheGrantAndHonoursInsertOnlyRoles() {
        QueryEngine engine = engine();

        assertRefused(call(engine, reader(), Method.POST, "", rowsOf(2), true), 403, DENIED);
        assertRefused(call(engine, WriteDocuments.caller("anon", null), Method.POST, "", rowsOf(2), true), 404, NOT_FOUND);
        var dropped = call(engine, WriteDocuments.caller(DROPBOX, "d1"), Method.POST, "", rowsOf(2), true);
        assertThat(dropped.status()).isEqualTo(201);
        assertThat(dropped.body()).isNull();
        assertThat(count()).isEqualTo(7);
    }

    @Test
    void aBulkCreateWithRepeatedOrTakenIdsStoresNothing() {
        QueryEngine engine = engine();
        String fresh = "65f0c0ffee0000000000b001";

        assertRefused(call(engine, service(), Method.POST, "", List.of(Map.of(ID, fresh), Map.of(ID, fresh)), false), 400, BAD_REQUEST);
        assertRefused(call(engine, service(), Method.POST, "", List.of(Map.of(ID, fresh), Map.of(ID, ID_1)), false), 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(5);
        assertThat(call(engine, service(), Method.POST, "", List.of(Map.of(ID, fresh), Map.of(TOTAL, 1)), false).status()).isEqualTo(201);
        assertThat(count()).isEqualTo(7);
    }

    @Test
    void aPatchByFilterChangesOnlyTheCallersOwnMatchingDocuments() {
        QueryEngine engine = engine();

        var changed = call(engine, user("u1"), Method.PATCH, "total=gte.0&order=", Map.of(STATUS, CLOSED), true);
        assertRefused(changed, 400, BAD_REQUEST);

        changed = call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(STATUS, CLOSED), true);

        assertThat(changed.status()).isEqualTo(200);
        assertThat(list201(changed)).extracting(row -> row.get(ID)).containsExactlyInAnyOrder(ID_1, ID_2);
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo(CLOSED);
        assertThat(stored(ID_2).getString(STATUS)).isEqualTo(CLOSED);
        assertThat(stored(ID_3).getString(STATUS)).isEqualTo("open");
        assertThat(stored(ID_4).getString(STATUS)).isEqualTo("$where");
    }

    @Test
    void aPatchByFilterNeverReachesPastTheRowFilterOrFilterOnAHiddenField() {
        QueryEngine engine = engine();

        var theirs = call(engine, user("u1"), Method.PATCH, "owner=eq.u2", Map.of(STATUS, CLOSED), true);

        assertThat(theirs.status()).isEqualTo(200);
        assertThat(list201(theirs)).isEmpty();
        assertThat(stored(ID_3).getString(STATUS)).isEqualTo("open");
        var hidden = call(engine, user("u1"), Method.PATCH, HIDDEN_FILTER, Map.of(STATUS, CLOSED), true);
        assertRefused(hidden, 400, BAD_REQUEST);
        assertThat(hidden.body().toString()).contains(UNKNOWN_COLUMN).doesNotContain("s1");
        assertRefused(call(engine, user("u1"), Method.PATCH, "or=(total.eq.1)", Map.of(STATUS, CLOSED), true), 400, BAD_REQUEST);
    }

    @Test
    void aPatchByFilterWhereOnlyALaterDocumentFailsTheCheckChangesNoEarlierOne() {
        QueryEngine engine = engine();
        try (var client = backend().client()) {
            client.getDatabase(database()).getCollection(ORDERS).updateOne(eq("_id", new ObjectId(ID_2)),
                    new Document("$set", new Document(STATUS, SHIPPED)));
        }

        var response = call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(TOTAL, 99), true);

        assertRefused(response, 403, "permission_check_failed");
        assertThat(stored(ID_1).getInteger(TOTAL)).isEqualTo(10);
        assertThat(stored(ID_2).getInteger(TOTAL)).isEqualTo(20);
    }

    @Test
    void aPatchByFilterWhoseResultFailsTheCheckForAnyDocumentChangesNone() {
        QueryEngine engine = engine();

        var response = call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(STATUS, SHIPPED), true);

        assertRefused(response, 403, "permission_check_failed");
        assertThat(stored(ID_1).getString(STATUS)).isEqualTo("open");
        assertThat(stored(ID_2).getString(STATUS)).isEqualTo(CLOSED);
    }

    @Test
    void aPatchByFilterNeedsFieldsTheRoleMaySetAndTheGrant() {
        QueryEngine engine = engine();

        assertRefused(call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(OWNER, "u2"), true), 400, BAD_REQUEST);
        assertRefused(call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(), true), 400, BAD_REQUEST);
        assertRefused(call(engine, reader(), Method.PATCH, "total=gte.0", Map.of(TOTAL, 1), true), 403, DENIED);
        assertRefused(call(engine, reader(), Method.DELETE, "total=gte.0", null, true), 403, DENIED);
        assertThat(stored(ID_1).getString(OWNER)).isEqualTo("u1");
    }

    @Test
    void aPatchByFilterWithoutRepresentationAnswers204AndNoMatchIsNotA404() {
        QueryEngine engine = engine();

        assertThat(call(engine, user("u1"), Method.PATCH, "total=gte.0", Map.of(TOTAL, 7), false).status()).isEqualTo(204);
        assertThat(stored(ID_1).getInteger(TOTAL)).isEqualTo(7);
        assertThat(call(engine, user("u1"), Method.PATCH, "total=gt.1000", Map.of(TOTAL, 7), false).status()).isEqualTo(204);
    }

    @Test
    void aDeleteByFilterRemovesOnlyTheCallersOwnMatchingDocuments() {
        QueryEngine engine = engine();

        var removed = call(engine, user("u1"), Method.DELETE, "status=eq.open", null, true);

        assertThat(removed.status()).isEqualTo(200);
        assertThat(list201(removed)).extracting(row -> row.get(ID)).containsExactly(ID_1);
        assertThat(stored(ID_1)).isNull();
        assertThat(stored(ID_2)).isNotNull();
        assertThat(call(engine, user("u1"), Method.DELETE, "owner=eq.u2", null, true).body()).isEqualTo(List.of());
        assertThat(stored(ID_3)).isNotNull();
        assertThat(call(engine, user("u1"), Method.DELETE, "total=gte.0", null, false).status()).isEqualTo(204);
        assertThat(stored(ID_2)).isNull();
        assertThat(count()).isEqualTo(3);
    }

    @Test
    void aWriteByFilterThatReachesMoreThanTheCapChangesNothing() {
        seedMany(1001);

        var patched = call(bulkEngine, user("u1"), Method.PATCH, "total=gte.0", Map.of(STATUS, CLOSED), false);
        var deleted = call(bulkEngine, user("u1"), Method.DELETE, "total=gte.0", null, false);

        assertRefused(patched, 400, BAD_REQUEST);
        assertThat(patched.body().toString()).contains("1000");
        assertRefused(deleted, 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(1001);
        assertThat(call(bulkEngine, user("u1"), Method.DELETE, "total=lt.1000", null, false).status()).isEqualTo(204);
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void aWriteByFilterThatWouldReturnMoreRowsThanAReadMayIsRefusedBeforeItWrites() {
        seedMany(40);

        var patched = call(bulkEngine, user("u1"), Method.PATCH, "total=gte.0", Map.of(STATUS, CLOSED), true);
        var deleted = call(bulkEngine, user("u1"), Method.DELETE, "total=gte.0", null, true);

        assertRefused(patched, 400, BAD_REQUEST);
        assertRefused(deleted, 400, BAD_REQUEST);
        assertThat(count()).isEqualTo(40);
        assertThat(call(bulkEngine, user("u1"), Method.PATCH, "total=gte.0", Map.of(STATUS, CLOSED), false).status()).isEqualTo(204);
        assertThat(call(bulkEngine, user("u1"), Method.DELETE, "total=lt.30", null, true).status()).isEqualTo(200);
        assertThat(count()).isEqualTo(10);
    }

    // OpenAPI

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private Map<String, Object> paths(QueryEngine engine, UserContext who) {
        return map(engine.openApi(who).get("paths"));
    }

    private static Map<String, Object> properties(Map<String, Object> spec, String schema) {
        return map(map(map(map(spec.get("components")).get("schemas")).get(schema)).get("properties"));
    }

    @Test
    void theOpenApiDescribesTheCollectionWithItsFieldsAndOnlyTheMethodsTheRoleHolds() {
        QueryEngine engine = engine();

        Map<String, Object> spec = engine.openApi(user("u1"));

        assertThat(spec).containsEntry("openapi", "3.0.3");
        assertThat(map(spec.get("paths"))).containsOnlyKeys("/orders");
        assertThat(map(map(spec.get("paths")).get("/orders"))).containsOnlyKeys("get", "post", "patch", "delete");
        assertThat(properties(spec, "Orders")).containsOnlyKeys(ID, OWNER, STATUS, TOTAL);
        assertThat(map(properties(spec, "Orders").get(TOTAL))).containsEntry("type", "integer");
        assertThat(map(properties(spec, "Orders").get(OWNER))).containsEntry("type", "string");
    }

    @Test
    void theOpenApiOfAReaderHasGetOnlyAndOfAnInsertOnlyRoleHasPostOnlyTypedByWhatItMaySet() {
        QueryEngine engine = engine();

        Map<String, Object> reading = engine.openApi(reader());
        Map<String, Object> dropping = engine.openApi(WriteDocuments.caller(DROPBOX, "d1"));

        assertThat(map(map(reading.get("paths")).get("/orders"))).containsOnlyKeys("get");
        assertThat(properties(reading, "Orders")).containsKeys("paid", "placedAt");
        assertThat(map(map(dropping.get("paths")).get("/orders"))).containsOnlyKeys("post");
        assertThat(properties(dropping, "Orders")).containsOnlyKeys(STATUS, TOTAL);
    }

    @Test
    void theOpenApiDoesNotLeakACollectionOrAFieldTheCallerCannotReach() {
        QueryEngine engine = engine();

        assertThat(paths(engine, WriteDocuments.caller("anon", null))).isEmpty();
        assertThat(paths(engine, WriteDocuments.caller("stranger", "u1"))).isEmpty();
        String spec = String.valueOf(engine.openApi(user("u1")));
        assertThat(spec).doesNotContain(SECRET).doesNotContain("placedAt");
        assertThat(String.valueOf(engine.openApi(WriteDocuments.caller("anon", null)))).doesNotContain("Orders").doesNotContain(ORDERS);
        assertThat(properties(engine.openApi(service()), "Orders")).containsKeys(SECRET, "paid", "placedAt");
    }

    @Test
    void theOpenApiDocumentsFiltersBulkBodiesAndTheRowCap() {
        QueryEngine engine = engine();

        Map<String, Object> item = map(map(engine.openApi(user("u1")).get("paths")).get("/orders"));
        String text = String.valueOf(item);

        assertThat(text).contains("maxItems=1000").contains("At least one filter is required").contains("status").contains("total");
        assertThat(String.valueOf(map(item.get("patch")).get("parameters"))).contains("name=total");
        assertThat(String.valueOf(map(item.get("get")).get("parameters"))).contains("name=limit");
    }
}
