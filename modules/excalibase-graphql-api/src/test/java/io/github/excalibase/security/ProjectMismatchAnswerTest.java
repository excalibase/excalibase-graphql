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

/** A token that names another project is refused with the answer an unknown project gets, not one of its own. */
class ProjectMismatchAnswerTest {

    private static final String PATH_PROJECT = "proj_path";
    private static final String TOKEN_PROJECT = "proj_token";

    private final ProjectTokens tokens = new ProjectTokens();

    private HttpResponse<?> jwtFilter(JwtService verifier, String bearer) {
        MutableHttpRequest<?> request = HttpRequest.POST("/" + PATH_PROJECT + "/graphql", "")
                .header("Authorization", "Bearer " + bearer);
        AccessPlans plans = StubbedSchemaManager.withDocument(new SchemaInfo(),
                StubbedSchemaManager.document(PATH_PROJECT), (sql, params) -> false);
        return new JwtAuthFilter(verifier, plans)
                .filter(request, MutablePropagatedContext.of(PropagatedContext.empty()));
    }

    private static HttpResponse<?> unknownProject() {
        KnownProjects none = projectId -> {
            throw new UnknownProjectException(projectId);
        };
        return new KnownProjectFilter(none, false).filter(HttpRequest.POST("/" + PATH_PROJECT + "/graphql", ""));
    }

    @Test
    @DisplayName("a token whose project claim differs from the path gets the unknown-project 404, byte for byte")
    void mismatch_isTheUnknownProjectAnswer() {
        String token = tokens.token(TOKEN_PROJECT, PATH_PROJECT);

        HttpResponse<?> refused = jwtFilter(tokens.verifier(true), token);

        HttpResponse<?> unknown = unknownProject();
        assertThat(refused.code()).isEqualTo(404);
        assertThat(refused.body()).isEqualTo(unknown.body());
        assertThat(refused.getHeaders().asMap()).isEqualTo(unknown.getHeaders().asMap());
    }

    @Test
    @DisplayName("control: a token whose project claim matches the path goes on to the handler")
    void matchingToken_goesOn() {
        assertThat(jwtFilter(tokens.verifier(true), tokens.tokenFor(PATH_PROJECT))).isNull();
    }
}
