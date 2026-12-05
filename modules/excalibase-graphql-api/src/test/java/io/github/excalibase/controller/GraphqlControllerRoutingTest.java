package io.github.excalibase.controller;

import graphql.parser.Parser;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.config.GraphQLObservabilityInstrumentation;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.document.DocumentGateway;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.schema.TenantEngineNotServedException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.KnownProjectFilter;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.service.QueryExecutionService;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * On an engine that serves SQL and document projects side by side, a document project's GraphQL goes to the document
 * gateway and a SQL project's to SQL, never the other way, and always for exactly the project the filter checked.
 */
class GraphqlControllerRoutingTest {

    private static final String DOCUMENT_PROJECT = "proj_docs";
    private static final String SQL_PROJECT = "proj_sql";
    private static final String QUERY = "{ orders { id } }";

    private final GraphqlSchemaManager schemaManager = mock(GraphqlSchemaManager.class);
    private final QueryExecutionService executor = mock(QueryExecutionService.class);
    private final DocumentGateway documents = mock(DocumentGateway.class);
    private GraphqlController controller;

    @BeforeEach
    void setUp() {
        GraphQLObservabilityInstrumentation observability = mock(GraphQLObservabilityInstrumentation.class);
        when(observability.observe(any(), any(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(2)).get());
        when(documents.serves(DOCUMENT_PROJECT)).thenReturn(true);
        when(documents.serves(SQL_PROJECT)).thenReturn(false);
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any())).thenReturn(Map.of("data", Map.of()));
        when(schemaManager.resolveEngineState(any())).thenThrow(new IllegalStateException("the SQL path was taken"));
        controller = new GraphqlController(schemaManager, executor, observability, null,
                new ParsedQueries(1_000_000, Parser::parse), documents);
    }

    private static MutableHttpRequest<Object> request(String pathProject, String checkedProject) {
        MutableHttpRequest<Object> request = HttpRequest.POST("/" + pathProject + "/graphql", "");
        request.setAttribute(SecurityConstants.PRINCIPAL_ATTR, new Principal("user", false, null, Map.of()));
        if (checkedProject != null) {
            request.setAttribute(SecurityConstants.PROJECT_ATTR, checkedProject);
        }
        return request;
    }

    private HttpResponse<Object> post(String pathProject, String checkedProject) {
        return controller.graphql(pathProject, Map.of("query", QUERY), request(pathProject, checkedProject));
    }

    @Test
    void aDocumentProject_isAnsweredByTheDocumentGateway_forExactlyTheCheckedProject() {
        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(200);
        verify(documents).execute(eq(DOCUMENT_PROJECT), eq(QUERY), anyMap(), any());
        verifyNoInteractions(schemaManager, executor);
    }

    @Test
    void aSqlProject_takesTheSqlPath_andNeverReachesTheDocumentGateway() {
        post(SQL_PROJECT, SQL_PROJECT);

        verify(schemaManager).resolveEngineState(any());
        verify(documents, never()).execute(anyString(), anyString(), anyMap(), any());
    }

    @Test
    void aRequestTheFilterDidNotCheck_isRefused404_andRunsNothing() {
        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, null);

        assertThat(answer.code()).isEqualTo(404);
        verify(documents, never()).serves(anyString());
        verifyNoInteractions(schemaManager, executor);
    }

    @Test
    void aPathProjectThatIsNotTheCheckedOne_isRefused404_andRunsNothing() {
        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, SQL_PROJECT);

        assertThat(answer.code()).isEqualTo(404);
        verify(documents, never()).execute(anyString(), anyString(), anyMap(), any());
        verifyNoInteractions(schemaManager, executor);
    }

    @Test
    void aDbIdPath_isAnsweredForTheCheckedKey_andNeverForAnotherProject() {
        when(documents.serves(DOCUMENT_PROJECT)).thenReturn(true);
        MutableHttpRequest<Object> request = request("db-docs", DOCUMENT_PROJECT);
        request.setAttribute(KnownProjectFilter.SEGMENT_ATTR, "db-docs");

        HttpResponse<Object> answer = controller.graphql("db-docs", Map.of("query", QUERY), request);

        assertThat(answer.code()).isEqualTo(200);
        verify(documents).execute(eq(DOCUMENT_PROJECT), eq(QUERY), anyMap(), any());
    }

    @Test
    void aDbIdPathThatIsNotTheOneTheFilterResolved_isRefused() {
        MutableHttpRequest<Object> request = request("db-other", DOCUMENT_PROJECT);
        request.setAttribute(KnownProjectFilter.SEGMENT_ATTR, "db-docs");

        HttpResponse<Object> answer = controller.graphql("db-other", Map.of("query", QUERY), request);

        assertThat(answer.code()).isEqualTo(404);
        verify(documents, never()).execute(anyString(), anyString(), anyMap(), any());
    }

    @Test
    void aProjPathThatIsNotTheCheckedKey_isStillRefused() {
        HttpResponse<Object> answer = post("proj_other", DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(404);
        verify(documents, never()).execute(anyString(), anyString(), anyMap(), any());
    }

    @Test
    void anEngineThatCannotBeBuilt_isA503WithAFixedBody_namingNoHostAndNoOtherProject() {
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any())).thenThrow(
                new TenantDatabaseUnreachableException(DOCUMENT_PROJECT,
                        new IllegalStateException("connect to gw.ns-b.svc:10260 as engine_b for proj_other failed")));

        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_unavailable")
                .doesNotContain("gw.ns-b.svc").doesNotContain("engine_b").doesNotContain("proj_other")
                .doesNotContain("10260");
    }

    @Test
    void aBuildWithoutTheDocumentPlugin_isA503InFixedWords() {
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any())).thenThrow(
                new TenantEngineNotServedException(DOCUMENT_PROJECT, new IllegalArgumentException("no plugin")));

        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_unavailable").doesNotContain("plugin");
    }

    @Test
    void aPausedDocumentProject_isA503Paused() {
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any()))
                .thenThrow(new ProjectPausedException(DOCUMENT_PROJECT));

        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_paused");
    }

    @Test
    void aDocumentProjectWhoseDatabaseIsNotADocumentOne_isA501WithAFixedBody() {
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any()))
                .thenThrow(new SurfaceNotServedException("Documents are not served for a postgres database at gw:5432"));

        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(501);
        assertThat(String.valueOf(answer.body())).contains(SurfaceNotServedException.CODE).doesNotContain("gw:5432");
    }

    @Test
    void anEngineWhoseDatabaseCannotBeReachedWhileRunning_isA503() {
        when(documents.execute(eq(DOCUMENT_PROJECT), anyString(), anyMap(), any())).thenReturn(Map.of("data", Map.of(),
                "errors", List.of(Map.of("message", "Project unavailable", "extensions", Map.of("code", "project_unavailable")))));

        HttpResponse<Object> answer = post(DOCUMENT_PROJECT, DOCUMENT_PROJECT);

        assertThat(answer.code()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("project_unavailable");
    }
}
