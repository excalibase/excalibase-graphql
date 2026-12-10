package io.github.excalibase.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.language.Document;
import graphql.parser.Parser;
import io.github.excalibase.http.Reply;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The answer's fields come back in the order the query selected them, and reaching that order copies nothing. */
class SelectionOrderTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode data(String json) throws Exception {
        return JSON.readTree(json);
    }

    private static HttpResponse<Object> ordered(JsonNode data, String query) {
        Document document = new Parser().parseDocument(query);
        return SelectionOrder.apply(Reply.ok(Map.of("data", data)), document);
    }

    private static JsonNode dataOf(HttpResponse<Object> answer) {
        return (JsonNode) ((Map<?, ?>) answer.body()).get("data");
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    @DisplayName("rows come back in the selected order, not the database's key order")
    void rowsFollowTheSelection() throws Exception {
        JsonNode answered = dataOf(ordered(
                data("{\"users\":[{\"id\":1,\"name\":\"a\",\"email\":\"e\"},{\"id\":2,\"name\":\"b\",\"email\":\"f\"}]}"),
                "{ users { email name id } }"));

        answered.get("users").forEach(row -> assertThat(names(row)).containsExactly("email", "name", "id"));
    }

    @Test
    @DisplayName("aliases, nested objects and fragments are ordered as selected")
    void nestedAliasesAndFragments() throws Exception {
        JsonNode answered = dataOf(ordered(
                data("{\"u\":{\"id\":1,\"orders\":[{\"id\":1,\"total\":3}],\"orders_alias\":\"a\"}}"),
                "{ u: users { ...Head orders { total id } } } fragment Head on users { orders_alias: name id }"));

        assertThat(names(answered.get("u"))).containsExactly("orders_alias", "id", "orders");
    }

    @Test
    @DisplayName("a selected field the database answered as null keeps its place")
    void nullFieldKeepsItsPlace() throws Exception {
        JsonNode answered = dataOf(ordered(data("{\"u\":{\"id\":1,\"name\":null}}"), "{ u { name id } }"));

        assertThat(names(answered.get("u"))).containsExactly("name", "id");
        assertThat(answered.get("u").get("name").isNull()).isTrue();
    }

    @Test
    @DisplayName("the answer's own tree is ordered, not copied into a second one")
    void doesNotRebuildTheTree() throws Exception {
        JsonNode original = data("{\"users\":[{\"id\":1,\"name\":\"a\",\"orders\":[{\"id\":1,\"total\":3}]}]}");
        JsonNode users = original.get("users");
        JsonNode row = users.get(0);

        JsonNode answered = dataOf(ordered(original, "{ users { name id orders { total id } } }"));

        assertThat(answered).isSameAs(original);
        assertThat(answered.get("users")).isSameAs(users);
        assertThat(answered.get("users").get(0)).isSameAs(row);
        assertThat(names(row)).containsExactly("name", "id", "orders");
    }

    @Test
    @DisplayName("a field the query did not select keeps its place after the selected ones; a repeated field is kept once")
    void unselectedFieldsFollowAndRepeatsHold() throws Exception {
        JsonNode answered = dataOf(ordered(data("{\"u\":{\"id\":1,\"extra\":2,\"name\":\"a\"}}"),
                "{ u { name id name } }"));

        assertThat(names(answered.get("u"))).containsExactly("name", "id", "extra");
    }
}
