package io.github.excalibase.cors;

import java.util.List;

/**
 * Source of a project's browser-origin allowlist. The list is canonical
 * absolute origins ({@code scheme://host[:port]}) or the single {@code "*"}
 * entry; empty means the project allows no browser origin.
 *
 * <p>Implementations must fail closed: when the list cannot be determined they
 * throw {@link CorsOriginsFetchException} rather than return an empty or
 * wildcard list, so the caller can tell "no origins" from "unknown".
 */
@FunctionalInterface
public interface ProjectCorsProvider {

    List<String> originsFor(String projectId);

    /** Forgets what is held for one project; a provider that holds nothing has nothing to forget. */
    default void evict(String projectId) {
    }

    /**
     * The project changed: read its list again before the next answer. The list held still serves if that read
     * fails.
     */
    default void markStale(String projectId) {
        // A provider that holds nothing has nothing to read again.
    }

    /** Forgets what is held for every project. */
    default void evictAll() {
    }
}
