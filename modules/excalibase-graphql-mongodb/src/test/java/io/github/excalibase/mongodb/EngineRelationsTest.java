package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.FieldType;
import io.github.excalibase.rls.Rule;
import io.github.excalibase.rls.ColumnPolicy;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.MaskMode;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.RuleOperator;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.excalibase.mongodb.Fixtures.policy;
import static io.github.excalibase.mongodb.Fixtures.rule;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Relations between collections against a real database: an id (or an array of ids) held by one document is followed
 * as a nested field, and every hop is judged by the target collection's own rules.
 */
abstract class EngineRelationsTest {

    private static final String USERS = "users";
    private static final String ORDERS = "orders";
    private static final String NAME = "name";
    private static final String TOTAL = "total";
    private static final String CUSTOMER = "customer";
    private static final String CUSTOMER_ID = "customerId";
    private static final String TAG_IDS = "tagIds";
    private static final String TAGS = "tags";
    private static final String LABEL = "label";
    private static final String TO = "to";
    private static final String FIELD = "field";
    private static final String STATE = "state";
    private static final String ACTIVE = "active";
    private static final String ANN = "Ann";
    private static final String DEPTH = "depth";
    private static final String BY_TOTAL = "orders(orderBy: [{field: total}])";
    private static final String BIO = "bio";
    private static final String PROFILE = "profile";

    private static final ObjectId U1 = new ObjectId("65f0c0ffee0000000000b001");
    private static final ObjectId U2 = new ObjectId("65f0c0ffee0000000000b002");
    private static final ObjectId U3 = new ObjectId("65f0c0ffee0000000000b003");
    private static final ObjectId U_GONE = new ObjectId("65f0c0ffee0000000000b0ff");
    private static final ObjectId P1 = new ObjectId("65f0c0ffee0000000000c001");
    private static final ObjectId P2 = new ObjectId("65f0c0ffee0000000000c002");
    private static final ObjectId T1 = new ObjectId("65f0c0ffee0000000000d001");
    private static final ObjectId T2 = new ObjectId("65f0c0ffee0000000000d002");
    private static final ObjectId T_GONE = new ObjectId("65f0c0ffee0000000000d0ff");

    private QueryEngine serving;

    abstract Backend backend();

    @AfterEach
    void closeEngine() {
        if (serving != null) {
            serving.close();
        }
    }

    private String database() {
        return "t_" + getClass().getSimpleName().toLowerCase();
    }

    private static Map<String, Object> collection(String name, Map<String, Object> fields, Map<String, Object> relations) {
        Map<String, Object> declared = new HashMap<>();
        declared.put("name", name);
        declared.put("fields", fields);
        declared.put("relations", relations);
        return declared;
    }

    private QueryEngine engine(List<ColumnPolicy> columnPolicies, Integer hops) {
        return engine(columnPolicies, hops, List.of());
    }

    private QueryEngine engine(List<ColumnPolicy> columnPolicies, Integer hops, List<Policy> more) {
        Map<String, Object> settings = settings(hops);
        Policy activeUsers = policy(USERS, PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND,
                rule(STATE, RuleOperator.EQ, ACTIVE));
        List<Policy> policies = new java.util.ArrayList<>(List.of(activeUsers));
        policies.addAll(more);
        settings.put("policies", policies);
        settings.put("columnPolicies", columnPolicies);
        settings.put("openCollections", List.of("profiles", ORDERS, TAGS));
        return start(settings);
    }

    /** The same data served under a permission document instead of policies. */
    private QueryEngine permissionEngine() {
        Map<String, Object> settings = settings(null);
        SelectPermission slim = new SelectPermission(BoolExp.TRUE, ColumnSet.of(List.of("id", TOTAL)), null, false);
        SelectPermission wide = new SelectPermission(BoolExp.TRUE, ColumnSet.of(List.of("id", TOTAL, TAG_IDS)), null, false);
        SelectPermission all = new SelectPermission(BoolExp.TRUE, ColumnSet.ALL, null, false);
        List<TablePermissions> tables = new java.util.ArrayList<>();
        for (String role : List.of("slim", "wide")) {
            tables.add(grant(ORDERS, role, "slim".equals(role) ? slim : wide));
            for (String other : List.of(USERS, "profiles", TAGS)) {
                tables.add(grant(other, role, all));
            }
        }
        settings.put("permissions", WriteDocuments.document(tables.toArray(new TablePermissions[0])));
        return start(settings);
    }

