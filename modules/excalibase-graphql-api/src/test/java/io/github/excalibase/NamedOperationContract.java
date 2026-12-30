package io.github.excalibase;

import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Only the operation the request names is run (GraphQL specification, "GetOperation"). */
abstract class NamedOperationContract extends EngineIntegrationTest {

    private static final String GRAPHQL = "/test-proj/graphql";
    private static final String NO_NAME = "Must provide operation name if query contains multiple operations.";
    private static final String NOT_UNIQUE = "Operation names must be unique.";

    @Inject
    GraphqlSchemaManager schemas;

    @Inject
    MeterRegistry meters;

    abstract void execute(String sql);

    /** The GraphQL type name of the {@code named_rows} table. */
    abstract String type();

    @BeforeAll
    void createTable() {
        execute("CREATE TABLE named_rows (id INT PRIMARY KEY, note VARCHAR(20))");
    }

    @BeforeEach
    void seed() {
        execute("DELETE FROM named_rows");
        execute("INSERT INTO named_rows VALUES (1, 'seed')");
        schemas.reloadIfSchemaChanged();
    }

    private String list() {
        return Character.toLowerCase(type().charAt(0)) + type().substring(1);
    }

    private String insert(String name, int id) {
        return "mutation " + name + " { create" + type() + "(input: {id: " + id + ", note: \"new\"}) { id } }";
    }

    private String read(String name, String alias) {
        return "query " + name + " { " + alias + ": " + list() + " { id } }";
    }

    private HttpAnswer send(String query, Object operationName) {
        Map<String, Object> body = new HashMap<>();
        body.put("query", query);
        body.put("operationName", operationName);
        return http.postJson(GRAPHQL, body);
    }

    private int rows() {
        return http.graphql(GRAPHQL, "{ " + list() + " { id } }").json().at("/data/" + list()).size();
    }

