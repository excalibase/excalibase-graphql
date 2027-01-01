package io.github.excalibase.mongodb;

import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.GraphqlErrorBuilder;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.analysis.MaxQueryDepthInstrumentation;
import graphql.execution.DataFetcherExceptionHandler;
import graphql.execution.DataFetcherExceptionHandlerParameters;
import graphql.execution.DataFetcherExceptionHandlerResult;
import graphql.execution.instrumentation.ChainedInstrumentation;
import graphql.language.OperationDefinition;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.DataFetchingFieldSelectionSet;
import graphql.schema.SelectedField;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.GraphqlErrorShape;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentCollection;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

/**
 * GraphQL over declared MongoDB collections. A request becomes one aggregation pipeline per root field;
 * the caller's row filter is its first stage and their column rules shape both the schema and the projection.
 */
final class MongoQueryEngine implements QueryEngine {

    private static final Logger log = LoggerFactory.getLogger(MongoQueryEngine.class);
    private static final String CALLER = "caller";
    private static final String VIEW = "view";
    /** The scalar level and the collection's own level, on top of the relations a request may follow. */
    private static final int DEPTH_BESIDE_RELATIONS = 2;
    private static final int MAX_CACHED_SCHEMAS = 64;

    private final Catalog catalog;
    private final RowSecurity rows;
    private final ColumnSecurity columns;
    private final WriteSecurity writes;
    private final MongoWrites mutations;
    private final PipelineRunner runner;
    private final Relations relations;
    private final WhereCompiler where;
    private final GraphqlSchemas schemas;
    private final MongoRest restSurface;
    private final MongoOpenApi openApi;
    private final int maxRows;
    private final int maxFields;
    private final int maxHops;
    private final long maxAnswerBytes;
    private final Map<String, GraphQL> engines = new ConcurrentHashMap<>();

    /** What one request may ask for: rows in one list, and fields in one query. */
    record Limits(int maxRows, int maxFields, int maxHops, long maxAnswerBytes) {
        static final int DEFAULT_MAX_HOPS = 2;
        static final long DEFAULT_MAX_ANSWER_BYTES = 8L * 1024 * 1024;

        Limits(int maxRows, int maxFields, int maxHops) {
            this(maxRows, maxFields, maxHops, DEFAULT_MAX_ANSWER_BYTES);
        }

        Limits(int maxRows, int maxFields) {
            this(maxRows, maxFields, DEFAULT_MAX_HOPS);
        }
    }

    MongoQueryEngine(Catalog catalog, RowSecurity rows, ColumnSecurity columns, WriteSecurity writes, PipelineRunner runner,
                     MongoCapabilities capabilities, Limits limits) {
        this.catalog = catalog;
        this.rows = rows;
        this.columns = columns;
        this.writes = writes;
        this.mutations = new MongoWrites(rows, writes, runner);
        this.runner = runner;
        this.relations = new Relations(catalog, rows, runner, limits.maxRows());
        this.where = new WhereCompiler(capabilities);
        this.schemas = new GraphqlSchemas(catalog, capabilities, limits.maxRows());
        this.maxRows = limits.maxRows();
        this.maxFields = limits.maxFields();
        this.maxHops = limits.maxHops();
        this.maxAnswerBytes = limits.maxAnswerBytes();
        this.restSurface = new MongoRest(catalog, capabilities, who -> MaskView.of(catalog, columns, rows, writes, who), this::execute,
                new BulkEngine(mutations, where), limits.maxRows());
        this.openApi = new MongoOpenApi(catalog, capabilities, limits.maxRows());
    }

    @Override
    public Map<String, Object> execute(String query, Map<String, Object> variables, UserContext caller) {
        MaskView view = MaskView.of(catalog, columns, rows, writes, caller);
        ExecutionInput input = ExecutionInput.newExecutionInput()
                .query(query)
                .variables(variables == null ? Map.of() : variables)
                .graphQLContext(Map.of(CALLER, caller, VIEW, view))
                .build();
        return AnswerBudget.forRequest(maxAnswerBytes, () -> bounded(engineFor(view).execute(input)));
    }