    private TablePermissions grant(String collection, String role, SelectPermission select) {
        return new TablePermissions(database() + "." + collection, role, Optional.of(select), Optional.empty(), Optional.empty(),
                Optional.empty());
    }

    private Map<String, Object> settings(Integer hops) {
        backend().seed(database(), USERS, List.of(
                new Document("_id", U1).append(NAME, ANN).append(STATE, ACTIVE).append("profileId", P1),
                new Document("_id", U2).append(NAME, "Bob").append(STATE, "blocked").append("profileId", P2),
                new Document("_id", U3).append(NAME, "Cy").append(STATE, ACTIVE)));
        backend().seed(database(), "profiles", List.of(
                new Document("_id", P1).append(BIO, "likes tea"), new Document("_id", P2).append(BIO, "likes coffee")));
        backend().seed(database(), ORDERS, List.of(
                new Document("_id", new ObjectId("65f0c0ffee0000000000a001")).append(CUSTOMER_ID, U1).append(TOTAL, 10)
                        .append(TAG_IDS, List.of(T1, T2)),
                new Document("_id", new ObjectId("65f0c0ffee0000000000a002")).append(CUSTOMER_ID, U2).append(TOTAL, 20)
                        .append(TAG_IDS, List.of(T2)),
                new Document("_id", new ObjectId("65f0c0ffee0000000000a003")).append(CUSTOMER_ID, U1).append(TOTAL, 30)
                        .append(TAG_IDS, List.of(T_GONE)),
                new Document("_id", new ObjectId("65f0c0ffee0000000000a004")).append(CUSTOMER_ID, U_GONE).append(TOTAL, 40)
                        .append(TAG_IDS, List.of())));
        backend().seed(database(), TAGS, List.of(
                new Document("_id", T1).append(LABEL, "red"), new Document("_id", T2).append(LABEL, "blue")));
        Map<String, Object> settings = new HashMap<>();
        settings.put("uri", backend().uri());
        settings.put("database", database());
        settings.put("collections", List.of(
                collection(USERS, Map.of(NAME, "string", STATE, "string", "profileId", "objectId"), Map.of(
                        PROFILE, Map.of(TO, "profiles", FIELD, "profileId"),
                        ORDERS, Map.of(TO, ORDERS, "mappedBy", CUSTOMER_ID))),
                collection("profiles", Map.of(BIO, "string"), Map.of()),
                collection(ORDERS, Map.of(CUSTOMER_ID, "objectId", TOTAL, "int"), Map.of(
                        CUSTOMER, Map.of(TO, USERS, FIELD, CUSTOMER_ID),
                        TAGS, Map.of(TO, TAGS, FIELD, TAG_IDS, "array", true))),
                collection(TAGS, Map.of(LABEL, "string"), Map.of())));
        if (hops != null) {
            settings.put("maxRelationDepth", hops);
        }
        if (backend().sslContext() != null) {
            settings.put("sslContext", backend().sslContext());
        }
        return settings;
    }

    private QueryEngine start(Map<String, Object> settings) {
        QueryEngine started = new MongoQueryEngineProvider().create(settings);
        serving = started;
        return started;
    }

    private QueryEngine engine() {
        return engine(List.of(), null);
    }

    private Map<String, Object> run(QueryEngine engine, String query) {
        return engine.execute(query, Map.of(), Fixtures.caller("anyone"));
    }

    @SuppressWarnings("unchecked")
    private static List<Object> column(List<Map<String, Object>> rows, String field, String inner) {
        return rows.stream().map(row -> {
            Object value = row.get(field);
            return value instanceof Map<?, ?> map ? map.get(inner) : value;
        }).toList();
    }

