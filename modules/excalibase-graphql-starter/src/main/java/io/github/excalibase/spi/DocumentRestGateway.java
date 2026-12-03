package io.github.excalibase.spi;

import io.github.excalibase.security.Principal;

import java.util.List;

/**
 * Answers REST calls for a document database project; the HTTP layer calls it and never builds a query itself.
 * A project this deployment does not serve answers 404 and permissions that cannot be enforced answer 503,
 * both as ordinary responses.
 */
public interface DocumentRestGateway {

    /**
     * Whether this gateway answers {@code project}'s calls; false sends them to SQL. Asked for the project the request's
     * filters checked, never one read from the path by the caller.
     */
    boolean serves(String project);

    DocumentRestResponse handle(String project, DocumentRestRequest request, Principal principal);

    /** The OpenAPI document of the collections {@code principal} may reach, answered like {@link #handle}. */
    DocumentRestResponse openApi(String project, Principal principal);

    /** The database {@code project}'s collections live in: the schema part of the keys a permission document names them by. */
    String database(String project);

    /**
     * The collections the project serves, for the console.
     *
     * A project that is not the one served, or an engine that cannot be built, is refused with the engine's own
     * exceptions (an unknown project, permissions unavailable).
     */
    List<DocumentCollection> collections(String project);
}
