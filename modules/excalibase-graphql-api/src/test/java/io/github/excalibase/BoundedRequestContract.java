package io.github.excalibase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.introspection.IntrospectionQuery;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The work a GraphQL request can ask for is bounded before any of it is done, over HTTP and on every database:
 * fragments are measured first, and what they expand to or how deep they nest is refused past a limit.
 */
abstract class BoundedRequestContract extends EngineIntegrationTest {

    static final String PROJECT = "test-proj";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final String INTROSPECTION = "__schema { queryType { name } }";

    /** The root field that lists the seeded table or collection, and the name of its type. */
    abstract String rootField();

    abstract String typeName();

    /** The schema question a client of this database asks, by default the one GraphiQL and code generators send. */
    String introspection() {
        return IntrospectionQuery.INTROSPECTION_QUERY;
    }

    private HttpAnswer post(String query) {
        return post(query, "");
    }

    private HttpAnswer post(String query, String operationName) {
        try {
            String body = MAPPER.writeValueAsString(Map.of("query", query, "operationName", operationName));
            return assertTimeoutPreemptively(LIMIT, () -> http.post("/" + PROJECT + "/graphql", body,
                    "Content-Type", "application/json"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertRefused(String query, String reason) {
        HttpAnswer answer = post(query);
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains(reason);
    }

    /** {@code count} fragments on {@code type}, each spreading the next {@code times} times, ending in {@code leaf}. */
    private static String fragments(String type, int count, int times, String leaf) {
        return IntStream.range(0, count).mapToObj(level -> "fragment F" + level + " on " + type + " { "
                        + (level < count - 1 ? ("...F" + (level + 1) + " ").repeat(times) : leaf) + " }")
                .collect(Collectors.joining(" "));
    }

    @Test
    void introspectionWithALongFragmentChainIsRefused() {
        assertRefused("{ " + INTROSPECTION + " ...F0 } " + fragments("Query", 990, 1, "__typename"),
                "nest deeper than 100");
    }

    @Test
    void introspectionWithALongChainNothingUsesIsRefused() {
        assertRefused("{ " + INTROSPECTION + " } " + fragments("Query", 990, 1, "__typename"), "nest deeper than 100");
    }

    @Test
    void aFragmentChainPastTheSelectionLimitOnDataIsRefused() {
        assertRefused("{ " + rootField() + " { ...F0 } } " + fragments(typeName(), 1000, 1, "id"), "more than 1000");
    }

    @Test
    void fragmentsThatDoubleAreRefused() {
        assertRefused("{ " + rootField() + " { ...F0 } } " + fragments(typeName(), 30, 2, "id"), "more than 1000");
    }

    @Test
    void fragmentsThatDoubleIntoAMissingOneAreRefused() {
        assertRefused("{ " + rootField() + " { ...F0 } } " + fragments(typeName(), 40, 2, "...Nope"),
                "Unknown fragment 'Nope'");
    }

    @Test
    void theSameAbuseManyTimesAtOnceIsRefusedEveryTime() {
        String query = "{ " + INTROSPECTION + " ...F0 } " + fragments("Query", 990, 1, "__typename");
        assertTimeoutPreemptively(LIMIT, () -> assertThat(IntStream.range(0, 20).parallel()
                .map(i -> post(query).status()).boxed()).containsOnly(400));
    }

    @Test
    void aQueryThatDoesNotParseStillAnswersItsError() {
        HttpAnswer answer = post("{ " + rootField() + " {");
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("\"errors\"");
    }

    @Test
    void aQueryLargerThanTheParserReadsAnswersAnErrorAndNoData() {
        HttpAnswer answer = post("{ " + rootField() + " { " + "id ".repeat(40_000) + "} }");
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("\"errors\"").doesNotContain("seeded");
    }

    @Test
    void onlyTheNamedOperationIsCounted() {
        String six = "{ " + rootField() + " { " + "id ".repeat(600) + "} }";
        HttpAnswer answer = post("query A " + six + " query B " + six, "A");
        assertThat(answer.status()).as(answer.body()).isNotEqualTo(400);
        assertThat(answer.body()).doesNotContain("more than 1000");
    }

    @Test
    void theIntrospectionQueryClientsSendIsAnswered() {
        HttpAnswer answer = post(introspection());
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains(typeName()).doesNotContain("\"errors\"");
    }

    @Test
    void aClientQueryBuiltFromNestedFragmentsIsAnswered() {
        HttpAnswer answer = post("query Page { " + rootField() + " { ...Card } } "
                + "fragment Card on " + typeName() + " { ...Head ... on " + typeName() + " { name } } "
                + "fragment Head on " + typeName() + " { ...Key __typename } "
                + "fragment Key on " + typeName() + " { id }");
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("seeded").doesNotContain("\"errors\"");
    }
}