    /** The values of one field across the members of a nested list. */
    private static List<Object> inside(Object list, String field) {
        return ((List<?>) list).stream().<Object>map(member -> ((Map<?, ?>) member).get(field)).toList();
    }

    @Test
    void aReferenceIsFollowedToTheOneDocumentItNames() {
        var rows = AbstractEngineTest.rows(run(engine(), "{ " + BY_TOTAL + " { total customer { name } } }"), ORDERS);

        assertThat(column(rows, CUSTOMER, NAME)).containsExactly(ANN, null, ANN, null);
    }

    @Test
    void aOneToOneReferenceIsFollowed() {
        var rows = AbstractEngineTest.rows(run(engine(), "{ users(orderBy: [{field: name}]) { name profile { bio } } }"), USERS);

        assertThat(column(rows, NAME, null)).containsExactly(ANN, "Cy");
        assertThat(column(rows, PROFILE, BIO)).containsExactly("likes tea", null);
    }

    @Test
    void theOtherSideOfAReferenceIsAListOfTheDocumentsThatPointAtThisOne() {
        var rows = AbstractEngineTest.rows(run(engine(),
                "{ users(orderBy: [{field: name}]) { name orders { total } } }"), USERS);

        assertThat(rows).hasSize(2);
        assertThat(inside(rows.get(0).get(ORDERS), TOTAL)).containsExactly(10, 30);
        assertThat((List<?>) rows.get(1).get(ORDERS)).isEmpty();
    }

    @Test
    void anArrayOfIdsIsFollowedInItsOwnOrderAndAMissingMemberIsLeftOut() {
        var rows = AbstractEngineTest.rows(run(engine(), "{ " + BY_TOTAL + " { tags { label } } }"), ORDERS);

        assertThat(rows.stream().map(row -> inside(row.get(TAGS), LABEL)).toList())
                .containsExactly(List.of("red", "blue"), List.of("blue"), List.of(), List.of());
    }

    @Test
    void aReferenceToAMissingDocumentIsNull() {
        var rows = AbstractEngineTest.rows(run(engine(), "{ " + BY_TOTAL + " { total customer { id } } }"), ORDERS);

        assertThat(rows).hasSize(4);
        assertThat(rows.get(3).get(CUSTOMER)).isNull();
    }

    @Test
    void theTargetCollectionsOwnRulesStillFilterTheFollowedDocument() {
        QueryEngine engine = engine();

        var rows = AbstractEngineTest.rows(run(engine, "{ " + BY_TOTAL + " { customer { name state } } }"), ORDERS);

        assertThat(column(rows, CUSTOMER, STATE)).doesNotContain("blocked");
        assertThat(rows.get(1).get(CUSTOMER)).isNull();
        assertThat(AbstractEngineTest.rows(run(engine, "{ users { name } }"), USERS)).extracting(row -> row.get(NAME))
                .doesNotContain("Bob");
    }

    @Test
    void twoHopsAreFollowed() {
        var rows = AbstractEngineTest.rows(run(engine(), "{ " + BY_TOTAL + " { customer { orders { total } } } }"), ORDERS);

        assertThat(rows).isNotNull().hasSize(4);
        Map<?, ?> first = (Map<?, ?>) rows.get(0).get(CUSTOMER);
        assertThat(inside(first.get(ORDERS), TOTAL)).containsExactly(10, 30);
    }

    @Test
    void moreHopsThanTheCapAreRefused() {
        Map<String, Object> response = run(engine(), "{ orders { customer { orders { customer { name } } } } }");

        assertThat(AbstractEngineTest.error(response)).containsIgnoringCase(DEPTH);
    }

    @Test
    void theCapIsASettingAndOneHopStopsTheSecond() {
        QueryEngine one = engine(List.of(), 1);

        assertThat(AbstractEngineTest.error(run(one, "{ orders { customer { name } } }"))).isNull();
        assertThat(AbstractEngineTest.error(run(one, "{ orders { customer { orders { total } } } }"))).containsIgnoringCase(DEPTH);
    }

