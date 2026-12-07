package io.github.excalibase.admin;

import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.http.AdminPortFilter;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.rest.controller.RestApiController;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.Principal;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Introspected;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Error;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Patch;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.annotation.RequestBean;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;

import org.springframework.dao.DataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The API explorer's REST endpoint, on the admin port only. It reaches {@link RestApiController}, the controller a
 * public REST request reaches, as {@code service} or read-only as a role the permission document names; who the
 * caller is comes from {@link AdminCaller}, on the server, from the view-as role and user headers this port alone
 * reads. Every method but GET is refused while viewing as a role. The path holds only this engine's project: nothing is forwarded to another address.
 */
@Controller(value = "/_admin/v1/data/{projectId}/rest", port = "${excalibase.admin.port:10001}")
@Requires(property = "excalibase.console.enabled", pattern = AdminSettings.ON_PATTERN)
@ExecuteOn(TaskExecutors.BLOCKING)
@Produces({MediaType.APPLICATION_JSON, "text/csv", "application/vnd.pgrst.object+json", "application/openapi+json", MediaType.ALL})
public class AdminRestController {

    private static final String PREFER = "Prefer";
    private static final String CONTENT_PROFILE = "Content-Profile";
    private static final String ACCEPT_PROFILE = "Accept-Profile";

    /** The query values and headers of a read, as the REST controller takes them. */
    @Introspected
    public record ReadParams(@QueryValue @Nullable String select, @QueryValue @Nullable String order,
                             @QueryValue @Nullable String limit, @QueryValue @Nullable String offset,
                             @QueryValue @Nullable Integer first, @QueryValue @Nullable String after,
                             @Header(PREFER) @Nullable String prefer,
                             @Header(ACCEPT_PROFILE) @Nullable String acceptProfile) {
    }

    /** The headers and the conflict column list of an insert. */
    @Introspected
    public record WriteParams(@Header(PREFER) @Nullable String prefer, @Header(CONTENT_PROFILE) @Nullable String profile,
                              @QueryValue("on_conflict") @Nullable String onConflict) {
    }

    private final RestApiController rest;
    private final AdminCaller caller;

    public AdminRestController(RestApiController rest, AdminCaller caller) {
        this.rest = rest;
        this.caller = caller;
    }

    @Get
    public HttpResponse<Object> openapi(@PathVariable String projectId,
                                        @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                        HttpRequest<?> request) {
        return serve(projectId, viewAs, request, null, () -> rest.openapi(request));
    }

    @Get("/{table}")
    public HttpResponse<Object> list(@PathVariable String projectId, @PathVariable String table,
                                     @RequestBean ReadParams params,
                                     @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                     HttpRequest<?> request) {
        return serve(projectId, viewAs, request, null, () -> rest.list(table, params.select(), params.order(),
                params.limit(), params.offset(), params.first(), params.after(), params.prefer(), params.acceptProfile(), request));
    }

    @Post("/{table}")
    public HttpResponse<Object> create(@PathVariable String projectId, @PathVariable String table, @Body Object body,
                                       @RequestBean WriteParams params,
                                       @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                       HttpRequest<?> request) {
        return serve(projectId, viewAs, request, "POST " + table,
                () -> rest.create(table, body, params.prefer(), params.profile(), params.onConflict(), request));
    }

    @Patch("/{table}")
    public HttpResponse<Object> update(@PathVariable String projectId, @PathVariable String table,
                                       @Body Map<String, Object> body, @Header(PREFER) @Nullable String prefer,
                                       @Header(CONTENT_PROFILE) @Nullable String profile,
                                       @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                       HttpRequest<?> request) {
        return serve(projectId, viewAs, request, "PATCH " + table, () -> rest.update(table, body, prefer, profile, request));
    }

    @Put("/{table}")
    public HttpResponse<Object> replace(@PathVariable String projectId, @PathVariable String table,
                                        @Body Map<String, Object> body, @Header(PREFER) @Nullable String prefer,
                                        @Header(CONTENT_PROFILE) @Nullable String profile,
                                        @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                        HttpRequest<?> request) {
        return serve(projectId, viewAs, request, "PUT " + table, () -> rest.replace(table, body, prefer, profile, request));
    }

