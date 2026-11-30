package io.github.excalibase.mongodb;

import io.github.excalibase.rls.UserContext;
import io.github.excalibase.security.PermissionErrors;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * REST over declared collections. A call becomes the GraphQL request the engine already serves, with every value
 * passed as a variable, so a REST caller meets the same row filters, checks, column lists, presets and per-role
 * schema as a GraphQL caller, and only names the engine declared reach the query text.
 */
final class MongoRest {

    private static final String BAD_REQUEST = "bad_request";
    private static final String NOT_FOUND = "not_found";
    private static final String DENIED = "permission_denied";
    private static final String INTERNAL = "internal_error";
    private static final String INTERNAL_MESSAGE = "Internal server error";
    private static final String NOT_FOUND_MESSAGE = "Not found";
    private static final String ERRORS = "errors";
    private static final String DATA = "data";
    private static final String INPUT = "input";
    private static final String ID = "id";
    private static final int CREATED = 201;

    private final Catalog catalog;
    private final RestFilters filters;
    private final MaskViews views;
    private final Executor executor;

    /** Runs one GraphQL request as the caller: the engine itself. */
    @FunctionalInterface
    interface Executor {
        Map<String, Object> run(String query, Map<String, Object> variables, UserContext caller);
    }

    /** The caller's view of the schema, as the engine computes it. */
    @FunctionalInterface
    interface MaskViews {
        MaskView of(UserContext caller);
    }

    MongoRest(Catalog catalog, MongoCapabilities capabilities, MaskViews views, Executor executor) {
        this.catalog = catalog;
        this.filters = new RestFilters(capabilities);
        this.views = views;
        this.executor = executor;
    }

    DocumentRestResponse handle(DocumentRestRequest request, UserContext caller) {
        Optional<CollectionDef> found = catalog.all().stream().filter(def -> def.name().equals(request.collection())).findFirst();
        MaskView view = views.of(caller);
        if (found.isEmpty() || !view.access(found.get()).visible()) {
            return failure(404, NOT_FOUND, NOT_FOUND_MESSAGE);
        }
        CollectionDef def = found.get();
        Access access = view.access(def);
        try {
            return switch (request.method()) {
                case GET -> access.read() ? read(def, view, request, caller) : denied();
                case POST -> access.insert().isPresent() ? create(def, view, request, caller) : denied();
                case PATCH -> access.update().isPresent() ? change(def, view, request, caller, true) : denied();
                case DELETE -> access.delete().isPresent() ? change(def, view, request, caller, false) : denied();
            };
        } catch (RequestException e) {
            return failure(400, BAD_REQUEST, e.getMessage());
        }
    }

    private DocumentRestResponse read(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller) {
        RestFilters.ListArguments arguments = filters.list(def, view, request.params());
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("where", arguments.where());
        variables.put("orderBy", arguments.orderBy());
        variables.put("limit", arguments.limit());
        variables.put("offset", arguments.offset());
        String type = GraphqlSchemas.typeName(def);
        String query = "query($where: " + type + "Where, $orderBy: [" + type + "OrderBy!], $limit: Int, $offset: Int) { "
                + def.name() + "(where: $where, orderBy: $orderBy, limit: $limit, offset: $offset) { "
                + String.join(" ", arguments.select()) + " } }";
        return answer(executor.run(query, variables, caller), def.name(), 200, true, 404);
    }

    private DocumentRestResponse create(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller) {
        Map<String, Object> input = document(request.body());
        WriteGrant grant = view.access(def).insert().orElseThrow();
        settable(input, grant);
        String type = GraphqlSchemas.typeName(def);
        boolean typed = !grant.settable().isEmpty();
        boolean readable = view.access(def).read();
        String field = GraphqlSchemas.createField(def);
        String query = "mutation" + (typed ? "($input: " + type + "CreateInput!)" : "") + " { " + field
                + (typed ? "(input: $input)" : "") + " { " + (readable ? selection(def, view) : "affected_rows") + " } }";
        Map<String, Object> result = executor.run(query, typed ? Map.of(INPUT, input) : Map.of(), caller);
        return answer(result, field, CREATED, request.representation() && readable, CREATED);
    }

