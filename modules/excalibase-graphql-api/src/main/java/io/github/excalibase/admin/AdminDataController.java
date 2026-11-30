package io.github.excalibase.admin;

import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.RequestGuard;
import io.github.excalibase.controller.GraphqlController;
import io.github.excalibase.http.AdminPortFilter;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.security.FilterErrors;
import io.github.excalibase.security.KnownProjects;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.RequestContextElement;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The data browser's endpoint, on the admin port only. The caller holds the admin secret (checked by
 * {@code AdminPortFilter}) and is served as {@code service}, or read-only as a role the permission document names.
 * The Principal is made here, on the server, from that list: no claim, role header or token a client sends is used.
 * The request then runs through {@link GraphqlController}, the same path a public request takes, so the role's
 * permissions apply exactly as they would to that role's own caller.
 */
@Controller(value = "/_admin/v1/data", port = "${excalibase.admin.port:10001}")
@Requires(property = "excalibase.console.enabled", pattern = AdminSettings.ON_PATTERN)
@ExecuteOn(TaskExecutors.BLOCKING)
@Produces(MediaType.APPLICATION_JSON)
public class AdminDataController {

    /** Names the role to view as; absent means {@code service}. */
    public static final String VIEW_AS_HEADER = "X-Excalibase-View-As";

    private static final String QUERY_KEY = "query";

    private final GraphqlController graphql;
    private final AccessPlans accessPlans;
    private final KnownProjects knownProjects;
    private final ParsedQueries parsedQueries;
    private final JwtEnabledSetting jwt;
    private final PermissionProvider permissions;

    public AdminDataController(GraphqlController graphql, AccessPlans accessPlans, KnownProjects knownProjects,
                               ParsedQueries parsedQueries, JwtEnabledSetting jwt,
                               @Nullable PermissionProvider permissions) {
        this.graphql = graphql;
        this.accessPlans = accessPlans;
        this.knownProjects = knownProjects;
        this.parsedQueries = parsedQueries;
        this.jwt = jwt;
        this.permissions = permissions;
    }

    /** The roles a viewer may pick, from the permission document. */
    @Get("/{projectId}/roles")
    public HttpResponse<?> roles(@PathVariable String projectId) {
        HttpResponse<?> refusal = refuseUnknown(projectId);
        if (refusal != null) {
            return refusal;
        }
        try {
            return HttpResponse.ok(Map.of("roles", AdminDataRoles.viewable(permissions, projectId).stream()
                    .map(role -> Map.of("name", role)).toList()));
        } catch (PermissionsUnavailableException _) {
            return permissionsUnavailable();
        }
    }

    @Post("/{projectId}/graphql")
    public HttpResponse<?> run(@PathVariable String projectId, @Body Map<String, Object> body,
                               @Header(VIEW_AS_HEADER) @Nullable String viewAs, HttpRequest<?> request) {
        HttpResponse<?> refusal = refuseUnknown(projectId);
        if (refusal != null) {
            return refusal;
        }
        String address = AdminPortFilter.peer(request);
        Principal principal;
        try {
            principal = principalFor(projectId, viewAs);
        } catch (ViewAsRefused refused) {
            return FilterErrors.write(refused.status, refused.getMessage(), refused.code);
        } catch (PermissionsUnavailableException _) {
            return permissionsUnavailable();
        }
        List<String> writes = writtenFields(body);
        if (!writes.isEmpty() && !principal.bypass()) {
            AdminDataAudit.refused(address, projectId, principal.role(), writes);
            return FilterErrors.write(HttpStatus.FORBIDDEN, "Viewing as a role is read-only", "view_as_read_only");
        }
        if (!writes.isEmpty()) {
            AdminDataAudit.write(address, projectId, principal.role(), writes);
        }
        request.getAttributes().put(SecurityConstants.PRINCIPAL_ATTR, principal);
        return servedAs(projectId, principal, body, request);
    }

    private static HttpResponse<?> permissionsUnavailable() {
        return FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Permissions unavailable",
                PermissionsUnavailableException.CODE);
    }

    private static HttpResponse<?> projectNotFound() {
        return FilterErrors.write(HttpStatus.NOT_FOUND, "Project not found", "project_not_found");
    }

    private HttpResponse<?> refuseUnknown(String projectId) {
        try {
            knownProjects.require(projectId);
            return null;
        } catch (UnknownProjectException _) {
            return projectNotFound();
        }
    }

    /** {@code service} by default; otherwise a role of the server's own list, and only while permissions are enforced. */
    private Principal principalFor(String projectId, String viewAs) {
        if (viewAs == null || Principal.SERVICE.equals(viewAs)) {
            return new Principal(Principal.SERVICE, true, null, Map.of());
        }
        if (!jwt.enabled()) {
            throw new ViewAsRefused(HttpStatus.CONFLICT, "Viewing as a role needs permissions enforced", "view_as_unavailable");
        }
        Set<String> allowed = AdminDataRoles.viewable(permissions, projectId);
        if (!allowed.contains(viewAs)) {
            throw new ViewAsRefused(HttpStatus.FORBIDDEN, "Not a role of this project", "role_not_allowed");
        }
        return new Principal(viewAs, false, null, Map.of());
    }

    /** The root fields of every mutation in the request; empty for a read, or for a query that does not parse. */
    private List<String> writtenFields(Map<String, Object> body) {
        if (!(body.get(QUERY_KEY) instanceof String query) || query.isBlank()) {
            return List.of();
        }
        Document document;
        try {
            document = parsedQueries.parse(query);
        } catch (RuntimeException _) {
            return List.of();
        }
        if (!GraphqlController.isMutation(document)) {
            return List.of();
        }
        return document.getDefinitionsOfType(OperationDefinition.class).stream()
                .filter(operation -> operation.getOperation() == OperationDefinition.Operation.MUTATION)
                .flatMap(operation -> operation.getSelectionSet().getSelections().stream())
                .map(selection -> selection instanceof Field field ? field.getName() : "fragment")
                .toList();
    }

    /** What the authentication filter does for a public request: the role's plan and guards, on the request's context. */
    private HttpResponse<?> servedAs(String projectId, Principal principal, Map<String, Object> body,
                                     HttpRequest<?> request) {
        TenantContext.setTenantId(projectId);
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.getOrEmpty());
        try {
            AccessPlan plan = accessPlans.planFor(principal, context);
            Map<String, String> session = principal.sessionVariables(projectId);
            RequestGuard guard = plan != null && !plan.allAccess() ? plan.guard(session) : null;
            context.add(new RequestContextElement(projectId, null, null, null, guard, guard, session));
        } catch (PermissionsUnavailableException _) {
            return permissionsUnavailable();
        } catch (UnknownProjectException _) {
            return projectNotFound();
        } catch (ProjectPausedException _) {
            return FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project paused", "project_paused");
        } catch (VaultCredentialException | SchemaUnavailableException _) {
            return FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable", "project_unavailable");
        } finally {
            TenantContext.clear();
        }
        try (PropagatedContext.Scope ignored = context.getContext().propagate()) {
            return graphql.graphql(projectId, body, request);
        }
    }

    private static final class ViewAsRefused extends RuntimeException {
        private final transient HttpStatus status;
        private final String code;

        ViewAsRefused(HttpStatus status, String message, String code) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
