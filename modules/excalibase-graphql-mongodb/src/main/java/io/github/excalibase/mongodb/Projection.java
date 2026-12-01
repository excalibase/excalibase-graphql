package io.github.excalibase.mongodb;

import java.util.Map;
import java.util.Set;

/**
 * What a query returns.
 *
 * @param select fields (GraphQL names, {@code id} included) read as they are stored
 * @param nulled fields the caller's column rules mask: returned as null whatever is stored
 * @param sliced array fields read only up to the given number of members
 */
record Projection(Set<String> select, Set<String> nulled, Map<String, Integer> sliced) {
    Projection {
        select = Set.copyOf(select);
        nulled = Set.copyOf(nulled);
        sliced = Map.copyOf(sliced);
    }

    Projection(Set<String> select, Set<String> nulled) {
        this(select, nulled, Map.of());
    }
}
