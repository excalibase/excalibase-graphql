package io.github.excalibase.security;

import io.github.excalibase.cors.CorsFilter;
import io.github.excalibase.cors.ProjectCorsConfigurationSource;
import io.github.excalibase.config.ws.ClientAddress;
import io.github.excalibase.config.datasource.DatabaseWakingException;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.service.VaultCredentialException;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Filter;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ServerFilter;
import jakarta.inject.Inject;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.excalibase.observability.requests.RequestMetrics;

/**
 * Refuses a request whose path names a project this deployment does not serve, and one whose path names no
 * project at all: the first path segment is the project, on every surface, and nothing is served without one
 * (the management port's actuator excepted). Both answers are the same 404. Runs whether or not authentication is on.
 */
@ServerFilter(Filter.MATCH_ALL_PATTERN)
public class KnownProjectFilter implements Ordered {

    private static final Logger log = LoggerFactory.getLogger(KnownProjectFilter.class);

    /** The project id, set once it passed the check: request metrics record only these. */
    public static final String KNOWN_PROJECT_ATTR = "excalibase.knownProject";
    /** Set on a request admitted as management, the one request that carries no project; later filters leave it be. */
    public static final String MANAGEMENT_ATTR = "excalibase.management";
    /** Set on a request the admin guard let through on the admin port: it names no project, and later filters leave it be. */
    public static final String ADMIN_ATTR = "excalibase.admin";
    /** The path segment as the client wrote it, set beside the key it resolved to (a db- id and its internal key). */
    public static final String SEGMENT_ATTR = "excalibase.projectSegment";
    public static final int ORDER = -100;
    private static final String ORIGIN_HEADER = "Origin";

    private final KnownProjects knownProjects;
    private final boolean markKnownProjects;
    private final int managementPort;
    private final DatabaseIds databaseIds;
    private final JwtService jwtService;
    private final CorsFilter cors;

    @Inject
    public KnownProjectFilter(KnownProjects knownProjects, @Nullable RequestMetrics requestMetrics,
                              @Value("${endpoints.all.port:-1}") int managementPort, DatabaseIds databaseIds,
                              @Nullable JwtService jwtService, CorsFilter cors) {
        this(knownProjects, requestMetrics != null, managementPort, databaseIds, jwtService, cors);
    }

    /**
     * {@code markKnownProjects} only when request metrics are on, so the hot path is unchanged when off.
     * {@code jwtService}, when set, judges a request's credentials before a refused project is described.
     */
    public KnownProjectFilter(KnownProjects knownProjects, boolean markKnownProjects, int managementPort,
                              DatabaseIds databaseIds, @Nullable JwtService jwtService) {
        this(knownProjects, markKnownProjects, managementPort, databaseIds, jwtService, null);
    }

    private KnownProjectFilter(KnownProjects knownProjects, boolean markKnownProjects, int managementPort,
                               DatabaseIds databaseIds, @Nullable JwtService jwtService, @Nullable CorsFilter cors) {
        this.cors = cors;
        this.knownProjects = knownProjects;
        this.markKnownProjects = markKnownProjects;
        this.managementPort = managementPort;
        this.databaseIds = databaseIds;
        this.jwtService = jwtService;
    }

    public KnownProjectFilter(KnownProjects knownProjects, boolean markKnownProjects, int managementPort,
                              DatabaseIds databaseIds) {
        this(knownProjects, markKnownProjects, managementPort, databaseIds, null);
    }

    public KnownProjectFilter(KnownProjects knownProjects, boolean markKnownProjects, int managementPort) {
        this(knownProjects, markKnownProjects, managementPort, DatabaseIds.off());
    }

