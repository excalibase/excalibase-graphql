package io.github.excalibase.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.PublicKey;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * The verification keys of an auth service. When the keys age out or a token names a key id we do not hold, one
 * thread refetches while the rest keep verifying with what they have (a request waits only once the keys are
 * past the fail-closed bound, for the fetch already in progress); a fetch that fails leaves the old keys in
 * place and is not retried for {@code minRetry}, which also bounds how often a stream of unknown key ids can
 * reach the auth service. A rotated key is picked up by the first token that names it, not when the cache
 * runs out.
 */
public final class JwksKeys {

    private static final Logger log = LoggerFactory.getLogger(JwksKeys.class);
    /** The auth service gets this long to answer, and its answer this many bytes (a JWKS is a few hundred). */
    private static final int FETCH_TIMEOUT_MILLIS = 3_000;
    private static final int FETCH_SIZE_LIMIT_BYTES = 64 * 1024;

    public record Key(String keyId, PublicKey publicKey) {
    }

    @FunctionalInterface
    public interface Fetcher {
        List<Key> fetch() throws Exception;
    }

    private record Snapshot(List<Key> keys, long fetchedAtMillis) {
    }

    /** The production clock: monotonic, so a step of the wall clock cannot stretch the key age or the retry gap. */
    public static long monotonicMillis() {
        return System.nanoTime() / 1_000_000;
    }

    private final Fetcher fetcher;
    private final long ttlMillis;
    private final long minRetryMillis;
    private final long maxStaleMillis;
    private final LongSupplier clock;
    private final ReentrantLock refreshing = new ReentrantLock();
    private final AtomicReference<Snapshot> snapshot;
    private volatile long lastAttemptMillis;

    public JwksKeys(Fetcher fetcher, Duration ttl, Duration minRetry, LongSupplier millisClock, List<Key> initial) {
        this(fetcher, ttl, minRetry, millisClock, initial, Duration.ZERO);
    }

    /**
     * As above, plus the longest the held keys are trusted without a successful fetch; zero means no bound. Past
     * it no key is offered, so every token is refused: after an emergency rotation a retired key must not keep
     * verifying behind an auth service the engine cannot reach.
     */
    public JwksKeys(Fetcher fetcher, Duration ttl, Duration minRetry, LongSupplier millisClock, List<Key> initial,
                    Duration maxStale) {
        this.maxStaleMillis = maxStale.toMillis();
        this.fetcher = fetcher;
        this.ttlMillis = ttl.toMillis();
        this.minRetryMillis = minRetry.toMillis();
        this.clock = millisClock;
        this.snapshot = new AtomicReference<>(new Snapshot(List.copyOf(initial), millisClock.getAsLong()));
        this.lastAttemptMillis = millisClock.getAsLong();
    }

    /** The keys a token with {@code keyId} (null when it names none) may be verified with. */
    public List<Key> keysFor(String keyId) {
        long refreshAfterMillis = maxStaleMillis > 0 ? Math.min(ttlMillis, maxStaleMillis) : ttlMillis;
        if (clock.getAsLong() - snapshot.get().fetchedAtMillis() >= refreshAfterMillis) {
            refresh();
        }
        if (keyId != null && snapshot.get().keys().stream().noneMatch(key -> keyId.equals(key.keyId()))) {
            refresh();
        }
        if (isPastMaxStale()) {
            awaitRefreshInProgress();
            if (isPastMaxStale()) {
                return List.of();
            }
        }
        List<Key> keys = snapshot.get().keys();
        if (keyId == null) {
            return keys;
        }
        List<Key> named = keys.stream().filter(key -> keyId.equals(key.keyId())).toList();
        return named.isEmpty() ? keys : named;
    }

    private boolean isPastMaxStale() {
        return maxStaleMillis > 0 && clock.getAsLong() - snapshot.get().fetchedAtMillis() >= maxStaleMillis;
    }

    /**
     * A request that finds the keys past the bound while another thread is already fetching waits for that fetch
     * (bounded by the fetch timeouts) instead of being refused: a quiet pod's first burst after an idle spell must
     * not fail on a healthy auth service.
     */
    private void awaitRefreshInProgress() {
        refreshing.lock();
        refreshing.unlock();
    }

    private void refresh() {
        if (clock.getAsLong() - lastAttemptMillis < minRetryMillis || !refreshing.tryLock()) {
            return;
        }
        try {
            if (clock.getAsLong() - lastAttemptMillis < minRetryMillis) {
                return;
            }
            lastAttemptMillis = clock.getAsLong();
            snapshot.set(new Snapshot(List.copyOf(fetcher.fetch()), clock.getAsLong()));
        } catch (Exception e) {
            log.warn("jwt_keys_refresh_failed, keeping the keys held: {}", e.toString());
        } finally {
            refreshing.unlock();
        }
    }

    /** The EC keys of a key set served at {@code jwksUrl}: what excalibase-auth publishes. */
    static List<Key> fetchEcKeys(String jwksUrl) throws IOException, ParseException, URISyntaxException {
        JWKSet jwkSet = JWKSet.load(new URI(jwksUrl).toURL(), FETCH_TIMEOUT_MILLIS, FETCH_TIMEOUT_MILLIS,
                FETCH_SIZE_LIMIT_BYTES);
        List<Key> ecKeys = new ArrayList<>();
        for (JWK jwk : jwkSet.getKeys()) {
            if (jwk instanceof ECKey ec) {
                try {
                    ecKeys.add(new Key(ec.getKeyID(), ec.toECPublicKey()));
                } catch (JOSEException e) {
                    throw new JwtVerificationException("Failed to parse EC key from JWKS", e);
                }
            }
        }
        if (ecKeys.isEmpty()) {
            throw new IllegalStateException("No EC keys found in JWKS at: " + jwksUrl);
        }
        return ecKeys;
    }
}
