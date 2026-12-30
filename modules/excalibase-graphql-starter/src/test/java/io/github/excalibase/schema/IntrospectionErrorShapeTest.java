package io.github.excalibase.schema;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** An introspection error is written as the GraphQL rule says, never as the Java object behind it. */
class IntrospectionErrorShapeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern JAVA_CLASS =
            Pattern.compile("\\b(LinkedHashMap|HashMap|Map\\d|MapN|ArrayList|List\\d+|ListN)\\b|(was|was a|of type) '(Map|List|Integer|Long|Double)'");
    private static final IntrospectionHandler HANDLER = new IntrospectionHandler(schema());

    private static SchemaInfo schema() {
        SchemaInfo info = new SchemaInfo();
        info.addColumn("users", "id", "integer");
        info.addColumn("users", "name", "varchar");
        info.addPrimaryKey("users", "id");
        return info;
    }

    static Stream<Arguments> badRequests() {
        String deep = "{ __schema { types { " + "fields { type { ".repeat(40) + "name" + " } }".repeat(40) + " } } }";
        String huge = IntStream.range(0, 5_000).mapToObj(i -> "a" + i + ": __nothing").collect(Collectors.joining(" "));
        return Stream.of(
                Arguments.of("two operations, none named", "query A { __typename } query B { __typename }", Map.of()),
                Arguments.of("only a fragment", "fragment F on Query { __typename }", Map.of()),
                Arguments.of("unknown field", "{ __schema { nothing } }", Map.of()),
                Arguments.of("unused fragment", "{ __typename } fragment F on Query { __typename }", Map.of()),
                Arguments.of("circular fragments",
                        "{ __schema { ...A } } fragment A on __Schema { ...B } fragment B on __Schema { ...A }", Map.of()),
                Arguments.of("too deep", deep, Map.of()),
                Arguments.of("bad faith introspection",
                        "{ __type(name: \"users\") { fields { type { fields { type { fields { name } } } } } } }", Map.of()),
                Arguments.of("unknown type of a variable", "query($a: Nothing) { __type(name: $a) { name } }", Map.of()),
                Arguments.of("variable missing", "query($n: String!) { __type(name: $n) { name } }", Map.of()),
                Arguments.of("variable null", "query($n: String! = \"x\") { __type(name: $n) { name } }",
                        Collections.singletonMap("n", null)),
                Arguments.of("variable of another type", "query($n: String!) { __type(name: $n) { name } }",
                        Map.of("n", Map.of("a", 1))),
                Arguments.of("variable a list", "query($d: Boolean) { __type(name: \"users\") { fields(includeDeprecated: $d) { name } } }",
                        Map.of("d", List.of("a", "b"))),
                Arguments.of("input object given as text", "query($w: UsersWhereInput) { __typename users(where: $w) { id } }",
                        Map.of("w", "text")),
                Arguments.of("input object with an unknown key", "query($w: UsersWhereInput) { __typename users(where: $w) { id } }",
                        Map.of("w", Map.of("nothing", 1))),
                Arguments.of("unknown input type", "query($o: usersOrderByInput) { __typename users(orderBy: $o) { id } }",
                        Map.of("o", Map.of("id", "SIDEWAYS"))),
                Arguments.of("number too large", "query($l: Int) { __typename users(limit: $l) { id } }",
                        Map.of("l", 99_999_999_999L)),
                Arguments.of("syntax", "{ __schema {", Map.of()),
                Arguments.of("empty", "", Map.of()),
                Arguments.of("huge", "{ " + huge + " }", Map.of()));
    }

    /** A variable of each input type, given a value of every wrong JSON kind, as the server reads JSON. */
    static Stream<Arguments> wrongVariableValues() {
        List<Object> values = List.of(new LinkedHashMap<>(Map.of("a", 1)), new ArrayList<>(List.of("a", "b")),
                "text", 1, 99_999_999_999L, 1.5, true, new ArrayList<>(List.of(new LinkedHashMap<>())));
        return Stream.of("Int", "Float", "String", "Boolean", "ID", "BigInteger", "BigDecimal", "UsersWhereInput",
                        "[Int!]", "[UsersWhereInput!]", "__TypeKind")
                .flatMap(type -> values.stream().map(value -> Arguments.of(type + " given " + value,
                        "query($v: " + type + ") { __typename users(where: $v) { id } }", Map.of("v", value))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource({"badRequests", "wrongVariableValues"})
    @SuppressWarnings("unchecked")
    void errorsCarryNothingOfTheJavaObject(String name, String query, Map<String, Object> variables)
            throws JsonProcessingException {
        Map<String, Object> answer = HANDLER.execute(query, variables);

        String written = MAPPER.writeValueAsString(answer);
        assertThat(written).doesNotContain("stackTrace", "className", "java.", ".java", "graphql.");
        assertThat(written).doesNotContainPattern(JAVA_CLASS);
        if (answer.get("errors") instanceof List<?> errors) {
            assertThat(errors).isNotEmpty().allSatisfy(error -> {
                Map<String, Object> fields = (Map<String, Object>) error;
                assertThat(fields.keySet()).isSubsetOf("message", "locations", "path", "extensions");
                assertThat((String) fields.get("message")).isNotBlank();
            });
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void anErrorKeepsItsMessageLocationAndKind() {
        Map<String, Object> answer = HANDLER.execute("{ __schema { nothing } }", Map.of());

        var error = ((List<Map<String, Object>>) answer.get("errors")).getFirst();
        assertThat((String) error.get("message")).contains("nothing");
        assertThat((List<Object>) error.get("locations")).isNotEmpty();
        assertThat((Map<String, Object>) error.get("extensions")).containsEntry("classification", "ValidationError");
    }
}