    /** A filter with no management port: nothing is exempt from the project check. */
    public KnownProjectFilter(KnownProjects knownProjects, boolean markKnownProjects) {
        this(knownProjects, markKnownProjects, -1);
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @RequestFilter
    @Nullable
    public HttpResponse<?> filter(HttpRequest<?> request) {
        if (request.getAttributes().contains(ADMIN_ATTR)) {
            return null;
        }
        boolean actuator = isActuatorPath(request.getPath());
        if (actuator && isOnManagementPort(request)) {
            request.getAttributes().put(MANAGEMENT_ATTR, Boolean.TRUE);
            return null;
        }
        String segment = ProjectPath.leadingSegment(request.getPath());
        // "actuator" is not a project: off the management port it is refused, never looked up in provisioning.
        if (segment == null || actuator) {
            return FilterErrors.projectNotFound();
        }
        String projectId = segment;
        String client = ClientAddress.of(request);
        try {
            // A db- id is the internal key from here on: nothing downstream sees, caches or authorises by the alias.
            projectId = databaseIds.keyOf(segment, client);
            knownProjects.require(projectId, client);
        } catch (UnknownProjectException | ProjectWithoutDatabaseException _) {
            // A project with nothing to serve answers as one that does not exist: the reply names no project id.
            return refusedProject(request, projectId, Refusal.NOT_FOUND, null);
        } catch (ProjectLookupThrottledException e) {
            if (isPreflight(request)) {
                return answerPreflight(request);
            }
            return readableByAskingOrigin(request,
                    FilterErrors.write(HttpStatus.TOO_MANY_REQUESTS, "Too many project lookups", "project_lookup_throttled"));
        } catch (ProjectPausedException e) {
            // A project that is shut is one a browser app has to hear about, so its allowlist applies here too.
            HttpResponse<?> preflight = cors == null ? null : cors.filter(request);
            if (preflight != null) {
                return preflight;
            }
            HttpResponse<?> refused = refusedProject(request, projectId, Refusal.PAUSED, e.error());
            if (cors != null) {
                cors.filter(request, refused.toMutableResponse());
            }
            return refused;
        } catch (DatabaseWakingException _) {
            return refusedProject(request, projectId, Refusal.WAKING, null);
        } catch (VaultCredentialException | DatabaseIdLookupException e) {
            log.error("project_lookup_failed project={}", segment, e);
            return refusedProject(request, projectId, Refusal.UNAVAILABLE, null);
        }
        // The one project id the handlers route by: exactly the segment checked here, never one they parse again.
        request.getAttributes().put(SecurityConstants.PROJECT_ATTR, projectId);
        request.getAttributes().put(SEGMENT_ATTR, segment);
        if (markKnownProjects) {
            request.getAttributes().put(KNOWN_PROJECT_ATTR, projectId);
        }
        return null;
    }

    /**
     * The answer for a project that cannot be served. The request's credentials are judged first, as they are for a
     * project that exists, so bad ones get the same 401 whether or not the project is there. What is left says
     * nothing about the project: a 404, except that a pause is named to a caller whose token is for this project, and
     * an outage (which says nothing of the project, and must not read as a 404 to its own clients) to any caller.
     */
    private HttpResponse<?> refusedProject(HttpRequest<?> request, String projectId, Refusal refusal,
                                           @Nullable DataError paused) {
        JwtClaims claims;
        try {
            claims = bearerClaims(request, projectId);
        } catch (JwtVerificationException e) {
            if (!e.audienceNamesAnotherProject()) {
                return FilterErrors.write(HttpStatus.UNAUTHORIZED, "Invalid or expired token", e.code());
            }
            // A valid token for another project has no standing here: it is told what a caller with none is told.
            claims = null;
        }
        boolean owner = claims != null && projectId.equals(claims.projectId());
        return switch (refusal) {
            case PAUSED -> owner ? FilterErrors.shut(paused) : FilterErrors.projectNotFound();
            case UNAVAILABLE -> FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable",
                    "project_unavailable");
            case WAKING -> FilterErrors.retryAfter(owner
                    ? FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, DataError.databaseWaking().message(), DataError.DATABASE_WAKING)
                    : FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable", "project_unavailable"),
                    DataError.databaseWaking().retryAfterSeconds().orElseThrow());
            case NOT_FOUND -> FilterErrors.projectNotFound();
        };
    }

    /** Why a project cannot be served, which decides what a caller with valid credentials is told. */
    private enum Refusal {
        NOT_FOUND, PAUSED, UNAVAILABLE, WAKING
    }

    private JwtClaims bearerClaims(HttpRequest<?> request, String projectId) {
        String authorization = request.getHeaders().get("Authorization");
        boolean projectRoute = ProjectPath.fromUri(request.getPath()) != null;
        if (jwtService == null || !projectRoute || authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        return jwtService.verify(authorization.substring(7), projectId);
    }

    private static boolean isActuatorPath(String path) {
        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    private boolean isOnManagementPort(HttpRequest<?> request) {
        InetSocketAddress server = request.getServerAddress();
        return managementPort > 0 && server != null && server.getPort() == managementPort;
    }

    private static boolean isPreflight(HttpRequest<?> request) {
        return request.getMethod() == HttpMethod.OPTIONS
                && request.getHeaders().contains(ORIGIN_HEADER)
                && request.getHeaders().contains("Access-Control-Request-Method");
    }

    /**
     * This runs before the CORS filter, which would have to ask provisioning for the project's origins, and the
     * throttle exists to keep that from happening. The refusal says nothing about any project, so the asking origin
     * may read it: a browser then sees a 429 it can back off from instead of an opaque network error.
     */
    private static HttpResponse<String> readableByAskingOrigin(HttpRequest<?> request, HttpResponse<String> refusal) {
        MutableHttpResponse<String> response = (MutableHttpResponse<String>) refusal;
        response.header("Vary", ORIGIN_HEADER);
        bareOrigin(request.getHeaders().get(ORIGIN_HEADER)).ifPresent(origin -> response.header("Access-Control-Allow-Origin", origin));
        return response;
    }

    /** An Origin header value that is exactly scheme, host and optional port; anything else is not to be echoed. */
    public static Optional<String> bareOrigin(@Nullable String origin) {
        if (origin == null || origin.chars().anyMatch(c -> c <= ' ' || c >= 0x7f)) {
            return Optional.empty();
        }
        try {
            URI uri = new URI(origin);
            boolean webScheme = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
            boolean bare = !uri.isOpaque() && uri.getRawUserInfo() == null && "".equals(uri.getRawPath())
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
            return webScheme && bare && uri.getHost() != null ? Optional.of(origin) : Optional.empty();
        } catch (URISyntaxException | RuntimeException _) {
            return Optional.empty();
        }
    }

    /**
     * A preflight for a project whose lookup is throttled is answered here, never passed on: the CORS filter would
     * fetch the project's origins from provisioning, once per preflight, for an id nobody has vouched for. The
     * asking origin may then send the real request, which gets the readable 429 (or its real answer).
     */
    private static HttpResponse<?> answerPreflight(HttpRequest<?> request) {
        MutableHttpResponse<?> response = HttpResponse.noContent()
                .header("Vary", ORIGIN_HEADER)
                .header("Access-Control-Allow-Methods", String.join(",", ProjectCorsConfigurationSource.ALLOWED_METHODS))
                .header("Access-Control-Max-Age", "0");
        bareOrigin(request.getHeaders().get(ORIGIN_HEADER)).ifPresent(origin -> response.header("Access-Control-Allow-Origin", origin));
        String requested = request.getHeaders().get("Access-Control-Request-Headers");
        if (requested != null) {
            response.header("Access-Control-Allow-Headers", requested);
        }
        return response;
    }
}
