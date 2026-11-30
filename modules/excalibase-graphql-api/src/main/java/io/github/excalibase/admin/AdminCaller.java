package io.github.excalibase.admin;

import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.RequestGuard;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.TenantContext;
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
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import jakarta.inject.Singleton;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Who an admin-port data request runs as, made on the server alone: {@code service}, or a role the permission document
 * names. Nothing a client sends (a claim, a role header, a token) is read. The request then runs in the same context a
 * public request of that role gets, so the role's plan and guards apply exactly as they would to its own caller.
 */
@Singleton
final class AdminCaller {

    private final AccessPlans accessPlans;
    private final KnownProjects knownProjects;
    private final JwtEnabledSetting jwt;

    AdminCaller(AccessPlans accessPlans, KnownProjects knownProjects, JwtEnabledSetting jwt) {
        this.accessPlans = accessPlans;
        this.knownProjects = knownProjects;
        this.jwt = jwt;
    }

    /** The refusal for a project this engine does not know, or null when it does. */
    HttpResponse<Object> refuseUnknown(String projectId) {
        try {
            knownProjects.require(projectId);
            return null;
        } catch (UnknownProjectException _) {
            return projectNotFound();
        }
    }

    /** {@code service} by default; otherwise a role of the server's own list, and only while permissions are enforced. */
    Principal principalFor(String projectId, String viewAs) {
        if (viewAs == null || Principal.SERVICE.equals(viewAs)) {
            return new Principal(Principal.SERVICE, true, null, Map.of());
        }
        if (!jwt.enabled()) {
            throw new ViewAsRefused(HttpStatus.CONFLICT, "Viewing as a role needs permissions enforced", "view_as_unavailable");
        }
        Set<String> allowed = accessPlans.viewableRoles(projectId);
        if (!allowed.contains(viewAs)) {
            throw new ViewAsRefused(HttpStatus.FORBIDDEN, "Not a role of this project", "role_not_allowed");
        }
        return new Principal(viewAs, false, null, Map.of());
    }

    /** What the authentication filter does for a public request: the role's plan and guards, on the request's context. */
    HttpResponse<Object> servedAs(String projectId, Principal principal, HttpRequest<?> request,
                                  Supplier<HttpResponse<Object>> run) {
        request.getAttributes().put(SecurityConstants.PRINCIPAL_ATTR, principal);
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
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, "Project paused", "project_paused");
        } catch (VaultCredentialException | SchemaUnavailableException _) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable", "project_unavailable");
        } finally {
            TenantContext.clear();
        }
        try (var _ = context.getContext().propagate()) {
            return run.get();
        }
    }

    static HttpResponse<Object> refusal(HttpStatus status, String message, String code) {
        HttpResponse<String> error = FilterErrors.write(status, message, code);
        return HttpResponse.<Object>status(status).contentType(error.getContentType().orElse(MediaType.APPLICATION_JSON_TYPE))
                .body(error.body());
    }

    static HttpResponse<Object> permissionsUnavailable() {
        return refusal(HttpStatus.SERVICE_UNAVAILABLE, "Permissions unavailable", PermissionsUnavailableException.CODE);
    }

    static HttpResponse<Object> viewAsReadOnly() {
        return refusal(HttpStatus.FORBIDDEN, "Viewing as a role is read-only", "view_as_read_only");
    }

    private static HttpResponse<Object> projectNotFound() {
        return refusal(HttpStatus.NOT_FOUND, "Project not found", "project_not_found");
    }

    /** A view-as the server will not serve, with the status and code the page shows. */
    static final class ViewAsRefused extends RuntimeException {
        private final transient HttpStatus status;
        private final String code;

        ViewAsRefused(HttpStatus status, String message, String code) {
            super(message);
            this.status = status;
            this.code = code;
        }

        HttpResponse<Object> response() {
            return refusal(status, getMessage(), code);
        }
    }
}
