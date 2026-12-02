package io.github.excalibase.mongodb;

import graphql.Scalars;
import graphql.scalars.ExtendedScalars;
import graphql.schema.DataFetcher;
import graphql.schema.FieldCoordinates;
import graphql.schema.GraphQLArgument;
import graphql.schema.GraphQLCodeRegistry;
import graphql.schema.GraphQLEnumType;
import graphql.schema.GraphQLFieldDefinition;
import graphql.schema.GraphQLInputObjectField;
import graphql.schema.GraphQLInputObjectType;
import graphql.schema.GraphQLInputType;
import graphql.schema.GraphQLList;
import graphql.schema.GraphQLNonNull;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLOutputType;
import graphql.schema.GraphQLScalarType;
import graphql.schema.GraphQLSchema;
import graphql.schema.GraphQLTypeReference;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * Builds the GraphQL schema one caller is served: only declared collections, only the fields the caller may
 * see, and only the operators the field type supports. What is not in the schema cannot be asked for.
 */
final class GraphqlSchemas {

    static final String QUERY = "Query";
    static final String MUTATION = "Mutation";
    static final String SORT_DIRECTION = "SortDirection";
    static final String SUBSCRIPTION = "Subscription";
    static final String CHANGES_SUFFIX = "Changes";
    private static final String CHANGE_EVENT_TYPE = "ChangeEvent";
    private static final Set<String> RESERVED = Set.of(QUERY, SORT_DIRECTION, SUBSCRIPTION, CHANGE_EVENT_TYPE, "String", "Int", "Float", "Boolean", "ID",
            "Long", MUTATION, "StringFilter", "IdFilter", "IntFilter", "LongFilter", "FloatFilter", "BooleanFilter", "DateTimeFilter");

    /** What a {@code <collection>Changes} subscription delivers over the websocket, the shape the SQL engines serve. */
    private static final GraphQLObjectType CHANGE_EVENT = GraphQLObjectType.newObject().name(CHANGE_EVENT_TYPE)
            .field(GraphQLFieldDefinition.newFieldDefinition().name("operation").type(Scalars.GraphQLString))
            .field(GraphQLFieldDefinition.newFieldDefinition().name("table").type(Scalars.GraphQLString))
            .field(GraphQLFieldDefinition.newFieldDefinition().name("data").type(ExtendedScalars.Json))
            .field(GraphQLFieldDefinition.newFieldDefinition().name("timestamp").type(Scalars.GraphQLString))
            .build();

    /** The schema shows subscriptions for introspection and codegen; they are served over the websocket only. */
    private static final DataFetcher<Object> WEBSOCKET_ONLY = env -> {
        throw new RequestException("Subscriptions are served over the websocket (/{projectId}/graphql, graphql-transport-ws)");
    };

    /** The engine fills a relation under the key the request asked it as, so two aliases of one relation keep their own fields. */
    private static final DataFetcher<Object> BY_RESULT_KEY = env -> ((Map<?, ?>) env.getSource()).get(env.getField().getResultKey());

    private final Catalog catalog;
    private final MongoCapabilities capabilities;
    private final int maxRows;

    GraphqlSchemas(Catalog catalog, MongoCapabilities capabilities, int maxRows) {
        this.catalog = catalog;
        this.capabilities = capabilities;
        this.maxRows = maxRows;
        checkNames();
    }

    static String typeName(CollectionDef def) {
        return def.name().substring(0, 1).toUpperCase(Locale.ROOT) + def.name().substring(1);
    }

    static String byIdField(CollectionDef def) {
        return def.name() + "ById";
    }

    static String createField(CollectionDef def) {
        return "create" + typeName(def);
    }

    static String updateField(CollectionDef def) {
        return "update" + typeName(def);
    }

    static String deleteField(CollectionDef def) {
        return "delete" + typeName(def);
    }

    /** Types every collection's schema shares: one filter type per field kind, and the sort direction. */
    private record SharedTypes(Map<FieldKind, GraphQLInputObjectType> filters, GraphQLEnumType direction) {
    }

