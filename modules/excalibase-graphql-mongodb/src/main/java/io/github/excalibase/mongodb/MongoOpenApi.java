package io.github.excalibase.mongodb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The OpenAPI document one caller is served for the REST surface of its collections. It is built from the same
 * {@link MaskView} the engine answers with, so a collection the caller cannot reach is absent, a method it does not
 * hold is absent, and a field it may not see is never named.
 */
final class MongoOpenApi {

    private static final String TYPE = "type";
    private static final String STRING = "string";
    private static final String INTEGER = "integer";
    private static final String FORMAT = "format";
    private static final String OBJECT = "object";
    private static final String ARRAY = "array";
    private static final String ITEMS = "items";
    private static final String SCHEMA = "schema";
    private static final String CONTENT = "content";
    private static final String DESCRIPTION = "description";
    private static final String RESPONSES = "responses";
    private static final String PARAMETERS = "parameters";
    private static final String SUMMARY = "summary";
    private static final String JSON = "application/json";
    private static final String COMPONENT = "#/components/schemas/";
    private static final String REF = "$ref";
    private static final String NAME = "name";
    private static final String REQUIRED = "required";
    private static final String BAD_REQUEST = "Refused: the request names something the caller's role does not have";
    private static final String DENIED = "The role may not do this to the collection";
    private static final String NO_CONTENT = "Done, nothing returned";
    private static final String FILTER_REQUIRED = "At least one filter is required.";

    private final Catalog catalog;
    private final MongoCapabilities capabilities;
    private final int maxRows;

    MongoOpenApi(Catalog catalog, MongoCapabilities capabilities, int maxRows) {
        this.catalog = catalog;
        this.capabilities = capabilities;
        this.maxRows = maxRows;
    }

    Map<String, Object> describe(MaskView view) {
        Map<String, Object> paths = new LinkedHashMap<>();
        Map<String, Object> schemas = new LinkedHashMap<>();
        for (CollectionDef def : catalog.all()) {
            Access access = view.access(def);
            if (access.visible()) {
                paths.put("/" + def.name(), pathItem(def, view, access));
                addSchemas(schemas, def, view, access);
            }
        }
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.0.3");
        spec.put("info", Map.of("title", "Excalibase REST API", "version", "1.0.0",
                DESCRIPTION, "Generated from the collections this role may reach"));
        spec.put("servers", List.of(Map.of("url", "/{projectId}/api/v1", "variables", Map.of("projectId", Map.of(
                "default", "your-project-id",
                DESCRIPTION, "Project identifier: the single path segment your token is scoped to")))));
        spec.put("paths", paths);
        spec.put("components", Map.of("schemas", schemas));
        return spec;
    }

    private void addSchemas(Map<String, Object> schemas, CollectionDef def, MaskView view, Access access) {
        String type = GraphqlSchemas.typeName(def);
        Set<String> shown = access.read() ? view.selectable(def) : access.insert().orElseThrow().settable();
        schemas.put(type, object(def, shown));
        access.insert().ifPresent(grant -> schemas.put(type + "CreateInput", object(def, grant.settable())));
        access.update().ifPresent(grant -> schemas.put(type + "UpdateInput", object(def, grant.settable())));
    }

