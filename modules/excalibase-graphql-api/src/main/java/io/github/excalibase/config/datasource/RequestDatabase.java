package io.github.excalibase.config.datasource;

import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.core.propagation.PropagatedContextElement;

import java.util.Optional;

/**
 * The project's database as the authentication filter read it, once per request, carried to the handler: whether the
 * request is served as SQL or as documents is decided from this one record, so a record that changes while the request
 * runs can never send it down the other path without its guards.
 */
public record RequestDatabase(String projectId, TenantDatabase database) implements PropagatedContextElement {

    /** The record this request was decided on, when it was decided for exactly {@code projectId}. */
    public static Optional<TenantDatabase> decided(PropagatedContext context, String projectId) {
        return context.find(RequestDatabase.class)
                .filter(decision -> decision.projectId().equals(projectId))
                .map(RequestDatabase::database);
    }

    /** As {@link #decided(PropagatedContext, String)}, on the context of the running thread. */
    public static Optional<TenantDatabase> decided(String projectId) {
        return decided(PropagatedContext.getOrEmpty(), projectId);
    }

    public boolean isDocument() {
        return database.isDocument();
    }
}