    private void assertRefused(HttpAnswer answer, String sentence) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).isEqualTo(sentence);
        assertThat(answer.json().has("data")).as(answer.body()).isFalse();
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    @DisplayName("a mutation before the named query is not run")
    void theMutationBeforeTheNamedQueryIsNotRun() {
        HttpAnswer answer = send(insert("M", 2) + " " + read("Q", "asked"), "Q");

        assertThat(answer.json().at("/data/asked")).as(answer.body()).hasSize(1);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void theMutationBehindTheNamedQueryIsNotRun() {
        HttpAnswer answer = send(read("Q", "asked") + " " + insert("M", 2), "Q");

        assertThat(answer.json().at("/data/asked")).as(answer.body()).hasSize(1);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void theNamedMutationBehindAQueryIsRun() {
        HttpAnswer answer = send(read("Q", "asked") + " " + insert("M", 2), "M");

        assertThat(answer.body()).doesNotContain("errors", "asked");
        assertThat(rows()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"first", "second", "third"})
    void theNamedOperationRunsWhereverItStands(String name) {
        String document = read("first", "first") + " " + read("second", "second") + " " + read("third", "third");

        HttpAnswer answer = send(document, name);

        assertThat(answer.json().get("data").fieldNames()).toIterable().as(answer.body()).containsExactly(name);
    }

    @Test
    @DisplayName("the same document sent with another name answers that name: nothing kept by the text alone")
    void theSameDocumentTwiceWithTwoNames() {
        String document = insert("M", 2) + " " + read("Q", "asked");

        assertThat(send(document, "Q").body()).contains("asked");
        assertThat(send(document, "M").body()).doesNotContain("asked", "errors");
        assertThat(send(document, "Q").json().at("/data/asked")).hasSize(2);
        assertThat(rows()).isEqualTo(2);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @DisplayName("several operations and no name run nothing")
    void severalOperationsWithoutANameAreRefused(String name) {
        assertRefused(send(insert("M", 2) + " " + read("Q", "asked"), name), NO_NAME);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void oneOperationRunsWithoutAName(String name) {
        HttpAnswer answer = send(insert("M", 2), name);

        assertThat(answer.body()).doesNotContain("errors");
        assertThat(rows()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Q", " ", "m"})
    @DisplayName("an unknown name runs nothing, even when the document holds one operation")
    void anUnknownNameIsRefused(String name) {
        assertRefused(send(insert("M", 2), name), "Unknown operation named '" + name + "'.");
    }

    @Test
    void anUnnamedOperationCannotBeNamed() {
        assertRefused(send("mutation { create" + type() + "(input: {id: 2}) { id } }", "M"),
                "Unknown operation named 'M'.");
    }

    @Test
    void aNameOnlyAFragmentHasIsUnknown() {
        String document = insert("M", 2) + " fragment F on " + type() + " { id }";

        assertRefused(send(document, "F"), "Unknown operation named 'F'.");
    }

    @Test
    void aNameThatIsNoStringIsRefused() {
        assertRefused(send(insert("M", 2), 7), "'operationName' must be a string");
    }

    @Test
    void twoOperationsWithOneNameAreRefused() {
        assertRefused(send(insert("M", 2) + " " + read("M", "asked"), "M"), NOT_UNIQUE);
        assertRefused(send(insert("M", 2) + " " + read("M", "asked"), null), NOT_UNIQUE);
    }

    @Test
    void twoOperationsWithoutNamesAreRefused() {
        String document = "mutation { create" + type() + "(input: {id: 2}) { id } } { " + list() + " { id } }";

        assertRefused(send(document, null), NOT_UNIQUE);
    }

    @Test
    void theNamedOperationKeepsItsFragmentsAndFieldOrder() {
        String document = insert("M", 2) + " query Q { asked: " + list() + " { ...F id } }"
                + " fragment F on " + type() + " { note }";

        HttpAnswer answer = send(document, "Q");

        assertThat(answer.json().at("/data/asked/0").fieldNames()).toIterable().as(answer.body())
                .containsExactly("note", "id");
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void oneOfAThousandOperationsRuns() {
        String document = IntStream.range(0, 1000).mapToObj(i -> read("q" + i, "a" + i))
                .collect(Collectors.joining(" "));

        HttpAnswer answer = send(document, "q999");

        assertThat(answer.json().get("data").fieldNames()).toIterable().as(answer.body()).containsExactly("a999");
    }

    @Test
    @DisplayName("one document asked for two names at the same moment: each answer is its own")
    void theSameDocumentAtTheSameMomentWithTwoNames() {
        String document = read("A", "a") + " " + read("B", "b");

        List<String> wrong = IntStream.range(0, 100).parallel().mapToObj(i -> i % 2 == 0 ? "A" : "B")
                .filter(name -> !send(document, name).body().startsWith("{\"data\":{\"" + name.toLowerCase(Locale.ROOT)))
                .toList();

        assertThat(wrong).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"fragment F on Anything { id }", "# nothing here"})
    @DisplayName("a document with no operation is refused as before")
    void aDocumentWithoutAnOperationRunsNothing(String document) {
        HttpAnswer answer = send(document, null);

        assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).isNotBlank();
        assertThat(answer.json().has("data")).isFalse();
    }

    @Test
    @DisplayName("depth is judged on the named operation only")
    void anotherOperationTooDeepRefusesNothing() {
        String deep = "query Deep { " + "a { ".repeat(20) + "b" + " }".repeat(20) + " }";
        String document = deep + " " + read("Q", "asked");

        assertThat(send(document, "Q").body()).doesNotContain("errors").contains("asked");
        assertThat(send(document, "Deep").json().at("/errors/0/message").asText()).contains("depth");
    }

    /** A query behind a mutation named M that spreads {@code W}, a fragment of its own. */
    private String behindAWriter(String query, String fragments) {
        return "mutation M { create" + type() + "(input: {id: 2, note: \"new\"}) { ...W } } " + query
                + " fragment W on " + type() + " { id }" + fragments;
    }

    private void assertAnswers(HttpAnswer answer, String... fields) {
        assertThat(answer.body()).doesNotContain("errors");
        assertThat(answer.json().get("data").fieldNames()).toIterable().as(answer.body())
                .containsExactlyInAnyOrder(fields);
        assertThat(rows()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"asked: %s { id }", "__typename", "__schema { queryType { name } }",
            "__type(name: \"Query\") { name }"})
    @DisplayName("a fragment only the other operation uses does not refuse the named one")
    void aFragmentOnlyTheOtherOperationUsesIsDropped(String field) {
        String selection = String.format(field, list());

        assertAnswers(send(behindAWriter("query Q { " + selection + " }", ""), "Q"), selection.split("[:( ]")[0]);
    }

    @Test
    void introspectionBesideDataKeepsTypenameWhenTheOtherOperationHasAFragment() {
        assertAnswers(send(behindAWriter("query Q { __typename asked: " + list() + " { id } }", ""), "Q"),
                "__typename", "asked");
    }

    @Test
    void eachOperationKeepsItsOwnFragment() {
        String document = behindAWriter("query Q { __schema { ...S } asked: " + list() + " { ...R } }",
                " fragment S on __Schema { queryType { name } } fragment R on " + type() + " { note }");

        assertAnswers(send(document, "Q"), "__schema", "asked");
        assertThat(send(document, "M").body()).doesNotContain("errors", "asked");
        assertThat(rows()).isEqualTo(2);
    }

    @Test
    void aFragmentBothOperationsUseStays() {
        String document = behindAWriter("query Q { __typename asked: " + list() + " { ...W } }", "");

        assertAnswers(send(document, "Q"), "__typename", "asked");
        assertThat(send(document, "M").body()).doesNotContain("errors", "asked");
        assertThat(rows()).isEqualTo(2);
    }

    @Test
    void fragmentsUsedThroughAnotherFragmentFollowTheirOperation() {
        String document = behindAWriter("query Q { __typename asked: " + list() + " { ...A } }",
                " fragment A on " + type() + " { ... on " + type() + " { ...B } } fragment B on " + type()
                        + " { note }");

        HttpAnswer answer = send(document, "Q");

        assertAnswers(answer, "__typename", "asked");
        assertThat(answer.json().at("/data/asked/0/note").asText()).isEqualTo("seed");
    }

    private String cycle() {
        return " fragment A on " + type() + " { ...B } fragment B on " + type() + " { id ...A }";
    }

    @ParameterizedTest
    @ValueSource(strings = {"asked: %s { ...A }", "__typename asked: %s { ...A }"})
    @Timeout(10)
    @DisplayName("fragments that use each other are refused when the named operation uses them")
    void aCycleTheNamedOperationUsesIsRefused(String field) {
        HttpAnswer answer = send(behindAWriter("query Q { " + String.format(field, list()) + " }", cycle()), "Q");

        assertThat(answer.json().has("errors")).as(answer.body()).isTrue();
        assertThat(answer.body()).doesNotContain("\"asked\"");
        assertThat(rows()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"asked: %s { id }", "__typename"})
    @Timeout(10)
    void aCycleOnlyTheOtherOperationUsesIsDropped(String field) {
        String document = "mutation M { create" + type() + "(input: {id: 2}) { ...A } } query Q { "
                + String.format(field, list()) + " }" + cycle();

        assertThat(send(document, "Q").body()).doesNotContain("errors");
        assertThat(send(document, "M").json().has("errors")).isTrue();
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    @DisplayName("a fragment nobody uses stays: data answers and introspection refuses, as with one operation")
    void aFragmentNobodyUsesAnswersAsBefore() {
        String unused = " fragment Orphan on " + type() + " { id }";

        assertAnswers(send(behindAWriter("query Q { asked: " + list() + " { id } }", unused), "Q"), "asked");
        for (String document : List.of(behindAWriter("query Q { __typename }", unused),
                "query Q { __typename }" + unused)) {
            HttpAnswer answer = send(document, "Q");
            assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body())
                    .contains("Unused fragment 'Orphan'");
        }
    }

    /** {@code count} fragments {@code F0..}, each spreading the next {@code width}; the last selects {@code id}. */
    private String fragments(int count, int width) {
        return IntStream.range(0, count).mapToObj(i -> " fragment F" + i + " on " + type() + " { "
                + (i == count - 1 ? "id" : IntStream.rangeClosed(i + 1, Math.min(count - 1, i + width))
                        .mapToObj(next -> "...F" + next).collect(Collectors.joining(" "))) + " }")
                .collect(Collectors.joining());
    }

    @ParameterizedTest
    @CsvSource({"1000, 1", "1000, 3"})
    @Timeout(10)
    @DisplayName("a thousand fragments of the other operation, in a chain or a net, do not slow the named one")
    void aThousandFragmentsOfTheOtherOperationAreDropped(int count, int width) {
        String document = "mutation M { create" + type() + "(input: {id: 2}) { ...F0 } } "
                + "query Q { __typename asked: " + list() + " { id } }" + fragments(count, width);

        assertAnswers(send(document, "Q"), "__typename", "asked");
    }

    @ParameterizedTest
    @CsvSource({"998, 1, true", "1000, 3, false"})
    @Timeout(10)
    @DisplayName("about a thousand fragments of the named operation: a chain within the limit answers, a net is refused")
    void aThousandFragmentsOfTheNamedOperationAreBounded(int count, int width, boolean answered) {
        String document = behindAWriter("query Q { asked: " + list() + " { ...F0 } }", fragments(count, width));

        HttpAnswer answer = send(document, "Q");

        assertThat(answer.json().at("/data/asked").size()).as(answer.body()).isEqualTo(answered ? 1 : 0);
        assertThat(answer.json().has("errors")).as(answer.body()).isNotEqualTo(answered);
        assertThat(rows()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"__typename", "__schema { queryType { name } }"})
    void theNamedIntrospectionRunsNoMutation(String field) {
        HttpAnswer answer = send(insert("M", 2) + " query Q { " + field + " }", "Q");

        assertThat(answer.json().get("data").size()).as(answer.body()).isEqualTo(1);
        assertThat(answer.body()).doesNotContain("errors");
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void theNamedMutationBehindAnIntrospectionIsRun() {
        HttpAnswer answer = send("query Q { __typename } " + insert("M", 2), "M");

        assertThat(answer.body()).doesNotContain("errors", "__typename");
        assertThat(rows()).isEqualTo(2);
    }

    @Test
    void theNamedQueryWithIntrospectionAndDataRunsBothAndNoMutation() {
        HttpAnswer answer = send(insert("M", 2) + " query Q { __typename asked: " + list() + " { id } }", "Q");

        assertThat(answer.json().get("data").fieldNames()).toIterable().as(answer.body())
                .containsExactlyInAnyOrderElementsOf(List.of("__typename", "asked"));
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    @DisplayName("an error is counted under the type of the operation that ran")
    void theMetricNamesTheOperationThatRan() {
        double before = meters.counter("graphql.request.errors", "operation.type", "query").count();

        send(insert("M", 2) + " query Q { nothingHere { id } }", "Q");

        assertThat(meters.counter("graphql.request.errors", "operation.type", "query").count()).isEqualTo(before + 1);
    }
}
