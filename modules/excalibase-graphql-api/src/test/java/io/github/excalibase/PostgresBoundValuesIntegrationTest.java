package io.github.excalibase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** EXC-1450: the values one request may bind are bounded, over HTTP against a real database. */
class PostgresBoundValuesIntegrationTest extends EngineIntegrationTest {

    static final String PROJECT = "test-proj";
    private static final String ROOT = "publicBounded";
    private static final String TYPE = "PublicBounded";
    /** 65,534 values, one statement. */
    private static final int LARGEST_BULK_INSERT = 32_767;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final String REFUSED = "more values than one request may";


    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    public Map<String, String> getProperties() {
        database.start();
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE bounded (id integer PRIMARY KEY, name varchar(20), doc jsonb)");
            statement.execute("INSERT INTO bounded VALUES (1, 'seeded')");
            statement.execute("CREATE TYPE mood AS ENUM ('sad','ok','happy')");
            statement.execute("CREATE TABLE every_type (id integer PRIMARY KEY" + EVERY_TYPE.entrySet().stream()
                    .map(each -> ", c_" + each.getKey().replaceAll("\\W", "_") + " " + each.getKey()).collect(Collectors.joining()) + ")");
            statement.execute("INSERT INTO every_type SELECT g" + EVERY_TYPE.values().stream().map(value -> ", " + value)
                    .collect(Collectors.joining()) + " FROM generate_series(1, 300) g");
            statement.execute("CREATE MATERIALIZED VIEW every_kept AS SELECT * FROM every_type");
            statement.execute("CREATE TABLE unindexed (ref integer, name text)");
            statement.execute("INSERT INTO unindexed SELECT g, 'n'||g FROM generate_series(1, 200000) g");
            statement.execute("ANALYZE unindexed");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return EngineProperties.postgres(database, PROJECT);
    }

