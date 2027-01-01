package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.SqliteFile;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** GraphQL over a SQLite file: reads, filters, relationships, paging and writes, answering what Postgres answers. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SqliteGraphqlIntegrationTest extends EngineIntegrationTest {

    /** Each declared type a list filter takes, with the value of row g. */
    private static final Map<String, String> EVERY_TYPE = new TreeMap<>(Map.ofEntries(
            Map.entry("integer", "g"), Map.entry("bigint", "g"), Map.entry("smallint", "g"), Map.entry("tinyint", "g"),
            Map.entry("real", "g+0.5"), Map.entry("double", "g+0.5"), Map.entry("float", "g+0.5"), Map.entry("numeric", "g*1.5"),
            Map.entry("decimal(10,2)", "g*1.5"), Map.entry("text", "'n'||g"), Map.entry("varchar(50)", "'n'||g"),
            Map.entry("char(10)", "'n'||g"), Map.entry("clob", "'n'||g"), Map.entry("uuid", "'00000000-0000-0000-0000-'||printf('%012d',g)"),
            Map.entry("date", "date('2000-01-01','+'||g||' days')"), Map.entry("datetime", "datetime('2000-01-01','+'||g||' seconds')"),
            Map.entry("timestamp", "datetime('2000-01-01','+'||g||' hours')"), Map.entry("timestamptz", "datetime('2000-01-01','+'||g||' minutes')"),
            Map.entry("json", "'{\"a\":'||g||'}'"), Map.entry("blob", "CAST('b'||g AS BLOB)")));

    private static String columnOf(String type) {
        return "c_" + type.replaceAll("\\W", "_");
    }

    private static String everyType() {
        return "CREATE TABLE every_type (id INTEGER PRIMARY KEY" + EVERY_TYPE.keySet().stream()
                .map(type -> ", " + columnOf(type) + " " + type).collect(Collectors.joining()) + ");\n"
                + "INSERT INTO every_type WITH RECURSIVE rows(g) AS (SELECT 1 UNION ALL SELECT g+1 FROM rows WHERE g < 300) "
                + "SELECT g, " + String.join(", ", EVERY_TYPE.values()) + " FROM rows;\n";
    }

    /** After the types it is made of. */
    private static final SqliteFile DATABASE = SqliteFile.create(SqliteFile.SHOP + everyType() + """
            CREATE TABLE forms (id INTEGER PRIMARY KEY, at TIMESTAMPTZ);
            INSERT INTO forms VALUES (1, '2024-01-02T03:04:05.000000Z'), (2, '2024-01-02T03:04:05'), (3, '2024-01-02T03:04:05Z'),
                (4, '2024-01-02T05:04:05+02:00'), (5, '2024-01-02 03:04:05'), (6, '2024-01-02T03:04:05.000+00:00'),
                (7, '2024-01-02T03:04:04Z'), (8, '2024-01-02T05:04:05Z'), (9, NULL), (10, '2024-01-02T04:04:05+02:00');
            CREATE TABLE jottings (id INTEGER PRIMARY KEY, body JSON);
            INSERT INTO jottings VALUES (1, 'plain words'), (2, '{"a":1}'), (3, 'more words'), (4, '[1,2]'), (5, 'zz top');
""");

    @Override
    public Map<String, String> getProperties() {
        return DATABASE.engine("shop");
    }

    private JsonNode data(String query) {
        HttpAnswer answer = http.graphql("/shop/graphql", query);
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        JsonNode body = answer.json();
        assertThat(body.path("errors").isMissingNode()).as(answer.body()).isTrue();
        return body.path("data");
    }

    private String error(String query) {
        JsonNode body = http.graphql("/shop/graphql", query).json();
        assertThat(body.path("errors").isMissingNode()).as(body.toString()).isFalse();
        return body.path("errors").get(0).path("message").asText();
    }

    @Test
    @Order(1)
    void list_filtersOrdersAndPages() {
        JsonNode rows = data("{ mainCustomers(where: { active: { eq: true } }, orderBy: { id: DESC }) { id name } }")
                .path("mainCustomers");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).path("name").asText()).isEqualTo("carol");
        assertThat(data("{ mainCustomers(orderBy: { id: ASC }, limit: 1, offset: 1) { id } }").path("mainCustomers").get(0)
                .path("id").asInt()).isEqualTo(2);
    }

    @Test
    @Order(2)
    void columnTypes_answerAsTheApiDoes() {
        JsonNode alice = data("{ mainCustomers(where: { id: { eq: 1 } }) { id active balance created_at joined meta visits } }")
                .path("mainCustomers").get(0);

        assertThat(alice.path("active").isBoolean()).isTrue();
        assertThat(alice.path("active").asBoolean()).isTrue();
        assertThat(alice.path("balance").asText()).isEqualTo("10.5");
        assertThat(alice.path("meta").path("vip").asBoolean()).isTrue();
        assertThat(alice.path("visits").asText()).isEqualTo("5");
        assertThat(data("{ mainCustomers(where: { id: { eq: 2 } }) { visits } }").path("mainCustomers").get(0)
                .path("visits").asText()).isEqualTo("9007199254740993");
    }

    @Test
    @Order(3)
    void relationships_forwardAndReverse() {
        JsonNode orders = data("{ mainOrders(orderBy: { id: ASC }) { id mainCustomer { name } } }").path("mainOrders");
        JsonNode alice = data("{ mainCustomers(where: { id: { eq: 1 } }) { name mainOrders(orderBy: { id: DESC }) { id total } } }")
                .path("mainCustomers").get(0);

        assertThat(orders.get(2).path("mainCustomer").path("name").asText()).isEqualTo("Bob");
        assertThat(alice.path("mainOrders")).hasSize(2);
        assertThat(alice.path("mainOrders").get(0).path("id").asInt()).isEqualTo(2);
    }

    @Test
    @Order(4)
    void filters_likeIlikeInIsNull() {
        assertThat(data("{ mainCustomers(where: { name: { like: \"A%\" } }) { id } }").path("mainCustomers")).hasSize(1);
        assertThat(data("{ mainCustomers(where: { name: { like: \"a%\" } }) { id } }").path("mainCustomers")).isEmpty();
        assertThat(data("{ mainCustomers(where: { name: { ilike: \"a%\" } }) { id } }").path("mainCustomers")).hasSize(1);
        assertThat(data("{ mainCustomers(where: { id: { in: [1, 3] } }) { id } }").path("mainCustomers")).hasSize(2);
        assertThat(data("{ mainCustomers(where: { email: { isNull: true } }) { id } }").path("mainCustomers")).hasSize(1);
        assertThat(data("{ mainOrders(where: { note: { contains: \"%\" } }) { id } }").path("mainOrders")).hasSize(1);
    }

    @Test
    @Order(4)
    void aLongListIsAnswered() {
        String ids = IntStream.rangeClosed(2, 5001).mapToObj(String::valueOf).collect(Collectors.joining(","));
        String five = " { count sum { id } avg { id } min { id } max { id } } }";

        for (String where : List.of("{ id: { in: [" + ids + "] } }", "{ or: [{ id: { in: [" + ids + "] } }, { id: { eq: 2 } }] }")) {
            assertThat(data("{ mainCustomersAggregate(where: " + where + ")" + five).path("mainCustomersAggregate").path("count").asInt())
                    .as(where.substring(0, 12)).isEqualTo(2);
        }
        assertThat(data("{ mainCustomersAggregate(where: { id: { notIn: [" + ids + "] } })" + five)
                .path("mainCustomersAggregate").path("count").asInt()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void aLongListAnswersAsAShortOne() {
        String filler = ",\"no such name\"".repeat(120);
        String numbers = ",999999".repeat(120);
        for (String[] each : new String[][]{{"name", "\"alice\"", filler}, {"name", "\"ALICE\"", filler}, {"name", "\"a'\\\"\\\\\\t\"", filler},
                {"name", "\"carol\",null", filler}, {"visits", "9007199254740993", numbers}, {"visits", "\"9007199254740993\"", numbers}}) {
            for (String operator : List.of("in", "notIn")) {
                String query = "{ mainCustomers(orderBy: { id: ASC }, where: { %s: { %s: [%s%s] } }) { id } }";
                assertThat(data(query.formatted(each[0], operator, each[1], each[2]))).as(each[0] + " " + operator + " " + each[1])
                        .isEqualTo(data(query.formatted(each[0], operator, each[1], "")));
            }
        }
    }

    @Test
    @Order(5)
    void connection_pagesByCursor() {
        JsonNode first = data("{ mainCustomersConnection(first: 2, orderBy: { id: ASC }) { edges { cursor node { id } }"
                + " pageInfo { hasNextPage endCursor } totalCount } }").path("mainCustomersConnection");
        String after = first.path("pageInfo").path("endCursor").asText();
        JsonNode second = data("{ mainCustomersConnection(first: 2, after: \"" + after + "\", orderBy: { id: ASC }) {"
                + " edges { node { id } } pageInfo { hasNextPage } } }").path("mainCustomersConnection");

        assertThat(first.path("totalCount").asInt()).isEqualTo(3);
        assertThat(first.path("pageInfo").path("hasNextPage").asBoolean()).isTrue();
        assertThat(second.path("edges")).hasSize(1);
        assertThat(second.path("edges").get(0).path("node").path("id").asInt()).isEqualTo(3);
    }

    @Test
    @Order(6)
    void aggregate_counts() {
        assertThat(data("{ mainCustomersAggregate { count } }").path("mainCustomersAggregate").path("count").asInt()).isEqualTo(3);
    }

    @Test
    @Order(10)
    void create_returnsTheRowWithItsGeneratedKey() {
        JsonNode created = data("mutation { createMainCustomers(input: { name: \"Dan\", email: \"dan@x.io\","
                + " created_at: \"2026-03-01T12:30:00+02:00\", joined: \"2026-03-01\" }) { id name active created_at joined } }")
                .path("createMainCustomers");

        assertThat(created.path("id").asInt()).isGreaterThan(3);
        assertThat(created.path("active").asBoolean()).isTrue();
        assertThat(created.path("created_at").asText()).isEqualTo("2026-03-01T10:30:00.000000Z");
        assertThat(created.path("joined").asText()).isEqualTo("2026-03-01");
    }

    @Test
    @Order(11)
    void createMany_updateAndDelete_returnTheirRows() {
        JsonNode many = data("mutation { createManyMainCustomers(inputs: [{ name: \"E1\" }, { name: \"E2\" }]) { id name } }")
                .path("createManyMainCustomers");
        JsonNode updated = data("mutation { updateMainCustomers(where: { name: { eq: \"E1\" } }, input: { email: \"e1@x.io\" })"
                + " { id email } }").path("updateMainCustomers");
        JsonNode deleted = data("mutation { deleteMainCustomers(where: { name: { in: [\"E1\", \"E2\"] } }) { name } }")
                .path("deleteMainCustomers");

        assertThat(many).hasSize(2);
        assertThat(updated.get(0).path("email").asText()).isEqualTo("e1@x.io");
        assertThat(deleted).hasSize(2);
        assertThat(data("{ mainCustomers(where: { name: { eq: \"E2\" } }) { id } }").path("mainCustomers")).isEmpty();
    }

    @Test
    @Order(12)
    void compositeKeyTable_writesAndReadsBack() {
        JsonNode created = data("mutation { createMainTags(input: { order_id: 3, tag: \"z\" }) { order_id tag } }").path("createMainTags");
        JsonNode updated = data("mutation { updateMainTags(where: { tag: { eq: \"z\" } }, input: { tag: \"zz\" }) { order_id tag } }")
                .path("updateMainTags");

        assertThat(created.path("tag").asText()).isEqualTo("z");
        assertThat(updated.get(0).path("tag").asText()).isEqualTo("zz");
    }

    @Test
    @Order(13)
    void constraintViolations_areClientErrors() {
        assertThat(error("mutation { createMainCustomers(input: { name: \"X\", email: \"alice@x.io\" }) { id } }"))
                .containsIgnoringCase("unique");
        assertThat(error("mutation { createMainOrders(input: { customer_id: 999 }) { id } }")).containsIgnoringCase("foreign key");
        assertThat(error("mutation { createMainCustomers(input: { email: \"n@x.io\" }) { id } }")).containsIgnoringCase("name");
    }

    @Test
    @Order(14)
    void onConflict_insertsThenOverwritesTheNamedColumns() {
        String upsert = "mutation { createMainCustomers(input: { id: 70, name: \"%s\", email: \"u70@x.io\" },"
                + " onConflict: { constraint: \"PRIMARY\", update_columns: [name] }) { id name } }";

        assertThat(data(upsert.formatted("first")).path("createMainCustomers").path("name").asText()).isEqualTo("first");
        assertThat(data(upsert.formatted("second")).path("createMainCustomers").path("name").asText()).isEqualTo("second");
        assertThat(data("{ mainCustomers(where: { id: { eq: 70 } }) { name } }").path("mainCustomers")).hasSize(1);
    }

    @Test
    @Order(15)
    void onConflict_onAUniqueIndex_updatesTheRowHoldingIt_andRefusesAnUnknownConstraint() {
        data("mutation { createMainCustomers(input: { id: 71, name: \"keep\", email: \"u71@x.io\" }) { id } }");

        String index = "sqlite_autoindex_customers_1";
        data("mutation { createMainCustomers(input: { id: 72, name: \"merged\", email: \"u71@x.io\" },"
                + " onConflict: { constraint: \"" + index + "\", update_columns: [name] }) { id } }");

        assertThat(data("{ mainCustomers(where: { id: { eq: 71 } }) { name } }").path("mainCustomers").get(0)
                .path("name").asText()).isEqualTo("merged");
        assertThat(data("{ mainCustomers(where: { id: { eq: 72 } }) { id } }").path("mainCustomers")).isEmpty();
        assertThat(error("mutation { createMainCustomers(input: { id: 73, name: \"x\" },"
                + " onConflict: { constraint: \"nope\", update_columns: [name] }) { id } }")).contains("Unknown constraint");
    }

    @Test
    @Order(16)
    void aTimestampWrittenByTheDefault_filtersAsTheInstantItIs() {
        data("mutation { createMainEvents(input: { id: 3, at: \"2026-01-01T11:00:00Z\", label: \"engine\" }) { id } }");

        JsonNode after = data("{ mainEvents(where: { at: { gt: \"2026-01-01T10:30:00Z\" } }, orderBy: { id: ASC }) { label } }")
                .path("mainEvents");
        JsonNode before = data("{ mainEvents(where: { at: { lte: \"2026-01-01T11:00:00Z\" } }, orderBy: { id: ASC }) { label } }")
                .path("mainEvents");

        assertThat(after.findValuesAsText("label")).containsExactly("late", "engine");
        assertThat(before.findValuesAsText("label")).containsExactly("early", "engine");
    }

    @Test
    @Order(17)
    void like_readsABackslashAsTheEscape_asPostgresDoes() {
        data("mutation { createMainCustomers(input: { id: 80, name: \"100%\" }) { id } }");
        data("mutation { createMainCustomers(input: { id: 81, name: \"1000\" }) { id } }");

        assertThat(data("{ mainCustomers(where: { name: { like: \"100\\\\%\" } }) { id } }").path("mainCustomers")
                .findValuesAsText("id")).containsExactly("80");
        assertThat(data("{ mainCustomers(where: { name: { ilike: \"100\\\\%\" } }) { id } }").path("mainCustomers")
                .findValuesAsText("id")).containsExactly("80");
    }

    @Test
    @Order(20)
    void unsupportedOperators_areNotInTheSchema() {
        assertThat(error("{ mainCustomers(where: { name: { regex: \"a\" } }) { id } }")).contains("regex");
        assertThat(error("{ mainCustomers(where: { meta: { contains: \"a\" } }) { id } }")).contains("contains");
    }

    @Test
    @Order(21)
    void invalidTimestampNamesTheColumn() {
        assertThat(error("{ mainEvents(where: { at: { eq: \"not a time\" } }) { id } }"))
                .startsWith("Invalid value for column 'at': ");
    }

    @Test
    @Order(22)
    void nonBase64BytesNamesTheColumn() {
        assertThat(error("{ mainEveryType(where: { c_blob: { eq: \"%%%\" } }) { id } }"))
                .startsWith("Invalid value for column 'c_blob': ");
    }

    @Test
    @Order(23)
    void aJsonColumnHoldingText_pagesByItsCursor_everyRowOnce() {
        List<Integer> seen = new ArrayList<>();
        String after = null;
        for (int page = 0; page < 6; page++) {
            JsonNode connection = data("{ mainJottingsConnection(first: 2" + (after == null ? "" : ", after: \"" + after + "\"")
                    + ", orderBy: { body: ASC }) { edges { node { id } } pageInfo { hasNextPage endCursor } } }")
                    .path("mainJottingsConnection");
            connection.path("edges").forEach(edge -> seen.add(edge.path("node").path("id").asInt()));
            if (!connection.path("pageInfo").path("hasNextPage").asBoolean()) {
                break;
            }
            after = connection.path("pageInfo").path("endCursor").asText();
        }
        assertThat(seen).containsExactly(4, 3, 1, 5, 2);
    }

    /** The values of 300 rows as the API answers them, repeated to make a list of {@code count}. */
    private List<JsonNode> valuesOf(String column, int count) {
        List<JsonNode> values = new ArrayList<>();
        for (int page = 0; page < 10; page++) {
            data("{ mainEveryType(orderBy: { id: ASC }, limit: 30, offset: " + page * 30 + ") { " + column + " } }")
                    .path("mainEveryType").forEach(row -> values.add(row.path(column)));
        }
        return IntStream.range(0, count).mapToObj(i -> values.get(i % values.size())).toList();
    }

    private String answer(String column, String operator, List<JsonNode> values) {
        String query = "query($w: MainEveryTypeWhereInput) { " + IntStream.range(0, 8)
                .mapToObj(i -> "a" + i + ": mainEveryTypeAggregate(where: $w) { count }").collect(Collectors.joining(" ")) + " }";
        return http.post("/shop/graphql", JsonNodeFactory.instance.objectNode().put("query", query)
                .<ObjectNode>set("variables", JsonNodeFactory.instance.objectNode().set("w", JsonNodeFactory.instance.objectNode()
                        .set(column, JsonNodeFactory.instance.objectNode().set(operator, JsonNodeFactory.instance.arrayNode().addAll(values)))))
                .toString(), "Content-Type", "application/json").body();
    }

    @Test
    @Order(4)
    void aLongListAnswersAsAShortOneForEverySqliteType() {
        for (String type : EVERY_TYPE.keySet()) {
            String column = columnOf(type);
            for (String operator : List.of("in", "notIn")) {
                String small = answer(column, operator, valuesOf(column, 300));
                assertThat(answer(column, operator, valuesOf(column, 5000))).as(type + " " + operator).isEqualTo(small);
            }
        }
    }

    private List<String> formIds(String operator, String operand) {
        return data("{ mainForms(where: { at: { " + operator + ": " + operand + " } }, orderBy: { id: ASC }, limit: 30) { id } }")
                .path("mainForms").findValuesAsText("id");
    }

    @Test
    @Order(40)
    void timestampWrittenInIsoForm_isFoundByEveryOperator() {
        String at = "\"2024-01-02T03:04:05Z\"";

        assertThat(formIds("eq", at)).containsExactly("1", "2", "3", "4", "5", "6");
        assertThat(formIds("in", "[" + at + "]")).containsExactly("1", "2", "3", "4", "5", "6");
        assertThat(formIds("neq", at)).contains("7", "8", "10").doesNotContain("1", "2", "3", "4", "5", "6");
        assertThat(formIds("notIn", "[" + at + "]")).contains("7", "8", "10").doesNotContain("1", "2", "3", "4", "5", "6");
        assertThat(formIds("gt", at)).containsExactly("8");
        assertThat(formIds("gte", at)).containsExactly("1", "2", "3", "4", "5", "6", "8");
        assertThat(formIds("lt", at)).containsExactly("7", "10");
        assertThat(formIds("lte", at)).containsExactly("1", "2", "3", "4", "5", "6", "7", "10");
        assertThat(formIds("gte", "\"2000-01-01T00:00:00Z\"")).doesNotContain("9");
    }
}
