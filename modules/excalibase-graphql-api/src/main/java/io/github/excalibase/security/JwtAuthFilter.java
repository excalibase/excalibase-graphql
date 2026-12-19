package io.github.excalibase.security;

import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.DatabaseWakingException;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.access.RequestGuard;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.service.VaultCredentialException;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.order.Ordered;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Filter;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.opentelemetry.api.trace.Span;
import jakarta.inject.Inject;
import org.slf4j.MDC;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Verifies the request's token, resolves who it runs as, and hands the project, role and permission guards to the
 * handler. The project comes from the URL path only, already matched to a project this deployment serves.
 */
@ServerFilter(Filter.MATCH_ALL_PATTERN)
@Requires(property = "app.security.jwt-enabled", pattern = JwtEnabledSetting.ON_PATTERN)
public class JwtAuthFilter implements Ordered {

    public static final String JWT_CLAIMS_ATTR = SecurityConstants.JWT_CLAIMS_ATTR;
    public static final int ORDER = -80;

    private final JwtService jwtService;
    private final AccessPlans accessPlans;
    private final DynamicDataSourceManager databases;

    public JwtAuthFilter(JwtService jwtService, @Nullable AccessPlans accessPlans) {
        this(jwtService, accessPlans, null);
    }

    /** @param databases the per-project databases of a multi-tenant engine; null on a single-database one */
    @Inject
    public JwtAuthFilter(JwtService jwtService, @Nullable AccessPlans accessPlans,
                         @Nullable DynamicDataSourceManager databases) {
        this.jwtService = jwtService;
        this.accessPlans = accessPlans;
        this.databases = databases;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @RequestFilter
    @Nullable
    public HttpResponse<?> filter(HttpRequest<?> request, MutablePropagatedContext propagated) {
        if (request.getAttributes().contains(KnownProjectFilter.ADMIN_ATTR)) {
            return null;
        }
        String pathProjectId = ProjectPath.of(request);
        if (pathProjectId == null) {
            // Only the management port's actuator has no project; every other request names one, or is not served.
            return request.getAttributes().contains(KnownProjectFilter.MANAGEMENT_ATTR)
                    ? null : FilterErrors.projectNotFound();
        }

        JwtClaims claims;
        try {
            claims = verifyClaims(request, pathProjectId);
        } catch (JwtVerificationException e) {
            if (e.audienceNamesAnotherProject()) {
                // A valid token for another project is told what an unknown project is told: nothing more.
                return FilterErrors.projectNotFound();
            }
            return FilterErrors.write(HttpStatus.UNAUTHORIZED, "Invalid or expired token", e.code());
        }

        if (claims != null && claims.projectId() != null
                && !pathProjectId.equals(claims.projectId())) {
            // A token for another project is refused as a project that is not there: the reply names neither.
            return FilterErrors.projectNotFound();
        }
        Principal principal;
        try {
            principal = RoleResolver.resolve(claims, request.getHeaders().get(RoleResolver.ROLE_HEADER),
                    excalibaseHeaders(request));
        } catch (RoleNotAllowedException e) {
            return FilterErrors.write(HttpStatus.FORBIDDEN, "Role not allowed", e.code());
        }
        request.getAttributes().put(SecurityConstants.PRINCIPAL_ATTR, principal);
        String orgSlug = claims != null ? claims.orgSlug() : null;
        TenantScope scope = new TenantScope(pathProjectId, orgSlug,
                claims != null ? claims.projectName() : null, claims != null ? claims.orgName() : null);
        scope.enter();
        try {
            return applyGuards(pathProjectId, principal, claims, propagated);
        } finally {
            scope.leave();
        }
    }

    /**
     * The tenant on this thread while the access plan is read (it routes the plan's database reads); the lines
     * logged meanwhile name it as the handler's lines do.
     */
    private record TenantScope(String projectId, String orgSlug, String projectName, String orgName) {
        void enter() {
            io.github.excalibase.config.datasource.TenantContext.setTenantId(projectId);
            io.github.excalibase.config.datasource.TenantContext.setOrgSlug(orgSlug);
            MDC.put("tenant", projectId);
            MDC.put("org", orEmpty(orgSlug));
            MDC.put("project_name", orEmpty(projectName));
            MDC.put("org_name", orEmpty(orgName));
        }

        void leave() {
            io.github.excalibase.config.datasource.TenantContext.clear();
            MDC.remove("tenant");
            MDC.remove("org");
            MDC.remove("project_name");
            MDC.remove("org_name");
        }

        private static String orEmpty(String value) {
            return value != null ? value : "";
        }
    }

    /**
     * Registers this request's guards, made from the role's access plan and the request's session variables.
     * Answers the request itself when the plan cannot be had: a project whose permissions cannot be read is
     * refused, never served without them.
     */
    private HttpResponse<?> applyGuards(String projectId, Principal principal, JwtClaims claims,
                                        MutablePropagatedContext propagated) {
        AccessPlan plan;
        try {
            RequestDatabase decided = decide(projectId, claims, propagated);
            plan = accessPlans == null ? null : accessPlans.planFor(principal, propagated);
            if (decided != null && !decided.isDocument() && accessPlans != null && plan == null) {
                // A SQL request with no plan would run with no guard at all; refused, never served unfiltered.
                throw new PermissionsUnavailableException("No access plan for a SQL project");
            }
        } catch (PermissionsUnavailableException _) {
            return FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Permissions unavailable",
                    PermissionsUnavailableException.CODE);
        } catch (UnknownProjectException _) {
            return FilterErrors.projectNotFound();
        } catch (ProjectPausedException _) {
            // A pause is named only to a caller holding a token; one with none is told what an unknown project is.
            return claims == null ? FilterErrors.projectNotFound()
                    : FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project paused", "project_paused");
        } catch (SurfaceNotServedException _) {
            return FilterErrors.write(HttpStatus.NOT_IMPLEMENTED, "Not served for this project's database",
                    SurfaceNotServedException.CODE);
        } catch (DatabaseWakingException _) {
            // As a pause is: named only to a caller holding a token; one with none is told only that it is unavailable.
            int retryAfter = DataError.databaseWaking().retryAfterSeconds().orElseThrow();
            return FilterErrors.retryAfter(claims == null
                    ? FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable", "project_unavailable")
                    : FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, DataError.databaseWaking().message(), DataError.DATABASE_WAKING),
                    retryAfter);
        } catch (VaultCredentialException | SchemaUnavailableException _) {
            return FilterErrors.write(HttpStatus.SERVICE_UNAVAILABLE, "Project unavailable",
                    "project_unavailable");
        }
        Map<String, String> sessionVariables = accessPlans == null ? null : principal.sessionVariables(projectId);
        RequestGuard guard = null;
        if (accessPlans != null && plan != null && !plan.allAccess()) {
            guard = plan.guard(sessionVariables);
        }
        String projectName = claims != null ? claims.projectName() : null;
        String orgName = claims != null ? claims.orgName() : null;
        Span span = Span.current();
        span.setAttribute("tenant.id", projectId);
        span.setAttribute("org.slug", claims != null && claims.orgSlug() != null ? claims.orgSlug() : "");
        span.setAttribute("project.name", projectName != null ? projectName : "");
        span.setAttribute("org.name", orgName != null ? orgName : "");
        propagated.add(new RequestContextElement(projectId, claims != null ? claims.orgSlug() : null,
                projectName, orgName, guard, guard, sessionVariables));
        return null;
    }

    /**
     * On a multi-tenant engine, the project's database read once for this request and carried to its handler, which
     * routes by it; null on a single-database engine, where the configured database decides.
     */
    private RequestDatabase decide(String projectId, JwtClaims claims, MutablePropagatedContext propagated) {
        if (databases == null) {
            return null;
        }
        RequestDatabase decided = new RequestDatabase(projectId,
                databases.getDatabase(claims != null ? claims.orgSlug() : null, projectId));
        propagated.add(decided);
        return decided;
    }

    /** The request's {@code x-excalibase-*} headers, which carry session variables for a service token. */
    private static Map<String, String> excalibaseHeaders(HttpRequest<?> request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : request.getHeaders().names()) {
            if (name.toLowerCase(Locale.ROOT).startsWith(Principal.SESSION_VARIABLE_PREFIX)) {
                headers.put(name, request.getHeaders().get(name));
            }
        }
        return headers;
    }

    private JwtClaims verifyClaims(HttpRequest<?> request, String pathProjectId) {
        String authHeader = request.getHeaders().get("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        // EXC-11: the path project is what the audience must cover.
        JwtClaims claims = jwtService.verify(authHeader.substring(7), pathProjectId);
        request.getAttributes().put(JWT_CLAIMS_ATTR, claims);
        return claims;
    }
}