    /** The fetchers each root field is served by; the schema decides which of them a caller gets. */
    record Fetchers(DataFetcher<?> list, DataFetcher<?> byId, DataFetcher<?> create, DataFetcher<?> update,
                    DataFetcher<?> delete) {
    }

    private void checkNames() {
        Set<String> taken = new HashSet<>(RESERVED);
        Set<String> roots = new HashSet<>();
        for (CollectionDef def : catalog.all()) {
            String type = typeName(def);
            boolean clash = !taken.add(type) || !taken.add(type + "Where") || !taken.add(type + "OrderBy")
                    || !taken.add(type + "Field") || !taken.add(type + "CreateInput") || !taken.add(type + "UpdateInput")
                    || !taken.add(type + "_InsertResult") || !roots.add(def.name()) || !roots.add(byIdField(def));
            if (clash) {
                throw new IllegalStateException("Collection \"" + def.name() + "\" has a name that collides with another "
                        + "collection or a built-in GraphQL name");
            }
        }
    }

    GraphQLSchema build(MaskView view, Fetchers fetchers) {
        GraphQLCodeRegistry.Builder registry = GraphQLCodeRegistry.newCodeRegistry();
        GraphQLObjectType.Builder query = GraphQLObjectType.newObject().name(QUERY);
        GraphQLObjectType.Builder mutation = GraphQLObjectType.newObject().name(MUTATION);
        GraphQLObjectType.Builder subscription = GraphQLObjectType.newObject().name(SUBSCRIPTION);
        SharedTypes shared = new SharedTypes(new EnumMap<>(FieldKind.class),
                GraphQLEnumType.newEnum().name(SORT_DIRECTION).value("ASC").value("DESC").build());
        boolean anyQuery = false;
        boolean anyMutation = false;

        for (CollectionDef def : catalog.all()) {
            Access access = view.access(def);
            GraphQLObjectType object = access.read() ? objectType(def, view, registry) : null;
            if (access.read()) {
                addReads(def, view, object, shared, query, registry, fetchers);
                addChanges(def, subscription, registry);
                anyQuery = true;
            }
            anyMutation |= addWrites(def, view, object, mutation, registry, fetchers);
        }
        if (!anyQuery) {
            // a schema needs a root field, and this caller may read nothing: say so rather than name a collection
            query.field(GraphQLFieldDefinition.newFieldDefinition().name("_noReadableCollections").type(Scalars.GraphQLBoolean));
            DataFetcher<Boolean> placeholder = env -> Boolean.TRUE;
            registry.dataFetcher(FieldCoordinates.coordinates(QUERY, "_noReadableCollections"), placeholder);
        }
        GraphQLSchema.Builder schema = GraphQLSchema.newSchema().query(query.build());
        if (anyMutation) {
            schema.mutation(mutation.build());
        }
        if (anyQuery) {
            schema.subscription(subscription.build());
        }
        return schema.codeRegistry(registry.build()).build();
    }

    private void addReads(CollectionDef def, MaskView view, GraphQLObjectType object, SharedTypes shared,
                          GraphQLObjectType.Builder query, GraphQLCodeRegistry.Builder registry, Fetchers fetchers) {
        GraphQLInputObjectType where = whereType(def, view, shared.filters());
        GraphQLInputObjectType orderBy = orderByType(def, view, shared.direction());
        query.field(GraphQLFieldDefinition.newFieldDefinition().name(def.name())
                .type(GraphQLNonNull.nonNull(GraphQLList.list(GraphQLNonNull.nonNull(object))))
                .argument(GraphQLArgument.newArgument().name("where").type(where))
                .argument(GraphQLArgument.newArgument().name("orderBy").type(GraphQLList.list(GraphQLNonNull.nonNull(orderBy))))
                .argument(GraphQLArgument.newArgument().name("limit").type(Scalars.GraphQLInt).defaultValueProgrammatic(maxRows))
                .argument(GraphQLArgument.newArgument().name("offset").type(Scalars.GraphQLInt).defaultValueProgrammatic(0)));
        query.field(GraphQLFieldDefinition.newFieldDefinition().name(byIdField(def)).type(object)
                .argument(GraphQLArgument.newArgument().name("id").type(GraphQLNonNull.nonNull(Scalars.GraphQLID))));
        registry.dataFetcher(FieldCoordinates.coordinates(QUERY, def.name()), fetchers.list());
        registry.dataFetcher(FieldCoordinates.coordinates(QUERY, byIdField(def)), fetchers.byId());
    }