    /** An answer built past the limit is dropped whole: the refusal is all the client gets. */
    private static Map<String, Object> bounded(ExecutionResult result) {
        if (!AnswerBudget.answeredOver()) {
            Map<String, Object> answer = result.toSpecification();
            if (!result.getErrors().isEmpty()) {
                answer.put("errors", GraphqlErrorShape.of(result.getErrors()));
            }
            return answer;
        }
        var tooLarge = new AnswerTooLargeException(AnswerBudget.hasWritten());
        var refusal = GraphqlErrorBuilder.newError()
                .message(tooLarge.getMessage())
                .extensions(tooLarge.extensions()).build();
        return ExecutionResult.newExecutionResult().data(null).addError(refusal).build().toSpecification();
    }

    @Override
    public DocumentRestResponse rest(DocumentRestRequest request, UserContext caller) {
        return AnswerBudget.forRequest(maxAnswerBytes, () -> restSurface.handle(request, caller));
    }

    @Override
    public Map<String, Object> openApi(UserContext caller) {
        return openApi.describe(MaskView.of(catalog, columns, rows, writes, caller));
    }

    @Override
    public Optional<ChangeFilter> changes(String collection, UserContext caller) {
        Optional<CollectionDef> def = catalog.collection(collection);
        if (def.isEmpty()) {
            return Optional.empty();
        }
        MaskView view = MaskView.of(catalog, columns, rows, writes, caller);
        if (!view.access(def.get()).read()) {
            return Optional.empty();
        }
        return Optional.of(new DocumentChangeFilter(def.get(), caller, rows, view.selectable(def.get()), view.nulled(def.get())));
    }

    @Override
    public List<DocumentCollection> collections() {
        return CollectionDescriptions.of(catalog);
    }

    @Override
    public boolean healthy() {
        return runner.ping();
    }

    @Override
    public void close() {
        runner.close();
    }

    private GraphQL engineFor(MaskView view) {
        if (engines.size() >= MAX_CACHED_SCHEMAS) {
            engines.clear();
        }
        return engines.computeIfAbsent(view.key(), key -> GraphQL
                .newGraphQL(schemas.build(view, new GraphqlSchemas.Fetchers(this::list, this::byId, this::create, this::update,
                        this::delete)))
                .defaultDataFetcherExceptionHandler(new SafeErrors())
                .instrumentation(new ChainedInstrumentation(List.of(
                        new MaxQueryDepthInstrumentation(maxHops + DEPTH_BESIDE_RELATIONS),
                        new MaxQueryComplexityInstrumentation(maxFields),
                        new AnswerSizeInstrumentation())))
                .build());
    }

    private Object list(DataFetchingEnvironment env) {
        CollectionDef def = collection(env);
        UserContext caller = env.getGraphQlContext().get(CALLER);
        MaskView view = env.getGraphQlContext().get(VIEW);
        Cond user = where.compile(def, view.filterable(def), whereArgument(env));
        ListQuery query = new ListQuery(user, order(orderBy(env)), number(env, "limit", maxRows), number(env, "offset", 0));
        List<Document> stages = PipelineCompiler.list(def, rows.filter(def.name(), caller, Operation.SELECT), query,
                relations.projection(def, view, env.getSelectionSet()), maxRows);
        return relations.rowsOf(def, runner.run(def.name(), stages), env.getSelectionSet(), caller, view);
    }

    private Object byId(DataFetchingEnvironment env) {
        CollectionDef def = collection(env);
        UserContext caller = env.getGraphQlContext().get(CALLER);
        MaskView view = env.getGraphQlContext().get(VIEW);
        List<Document> stages = PipelineCompiler.byId(def, rows.filter(def.name(), caller, Operation.SELECT),
                env.getArgument("id"), relations.projection(def, view, env.getSelectionSet()));
        return one(def, runner.run(def.name(), stages), env, caller, view);
    }

    private Object create(DataFetchingEnvironment env) {
        CollectionDef def = writeCollection(env, GraphqlSchemas::createField);
        UserContext caller = env.getGraphQlContext().get(CALLER);
        Object stored = mutations.insert(def, caller, input(env));
        if (!env.getGraphQlContext().<MaskView>get(VIEW).access(def).read()) {
            return Map.of("affected_rows", 1);
        }
        return readBack(def, caller, env, stored);
    }

