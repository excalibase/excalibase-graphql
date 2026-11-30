package io.github.excalibase.admin;

import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.RequestGuard;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.FilterErrors;
import io.github.excalibase.security.JwtClaims;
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

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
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
    /** Names the user id a rule's {@code $user} stands for in a view as a role; never taken from a token or a session header. */
    static final String VIEW_AS_USER_HEADER = "X-Excalibase-View-As-User";
    private static final Pattern USER_ID = Pattern.compile("^[^\\p{Cntrl}]{1,128}$");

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

    Principal principalFor(String projectId, String viewAs) {
        return principalFor(projectId, viewAs, null, null);
    }

    /**
     * {@code service} by default; otherwise a role of the server's own list (or of the draft, when one is run), and only
     * while permissions are enforced. The user id, when given, is the one a rule's {@code $user} stands for.
     */
    Principal principalFor(String projectId, String viewAs, String userId, PermissionSet draft) {
        if (viewAs == null || Principal.SERVICE.equals(viewAs)) {
            return new Principal(Principal.SERVICE, true, null, Map.of());
        }
        if (!jwt.enabled()) {
            throw new ViewAsRefused(HttpStatus.CONFLICT, "Viewing as a role needs permissions enforced", "view_as_unavailable");
        }
        Set<String> allowed = draft == null ? accessPlans.viewableRoles(projectId) : draftRoles(draft);
        if (!allowed.contains(viewAs)) {
            throw new ViewAsRefused(HttpStatus.FORBIDDEN, "Not a role of this project", "role_not_allowed");
        }
        return new Principal(viewAs, false, claimsFor(projectId, viewAs, userId), Map.of());
    }

    private static Set<String> draftRoles(PermissionSet draft) {
        Set<String> roles = new HashSet<>(Set.of(Principal.ANON));
        draft.tables().forEach(rule -> roles.add(rule.role()));
        draft.functionPermissions().forEach(grant -> roles.add(grant.role()));
        roles.remove(Principal.SERVICE);
        return roles;
    }

    private static JwtClaims claimsFor(String projectId, String role, String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        if (!USER_ID.matcher(userId).matches()) {
            throw new ViewAsRefused(HttpStatus.BAD_REQUEST, "Not a user id", "invalid_user_id");
        }
        return new JwtClaims(userId, projectId, null, null, null, role, null, "authenticated", 0L, Map.of("userId", userId));
    }

    /** What the authentication filter does for a public request: the role's plan and guards, on the request's context. */
    HttpResponse<Object> servedAs(String projectId, Principal principal, HttpRequest<?> request,
                                  Supplier<HttpResponse<Object>> run) {
        return servedAs(projectId, principal, request, null, run);
    }

    /** As above, on the engine built from {@code draft} for this request alone, or the served one when it is null. */
    HttpResponse<Object> servedAs(String projectId, Principal principal, HttpRequest<?> request, PermissionSet draft,
                                  Supplier<HttpResponse<Object>> run) {
        request.getAttributes().put(SecurityConstants.PRINCIPAL_ATTR, principal);
        TenantContext.setTenantId(projectId);
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.getOrEmpty());
        try {
            AccessPlan plan = draft == null ? accessPlans.planFor(principal, context)
                    : accessPlans.planForDraft(principal, draft, context);
            Map<String, String> session = principal.sessionVariables(projectId);
            RequestGuard guard = plan != null && !plan.allAccess() ? plan.guard(session) : null;
            context.add(new RequestContextElement(projectId, null, null, null, guard, guard, session));
        } catch (PermissionsUnavailableException _) {
            return permissionsUnavailable();
        } catch (UnknownProjectException _) {
            return projectNotFound();
        } catch (ProjectPausedException _) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, "Project paused", "project_paused");
        } catch (SurfaceNotServedException _) {
            return refusal(HttpStatus.CONFLICT, "Testing a draft is not available for this database", "draft_unavailable");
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
