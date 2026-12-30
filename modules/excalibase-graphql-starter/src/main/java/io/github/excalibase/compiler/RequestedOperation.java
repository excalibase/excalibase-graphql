package io.github.excalibase.compiler;

import graphql.language.AstPrinter;
import graphql.language.Document;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.Node;
import graphql.language.NodeUtil;
import graphql.language.OperationDefinition;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The one operation a request asks for (GraphQL specification, "GetOperation"). It is chosen where the document is
 * read, and only the document cut down to it goes further, so nothing behind can run or judge another one.
 */
public final class RequestedOperation {

    private RequestedOperation() {
    }

    /** The request's {@code operationName}; null when it names none. An empty string names none. */
    public static String name(Object requested) {
        if (requested == null || "".equals(requested)) {
            return null;
        }
        if (requested instanceof String name) {
            return name;
        }
        throw new IllegalArgumentException("'operationName' must be a string");
    }

    /**
     * {@code document} without its other operations and the fragments only they use; the same instance when it has
     * no other operation. A fragment nobody uses stays, so the document is judged as it would be without the cut.
     *
     * @param name from {@link #name}
     * @throws graphql.GraphQLException the name matches nothing, is missing among several, or is used twice
     */
    public static Document of(Document document, String name) {
        List<OperationDefinition> operations = document.getDefinitionsOfType(OperationDefinition.class);
        if (operations.isEmpty() && name == null) {
            return document;
        }
        // The library keeps one operation per name, so two of a name would silently run the last.
        if (operations.stream().map(OperationDefinition::getName).distinct().count() != operations.size()) {
            throw new IllegalArgumentException("Operation names must be unique.");
        }
        OperationDefinition chosen = NodeUtil.getOperation(document, name).operationDefinition;
        if (operations.size() == 1) {
            return document;
        }
        Set<String> others = fragmentsOfOthersOnly(document, operations, chosen);
        return document.transform(builder -> builder.definitions(document.getDefinitions().stream()
                .filter(definition -> definition == chosen || !(definition instanceof OperationDefinition)
                        && !(definition instanceof FragmentDefinition fragment && others.contains(fragment.getName())))
                .toList()));
    }

    private static Set<String> fragmentsOfOthersOnly(Document document, List<OperationDefinition> operations,
                                                     OperationDefinition chosen) {
        Map<String, List<String>> uses = new HashMap<>();
        for (FragmentDefinition fragment : document.getDefinitionsOfType(FragmentDefinition.class)) {
            uses.computeIfAbsent(fragment.getName(), name -> new ArrayList<>()).addAll(spreadsIn(fragment));
        }
        Set<String> ofChosen = reached(spreadsIn(chosen), uses);
        Set<String> ofOthers = reached(operations.stream().filter(operation -> operation != chosen)
                .flatMap(operation -> spreadsIn(operation).stream()).toList(), uses);
        Set<String> unused = new HashSet<>(uses.keySet());
        unused.removeAll(ofChosen);
        unused.removeAll(ofOthers);
        ofOthers.removeAll(ofChosen);
        ofOthers.removeAll(reached(unused, uses));
        return ofOthers;
    }

    /** {@code from} and every fragment spread from there; each is visited once, so a cycle ends. */
    private static Set<String> reached(Collection<String> from, Map<String, List<String>> uses) {
        Set<String> reached = new HashSet<>();
        Deque<String> open = new ArrayDeque<>(from);
        while (!open.isEmpty()) {
            String name = open.pop();
            if (reached.add(name)) {
                uses.getOrDefault(name, List.of()).forEach(open::push);
            }
        }
        return reached;
    }

    /** The fragment names {@code root} spreads itself, at any depth of its selections; no recursion. */
    private static List<String> spreadsIn(Node<?> root) {
        List<String> names = new ArrayList<>();
        Deque<Node<?>> open = new ArrayDeque<>(List.of(root));
        while (!open.isEmpty()) {
            Node<?> node = open.pop();
            if (node instanceof FragmentSpread spread) {
                names.add(spread.getName());
            }
            node.getChildren().forEach(open::push);
        }
        return names;
    }

    /** {@code chosen} as text, for an engine that reads the query itself; {@code query} when nothing was cut. */
    public static String text(String query, Document document, Document chosen) {
        return chosen == document ? query : AstPrinter.printAst(chosen);
    }
}