    private static Map<String, Object> object(CollectionDef def, Set<String> shown) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (shown.contains(CollectionDef.ID_FIELD)) {
            properties.put(CollectionDef.ID_FIELD, schemaOf(def.idKind()));
        }
        def.fields().forEach((field, kind) -> {
            if (shown.contains(field)) {
                properties.put(field, schemaOf(kind));
            }
        });
        return Map.of(TYPE, OBJECT, "properties", properties);
    }

    private Map<String, Object> pathItem(CollectionDef def, MaskView view, Access access) {
        String type = GraphqlSchemas.typeName(def);
        Map<String, Object> item = new LinkedHashMap<>();
        if (access.read()) {
            item.put("get", read(def, view, type));
        }
        if (access.insert().isPresent()) {
            item.put("post", create(def, type));
        }
        if (access.update().isPresent()) {
            item.put("patch", change(def, view, "Change", type + "UpdateInput", true));
        }
        if (access.delete().isPresent()) {
            item.put("delete", change(def, view, "Remove", null, false));
        }
        return item;
    }

    private Map<String, Object> read(CollectionDef def, MaskView view, String type) {
        List<Object> parameters = new ArrayList<>(List.of(
                query("select", "Fields to return, comma separated; * for every one you may read", Map.of(TYPE, STRING)),
                query("order", "Sort: field, field.asc or field.desc, comma separated", Map.of(TYPE, STRING)),
                query("limit", "Documents to return, at most " + maxRows, Map.of(TYPE, INTEGER, "minimum", 1, "maximum", maxRows)),
                query("offset", "Documents to skip", Map.of(TYPE, INTEGER, "minimum", 0))));
        parameters.addAll(filters(def, view));
        return Map.of(SUMMARY, "List " + def.name(), PARAMETERS, parameters, RESPONSES, Map.of(
                "200", response("The documents, at most " + maxRows, Map.of(TYPE, ARRAY, ITEMS, ref(type))),
                "400", Map.of(DESCRIPTION, BAD_REQUEST)));
    }

    private Map<String, Object> create(CollectionDef def, String type) {
        Map<String, Object> one = ref(type + "CreateInput");
        Map<String, Object> many = Map.of(TYPE, ARRAY, ITEMS, one, "minItems", 1, "maxItems", MongoRest.MAX_BULK_ROWS);
        Map<String, Object> body = Map.of(REQUIRED, true, CONTENT, Map.of(JSON, Map.of(SCHEMA, Map.of("oneOf", List.of(one, many)))));
        return Map.of(SUMMARY, "Create one document, or up to " + MongoRest.MAX_BULK_ROWS + " sent as an array, in " + def.name(),
                "requestBody", body, RESPONSES, Map.of(
                        "201", Map.of(DESCRIPTION, "Created; the documents come back with Prefer: return=representation, "
                                + "at most " + maxRows + " of them, when the role may read"),
                        "400", Map.of(DESCRIPTION, BAD_REQUEST), "403", Map.of(DESCRIPTION, DENIED)));
    }

    private Map<String, Object> change(CollectionDef def, MaskView view, String verb, String input, boolean withBody) {
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put(SUMMARY, verb + " the documents of " + def.name() + " that the filters match");
        operation.put(DESCRIPTION, FILTER_REQUIRED + " Reaches at most " + MongoRest.MAX_BULK_ROWS + " documents, or " + maxRows
                + " with Prefer: return=representation; more is refused and nothing changes.");
        operation.put(PARAMETERS, filters(def, view));
        if (withBody) {
            operation.put("requestBody", Map.of(REQUIRED, true, CONTENT, Map.of(JSON, Map.of(SCHEMA, ref(input)))));
        }
        operation.put(RESPONSES, Map.of("204", Map.of(DESCRIPTION, NO_CONTENT),
                "200", Map.of(DESCRIPTION, "The documents, with Prefer: return=representation"),
                "400", Map.of(DESCRIPTION, FILTER_REQUIRED), "403", Map.of(DESCRIPTION, DENIED)));
        return operation;
    }

    private List<Object> filters(CollectionDef def, MaskView view) {
        List<Object> parameters = new ArrayList<>();
        for (String field : view.filterable(def)) {
            FieldKind kind = def.kindOf(field);
            parameters.add(query(field, "Filter as operator.value: " + String.join(", ", operators(kind)), schemaOf(kind)));
        }
        return parameters;
    }

    private List<String> operators(FieldKind kind) {
        List<String> names = new ArrayList<>();
        for (Op op : capabilities.operators(kind)) {
            switch (op) {
                case NOT_IN -> { /* not offered on REST */ }
                case IS_NULL -> names.add("is.null");
                default -> names.add(op.graphqlName());
            }
        }
        return names;
    }

    private static Map<String, Object> query(String name, String description, Map<String, Object> schema) {
        return Map.of(NAME, name, "in", "query", REQUIRED, false, SCHEMA, schema, DESCRIPTION, description);
    }

    private static Map<String, Object> response(String description, Map<String, Object> schema) {
        return Map.of(DESCRIPTION, description, CONTENT, Map.of(JSON, Map.of(SCHEMA, schema)));
    }

    private static Map<String, Object> ref(String type) {
        return Map.of(REF, COMPONENT + type);
    }

    private static Map<String, Object> schemaOf(FieldKind kind) {
        return switch (kind) {
            case STRING, OBJECT_ID -> Map.of(TYPE, STRING);
            case INT -> Map.of(TYPE, INTEGER, FORMAT, "int32");
            case LONG -> Map.of(TYPE, INTEGER, FORMAT, "int64");
            case DOUBLE -> Map.of(TYPE, "number", FORMAT, "double");
            case BOOLEAN -> Map.of(TYPE, "boolean");
            case DATETIME -> Map.of(TYPE, STRING, FORMAT, "date-time");
        };
    }
}
