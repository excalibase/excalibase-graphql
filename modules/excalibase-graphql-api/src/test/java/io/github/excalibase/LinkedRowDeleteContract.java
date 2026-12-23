package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static io.github.excalibase.LinkedDeleteDatabases.execute;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * EXC-242: what a delete through GraphQL and REST does to the rows linked to the deleted one. The database applies the
 * foreign key's rule; the engine answers the rows the request itself matched, and a refusal leaves every table as it
 * was. The same contract runs on Postgres and MySQL.
 */
abstract class LinkedRowDeleteContract extends EngineIntegrationTest {

    static final String PROJECT = "test-proj";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    enum Surface { GRAPHQL, GRAPHQL_COLLECTION, REST }

    /** The deleted ids the client was answered, or why it was refused. */
    record Answer(int status, List<Integer> deleted, String code, String constraint, String message, String body) {}

    abstract JdbcDatabaseContainer<?> database();

    /** The schema the fixture tables live in. */
    abstract String schema();

    abstract List<Surface> surfaces();

    /** What the client reads when {@code child}'s key refuses a delete from {@code parent}. */
    abstract String refusal(String parent, String child, boolean restrict);

    /** Parents 1 and 2 have children, parent 3 has none. */
    @BeforeEach
    void seed() throws SQLException {
        List<String> statements = new ArrayList<>(List.of(
                "DELETE FROM cparent", "DELETE FROM rchild", "DELETE FROM rparent", "DELETE FROM nchild",
                "DELETE FROM nparent", "DELETE FROM sparent", "DELETE FROM schild", "DELETE FROM tree",
                "DELETE FROM bleaf", "DELETE FROM bparent", "DELETE FROM grand", "DELETE FROM cchild"));
        for (String pair : List.of("c", "r", "n", "s")) {
            statements.add("INSERT INTO " + pair + "parent VALUES (1), (2), (3)");
            statements.add("INSERT INTO " + pair + "child VALUES (10, 1), (11, 1), (20, 2)");
        }
        statements.add("INSERT INTO tree VALUES (1, NULL), (2, 1), (3, 2), (4, NULL)");
        statements.add("INSERT INTO grand VALUES (1), (2)");
        statements.add("INSERT INTO mid VALUES (10, 1), (20, 2)");
        statements.add("INSERT INTO leaf VALUES (100, 10), (200, 20)");
        statements.add("INSERT INTO bparent VALUES (1), (2)");
        statements.add("INSERT INTO bmid VALUES (10, 1), (20, 2)");
        statements.add("INSERT INTO bleaf VALUES (100, 10)");
        execute(database(), statements.toArray(String[]::new));
    }

    List<String> tables() {
        return List.of("cparent", "cchild", "rparent", "rchild", "nparent", "nchild", "sparent", "schild", "tree",
                "grand", "mid", "leaf", "bparent", "bmid", "bleaf");
    }

    Map<String, List<String>> everyTable() throws SQLException {
        Map<String, List<String>> all = new LinkedHashMap<>();
        for (String table : tables()) {
            all.put(table, LinkedDeleteDatabases.rows(database(), table));
        }
        return all;
    }

