package io.github.excalibase.controller;

import graphql.parser.Parser;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.config.GraphQLObservabilityInstrumentation;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.service.QueryExecutionService;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A project whose database has no SQL surface (a document project) is refused with 501, not a 500. */
class GraphqlControllerSurfaceNotServedTest {

    @Test
    void aSurfaceTheProjectsDatabaseLacks_answers501WithItsCode() {
        GraphqlSchemaManager schemaManager = mock(GraphqlSchemaManager.class);
        GraphQLObservabilityInstrumentation observability = mock(GraphQLObservabilityInstrumentation.class);
        when(observability.observe(any(), any(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(schemaManager.resolveEngineState(any()))
                .thenThrow(new SurfaceNotServedException("A SQL surface is not served for a documentdb database"));
        GraphqlController controller = new GraphqlController(schemaManager, mock(QueryExecutionService.class),
                observability, null, new ParsedQueries(1_000_000, Parser::parse), null);
        MutableHttpRequest<Object> request = HttpRequest.POST("/p1/graphql", "");
        request.setAttribute(SecurityConstants.PRINCIPAL_ATTR, Principal.anonymous());

        HttpResponse<Object> answer = controller.graphql("p1", Map.of("query", "{ orders { id } }"), request);

        assertThat(answer.getStatus().getCode()).isEqualTo(501);
        assertThat(String.valueOf(answer.body())).contains(SurfaceNotServedException.CODE);
    }
}
