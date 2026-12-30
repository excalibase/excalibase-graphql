package io.github.excalibase.errors;

import graphql.GraphQLError;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * graphql-java's errors as the GraphQL rule writes them: message, locations, path and extensions. Several of
 * them are exceptions, and writing one as it is shows its stack. Its messages about a variable of the wrong
 * kind name the Java class that held the value; those are given the JSON name of the kind instead.
 */
public final class GraphqlErrorShape {

    private static final String OBJECT = "object";
    private static final String LIST = "list";
    private static final String NUMBER = "number";
    private static final Map<String, String> JSON_KINDS = Map.ofEntries(
            Map.entry("LinkedHashMap", OBJECT), Map.entry("Map1", OBJECT), Map.entry("MapN", OBJECT),
            Map.entry("ArrayList", LIST), Map.entry("List12", LIST), Map.entry("ListN", LIST),
            Map.entry("String", "string"), Map.entry("Boolean", "boolean"), Map.entry("Integer", NUMBER),
            Map.entry("Long", NUMBER), Map.entry("BigInteger", NUMBER), Map.entry("Double", NUMBER),
            Map.entry("BigDecimal", NUMBER));
    private static final Pattern GIVEN = Pattern.compile("(but (?:it )?was (?:a )?)'(\\w+)'");

    private GraphqlErrorShape() {
    }

    public static List<Map<String, Object>> of(List<? extends GraphQLError> errors) {
        return errors.stream().map(GraphqlErrorShape::of).toList();
    }

    private static Map<String, Object> of(GraphQLError error) {
        Map<String, Object> shaped = new LinkedHashMap<>(error.toSpecification());
        shaped.computeIfPresent("message", (key, message) -> withoutClassNames(String.valueOf(message)));
        return shaped;
    }

    private static String withoutClassNames(String message) {
        String named = message.replace("Expected type 'Map' but", "Expected type 'object' but")
                .replace("instance of type 'Map'", "instance of type 'object'");
        return GIVEN.matcher(named).replaceAll(given ->
                given.group(1) + "'" + JSON_KINDS.getOrDefault(given.group(2), given.group(2)) + "'");
    }
}
