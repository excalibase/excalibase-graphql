package io.github.excalibase.metadata;

import io.github.excalibase.access.RuleProblem;
import io.github.excalibase.permissions.PermissionSet;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Lists the rules of a parsed document that the loaded schema does not fit. It lives here so the admin layer never names the permission model. */
@FunctionalInterface
public interface SchemaCheck {

    List<RuleProblem> problems(PermissionSet document);

    /**
     * Of these table names, the ones the engine hides on purpose (an extension owns them), as opposed to names that
     * are merely not in the loaded schema yet. Only these are refused on a save; the default hides nothing.
     */
    default Set<String> hidden(Collection<String> tables) {
        return Set.of();
    }

    /** This check with the tables the engine hides on purpose looked up by {@code lookup}. */
    default SchemaCheck hiding(Function<Collection<String>, Set<String>> lookup) {
        SchemaCheck rules = this;
        return new SchemaCheck() {
            @Override
            public List<RuleProblem> problems(PermissionSet document) {
                return rules.problems(document);
            }

            @Override
            public Set<String> hidden(Collection<String> tables) {
                return lookup.apply(tables);
            }
        };
    }
}
