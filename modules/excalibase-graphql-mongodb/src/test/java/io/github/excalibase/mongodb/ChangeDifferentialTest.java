package io.github.excalibase.mongodb;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.mongodb.MongoClientSettings;
import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.FieldType;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.Rule;
import io.github.excalibase.rls.RuleOperator;
import io.github.excalibase.rls.UserContext;
import org.bson.Document;
import org.bson.codecs.DocumentCodec;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A change reaches a subscriber exactly when a read would return its document. For every operator on every declared
 * type, as an ALLOW and as a DENY, the documents the database's own read keeps are compared with the inserts the
 * change filter delivers, each image sent the way the watcher sends it (canonical extended JSON). The documents hold
 * every type in every field, a stored null, a missing field and arrays. The only allowed difference: a document whose
 * judged field holds NaN, or a decimal judged by membership, is never delivered, which may keep back a document a read
 * returns, never the reverse.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ChangeDifferentialTest {

    private static final String COLLECTION = "change_t";
    private static final String OID_A = "65a000000000000000000001";
    private static final String OID_B = "65a000000000000000000002";
    private static final String DAY = "2026-01-01T00:00:00Z";
    private static final String TWO_POW_53_PLUS_ONE = "9007199254740993";
    private static final String CURRENT_USER = "{{currentUserId}}";
    private static final String INSERT = "INSERT";
    private static final List<String> FIELDS = List.of("s", "o", "i", "l", "d", "b", "t");
    private static final ObjectReader WATCHER_JSON = new ObjectMapper().readerFor(Object.class)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final DocumentCodec STORED = new DocumentCodec(MongoClientSettings.getDefaultCodecRegistry());
    private static final JsonWriterSettings CANONICAL = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build();

    private final List<Document> stored = new ArrayList<>();
    private final Map<Integer, String> nanField = new LinkedHashMap<>();
    private final Map<Integer, String> decimalField = new LinkedHashMap<>();
    private PipelineRunner runner;

    abstract Backend backend();

    /** @param membership the rule is an IN or NOT IN, which never judges a decimal */
    record Case(String label, List<Policy> policies, Set<String> judged, boolean membership) {
        @Override public String toString() { return label; }
    }

    @BeforeAll
    void seed() {
        Backend backend = backend();
        String database = "change_diff_" + backend.name();
        List<Document> documents = documents();
        backend.seed(database, COLLECTION, documents);
        runner = new DriverPipelineRunner(backend.uri(), database, 10_000, backend.sslContext());
        stored.addAll(runner.run(COLLECTION, List.of(new Document("$sort", new Document("_id", 1)))));
        assertThat(stored).hasSize(documents.size());
    }

    @AfterAll
    void close() {
        if (runner != null) {
            runner.close();
        }
    }

    /** Every probe value in every field, one field per document, plus one document with no field at all. */
    private List<Document> documents() {
        List<Document> documents = new ArrayList<>();
        documents.add(new Document("_id", 0));
        int id = 1;
        for (String field : FIELDS) {
            for (Object value : probes()) {
                if (value instanceof Double number && number.isNaN()) {
                    nanField.put(id, field);
                }
                if (value instanceof Decimal128) {
                    decimalField.put(id, field);
                }
                documents.add(new Document("_id", id++).append(field, value));
            }
        }
        return documents;
    }

    private static List<Object> probes() {
        return Arrays.asList(null, "m", "a", "z", "", "M", "ma", "am", "m\nx", "é", "😀", "5", "true", OID_A,
                5, 4, 7, 1, 10, -1, 0, 5L, Long.parseLong(TWO_POW_53_PLUS_ONE), 9007199254740992L,
                5.0, 5.5, 4.999, -0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN,
                new Decimal128(5), Decimal128.parse("5.5"), Decimal128.parse("-0"),
                true, false, Date.from(Instant.parse(DAY)), Date.from(Instant.parse("2025-06-01T00:00:00Z")),
                Date.from(Instant.parse("2027-06-01T00:00:00Z")), new ObjectId(OID_A), new ObjectId(OID_B),
                List.of(5), List.of("m"), Arrays.asList(1, null), List.of(), List.of(List.of(5)), new Document("x", 1));
    }

    private static Map<String, FieldKind> fields() {
        Map<String, FieldKind> fields = new LinkedHashMap<>();
        fields.put("s", FieldKind.STRING);
        fields.put("o", FieldKind.OBJECT_ID);
        fields.put("i", FieldKind.INT);
        fields.put("l", FieldKind.LONG);
        fields.put("d", FieldKind.DOUBLE);
        fields.put("b", FieldKind.BOOLEAN);
        fields.put("t", FieldKind.DATETIME);
        return fields;
    }

    private static Policy policy(PolicyEffect effect, LogicOperator logic, Rule... rules) {
        return new Policy("p-" + effect, "p", COLLECTION, effect, Operation.ALL, logic, 0, true, List.of(rules),
                List.of(Assignment.all()));
    }

    /** Each operator with each value: a list for IN and NOT IN, a single value otherwise, none for a null test. */
    private static Stream<Rule> rules(String field, FieldType type, RuleOperator[] operators, List<String> values, String list) {
        return Arrays.stream(operators).flatMap(operator -> switch (operator) {
            case IS_NULL, IS_NOT_NULL -> Stream.of(new Rule(field, type, operator, null));
            case IN, NOT_IN -> Stream.of(new Rule(field, type, operator, list));
            default -> values.stream().map(value -> new Rule(field, type, operator, value));
        });
    }

    private static final RuleOperator[] ORDERED = {RuleOperator.EQ, RuleOperator.NEQ, RuleOperator.GT, RuleOperator.GTE,
            RuleOperator.LT, RuleOperator.LTE, RuleOperator.IN, RuleOperator.NOT_IN, RuleOperator.IS_NULL,
            RuleOperator.IS_NOT_NULL};
    private static final RuleOperator[] EQUALITY = {RuleOperator.EQ, RuleOperator.NEQ, RuleOperator.IN,
            RuleOperator.NOT_IN, RuleOperator.IS_NULL, RuleOperator.IS_NOT_NULL};
    private static final RuleOperator[] TEXT = {RuleOperator.LIKE, RuleOperator.NOT_LIKE};

    static Stream<Case> cases() {
        Stream<Rule> rules = Stream.of(
                rules("s", FieldType.STRING, ORDERED, List.of("m", ""), "a,m"),
                rules("s", FieldType.STRING, TEXT, List.of("m%", "%a", "_", "m_x", "%"), null),
                rules("s", FieldType.STRING, new RuleOperator[] {RuleOperator.EQ, RuleOperator.NEQ, RuleOperator.LIKE,
                        RuleOperator.IN}, List.of(CURRENT_USER), CURRENT_USER),
                rules("o", FieldType.STRING, EQUALITY, List.of(OID_A), OID_A + "," + OID_B),
                rules("i", FieldType.INTEGER, ORDERED, List.of("5", "0"), "1,5"),
                rules("l", FieldType.LONG, ORDERED, List.of("5", "9007199254740992", TWO_POW_53_PLUS_ONE), "5," + TWO_POW_53_PLUS_ONE),
                rules("d", FieldType.DOUBLE, ORDERED, List.of("5", "5.5", "-0.0"), "5,5.5"),
                rules("b", FieldType.BOOLEAN, EQUALITY, List.of("true", "false"), "true"),
                rules("t", FieldType.DATETIME, ORDERED, List.of(DAY), DAY + ",2027-06-01T00:00:00Z")).flatMap(stream -> stream);
        List<Case> cases = new ArrayList<>();
        rules.forEach(rule -> {
            String label = rule.field() + " " + rule.operator() + " " + rule.value();
            Set<String> judged = Set.of(rule.field());
            boolean membership = rule.operator() == RuleOperator.IN || rule.operator() == RuleOperator.NOT_IN;
            cases.add(new Case("ALLOW " + label, List.of(policy(PolicyEffect.ALLOW, LogicOperator.AND, rule)), judged,
                    membership));
            cases.add(new Case("DENY " + label, List.of(policy(PolicyEffect.ALLOW, LogicOperator.AND,
                    new Rule("id", FieldType.INTEGER, RuleOperator.IS_NOT_NULL, null)),
                    policy(PolicyEffect.DENY, LogicOperator.AND, rule)), judged, membership));
        });
        cases.add(new Case("OR across types", List.of(policy(PolicyEffect.ALLOW, LogicOperator.OR,
                new Rule("i", FieldType.INTEGER, RuleOperator.GT, "4"), new Rule("s", FieldType.STRING, RuleOperator.EQ, "m"))),
                Set.of("i", "s"), false));
        cases.add(new Case("AND across types", List.of(policy(PolicyEffect.ALLOW, LogicOperator.AND,
                new Rule("i", FieldType.INTEGER, RuleOperator.IS_NULL, null), new Rule("d", FieldType.DOUBLE, RuleOperator.NEQ, "5"))),
                Set.of("i", "d"), false));
        return cases.stream();
    }

    static Stream<Arguments> caseByCaller() {
        return cases().flatMap(c -> Stream.of("m", "").map(uid -> Arguments.of(c, uid)));
    }

    @ParameterizedTest(name = "{0} as {1}")
    @MethodSource("caseByCaller")
    void aChangeIsDeliveredExactlyWhenAReadReturnsItsDocument(Case testCase, String uid) throws Exception {
        UserContext caller = Fixtures.caller(uid.isEmpty() ? null : uid);
        Catalog catalog = Catalog.of(new CollectionDef(COLLECTION, FieldKind.INT, fields()));
        RowSecurity security = new RowSecurity(catalog, testCase.policies());

        Set<Integer> read = new TreeSet<>(readIds(security, caller));
        Set<Integer> delivered = new TreeSet<>(deliveredIds(catalog, security, caller));

        Set<Integer> heldBack = new TreeSet<>(read);
        heldBack.removeAll(delivered);
        assertThat(delivered).as("delivered but not readable").isSubsetOf(read);
        assertThat(heldBack).as("readable but not delivered").allMatch(id -> unjudged(testCase, id));
    }

    /** A NaN in a judged field, or a decimal in a field judged by membership: never delivered, by design. */
    private boolean unjudged(Case testCase, int id) {
        boolean nan = nanField.containsKey(id) && testCase.judged().contains(nanField.get(id));
        boolean decimal = testCase.membership() && decimalField.containsKey(id) && testCase.judged().contains(decimalField.get(id));
        return nan || decimal;
    }

    private List<Integer> readIds(RowSecurity security, UserContext caller) {
        Cond filter = security.filter(COLLECTION, caller, Operation.SELECT);
        return runner.run(COLLECTION, List.of(new Document("$match", filter.doc()), new Document("$project", new Document("_id", 1))))
                .stream().map(doc -> doc.getInteger("_id")).toList();
    }

    private List<Integer> deliveredIds(Catalog catalog, RowSecurity security, UserContext caller) throws Exception {
        MongoQueryEngine engine = new MongoQueryEngine(catalog, security, new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), new FakeRunner(), MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(30, 100));
        ChangeFilter filter = engine.changes(COLLECTION, caller).orElse(null);
        List<Integer> delivered = new ArrayList<>();
        if (filter == null) {
            return delivered;
        }
        for (Document document : stored) {
            Map<String, Object> image = WATCHER_JSON.readValue(document.toJson(CANONICAL, STORED));
            if (filter.render(INSERT, image, (sql, params) -> false).isPresent()) {
                delivered.add(document.getInteger("_id"));
            }
        }
        return delivered;
    }
}