    private static void addChanges(CollectionDef def, GraphQLObjectType.Builder subscription, GraphQLCodeRegistry.Builder registry) {
        String field = def.name() + CHANGES_SUFFIX;
        subscription.field(GraphQLFieldDefinition.newFieldDefinition().name(field).type(CHANGE_EVENT));
        registry.dataFetcher(FieldCoordinates.coordinates(SUBSCRIPTION, field), WEBSOCKET_ONLY);
    }

    /**
     * The mutation fields of one collection for one caller. A write field exists only with the grant for it, so a
     * caller cannot even name an operation it does not hold. A role that may insert but not read gets a count
     * back, never the type of the rows it cannot see.
     */
    private boolean addWrites(CollectionDef def, MaskView view, GraphQLObjectType object, GraphQLObjectType.Builder mutation,
                              GraphQLCodeRegistry.Builder registry, Fetchers fetchers) {
        Access access = view.access(def);
        boolean any = false;
        if (access.insert().isPresent()) {
            GraphQLOutputType result = object != null ? object : insertResult(def);
            GraphQLFieldDefinition.Builder field = GraphQLFieldDefinition.newFieldDefinition().name(createField(def)).type(result);
            GraphQLInputObjectType input = writeInput(def, typeName(def) + "CreateInput", access.insert().get());
            if (input != null) {
                field.argument(GraphQLArgument.newArgument().name("input").type(GraphQLNonNull.nonNull(input)));
            }
            mutation.field(field);
            registry.dataFetcher(FieldCoordinates.coordinates(MUTATION, createField(def)), fetchers.create());
            any = true;
        }
        GraphQLInputObjectType update = access.update().map(grant -> writeInput(def, typeName(def) + "UpdateInput", grant)).orElse(null);
        if (update != null) {
            mutation.field(GraphQLFieldDefinition.newFieldDefinition().name(updateField(def)).type(object)
                    .argument(GraphQLArgument.newArgument().name("id").type(GraphQLNonNull.nonNull(Scalars.GraphQLID)))
                    .argument(GraphQLArgument.newArgument().name("input").type(GraphQLNonNull.nonNull(update))));
            registry.dataFetcher(FieldCoordinates.coordinates(MUTATION, updateField(def)), fetchers.update());
            any = true;
        }
        if (access.delete().isPresent()) {
            mutation.field(GraphQLFieldDefinition.newFieldDefinition().name(deleteField(def)).type(object)
                    .argument(GraphQLArgument.newArgument().name("id").type(GraphQLNonNull.nonNull(Scalars.GraphQLID))));
            registry.dataFetcher(FieldCoordinates.coordinates(MUTATION, deleteField(def)), fetchers.delete());
            any = true;
        }
        return any;
    }

    private static GraphQLObjectType insertResult(CollectionDef def) {
        return GraphQLObjectType.newObject().name(typeName(def) + "_InsertResult")
                .field(GraphQLFieldDefinition.newFieldDefinition().name("affected_rows")
                        .type(GraphQLNonNull.nonNull(Scalars.GraphQLInt)))
                .build();
    }

    /** The fields a role may send: its granted columns minus the ones the engine presets; null when none is left. */
    private static GraphQLInputObjectType writeInput(CollectionDef def, String name, WriteGrant grant) {
        GraphQLInputObjectType.Builder input = GraphQLInputObjectType.newInputObject().name(name);
        boolean any = false;
        for (String field : grant.settable()) {
            input.field(GraphQLInputObjectField.newInputObjectField().name(field)
                    .type(CollectionDef.ID_FIELD.equals(field) ? Scalars.GraphQLID : inputType(def.kindOf(field))));
            any = true;
        }
        return any ? input.build() : null;
    }

