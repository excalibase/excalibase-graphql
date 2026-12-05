package io.github.excalibase.security;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Resolves db- ids through a {@link Lookup} and holds the answers. Answers are keyed by the exact id asked, so a
 * db- id and its proj- key never share an entry; an unknown id is held only briefly (a database created a moment
 * later must be reachable), a failed lookup not at all. Unresolved ids spend the lookup allowance, held ones do not.
 */
public final class CachedDatabaseIds implements DatabaseIds {

    /** One platform question: the key behind an alias, empty when the platform knows none. */
    @FunctionalInterface
    public interface Lookup {
        Optional<String> keyOf(String alias);
    }

    private record Held(String key, long expiresAt) {}

    private final Lookup lookup;
    private final LookupLimiter lookups;
    private final ClientLookups perClient;
    private final long hitTtlMillis;
    private final LongSupplier clock;
    private final UnknownProjectCache unknown;
    private final Map<String, Held> held;

    public CachedDatabaseIds(Lookup lookup, LookupLimiter lookups, ClientLookups perClient, Duration hitTtl,
                             Duration missTtl, int maxEntries, LongSupplier clock) {
        this.lookup = lookup;
        this.lookups = lookups;
        this.perClient = perClient;
        this.hitTtlMillis = hitTtl.toMillis();
        this.clock = clock;
        this.unknown = new UnknownProjectCache(maxEntries, missTtl, clock);
        this.held = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Held> eldest) {
                return size() > maxEntries;
            }
        };
    }

    @Override
    public String keyOf(String segment, String client) {
        if (!DatabaseIds.isCanonical(segment)) {
            return segment;
        }
        if (!KnownProjects.PROJECT_ID.matcher(segment).matches()) {
            // Never put what is not the shape of a project id into a URL.
            throw new UnknownProjectException(segment);
        }
        String key = heldKey(segment);
        if (key != null) {
            return key;
        }
        if (unknown.isKnownMissing(segment)) {
            throw new UnknownProjectException(segment);
        }
        boolean allowed = (perClient == null || client == null || perClient.tryAcquire(client)) && lookups.tryAcquire();
        if (!allowed) {
            throw new ProjectLookupThrottledException();
        }
        Optional<String> answer = lookup.keyOf(segment);
        if (answer.isEmpty()) {
            unknown.recordMissing(segment);
            throw new UnknownProjectException(segment);
        }
        String resolved = checked(segment, answer.get());
        synchronized (held) {
            held.put(segment, new Held(resolved, clock.getAsLong() + hitTtlMillis));
        }
        return resolved;
    }

    @Override
    public void evictAll() {
        synchronized (held) {
            held.clear();
        }
        unknown.clear();
    }

    private String heldKey(String alias) {
        synchronized (held) {
            Held entry = held.get(alias);
            if (entry == null) {
                return null;
            }
            if (clock.getAsLong() >= entry.expiresAt()) {
                held.remove(alias);
                return null;
            }
            return entry.key();
        }
    }

    /** A key has the shape of a project id, and a db- answer is only ever the id itself: no chains, no other database. */
    private static String checked(String alias, String key) {
        boolean shaped = KnownProjects.PROJECT_ID.matcher(key).matches();
        boolean chained = DatabaseIds.isCanonical(key) && !key.equals(alias);
        if (!shaped || chained) {
            throw new DatabaseIdLookupException("the platform answered a key that is not one for " + alias, null);
        }
        return key;
    }
}
