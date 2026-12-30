package io.github.excalibase.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.document.CountingProvider;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.rest.controller.RestApiController;
import io.github.excalibase.schema.SchemaProvider;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** REST for a document database goes to its engine, for every role, and never to the SQL path. */
class RestApiControllerDocumentTest {

    private static final String PROJECT = "p1";
    private static final String PATH = "/p1/api/v1/orders";
    private static final String ORDERS = "orders";
    private static final String ONE_DOCUMENT = "?id=eq.1";

    private final SchemaProvider schemaProvider = mock(SchemaProvider.class);
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private PermissionSet served;
    private DocumentEngines engines;
    private RestApiController controller;

    @BeforeEach
    void setUp() throws IOException {
        Path collections = Files.createTempFile("collections", ".yaml");
        Files.writeString(collections, "collections:\n  - name: orders\n    fields:\n      owner: string\n");
        served = new PermissionSet(PROJECT, 1, List.of(new TablePermissions("app.orders", "user",
                Optional.of(new SelectPermission(BoolExp.TRUE, ColumnSet.ALL, null, false)),
                Optional.empty(), Optional.empty(), Optional.empty())), List.of(), List.of());
        PermissionProvider permissions = new PermissionProvider() {
            @Override public PermissionSet permissionsFor(String projectId) {
                if (served == null) {
                    throw new PermissionsUnavailableException("nothing loaded");
                }
                return served;
            }
            @Override public void evict(String projectId) { /* nothing is cached */ }
        };
        engines = new DocumentEngines(CountingProvider.TYPE, "", "app", collections.toString(), 1000, 30, PROJECT, permissions, "");
        controller = new RestApiController(schemaProvider, jdbc, transactions, new ObjectMapper(), 30, false, false);
        controller.serveDocuments(engines);
        CountingProvider.LAST_REST.set(null);
    }

    @AfterEach
    void tearDown() {
        engines.close();
    }

    private static Principal user() {
        return new Principal("user", false, null, Map.of());
    }

    /** As the filters leave it: the principal, and the path's project once checked. */
    private static MutableHttpRequest<Object> as(MutableHttpRequest<Object> request, Principal principal) {
        request.setAttribute(SecurityConstants.PRINCIPAL_ATTR, principal);
        request.setAttribute(SecurityConstants.PROJECT_ATTR, request.getPath().split("/")[1]);
        return request;
    }

    private HttpResponse<Object> list(String path, Principal principal) {
        MutableHttpRequest<Object> request = as(HttpRequest.GET(path.replaceAll("\\?.*", "")), principal);
        if (path.contains("?")) {
            for (String pair : path.substring(path.indexOf('?') + 1).split("&")) {
                request.getParameters().add(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1));
            }
        }
        return controller.list(ORDERS, null, null, null, null, null, null, null, request);
    }

    @Test
    void aRoleIsAnsweredByTheDocumentEngineNeverBySql() {
        HttpResponse<Object> answer = list(PATH + "?total=gt.5&select=id", user());

        assertThat(answer.code()).isEqualTo(200);
        assertThat(CountingProvider.LAST_REST.get().method()).isEqualTo(Method.GET);
        assertThat(CountingProvider.LAST_REST.get().collection()).isEqualTo(ORDERS);
        assertThat(CountingProvider.LAST_REST.get().params()).containsEntry("total", List.of("gt.5")).containsEntry("select", List.of("id"));
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void theServiceRoleReachesTheDocumentEngineAsABypass() {
        list(PATH, new Principal(Principal.SERVICE, true, null, Map.of()));

        assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isTrue();
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void aRoleThatIsNotTheServiceRoleNeverBypasses() {
        list(PATH, user());

        assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isFalse();
        assertThat(CountingProvider.LAST_CALLER.get().roles()).containsExactly("user");
    }

    @Test
    void aCallWithNoPrincipalRunsAsAnonymousNeverAsAnotherRole() {
        list(PATH, null);

        assertThat(CountingProvider.LAST_CALLER.get().roles()).containsExactly(Principal.ANON);
        assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isFalse();
    }

    @Test
    void aPathProjectThatIsNotThisDeploymentsIsAnswered404AndRunsNothing() {
        HttpResponse<Object> answer = controller.list(ORDERS, null, null, null, null, null, null, null,
                as(HttpRequest.GET("/other/api/v1/orders"), user()));

        assertThat(answer.code()).isEqualTo(404);
        assertThat(CountingProvider.LAST_REST.get()).isNull();
    }

    @Test
    void permissionsThatCannotBeReadAreRefusedAs503() {
        served = null;

        HttpResponse<Object> answer = list(PATH, user());

        assertThat(answer.code()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("permissions_unavailable");
    }

    @Test
    void everyWriteVerbReachesTheEngineWithItsBodyAndTheRepresentationPreference() {
        Map<String, Object> body = Map.of("total", 1);

        controller.create(ORDERS, body, null, null,
                as(HttpRequest.<Object>POST(PATH, "").header("Prefer", "return=representation"), user()));
        assertThat(CountingProvider.LAST_REST.get().method()).isEqualTo(Method.POST);
        assertThat(CountingProvider.LAST_REST.get().body()).isEqualTo(body);
        assertThat(CountingProvider.LAST_REST.get().representation()).isTrue();

        controller.update(ORDERS, body, null, as(HttpRequest.PATCH(PATH + ONE_DOCUMENT, ""), user()));
        assertThat(CountingProvider.LAST_REST.get().method()).isEqualTo(Method.PATCH);
        assertThat(CountingProvider.LAST_REST.get().representation()).isFalse();

        controller.replace(ORDERS, body, null, as(HttpRequest.PUT(PATH + ONE_DOCUMENT, ""), user()));
        assertThat(CountingProvider.LAST_REST.get().method()).isEqualTo(Method.PATCH);

        controller.delete(ORDERS, null,
                as(HttpRequest.DELETE(PATH + ONE_DOCUMENT).header("Prefer", "return=representation"), user()));
        assertThat(CountingProvider.LAST_REST.get().method()).isEqualTo(Method.DELETE);
        assertThat(CountingProvider.LAST_REST.get().representation()).isTrue();
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void theOpenApiIsAnsweredByTheDocumentEngineAsTheCallerNeverFromSql() {
        HttpResponse<Object> answer = controller.openapi(as(HttpRequest.GET("/p1/api/v1"), user()));

        assertThat(answer.code()).isEqualTo(200);
        assertThat(String.valueOf(answer.body())).contains("3.0.3");
        assertThat(answer.getContentType().map(Object::toString)).contains("application/openapi+json");
        assertThat(CountingProvider.LAST_CALLER.get().roles()).containsExactly("user");
        assertThat(CountingProvider.LAST_CALLER.get().bypassesPermissions()).isFalse();
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }

    @Test
    void theOpenApiOfAnotherProjectIs404AndOfUnreadablePermissionsIs503() {
        HttpResponse<Object> other = controller.openapi(as(HttpRequest.GET("/other/api/v1"), user()));
        served = null;
        HttpResponse<Object> unavailable = controller.openapi(as(HttpRequest.GET("/p1/api/v1"), user()));

        assertThat(other.code()).isEqualTo(404);
        assertThat(unavailable.code()).isEqualTo(503);
        verifyNoInteractions(schemaProvider, jdbc, transactions);
    }
}
