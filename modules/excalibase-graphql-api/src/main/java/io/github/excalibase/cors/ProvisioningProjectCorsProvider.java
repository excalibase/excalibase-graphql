package io.github.excalibase.cors;

import io.github.excalibase.http.ControlPlaneHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.TokenUnavailableException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * {@link ProjectCorsProvider} that reads a project's allowlist from the
 * provisioning API ({@code GET {base}/projects/{projectId}/info}, field
 * {@code corsAllowedOrigins}) and caches it per project for {@code ttlMillis}.
 *
 * <p>The service token is read from the shared {@link TokenFileSource} on every
 * fetch, because the platform rotates it in place; capturing it once left the
 * provider authenticating with a stale or empty bearer after the first rotation.
 *
 * <p>Same contract as the RLS policy provider: on a fetch failure it serves the
 * last good copy if one is cached, else it throws {@link CorsOriginsFetchException}.
 * It never returns an empty list on error — the caller reads empty as "this
 * project allows no origin", which is a decision only provisioning may make.
 */
public final class ProvisioningProjectCorsProvider implements ProjectCorsProvider {

    private static final String ORIGINS_FIELD = "corsAllowedOrigins";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    /** How long the held list answers after a failed read before provisioning is asked again. */
    private static final long RETRY_AFTER_MILLIS = 5_000;

    private final HttpClient http;
    private final String baseUrl;
    private final TokenFileSource tokenSource;
    private final long ttlMillis;
    private final LongSupplier clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Project> projects = new ConcurrentHashMap<>();

    private record Cached(List<String> origins, long fetchedAt, long changes) {}

    /** One project's list and the read of it that is under way; every field is guarded by the instance. */
    private static final class Project {
        private final Object lock = new Object();
        private long changes;
        private Cached held;
        private CompletableFuture<List<String>> reading;
        private long readingChanges;
        private boolean failed;
        private long failedAt;
        private long failedChanges;

        /** Whether the last read of the list as it is now failed a moment ago. */
        private boolean waitsAfterFailure(long nowMs) {
            return failed && failedChanges == changes && nowMs - failedAt < RETRY_AFTER_MILLIS;
        }
    }

    public ProvisioningProjectCorsProvider(String baseUrl, String pat, long ttlMillis) {
        this(baseUrl, new TokenFileSource(null, Objects.requireNonNull(pat, "pat")), ttlMillis);
    }

    public ProvisioningProjectCorsProvider(String baseUrl, TokenFileSource tokenSource, long ttlMillis) {
        this(baseUrl, tokenSource, ttlMillis, System::currentTimeMillis);
    }

    ProvisioningProjectCorsProvider(String baseUrl, String pat, long ttlMillis, LongSupplier clock) {
        this(baseUrl, new TokenFileSource(null, Objects.requireNonNull(pat, "pat")), ttlMillis, clock);
    }

    ProvisioningProjectCorsProvider(String baseUrl, TokenFileSource tokenSource, long ttlMillis, LongSupplier clock) {
        this.baseUrl = stripTrailingSlash(Objects.requireNonNull(baseUrl, "baseUrl"));
        this.tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        this.ttlMillis = ttlMillis;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.http = ControlPlaneHttpClient.create(TIMEOUT);
    }

    @Override
    public List<String> originsFor(String projectId) {
        long nowMs = clock.getAsLong();
        Project project = projects.computeIfAbsent(projectId, id -> new Project());
        CompletableFuture<List<String>> read;
        boolean mine;
        long changes;
        synchronized (project.lock) {
            Cached held = project.held;
            boolean fresh = held != null && held.changes() == project.changes && nowMs - held.fetchedAt() < ttlMillis;
            if (fresh || (held != null && project.waitsAfterFailure(nowMs))) {
                return held.origins();
            }
            mine = project.reading == null || project.readingChanges != project.changes;
            if (mine) {
                project.reading = new CompletableFuture<>();
                project.readingChanges = project.changes;
            }
            read = project.reading;
            changes = project.changes;
        }
        if (mine) {
            read(projectId, project, new Cached(List.of(), nowMs, changes), read);
        }
        return await(read);
    }

    /** Fetches outside the project's lock and answers everyone waiting on {@code read}. */
    private void read(String projectId, Project project, Cached asked, CompletableFuture<List<String>> read) {
        try {
            List<String> fresh = fetch(projectId);
            synchronized (project.lock) {
                project.failed = false;
                if (project.changes == asked.changes()) {
                    project.held = new Cached(fresh, asked.fetchedAt(), asked.changes());
                }
            }
            read.complete(fresh);
        } catch (CorsOriginsFetchException e) {
            Cached held;
            synchronized (project.lock) {
                held = project.held;
                project.failed = true;
                project.failedAt = clock.getAsLong();
                project.failedChanges = asked.changes();
            }
            if (held != null) {
                read.complete(held.origins());   // stale-while-error
            } else {
                // Nothing to keep: a made-up project id must not stay in memory.
                projects.remove(projectId, project);
                read.completeExceptionally(e);   // fail-closed: nothing to fall back on
            }
        } finally {
            // An unexpected failure must not leave the waiters waiting.
            read.completeExceptionally(new CorsOriginsFetchException("reading cors origins failed", null));
            synchronized (project.lock) {
                if (project.reading == read) {
                    project.reading = null;
                }
            }
        }
    }

    /** How many projects are held, for tests. */
    int heldProjects() {
        return projects.size();
    }

    private static List<String> await(CompletableFuture<List<String>> read) {
        try {
            return read.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof CorsOriginsFetchException failure) {
                throw failure;
            }
            throw e;
        }
    }

    @Override
    public void markStale(String projectId) {
        Project project = projects.get(projectId);
        if (project != null) {
            synchronized (project.lock) {
                project.changes++;
            }
        }
    }

    /**
     * Drops the cached list for one project so the next read re-fetches. A project provisioning has stopped
     * answering for is then refused, not served from the last good copy.
     */
    @Override
    public void evict(String projectId) {
        projects.remove(projectId);
    }

    @Override
    public void evictAll() {
        projects.clear();
    }

    private List<String> fetch(String projectId) {
        String path = "/projects/" + projectId + "/info";
        String token;
        try {
            token = tokenSource.require();
        } catch (TokenUnavailableException e) {
            throw new CorsOriginsFetchException("cannot authenticate to provisioning for " + path, e);
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .timeout(TIMEOUT)
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            // The marked 404 of a project that is down still carries its allowlist, so a browser app can read
            // the 503; one without a list grants nothing.
            if (response.statusCode() == 404 && response.headers().firstValue("X-Excalibase-Project-State").isPresent()) {
                JsonNode down = mapper.readTree(response.body());
                if (down.hasNonNull(ORIGINS_FIELD)) {
                    return parseOrigins(down);
                }
            }
            if (response.statusCode() != 200) {
                throw new CorsOriginsFetchException(
                        "provisioning returned HTTP " + response.statusCode() + " for " + path);
            }
            return parseOrigins(mapper.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CorsOriginsFetchException("failed to fetch cors origins from " + path, e);
        } catch (IOException e) {
            throw new CorsOriginsFetchException("failed to fetch cors origins from " + path, e);
        }
    }

    /** A missing or null field is "no origins" — the JSON shape is 1:1 with provisioning's ProjectInfo. */
    private static List<String> parseOrigins(JsonNode root) {
        JsonNode field = root.get(ORIGINS_FIELD);
        if (field == null || !field.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(field.size());
        for (JsonNode origin : field) {
            out.add(origin.asText());
        }
        return List.copyOf(out);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
