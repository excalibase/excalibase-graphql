package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.WsClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No answer of the running engine shows a stack trace, a class name or a file name, whatever the request.
 * Fixture: the {@code items} table of {@link ResponseShapeContract}.
 */
abstract class IntrospectionErrorContract extends EngineIntegrationTest {

    /** What only the engine's own code could have put in an answer. */
    static final Pattern INTERNAL = Pattern.compile("stackTrace|className|java\\.|\\.java\\b|graphql\\.|io\\.github"
            + "|Exception\\b|LinkedHashMap|ArrayList|\\bMap1\\b|\\bList12\\b|xAC\\\\+xED");

    /** The GraphQL query field of the items table. */
    abstract String itemsField();

    Stream<Map<String, Object>> graphqlRequests() {
        String items = itemsField();
        String schema = "{ __schema { queryType { name } } }";
        return Stream.of(
                Map.of("query", "query A { __typename } query B { __typename }"),
                Map.of("query", "query A { __typename } query B { __typename }", "operationName", "Nothing"),
                Map.of("query", schema, "operationName", "Nothing"),
                Map.of("query", "{ __schema { nothing } }"),
                Map.of("query", "{ __typename } fragment F on Query { __typename }"),
                Map.of("query", "{ __schema { ...A } } fragment A on __Schema { ...A }"),
                Map.of("query", "{ __schema { types { " + "fields { type { ".repeat(30) + "name" + " } }".repeat(30) + " } } }"),
                Map.of("query", "query($n: String!) { __type(name: $n) { name } }"),
                Map.of("query", "query($n: String!) { __type(name: $n) { name } }", "variables", Map.of("n", Map.of("a", 1))),
                Map.of("query", "query($n: String!) { __type(name: $n) { name } }", "variables", "not an object"),
                Map.of("query", "query($d: Boolean) { __type(name: \"Query\") { fields(includeDeprecated: $d) { name } } }",
                        "variables", Map.of("d", List.of("a", "b"))),
                Map.of("query", "query($l: Int) { __typename " + items + "(limit: $l) { id } }",
                        "variables", Map.of("l", Map.of("a", 1))),
                Map.of("query", "{ __typename " + items + " { nothing } }"),
                Map.of("query", "{ " + items + " { nothing } }"),
                Map.of("query", "{ " + items + "(limit: 99999999999999999999) { id } }"),
                Map.of("query", "query($l: Int) { " + items + "(limit: $l) { id } }", "variables", Map.of("l", "ten")),
                Map.of("query", "{ " + items + "(where: { id: { eq: \"x\" } }) { id } }"),
                Map.of("query", "{ __schema {"),
                Map.of("query", "mutation($q: Int) { create" + capitalised(items) + "(input: { id: 90, name: \"x\", "
                        + "active: true, created_at: \"2026-01-01T00:00:00Z\", qty: $q }) { id } }",
                        "variables", Map.of("q", Map.of("a", 1))),
                Map.of("query", "mutation($q: String) { create" + capitalised(items) + "(input: { id: 91, name: $q, "
                        + "active: true, created_at: \"2026-01-01T00:00:00Z\" }) { id } }",
                        "variables", Map.of("q", List.of("a", "b"))));
    }

    private static String capitalised(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    static void assertNothingInternal(Object request, HttpAnswer answer) {
        assertThat(answer.body()).as("%s -> %s", request, answer.status()).doesNotContainPattern(INTERNAL);
    }

    @ParameterizedTest
    @MethodSource("graphqlRequests")
    void aGraphqlAnswerShowsNothingInternal(Map<String, Object> request) {
        HttpAnswer answer = http.postJson("/test-proj/graphql", request);

        assertNothingInternal(request, answer);
        for (JsonNode error : answer.json().path("errors")) {
            assertThat(error.path("message").asText()).as(answer.body()).isNotBlank();
        }
    }

    @Test
    @DisplayName("an introspection error keeps its message and locations")
    void messageAndLocationsStay() {
        JsonNode error = http.graphql("/test-proj/graphql", "{ __schema { nothing } }").json().path("errors").path(0);

        assertThat(error.path("message").asText()).contains("nothing");
        assertThat(error.path("locations").path(0).path("line").asInt()).isEqualTo(1);
        assertThat(error.path("extensions").path("classification").asText()).isEqualTo("ValidationError");
    }

    @Test
    void theSameBadRequestManyTimesAtOnceShowsNothingInternal() {
        var request = Map.of("query", "query A { __typename } query B { __typename }");

        List<HttpAnswer> answers = Stream.iterate(0, i -> i + 1).limit(40).parallel()
                .map(i -> http.postJson("/test-proj/graphql", request)).toList();

        answers.forEach(answer -> assertNothingInternal(request, answer));
    }

    Stream<String> restRequests() {
        return Stream.of("items?limit=abc", "items?limit=99999999999999999999", "items?offset=-1", "items?id=eq.abc",
                "items?id=nothing.1", "items?id=in.(a", "items?order=id.sideways", "items?nothing=eq.1",
                "items?select=nothing", "items?select=id(", "items?or=(", "items?created_at=eq.abc", "items?day=eq.abc",
                "items?active=eq.abc", "items?first=abc", "items?after=abc", "nothing", "rpc/nothing");
    }

    @ParameterizedTest
    @MethodSource("restRequests")
    void aRestReadShowsNothingInternal(String path) {
        assertNothingInternal(path, http.get("/test-proj/api/v1/" + path));
    }

    Stream<String> restBodies() {
        return Stream.of("", "{", "[1]", "\"text\"", "{\"nothing\": 1}", "{\"id\": \"abc\"}", "{\"qty\": {\"a\": 1}}", "{\"name\": {\"a\": 1}}", "{\"active\": {\"a\": 1}}",
                "{\"qty\": [\"a\", \"b\"]}", "{\"day\": {\"a\": 1}}",
                "{\"created_at\": \"abc\"}", "{\"id\": 1, \"name\": \"again\"}", "[".repeat(2_000) + "]".repeat(2_000));
    }

    @ParameterizedTest
    @MethodSource("restBodies")
    void aRestWriteShowsNothingInternal(String body) {
        assertNothingInternal(body, http.send("POST", "/test-proj/api/v1/items", body, "Content-Type", "application/json"));
        assertNothingInternal(body, http.send("PATCH", "/test-proj/api/v1/items?id=eq.999999", body,
                "Content-Type", "application/json"));
    }

    @Test
    void aWebSocketAnswerShowsNothingInternal() throws Exception {
        URI uri = URI.create("ws://localhost:" + server.getPort() + "/test-proj/graphql");
        try (WsClient socket = WsClient.open(uri, null, List.of("graphql-transport-ws"))) {
            socket.sendJson(Map.of("type", "connection_init"));
            socket.await("connection_ack");
            for (String query : List.of("{ __schema { nothing } }", "query A { __typename } query B { __typename }",
                    "subscription { nothingChanges { id } }", "subscription {")) {
                socket.sendJson(Map.of("type", "subscribe", "id", "1",
                        "payload", Map.of("query", query, "operationName", "Nothing")));
                JsonNode answer = socket.await("error");
                assertThat(answer.toString()).as(query).doesNotContainPattern(INTERNAL);
                assertThat(answer.path("payload").path("message").asText()).isNotBlank();
            }
        }
    }
}
