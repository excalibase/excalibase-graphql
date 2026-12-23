package io.github.excalibase.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.rest.controller.RestApiController;
import io.github.excalibase.schema.SchemaProvider;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.spi.DocumentRestGateway;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REST on an engine that serves SQL and document projects side by side: a document project's calls go to the document
 * gateway and a SQL project's to SQL, never the other way, for exactly the project the filter checked; a call the
 * filter did not check is refused and runs nothing.
 */
class RestApiControllerRoutingTest {

    private static final String DOCUMENT_PROJECT = "proj_docs";
    private static final String SQL_PROJECT = "proj_sql";
    private static final String ORDERS = "orders";

    private final SchemaProvider schemaProvider = mock(SchemaProvider.class);
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final DocumentRestGateway documents = mock(DocumentRestGateway.class);
    private RestApiController controller;

    @BeforeEach
    void setUp() {
        when(documents.serves(DOCUMENT_PROJECT)).thenReturn(true);
        when(documents.serves(SQL_PROJECT)).thenReturn(false);
        when(documents.handle(eq(DOCUMENT_PROJECT), any(), any())).thenReturn(new DocumentRestResponse(200, List.of()));
        when(documents.openApi(eq(DOCUMENT_PROJECT), any())).thenReturn(new DocumentRestResponse(200, Map.of()));
        when(schemaProvider.resolveDefaultSchema(any())).thenThrow(new IllegalStateException("the SQL path was taken"));
        when(schemaProvider.resolveSchemaInfo(any())).thenThrow(new IllegalStateException("the SQL path was taken"));
        controller = new RestApiController(schemaProvider, jdbc, transactions, new ObjectMapper(), 30, false, false);
        controller.serveDocuments(documents);
    }

    private static MutableHttpRequest<Object> get(String pathProject, String checkedProject) {
        MutableHttpRequest<Object> request = HttpRequest.GET("/" + pathProject + "/api/v1/orders");
        request.setAttribute(SecurityConstants.PRINCIPAL_ATTR, new Principal("user", false, null, Map.of()));
        if (checkedProject != null) {
            request.setAttribute(SecurityConstants.PROJECT_ATTR, checkedProject);
        }
        return request;
    }

    private HttpResponse<Object> list(MutableHttpRequest<Object> request) {
        return controller.list(ORDERS, null, null, null, null, null, null, null, null, request);
    }

    @Test
    void aDocumentProject_isAnsweredByTheGateway_forExactlyTheCheckedProject() {
        HttpResponse<Object> answer = list(get(DOCUMENT_PROJECT, DOCUMENT_PROJECT));

        assertThat(answer.code()).isEqualTo(200);
        verify(documents).handle(eq(DOCUMENT_PROJECT), any(DocumentRestRequest.class), any());
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void aRefusalAShortWaitMayCure_carriesRetryAfter() {
        when(documents.handle(eq(DOCUMENT_PROJECT), any(), any())).thenReturn(new DocumentRestResponse(503, Map.of(), 5));

        HttpResponse<Object> answer = list(get(DOCUMENT_PROJECT, DOCUMENT_PROJECT));

        assertThat(answer.getHeaders().get("Retry-After")).isEqualTo("5");
    }

    @Test
    void theCheckedProject_isTheOneServed_evenWhenThePathSaysAnother() {
        list(get(SQL_PROJECT, DOCUMENT_PROJECT));

        verify(documents).handle(eq(DOCUMENT_PROJECT), any(DocumentRestRequest.class), any());
        verify(documents, never()).serves(SQL_PROJECT);
    }

    @Test
    void aSqlProject_takesTheSqlPath_andNeverReachesTheGateway() {
        MutableHttpRequest<Object> request = get(SQL_PROJECT, SQL_PROJECT);

        assertThatThrownBy(() -> list(request)).hasMessageContaining("the SQL path was taken");

        verify(documents, never()).handle(anyString(), any(), any());
    }

    @Test
    void everyVerbOfASqlProject_staysOnSql() {
        Map<String, Object> body = Map.of("total", 1);

        MutableHttpRequest<Object> create = get(SQL_PROJECT, SQL_PROJECT);
        MutableHttpRequest<Object> update = get(SQL_PROJECT, SQL_PROJECT);
        MutableHttpRequest<Object> delete = get(SQL_PROJECT, SQL_PROJECT);

        assertThatThrownBy(() -> controller.create(ORDERS, body, null, null, null, create))
                .hasMessageContaining("the SQL path was taken");
        assertThatThrownBy(() -> controller.update(ORDERS, body, null, null, update))
                .hasMessageContaining("the SQL path was taken");
        assertThatThrownBy(() -> controller.delete(ORDERS, null, null, delete))
                .hasMessageContaining("the SQL path was taken");
        verify(documents, never()).handle(anyString(), any(), any());
    }

    @Test
    void aCallTheFilterDidNotCheck_isRefused404_andRunsNothing() {
        HttpResponse<Object> answer = list(get(DOCUMENT_PROJECT, null));

        assertThat(answer.code()).isEqualTo(404);
        verify(documents, never()).handle(anyString(), any(), any());
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void theOpenApiOfADocumentProject_comesFromTheGateway_andOfAnUncheckedCallIs404() {
        MutableHttpRequest<Object> checked = get(DOCUMENT_PROJECT, DOCUMENT_PROJECT);
        checked.getHeaders().add("Accept", "application/openapi+json");
        MutableHttpRequest<Object> unchecked = get(DOCUMENT_PROJECT, null);
        unchecked.getHeaders().add("Accept", "application/openapi+json");

        assertThat(controller.openapi(checked).code()).isEqualTo(200);
        assertThat(controller.openapi(unchecked).code()).isEqualTo(404);
        verify(documents).openApi(eq(DOCUMENT_PROJECT), any());
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }
}