    private GraphQLObjectType objectType(CollectionDef def, MaskView view, GraphQLCodeRegistry.Builder registry) {
        GraphQLObjectType.Builder object = GraphQLObjectType.newObject().name(typeName(def));
        for (String field : view.selectable(def)) {
            GraphQLOutputType type = outputType(def.kindOf(field));
            object.field(GraphQLFieldDefinition.newFieldDefinition().name(field)
                    .type(CollectionDef.ID_FIELD.equals(field) ? GraphQLNonNull.nonNull(type) : type));
        }
        def.relations().values().stream()
                .filter(relation -> view.follows(def, catalog.collection(relation.to()).orElseThrow(), relation))
                .forEach(relation -> {
                    object.field(relationField(relation));
                    registry.dataFetcher(FieldCoordinates.coordinates(typeName(def), relation.name()), BY_RESULT_KEY);
                });
        return object.build();
    }

    /** The target is named, not built, so two collections may point at each other. */
    private GraphQLFieldDefinition.Builder relationField(Relation relation) {
        GraphQLOutputType target = GraphQLTypeReference.typeRef(typeName(catalog.collection(relation.to()).orElseThrow()));
        return GraphQLFieldDefinition.newFieldDefinition().name(relation.name())
                .type(relation.list() ? GraphQLNonNull.nonNull(GraphQLList.list(GraphQLNonNull.nonNull(target))) : target);
    }

    private GraphQLInputObjectType whereType(CollectionDef def, MaskView view, Map<FieldKind, GraphQLInputObjectType> filters) {
        GraphQLInputObjectType.Builder where = GraphQLInputObjectType.newInputObject().name(typeName(def) + "Where");
        for (String field : view.filterable(def)) {
            FieldKind kind = def.kindOf(field);
            GraphQLInputObjectType filter = filters.computeIfAbsent(kind, this::filterType);
            where.field(GraphQLInputObjectField.newInputObjectField().name(field).type(filter));
        }
        return where.build();
    }

    private GraphQLInputObjectType filterType(FieldKind kind) {
        GraphQLInputType scalar = inputType(kind);
        GraphQLInputObjectType.Builder filter = GraphQLInputObjectType.newInputObject().name(filterName(kind));
        for (Op op : capabilities.operators(kind)) {
            GraphQLInputType type = switch (op) {
                case IN, NOT_IN -> GraphQLList.list(GraphQLNonNull.nonNull(scalar));
                case IS_NULL -> Scalars.GraphQLBoolean;
                default -> scalar;
            };
            filter.field(GraphQLInputObjectField.newInputObjectField().name(op.graphqlName()).type(type));
        }
        return filter.build();
    }

    private static GraphQLInputObjectType orderByType(CollectionDef def, MaskView view, GraphQLEnumType direction) {
        GraphQLEnumType.Builder fields = GraphQLEnumType.newEnum().name(typeName(def) + "Field");
        view.filterable(def).forEach(fields::value);
        return GraphQLInputObjectType.newInputObject().name(typeName(def) + "OrderBy")
                .field(GraphQLInputObjectField.newInputObjectField().name("field").type(GraphQLNonNull.nonNull(fields.build())))
                .field(GraphQLInputObjectField.newInputObjectField().name("direction").type(direction)
                        .defaultValueProgrammatic("ASC"))
                .build();
    }

    private static String filterName(FieldKind kind) {
        return switch (kind) {
            case STRING -> "StringFilter";
            case OBJECT_ID -> "IdFilter";
            case INT -> "IntFilter";
            case LONG -> "LongFilter";
            case DOUBLE -> "FloatFilter";
            case BOOLEAN -> "BooleanFilter";
            case DATETIME -> "DateTimeFilter";
        };
    }

    private static GraphQLScalarType scalar(FieldKind kind) {
        return switch (kind) {
            case STRING, DATETIME -> Scalars.GraphQLString;
            case OBJECT_ID -> Scalars.GraphQLID;
            case INT -> Scalars.GraphQLInt;
            case LONG -> ExtendedScalars.GraphQLLong;
            case DOUBLE -> Scalars.GraphQLFloat;
            case BOOLEAN -> Scalars.GraphQLBoolean;
        };
    }

    private static GraphQLOutputType outputType(FieldKind kind) {
        return scalar(kind);
    }

    private static GraphQLInputType inputType(FieldKind kind) {
        return scalar(kind);
    }
}
