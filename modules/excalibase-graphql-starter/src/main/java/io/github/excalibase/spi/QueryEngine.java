package io.github.excalibase.spi;

import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.schema.SurfaceNotServedException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Answers a GraphQL request for a database the core does not speak SQL to. The engine owns its whole
 * request path (compile, enforce permissions, execute), so nothing SQL-shaped crosses this boundary.
 */
public interface QueryEngine extends AutoCloseable {

    /**
     * @param caller who is asking; row and column rules are decided from it
     * @return a GraphQL response body: {@code data} and, on failure, {@code errors}
     */
    Map<String, Object> execute(String query, Map<String, Object> variables, UserContext caller);

    /** Whether the database behind the engine answers now; an engine with nothing to ask is healthy. */
    default boolean healthy() {
        return true;
    }

    /**
     * Answers one REST call on a collection. An engine with no REST surface refuses it, never answers from nothing.
     *
     * @throws SurfaceNotServedException the engine serves no REST
     */
    default DocumentRestResponse rest(DocumentRestRequest request, UserContext caller) {
        throw new SurfaceNotServedException("REST is not served for this database yet");
    }

    /**
     * The OpenAPI document one caller is served: only the collections it may reach, only the methods it holds and
     * only the fields it may see.
     *
     * @throws SurfaceNotServedException the engine serves no REST
     */
    default Map<String, Object> openApi(UserContext caller) {
        throw new SurfaceNotServedException("REST is not served for this database yet");
    }

    /** The collections this engine serves, with their declared fields: what the console lists. An engine with none says so. */
    default List<DocumentCollection> collections() {
        return List.of();
    }

    /**
     * What {@code caller} may receive of the changes to one collection: each image judged by the rule a read applies,
     * with the fields a read shows. Empty when the caller may not read the collection, or there is no such collection.
     *
     * @throws SurfaceNotServedException the engine serves no realtime
     */
    default Optional<ChangeFilter> changes(String collection, UserContext caller) {
        throw new SurfaceNotServedException("Realtime is not served for this database yet");
    }

    @Override
    void close();
}
