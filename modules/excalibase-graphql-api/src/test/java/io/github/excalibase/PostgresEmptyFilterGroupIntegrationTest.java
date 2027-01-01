package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The contract on Postgres, plus the collection writes and an array column. Runs on 16 here and on 18 in
 * {@link Postgres18EmptyFilterGroupIntegrationTest}: how the server reads a nested empty array differs between them.
 */
class PostgresEmptyFilterGroupIntegrationTest extends EmptyFilterGroupContract {

    static final PostgreSQLContainer<?> POSTGRES_16 = new PostgreSQLContainer<>("postgres:16-alpine");

    PostgreSQLContainer<?> database() {
        return POSTGRES_16;
    }

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(database(), PROJECT);
    }

    @Override
    JdbcTemplate open() {
        PostgreSQLContainer<?> database = database();
        return new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()));
    }

    /** From 17 on, Postgres reads {@code '{{}}'} as an empty array; 16 refuses it as a malformed array literal. */
    boolean readsNestedEmptyAsEmpty() {
        return jdbc.queryForObject("SELECT current_setting('server_version_num')::int", Integer.class) >= 170000;
    }

    @Override
    void createTable() {
        jdbc.execute("CREATE TABLE eg (id int PRIMARY KEY, name text, meta jsonb, tags text[] NOT NULL DEFAULT '{t}')");
    }

    @Override
    String prefix() {
        return "Public";
    }

    @Override
    boolean keyedWrites() {
        return false;
    }

    @Override
    boolean jsonContainment() {
        return true;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}                                  | needs a condition that narrows the rows
            { id: { notIn: [] } }               | needs a condition that narrows the rows
            { or: [] }                          | 'or' in an update or delete
            { not: {} }                         | 'not' in an update or delete
            { id: {} }                          | column 'id' of an update or delete
            { id: { gte: 1 }, and: [{}] }       | 'and' in an update or delete
            { meta: { contains: {} } }          | of an update or delete needs a list or object that is not empty
            { tags: { contains: [] } }          | of an update or delete needs a list or object that is not empty
            { tags: { arrayContains: [] } }     | of an update or delete needs a list or object that is not empty
            """)
    void collectionWrites_withAnEmptyGroup_areRefused_andLeaveEveryRow(String filter, String message) {
        assertRefused(send("updatePublicEgCollection(filter: " + filter + ", set: { name: \"x\" }, atMost: 10) { __typename }",
                null, null), message);
        assertRefused(send("deleteFromPublicEgCollection(filter: " + filter + ", atMost: 10) { __typename }", null, null), message);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** Also as text, which Postgres reads as an empty array. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { tags: { contains: [] } }          |        |
            { tags: { arrayHasAll: [] } }       |        |
            { tags: { containedBy: [] } }       |        |
            { tags: { contains: "{}" } }        |        |
            { tags: { arrayContains: "[]" } }   |        |
            { tags: { contains: $g } }          | [String] | []
            { tags: { contains: [[]] } }        |        |
            { tags: { arrayContains: "{{}}" } } |        |
            { tags: { arrayHasAll: "[[]]" } }   |        |
            { tags: { contains: $g } }          | [String] | [[]]
            { tags: { contains: [$g] } }        | String   | []
            { tags: { contains: [$g, $g] } }    | String   | []
            { tags: { arrayContains: [$g] } }   | String   | [[]]
            { tags: { arrayHasAll: [$g] } }     | String   | []
            { tags: { containedBy: [$g] } }     | String   | []
            { tags: $g }                        | StringArrayFilterInput | {"arrayContains": [[]]}
            { or: [$g] }                        | WHERE    | {"tags": {"arrayHasAll": [[], []]}}
            $g                                  | WHERE    | {"id": {"gte": 1}, "tags": {"contains": [[]]}}
            """)
    void updateAndDelete_withAnEmptyArrayContainment_areRefused_andLeaveEveryRow(String where, String type, String value) {
        assertRefused(write("update", where, type, value), EMPTY_CONTAINMENT);
        assertRefused(write("delete", where, type, value), EMPTY_CONTAINMENT);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** Missing, null or filled, an array value through a variable reaches only the rows it names. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { tags: { contains: [$g] } }                | String   | absent | 1,2,3
            { tags: { contains: [$g] } }                | String   | null   | 1,2,3
            { tags: { contains: $g } }                  | [String] | absent | 1,2,3
            { tags: { contains: $g } }                  | [String] | null   | 1,2,3
            { tags: $g }                                | StringArrayFilterInput | null | 1,2,3
            { tags: { arrayHasAny: [$g] } }             | String   | []     | 1,2,3
            { tags: { arrayHasAny: $g } }               | [String] | []     | 1,2,3
            { id: { gte: 2 }, tags: { contains: [$g] } } | String  | "t"    | 1
            """)
    void anArrayContainmentByVariable_reachesOnlyTheRowsItsValueNames(String where, String type, String value, String left) {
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
    @ValueSource(strings = {"{ tags: { contains: [\"t\"] } }", "{ meta: { contains: { k: 1 } } }"})
    void aFilledContainment_stillDeletesItsRows(String where) {
        HttpAnswer deleted = write("delete", where, null, null);
        assertThat(deleted.json().has("errors")).as(deleted.body()).isFalse();
        assertThat(rows()).isNotEqualTo(SEEDED).isSubsetOf(SEEDED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"meta=cs.%7B%7D", "meta=cs.%5B%5D", "meta=cd.%7B%7D", "meta=not.cd.%7B%7D", "tags=cs.%7B%7D", "id=gte.1&meta=cs.%7B%20%7D",
            "tags=cs.%5B%5B%5D%5D", "tags=arraycontains.%5B%5B%5D,%5B%5D%5D", "tags=arrayhasall.%5B%5B%5D%5D",
            "tags=cs.%7B%7B%7D,%7B%7D%7D", "id=gte.1&tags=cs.%5B%20%5B%20%5D%20%5D"})
    void rest_aWriteWithAnEmptyContainment_isRefused_andLeavesEveryRow(String query) {
        HttpAnswer deleted = http.delete("/" + PROJECT + "/api/v1/eg?" + query);
        HttpAnswer patched = http.patchJson("/" + PROJECT + "/api/v1/eg?" + query, Map.of("name", "x"));
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(400);
        assertThat(patched.status()).as(patched.body()).isEqualTo(400);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /**
     * From 17 on, Postgres reads a nested empty array as an empty one, so containing it holds for every row; 16
     * refuses the literal and touches nothing. Either way the engine refuses such a write before the database.
     */
    @Test
    void aNestedEmptyArray_isAnEmptyArray_andContainingItIsRefused() {
        if (readsNestedEmptyAsEmpty()) {
            assertThat(jdbc.queryForObject("SELECT '{{}}'::text[] = '{}'::text[]", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM eg WHERE tags @> '{{}}'::text[]", Integer.class)).isEqualTo(3);
        } else {
            assertThatThrownBy(() -> jdbc.queryForObject("SELECT '{{}}'::text[] = '{}'::text[]", Boolean.class))
                    .hasMessageContaining("malformed array literal");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM eg WHERE tags @> '{{}}'::text[]"))
                    .hasMessageContaining("malformed array literal");
            assertThat(rows()).isEqualTo(SEEDED);
        }
        for (String query : List.of("tags=cs.%7B%7B%7D%7D", "tags=arraycontains.%7B%7B%7D%7D")) {
            assertThat(http.delete("/" + PROJECT + "/api/v1/eg?" + query).status()).isEqualTo(400);
        }
        HttpAnswer json = write("delete", "{ meta: { contains: [[]] } }", null, null);
        assertThat(json.json().has("errors")).as(json.body()).isFalse();
        // On a JSON column [[]] holds an element, so REST keeps it too; no seeded document contains it.
        HttpAnswer rest = http.delete("/" + PROJECT + "/api/v1/eg?meta=cs.%5B%5B%5D%5D");
        assertThat(rest.status()).as(rest.body()).isLessThan(300);
        assertThat(rows()).isEqualTo(SEEDED);
    }

    /** A JSON column's eq and neq take an object or a list, and an array column keeps its own operators. */
    @Test
    void jsonAndArrayColumns_stillTakeAListOrObject() {
        assertWritten(write("update", "{ meta: { neq: [1] } }", null, null), List.of("1:x", "2:b", "3:x"));
        assertWritten(write("delete", "{ meta: { eq: { k: 1 } } }", null, null), List.of("2:b", "3:x"));
        assertWritten(write("delete", "{ tags: { arrayHasAny: [\"t\"] }, id: { eq: 2 } }", null, null), List.of("3:x"));
    }
}
