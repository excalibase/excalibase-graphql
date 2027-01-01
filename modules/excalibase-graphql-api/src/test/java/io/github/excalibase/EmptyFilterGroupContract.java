package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An update or delete whose where holds an empty group ({@code or: []}, {@code and: []}, {@code not: {}}, a column
 * with no operator, an empty containment) is refused and leaves every row as it was, at any depth and beside a real
 * condition. A read with the same filter answers as before. The same contract runs on Postgres, MySQL and SQLite.
 */
abstract class EmptyFilterGroupContract extends EngineIntegrationTest {

    static final String PROJECT = "test-proj";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String EMPTY_CONTAINMENT = "of an update or delete needs a list or object that is not empty";
    static final List<String> SEEDED = List.of("1:a", "2:b", "3:c");

    @Inject
    GraphqlSchemaManager schemas;

    JdbcTemplate jdbc;

    abstract JdbcTemplate open();

    /** Creates table {@code eg (id, name, meta)}, meta holding JSON. */
    abstract void createTable();

    /** The schema's part of every GraphQL name, such as {@code Public}. */
    abstract String prefix();

    /** True when the database filters JSON by containment. */
    abstract boolean jsonContainment();

    @BeforeAll
    void createTables() {
        jdbc = open();
        createTable();
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM eg");
        jdbc.update("INSERT INTO eg (id, name, meta) VALUES (1, 'a', '{\"k\":1}'), (2, 'b', '[1]'), (3, 'c', '{}')");
        schemas.reloadIfSchemaChanged();
    }

    List<String> rows() {
        return jdbc.queryForList("SELECT id, name FROM eg ORDER BY id").stream()
                .map(row -> row.get("id") + ":" + row.get("name")).toList();
    }

    String whereType() {
        return prefix() + "EgWhereInput";
    }

    /**
     * Each where, with the type of the variable {@code $g} it uses, the JSON sent for it ("absent": not sent) and
     * what the error says.
     */
    static Stream<Arguments> emptyGroups() {
        return Stream.of(
                Arguments.of("{ or: [] }", null, null, "'or' in an update or delete"),
                Arguments.of("{ and: [] }", null, null, "'and' in an update or delete"),
                Arguments.of("{ not: {} }", null, null, "'not' in an update or delete"),
                Arguments.of("{ id: {} }", null, null, "column 'id' of an update or delete"),
                Arguments.of("{ or: [{}] }", null, null, "'or' in an update or delete"),
                Arguments.of("{ and: {} }", null, null, "'and' in an update or delete"),
                Arguments.of("{ id: { gte: 1 }, or: [] }", null, null, "'or' in an update or delete"),
                Arguments.of("{ or: [{ id: { eq: 1 } }, { name: {} }] }", null, null, "column 'name' of an update or delete"),
                Arguments.of("{ and: [{ id: { gte: 1 } }, { not: { or: [] } }] }", null, null, "'or' in an update or delete"),
                Arguments.of("{ not: { not: {} } }", null, null, "'not' in an update or delete"),
                Arguments.of("{ or: $g }", "[WHERE!]", "[]", "'or' in an update or delete"),
                Arguments.of("{ or: $g }", "[WHERE!]", "null", "'or' takes a list"),
                Arguments.of("{ or: $g }", "[WHERE!]", "absent", "has no value"),
                Arguments.of("{ not: $g }", "WHERE", "{}", "'not' in an update or delete"),
                Arguments.of("{ not: $g }", "WHERE", "null", "'not' takes an object"),
                Arguments.of("{ and: [{ id: { gte: 1 } }, $g] }", "WHERE", "absent", "has no value"),
                Arguments.of("{ or: [{ id: { eq: 1 } }, $g] }", "WHERE", "{}", "'or' in an update or delete"),
                Arguments.of("{ name: $g }", "StringFilterInput", "{}", "column 'name' of an update or delete"),
                Arguments.of("{ name: $g }", "StringFilterInput", "null", "must be an object of operators"),
                Arguments.of("$g", "WHERE", "{\"or\": []}", "'or' in an update or delete"),
                Arguments.of("$g", "WHERE", "{\"id\": {\"gte\": 1}, \"not\": {}}", "'not' in an update or delete"),
                Arguments.of("{ id: { gte: 1, isNull: $g } }", "Boolean", "null", "'isNull' on column 'id' of an update or delete needs true or false"),
                Arguments.of("{ id: { isNull: $g } }", "Boolean", "absent", "'isNull' on column 'id' of an update or delete needs true or false"),
                Arguments.of("{ id: { isNull: null } }", null, null, "'isNull' on column 'id' of an update or delete needs true or false"));
    }

