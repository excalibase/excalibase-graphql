package io.github.excalibase.security;

/**
 * Turns the project segment of a path into the internal key every other layer routes, caches and authorises by.
 * A canonical {@code db-} id is resolved by the platform, which owns the alias table; any other id is returned
 * untouched, so a {@code proj-} id keeps working and the two spellings never share a cache entry.
 */
@FunctionalInterface
public interface DatabaseIds {

    String PREFIX = "db-";

    /**
     * The internal key for {@code segment}, called by {@code client} (for per-client lookup allowance).
     *
     * @throws UnknownProjectException the platform knows no such database
     * @throws ProjectLookupThrottledException too many unresolved ids asked for at once
     * @throws DatabaseIdLookupException the platform could not answer
     */
    String keyOf(String segment, String client);

    /** Forgets every held answer, so the next request asks the platform again; nothing to forget when off. */
    default void evictAll() {
        // nothing is held by default
    }

    /** The switch off: db- ids are not special, they are ids like any other and fail as unknown ones do. */
    static DatabaseIds off() {
        return (segment, client) -> segment;
    }

    /** Whether the id is spelled as a canonical database id ({@code db-} and something after it). */
    static boolean isCanonical(String id) {
        return id != null && id.length() > PREFIX.length() && id.startsWith(PREFIX);
    }
}