    private Object update(DataFetchingEnvironment env) {
        CollectionDef def = writeCollection(env, GraphqlSchemas::updateField);
        UserContext caller = env.getGraphQlContext().get(CALLER);
        Optional<Object> stored = mutations.update(def, caller, env.getArgument("id"), input(env));
        return stored.isEmpty() ? null : readBack(def, caller, env, stored.get());
    }

    private Object delete(DataFetchingEnvironment env) {
        CollectionDef def = writeCollection(env, GraphqlSchemas::deleteField);
        UserContext caller = env.getGraphQlContext().get(CALLER);
        MaskView view = env.getGraphQlContext().get(VIEW);
        Projection projection = relations.projection(def, view, env.getSelectionSet());
        return mutations.delete(def, caller, env.getArgument("id"))
                .map(doc -> one(def, List.of(shape(doc, projection)), env, caller, view)).orElse(null);
    }

    /** The written document as the caller's select permission shows it, or null when that filter does not reach it. */
    private Object readBack(CollectionDef def, UserContext caller, DataFetchingEnvironment env, Object stored) {
        MaskView view = env.getGraphQlContext().get(VIEW);
        List<Document> stages = PipelineCompiler.byId(def, rows.filter(def.name(), caller, Operation.SELECT),
                ValueCodec.formatId(stored), relations.projection(def, view, env.getSelectionSet()));
        return one(def, runner.run(def.name(), stages), env, caller, view);
    }

    /** The first of the documents as a row with its relations filled in, or null when there is none. */
    private Object one(CollectionDef def, List<Document> found, DataFetchingEnvironment env, UserContext caller, MaskView view) {
        return found.isEmpty() ? null
                : relations.rowsOf(def, List.of(found.getFirst()), env.getSelectionSet(), caller, view).getFirst();
    }

    /** A removed document, cut down the way the read pipeline's projection cuts it: masked fields become null. */
    private static Document shape(Document removed, Projection projection) {
        Document shaped = new Document(CollectionDef.MONGO_ID, removed.get(CollectionDef.MONGO_ID));
        projection.select().forEach(field -> shaped.put(CollectionDef.storedName(field), removed.get(CollectionDef.storedName(field))));
        projection.sliced().keySet().forEach(field -> shaped.put(field, removed.get(field)));
        projection.nulled().forEach(field -> shaped.put(field, null));
        return shaped;
    }

    private static Map<String, Object> input(DataFetchingEnvironment env) {
        Map<String, Object> input = env.getArgument("input");
        return input == null ? Map.of() : new LinkedHashMap<>(input);
    }

    private CollectionDef writeCollection(DataFetchingEnvironment env, Function<CollectionDef, String> fieldOf) {
        String field = env.getField().getName();
        return catalog.all().stream().filter(def -> fieldOf.apply(def).equals(field))
                .findFirst().orElseThrow(() -> new IllegalStateException("No collection behind " + field));
    }

    /** An argument sent as an explicit null is the same as one left out. */
    private static int number(DataFetchingEnvironment env, String name, int fallback) {
        Integer value = env.getArgument(name);
        return value == null ? fallback : value;
    }

    private static Map<String, Object> whereArgument(DataFetchingEnvironment env) {
        Map<String, Object> filter = env.getArgument("where");
        return filter == null ? Map.of() : filter;
    }

    private CollectionDef collection(DataFetchingEnvironment env) {
        String field = env.getField().getName();
        return catalog.all().stream().filter(def -> def.name().equals(field) || GraphqlSchemas.byIdField(def).equals(field))
                .findFirst().orElseThrow(() -> new IllegalStateException("No collection behind " + field));
    }

    private static List<Map<String, Object>> orderBy(DataFetchingEnvironment env) {
        List<Map<String, Object>> terms = env.getArgument("orderBy");
        return terms == null ? List.of() : terms;
    }

    private static List<SortKey> order(List<Map<String, Object>> orderBy) {
        List<SortKey> keys = new ArrayList<>();
        for (Map<String, Object> term : orderBy) {
            keys.add(new SortKey(String.valueOf(term.get("field")), !"DESC".equals(term.get("direction"))));
        }
        return keys;
    }

