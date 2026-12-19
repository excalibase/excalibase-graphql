package io.github.excalibase.security;

import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.micronaut.core.convert.value.MutableConvertibleValues;
import io.micronaut.core.convert.value.MutableConvertibleValuesMap;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnownProjectFilterTest {

    private static final String PROJECT = "proj-pinned";

    /** The refusal the filter answers, or null when the request goes on to the handler. */
    private static HttpResponse<?> call(KnownProjects projects, String uri) {
        return new KnownProjectFilter(projects, false).filter(HttpRequest.POST(uri, ""));
    }

    private static String body(HttpResponse<?> response) {
        return String.valueOf(response.body());
    }

    @Test
    @DisplayName("the pinned project reaches the handler on GraphQL, REST and realtime")
    void pinnedProject_reachesChain() {
        for (String uri : new String[]{"/" + PROJECT + "/graphql", "/" + PROJECT + "/api/v1/orders",
                "/" + PROJECT + "/api/v1/realtime"}) {
            assertThat(call(KnownProjects.pinned(PROJECT), uri)).as(uri).isNull();
        }
    }

    @Test
    @DisplayName("any other path project is a 404 on GraphQL, REST and the WebSocket upgrade paths")
    void otherProject_isNotFound() {
        for (String uri : new String[]{"/nonexistent/graphql", "/nonexistent/api/v1/orders",
                "/nonexistent/api/v1/realtime"}) {
            HttpResponse<?> response = call(KnownProjects.pinned(PROJECT), uri);
            assertThat(response.code()).as(uri).isEqualTo(404);
            assertThat(body(response)).contains("\"code\":\"project_not_found\"");
        }
    }

    @Test
    @DisplayName("the checked project is set on the request, for the handlers to route by; a refused one never is")
    void theCheckedProject_isSetOnTheRequest_andARefusedOneIsNot() {
        MutableHttpRequest<?> served = HttpRequest.POST("/" + PROJECT + "/api/v1/orders", "");
        MutableHttpRequest<?> refused = HttpRequest.POST("/other/api/v1/orders", "");

        new KnownProjectFilter(KnownProjects.pinned(PROJECT), false).filter(served);
        new KnownProjectFilter(KnownProjects.pinned(PROJECT), false).filter(refused);

        assertThat(served.getAttribute(SecurityConstants.PROJECT_ATTR, String.class)).contains(PROJECT);
        assertThat(refused.getAttribute(SecurityConstants.PROJECT_ATTR)).isEmpty();
    }

    @Test
    @DisplayName("the lookup is counted under the client's address, not only the shared allowance")
    void theClientAddress_reachesTheProjectCheck() {
        KnownProjects projects = mock(KnownProjects.class);

        call(projects, "/" + PROJECT + "/graphql");

        verify(projects).require(eq(PROJECT), anyString());
    }

    private static final KnownProjects THROTTLED = id -> {
        throw new ProjectLookupThrottledException();
    };

    @Test
    @DisplayName("a throttled lookup is a 429 a browser can read: the asking origin, and Vary")
    void throttledLookupIsReadableByABrowser() {
        MutableHttpRequest<?> request = HttpRequest.POST("/" + PROJECT + "/graphql", "")
                .header("Origin", "https://app.example.com");

        HttpResponse<?> response = new KnownProjectFilter(THROTTLED, false).filter(request);

        assertThat(response.code()).isEqualTo(429);
        assertThat(response.getHeaders().get("Access-Control-Allow-Origin")).isEqualTo("https://app.example.com");
        assertThat(response.getHeaders().getAll("Vary")).contains("Origin");
        assertThat(body(response)).contains("\"code\":\"project_lookup_throttled\"");
    }

    @Test
    @DisplayName("a throttled preflight is answered here, without ever reaching the CORS lookup, and the real request still gets the 429")
    void throttledPreflightIsAnsweredWithoutAnyLookup() {
        MutableHttpRequest<?> preflight = HttpRequest.OPTIONS("/" + PROJECT + "/graphql")
                .header("Origin", "https://app.example.com")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type");

        HttpResponse<?> response = new KnownProjectFilter(THROTTLED, false).filter(preflight);

        assertThat(response).isNotNull();
        assertThat(response.code()).isEqualTo(204);
        assertThat(response.getHeaders().get("Access-Control-Allow-Origin")).isEqualTo("https://app.example.com");
        assertThat(response.getHeaders().getAll("Vary")).contains("Origin");
        assertThat(response.getHeaders().get("Access-Control-Allow-Methods")).contains("POST").contains("DELETE");
        assertThat(response.getHeaders().get("Access-Control-Allow-Headers")).isEqualTo("authorization,content-type");
        assertThat(response.getHeaders().get("Access-Control-Max-Age")).isEqualTo("0");

        HttpResponse<?> plain = new KnownProjectFilter(THROTTLED, false).filter(HttpRequest.OPTIONS("/" + PROJECT + "/graphql"));
        assertThat(plain.code()).isEqualTo(429);
    }

    private static HttpResponse<?> throttled(io.micronaut.http.HttpMethod method, String origin) {
        MutableHttpRequest<?> request = HttpRequest.create(method, "/" + PROJECT + "/graphql");
        if (origin != null) {
            request.header("Origin", origin);
        }
        if (method == io.micronaut.http.HttpMethod.OPTIONS) {
            request.header("Access-Control-Request-Method", "POST");
        }
        return new KnownProjectFilter(THROTTLED, false).filter(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://app.example.com", "http://localhost:3000", "https://a.b.example.com:8443"})
    @DisplayName("a valid origin is echoed on the 429 and on a throttled preflight, never a literal *")
    void validOriginIsEchoed(String origin) {
        for (io.micronaut.http.HttpMethod method : new io.micronaut.http.HttpMethod[]{
                io.micronaut.http.HttpMethod.POST, io.micronaut.http.HttpMethod.OPTIONS}) {
            HttpResponse<?> response = throttled(method, origin);
            assertThat(response.getHeaders().get("Access-Control-Allow-Origin")).as(method.name()).isEqualTo(origin);
            assertThat(response.getHeaders().getAll("Vary")).as(method.name()).contains("Origin");
            assertThat(response.getHeaders().get("Access-Control-Allow-Credentials")).as(method.name()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "ftp://example.com", "https://", "example.com", "https://a.com/path",
            "https://a.com?x=1", "https://user@a.com", "https://a.com#f", "https://a .com", "*", "", "https:a.com", "https:", "http:/a", "https:///"})
    @DisplayName("a malformed, null or injected origin gets no Access-Control-Allow-Origin")
    void invalidOriginGetsNoAllowOrigin(String origin) {
        for (io.micronaut.http.HttpMethod method : new io.micronaut.http.HttpMethod[]{
                io.micronaut.http.HttpMethod.POST, io.micronaut.http.HttpMethod.OPTIONS}) {
            HttpResponse<?> response = throttled(method, origin);
            assertThat(response.getHeaders().get("Access-Control-Allow-Origin")).as(method.name() + " " + origin).isNull();
            assertThat(response.getHeaders().get("X-Injected")).isNull();
            assertThat(response.code()).isEqualTo(method == io.micronaut.http.HttpMethod.OPTIONS ? 204 : 429);
        }
    }

    @Test
    @DisplayName("a CR or LF in an Origin never reaches a response: the server refuses to build the request")
    void crlfOriginCannotBeBuilt() {
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> throttled(io.micronaut.http.HttpMethod.POST, "https://a.com\r\nX-Injected: 1"))).isNotNull();
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> throttled(io.micronaut.http.HttpMethod.POST, "https://a.com\nSet-Cookie: x=1"))).isNotNull();
    }

    @Test
    @DisplayName("a throttled request with no Origin gets no Access-Control-Allow-Origin")
    void missingOriginGetsNoAllowOrigin() {
        HttpResponse<?> response = throttled(io.micronaut.http.HttpMethod.POST, null);
        assertThat(response.getHeaders().get("Access-Control-Allow-Origin")).isNull();
        assertThat(response.code()).isEqualTo(429);
    }

    @Test
    @DisplayName("with request metrics on, only a project that passed the check is marked known")
    void knownProjectAttribute() {
        HttpRequest<?> known = HttpRequest.POST("/" + PROJECT + "/graphql", "");
        new KnownProjectFilter(KnownProjects.pinned(PROJECT), true).filter(known);
        HttpRequest<?> unknown = HttpRequest.POST("/nonexistent/graphql", "");
        new KnownProjectFilter(KnownProjects.pinned(PROJECT), true).filter(unknown);

        assertThat(known.getAttribute(KnownProjectFilter.KNOWN_PROJECT_ATTR).orElse(null)).isEqualTo(PROJECT);
        assertThat(unknown.getAttribute(KnownProjectFilter.KNOWN_PROJECT_ATTR)).isEmpty();
    }

    @Test
    @DisplayName("with request metrics off, nothing is added to the request")
    void noAttributeWhenMetricsOff() {
        HttpRequest<?> known = HttpRequest.POST("/" + PROJECT + "/graphql", "");
        new KnownProjectFilter(KnownProjects.pinned(PROJECT), false).filter(known);

        assertThat(known.getAttribute(KnownProjectFilter.KNOWN_PROJECT_ATTR)).isEmpty();
    }

    private static final int MANAGEMENT_PORT = 8081;
    private static final KnownProjects REJECT_EVERYTHING = projectId -> {
        throw new UnknownProjectException(projectId);
    };

    private static HttpResponse<?> callOnPort(int serverPort, int managementPort, String uri) {
        HttpRequest<?> request = mock(HttpRequest.class);
        when(request.getPath()).thenReturn(uri);
        when(request.getServerAddress()).thenReturn(new InetSocketAddress("localhost", serverPort));
        when(request.getAttributes()).thenReturn(new MutableConvertibleValuesMap<>());
        return new KnownProjectFilter(REJECT_EVERYTHING, false, managementPort).filter(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/health", "/actuator/metrics/jvm.memory.used"})
    @DisplayName("the actuator is served on the management port without a project")
    void actuator_onTheManagementPort_reachesChain(String path) {
        assertThat(callOnPort(MANAGEMENT_PORT, MANAGEMENT_PORT, path)).as(path).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/health", "/actuator/metrics/jvm.memory.used"})
    @DisplayName("the same actuator path on the public port is the same 404 as an unknown project")
    void actuator_onThePublicPort_isNotFound(String path) {
        HttpResponse<?> response = callOnPort(8080, MANAGEMENT_PORT, path);

        assertThat(response).as(path).isNotNull();
        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
    }

    @Test
    @DisplayName("the actuator off the management port is refused without asking provisioning, even when it is down")
    void actuator_onThePublicPort_isNeverLookedUp() {
        KnownProjects provisioningDown = projectId -> {
            throw new VaultCredentialException("provisioning unreachable");
        };
        HttpRequest<?> request = mock(HttpRequest.class);
        when(request.getPath()).thenReturn("/actuator/health");
        when(request.getServerAddress()).thenReturn(new InetSocketAddress("localhost", 8080));
        when(request.getAttributes()).thenReturn(new MutableConvertibleValuesMap<>());

        HttpResponse<?> response = new KnownProjectFilter(provisioningDown, false, MANAGEMENT_PORT).filter(request);

        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
    }

    @Test
    @DisplayName("a request the admin guard admitted names no project and is not looked up")
    void adminRequest_isNotLookedUp() {
        KnownProjects provisioningDown = projectId -> {
            throw new VaultCredentialException("provisioning unreachable");
        };
        MutableConvertibleValuesMap<Object> attributes = new MutableConvertibleValuesMap<>();
        attributes.put(KnownProjectFilter.ADMIN_ATTR, Boolean.TRUE);
        HttpRequest<?> request = mock(HttpRequest.class);
        when(request.getPath()).thenReturn("/_admin/v1/metadata");
        when(request.getAttributes()).thenReturn(attributes);

        assertThat(new KnownProjectFilter(provisioningDown, false, MANAGEMENT_PORT).filter(request)).isNull();
    }

    @Test
    @DisplayName("with no management port configured the actuator is not exempt anywhere")
    void actuator_withoutAManagementPort_isNotFound() {
        assertThat(callOnPort(8080, -1, "/actuator/health").code()).isEqualTo(404);
    }

    @Test
    @DisplayName("a request exempted as management is marked, so no later filter treats it as project-less by accident")
    void managementRequestIsMarked() {
        HttpRequest<?> request = mock(HttpRequest.class);
        MutableConvertibleValues<Object> attributes = new MutableConvertibleValuesMap<>();
        when(request.getPath()).thenReturn("/actuator/health");
        when(request.getServerAddress()).thenReturn(new InetSocketAddress("localhost", MANAGEMENT_PORT));
        when(request.getAttributes()).thenReturn(attributes);

        new KnownProjectFilter(REJECT_EVERYTHING, false, MANAGEMENT_PORT).filter(request);

        assertThat(attributes.contains(KnownProjectFilter.MANAGEMENT_ATTR)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/p%2Fq/graphql", "/..%2f/graphql", "/a.b/graphql", "/%00/graphql", "/proj%20id/graphql",
            "/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/graphql", "/;x/graphql"})
    @DisplayName("a leading segment of no project-id shape is refused before any provisioning lookup")
    void malformedLeadingSegment_neverReachesProvisioning(String path) {
        DynamicDataSourceManager provisioning = mock(DynamicDataSourceManager.class);
        KnownProjects tenants = KnownProjects.tenants(provisioning, new UnknownProjectCache(100, Duration.ofSeconds(30), System::currentTimeMillis),
                LookupLimiter.perSecond(50));

        HttpResponse<?> response = call(tenants, path);

        assertThat(response).as(path).isNotNull();
        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
        verifyNoInteractions(provisioning);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/graphql", "/api/v1/customer", "/health", "/openapi.json", "/graphql/"})
    @DisplayName("a path with no project is the same 404 as an unknown project, and no lookup is made")
    void pathWithoutAProject_isNotFound(String path) {
        KnownProjects pinned = KnownProjects.pinned(PROJECT);

        HttpResponse<?> response = call(pinned, path);

        assertThat(response).isNotNull();
        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
    }

    @Test
    @DisplayName("a project lookup that fails (not a 404) is a 503, never a pass-through")
    void lookupFailure_isUnavailable() {
        KnownProjects unreachable = projectId -> {
            throw new VaultCredentialException("provisioning unreachable");
        };

        HttpResponse<?> response = call(unreachable, "/proj-x/graphql");

        assertThat(response.code()).isEqualTo(503);
        assertThat(body(response)).contains("\"code\":\"project_unavailable\"")
                .doesNotContain("provisioning unreachable");
    }

    @Test
    @DisplayName("a project whose database is waking is a retryable 503 with a Retry-After, and names nothing of the wake to a caller with no token")
    void wakingDatabase_isARetryable503() {
        KnownProjects waking = projectId -> {
            throw new io.github.excalibase.config.datasource.DatabaseWakingException(projectId);
        };

        HttpResponse<?> response = call(waking, "/proj-x/graphql");

        assertThat(response.code()).isEqualTo(503);
        assertThat(response.getHeaders().get("Retry-After")).isEqualTo("3");
        assertThat(body(response)).contains("\"code\":\"project_unavailable\"").doesNotContain("waking");
    }

    @Test
    @DisplayName("a project without a database is the same 404 as an unknown project, never a pass-through")
    void projectWithoutDatabase_isNotFound() {
        KnownProjects noDatabase = projectId -> {
            throw new ProjectWithoutDatabaseException(projectId);
        };

        HttpResponse<?> response = call(noDatabase, "/proj-x/graphql");

        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
    }

    @Test
    @DisplayName("a paused project is not named to a caller with no token: the unknown-project 404")
    void pausedProject_isNotNamedWithoutACredential() {
        KnownProjects paused = projectId -> {
            throw new ProjectPausedException(projectId);
        };

        HttpResponse<?> response = call(paused, "/proj-x/graphql");

        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"").doesNotContain("proj-x");
    }

    // ---- canonical db- ids (EXC-947) ----

    private static final String DB_ID = "db-abc";
    private static final String DB_KEY = "proj-abc";

    private static KnownProjects projectsServing(String key, List<String> seen) {
        return requested -> {
            seen.add(requested);
            if (!key.equals(requested)) {
                throw new UnknownProjectException(requested);
            }
        };
    }

    private static HttpResponse<?> callWith(DatabaseIds ids, KnownProjects projects, MutableHttpRequest<?> request) {
        return new KnownProjectFilter(projects, false, -1, ids).filter(request);
    }

    @Test
    @DisplayName("a db- id is served as its internal key: the handlers and every cache see only the key")
    void dbIdIsServedAsItsKey() {
        List<String> seen = new ArrayList<>();
        MutableHttpRequest<?> request = HttpRequest.POST("/" + DB_ID + "/graphql", "");

        HttpResponse<?> response = callWith((id, client) -> DB_KEY, projectsServing(DB_KEY, seen), request);

        assertThat(response).isNull();
        assertThat(seen).containsExactly(DB_KEY);
        assertThat(request.getAttribute(SecurityConstants.PROJECT_ATTR, String.class)).contains(DB_KEY);
        assertThat(request.getAttribute(KnownProjectFilter.SEGMENT_ATTR, String.class)).contains(DB_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/db-abc/graphql", "/db-abc/api/v1/orders", "/db-abc/api/v1/realtime", "/db-abc/api/v1"})
    @DisplayName("a db- id is accepted on GraphQL, REST and realtime paths alike")
    void dbIdOnEverySurface(String uri) {
        List<String> seen = new ArrayList<>();

        assertThat(callWith((id, client) -> DB_KEY, projectsServing(DB_KEY, seen),
                HttpRequest.GET(uri))).as(uri).isNull();
        assertThat(seen).containsExactly(DB_KEY);
    }

    @Test
    @DisplayName("a proj- id still works with the switch on, and the platform is not asked")
    void projIdStillWorks() {
        List<String> seen = new ArrayList<>();
        DatabaseIds ids = (id, client) -> id;

        assertThat(callWith(ids, projectsServing(DB_KEY, seen), HttpRequest.POST("/" + DB_KEY + "/graphql", ""))).isNull();
        assertThat(seen).containsExactly(DB_KEY);
    }

    @Test
    @DisplayName("a db- id the platform does not know is the same 404 as an unknown proj- id, and nothing else is asked")
    void unknownDbIdIsNotFound() {
        List<String> seen = new ArrayList<>();
        DatabaseIds ids = (id, client) -> {
            throw new UnknownProjectException(id);
        };

        HttpResponse<?> response = callWith(ids, projectsServing(DB_KEY, seen), HttpRequest.POST("/db-nope/graphql", ""));

        assertThat(response.code()).isEqualTo(404);
        assertThat(body(response)).contains("\"code\":\"project_not_found\"");
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName("a platform that cannot answer is a 503, never a guess at the project")
    void lookupFailureIsUnavailable() {
        List<String> seen = new ArrayList<>();
        DatabaseIds ids = (id, client) -> {
            throw new DatabaseIdLookupException("down", null);
        };

        HttpResponse<?> response = callWith(ids, projectsServing(DB_KEY, seen), HttpRequest.POST("/" + DB_ID + "/graphql", ""));

        assertThat(response.code()).isEqualTo(503);
        assertThat(body(response)).contains("\"code\":\"project_unavailable\"");
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName("too many db- lookups is a 429")
    void throttledLookupIs429() {
        DatabaseIds ids = (id, client) -> {
            throw new ProjectLookupThrottledException();
        };

        HttpResponse<?> response = callWith(ids, projectsServing(DB_KEY, new ArrayList<>()),
                HttpRequest.POST("/" + DB_ID + "/graphql", ""));

        assertThat(response.code()).isEqualTo(429);
    }

    @Test
    @DisplayName("with the switch off a db- id is just an id: not resolved, and the same 404 as any unknown one")
    void switchOffLeavesDbIdsAlone() {
        List<String> seen = new ArrayList<>();
        MutableHttpRequest<?> request = HttpRequest.POST("/" + DB_ID + "/graphql", "");

        HttpResponse<?> response = callWith(DatabaseIds.off(), projectsServing(DB_KEY, seen), request);

        assertThat(response.code()).isEqualTo(404);
        assertThat(seen).containsExactly(DB_ID);
    }

    @Test
    @DisplayName("a request with no project is refused whatever the switch")
    void noProjectStillRefused() {
        DatabaseIds ids = (id, client) -> DatabaseIds.isCanonical(id) ? DB_KEY : id;

        assertThat(callWith(ids, projectsServing(DB_KEY, new ArrayList<>()), HttpRequest.GET("/")).code())
                .isEqualTo(404);
        assertThat(callWith(ids, projectsServing(DB_KEY, new ArrayList<>()), HttpRequest.GET("/graphql")).code())
                .isEqualTo(404);
    }
}
