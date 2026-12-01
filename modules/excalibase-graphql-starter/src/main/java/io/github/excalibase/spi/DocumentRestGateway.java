package io.github.excalibase.spi;

import io.github.excalibase.security.Principal;

import java.util.List;

/**
 * Answers REST calls for a document database project; the HTTP layer calls it and never builds a query itself.
 * A project this deployment does not serve answers 404 and permissions that cannot be enforced answer 503,
 * both as ordinary responses.
 */
public interface DocumentRestGateway {

    DocumentRestResponse handle(String project, DocumentRestRequest request, Principal principal);

    /** The OpenAPI document of the collections {@code principal} may reach, answered like {@link #handle}. */
    DocumentRestResponse openApi(String project, Principal principal);

    /** The database the collections live in: the schema part of the keys a permission document names them by. */
    String database();

    /**
     * The collections the project serves, for the console.
     *
     * @throws io.github.excalibase.security.UnknownProjectException {@code project} is not the one served
     * @throws io.github.excalibase.permissions.PermissionsUnavailableException the engine cannot be built
     */
    List<DocumentCollection> collections(String project);
}