    Stream<Surface> everySurface() {
        return surfaces().stream();
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void cascade_deletesTheChildren_andAnswersOnlyTheMatchedRow(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("cparent", List.of("2", "3"));
        expected.put("cchild", List.of("20:2"));

        Answer answer = delete(surface, "cparent", 1);

        assertDeleted(answer, 1);
        assertThat(everyTable()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void cascade_throughABulkDelete_deletesEveryChild(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("cparent", List.of("3"));
        expected.put("cchild", List.of());

        Answer answer = delete(surface, "cparent", 1, 2);

        assertDeleted(answer, 1, 2);
        assertThat(everyTable()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void setNull_keepsTheChildren_withoutAParent(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("sparent", List.of("2", "3"));
        expected.put("schild", List.of("10:null", "11:null", "20:2"));

        Answer answer = delete(surface, "sparent", 1);

        assertDeleted(answer, 1);
        assertThat(everyTable()).isEqualTo(expected);
    }

    Stream<Arguments> refusingRules() {
        return surfaces().stream().flatMap(surface -> Stream.of(
                Arguments.of(surface, "rparent", "rchild", true), Arguments.of(surface, "nparent", "nchild", false)));
    }

    @ParameterizedTest
    @MethodSource("refusingRules")
    void aReferencedRow_isRefused_andNothingChanges(Surface surface, String parent, String child, boolean restrict)
            throws Exception {
        Map<String, List<String>> before = everyTable();

        Answer answer = delete(surface, parent, 1);

        assertRefused(surface, answer, child + "_fk", refusal(parent, child, restrict));
        assertThat(everyTable()).isEqualTo(before);
    }

    /** Parent 3 could be deleted on its own: the refusal of parent 1 keeps it too. */
    @ParameterizedTest
    @MethodSource("refusingRules")
    void aBulkDeleteWithOneReferencedRow_deletesNothing(Surface surface, String parent, String child, boolean restrict)
            throws Exception {
        Map<String, List<String>> before = everyTable();

        Answer answer = delete(surface, parent, 3, 1);

        assertRefused(surface, answer, child + "_fk", refusal(parent, child, restrict));
        assertThat(everyTable()).isEqualTo(before);
    }

    @ParameterizedTest
    @MethodSource("refusingRules")
    void anUnreferencedRow_isDeleted(Surface surface, String parent, String child, boolean restrict) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put(parent, List.of("1", "2"));

        Answer answer = delete(surface, parent, 3);

        assertDeleted(answer, 3);
        assertThat(everyTable()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void aSelfReference_deletesTheWholeSubtree(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("tree", List.of("4:null"));

        Answer answer = delete(surface, "tree", 1);

        assertDeleted(answer, 1);
        assertThat(everyTable()).isEqualTo(expected);
    }

    /** Row 2 also goes by row 1's cascade; both were matched by the request, so both are answered. */
    @ParameterizedTest
    @MethodSource("everySurface")
    void aSelfReference_answersEveryMatchedRow_alsoOneTheCascadeReaches(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("tree", List.of("4:null"));

        Answer answer = delete(surface, "tree", 1, 2);

        assertDeleted(answer, 1, 2);
        assertThat(everyTable()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void aCascade_reachesTwoLevelsDown(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("grand", List.of("2"));
        expected.put("mid", List.of("20:2"));
        expected.put("leaf", List.of("200:20"));

        Answer answer = delete(surface, "grand", 1);

        assertDeleted(answer, 1);
        assertThat(everyTable()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void aRestrictBelowACascade_refusesTheWholeDelete(Surface surface) throws Exception {
        Map<String, List<String>> before = everyTable();

        Answer answer = delete(surface, "bparent", 2, 1);

        assertRefused(surface, answer, "bleaf_fk", refusal("bmid", "bleaf", true));
        assertThat(everyTable()).isEqualTo(before);
    }

    /** One mutation document is one transaction: the field that ran before the refused one is undone too. */
    @Test
    void aRefusedDelete_undoesAnEarlierDeleteOfTheSameMutation() throws Exception {
        Map<String, List<String>> before = everyTable();

        JsonNode body = MAPPER.readTree(graphql("mutation { "
                + "first: " + deleteField("cparent", 1) + " "
                + "second: " + deleteField("rparent", 1) + " }").body());

        assertThat(body.path("errors").path(0).path("extensions").path("code").asText())
                .isEqualTo("foreign_key_violation");
        assertThat(everyTable()).isEqualTo(before);
    }

    /** {@code max-affected} counts the rows the request matched, not the ones a foreign key's rule changes. */
    @Test
    void restMaxAffected_doesNotCountCascadedRows() throws Exception {
        HttpAnswer answer = restDelete("cparent?id=eq.1", "return=representation, max-affected=1");

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(LinkedDeleteDatabases.rows(database(), "cchild")).containsExactly("20:2");
    }

    @Test
    void restDryRun_leavesTheCascadedRows() throws Exception {
        Map<String, List<String>> before = everyTable();

        HttpAnswer answer = restDelete("cparent?id=eq.1", "return=representation, tx=rollback");

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(everyTable()).isEqualTo(before);
    }

    Answer delete(Surface surface, String table, Integer... ids) throws Exception {
        String in = Stream.of(ids).map(String::valueOf).collect(Collectors.joining(","));
        if (surface == Surface.REST) {
            String filter = ids.length == 1 ? "eq." + in : "in.(" + in + ")";
            HttpAnswer answer = restDelete(table + "?id=" + filter, "return=representation");
            JsonNode body = MAPPER.readTree(answer.body());
            return new Answer(answer.status(), ids(body.path("data")), body.path("code").asText(null),
                    body.path("constraint").asText(null), body.path("message").asText(null), answer.body());
        }
        String field = surface == Surface.GRAPHQL ? deleteField(table, ids) : "deleteFrom" + typeName(table)
                + "Collection(filter: { id: { in: [" + in + "] } }, atMost: 10) { id }";
        HttpAnswer answer = graphql("mutation { result: " + field + " }");
        JsonNode body = MAPPER.readTree(answer.body());
        JsonNode error = body.path("errors").path(0);
        return new Answer(answer.status(), ids(body.path("data").path("result")),
                error.path("extensions").path("code").asText(null),
                error.path("extensions").path("constraint").asText(null), error.path("message").asText(null),
                answer.body());
    }

    private String typeName(String table) {
        return capitalize(schema()) + capitalize(table);
    }

    private static String capitalize(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private String deleteField(String table, Integer... ids) {
        String in = Stream.of(ids).map(String::valueOf).collect(Collectors.joining(","));
        String where = ids.length == 1 ? "{ id: { eq: " + in + " } }" : "{ id: { in: [" + in + "] } }";
        return "delete" + typeName(table) + "(where: " + where + ") { id }";
    }

    private static List<Integer> ids(JsonNode rows) {
        List<Integer> ids = new ArrayList<>();
        if (rows.isArray()) {
            rows.forEach(row -> ids.add(row.path("id").asInt()));
        } else if (rows.isObject()) {
            ids.add(rows.path("id").asInt());
        }
        return ids;
    }

    private HttpAnswer graphql(String query) {
        return http.graphql("/" + PROJECT + "/graphql", query);
    }

    private HttpAnswer restDelete(String target, String prefer) {
        return http.delete("/" + PROJECT + "/api/v1/" + target, "Content-Profile", schema(), "Prefer", prefer);
    }

    static void assertDeleted(Answer answer, Integer... ids) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.code()).as(answer.body()).isNull();
        assertThat(answer.deleted()).as(answer.body()).containsExactlyInAnyOrder(ids);
    }

    /** The whole message is the expected one, so no row value, statement or context travels with it. */
    static void assertRefused(Surface surface, Answer answer, String constraint, String message) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(surface == Surface.REST ? 400 : 200);
        assertThat(answer.code()).as(answer.body()).isEqualTo("foreign_key_violation");
        assertThat(answer.constraint()).isEqualTo(constraint);
        assertThat(answer.message()).isEqualTo(message);
        assertThat(answer.deleted()).isEmpty();
        assertThat(answer.body()).doesNotContain("Key (", "DELETE FROM", "Exception");
    }
}
