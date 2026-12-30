package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.DatabaseAccess;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One table name can stand for several tables (partitions, inheritance), which hold rows at the same ctid and,
 * when inherited, under the same key. A write by filter reaches the rows the filter picked and no other.
 */
class SameRowPlaceIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-same-row-place";
    private static final int TRIES = 20;
    private static final String ASKED = "mine";
    private static final String NOT_ASKED = "NOT ASKED";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-same-row-place.sql");

    private JdbcTemplate jdbc;

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        properties.put("spring.datasource.username", "engine");
        properties.put("spring.datasource.password", "engine");
        return properties;
    }

    @BeforeEach
    void connect() {
        jdbc = DatabaseAccess.template(postgres);
    }

    /** The row asked for and one that is not, each the first of its own table. */
    private void seed(String table, String first, String second, int secondId) {
        jdbc.execute("TRUNCATE " + table);
        jdbc.execute("INSERT INTO " + first + " VALUES (1, 1, '" + ASKED + "')");
        jdbc.execute("INSERT INTO " + second + " VALUES (" + secondId + ", 2, '" + NOT_ASKED + "')");
    }

    private List<String> rows(String table) {
        return jdbc.queryForList("SELECT st FROM " + table + " ORDER BY region", String.class);
    }

    private JsonNode mutate(String field) {
        try {
            return http.postJson("/" + PROJECT + "/graphql", Map.of("query", "mutation { w: " + field + " }")).json();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String delete(String type) {
        return "deleteFromPublic" + type + "Collection(filter: {st: {eq: \"" + ASKED + "\"}}, atMost: 5) { st }";
    }

    private static String update(String type) {
        return "updatePublic" + type + "Collection(filter: {st: {eq: \"" + ASKED + "\"}},"
                + " set: {st: \"changed\"}, atMost: 5) { st }";
    }

    /** The first four cannot be locked (no UPDATE right, row security); the last three can. */
    @ParameterizedTest
    @CsvSource({"bills,Bills,bills_1,bills_2_low,2", "vaults,Vaults,vaults_1,vaults_2,2",
            "strays,Strays,strays,pups,1", "strays,Strays,strays,pups,2",
            "animals,Animals,animals,dogs,1", "animals,Animals,animals,dogs,2", "crates,Crates,crates,boxes,1"})
    void aDeleteByFilter_leavesTheRowOfAnotherTable(String table, String type, String first, String second,
                                                    int secondId) {
        for (int i = 0; i < TRIES; i++) {
            seed(table, first, second, secondId);

            JsonNode answer = mutate(delete(type));

            assertThat(rows(table)).as(answer.toString()).containsExactly(NOT_ASKED);
            assertThat(answer.at("/data/w")).as(answer.toString()).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"animals,Animals,animals,dogs,1", "crates,Crates,crates,boxes,1"})
    void anUpdateByFilter_leavesTheRowOfAnotherTable(String table, String type, String first, String second,
                                                     int secondId) {
        seed(table, first, second, secondId);

        JsonNode answer = mutate(update(type));

        assertThat(rows(table)).as(answer.toString()).containsExactly("changed", NOT_ASKED);
        assertThat(answer.at("/data/w")).as(answer.toString()).hasSize(1);
    }

    /** A view has no tableoid, so its ctid does not name one row: the write is refused. */
    @ParameterizedTest
    @ValueSource(strings = {"delete", "update"})
    void aWriteThroughAViewShowingCtid_changesNothing(String operation) {
        seed("lots", "lots_1", "lots_2", 2);

        JsonNode answer = mutate(operation.equals("delete") ? delete("Glimpses") : update("Glimpses"));

        assertThat(rows("lots")).as(answer.toString()).containsExactly(ASKED, NOT_ASKED);
        assertThat(answer.has("errors")).as(answer.toString()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"bills,bills_1,bills_2_low", "strays,strays,pups", "animals,animals,dogs"})
    void aRestDeleteByFilter_leavesTheRowOfAnotherTable(String table, String first, String second) {
        seed(table, first, second, 1);

        var answer = http.delete("/" + PROJECT + "/api/v1/" + table + "?st=eq." + ASKED);

        assertThat(rows(table)).as(answer.toString()).containsExactly(NOT_ASKED);
    }

    @ParameterizedTest
    @CsvSource({"animals,animals,dogs", "crates,crates,boxes"})
    void aRestUpdateByFilter_leavesTheRowOfAnotherTable(String table, String first, String second) {
        seed(table, first, second, 1);

        var answer = http.patchJson("/" + PROJECT + "/api/v1/" + table + "?st=eq." + ASKED, Map.of("st", "changed"));

        assertThat(rows(table)).as(answer.toString()).containsExactly("changed", NOT_ASKED);
    }
}
