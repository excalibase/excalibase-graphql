package io.github.excalibase.admin;

import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import io.github.excalibase.compiler.ParsedQueries;
import io.github.excalibase.compiler.RequestedOperation;
import io.github.excalibase.controller.GraphqlController;
import io.github.excalibase.http.AdminPortFilter;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.Principal;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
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
    private final AdminCaller caller;
    private final ParsedQueries parsedQueries;
    private final AdminDraft drafts;

    public AdminDataController(GraphqlController graphql, AccessPlans accessPlans, AdminCaller caller,
                               ParsedQueries parsedQueries, AdminDraft drafts) {
        this.drafts = drafts;
        this.graphql = graphql;
        this.accessPlans = accessPlans;
        this.caller = caller;
        this.parsedQueries = parsedQueries;
    }

    /** The roles a viewer may pick, from the permission document. */
    @Get("/{projectId}/roles")
    public HttpResponse<Object> roles(@PathVariable String projectId) {
        HttpResponse<Object> refusal = caller.refuseUnknown(projectId);
        if (refusal != null) {
            return refusal;
        }
        try {
            return HttpResponse.<Object>ok(Map.of("roles", accessPlans.viewableRoles(projectId).stream()
                    .map(role -> Map.of("name", role)).toList()));
        } catch (PermissionsUnavailableException _) {
            return AdminCaller.permissionsUnavailable();
        }
    }

    @Post("/{projectId}/graphql")
    public HttpResponse<Object> run(@PathVariable String projectId, @Body Map<String, Object> body,
                               @Header(VIEW_AS_HEADER) @Nullable String viewAs,
                               @Header(AdminCaller.VIEW_AS_USER_HEADER) @Nullable String viewAsUser, HttpRequest<?> request) {
        HttpResponse<Object> refusal = caller.refuseUnknown(projectId);
        if (refusal != null) {
            return refusal;
        }
        String address = AdminPortFilter.peer(request);
        DocumentValidation.Draft draft;
        Principal principal;
        try {
            draft = drafts.read(body, viewAs);
            principal = caller.principalFor(projectId, viewAs, viewAsUser, draft);
        } catch (AdminCaller.ViewAsRefused refused) {
            return refused.response();
        } catch (PermissionsUnavailableException _) {
            return AdminCaller.permissionsUnavailable();
        }
        List<String> writes = writtenFields(body);
        String user = AdminCaller.userOf(principal);
        if (!writes.isEmpty() && !principal.bypass()) {
            AdminDataAudit.refused(address, projectId, principal.role(), user, writes);
            return AdminCaller.viewAsReadOnly();
        }
        if (!writes.isEmpty()) {
            AdminDataAudit.write(address, projectId, principal.role(), user, writes);
        }
        HttpResponse<Object> answer = caller.servedAs(projectId, principal, request, draft,
                () -> graphql.graphql(projectId, AdminDraft.withoutDraft(body), request));
        if (!writes.isEmpty()) {
            AdminDataAudit.outcome(address, projectId, principal.role(), user, writes, succeeded(answer));
        }
        return answer;
    }

    /** A write went through when the answer is not an error status and carries no GraphQL errors. */
    private static boolean succeeded(HttpResponse<Object> answer) {
        boolean errors = answer.body() instanceof Map<?, ?> reply && reply.containsKey("errors");
        return answer.getStatus().getCode() < HttpStatus.BAD_REQUEST.getCode() && !errors;
    }

    /**
     * The root fields the request's operation writes; empty for a read, and for a request that does not parse or
     * names no one operation, which the request path then refuses the same way without running anything.
     */
    private List<String> writtenFields(Map<String, Object> body) {
        if (!(body.get(QUERY_KEY) instanceof String query) || query.isBlank()) {
            return List.of();
        }
        Document document;
        try {
            document = RequestedOperation.of(parsedQueries.parse(query),
                    RequestedOperation.name(body.get("operationName")));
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
}
