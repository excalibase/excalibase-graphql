package io.github.excalibase.mongodb;

import io.github.excalibase.rls.Operation;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * What one role may do to one collection with one write operation.
 *
 * @param columns the GraphQL-side fields the role may name ({@code id} is only ever named by an insert)
 * @param presets fields the engine fills itself, as the text the rule model parses (a literal, or a {@code {{claim}}}):
 *                a preset is never taken from the request, even when the field is also in {@code columns}
 */
record WriteGrant(String collection, String role, Operation operation, Set<String> columns, Map<String, String> presets) {

    WriteGrant {
        columns = Set.copyOf(columns);
        presets = Map.copyOf(presets);
    }

    /** The columns a request may carry. */
    Set<String> settable() {
        Set<String> settable = new LinkedHashSet<>(columns);
        settable.removeAll(presets.keySet());
        return settable;
    }
}