    @Test
    void aRelationWhoseReferenceColumnIsHiddenIsNotInTheSchema() {
        ColumnPolicy hide = new ColumnPolicy("c1", "hide", ORDERS, Set.of(CUSTOMER_ID), Operation.ALL, MaskMode.HIDE, null,
                null, 0, true, List.of(Assignment.all()));
        QueryEngine engine = engine(List.of(hide), null);

        assertThat(AbstractEngineTest.error(run(engine, "{ orders { customer { name } } }"))).isNotNull();
        assertThat(AbstractEngineTest.error(run(engine, "{ orders { tags { label } } }"))).isNull();
    }

    @Test
    void aRelationWhoseArrayColumnIsHiddenIsNotInTheSchema() {
        ColumnPolicy hide = new ColumnPolicy("c1", "hide", ORDERS, Set.of(TAG_IDS), Operation.ALL, MaskMode.HIDE, null,
                null, 0, true, List.of(Assignment.all()));

        assertThat(AbstractEngineTest.error(run(engine(List.of(hide), null), "{ orders { tags { label } } }"))).isNotNull();
    }

    /** Profiles are for staff only: the callers of these tests hold no role. */
    private static Policy staffOnlyProfiles() {
        return new Policy("p-staff", "staff", "profiles", PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND, 0, true,
                List.of(rule(BIO, RuleOperator.NEQ, "none")), List.of(Assignment.role("staff")));
    }

    @Test
    void aRelationToACollectionTheCallerCannotReadIsNotInTheSchema() {
        QueryEngine engine = engine(List.of(), null, List.of(staffOnlyProfiles()));

        assertThat(AbstractEngineTest.error(run(engine, "{ users { profile { bio } } }"))).isNotNull();
        assertThat(AbstractEngineTest.error(run(engine, "{ profiles { bio } }"))).isNotNull();
        assertThat(AbstractEngineTest.error(run(engine, "{ users { name orders { total } } }"))).isNull();
    }

    @Test
    void restRefusesToEmbedACollectionTheCallerCannotRead() {
        QueryEngine engine = engine(List.of(), null, List.of(staffOnlyProfiles()));

        DocumentRestResponse response = engine.rest(new DocumentRestRequest(Method.GET, USERS,
                Map.of("select", List.of("name,profile(bio)")), null, false), Fixtures.caller("anyone"));

        assertThat(response.status()).isEqualTo(400);
    }

    @Test
    void twoAliasesOfOneRelationEachGetTheirOwnFields() {
        var rows = AbstractEngineTest.rows(run(engine(),
                "{ orders(orderBy: [{field: total}], limit: 1) { a: customer { name } b: customer { id } } }"), ORDERS);

        assertThat(rows).hasSize(1);
        assertThat(new java.util.ArrayList<Object>(((Map<?, ?>) rows.getFirst().get("a")).keySet())).containsExactly(NAME);
        assertThat(new java.util.ArrayList<Object>(((Map<?, ?>) rows.getFirst().get("b")).keySet())).containsExactly("id");
    }

    @Test
    void aColumnListThatLeavesOutTheArrayOfIdsHidesTheRelationItFeeds() {
        QueryEngine engine = permissionEngine();
        var slim = WriteDocuments.caller("slim", "u");
        var wide = WriteDocuments.caller("wide", "u");

        assertThat(AbstractEngineTest.error(engine.execute("{ orders { tags { id label } } }", Map.of(), slim))).isNotNull();
        assertThat(AbstractEngineTest.error(engine.execute("{ orders { total } }", Map.of(), slim))).isNull();
        assertThat(AbstractEngineTest.error(engine.execute("{ orders { tags { id label } } }", Map.of(), wide))).isNull();
        DocumentRestResponse embed = engine.rest(new DocumentRestRequest(Method.GET, ORDERS,
                Map.of("select", List.of("total,tags(label)")), null, false), slim);
        assertThat(embed.status()).isEqualTo(400);
    }