    private HttpAnswer post(String query, Map<String, Object> variables) {
        try {
            String body = MAPPER.writeValueAsString(Map.of("query", query, "variables", variables));
            return assertTimeoutPreemptively(LIMIT, () -> http.post("/" + PROJECT + "/graphql", body,
                    "Content-Type", "application/json"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String reads(int fields) {
        return "query($w: " + TYPE + "WhereInput) { " + IntStream.range(0, fields)
                .mapToObj(i -> "a" + i + ": " + ROOT + "(where: $w) { id name }")
                .collect(Collectors.joining(" ")) + " }";
    }

    static Map<String, Object> idsIn(int count) {
        return Map.of("w", Map.of("id", Map.of("in", IntStream.range(0, count).boxed().toList())));
    }

    private static Map<String, Object> manyTerms() {
        return Map.of("w", Map.of("or", Collections.nCopies(4000, Map.of("id", Map.of("eq", 1)))));
    }

    private void assertRefused(HttpAnswer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains(REFUSED).doesNotContain("Exception");
    }

    private static void assertSeededRowAnswered(HttpAnswer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("seeded").doesNotContain("\"errors\"");
    }

    @Test
    void oneListReusedByManyFieldsIsRefused() {
        assertRefused(post(reads(100), manyTerms()));
    }

    @Test
    void theSameRequestManyTimesAtOnceIsRefusedAndOthersAreAnswered() {
        String query = reads(100);
        assertTimeoutPreemptively(LIMIT, () -> assertThat(IntStream.range(0, 8).parallel()
                .map(i -> post(query, manyTerms()).status()).boxed()).containsOnly(400));
        assertSeededRowAnswered(post(reads(1), idsIn(2)));
    }

    @Test
    void fiveThousandIdsInOneListAreAnswered() {
        assertSeededRowAnswered(post(reads(1), idsIn(5000)));
    }

    @Test
    void aPageWhoseThirtyFieldsShareOneFilterIsAnswered() {
        assertSeededRowAnswered(post(reads(30), idsIn(100)));
    }

    @Test
    void anEmptyListIsAnswered() {
        HttpAnswer answer = post(reads(30), idsIn(0));
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).doesNotContain("\"errors\"");
    }

    @Test
    void theLargestBulkInsertStillWritesItsRows() {
        List<Map<String, Object>> rows = IntStream.range(0, LARGEST_BULK_INSERT)
                .mapToObj(i -> Map.<String, Object>of("id", 1000 + i, "name", "bulk")).toList();
        HttpAnswer answer = post("mutation($r: [" + TYPE + "CreateInput!]!) { createMany" + TYPE
                + "(inputs: $r) { id } }", Map.of("r", rows));
        assertThat(answer.status()).as(answer.body().substring(0, Math.min(300, answer.body().length())))
                .isEqualTo(200);
        assertThat(answer.body()).doesNotContain("\"errors\"").contains(String.valueOf(999 + LARGEST_BULK_INSERT));
    }

    @Test
    void emptyListsReusedByManyFieldsAreRefused() {
        assertRefused(post(reads(240), emptyLists("doc", "contains")));
    }

    @Test
    void aListWhereOneValueIsMeantIsRefused() {
        HttpAnswer answer = post(reads(240), emptyLists("name", "like"));
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("takes one value, not a list or object")
                .doesNotContain("\"data\"", "Exception");
    }

    private static Map<String, Object> emptyLists(String column, String operator) {
        return Map.of("w", Map.of(column, Map.of(operator, Collections.nCopies(1_000_000, List.of()))));
    }

    @Test
    void aLongCursorUsedByManyFieldsIsRefused() {
        String json = "[\"" + "x".repeat(3_000_000) + "\",1]";
        String cursor = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        String query = "query($c: String) { " + IntStream.range(0, 240)
                .mapToObj(i -> "a" + i + ": " + ROOT
                        + "Connection(first: 1, orderBy: { name: ASC }, after: $c) { edges { node { id } } }")
                .collect(Collectors.joining(" ")) + " }";
        assertRefused(post(query, Map.of("c", cursor)));
    }

    @Test
    void anOrdinaryRequestAfterARefusedOneIsAnswered() {
        post(reads(100), manyTerms());
        assertSeededRowAnswered(post(reads(30), idsIn(100)));
    }
    @Test
    void moreFiltersThanOneStatementTakesAreRefused() {
        HttpAnswer answer = post(reads(1), Map.of("w", Map.of("or", Collections.nCopies(70_000, Map.of("id", Map.of("eq", 1))))));
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains("more values than one request may");
    }

    /** Every list the server could be sent when each item was a parameter, and no more. */
    @Test
    void asManyListItemsAsOneStatementTakesAreAnsweredAndOneMoreIsRefused() {
        assertSeededRowAnswered(post(reads(1), idsIn(65_535)));
        assertSeededRowAnswered(post(reads(39), idsIn(1_680)));
        for (HttpAnswer refused : List.of(post(reads(1), idsIn(65_536)), post(reads(39), idsIn(1_681)))) {
            assertThat(refused.status()).as(refused.body()).isEqualTo(400);
            assertThat(refused.body()).contains("65535 items in all", "Send shorter lists").doesNotContain("Exception");
        }
        assertSeededRowAnswered(post(reads(1), idsIn(2)));
    }

    /** Each type a list filter takes, with the value of row g. */
    private static final Map<String, String> EVERY_TYPE = new TreeMap<>(Map.ofEntries(
            Map.entry("smallint", "g"), Map.entry("bigint", "g"), Map.entry("numeric(12,2)", "g*1.5"), Map.entry("real", "g+0.1"),
            Map.entry("double precision", "g+0.1"), Map.entry("text", "'n'||g"), Map.entry("varchar(50)", "'n'||g"),
            Map.entry("char(10)", "'n'||g"), Map.entry("name", "'n'||g"), Map.entry("uuid", "('00000000-0000-0000-0000-'||lpad(g::text,12,'0'))::uuid"),
            Map.entry("date", "date '2000-01-01'+g"), Map.entry("timestamp(3)", "timestamp '2000-01-01'+g*interval '1.123 s'"),
            Map.entry("timestamptz", "timestamptz '2000-01-01Z'+g*interval '1 h'"), Map.entry("interval", "g*interval '1 min'"),
            Map.entry("inet", "'10.0.0.0'::inet+g"), Map.entry("macaddr", "('08:00:2b:01:02:'||lpad(to_hex(g%256),2,'0'))::macaddr"),
            Map.entry("bytea", "('b'||g)::bytea"), Map.entry("int4range", "int4range(g,g+5)"), Map.entry("box", "box(point(0,0),point(1,g))"), Map.entry("mood", "(ARRAY['sad','ok','happy'])[1+g%3]::mood")));
    /** Not compared on a materialized view. */
    private static final Set<String> UNKNOWN_ON_A_VIEW = Set.of("numeric(12,2)", "mood");
    private static final Set<String> NUMBERS = Set.of("smallint", "real", "double precision");

    private static List<Object> valuesOf(String type, int count) throws SQLException {
        List<Object> values = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
             Statement statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT (" + EVERY_TYPE.get(type) + ")::text FROM generate_series(1, " + count + ") g")) {
            while (rows.next()) values.add(NUMBERS.contains(type) ? new BigDecimal(rows.getString(1)) : rows.getString(1));
        }
        return values;
    }

    /** Eight counts over one list, short and long: a type nobody thought of was refused once its list was long. */
    @Test
    void aLongListAnswersAsAShortOneForEveryColumnType() throws SQLException {
        for (String table : List.of("EveryType", "EveryKept")) {
            for (String type : EVERY_TYPE.keySet()) {
                if ("EveryKept".equals(table) && UNKNOWN_ON_A_VIEW.contains(type)) continue;
                String column = "c_" + type.replaceAll("\\W", "_");
                for (String operator : "box".equals(type) ? List.of("in") : List.of("in", "notIn")) { // no <> for boxes
                    assertLongListAnswersAsShort(table, type, column, operator);
                }
            }
        }
    }

    private void assertLongListAnswersAsShort(String table, String type, String column, String operator) throws SQLException {
        String query = "query($w: Public" + table + "WhereInput) { " + IntStream.range(0, 8)
                .mapToObj(i -> "a" + i + ": public" + table + "Aggregate(where: $w) { count }").collect(Collectors.joining(" ")) + " }";
        HttpAnswer small = post(query, Map.of("w", Map.of(column, Map.of(operator, valuesOf(type, 300)))));
        HttpAnswer large = post(query, Map.of("w", Map.of(column, Map.of(operator, valuesOf(type, 5000)))));
        assertThat(small.body()).as(table + " " + type + " " + operator).doesNotContain("\"errors\"");
        assertThat(large.body()).as(table + " " + type + " " + operator).isEqualTo(small.body())
                .contains("in".equals(operator) ? "\"a7\":{\"count\":300}" : "\"a7\":{\"count\":0}");
    }

    @Test
    void aNumberTooLargeForTheColumnMatchesNothing() {
        List<Object> ids = new ArrayList<>(IntStream.rangeClosed(1, 150).boxed().toList());
        ids.add(3_000_000_000L);
        assertSeededRowAnswered(post(reads(1), Map.of("w", Map.of("id", Map.of("in", ids)))));
        ids.add(new BigInteger("99999999999999999999"));
        assertSeededRowAnswered(post(reads(1), Map.of("w", Map.of("id", Map.of("in", ids)))));
    }

    /** A long list on a column without an index is answered within seconds. */
    @Test
    void aLongListOnAColumnWithoutIndexIsFast() {
        List<Object> refs = IntStream.range(0, 20_000).boxed().map(Object.class::cast).toList();
        for (String operator : List.of("in", "notIn")) {
            String query = "query($w: PublicUnindexedWhereInput) { publicUnindexedAggregate(where: $w) { count } }";
            HttpAnswer answer = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> post(query, Map.of("w", Map.of("ref", Map.of(operator, refs)))));
            assertThat(answer.body()).contains("in".equals(operator) ? "\"count\":19999" : "\"count\":180001");
        }
    }
}
