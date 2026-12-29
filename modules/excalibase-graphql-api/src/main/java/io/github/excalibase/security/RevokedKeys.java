package io.github.excalibase.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.http.ControlPlaneHttpClient;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * The API keys revoked (EXC-1221) and the app-user sign-ins ended (EXC-1325) recently enough that a token of theirs
 * may still be alive, read from provisioning every five seconds. A request only looks into memory. Only a row on
 * the list refuses a token: with no list, or an old one, everything else is accepted, and the list's age is a metric
 * an alert reads.
 */
public class RevokedKeys implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RevokedKeys.class);
    private static final Duration PERIOD = Duration.ofSeconds(5);
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    /** How far auth's clock may run ahead of the platform's. */
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private static final long WARN_EVERY_MILLIS = 60_000;

    private record Key(String projectId, long keyId) {}

    private final URI list;
    private final TokenFileSource tokens;
    private final LongSupplier clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScheduledExecutorService reader = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("revoked-keys").factory());

    private final AtomicReference<Map<Key, Instant>> rows = new AtomicReference<>(Map.of());
    private final AtomicReference<Set<String>> endedSessions = new AtomicReference<>(Set.of());
    private volatile long readAt;
    private String version;
    private long warnedAt;

    public RevokedKeys(String provisioningUrl, TokenFileSource tokens, LongSupplier clock, MeterRegistry meters) {
        this.list = URI.create(withoutTrailingSlashes(provisioningUrl) + "/revoked-api-keys");
        this.tokens = tokens;
        this.clock = clock;
        this.readAt = clock.getAsLong();
        Gauge.builder("excalibase.apikey.revoked.list.age", this, keys -> keys.age().toSeconds())
                .description("Seconds since this engine last read the list of revoked API keys")
                .baseUnit("seconds")
                .register(meters);
    }

    private static String withoutTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    /** Reads the list now and then every five seconds, on a thread of its own. */
    public RevokedKeys start() {
        reader.scheduleWithFixedDelay(this::refresh, 0, PERIOD.toMillis(), TimeUnit.MILLISECONDS);
        return this;
    }

    @Override
    public void close() {
        reader.shutdownNow();
    }

    /** True when a token of this key, issued at {@code issuedAt}, is refused. Never waits. */
    public boolean revoked(String projectId, long keyId, Instant issuedAt) {
        if (keyId <= 0 || projectId == null) {
            return false;
        }
        Instant at = rows.get().get(new Key(projectId, keyId));
        // A token issued after the revoke is another key's that got the same number after a restore.
        return at != null && (issuedAt == null || !issuedAt.isAfter(at.plus(CLOCK_SKEW)));
    }

    /** The same for a token already verified, which is also refused when the sign-in it belongs to has ended. */
    public boolean revoked(JwtClaims claims) {
        return revoked(claims.projectId(), claims.keyId(), issuedAt(claims)) || ended(claims);
    }

    private boolean ended(JwtClaims claims) {
        return claims.extraClaims().get("session_id") instanceof String id && endedSessions.get().contains(id);
    }

    private static Instant issuedAt(JwtClaims claims) {
        Object iat = claims.extraClaims().get("iat");
        if (iat instanceof Date date) {
            return date.toInstant();
        }
        if (iat instanceof Instant instant) {
            return instant;
        }
        return iat instanceof Number seconds ? Instant.ofEpochSecond(seconds.longValue()) : null;
    }

    /** How long ago the list was last read, or since the start if never. */
    Duration age() {
        return Duration.ofMillis(clock.getAsLong() - readAt);
    }

    /** One read of the list; whatever fails leaves the rows already held. */
    synchronized void refresh() {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(list)
                    .header("Authorization", "Bearer " + tokens.require())
                    .timeout(TIMEOUT);
            if (version != null) {
                request.header("If-None-Match", version);
            }
            HttpResponse<String> response = ControlPlaneHttpClient.send(http, request.build());
            if (response.statusCode() == 200) {
                JsonNode answer = mapper.readTree(response.body());
                rows.set(parse(answer));
                // Forgotten until the whole answer is taken, so a half-taken one is asked for again in full.
                version = null;
                // An older platform beside a newer one sends no such field. An ended sign-in never comes back, so
                // the ones held stay.
                if (answer.hasNonNull("sessions")) {
                    endedSessions.set(parseSessions(answer.get("sessions")));
                }
                version = response.headers().firstValue("ETag").orElse(null);
            } else if (response.statusCode() != 304) {
                warn("provisioning answered HTTP " + response.statusCode());
                return;
            }
            readAt = clock.getAsLong();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            warn(e.getMessage());
        }
    }

    private static Map<Key, Instant> parse(JsonNode root) {
        JsonNode keys = root.path("keys");
        if (!keys.isArray()) {
            throw new IllegalStateException("the answer holds no list");
        }
        Map<Key, Instant> parsed = new HashMap<>();
        for (JsonNode row : keys) {
            parsed.put(new Key(row.path("projectId").asText(), row.path("keyId").asLong()),
                    Instant.parse(row.path("revokedAt").asText()));
        }
        return Map.copyOf(parsed);
    }

    /** The ids of the ended sign-ins. */
    private static Set<String> parseSessions(JsonNode sessions) {
        if (!sessions.isArray()) {
            throw new IllegalStateException("the sessions of the answer are no list");
        }
        Set<String> parsed = new HashSet<>();
        for (JsonNode id : sessions) {
            if (!id.isTextual()) {
                throw new IllegalStateException("a session of the answer is no id");
            }
            if (!id.asText().isEmpty()) {
                parsed.add(id.asText());
            }
        }
        return Set.copyOf(parsed);
    }

    private void warn(String reason) {
        long now = clock.getAsLong();
        if (now - warnedAt >= WARN_EVERY_MILLIS) {
            warnedAt = now;
            log.warn("the list of revoked API keys and ended sign-ins cannot be read: {}", reason);
        }
    }
}