    private DocumentRestResponse change(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller,
                                        boolean update) {
        String id = filters.idOnly(request.params());
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put(ID, id);
        String type = GraphqlSchemas.typeName(def);
        String field = update ? GraphqlSchemas.updateField(def) : GraphqlSchemas.deleteField(def);
        String declaration = "$id: ID!";
        String arguments = "id: $id";
        if (update) {
            Map<String, Object> input = document(request.body());
            settable(input, view.access(def).update().orElseThrow());
            if (input.isEmpty()) {
                throw new RequestException("Send the fields to change as a JSON object");
            }
            variables.put(INPUT, input);
            declaration += ", $input: " + type + "UpdateInput!";
            arguments += ", input: $input";
        }
        String query = "mutation(" + declaration + ") { " + field + "(" + arguments + ") { " + selection(def, view) + " } }";
        DocumentRestResponse answer = answer(executor.run(query, variables, caller), field, 200, request.representation(), 404);
        if (answer.status() != 200) {
            return answer;
        }
        return request.representation() ? answer : new DocumentRestResponse(204, null);
    }

    /** The body of a write: one JSON object. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> document(Object body) {
        if (!(body instanceof Map<?, ?> map)) {
            throw new RequestException("Send one document as a JSON object");
        }
        return new LinkedHashMap<>((Map<String, Object>) map);
    }

    private static void settable(Map<String, Object> input, WriteGrant grant) {
        for (String name : input.keySet()) {
            if (!grant.settable().contains(name)) {
                throw new RequestException("Column \"" + name + "\" does not exist or cannot be set by this role");
            }
        }
    }

    private static String selection(CollectionDef def, MaskView view) {
        List<String> names = new ArrayList<>(List.of(ID));
        def.fields().keySet().stream().filter(view.selectable(def)::contains).forEach(names::add);
        return String.join(" ", names);
    }

    /**
     * The REST answer for a GraphQL result with one root field: its rows (a list as is, or one row inside a list when
     * the caller asked for it), what {@code whenNothing} says when the document is not one the caller can reach, or the
     * error the engine reported.
     */
    @SuppressWarnings("unchecked")
    private static DocumentRestResponse answer(Map<String, Object> result, String field, int status, boolean withBody,
                                               int whenNothing) {
        if (result.get(ERRORS) instanceof List<?> errors && !errors.isEmpty()) {
            return refusal((Map<String, Object>) errors.getFirst());
        }
        if (!(result.get(DATA) instanceof Map<?, ?> data)) {
            return failure(500, INTERNAL, INTERNAL_MESSAGE);
        }
        Object value = data.get(field);
        if (value instanceof List<?>) {
            return new DocumentRestResponse(status, value);
        }
        if (value == null) {
            return whenNothing == 404 ? failure(404, NOT_FOUND, NOT_FOUND_MESSAGE) : new DocumentRestResponse(whenNothing, null);
        }
        return new DocumentRestResponse(status, withBody ? List.of(value) : null);
    }

    @SuppressWarnings("unchecked")
    private static DocumentRestResponse refusal(Map<String, Object> error) {
        String message = String.valueOf(error.get("message"));
        Object extensions = error.get("extensions");
        if (extensions instanceof Map<?, ?> map && PermissionCheckException.CODE.equals(((Map<String, Object>) map).get("code"))) {
            return failure(403, PermissionCheckException.CODE, message);
        }
        if (INTERNAL_MESSAGE.equals(message)) {
            return failure(500, INTERNAL, message);
        }
        if (message.startsWith("Variable ")) {
            return failure(400, BAD_REQUEST, "A value has the wrong type for its field");
        }
        return failure(400, BAD_REQUEST, message);
    }

    private static DocumentRestResponse denied() {
        return failure(403, DENIED, "This role may not do that to this collection");
    }

    private static DocumentRestResponse failure(int status, String code, String message) {
        return new DocumentRestResponse(status, PermissionErrors.restBody(code, message));
    }
}
