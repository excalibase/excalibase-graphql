package io.github.excalibase.document;

import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.spi.DocumentRestGateway;

import java.util.Map;

/** Answers GraphQL and REST for document database projects: one project's deployment, or each project of a multi-tenant one. */
public interface DocumentGateway extends DocumentRestGateway {

    /**
     * Answers one GraphQL request as {@code principal} on {@code project}.
     *
     * @throws UnknownProjectException {@code project} is not one this gateway serves
     * @throws PermissionsUnavailableException its permissions cannot be enforced
     */
    Map<String, Object> execute(String project, String query, Map<String, Object> variables, Principal principal);
}
