package io.github.excalibase.metadata;

import io.github.excalibase.access.RuleProblem;
import io.github.excalibase.permissions.PermissionSet;

import java.util.Collection;
import java.util.List;
import java.util.Set;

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
}
