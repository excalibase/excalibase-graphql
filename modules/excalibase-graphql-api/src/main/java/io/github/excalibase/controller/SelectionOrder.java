package io.github.excalibase.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;
import io.github.excalibase.json.JsonFieldOrder;
import io.github.excalibase.http.Reply;
import io.micronaut.http.HttpResponse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts a GraphQL answer's fields in the order the query selected them, as the spec requires: the database
 * builds each object as JSON whose keys it sorts (Postgres jsonb, MySQL JSON). The answer's own tree is
 * reordered in place; a second copy of every row cost as much as parsing the answer.
 */
final class SelectionOrder {

    private static final String DATA_KEY = "data";

    private SelectionOrder() {
    }

    /** {@code answer} with its data in {@code document}'s selection order; anything else as it is. */
    static HttpResponse<Object> apply(HttpResponse<Object> answer, Document document) {
        if (!(answer.body() instanceof Map<?, ?> body) || !(body.get(DATA_KEY) instanceof JsonNode data)) {
            return answer;
        }
        List<OperationDefinition> operations = document.getDefinitionsOfType(OperationDefinition.class);
        if (operations.isEmpty()) {
            return answer;
        }
        Map<String, FragmentDefinition> fragments = new HashMap<>();
        document.getDefinitionsOfType(FragmentDefinition.class)
                .forEach(fragment -> fragments.put(fragment.getName(), fragment));
        Map<String, Object> ordered = new LinkedHashMap<>();
        body.forEach((key, value) -> ordered.put(String.valueOf(key), value));
        ordered.put(DATA_KEY, order(data, operations.getFirst().getSelectionSet(), fragments, new IdentityHashMap<>()));
        return Reply.status(answer.status()).body(ordered);
    }

    /** What a selection set asks for, worked out once however many rows it is applied to. */
    private record Plan(List<Field> fields, List<String> keys, Set<String> wanted) {
    }

    private static JsonNode order(JsonNode node, SelectionSet selections, Map<String, FragmentDefinition> fragments,
                                  Map<SelectionSet, Plan> plans) {
        if (node == null || selections == null) {
            return node;
        }
        if (node.isArray()) {
            node.forEach(item -> order(item, selections, fragments, plans));
            return node;
        }
        if (!(node instanceof ObjectNode object)) {
            return node;
        }
        Plan plan = plans.computeIfAbsent(selections, set -> planOf(set, fragments));
        JsonFieldOrder.reorder(object, plan.keys(), plan.wanted());
        for (Field field : plan.fields()) {
            JsonNode value = object.get(key(field));
            if (value != null && field.getSelectionSet() != null) {
                order(value, field.getSelectionSet(), fragments, plans);
            }
        }
        return object;
    }

    private static Plan planOf(SelectionSet selections, Map<String, FragmentDefinition> fragments) {
        List<Field> fields = fields(selections, fragments);
        List<String> keys = fields.stream().map(SelectionOrder::key).distinct().toList();
        return new Plan(fields, keys, Set.copyOf(keys));
    }

    /** The fields of {@code selections}, fragments spread in place. */
    private static List<Field> fields(SelectionSet selections, Map<String, FragmentDefinition> fragments) {
        List<Field> fields = new ArrayList<>();
        for (Selection<?> selection : selections.getSelections()) {
            switch (selection) {
                case Field field -> fields.add(field);
                case InlineFragment inline -> fields.addAll(fields(inline.getSelectionSet(), fragments));
                case FragmentSpread spread -> {
                    FragmentDefinition fragment = fragments.get(spread.getName());
                    if (fragment != null) fields.addAll(fields(fragment.getSelectionSet(), fragments));
                }
                default -> { /* no other selection kind */ }
            }
        }
        return fields;
    }

    private static String key(Field field) {
        return field.getAlias() != null ? field.getAlias() : field.getName();
    }
}
