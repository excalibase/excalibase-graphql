package io.github.excalibase.metadata;

import io.github.excalibase.access.RuleProblem;
import io.github.excalibase.permissions.PermissionSet;

import java.util.List;

/** Lists the rules of a parsed document that the loaded schema does not fit. It lives here so the admin layer never names the permission model. */
@FunctionalInterface
public interface SchemaCheck {

    List<RuleProblem> problems(PermissionSet document);

    /**
     * False when the schema holds no table at all: that is a schema that has not been read (the database is
     * unreachable or still starting), not one that serves nothing, so a rule is never refused against it.
     */
    default boolean hasTables() {
        return true;
    }
}
