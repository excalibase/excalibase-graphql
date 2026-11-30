package io.github.excalibase.rls;

import java.util.Set;

public interface UserContext {

    String userId();

    String tenantId();

    Set<String> roles();

    Set<String> groupIds();

    default Object resolveVariable(String name) {
        return null;
    }

    /** True only for the service role: an engine that enforces rules itself skips them for this caller. */
    default boolean bypassesPermissions() {
        return false;
    }
}
