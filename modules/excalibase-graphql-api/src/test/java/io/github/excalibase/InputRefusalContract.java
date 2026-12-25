package io.github.excalibase;

import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** A value the request got wrong is a readable refusal, never a server error and never silently another value. */
abstract class InputRefusalContract extends EngineIntegrationTest {

    static final String REST = "/test-proj/api/v1/";
    static final String GRAPHQL = "/test-proj/graphql";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    GraphqlSchemaManager schemas;

    abstract void execute(String sql);

    /** The list field of the {@code input_rows} table. */
    abstract String field();

    @BeforeAll
    void createTables() {
        execute("CREATE TABLE input_rows (id INT PRIMARY KEY, small SMALLINT, big BIGINT, name VARCHAR(20))");
        execute("CREATE TABLE input_children (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES input_rows (id))");
    }

    /** Fresh rows each time, so a write that should have been refused is seen by the one test that made it. */
    @BeforeEach
    void seed() {
        execute("DELETE FROM input_rows");
        execute("INSERT INTO input_rows VALUES (1, 1, 1, 'ab'), (2, 2, 2, 'cd'), (3, 3, 3, 'ef')");
        schemas.reloadIfSchemaChanged();
    }

    static void assertNoInternals(HttpAnswer answer) {
        assertThat(answer.body()).doesNotContain("SELECT", "Exception", "java.", "jdbc", "input_rows WHERE");
    }

    int rowCount() {
        return http.get(REST + "input_rows?select=id").json().get("data").size();
    }

    private HttpAnswer graphql(String query) {
        return http.graphql(GRAPHQL, query);
    }

    private void assertGraphqlRefused(HttpAnswer answer, String mentions) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).contains(mentions);
        assertNoInternals(answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"match.(", "imatch.%5Ba", "match.a%7B2,1%7D"})
    @DisplayName("REST: a regular expression the database cannot read is a 400 with a sentence")
    void badRegexOverRest(String filter) {
        HttpAnswer answer = http.get(REST + "input_rows?name=" + filter.replace("(", "%28"));

        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().get("code").asText()).isEqualTo("invalid_value");
        assertThat(answer.json().get("message").asText()).containsIgnoringCase("regular expression");
        assertNoInternals(answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"regex", "iregex"})
    @DisplayName("GraphQL: a regular expression the database cannot read is a refusal, not an internal error")
    void badRegexOverGraphql(String operator) {
        HttpAnswer answer = graphql("{ " + field() + "(where: { name: { " + operator + ": \"(\" } }) { id } }");

        assertGraphqlRefused(answer, "regular expression");
        assertThat(answer.json().at("/errors/0/extensions/code").asText()).isEqualTo("invalid_value");
    }

    @Test
    void goodRegexStillMatches() {
        assertThat(http.get(REST + "input_rows?name=match.%5Ea").json().get("data")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit: 4294967297", "offset: 999999999999", "offset: 4294967296", "first: 4294967297",
            "limit: 2147483648", "limit: 99999999999999999999", "limit: -4294967295", "limit: 1.5", "limit: \"1\""})
    @DisplayName("GraphQL: a limit or offset that is not a 32-bit integer is refused, never wrapped")
    void listArgumentOutOfRange(String argument) {
        assertGraphqlRefused(graphql("{ " + field() + "(" + argument + ") { id } }"),
                argument.substring(0, argument.indexOf(':')));
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "1.5", "\"1\""})
    void listArgumentFromAVariable(String value) {
        HttpAnswer answer = http.postJson(GRAPHQL, Map.of("query",
                "query ($n: Int) { " + field() + "(limit: $n) { id } }",
                "variables", Map.of("n", json(value))));

        assertGraphqlRefused(answer, "limit");
    }

    private static Object json(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"first: 4294967297", "last: 4294967297"})
    void connectionArgumentOutOfRange(String argument) {
        assertGraphqlRefused(graphql("{ " + field() + "Connection(" + argument + ") { edges { node { id } } } }"),
                argument.substring(0, argument.indexOf(':')));
    }

    @Test
    void largestIntegerIsStillAnOrdinaryLimit() {
        HttpAnswer answer = graphql("{ " + field() + "(limit: 2147483647, offset: 1) { id } }");

        assertThat(answer.json().at("/data/" + field())).as(answer.body()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit=4294967297", "offset=4294967297", "first=4294967297", "first=abc", "first=-1"})
    @DisplayName("REST: a paging parameter that is not a 32-bit integer from 0 is a 400 naming it")
    void restPagingOutOfRange(String query) {
        HttpAnswer answer = http.get(REST + "input_rows?" + query);

        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains(query.substring(0, query.indexOf('=')));
        assertNoInternals(answer);
    }

    @Test
    void contentRangeOfTheLargestOffsetDoesNotWrap() {
        HttpAnswer answer = http.get(REST + "input_rows?offset=2147483647", "Prefer", "count=exact");

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.header("Content-Range")).doesNotStartWith("-").doesNotContain("--");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "-1", "many"})
    @DisplayName("a max-affected that cannot be read refuses the write; it is never dropped")
    void unreadableMaxAffected(String limit) {
        HttpAnswer answer = http.delete(REST + "input_rows?id=gt.0", "Prefer", "max-affected=" + limit);

        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains("max-affected");
        assertThat(rowCount()).isEqualTo(3);
    }
}
