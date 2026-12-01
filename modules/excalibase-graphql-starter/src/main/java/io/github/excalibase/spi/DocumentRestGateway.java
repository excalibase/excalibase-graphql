package io.github.excalibase.spi;

import io.github.excalibase.security.Principal;

/**
 * Answers REST calls for a document database project; the HTTP layer calls it and never builds a query itself.
 * A project this deployment does not serve answers 404 and permissions that cannot be enforced answer 503,
 * both as ordinary responses.
 */
public interface DocumentRestGateway {

    DocumentRestResponse handle(String project, DocumentRestRequest request, Principal principal);

    /** The OpenAPI document of the collections {@code principal} may reach, answered like {@link #handle}. */
    DocumentRestResponse openApi(String project, Principal principal);
}
