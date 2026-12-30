package io.github.excalibase.compiler;

import graphql.language.Document;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Measures a document once, before anything expands it: refuses a fragment that is missing, named twice or
 * spreads itself, and more than {@link #MAX_SELECTIONS} selections once fragments expand. Each fragment is measured once however often it is spread, and no step
 * recurses from one fragment into the next, so the walk takes no longer than the document is long.
 */
public final class QueryComplexity {

    /** Fields and fragment spreads one operation may expand to, counted every time they are used. */
    static final int MAX_SELECTIONS = 1_000;

    /**
     * Fragments one may nest inside another in a request a GraphQL library validates (introspection, a document
     * database): that costs the cube of the nesting, which {@link #MAX_SELECTIONS} alone leaves at seconds of CPU.
     */
    static final int MAX_FRAGMENT_NESTING = 100;

    private final Map<String, FragmentDefinition> fragments;
    private final Map<String, Set<String>> spreads = new HashMap<>();
    private final Map<String, Measure> measured = new HashMap<>();

    private record Measure(long selections, int depth, int nesting) {
        private static final Measure NONE = new Measure(0, 0, 0);
    }

    private QueryComplexity(Document document) {
        this.fragments = fragmentsOf(document);
        fragments.forEach((name, fragment) -> spreads.put(name, spreadsIn(fragment.getSelectionSet())));
        measureFragments();
    }

    /** The document's fragments by name; two of one name are refused, as they would be measured as one. */
    static Map<String, FragmentDefinition> fragmentsOf(Document document) {
        Map<String, FragmentDefinition> byName = new HashMap<>();
        for (FragmentDefinition fragment : document.getDefinitionsOfType(FragmentDefinition.class)) {
            if (byName.put(fragment.getName(), fragment) != null) {
                throw new QueryRejectedException("Fragment '" + fragment.getName() + "' is defined more than once");
            }
        }
        return byName;
    }

    /**
     * The depth of {@code operation}, which the compiler alone expands; throws {@link QueryRejectedException}
     * for what the class refuses.
     */
    static int measure(Document document, OperationDefinition operation) {
        Measure root = new QueryComplexity(document).of(operation.getSelectionSet());
        requireWithinLimit(root.selections());
        return root.depth();
    }

    /**
     * For a request handed on whole to a GraphQL library, which walks every operation and every fragment: all
     * of them are counted together, a fragment nothing spreads as well, and their nesting is bounded.
     */
    public static void requireBounded(Document document) {
        QueryComplexity complexity = new QueryComplexity(document);
        Set<String> spread = new HashSet<>();
        complexity.spreads.values().forEach(spread::addAll);
        long selections = 0;
        for (OperationDefinition operation : document.getDefinitionsOfType(OperationDefinition.class)) {
            selections = sum(selections, complexity.of(operation.getSelectionSet()).selections());
            spread.addAll(complexity.spreadsIn(operation.getSelectionSet()));
        }
        for (Map.Entry<String, Measure> fragment : complexity.measured.entrySet()) {
            if (!spread.contains(fragment.getKey())) {
                selections = sum(selections, fragment.getValue().selections());
            }
        }
        requireWithinLimit(selections);
        if (complexity.measured.values().stream().anyMatch(body -> body.nesting() >= MAX_FRAGMENT_NESTING)) {
            throw new QueryRejectedException("Fragments nest deeper than " + MAX_FRAGMENT_NESTING);
        }
    }

    private static void requireWithinLimit(long selections) {
        if (selections > MAX_SELECTIONS) {
            throw new QueryRejectedException("Query selects more than " + MAX_SELECTIONS
                    + " fields and fragment spreads once its fragments are expanded");
        }
    }

    /** Measures every fragment children first, so a fragment is measured after what it spreads. */
    private void measureFragments() {
        for (String name : postOrder(spreads)) {
            measured.put(name, of(fragments.get(name).getSelectionSet()));
        }
    }

    /** Fragment names, each after the fragments it spreads; iterative so a long chain cannot overflow the stack. */
    private static List<String> postOrder(Map<String, Set<String>> spreads) {
        List<String> order = new ArrayList<>();
        Set<String> done = new HashSet<>();
        Set<String> open = new HashSet<>();
        for (String start : spreads.keySet()) {
            if (done.contains(start)) continue;
            Deque<String> stack = new ArrayDeque<>();
            Deque<java.util.Iterator<String>> cursors = new ArrayDeque<>();
            stack.push(start);
            open.add(start);
            cursors.push(known(spreads, start).iterator());
            while (!stack.isEmpty()) {
                var cursor = cursors.peek();
                if (cursor.hasNext()) {
                    String next = cursor.next();
                    if (open.contains(next)) {
                        throw new QueryRejectedException("Fragment '" + next + "' spreads itself");
                    }
                    if (!done.contains(next)) {
                        stack.push(next);
                        open.add(next);
                        cursors.push(known(spreads, next).iterator());
                    }
                } else {
                    String finished = stack.pop();
                    cursors.pop();
                    open.remove(finished);
                    done.add(finished);
                    order.add(finished);
                }
            }
        }
        return order;
    }

    private static Set<String> known(Map<String, Set<String>> spreads, String name) {
        return spreads.getOrDefault(name, Set.of());
    }

    private Set<String> spreadsIn(SelectionSet selectionSet) {
        Set<String> names = new HashSet<>();
        collectSpreads(selectionSet, names);
        for (String name : names) {
            if (!fragments.containsKey(name)) {
                throw new QueryRejectedException("Unknown fragment '" + name + "'");
            }
        }
        return names;
    }

    private static void collectSpreads(SelectionSet selectionSet, Set<String> names) {
        if (selectionSet == null) return;
        for (Selection<?> selection : selectionSet.getSelections()) {
            if (selection instanceof FragmentSpread spread) {
                names.add(spread.getName());
            } else if (selection instanceof Field field) {
                collectSpreads(field.getSelectionSet(), names);
            } else if (selection instanceof InlineFragment inline) {
                collectSpreads(inline.getSelectionSet(), names);
            }
        }
    }

    private Measure of(SelectionSet selectionSet) {
        if (selectionSet == null) return Measure.NONE;
        long selections = 0;
        int depth = 0;
        int nesting = 0;
        for (Selection<?> selection : selectionSet.getSelections()) {
            Measure part = switch (selection) {
                case Field field -> {
                    Measure child = of(field.getSelectionSet());
                    yield new Measure(sum(1, child.selections()), 1 + child.depth(), child.nesting());
                }
                case InlineFragment inline -> of(inline.getSelectionSet());
                case FragmentSpread spread -> spread(spread.getName());
                default -> Measure.NONE;
            };
            selections = sum(selections, part.selections());
            depth = Math.max(depth, part.depth());
            nesting = Math.max(nesting, part.nesting());
        }
        return new Measure(selections, depth, nesting);
    }

    /** A spread is a selection of its own beside what its fragment selects, and one level of nesting. */
    private Measure spread(String name) {
        Measure fragment = measured.get(name);
        if (fragment == null) {
            throw new QueryRejectedException("Unknown fragment '" + name + "'");
        }
        return new Measure(sum(1, fragment.selections()), fragment.depth(), 1 + fragment.nesting());
    }

    /** Sums that stay far from overflowing however often fragments double. */
    private static long sum(long one, long other) {
        return Math.min(Long.MAX_VALUE / 4, one + other);
    }
}
