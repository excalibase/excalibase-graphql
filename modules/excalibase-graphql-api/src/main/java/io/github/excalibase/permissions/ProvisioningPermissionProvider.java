package io.github.excalibase.permissions;

import io.github.excalibase.http.ControlPlaneHttpClient;
import io.github.excalibase.http.ControlPlaneRead;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.TokenUnavailableException;
import io.github.excalibase.security.UnknownProjectException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.ObjLongConsumer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Reads a project's permission document from the control plane
 * ({@code GET {base}/provision/{projectId}/permissions/}) and caches it per project for the TTL of its {@link PermissionCachePolicy}.
 *
 * <ul>
 *   <li>404: the project does not exist; its cached copy is dropped and nothing is cached.</li>
 *   <li>The control plane cannot be read (IO, timeout, non-200, no token): the last good copy is served
 *       while the first failure is younger than max-stale, else {@link PermissionsUnavailableException}.
 *       Through an outage the control plane is asked at most once per retry interval; reads in between
 *       answer from the cache or refuse at once. Every failed attempt is logged at ERROR and counted; the
 *       staleness is a gauge per project.</li>
 *   <li>Concurrent reads of one project share a single fetch. A caller with a copy that is still valid does not
 *       wait long for it ({@link ControlPlaneRead}): a silent control plane is served as a refused one.</li>
 *   <li>A rule that breaks the grammar is left out of the document, which denies it (a permission only
 *       ever allows), and everything else is served (EXC-1068). Every such rule is logged and counted on
 *       each read.</li>
 *   <li>An evict is one step: a request that starts after it returned gets rules read after it. What a read
 *       under way brings back is not kept or announced and leaves the outage state alone, and those waiting on it
 *       read once more. When an evict drops that second read too they get its answer, still not kept, so events
 *       that keep arriving cannot keep them waiting.</li>
 *   <li>A document whose own shape is unreadable is refused, never cached and never partly applied. The
 *       last good copy stands in for at most one TTL from the first refusal; after that the project is
 *       unavailable until a valid document arrives. Every refusal is logged and counted.</li>
 * </ul>
 */
public final class ProvisioningPermissionProvider implements PermissionProvider {