    static Projection projection(CollectionDef def, MaskView view, DataFetchingFieldSelectionSet selection) {
        Set<String> asked = new LinkedHashSet<>();
        for (SelectedField field : selection.getImmediateFields()) {
            asked.add(field.getName());
        }
        Set<String> nulled = new LinkedHashSet<>(view.nulled(def));
        nulled.retainAll(asked);
        Set<String> select = new LinkedHashSet<>(view.selectable(def));
        select.retainAll(asked);
        select.removeAll(nulled);
        return new Projection(select, nulled);
    }

    static Map<String, Object> row(CollectionDef def, Document doc, DataFetchingFieldSelectionSet selection) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (SelectedField field : selection.getImmediateFields()) {
            String name = field.getName();
            if (def.declares(name)) {
                Object stored = doc.get(CollectionDef.storedName(name));
                row.put(name, CollectionDef.ID_FIELD.equals(name) && stored != null ? ValueCodec.formatId(stored) : shown(stored));
            }
        }
        return row;
    }

    static Object shown(Object stored) {
        if (stored instanceof Instant instant) {
            return instant.toString();
        }
        if (stored instanceof ObjectId) {
            return ValueCodec.formatId(stored);
        }
        if (stored instanceof Decimal128 decimal) {
            return decimal.bigDecimalValue().doubleValue();
        }
        return stored;
    }

    /** A refusal of the request shows its message; anything else is logged here and shown as a generic failure. */
    private static final class SafeErrors implements DataFetcherExceptionHandler {
        private static boolean isMutation(DataFetcherExceptionHandlerParameters parameters) {
            return parameters.getDataFetchingEnvironment().getOperationDefinition().getOperation()
                    == OperationDefinition.Operation.MUTATION;
        }

        @Override
        public CompletableFuture<DataFetcherExceptionHandlerResult> handleException(
                DataFetcherExceptionHandlerParameters parameters) {
            Throwable cause = parameters.getException();
            String message = "Internal server error";
            if (cause instanceof AnswerTooLargeException refused) {
                var tooLarge = GraphqlErrorBuilder.newError(parameters.getDataFetchingEnvironment())
                        .message(refused.getMessage()).extensions(refused.extensions()).build();
                return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult().error(tooLarge).build());
            }
            if (Outage.is(cause)) {
                log.warn("MongoDB out of reach: {}", cause.getClass().getSimpleName());
                var unavailable = GraphqlErrorBuilder.newError(parameters.getDataFetchingEnvironment())
                        .message(Outage.message(cause, isMutation(parameters)))
                        .extensions(Map.of("code", Outage.CODE)).build();
                return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult().error(unavailable).build());
            }
            if (NotWritable.is(cause)) {
                log.warn("MongoDB takes no writes now: {}", cause.getClass().getSimpleName());
                DataError refused = DataError.databaseNotWritable();
                var notWritable = GraphqlErrorBuilder.newError(parameters.getDataFetchingEnvironment())
                        .message(refused.message()).extensions(Map.of("code", refused.code())).build();
                return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult().error(notWritable).build());
            }
            if (cause instanceof PermissionEvaluationException refused) {
                log.warn("MongoDB request refused: {}", refused.code());
                return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult().error(GraphqlErrorBuilder
                        .newError(parameters.getDataFetchingEnvironment()).message(refused.getMessage())
                        .extensions(Map.of("code", refused.code())).build()).build());
            }
            if (cause instanceof RequestException) {
                message = cause.getMessage();
            } else if (cause instanceof IllegalArgumentException && String.valueOf(cause.getMessage()).startsWith("Unknown variable")) {
                // a rule needs a session variable the request lacks: the request's fault, not the server's
                log.warn("MongoDB request refused: {}", cause.getMessage());
            } else {
                log.error("MongoDB request failed", cause);
            }
            GraphqlErrorBuilder<?> builder = GraphqlErrorBuilder.newError(parameters.getDataFetchingEnvironment()).message(message);
            if (cause instanceof PermissionCheckException) {
                builder.extensions(Map.of("code", PermissionCheckException.CODE));
            }
            var error = builder.build();
            return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult().error(error).build());
        }
    }
}