    @Delete("/{table}")
    public HttpResponse<Object> delete(@PathVariable String projectId, @PathVariable String table,
                                       @Header(PREFER) @Nullable String prefer,
                                       @Header(CONTENT_PROFILE) @Nullable String profile,
                                       @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                       HttpRequest<?> request) {
        return serve(projectId, viewAs, request, "DELETE " + table, () -> rest.delete(table, prefer, profile, request));
    }

    @Get("/rpc/{function}")
    public HttpResponse<Object> rpcGet(@PathVariable String projectId, @PathVariable String function,
                                       @Header(ACCEPT_PROFILE) @Nullable String profile,
                                       @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                       HttpRequest<?> request) {
        return serve(projectId, viewAs, request, null, () -> rest.rpcGet(function, profile, request));
    }

    @Post("/rpc/{function}")
    public HttpResponse<Object> rpcPost(@PathVariable String projectId, @PathVariable String function,
                                        @Body @Nullable Map<String, Object> body,
                                        @Header(CONTENT_PROFILE) @Nullable String profile,
                                        @Header(AdminDataController.VIEW_AS_HEADER) @Nullable String viewAs,
                                        HttpRequest<?> request) {
        return serve(projectId, viewAs, request, "POST rpc/" + function, () -> rest.rpcPost(function, body, profile, request));
    }

    /**
     * Runs one request as the caller the server picks. {@code write} names an operation that changes data (null for a
     * read): it is refused under a role, and audited, without its values, under service.
     */
    private HttpResponse<Object> serve(String projectId, String viewAs, HttpRequest<?> request, String write,
                                       Supplier<HttpResponse<Object>> run) {
        HttpResponse<Object> refusal = caller.refuseUnknown(projectId);
        if (refusal != null) {
            return refusal;
        }
        Principal principal;
        try {
            principal = caller.principalFor(projectId, viewAs,
                    request.getHeaders().get(AdminCaller.VIEW_AS_USER_HEADER), null);
        } catch (AdminCaller.ViewAsRefused refused) {
            return refused.response();
        } catch (PermissionsUnavailableException _) {
            return AdminCaller.permissionsUnavailable();
        }
        if (write == null) {
            return caller.servedAs(projectId, principal, request, run);
        }
        String address = AdminPortFilter.peer(request);
        List<String> fields = List.of(write);
        String user = AdminCaller.userOf(principal);
        if (!principal.bypass()) {
            AdminDataAudit.refused(address, projectId, principal.role(), user, fields);
            return AdminCaller.viewAsReadOnly();
        }
        AdminDataAudit.write(address, projectId, principal.role(), user, fields);
        HttpResponse<Object> answer = caller.servedAs(projectId, principal, request, run);
        AdminDataAudit.outcome(address, projectId, principal.role(), user, fields,
                answer.getStatus().getCode() < HttpStatus.BAD_REQUEST.getCode());
        return answer;
    }

    /** The REST controller's own answers to the failures it names, so the explorer shows what a public caller would get. */
    @Error(exception = PermissionEvaluationException.class)
    public HttpResponse<Object> permissionEvaluationFailed(PermissionEvaluationException e) {
        return rest.permissionEvaluationFailed(e);
    }

    @Error(exception = DataErrorException.class)
    public HttpResponse<Object> dataError(DataErrorException e) {
        return rest.dataError(e);
    }

    @Error(exception = CannotCreateTransactionException.class)
    public HttpResponse<Object> databaseUnreachable(CannotCreateTransactionException e) {
        return rest.databaseUnreachable(e);
    }

    @Error(exception = TransactionSystemException.class)
    public HttpResponse<Object> transactionFailed(TransactionSystemException e) {
        return rest.transactionFailed(e);
    }

    @Error(exception = DataAccessException.class)
    public HttpResponse<Object> dataAccessFailed(DataAccessException e) {
        return rest.dataAccessFailed(e);
    }

    @Error(exception = SurfaceNotServedException.class)
    public HttpResponse<Object> surfaceNotServed(SurfaceNotServedException e) {
        return rest.surfaceNotServed(e);
    }

    @Error(exception = IllegalArgumentException.class)
    public HttpResponse<Object> badRequest(IllegalArgumentException e) {
        return rest.badRequest(e);
    }
}