    @Test
    void aMaskedReferenceColumnTakesTheRelationOutOfTheSchemaOnBothSides() {
        ColumnPolicy mask = new ColumnPolicy("c1", "null", ORDERS, Set.of(CUSTOMER_ID), Operation.ALL, MaskMode.NULL, null,
                null, 0, true, List.of(Assignment.all()));
        QueryEngine engine = engine(List.of(mask), null);

        assertThat(AbstractEngineTest.error(run(engine, "{ orders { customer { name } } }"))).isNotNull();
        assertThat(AbstractEngineTest.error(run(engine, "{ users { orders { total } } }"))).isNotNull();
        assertThat(AbstractEngineTest.error(run(engine, "{ orders { tags { label } } }"))).isNull();
    }

    @Test
    void aMaskedArrayColumnTakesTheRelationOutOfTheSchema() {
        ColumnPolicy mask = new ColumnPolicy("c1", "null", ORDERS, Set.of(TAG_IDS), Operation.ALL, MaskMode.NULL, null,
                null, 0, true, List.of(Assignment.all()));

        assertThat(AbstractEngineTest.error(run(engine(List.of(mask), null), "{ orders { tags { label } } }"))).isNotNull();
    }

    @Test
    void aHiddenColumnOnTheOtherSideTakesTheReverseRelationOutOfTheSchema() {
        ColumnPolicy hide = new ColumnPolicy("c1", "hide", ORDERS, Set.of(CUSTOMER_ID), Operation.ALL, MaskMode.HIDE, null,
                null, 0, true, List.of(Assignment.all()));

        assertThat(AbstractEngineTest.error(run(engine(List.of(hide), null), "{ users { orders { total } } }"))).isNotNull();
    }

    @Test
    void theRowFilterOfTheTargetAppliesToTheDocumentsThatPointAtThisOne() {
        Policy bigOrders = policy(ORDERS, PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND,
                new Rule(TOTAL, FieldType.INTEGER, RuleOperator.GT, "15"));
        QueryEngine engine = engine(List.of(), null, List.of(bigOrders));

        var rows = AbstractEngineTest.rows(run(engine, "{ users(orderBy: [{field: name}]) { name orders { total } } }"), USERS);

        assertThat(inside(rows.get(0).get(ORDERS), TOTAL)).containsExactly(30);
    }

    private DocumentRestResponse get(String collection, String select) {
        return engine().rest(new DocumentRestRequest(Method.GET, collection,
                Map.of("select", List.of(select), "order", List.of(collection.equals(ORDERS) ? "total" : "name")), null, false),
                Fixtures.caller("anyone"));
    }

    @Test
    void restEmbedsARelationWithTheSameRules() {
        DocumentRestResponse response = get(ORDERS, "total,customer(name),tags(label)");

        assertThat(response.status()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.body();
        assertThat(column(rows, CUSTOMER, NAME)).containsExactly(ANN, null, ANN, null);
        assertThat(rows.getFirst()).containsOnlyKeys(TOTAL, CUSTOMER, TAGS);
    }

    @Test
    void restEmbedsTwoHops() {
        DocumentRestResponse response = get(USERS, "name,orders(total,customer(name))");

        assertThat(response.status()).isEqualTo(200);
    }

    @Test
    void restRefusesAnEmbedThatIsNotARelation() {
        assertThat(get(ORDERS, "total(name)").status()).isEqualTo(400);
        assertThat(get(ORDERS, "nope(name)").status()).isEqualTo(400);
        assertThat(get(ORDERS, "customer(secret)").status()).isEqualTo(400);
        assertThat(get(ORDERS, "customer()").status()).isEqualTo(400);
        assertThat(get(ORDERS, "customer(name").status()).isEqualTo(400);
    }

    @Test
    void restRefusesMoreHopsThanTheCap() {
        assertThat(get(ORDERS, "customer(orders(customer(name)))").status()).isEqualTo(400);
    }
}
