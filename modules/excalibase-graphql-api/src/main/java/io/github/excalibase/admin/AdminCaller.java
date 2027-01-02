package io.github.excalibase.admin;

import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.RequestGuard;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.DatabaseIdLookupException;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.FilterErrors;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.KnownProjects;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectLookupThrottledException;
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
    private final DatabaseIds databaseIds;
    /** Names the user id a rule's {@code $user} stands for in a view as a role; never taken from a token or a session header. */
    static final String VIEW_AS_USER_HEADER = "X-Excalibase-View-As-User";
    private static final Pattern USER_ID = Pattern.compile("^(?![\\s\\p{Z}])[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]{1,128}(?<![\\s\\p{Z}])$");

    AdminCaller(AccessPlans accessPlans, KnownProjects knownProjects, JwtEnabledSetting jwt, DatabaseIds databaseIds) {
        this.accessPlans = accessPlans;
        this.knownProjects = knownProjects;
        this.jwt = jwt;
        this.databaseIds = databaseIds;
    }

    /** The refusal for a project this engine does not know, or null when it does. */
    HttpResponse<Object> refuseUnknown(String projectId) {
        try {
            // The admin port is addressed by internal keys: a db- id that is another key's alias is not one.
            if (!projectId.equals(databaseIds.keyOf(projectId, null))) {
                return projectNotFound();
            }
            knownProjects.require(projectId);
            return null;
        } catch (UnknownProjectException _) {
            return projectNotFound();
        } catch (ProjectLookupThrottledException _) {
            return refusal(HttpStatus.TOO_MANY_REQUESTS, "Too many project lookups", "project_lookup_throttled");
        } catch (DatabaseIdLookupException _) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable", "project_unavailable");
        }
    }

    Principal principalFor(String projectId, String viewAs) {
        return principalFor(projectId, viewAs, null, null);
    }

    /**
     * {@code service} by default; otherwise a role of the server's own list (or of the draft, when one is run), and only
     * while permissions are enforced. The user id, when given, is the one a rule's {@code $user} stands for.
     */
    Principal principalFor(String projectId, String viewAs, String userId, DocumentValidation.Draft draft) {
        if (viewAs == null || Principal.SERVICE.equals(viewAs)) {
            if (userId != null && !userId.isBlank()) {
                throw new ViewAsRefused(HttpStatus.BAD_REQUEST, "A user id goes with a role", "view_as_user_needs_role");
            }
            return new Principal(Principal.SERVICE, true, null, Map.of());
        }
        if (!jwt.enabled()) {
            throw new ViewAsRefused(HttpStatus.CONFLICT, "Viewing as a role needs permissions enforced", "view_as_unavailable");
        }
        Set<String> allowed = draft == null ? accessPlans.viewableRoles(projectId) : draft.roles();
        if (!allowed.contains(viewAs)) {
            throw new ViewAsRefused(HttpStatus.FORBIDDEN, "Not a role of this project", "role_not_allowed");
        }
        return new Principal(viewAs, false, claimsFor(projectId, viewAs, userId), Map.of());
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

    /** The user id a view as a role runs with, for the audit trail; null as service or without one. */
    static String userOf(Principal principal) {
        return principal.claims() == null ? null : principal.claims().userId();
    }

    /** What the authentication filter does for a public request: the role's plan and guards, on the request's context. */
    HttpResponse<Object> servedAs(String projectId, Principal principal, HttpRequest<?> request,
                                  Supplier<HttpResponse<Object>> run) {
        return servedAs(projectId, principal, request, null, run);
    }

    /** As above, on the engine built from {@code draft} for this request alone, or the served one when it is null. */
    HttpResponse<Object> servedAs(String projectId, Principal principal, HttpRequest<?> request, DocumentValidation.Draft draft,
                                  Supplier<HttpResponse<Object>> run) {
        request.getAttributes().put(SecurityConstants.PRINCIPAL_ATTR, principal);
        request.getAttributes().put(SecurityConstants.PROJECT_ATTR, projectId);
        TenantContext.setTenantId(projectId);
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.getOrEmpty());
        try {
            AccessPlan plan = draft == null ? accessPlans.planFor(principal, context)
                    : accessPlans.planForDraft(principal, draft, context);
            Map<String, String> session = principal.sessionVariables(projectId);
            RequestGuard guard = plan != null && !plan.allAccess() ? plan.guard(principal.sessionValues(projectId)) : null;
            context.add(new RequestContextElement(projectId, null, null, null, guard, guard, session));
        } catch (PermissionsUnavailableException _) {
            return permissionsUnavailable();
        } catch (UnknownProjectException _) {
            return projectNotFound();
        } catch (ProjectPausedException e) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, e.error().message(), e.error().code());
        } catch (SurfaceNotServedException _) {
            return draft == null
                    ? refusal(HttpStatus.NOT_IMPLEMENTED, "Not served for this project's database", SurfaceNotServedException.CODE)
                    : refusal(HttpStatus.CONFLICT, "Testing a draft is not available for this database", "draft_unavailable");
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