    HttpAnswer write(String verb, String where, String type, String value) {
        String field = "update".equals(verb)
                ? "update" + prefix() + "Eg(where: " + where + ", input: { name: \"x\" }) { id }"
                : "delete" + prefix() + "Eg(where: " + where + ") { id }";
        return send(field, type, value);
    }

    HttpAnswer send(String field, String type, String value) {
        String declared = type == null ? "" : "($g: " + type.replace("WHERE", whereType()) + ")";
        Map<String, Object> body = new HashMap<>();
        body.put("query", "mutation" + declared + " { " + field + " }");
        Map<String, Object> variables = new HashMap<>();
        if (type != null && !"absent".equals(value)) variables.put("g", json(value));
        body.put("variables", variables);
        return http.postJson("/" + PROJECT + "/graphql", body);
    }

    /** The variable's value, sent as JSON; "null" sends null. */
    static Object json(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static void assertRefused(HttpAnswer answer, String message) {
        assertThat(answer.json().path("errors").path(0).path("message").asText()).as(answer.body()).contains(message);
    }

    void assertWritten(HttpAnswer answer, List<String> left) {
        assertThat(answer.json().has("errors")).as(answer.body()).isFalse();
        assertThat(rows()).isEqualTo(left);
    }

    @ParameterizedTest
    @MethodSource("emptyGroups")
    void update_withAnEmptyGroup_isRefused_andChangesNoRow(String where, String type, String value, String message) {
        assertRefused(write("update", where, type, value), message);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    @ParameterizedTest
    @MethodSource("emptyGroups")
    void delete_withAnEmptyGroup_isRefused_andRemovesNoRow(String where, String type, String value, String message) {
        assertRefused(write("delete", where, type, value), message);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    static final String NARROWS = "needs a condition that narrows the rows";

    /** A where that every row passes is refused like one with an empty group. */
    @ParameterizedTest
    @ValueSource(strings = {"{ id: { notIn: [] } }", "{ or: [{ id: { notIn: [] } }] }", "{ not: { id: { in: [] } } }",
            "{ or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] }",
            "{ and: [{ id: { notIn: [] } }], not: { not: { id: { notIn: [] } } } }",
            "{ name: { eq: \"a\" }, not: { id: { in: [] } } }",
            "{ name: { eq: \"a\" }, or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }",
            "{ name: { eq: \"a\" }, and: [{ or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }] }",
            "{ not: { not: { id: { notIn: [] } } } }"})
    void updateAndDelete_withAWhereEveryRowPasses_areRefused_andLeaveEveryRow(String where) {
        assertRefused(write("update", where, null, null), NARROWS);
        assertRefused(write("delete", where, null, null), NARROWS);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** An empty where, inline or as a variable, is refused like one every row passes. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}      |       |
            $g      | WHERE | {}
            """)
    void updateAndDelete_withAnEmptyWhere_areRefused_andLeaveEveryRow(String where, String type, String value) {
        assertRefused(write("update", where, type, value), NARROWS);
        assertRefused(write("delete", where, type, value), NARROWS);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** REST: filters that every row passes are refused. */
    @ParameterizedTest
    @ValueSource(strings = {"id=notin.()", "id=not.in.()", "id=notin.()&name=not.in.()"})
    void rest_aWriteWhoseFiltersEveryRowPasses_isRefused_andLeavesEveryRow(String query) {
        HttpAnswer deleted = http.delete("/" + PROJECT + "/api/v1/eg?" + query);
        HttpAnswer patched = http.patchJson("/" + PROJECT + "/api/v1/eg?" + query, Map.of("name", "x"));
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(400);
        assertThat(patched.status()).as(patched.body()).isEqualTo(400);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** True where the engine writes an update or delete by key (MySQL, SQLite), false on Postgres. */
    abstract boolean keyedWrites();

    /**
     * Never more rows than before the change: for each form, the rows an update or a delete leaves untouched include
     * every row it left untouched before ("main": Postgres, then MySQL and SQLite).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { or: [] }                                                                |          |                                    |       | 1,2,3
            { not: {} }                                                               |          |                                    |       | 1,2,3
            { id: {} }                                                                |          |                                    |       | 1,2,3
            { or: [{}] }                                                              |          |                                    |       | 1,2,3
            { id: { notIn: [] } }                                                     |          |                                    |       | 1,2,3
            { or: [{ id: { notIn: [] } }] }                                           |          |                                    |       | 1,2,3
            { not: { id: { notIn: [] } } }                                            |          |                                    |       | 1,2,3
            { not: { id: { in: [] } } }                                               |          |                                    |       |
            { or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] }                        |          |                                    | 2,3   | 2,3
            { name: { eq: "a" }, id: { notIn: [] } }                                  |          |                                    | 2,3   | 2,3
            { name: { eq: "a" }, not: { id: { in: [] } } }                            |          |                                    | 2,3   | 2,3
            { name: { eq: "a" }, or: [] }                                             |          |                                    | 2,3   | 2,3
            { id: { gte: 2 }, not: { id: { notIn: [] } } }                            |          |                                    | 1     | 1
            { id: { isNull: null } }                                                  |          |                                    |       |
            { name: { eq: "a" }, or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }     |          |                                    | 1,2,3 | 1,2,3
            { name: { eq: "a" }, and: [{ or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }] } |   |                                    | 1,2,3 | 1,2,3
            { name: { eq: "a" }, or: $g }                                             | [WHERE!] | [{"id": {"notIn": []}}, {"id": {"eq": 2}}] | 1,2,3 | 1,2,3
            """)
    void neverMoreRowsThanBefore(String where, String type, String value, String postgresLeft, String keyedLeft) {
        String before = keyedWrites() ? keyedLeft : postgresLeft;
        List<String> left = before == null ? List.of() : List.of(before.split(","));
        write("update", where, type, value);
        assertThat(jdbc.queryForList("SELECT id FROM eg WHERE name <> 'x' ORDER BY id").stream()
                .map(row -> String.valueOf(row.get("id"))).toList()).as("untouched by the update").containsAll(left);
        seed();
        write("delete", where, type, value);
        assertThat(jdbc.queryForList("SELECT id FROM eg ORDER BY id").stream()
                .map(row -> String.valueOf(row.get("id"))).toList()).as("left by the delete").containsAll(left);
    }

    /** The same over REST: a logic group in a write is refused, so no row changes, as before. */
    @ParameterizedTest
    @ValueSource(strings = {"name=eq.a&or=(id.notin.(),id.eq.2)", "name=eq.a&and=(or(id.notin.(),id.eq.2))"})
    void rest_neverMoreRowsThanBefore(String query) {
        http.patchJson("/" + PROJECT + "/api/v1/eg?" + query, Map.of("name", "x"));
        http.delete("/" + PROJECT + "/api/v1/eg?" + query);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    static Stream<Arguments> emptyContainments() {
        return Stream.of(
                Arguments.of("{ meta: { contains: {} } }", null, null),
                Arguments.of("{ meta: { contains: [] } }", null, null),
                Arguments.of("{ meta: { containedBy: {} } }", null, null),
                Arguments.of("{ meta: { containedBy: [] } }", null, null),
                Arguments.of("{ not: { meta: { containedBy: {} } } }", null, null),
                Arguments.of("{ id: { gte: 1 }, meta: { contains: $g } }", "JSON", "{}"),
                Arguments.of("{ meta: { contains: $g } }", "JSON", "[]"),
                Arguments.of("{ meta: { contains: \"{ }\" } }", null, null),
                Arguments.of("{ or: [$g] }", "WHERE", "{\"meta\": {\"contains\": {}}}"),
                Arguments.of("{ and: [{ id: { gte: 1 } }, { meta: $g }] }", "JsonFilterInput", "{\"contains\": {}}"),
                Arguments.of("{ meta: $g }", "JsonFilterInput", "{\"containedBy\": []}"),
                Arguments.of("$g", "WHERE", "{\"id\": {\"gte\": 1}, \"meta\": {\"contains\": []}}"));
    }

    /**
     * A containment value given whole or in part through a variable, missing, null or filled: no more rows go
     * than the variable's value names (ids left after the update and after the delete).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { meta: { contains: $g } }              | JSON       | absent | 1,2,3
            { meta: { contains: $g } }              | JSON       | null   | 1,2,3
            { meta: { containedBy: $g } }           | JSON       | null   | 1,2,3
            { meta: { contains: { k: $g } } }       | JSON       | absent | 1,2,3
            { meta: { contains: { k: $g } } }       | JSON       | null   | 1,2,3
            { meta: { contains: { k: $g } } }       | JSON       | 1      | 2,3
            { meta: $g }                            | JsonFilterInput | absent | 1,2,3
            { meta: $g }                            | JsonFilterInput | null   | 1,2,3
            { meta: { hasKeys: $g } }               | [String]   | []     | 1,2,3
            { meta: { hasAnyKeys: $g } }            | [String]   | []     | 1,2,3
            """)
    void aContainmentByVariable_reachesOnlyTheRowsItsValueNames(String where, String type, String value, String left) {
        if (!jsonContainment()) return;
        List<String> ids = List.of(left.split(","));
        write("update", where, type, value);
        assertThat(jdbc.queryForList("SELECT id FROM eg WHERE name <> 'x' ORDER BY id").stream()
                .map(row -> String.valueOf(row.get("id"))).toList()).as("untouched by the update").isEqualTo(ids);
        seed();
        write("delete", where, type, value);
        assertThat(jdbc.queryForList("SELECT id FROM eg ORDER BY id").stream()
                .map(row -> String.valueOf(row.get("id"))).toList()).as("left by the delete").isEqualTo(ids);
    }

    @ParameterizedTest
    @MethodSource("emptyContainments")
    void updateAndDelete_withAnEmptyJsonContainment_areRefused_andLeaveEveryRow(String where, String type, String value) {
        if (!jsonContainment()) return;
        assertRefused(write("update", where, type, value), EMPTY_CONTAINMENT);
        assertRefused(write("delete", where, type, value), EMPTY_CONTAINMENT);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    @Test
    void aRealFilter_stillUpdatesAndDeletesItsRows() {
        HttpAnswer updated = write("update", "{ or: [{ id: { eq: 1 } }, { name: { eq: \"b\" } }] }", null, null);
        assertThat(updated.json().has("errors")).as(updated.body()).isFalse();
        assertThat(rows()).containsExactly("1:x", "2:x", "3:c");

        HttpAnswer deleted = write("delete", "{ not: { id: { in: [1, 2] } }, and: [{ name: { eq: \"c\" } }] }", null, null);
        assertThat(deleted.json().has("errors")).as(deleted.body()).isFalse();
        assertThat(rows()).containsExactly("1:x", "2:x");
    }

    /** An empty notIn beside a real condition leaves that condition: only its rows go. */
    @ParameterizedTest
    @ValueSource(strings = {"{ name: { eq: \"a\" }, id: { notIn: [] } }", "{ or: [{ name: { eq: \"a\" }, id: { notIn: [] } }] }",
            "{ and: [{ name: { eq: \"a\" } }, { id: { notIn: [] } }] }"})
    void anEmptyNotInBesideARealCondition_reachesOnlyThatConditionsRows(String where) {
        assertWritten(write("update", where, null, null), List.of("1:x", "2:b", "3:c"));
        assertWritten(write("delete", where.replace("\"a\"", "\"x\""), null, null), List.of("2:b", "3:c"));
    }

    /** Not in an empty notIn is in an empty list: no row. */
    @ParameterizedTest
    @ValueSource(strings = {"{ not: { id: { notIn: [] } } }", "{ name: { eq: \"a\" }, not: { id: { notIn: [] } } }",
            "{ or: [{ not: { id: { notIn: [] } } }, { name: { eq: \"zz\" } }] }", "{ and: [{ not: { id: { notIn: [] } } }] }"})
    void notOfAnEmptyNotIn_reachesNoRow(String where) {
        assertWritten(write("update", where, null, null), SEEDED);
        assertWritten(write("delete", where, null, null), SEEDED);
    }

    @Test
    void anEmptyInList_stillMatchesNoRow() {
        HttpAnswer deleted = write("delete", "{ id: { in: [] } }", null, null);
        assertThat(deleted.json().has("errors")).as(deleted.body()).isFalse();
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** REST takes no logic group in a write and needs a filter: each is refused, and every row stays. */
    @Test
    void rest_aWriteWithAnEmptyOrOrNoFilter_isRefused_andLeavesEveryRow() {
        for (String query : List.of("?or=()", "?and=()", "?not.or=()", "", "?select=id")) {
            HttpAnswer deleted = http.delete("/" + PROJECT + "/api/v1/eg" + query);
            HttpAnswer patched = http.patchJson("/" + PROJECT + "/api/v1/eg" + query, Map.of("name", "x"));
            assertThat(deleted.status()).as(query + " " + deleted.body()).isEqualTo(400);
            assertThat(patched.status()).as(query + " " + patched.body()).isEqualTo(400);
        }
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** REST: an empty notin beside a real filter leaves that filter: only its rows change or go. */
    @Test
    void rest_anEmptyNotInBesideARealFilter_reachesOnlyThatFiltersRows() {
        HttpAnswer patched = http.patchJson("/" + PROJECT + "/api/v1/eg?name=eq.a&id=notin.()", Map.of("name", "x"));
        assertThat(patched.status()).as(patched.body()).isLessThan(300);
        HttpAnswer deleted = http.delete("/" + PROJECT + "/api/v1/eg?name=eq.x&id=not.in.()");
        assertThat(deleted.status()).as(deleted.body()).isLessThan(300);
        assertThat(rows()).containsExactly("2:b", "3:c");
    }

    static final String ONE_VALUE = "takes one value, not a list or object";

    /** A list or object where one value is meant is refused, in a read as in a write, and nothing changes. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { name: { neq: ["seed"] } }                 |        |
            { name: { eq: { a: 1 } } }                  |        |
            { id: { gt: [1] } }                         |        |
            { name: { like: ["%"] } }                   |        |
            { or: [{ name: { startsWith: ["a"] } }] }   |        |
            { not: { name: { neq: ["a"] } } }           |        |
            { name: { neq: $g } }                       | String | ["seed"]
            """)
    void aListOrObjectWhereOneValueIsMeant_isRefused(String where, String type, String value) {
        assertRefused(write("update", where, type, value), ONE_VALUE);
        assertRefused(write("delete", where, type, value), ONE_VALUE);
        assertThat(rows()).isEqualTo(SEEDED);
        String list = Character.toLowerCase(prefix().charAt(0)) + prefix().substring(1) + "Eg";
        String declared = type == null ? "" : "query($g: " + type + ") ";
        Map<String, Object> body = new HashMap<>();
        body.put("query", declared + "{ " + list + "(where: " + where + ") { id } }");
        body.put("variables", type == null ? Map.of() : Map.of("g", json(value)));
        assertRefused(http.postJson("/" + PROJECT + "/graphql", body), ONE_VALUE);
    }

    @Test
    void inAndNotInLists_stillUpdateAndDeleteTheirRows() {
        assertWritten(write("update", "{ id: { notIn: [1] } }", null, null), List.of("1:a", "2:x", "3:x"));
        assertWritten(write("delete", "{ id: { in: [1, 2] } }", null, null), List.of("3:x"));
    }

    /** Over REST a value is one text, even one that looks like a list. */
    @Test
    void rest_aValueThatLooksLikeAList_isText() {
        HttpAnswer patched = http.patchJson("/" + PROJECT + "/api/v1/eg?id=eq.1", Map.of("name", "[draft]"));
        assertThat(patched.status()).as(patched.body()).isLessThan(300);
        HttpAnswer deleted = http.delete("/" + PROJECT + "/api/v1/eg?name=eq.[draft]");
        assertThat(deleted.status()).as(deleted.body()).isLessThan(300);
        assertThat(rows()).containsExactly("2:b", "3:c");
    }

    /** A read: an empty group adds no condition; notIn: [] holds for every row, and a not of it for none. */
    @Test
    void aRead_withEmptyGroups_answersAsBefore() {
        String list = Character.toLowerCase(prefix().charAt(0)) + prefix().substring(1) + "Eg";
        Map<String, Integer> answered = Map.of("{ or: [] }", 3, "{ not: {} }", 3, "{ id: {} }", 3, "{ and: [] }", 3,
                "{ id: { notIn: [] } }", 3, "{ not: { id: { notIn: [] } } }", 0,
                "{ or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] }", 3, "{ not: { id: { in: [] } } }", 3);
        answered.forEach((where, count) -> {
            HttpAnswer read = http.graphql("/" + PROJECT + "/graphql", "{ " + list + "(where: " + where + ") { id } }");
            assertThat(read.json().has("errors")).as(read.body()).isFalse();
            assertThat(read.json().path("data").path(list).size()).as(where).isEqualTo(count);
        });
    }
}
