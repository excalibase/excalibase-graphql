package io.github.excalibase.mongodb;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.security.PermissionErrors;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(MongoRest.class);
    /** Documents one bulk insert, or one change or removal by filter, may carry or reach; the SQL REST surfaces cap bulk the same. */
    static final int MAX_BULK_ROWS = 1000;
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
    private final BulkWrites bulk;
    private final int maxRows;

    /** Writes many documents at once, as the caller, under the same grants and checks as a write of one. */
    interface BulkWrites {
        /** @return the ids stored, in the order sent */
        List<String> insertMany(CollectionDef def, UserContext caller, List<Map<String, Object>> inputs);

        /** @return the ids changed */
        List<String> updateWhere(CollectionDef def, MaskView view, UserContext caller, Map<String, Object> where,
                                 Map<String, Object> input, int cap);

        /** @return the documents removed, as the caller's select permission shows them when {@code returned} */
        List<Map<String, Object>> deleteWhere(CollectionDef def, MaskView view, UserContext caller, Map<String, Object> where,
                                              int cap, boolean returned);
    }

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

    MongoRest(Catalog catalog, MongoCapabilities capabilities, MaskViews views, Executor executor, BulkWrites bulk,
              int maxRows) {
        this.catalog = catalog;
        this.filters = new RestFilters(capabilities, catalog);
        this.views = views;
        this.executor = executor;
        this.bulk = bulk;
        this.maxRows = maxRows;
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
        } catch (PermissionCheckException e) {
            return failure(403, PermissionCheckException.CODE, e.getMessage());
        } catch (PermissionEvaluationException e) {
            return failure(400, e.code(), e.getMessage());
        } catch (RequestException e) {
            return failure(400, BAD_REQUEST, e.getMessage());
        } catch (AnswerTooLargeException e) {
            return tooLarge(e.getMessage(), e.extensions());
        } catch (RuntimeException e) {
            if (NotWritable.is(e)) {
                log.warn("MongoDB takes no writes now: {}", e.getClass().getSimpleName());
                return notWritable();
            }
            if (Outage.is(e)) {
                log.warn("MongoDB out of reach: {}", e.getClass().getSimpleName());
                return failure(503, Outage.CODE, Outage.message(e, request.method() != DocumentRestRequest.Method.GET));
            }
            log.error("MongoDB REST request failed", e);
            return failure(500, INTERNAL, INTERNAL_MESSAGE);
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

    /** Called once the caller is known to hold the write, so who may not write gets the same answer as without it. */
    private static void refuseUnkeptPreference(DocumentRestRequest request) {
        if (request.unkeptPreference() != null) {
            throw new RequestException("Prefer: " + request.unkeptPreference()
                    + " is not supported on a document database, so nothing was written. Send the request without it.");
        }
    }

    private DocumentRestResponse create(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller) {
        refuseUnkeptPreference(request);
        if (request.body() instanceof List<?> documents) {
            return createMany(def, view, request, caller, documents);
        }
        Map<String, Object> input = document(request.body());
        WriteGrant grant = view.access(def).insert().orElseThrow();
        settable(input, grant);
        String type = GraphqlSchemas.typeName(def);
        boolean typed = !grant.settable().isEmpty();
        boolean readable = view.access(def).read();
        String field = GraphqlSchemas.createField(def);
        // Without a representation asked for, only the id is read back, never the whole document.
        String answered = "affected_rows";
        if (readable) {
            answered = request.representation() ? selection(def, view) : ID;
        }
        String query = "mutation" + (typed ? "($input: " + type + "CreateInput!)" : "") + " { " + field
                + (typed ? "(input: $input)" : "") + " { " + answered + " } }";
        Map<String, Object> result = executor.run(query, typed ? Map.of(INPUT, input) : Map.of(), caller);
        return answer(result, field, CREATED, request.representation() && readable, CREATED);
    }

    private DocumentRestResponse createMany(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller,
                                            List<?> documents) {
        if (documents.isEmpty()) {
            throw new RequestException("Empty bulk insert");
        }
        if (documents.size() > MAX_BULK_ROWS) {
            throw new RequestException("Bulk insert exceeds maximum of " + MAX_BULK_ROWS);
        }
        WriteGrant grant = view.access(def).insert().orElseThrow();
        List<Map<String, Object>> inputs = new ArrayList<>();
        for (Object entry : documents) {
            if (!(entry instanceof Map<?, ?>)) {
                throw new RequestException("Body must be a JSON object or an array of objects");
            }
            Map<String, Object> input = document(entry);
            settable(input, grant);
            inputs.add(input);
        }
        boolean represent = request.representation() && view.access(def).read();
        refuseTooManyToReturn(represent, inputs.size());
        List<String> ids = bulk.insertMany(def, caller, inputs);
        return represent ? stored(def, view, ids, caller, CREATED) : new DocumentRestResponse(CREATED, null);
    }

    /** A written set is returned like a read, so it may not be larger than a read may be. */
    private void refuseTooManyToReturn(boolean represent, int rows) {
        if (represent && rows > maxRows) {
            throw new RequestException("return=representation returns at most " + maxRows
                    + " documents: send fewer or leave the preference out");
        }
    }

    /** The documents with these ids as the caller's select permission shows them. */
    private DocumentRestResponse stored(CollectionDef def, MaskView view, List<String> ids, UserContext caller, int status) {
        if (ids.isEmpty()) {
            return new DocumentRestResponse(status, List.of());
        }
        String type = GraphqlSchemas.typeName(def);
        String query = "query($where: " + type + "Where, $limit: Int) { " + def.name() + "(where: $where, limit: $limit) { "
                + selection(def, view) + " } }";
        Map<String, Object> variables = Map.of("where", Map.of(ID, Map.of("in", ids)), "limit", ids.size());
        return answer(executor.run(query, variables, caller), def.name(), status, true, status);
    }

    private DocumentRestResponse changeWhere(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller,
                                             boolean update) {
        Map<String, Object> where = filters.writeFilter(def, view, request.params());
        boolean represent = request.representation();
        int cap = represent ? Math.min(MAX_BULK_ROWS, maxRows) : MAX_BULK_ROWS;
        if (update) {
            Map<String, Object> input = document(request.body());
            settable(input, view.access(def).update().orElseThrow());
            if (input.isEmpty()) {
                throw new RequestException("Send the fields to change as a JSON object");
            }
            List<String> ids = bulk.updateWhere(def, view, caller, where, input, cap);
            return represent ? stored(def, view, ids, caller, 200) : new DocumentRestResponse(204, null);
        }
        List<Map<String, Object>> removed = bulk.deleteWhere(def, view, caller, where, cap, represent);
        return represent ? new DocumentRestResponse(200, removed) : new DocumentRestResponse(204, null);
    }

    private DocumentRestResponse change(CollectionDef def, MaskView view, DocumentRestRequest request, UserContext caller,
                                        boolean update) {
        refuseUnkeptPreference(request);
        if (!filters.isIdOnly(request.params())) {
            return changeWhere(def, view, request, caller, update);
        }
        String id = filters.idOf(request.params());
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
        String answered = request.representation() ? selection(def, view) : ID;
        String query = "mutation(" + declaration + ") { " + field + "(" + arguments + ") { " + answered + " } }";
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
        if (extensions instanceof Map<?, ?> map && Outage.CODE.equals(map.get("code"))) {
            // one of Outage's own fixed messages
            return failure(503, Outage.CODE, message);
        }
        if (extensions instanceof Map<?, ?> map && DataError.DATABASE_NOT_WRITABLE.equals(map.get("code"))) {
            return notWritable();
        }
        if (extensions instanceof Map<?, ?> map && DataError.RESULT_TOO_LARGE.equals(map.get("code"))) {
            return tooLarge(message, map);
        }
        if (extensions instanceof Map<?, ?> map && PermissionEvaluationException.INVALID_SESSION_VARIABLE.equals(map.get("code"))) {
            return failure(400, PermissionEvaluationException.INVALID_SESSION_VARIABLE, message);
        }
        if (INTERNAL_MESSAGE.equals(message)) {
            return failure(500, INTERNAL, message);
        }
        if (message.startsWith("Variable ")) {
            return failure(400, BAD_REQUEST, "A value has the wrong type for its field");
        }
        return failure(400, BAD_REQUEST, message);
    }

    private static DocumentRestResponse tooLarge(String message, Map<?, ?> extensions) {
        Map<String, Object> body = new LinkedHashMap<>(PermissionErrors.restBody(DataError.RESULT_TOO_LARGE, message));
        if (Boolean.TRUE.equals(extensions.get(AnswerTooLargeException.SAVED))) {
            body.put(AnswerTooLargeException.SAVED, true);
        }
        return new DocumentRestResponse(DataError.resultTooLarge().status(), body);
    }

    private static DocumentRestResponse denied() {
        return failure(403, DENIED, "This role may not do that to this collection");
    }

    private static DocumentRestResponse notWritable() {
        DataError refused = DataError.databaseNotWritable();
        return new DocumentRestResponse(refused.status(), PermissionErrors.restBody(refused.code(), refused.message()),
                refused.retryAfterSeconds().orElseThrow());
    }

    private static DocumentRestResponse failure(int status, String code, String message) {
        return new DocumentRestResponse(status, PermissionErrors.restBody(code, message));
    }
}