    private static final Logger log = LoggerFactory.getLogger(ProvisioningPermissionProvider.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** Counter of refused documents, tagged by project; Prometheus shows it with a {@code _total} suffix. */
    private static final String PROJECT_TAG = "project";

    public static final String REFUSED_METRIC = "excalibase.permissions.document.refused";
    /** Counter of single rules left out (denied) of a document that was otherwise served, tagged by project. */
    public static final String RULE_REFUSED_METRIC = "excalibase.permissions.rule.refused";
    /** Counter of failed refreshes, tagged by project. */
    public static final String FETCH_FAILED_METRIC = "excalibase.permissions.fetch.failed";
    /** Gauge of how long the project's refreshes have been failing, in seconds; 0 when fresh. */
    public static final String STALE_SECONDS_METRIC = "excalibase.permissions.stale.seconds";

    /** A repeated key would otherwise let the last one silently win. */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final HttpClient http = ControlPlaneHttpClient.create(TIMEOUT);
    private final String baseUrl;
    private final TokenFileSource tokenSource;
    private final PermissionCachePolicy policy;
    private final LongSupplier clock;
    private final MeterRegistry meters;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, ControlPlaneRead<Outcome>> inFlight = new ConcurrentHashMap<>();
    private final Map<String, Long> lastAttemptAt = new ConcurrentHashMap<>();
    private final Map<String, Long> firstRefusalAt = new ConcurrentHashMap<>();
    private final Map<String, Long> firstFailureAt = new ConcurrentHashMap<>();
    private final Set<String> expiryReported = ConcurrentHashMap.newKeySet();
    private final Set<String> gaugedProjects = ConcurrentHashMap.newKeySet();
    private final List<ObjLongConsumer<String>> listeners = new CopyOnWriteArrayList<>();

    private record Cached(PermissionSet permissions, long fetchedAt) {}

    /** What a read hands those waiting on it; {@code dropped} when an evict overtook it. */
    private record Outcome(Supplier<PermissionSet> answer, boolean dropped) {
        static Outcome kept(PermissionSet permissions) {
            return new Outcome(() -> permissions, false);
        }
    }

    /** A document the control plane served but the grammar refused. */
    private static final class RefusedDocumentException extends PermissionsUnavailableException {
        RefusedDocumentException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public ProvisioningPermissionProvider(String baseUrl, TokenFileSource tokenSource, PermissionCachePolicy policy,
                                          MeterRegistry meters) {
        this(baseUrl, tokenSource, policy, System::currentTimeMillis, meters);
    }

    ProvisioningPermissionProvider(String baseUrl, TokenFileSource tokenSource, PermissionCachePolicy policy,
                                   LongSupplier clock, MeterRegistry meters) {
        String base = Objects.requireNonNull(baseUrl, "baseUrl");
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.meters = Objects.requireNonNull(meters, "meters");
    }

    @Override
    public PermissionSet permissionsFor(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId is required");
        }
        for (boolean again = false; ; again = true) {
            Cached current = cache.get(projectId);
            if (isFresh(current, clock.getAsLong())) {
                return current.permissions();
            }
            ControlPlaneRead<Outcome> read = joinRead(projectId);
            if (current != null && stillValid(projectId) && read.unanswered() && cache.get(projectId) == current) {
                return current.permissions();
            }
            Outcome outcome = read.await();
            if (!outcome.dropped() || again) {
                return outcome.answer().get();
            }
        }
    }

    /** A held copy older than {@code maxAgeMs} counts as expired, so this read asks the control plane again. */
    @Override
    public PermissionSet permissionsReadWithin(String projectId, long maxAgeMs) {
        long nowMs = clock.getAsLong();
        Cached current = cache.get(projectId);
        if (current != null && isFresh(current, nowMs) && nowMs - current.fetchedAt() > maxAgeMs) {
            cache.replace(projectId, current, new Cached(current.permissions(), nowMs - policy.ttlMillis()));
        }
        return permissionsFor(projectId);
    }

    /** The read of the project under way, or one started now. */
    private ControlPlaneRead<Outcome> joinRead(String projectId) {
        ControlPlaneRead<Outcome> mine = new ControlPlaneRead<>();
        ControlPlaneRead<Outcome> running = inFlight.putIfAbsent(projectId, mine);
        if (running != null) {
            return running;
        }
        mine.start(() -> readOnce(projectId, mine), () -> inFlight.remove(projectId, mine));
        return mine;
    }

    /** Whether a cached copy would still be served if the control plane refused the connection now. */
    private boolean stillValid(String projectId) {
        long nowMs = clock.getAsLong();
        Long failing = firstFailureAt.get(projectId);
        Long refused = firstRefusalAt.get(projectId);
        return (failing == null || nowMs - failing < policy.maxStaleMillis())
                && (refused == null || nowMs - refused < policy.ttlMillis());
    }

    int readsInFlight() {
        return inFlight.size();
    }

    private boolean isFresh(Cached cached, long nowMs) {
        return cached != null && nowMs - cached.fetchedAt() < policy.ttlMillis();
    }

    /** One read for all current callers: the cache if a previous read just refilled it, else one attempt. */
    private Outcome readOnce(String projectId, ControlPlaneRead<Outcome> mine) {
        long nowMs = clock.getAsLong();
        Cached current = cache.get(projectId);
        if (isFresh(current, nowMs)) {
            return Outcome.kept(current.permissions());
        }
        if (!attemptDue(projectId, nowMs)) {
            return Outcome.kept(withoutAttempt(projectId, current, nowMs));
        }
        lastAttemptAt.put(projectId, nowMs);
        Supplier<PermissionSet> fetched = attempt(projectId);
        PermissionSet kept = unlessEvicted(projectId, mine, () -> apply(projectId, current, nowMs, fetched));
        if (kept == null) {
            return new Outcome(fetched, true);
        }
        announceIfChanged(projectId, current, kept);
        return Outcome.kept(kept);
    }

    /** Asks the control plane once and changes nothing here: the rules it answered, or a throw of what it did. */
    private Supplier<PermissionSet> attempt(String projectId) {
        try {
            PermissionSet fresh = fetch(projectId);
            return () -> fresh;
        } catch (UnknownProjectException | PermissionsUnavailableException e) {
            return () -> {
                throw e;
            };
        }
    }

    /** Puts what the control plane did into the cache and the outage state, and answers by it. */
    private PermissionSet apply(String projectId, Cached current, long nowMs, Supplier<PermissionSet> fetched) {
        try {
            return keep(projectId, fetched.get(), nowMs);
        } catch (UnknownProjectException e) {
            forget(projectId);
            throw e;
        } catch (RefusedDocumentException e) {
            return withinRefusalWindow(projectId, current, nowMs, e);
        } catch (PermissionsUnavailableException e) {
            return afterFailedAttempt(projectId, current, nowMs, e);
        }
    }

    /**
     * Runs {@code step} only while no evict has dropped this read, and an evict that arrives meanwhile waits and
     * then clears what the step wrote. Null when the read was dropped.
     */
    private PermissionSet unlessEvicted(String projectId, ControlPlaneRead<Outcome> mine,
                                        Supplier<PermissionSet> step) {
        AtomicReference<PermissionSet> answer = new AtomicReference<>();
        inFlight.computeIfPresent(projectId, (key, running) -> {
            if (running == mine) {
                answer.set(step.get());
            }
            return running;
        });
        return answer.get();
    }

    private PermissionSet keep(String projectId, PermissionSet fresh, long nowMs) {
        cache.put(projectId, new Cached(fresh, nowMs));
        firstRefusalAt.remove(projectId);
        endOutage(projectId);
        return fresh;
    }

    /** Outside an outage every read may ask; during one, at most one attempt per retry interval. */
    private boolean attemptDue(String projectId, long nowMs) {
        Long lastAttempt = lastAttemptAt.get(projectId);
        return !firstFailureAt.containsKey(projectId) || lastAttempt == null
                || nowMs - lastAttempt >= policy.retryIntervalMillis();
    }

    /** Between attempts in an outage: the cached copy while the window is open, else unavailable at once. */
    private PermissionSet withoutAttempt(String projectId, Cached current, long nowMs) {
        long staleForMs = nowMs - firstFailureAt.getOrDefault(projectId, nowMs);
        if (current == null) {
            throw new PermissionsUnavailableException("the permissions of " + projectId
                    + " cannot be read and none are cached");
        }
        return withinStaleWindow(projectId, current, staleForMs, null);
    }

    /** Logs and counts the failed attempt, then answers as {@link #withoutAttempt} would. */
    private PermissionSet afterFailedAttempt(String projectId, Cached current, long nowMs,
                                             PermissionsUnavailableException failure) {
        long staleForMs = nowMs - firstFailureAt.computeIfAbsent(projectId, ignored -> nowMs);
        trackStaleness(projectId);
        log.error("permissions_fetch_failed project={} stale_for_ms={} reason={}",
                projectId, staleForMs, failure.getMessage());
        Counter.builder(FETCH_FAILED_METRIC).tag(PROJECT_TAG, projectId).register(meters).increment();
        if (current == null) {
            throw failure;
        }
        return withinStaleWindow(projectId, current, staleForMs, failure);
    }

    /** The last good copy while the first failed refresh is younger than max-stale; unavailable after. */
    private PermissionSet withinStaleWindow(String projectId, Cached current, long staleForMs,
                                            PermissionsUnavailableException failure) {
        if (staleForMs < policy.maxStaleMillis()) {
            return current.permissions();
        }
        if (expiryReported.add(projectId)) {
            log.error("permissions_stale_expired project={} stale_for_ms={} max_stale_ms={}",
                    projectId, staleForMs, policy.maxStaleMillis());
        }
        throw new PermissionsUnavailableException("the cached permissions of " + projectId
                + " expired after " + staleForMs + " ms without a successful refresh", failure);
    }

    private void endOutage(String projectId) {
        firstFailureAt.remove(projectId);
        expiryReported.remove(projectId);
        trackStaleness(projectId);
    }

    private void trackStaleness(String projectId) {
        if (gaugedProjects.add(projectId)) {
            Gauge.builder(STALE_SECONDS_METRIC, () -> staleSeconds(projectId))
                    .tag(PROJECT_TAG, projectId)
                    .strongReference(true)
                    .register(meters);
        }
    }

    private double staleSeconds(String projectId) {
        Long since = firstFailureAt.get(projectId);
        return since == null ? 0 : (clock.getAsLong() - since) / 1000.0;
    }

    /** The last good copy while the first refusal is younger than one TTL; unavailable after. */
    private PermissionSet withinRefusalWindow(String projectId, Cached current, long nowMs,
                                              RefusedDocumentException refusal) {
        long since = firstRefusalAt.computeIfAbsent(projectId, ignored -> nowMs);
        if (current == null || nowMs - since >= policy.ttlMillis()) {
            throw refusal;
        }
        log.warn("permissions_stale project={} version={} reason=document_refused",
                projectId, current.permissions().version());
        return current.permissions();
    }

    @Override
    public void onChange(ObjLongConsumer<String> listener) {
        listeners.add(listener);
    }

    private void announceIfChanged(String projectId, Cached previous, PermissionSet fresh) {
        if (previous == null || previous.permissions().equals(fresh)) {
            return;
        }
        for (ObjLongConsumer<String> listener : listeners) {
            try {
                listener.accept(projectId, fresh.version());
            } catch (RuntimeException e) {
                log.error("permissions_change_listener_failed project={}", projectId, e);
            }
        }
    }

    @Override
    public void evict(String projectId) {
        inFlight.compute(projectId, (key, running) -> {
            forget(projectId);
            return null;
        });
    }

    private void forget(String projectId) {
        cache.remove(projectId);
        lastAttemptAt.remove(projectId);
        firstRefusalAt.remove(projectId);
        firstFailureAt.remove(projectId);
        expiryReported.remove(projectId);
    }

    @Override
    public void evictAll() {
        Set<String> held = new HashSet<>(inFlight.keySet());
        held.addAll(cache.keySet());
        held.addAll(lastAttemptAt.keySet());
        held.addAll(firstRefusalAt.keySet());
        held.addAll(firstFailureAt.keySet());
        held.addAll(expiryReported);
        held.forEach(this::evict);
    }

    private PermissionSet fetch(String projectId) {
        HttpResponse<String> response = send(projectId);
        if (response.statusCode() == 404) {
            throw new UnknownProjectException(projectId);
        }
        if (response.statusCode() != 200) {
            throw new PermissionsUnavailableException(
                    "control plane answered HTTP " + response.statusCode() + " for the permissions of " + projectId);
        }
        return parse(projectId, response.body());
    }

    private HttpResponse<String> send(String projectId) {
        String segment = URLEncoder.encode(projectId, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/provision/" + segment + "/permissions/"))
                .header("Authorization", "Bearer " + requireToken(projectId))
                .header("Accept", "application/json")
                .timeout(TIMEOUT)
                .GET()
                .build();
        try {
            return ControlPlaneHttpClient.send(http, request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PermissionsUnavailableException("interrupted reading the permissions of " + projectId, e);
        } catch (IOException e) {
            throw new PermissionsUnavailableException("cannot reach the control plane for " + projectId, e);
        }
    }

    private String requireToken(String projectId) {
        try {
            return tokenSource.require();
        } catch (TokenUnavailableException e) {
            throw new PermissionsUnavailableException("no token to read the permissions of " + projectId, e);
        }
    }

    private void ruleRefused(String projectId, String reason) {
        log.warn("permissions_rule_refused project={} rule={}", projectId, reason);
        Counter.builder(RULE_REFUSED_METRIC).tag(PROJECT_TAG, projectId).register(meters).increment();
    }

    private PermissionSet parse(String projectId, String body) {
        PermissionSet permissions;
        try {
            permissions = PermissionSetParser.parseTolerant(MAPPER.readTree(body), reason -> ruleRefused(projectId, reason));
        } catch (IOException e) {
            throw new PermissionsUnavailableException("the permissions of " + projectId + " are not valid JSON", e);
        } catch (PermissionDocumentException e) {
            log.error("permissions_document_refused project={} reason={}", projectId, e.getMessage());
            Counter.builder(REFUSED_METRIC).tag(PROJECT_TAG, projectId).register(meters).increment();
            throw new RefusedDocumentException("the permissions of " + projectId + " were refused", e);
        }
        if (!projectId.equals(permissions.projectId())) {
            throw new PermissionsUnavailableException(
                    "asked for the permissions of " + projectId + " and got " + permissions.projectId());
        }
        return permissions;
    }
}
