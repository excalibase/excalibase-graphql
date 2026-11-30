package io.github.excalibase.spi;

import java.util.List;
import java.util.Map;

/**
 * One REST call against a document collection, as the HTTP layer read it. The engine owns what it means: which
 * parameters are filters, which operators a field type has, and what the caller may see or change.
 *
 * @param collection the name in the URL
 * @param params every query parameter, each with all the values it was sent with
 * @param body the request body as parsed JSON; null when the request has none
 * @param representation whether the caller asked for the written document back ({@code Prefer: return=representation})
 */
public record DocumentRestRequest(Method method, String collection, Map<String, List<String>> params, Object body,
                                  boolean representation) {

    /** The HTTP methods a document collection answers. */
    public enum Method { GET, POST, PATCH, DELETE }

    public DocumentRestRequest {
        params = params == null ? Map.of() : Map.copyOf(params);
    }
}
