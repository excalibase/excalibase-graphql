package io.github.excalibase.security;

import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.StubbedSchemaManager;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A request is judged by its credentials before the project is looked at, so what it learns about a project id
 * does not depend on whether the project exists: bad credentials get the same 401 either way, and a caller with no
 * standing for the project gets the same 404.
 */
class CredentialsBeforeProjectTest {

    private static final String KNOWN = "proj_known";
    private static final String OTHER = "proj_other";
    private static final String MISSING = "proj_missing";
    private static final String NO_DATABASE = "proj_nodb";
    private static final String PAUSED = "proj_paused";

    private final ProjectTokens tokens = new ProjectTokens();
    private final JwtService verifier = tokens.verifier(true);

    private KnownProjects projects() {
        return projectId -> {
            if (MISSING.equals(projectId)) {
                throw new UnknownProjectException(projectId);
            }
            if (NO_DATABASE.equals(projectId)) {
                throw new ProjectWithoutDatabaseException(projectId);
            }
            if (PAUSED.equals(projectId)) {
                throw new ProjectPausedException(projectId);
            }
        };
    }

    private HttpResponse<?> knownProjectFilter(String project, String bearer) {
        MutableHttpRequest<?> request = HttpRequest.POST("/" + project + "/graphql", "");
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return new KnownProjectFilter(projects(), false, -1, DatabaseIds.off(), verifier).filter(request);
    }

    /** What a project that exists answers a request with these credentials: the JWT filter's verdict. */
    private HttpResponse<?> jwtFilterOnAKnownProject(String bearer) {
        MutableHttpRequest<?> request = HttpRequest.POST("/" + KNOWN + "/graphql", "");
        request.header("Authorization", "Bearer " + bearer);
        AccessPlans plans = StubbedSchemaManager.withDocument(new SchemaInfo(), StubbedSchemaManager.document(KNOWN),
                (sql, params) -> false);
        return new JwtAuthFilter(verifier, plans)
                .filter(request, MutablePropagatedContext.of(PropagatedContext.empty()));
    }

    private static void assertSameAnswer(HttpResponse<?> actual, HttpResponse<?> expected) {
        assertThat(actual).isNotNull();
        assertThat(actual.code()).isEqualTo(expected.code());
        assertThat(actual.body()).isEqualTo(expected.body());
        assertThat(actual.getHeaders().asMap()).isEqualTo(expected.getHeaders().asMap());
    }

    @Test
    @DisplayName("a garbage token gets the same 401 on a project that exists and on one that does not")
    void garbageToken_sameAnswerWhetherOrNotTheProjectExists() {
        HttpResponse<?> onKnown = jwtFilterOnAKnownProject("not-a-token");

        assertThat(onKnown.code()).isEqualTo(401);
        for (String project : new String[] {MISSING, NO_DATABASE, PAUSED}) {
            assertSameAnswer(knownProjectFilter(project, "not-a-token"), onKnown);
        }
    }

    @Test
    @DisplayName("a valid token bound to another project gets the same 404 on any project, named or not")
    void tokenOfAnotherProject_sameAnswerWhetherOrNotTheProjectExists() {
        String foreign = tokens.tokenFor(OTHER);
        HttpResponse<?> onKnown = jwtFilterOnAKnownProject(foreign);

        assertThat(onKnown.code()).isEqualTo(404);
        assertThat(String.valueOf(onKnown.body())).doesNotContain("aud_mismatch");
        for (String project : new String[] {MISSING, NO_DATABASE, PAUSED}) {
            assertSameAnswer(knownProjectFilter(project, foreign), onKnown);
        }
    }

    @Test
    @DisplayName("a valid token for a project that does not exist is a 404, as is a request with no token")
    void validTokenOrNone_onAMissingProject_is404() {
        HttpResponse<?> bare = knownProjectFilter(MISSING, null);

        assertThat(bare.code()).isEqualTo(404);
        assertSameAnswer(knownProjectFilter(MISSING, tokens.tokenFor(MISSING)), bare);
        assertSameAnswer(knownProjectFilter(NO_DATABASE, tokens.tokenFor(NO_DATABASE)), bare);
    }

    @Test
    @DisplayName("a paused project says so only to a caller whose token is for it")
    void pausedProject_isNamedOnlyToItsOwnCaller() {
        HttpResponse<?> missing = knownProjectFilter(MISSING, null);

        HttpResponse<?> own = knownProjectFilter(PAUSED, tokens.tokenFor(PAUSED));

        assertThat(own.code()).isEqualTo(503);
        assertThat(String.valueOf(own.body())).contains("\"code\":\"project_paused\"");
        assertSameAnswer(knownProjectFilter(PAUSED, null), missing);
    }

    @Test
    @DisplayName("a project being restored says so, and when to retry, only to a caller whose token is for it")
    void restoringProject_isNamedOnlyToItsOwnCaller() {
        KnownProjects restoring = projectId -> {
            throw ProjectPausedException.restoring(projectId);
        };
        MutableHttpRequest<?> request = HttpRequest.POST("/" + PAUSED + "/graphql", "")
                .header("Authorization", "Bearer " + tokens.tokenFor(PAUSED));

        HttpResponse<?> own = new KnownProjectFilter(restoring, false, -1, DatabaseIds.off(), verifier).filter(request);
        HttpResponse<?> bare = new KnownProjectFilter(restoring, false, -1, DatabaseIds.off(), verifier)
                .filter(HttpRequest.POST("/" + PAUSED + "/graphql", ""));

        assertThat(own.code()).isEqualTo(503);
        assertThat(String.valueOf(own.body())).contains("\"code\":\"project_restoring\"");
        assertThat(own.getHeaders().get("Retry-After")).isEqualTo("30");
        assertSameAnswer(knownProjectFilter(MISSING, null), bare);
    }

    @Test
    @DisplayName("with no verifier configured nothing is checked and a missing project is the plain 404")
    void withoutAVerifier_missingProjectIs404() {
        MutableHttpRequest<?> request = HttpRequest.POST("/" + MISSING + "/graphql", "")
                .header("Authorization", "Bearer not-a-token");

        HttpResponse<?> answer = new KnownProjectFilter(projects(), false, -1, DatabaseIds.off(), null).filter(request);

        assertThat(answer.code()).isEqualTo(404);
    }
}
