package io.github.excalibase.rest.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.excalibase.SqlDialect;
import io.github.excalibase.compiler.ForeignWrites;
import io.github.excalibase.compiler.KeyedWrites;
import io.github.excalibase.http.Preferences;
import io.github.excalibase.json.JsonFieldOrder;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.errors.DataErrors;
import io.github.excalibase.rest.compiler.RestCursor;
import io.github.excalibase.rest.compiler.RestQueryCompiler;
import io.github.excalibase.rest.service.OpenApiGenerator;
import io.github.excalibase.rest.parser.EmbedParams;
import io.github.excalibase.rest.parser.FilterParser;
import io.github.excalibase.rest.parser.OrderParser;
import io.github.excalibase.rest.parser.SelectParser;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.compiler.WriteRetry;
import io.github.excalibase.compiler.FunctionCall;
import io.github.excalibase.schema.ExposedFunction;
import io.github.excalibase.ArrayColumns;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.SchemaProvider;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.schema.TableAccess;
import io.github.excalibase.security.PermissionCheckFailedException;
import io.github.excalibase.security.PermissionErrors;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.RlsContext;
import io.github.excalibase.security.RlsOp;
import io.github.excalibase.security.SecurityConstants;
import io.github.excalibase.spi.DocumentRestGateway;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.http.Accepts;
import io.github.excalibase.http.Reply;
import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Error;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.Patch;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.exceptions.HttpStatusException;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.inject.Inject;
import io.micronaut.scheduling.annotation.ExecuteOn;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static io.github.excalibase.compiler.SqlKeywords.*;

// Project-scoped: the project lives in the URL path (`/{projectId}/api/v1/…`),
// so RLS always has a project to enforce against — even for anonymous callers.
// JwtAuthFilter reads the projectId from the path; controller methods don't bind it.
@Controller("/{projectId}/api/v1")
@Produces({MediaType.APPLICATION_JSON, "text/csv", "application/vnd.pgrst.object+json", MediaType.ALL})
@ExecuteOn(TaskExecutors.BLOCKING)
public class RestApiController {

    private static final Logger log = LoggerFactory.getLogger(RestApiController.class);
    private static final String IDENT_REGEX = "^[A-Za-z_]\\w{0,62}$";

    /** The logic parameters: each is one group of filters, AND- or OR-joined, possibly negated. */
    private static final List<String> LOGIC_PARAMS = List.of("or", "and", "not.or", "not.and");
    private static final Set<String> CONTAINMENT_OPERATORS = Set.of("cs", "cd", "jsoncontains", "contains",
            "jsoncontained", "containedin", "arraycontains", "arrayhasall");
    private static final Set<String> EMPTY_OPERANDS = Set.of("{}", "[]", "()", "");
    private static final Set<String> RESERVED_PARAMS = Set.of("select", "order", "limit", "offset", "or", "and",
            "not.or", "not.and", "on_conflict", "first", "after");
    private static final MediaType SINGULAR_TYPE = MediaType.of("application/vnd.pgrst.object+json");
    private static final MediaType CSV_TYPE = MediaType.of("text/csv");
    private static final String KEY_ERROR = "error";
    private static final String BAD_REQUEST = "bad_request";
    private static final Set<String> CURSOR_TEXT_STATES = Set.of("42601", "42602", "42704", "42P01", "3F000");
    private static final String PREFER = "Prefer";
    private static final String PREFER_TX_ROLLBACK = "tx=rollback";
    private static final String PREFER_REPRESENTATION = "return=representation";
    private static final String PREFER_MERGE_DUPLICATES = "resolution=merge-duplicates";
    private static final String PREFER_IGNORE_DUPLICATES = "resolution=ignore-duplicates";
    private static final String HDR_PREFERENCE_APPLIED = "Preference-Applied";

    private final SchemaProvider schemaProvider;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper mapper;
    private final int maxRows;
    private final boolean capNestedLists;
    private final boolean strictSelectNames;
    private DocumentRestGateway documents;
    private MeterRegistry meters;

    public RestApiController(SchemaProvider schemaProvider, NamedParameterJdbcTemplate namedJdbc,
                             TransactionTemplate txTemplate, ObjectMapper mapper,
                             @Value("${app.max-rows:30}") int maxRows,
                             @Value("${app.cap-nested-lists:false}") boolean capNestedLists,
                             @Value("${app.rest.strict-select-names:false}") boolean strictSelectNames) {
        this.capNestedLists = capNestedLists;
        this.strictSelectNames = strictSelectNames;
        this.schemaProvider = schemaProvider;
        this.namedJdbc = namedJdbc;
        this.txTemplate = txTemplate;
        this.mapper = mapper;
        this.maxRows = maxRows;
    }

    /** Set when the project is a document database: its REST is answered by the engine, never by SQL. */
    @Inject
    public void serveDocuments(@Nullable DocumentRestGateway gateway) {
        this.documents = gateway;
    }

    @Inject
    public void countRefusals(MeterRegistry registry) {
        this.meters = registry;
    }

    @Get(produces = "application/openapi+json")
    public HttpResponse<Object> openapi(HttpRequest<?> request) {
        if (!Accepts.includes(request, "application", "openapi+json")) {
            throw new HttpStatusException(HttpStatus.NOT_ACCEPTABLE, "Only application/openapi+json is produced");
        }
        Optional<String> documentProject = documentProject(request);
        if (documentProject.isPresent()) {
            return documentProject.get().isEmpty() ? projectNotFound() : documentOpenApi(documentProject.get(), request);
        }
        var principal = getPrincipal(request);
        var schemaInfo = schemaProvider.resolveSchemaInfo(principal);
        return Reply.ok(OpenApiGenerator.generate(schemaInfo, schemaProvider.resolveAccess(principal),
                schemaProvider.resolveDefaultSchema(principal))).contentType(MediaType.of("application/openapi+json"));
    }

    @Get("/{table}")
    public HttpResponse<Object> list(
            @PathVariable String table, @QueryValue @Nullable String select,
            @QueryValue @Nullable String order,
            @QueryValue @Nullable String limit, @QueryValue @Nullable String offset,
            @QueryValue @Nullable String first, @QueryValue @Nullable String after,
            @Header("Accept-Profile") @Nullable String acceptProfile,
            HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        Optional<HttpResponse<Object>> documentAnswer = document(DocumentRestRequest.Method.GET, table, allParams, null, request);
        if (documentAnswer.isPresent()) {
            return documentAnswer.get();
        }

        var resolved = resolveContext(table, acceptProfile, request);
        if (resolved.refusal() != null) return resolved.refusal();
        var ctx = resolved.context();

        var parsed = parseSelectParams(select, order, allParams);
        String accept = request.getHeaders().get("Accept");
        int rowLimit = paging("limit", limit, maxRows);
        int rowOffset = paging("offset", offset, 0);

        if (accept != null && accept.contains("vnd.pgrst.object+json")) {
            return handleSingular(ctx, parsed);
        }
        if (accept != null && accept.contains("text/csv")) {
            return handleCsv(ctx, parsed, rowLimit, rowOffset);
        }
        if (first != null) {
            return handleCursor(ctx, parsed, paging("first", first, maxRows), after, order);
        }
        return handlePaginated(ctx, parsed, rowLimit, rowOffset, preferences(request).countExact());
    }

    private HttpResponse<Object> handleSingular(RequestContext ctx, ParsedParams parsed) {
        var compiled = ctx.compiler().compileSelect(new RestQueryCompiler.SelectQuery(ctx.tableKey(), parsed.columns, parsed.filters, parsed.orConditions, parsed.embeds, parsed.orderSpecs, 2, 0, false));
        return executeInTx(compiled, ctx.scope(parsed.allFilters()), rows -> {
            List<?> data = rowsOf(rows.get("body"), responseShape(ctx, parsed));
            if (data.size() != 1) {
                return Reply.status(HttpStatus.NOT_ACCEPTABLE).contentType(SINGULAR_TYPE)
                        .body(errorBody("not_acceptable", "Expected 1 row, got " + data.size()));
            }
            return Reply.ok().contentType(SINGULAR_TYPE).body(data.get(0));
        });
    }

    private HttpResponse<Object> handleCsv(RequestContext ctx, ParsedParams parsed, int limit, int offset) {
        int clamped = Math.clamp(limit, 1, maxRows);
        var compiled = ctx.compiler().compileSelect(new RestQueryCompiler.SelectQuery(ctx.tableKey(), parsed.columns, parsed.filters, parsed.orConditions, parsed.embeds, parsed.orderSpecs, clamped, offset, false));
        List<String> csvCols = parsed.columns.isEmpty() ? new ArrayList<>(ctx.schemaInfo().getColumns(ctx.tableKey())) : parsed.columns;
        return executeInTx(compiled, ctx.scope(parsed.allFilters()), rows -> limit == 0
                ? Reply.ok().contentType(CSV_TYPE).body((Object) "") : buildCsvResponse(rows, csvCols));
    }

    /**
     * A {@code first} page: see {@link CursorPaging}. {@code pageInfo.endCursor} names the last row shown; where no
     * cursor can be made it is null and {@code pageInfo.cursorRefused} says why.
     */
    private HttpResponse<Object> handleCursor(RequestContext ctx, ParsedParams parsed, int first, String after,
                                              String order) {
        int fetchLimit = ctx.compiler().pageSize(ctx.tableKey(), Math.min(first, maxRows));
        String orderText = order == null ? "" : order;
        List<String> key = CursorPaging.readableKey(ctx.schemaInfo(), ctx.tableKey());
        var query = new RestQueryCompiler.SelectQuery(ctx.tableKey(), parsed.columns, parsed.filters, parsed.orConditions,
                parsed.embeds, parsed.orderSpecs, fetchLimit + 1, 0, false,
                CursorPaging.paging(parsed.orderSpecs, orderText, key, after));
        boolean fromCursor = query.paging().after() != null;
        return executeInTx(ctx.compiler().compileSelect(query), ctx.dialect().exactTextStatement(),
                ctx.scope(parsed.allFilters()), false, rows -> {
            List<JsonNode> data = rowsOf(rows.get("body"), responseShape(ctx, parsed));
            int shown = Math.min(data.size(), fetchLimit);
            ObjectNode pageInfo = mapper.createObjectNode().put("hasNextPage", data.size() > fetchLimit);
            var end = ctx.compiler().pageEnd(query, orderText, rows.get("page_keys"), shown - 1);
            // A JSON tree keeps "endCursor": null; the API's non-null inclusion would drop it from a map.
            if (end.cursor() == null) pageInfo.putNull("endCursor");
            else pageInfo.put("endCursor", end.cursor());
            if (end.refused() != null) pageInfo.put("cursorRefused", end.refused());
            ObjectNode answer = mapper.createObjectNode();
            answer.putArray("data").addAll(data.subList(0, shown));
            answer.set("pageInfo", pageInfo);
            return Reply.ok(answer);
        }, answer -> RestErrors.response(DataError.commitUnknown()), failure -> fromCursor && rejectsCursorText(failure)
                ? Optional.of(Reply.badRequest().body(errorBody(BAD_REQUEST, RestCursor.OTHER_ORDER)))
                : Optional.empty());
    }

    /**
     * Whether a type's input function refused a cursor's text under a state that is not a data exception's:
     * {@code ltree} answers a syntax error, {@code regclass} an unknown name. The engine wrote the rest of the
     * statement, so on a cursor page these are the text's.
     */
    private static boolean rejectsCursorText(Exception failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return CURSOR_TEXT_STATES.contains(sql.getSQLState());
            }
        }
        return false;
    }

    /**
     * A page of rows. {@code limit=0} answers no rows, as PostgREST does; with {@code count=exact} the total
     * is still counted, its range {@code *}.
     */
    private HttpResponse<Object> handlePaginated(RequestContext ctx, ParsedParams parsed, int limit, int offset, boolean count) {
        if (count && !ctx.access().allowsAggregations(ctx.tableKey())) {
            return permissionDenied("Counting rows of " + ctx.tableKey() + " is not permitted");
        }
        // limit=0 still runs the query, so its filters are checked; its rows are not answered.
        int clamped = Math.clamp(limit, 1, maxRows);
        var compiled = ctx.compiler().compileSelect(new RestQueryCompiler.SelectQuery(ctx.tableKey(), parsed.columns, parsed.filters, parsed.orConditions, parsed.embeds, parsed.orderSpecs, clamped, offset, count));
        var resp = executeInTx(compiled, ctx.scope(parsed.allFilters()), rows -> {
            var response = new LinkedHashMap<String, Object>();
            response.put("data", limit == 0 ? List.of() : rowsOf(rows.get("body"), responseShape(ctx, parsed)));
            if (count && rows.containsKey("total_count")) {
                long total = ((Number) rows.get("total_count")).longValue();
                response.put("pagination", Map.of("total", total, "limit", limit == 0 ? 0 : clamped, "offset", offset));
                String range = limit == 0 ? "*" : offset + "-" + ((long) offset + clamped - 1);
                return Reply.ok().header("Content-Range", range + "/" + total).body((Object) response);
            }
            return Reply.ok().body((Object) response);
        });
        return (count && resp != null) ? withHeader(resp, HDR_PREFERENCE_APPLIED, "count=exact") : resp;
    }

    @SuppressWarnings("unchecked")
    @Post("/{table}")
    public HttpResponse<Object> create(
            @PathVariable String table, @Body Object body,
            @Header("Content-Profile") @Nullable String cp,
            @QueryValue("on_conflict") @Nullable String onConflict,
            HttpRequest<?> request) {
        Optional<HttpResponse<Object>> documentAnswer = document(DocumentRestRequest.Method.POST, table, allParams(request), body, request);
        if (documentAnswer.isPresent()) {
            return documentAnswer.get();
        }

        var resolved = resolveContext(table, cp, request);
        if (resolved.refusal() != null) return resolved.refusal();
        var ctx = resolved.context();
        Preferences preferences = preferences(request).requireReadable();
        RestQueryCompiler.Conflict resolution = resolution(preferences);
        List<String> conflictColumns = conflictColumns(ctx, onConflict);

        if (body instanceof List<?> items && !items.stream().allMatch(Map.class::isInstance)) {
            throw new IllegalArgumentException("Body must be a JSON object or an array of objects");
        }
        HttpResponse<Object> overCap = insertOverCap(body, preferences);
        if (overCap != null) return overCap;
        RestQueryCompiler.CompiledResult compiled = switch (body) {
            case List<?> list -> resolution == null
                ? ctx.compiler().compileBulkInsert(ctx.tableKey(), (List<Map<String, Object>>) list)
                : ctx.compiler().compileBulkUpsert(ctx.tableKey(), (List<Map<String, Object>>) list, conflictColumns, resolution);
            case Map<?, ?> map -> {
                var row = (Map<String, Object>) map;
                yield resolution == null
                    ? ctx.compiler().compileInsert(ctx.tableKey(), row)
                    : ctx.compiler().compileUpsert(ctx.tableKey(), row, conflictColumns, resolution);
            }
            default -> null;
        };
        if (compiled == null) return Reply.badRequest().body(errorBody(BAD_REQUEST, "Body must be JSON object or array"));

        return executeDml(compiled, ctx.scope(List.of()), preferences, null, HttpStatus.CREATED, table);
    }

    /**
     * An insert or upsert changes at most the rows it sends, so a cap is judged on them before anything is written.
     * Rows a duplicate would skip count too. Null when the cap holds or none was asked.
     */
    private static HttpResponse<Object> insertOverCap(Object body, Preferences preferences) {
        Integer cap = cap(preferences);
        int sent = body instanceof List<?> rows ? rows.size() : 1;
        if (cap == null || !(body instanceof List<?> || body instanceof Map<?, ?>) || sent <= cap) return null;
        return Reply.badRequest().body(errorBody(BAD_REQUEST, "The request sends more rows than max-affected allows, "
                + "so nothing was written. Send fewer rows per request, or raise max-affected"));
    }

    /** The columns an upsert merges on: {@code on_conflict}'s, each a column of the table, else the primary key. */
    private static List<String> conflictColumns(RequestContext ctx, String onConflict) {
        if (onConflict == null || onConflict.isBlank()) return ctx.schemaInfo().getPrimaryKeys(ctx.tableKey());
        List<String> columns = Arrays.stream(onConflict.split(",")).map(String::trim).toList();
        Set<String> known = ctx.schemaInfo().getColumns(ctx.tableKey());
        columns.stream().filter(column -> !known.contains(column)).findFirst().ifPresent(column -> {
            throw new IllegalArgumentException("Unknown on_conflict column '" + column + "' on " + ctx.tableKey());
        });
        return columns;
    }

    /** What the {@code resolution} preference asks of a duplicate key; null when it asks nothing. Both is refused. */
    private static RestQueryCompiler.Conflict resolution(Preferences preferences) {
        boolean merge = preferences.mergeDuplicates();
        boolean ignore = preferences.ignoreDuplicates();
        if (merge && ignore) {
            throw new IllegalArgumentException("Prefer asks for both resolution=merge-duplicates and "
                    + "resolution=ignore-duplicates; send one");
        }
        if (merge) return RestQueryCompiler.Conflict.MERGE;
        return ignore ? RestQueryCompiler.Conflict.IGNORE : null;
    }

    /** A query function with its arguments as query parameters; the other parameters read its rows. */
    @Get("/rpc/{function}")
    public HttpResponse<Object> rpcGet(
            @PathVariable String function,
            @Header("Accept-Profile") @Nullable String profile,
            HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        return rpc(function, profile, allParams, null, request);
    }

    /** Any tracked function, with its arguments as a JSON object; query parameters read its rows. */
    @Post("/rpc/{function}")
    public HttpResponse<Object> rpcPost(
            @PathVariable String function,
            @Body @Nullable Map<String, Object> body,
            @Header("Content-Profile") @Nullable String profile,
            HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        return rpc(function, profile, allParams, body == null ? Map.of() : body, request);
    }

    /**
     * Calls a tracked function the caller may call (404 otherwise, as for a function that does not
     * exist); a mutation function answers only POST. Its rows obey the return table's select permission,
     * and the request's filters, select, order, limit and offset apply to them. The function body runs
     * with the database privileges of the engine's connection, or of its owner when SECURITY DEFINER.
     *
     * @param body the arguments of a POST, or null for a GET, whose arguments are query parameters
     */
    private HttpResponse<Object> rpc(String function, String profile, Map<String, List<String>> allParams,
                                       Map<String, Object> body, HttpRequest<?> request) {
        // The name is spliced into SQL: anything but an identifier names no function.
        if (!function.matches(IDENT_REGEX)) return notFound();
        var principal = getPrincipal(request);
        String schema = resolveSchema(profile, principal);
        if (schema == null) return notFound();
        Optional<ExposedFunction> found = schemaProvider.resolveFunctions(principal).named(schema + DOT + function);
        var dialect = schemaProvider.resolveDialect(principal);
        if (!dialect.supportsFunctions()) {
            throw new IllegalArgumentException("Functions are not supported on " + dialect.databaseName());
        }
        if (found.isEmpty()) return notFound();
        ExposedFunction callable = found.get();
        if (body == null && callable.operation() == ExposedFunction.Operation.MUTATION) {
            return Reply.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST")
                    .body(errorBody("method_not_allowed", function + " changes data: call it with POST"));
        }
        Preferences preferences = preferences(request).requireReadable();
        if (preferences.capped()) {
            throw new IllegalArgumentException("Prefer: max-affected is not supported on a function call, so nothing"
                    + " was run. Send the request without it.");
        }
        Map<String, Object> arguments = new LinkedHashMap<>();
        Map<String, List<String>> readParams = new LinkedHashMap<>(allParams);
        if (body == null) {
            callable.arguments().forEach(argument -> {
                if (readParams.containsKey(argument.name())) {
                    arguments.put(argument.name(), readParams.remove(argument.name()).getFirst());
                }
            });
        } else {
            arguments.putAll(body);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        String call = FunctionCall.sql(callable, arguments, RlsContext.sessionVariables(), dialect, params);
        var parsed = parseSelectParams(first(readParams, "select"), first(readParams, "order"), readParams);
        var compiler = new RestQueryCompiler(schemaProvider.resolveSchemaInfo(principal), dialect, schema, maxRows,
                schemaProvider.resolveAccess(principal), capNestedLists);
        var query = new RestQueryCompiler.SelectQuery(callable.returnTable(), parsed.columns, parsed.filters,
                parsed.orConditions, parsed.embeds, parsed.orderSpecs,
                Math.clamp(paging("limit", first(readParams, "limit"), maxRows), 1, maxRows),
                paging("offset", first(readParams, "offset"), 0), false);
        var compiled = compiler.compileFunctionSelect(query, call, params, !callable.returnsSet());
        ErrorScope scope = new ErrorScope(dialect, parsed.allFilters(), List.of(),
                callable.operation() == ExposedFunction.Operation.MUTATION);
        boolean trial = preferences.rollback();
        return executeCallInTx(compiled, scope, trial, rows -> {
            HttpResponse<Object> answer = callAnswer(rowsOf(rows.get("body"), parsed.columns), callable.returnsSet());
            return trial ? withHeader(answer, HDR_PREFERENCE_APPLIED, PREFER_TX_ROLLBACK) : answer;
        });
    }

    private HttpResponse<Object> callAnswer(List<?> data, boolean returnsSet) {
        if (returnsSet) return Reply.ok(Map.of("data", data));
        // A JSON tree keeps "data": null; the API's non-null inclusion would drop it from a map.
        ObjectNode single = mapper.createObjectNode();
        single.set("data", data.isEmpty() ? NullNode.getInstance() : mapper.valueToTree(data.getFirst()));
        return Reply.ok(single);
    }

    /** A count such as {@code limit} or {@code offset}: a non-negative 32-bit integer, else the request is refused. */
    private static int paging(String name, String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed >= 0) return parsed;
        } catch (NumberFormatException _) {
            // refused below with the parameter named, never the parser's message
        }
        throw new IllegalArgumentException("Invalid " + name + ": must be a non-negative integer");
    }

    @Patch("/{table}")
    public HttpResponse<Object> update(@PathVariable String table, @Body Map<String, Object> body,
            @Header("Content-Profile") @Nullable String cp, HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        return mutate(table, body, cp, allParams, request);
    }

    @Put("/{table}")
    public HttpResponse<Object> replace(@PathVariable String table, @Body Map<String, Object> body,
            @Header("Content-Profile") @Nullable String cp, HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        return mutate(table, body, cp, allParams, request);
    }

    @Delete("/{table}")
    public HttpResponse<Object> delete(@PathVariable String table,
            @Header("Content-Profile") @Nullable String cp, HttpRequest<?> request) {
        Map<String, List<String>> allParams = allParams(request);
        Optional<HttpResponse<Object>> documentAnswer = document(DocumentRestRequest.Method.DELETE, table, allParams, null, request);
        if (documentAnswer.isPresent()) {
            return documentAnswer.get();
        }

        var resolved = resolveContext(table, cp, request);
        if (resolved.refusal() != null) return resolved.refusal();
        var ctx = resolved.context();
        var logic = refuseLogicGroups(allParams);
        if (logic != null) return logic;
        var filters = parseFilters(allParams);
        if (filters.isEmpty()) return Reply.badRequest().body(errorBody(BAD_REQUEST, "At least one filter is required"));
        var emptyContainment = refuseEmptyContainment(filters, ctx.schemaInfo(), ctx.tableKey());
        if (emptyContainment != null) return emptyContainment;
        if (filters.stream().allMatch(RestApiController::passesEveryRow)) {
            return Reply.badRequest().body(errorBody(BAD_REQUEST, "PATCH, PUT or DELETE needs a filter that narrows the rows"));
        }

        Preferences preferences = preferences(request).requireReadable();
        return executeDml(ctx.compiler().compileDelete(ctx.tableKey(), filters), ctx.scope(filters), preferences,
                cap(preferences), HttpStatus.OK, null);
    }


    private HttpResponse<Object> mutate(String table, Map<String, Object> body, String cp, Map<String, List<String>> allParams, HttpRequest<?> request) {
        Optional<HttpResponse<Object>> documentAnswer = document(DocumentRestRequest.Method.PATCH, table, allParams, body, request);
        if (documentAnswer.isPresent()) {
            return documentAnswer.get();
        }
        var resolved = resolveContext(table, cp, request);
        if (resolved.refusal() != null) return resolved.refusal();
        var ctx = resolved.context();
        var logic = refuseLogicGroups(allParams);
        if (logic != null) return logic;
        var filters = parseFilters(allParams);
        if (filters.isEmpty()) return Reply.badRequest().body(errorBody(BAD_REQUEST, "At least one filter is required"));
        var emptyContainment = refuseEmptyContainment(filters, ctx.schemaInfo(), ctx.tableKey());
        if (emptyContainment != null) return emptyContainment;
        if (filters.stream().allMatch(RestApiController::passesEveryRow)) {
            return Reply.badRequest().body(errorBody(BAD_REQUEST, "PATCH, PUT or DELETE needs a filter that narrows the rows"));
        }

        Preferences preferences = preferences(request).requireReadable();
        return executeDml(ctx.compiler().compileUpdate(ctx.tableKey(), body, filters), ctx.scope(filters), preferences,
                cap(preferences), HttpStatus.OK, null);
    }

    /** A document database describes its own collections: only those the caller may reach, as the engine serves them. */
    private HttpResponse<Object> documentOpenApi(String project, HttpRequest<?> request) {
        DocumentRestResponse answer = documents.openApi(project, getPrincipal(request));
        var response = Reply.status(answer.status());
        if (answer.status() == HttpStatus.OK.getCode()) {
            response = response.contentType(MediaType.of("application/openapi+json"));
        }
        return answer.body() == null ? response : response.body(answer.body());
    }

    /**
     * A document database answers REST itself: the engine reads the call, applies the permission document and replies.
     * Empty when the project's calls are SQL's.
     */
    private Optional<HttpResponse<Object>> document(DocumentRestRequest.Method method, String collection,
                                                    Map<String, List<String>> params, Object body,
                                                    HttpRequest<?> request) {
        Optional<String> project = documentProject(request);
        if (project.isEmpty()) {
            return Optional.empty();
        }
        if (project.get().isEmpty()) {
            return Optional.of(projectNotFound());
        }
        Preferences preferences = preferences(request);
        DocumentRestResponse answer = documents.handle(project.get(),
                new DocumentRestRequest(method, collection, params, body, preferences.representation(),
                        preferences.holdsBack().orElse(null)),
                getPrincipal(request));
        var response = Reply.status(answer.status());
        if (answer.retryAfterSeconds() != null) {
            response.header("Retry-After", Integer.toString(answer.retryAfterSeconds()));
        }
        return Optional.of(answer.body() == null ? response : response.body(answer.body()));
    }

    /**
     * The project whose call the document gateway answers, empty when SQL answers it. The project is the one the filters
     * checked and set on the request, never one read from the path here; a call with none is the empty name, refused.
     */
    private Optional<String> documentProject(HttpRequest<?> request) {
        if (documents == null) {
            return Optional.empty();
        }
        String checked = request.getAttribute(SecurityConstants.PROJECT_ATTR, String.class).orElse(null);
        if (checked == null) {
            return Optional.of("");
        }
        return documents.serves(checked) ? Optional.of(checked) : Optional.empty();
    }

    private static HttpResponse<Object> projectNotFound() {
        return Reply.status(HttpStatus.NOT_FOUND).body(PermissionErrors.restBody("project_not_found", "Project not found"));
    }

    private static HttpResponse<Object> permissionDenied(String message) {
        return Reply.status(HttpStatus.FORBIDDEN)
                .body(PermissionErrors.restBody(PermissionErrors.PERMISSION_DENIED, message));
    }

    private static HttpResponse<Object> checkFailed(PermissionCheckFailedException failed) {
        return Reply.status(HttpStatus.FORBIDDEN)
                .body(PermissionErrors.restBody(failed.code(), failed.getMessage()));
    }

    /** A permission expression that cannot apply to this request: its code, never a guessed answer. */
    @Error(exception = PermissionEvaluationException.class)
    public HttpResponse<Object> permissionEvaluationFailed(PermissionEvaluationException e) {
        return Reply.badRequest().body(PermissionErrors.restBody(e.code(), e.getMessage()));
    }

    /** A request the engine refused before it ran: a column it may not write, a malformed value. */
    @Error(exception = DataErrorException.class)
    public HttpResponse<Object> dataError(DataErrorException e) {
        return RestErrors.response(e.error());
    }

    /** The transaction could not begin because the project's database cannot be reached (a paused or stopped one). */
    @Error(exception = CannotCreateTransactionException.class)
    public HttpResponse<Object> databaseUnreachable(CannotCreateTransactionException e) {
        log.warn("rest_database_unreachable: {}", e.getMessage());
        return RestErrors.databaseUnreachable(e);
    }

    /** A commit that failed: when the connection was lost it, the write's outcome is unknown, never a retryable 503. */
    @Error(exception = TransactionSystemException.class)
    public HttpResponse<Object> transactionFailed(TransactionSystemException e) {
        return transactionFailure(e);
    }

    /** The JDBC transaction manager reports a failed commit as a data access failure of its own. */
    @Error(exception = DataAccessException.class)
    public HttpResponse<Object> dataAccessFailed(DataAccessException e) {
        return transactionFailure(e);
    }

    private HttpResponse<Object> transactionFailure(Exception e) {
        log.error("rest_transaction_failed", e);
        return DataErrors.describe(e, null).map(RestErrors::response)
                .orElseGet(() -> Reply.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of(KEY_ERROR, "Mutation execution failed", "code", "internal_error")));
    }

    /** A database with no REST surface yet (a document database): refused as not implemented, never answered from nothing. */
    @Error(exception = SurfaceNotServedException.class)
    public HttpResponse<Object> surfaceNotServed(SurfaceNotServedException e) {
        return Reply.status(HttpStatus.NOT_IMPLEMENTED).body(PermissionErrors.restBody(SurfaceNotServedException.CODE, e.getMessage()));
    }

    /** A request naming a column, operator or shape this caller's schema does not have. */
    @Error(exception = IllegalArgumentException.class)
    public HttpResponse<Object> badRequest(IllegalArgumentException e) {
        return Reply.badRequest().body(errorBody(BAD_REQUEST, e.getMessage()));
    }

    @FunctionalInterface
    private interface QueryResultHandler {
        HttpResponse<Object> handle(Map<String, Object> rows);
    }

    /**
     * What a failure is judged against: the dialect that reads its error, the filters that may name its column;
     * and the order a written row's fields are represented in.
     */
    private record ErrorScope(SqlDialect dialect, List<RestQueryCompiler.FilterSpec> filters, List<String> keys,
                              boolean writes) {
        ErrorScope(SqlDialect dialect, List<RestQueryCompiler.FilterSpec> filters) {
            this(dialect, filters, List.of(), false);
        }
    }

    private HttpResponse<Object> executeInTx(RestQueryCompiler.CompiledResult compiled, ErrorScope scope,
                                               QueryResultHandler handler) {
        return executeInTx(compiled, scope, false, handler, answer -> answer);
    }

    /** A function call may write, so a commit it lost is of unknown outcome, never the answer it computed. */
    private HttpResponse<Object> executeCallInTx(RestQueryCompiler.CompiledResult compiled, ErrorScope scope,
                                                   boolean trial, QueryResultHandler handler) {
        return executeInTx(compiled, scope, trial, handler, answer -> RestErrors.response(DataError.commitUnknown()));
    }

    private HttpResponse<Object> executeInTx(RestQueryCompiler.CompiledResult compiled, ErrorScope scope,
                                               boolean trial, QueryResultHandler handler,
                                               UnaryOperator<HttpResponse<Object>> commitLost) {
        return executeInTx(compiled, Optional.empty(), scope, trial, handler, commitLost, failure -> Optional.empty());
    }

    /**
     * {@code before}: a statement of the engine's own to run first, in the same transaction. {@code refused}: what a
     * failure of the compiled statement is answered with, where not as any other.
     */
    private HttpResponse<Object> executeInTx(RestQueryCompiler.CompiledResult compiled, Optional<String> before,
                                             ErrorScope scope,
                                             boolean trial, QueryResultHandler handler,
                                             UnaryOperator<HttpResponse<Object>> commitLost,
                                             Function<Exception, Optional<HttpResponse<Object>>> refused) {
        return inTransaction(status -> {
            try {
                before.ifPresent(sql -> namedJdbc.getJdbcOperations().queryForObject(sql, String.class));
                var rows = namedJdbc.queryForMap(compiled.sql(), new MapSqlParameterSource(compiled.params()));
                if (trial) status.setRollbackOnly();
                return handler.handle(rows);
            } catch (Exception e) {
                status.setRollbackOnly();
                var answered = refused.apply(e);
                if (answered.isPresent()) return answered.get();
                return scope.writes()
                        ? RestErrors.ofWrite(e, scope.dialect(), scope.filters(), "Query execution failed", meters)
                        : RestErrors.of(e, scope.dialect(), scope.filters(), "Query execution failed", meters);
            }
        }, commitLost, rollbackLost(trial));
    }

    /**
     * What is answered when a transaction's rollback failed. A refusal stands, nothing was committed. A trial that
     * would have been answered as done is answered as an outage: its end was not seen.
     */
    private static UnaryOperator<HttpResponse<Object>> rollbackLost(boolean trial) {
        return answer -> trial && answer.code() < HttpStatus.BAD_REQUEST.getCode()
                ? RestErrors.response(DataError.projectUnavailable()) : answer;
    }

    private HttpResponse<Object> executeDml(RestQueryCompiler.CompiledResult compiled, ErrorScope scope,
                                              Preferences preferences, Integer maxAffected, HttpStatus successStatus,
                                              String table) {
        Dml dml = new Dml(compiled, scope, preferences, maxAffected, successStatus, table);
        return executeDml(dml, new WriteRetry.Run());
    }

    /** Runs the mutation, and again after a pause each time it lost a lock; {@link WriteRetry} bounds the tries. */
    private HttpResponse<Object> executeDml(Dml dml, WriteRetry.Run run) {
        Optional<HttpResponse<Object>> answer = executeDmlOnce(dml, run);
        if (answer.isPresent()) return answer.get();
        if (run.pause()) return executeDml(dml, run);
        return mutationFailed(run.lastFailure(), dml);
    }

    /** One mutation as the request made it. */
    private record Dml(RestQueryCompiler.CompiledResult compiled, ErrorScope scope, Preferences preferences,
                       Integer maxAffected, HttpStatus successStatus, String table) {}

    /** One transaction; empty when it lost a lock to a concurrent request, was rolled back, and may run again. */
    private Optional<HttpResponse<Object>> executeDmlOnce(Dml dml, WriteRetry.Run run) {
        try {
            return executeDmlTransaction(dml, run);
        } catch (DataAccessException e) {
            // Only the commit throws here: a lost lock runs again; a refused commit (a key checked at COMMIT) is
            // answered in the database's own words, as a refused statement is.
            if (WriteRetry.isLockConflict(e) && run.canRetry(e)) return Optional.empty();
            return Optional.of(mutationFailed(e, dml));
        }
    }

    private Optional<HttpResponse<Object>> executeDmlTransaction(Dml dml, WriteRetry.Run run) {
        return inTransaction(status -> {
            try {
                // Without rows asked for, the write answers only their number: they are never gathered.
                boolean represent = dml.preferences().representation();
                if (dml.compiled().write() != null) {
                    // A trial or a cap judged after the write needs it undone: refused first where it cannot be.
                    KeyedWrites.requireUndoable(namedJdbc.getJdbcOperations(), List.of(dml.compiled().write()),
                            dml.preferences().rollback() || dml.maxAffected() != null);
                }
                Written written = executeDmlQuery(dml.compiled(), represent, dml.maxAffected() != null);
                HttpResponse<Object> overflow = checkMaxAffected(written.rows(), dml.maxAffected(), status);
                if (overflow != null) return Optional.of(overflow);
                if (dml.preferences().rollback()) status.setRollbackOnly();
                return Optional.of(buildDmlResponse(written.answer(), dml));
            } catch (Exception e) {
                status.setRollbackOnly();
                return dmlFailed(e, dml, run);
            }
        }, answer -> Optional.of(RestErrors.response(DataError.commitUnknown())),
                answer -> answer.map(rollbackLost(dml.preferences().rollback())));
    }

    /**
     * Runs {@code body} in a transaction. When the answer was already made and only the transaction's end failed on a
     * connection that is gone, {@code rollbackLost} judges the answer if the transaction was being rolled back anyway
     * (the write never happened); if it was being committed, the outcome is unknown and {@code commitLost} says so. A failure before an
     * answer existed is the caller's to map.
     */
    private <T> T inTransaction(Function<TransactionStatus, T> body,
                                UnaryOperator<T> commitLost, UnaryOperator<T> rollbackLost) {
        AtomicReference<T> answer = new AtomicReference<>();
        AtomicBoolean rolledBack = new AtomicBoolean();
        try {
            return txTemplate.execute(status -> {
                T made = body.apply(status);
                answer.set(made);
                rolledBack.set(status.isRollbackOnly());
                return made;
            });
        } catch (TransactionSystemException e) {
            T made = answer.get();
            if (made == null) {
                throw e;
            }
            log.warn("rest_transaction_end_failed rolledBack={}: {}", rolledBack.get(), e.getMessage());
            return rolledBack.get() ? rollbackLost.apply(made) : commitLost.apply(made);
        } catch (DataAccessException e) {
            // A rollback that failed is reported this way (a driver that dropped its connection over a refused
            // answer). Nothing was committed. A commit that failed is the caller's to map.
            T made = answer.get();
            if (made == null || !rolledBack.get()) {
                throw e;
            }
            log.warn("rest_transaction_rollback_failed: {}", e.getMessage());
            return rollbackLost.apply(made);
        }
    }

    /** The answer to a failed mutation; empty when it lost a lock and may run again. */
    private Optional<HttpResponse<Object>> dmlFailed(Exception e, Dml dml, WriteRetry.Run run) {
        Optional<PermissionCheckFailedException> failed = PermissionCheckFailedException.find(e);
        if (failed.isPresent()) {
            return Optional.of(checkFailed(failed.get()));
        }
        Optional<String> foreign = ForeignWrites.refusal(e);
        if (foreign.isPresent()) {
            return Optional.of(Reply.badRequest().body(errorBody(BAD_REQUEST, foreign.get())));
        }
        if (e instanceof IllegalArgumentException refused) {
            return Optional.of(Reply.badRequest().body(errorBody(BAD_REQUEST, refused.getMessage())));
        }
        if (run.canRetry(e)) {
            return Optional.empty();
        }
        return Optional.of(mutationFailed(e, dml));
    }

    private HttpResponse<Object> mutationFailed(Exception e, Dml dml) {
        return RestErrors.ofWrite(e, dml.scope().dialect(), dml.scope().filters(), "Mutation execution failed",
                    meters);
    }

    /** A write's answer (the rows shown, or their number) and, when a cap asks, how many rows it wrote. */
    private record Written(String answer, long rows) {}

    private Written executeDmlQuery(RestQueryCompiler.CompiledResult compiled, boolean represent, boolean capped)
            throws SQLException {
        if (compiled.write() != null) {
            AtomicLong changed = new AtomicLong();
            String answer = compiled.write().run(namedJdbc, represent, changed::set);
            return new Written(answer, changed.get());
        }
        String shown = capped ? compiled.countedSql() : compiled.sql();
        String asked = represent ? shown : compiled.countSql();
        var params = new MapSqlParameterSource(compiled.params());
        String write = ForeignWrites.judged(asked, compiled.params(),
                (sql, values) -> namedJdbc.queryForObject(sql, values, String.class));
        if (represent && capped) {
            List<Written> counted = namedJdbc.query(write, params,
                    (row, number) -> new Written(row.getString(1), row.getLong(2)));
            return counted.isEmpty() ? new Written(null, 0) : counted.getFirst();
        }
        List<String> rows = namedJdbc.queryForList(write, params, String.class);
        String answer = rows.isEmpty() ? null : rows.get(0);
        return new Written(answer, represent || answer == null ? 0 : Long.parseLong(answer));
    }

    private HttpResponse<Object> checkMaxAffected(long affected, Integer maxAffected, TransactionStatus status) {
        if (maxAffected != null && affected > maxAffected) {
            status.setRollbackOnly();
            return Reply.badRequest().body(errorBody(BAD_REQUEST, "Affected rows exceed max-affected limit"));
        }
        return null;
    }

    private HttpResponse<Object> buildDmlResponse(String json, Dml dml) {
        Preferences preferences = dml.preferences();
        HttpStatus successStatus = dml.successStatus();
        String table = dml.table();
        List<String> keys = dml.scope().keys();
        List<String> applied = new ArrayList<>();
        if (preferences.rollback()) applied.add(PREFER_TX_ROLLBACK);
        if (successStatus == HttpStatus.CREATED) {
            if (preferences.mergeDuplicates()) applied.add(PREFER_MERGE_DUPLICATES);
            if (preferences.ignoreDuplicates()) applied.add(PREFER_IGNORE_DUPLICATES);
        }
        boolean returnRepresentation = preferences.representation();
        HttpResponse<Object> resp;
        if (returnRepresentation) {
            applied.add(PREFER_REPRESENTATION);
            var builder = Reply.status(successStatus);
            if (successStatus == HttpStatus.CREATED && table != null) {
                builder.header("Location", "/api/v1/" + table);
            }
            // A written row the role may not read is not represented: an empty array, never the row.
            resp = builder.body(Map.of("data", json == null ? List.of() : parseJson(json, keys)));
        } else {
            resp = Reply.status(successStatus).body(null);
        }
        return applied.isEmpty() ? resp : withHeader(resp, HDR_PREFERENCE_APPLIED, String.join(", ", applied));
    }

    private HttpResponse<Object> buildCsvResponse(Map<String, Object> rows, List<String> cols) {
        List<JsonNode> data = parseJsonList(rows.get("body"));
        if (data.isEmpty()) return Reply.ok().contentType(CSV_TYPE).body((Object) "");
        StringBuilder csv = new StringBuilder();
        csv.append(String.join(",", cols)).append("\n");
        for (JsonNode row : data) {
            csv.append(cols.stream()
                    .map(col -> csvEscape(csvValue(row.get(col))))
                    .collect(Collectors.joining(","))).append("\n");
        }
        return Reply.ok().contentType(CSV_TYPE).body((Object) csv.toString());
    }

    /** A NULL is an empty field; text is its own characters, anything else its JSON. */
    private static String csvValue(JsonNode value) {
        if (value == null || value.isNull()) return "";
        return value.isValueNode() ? value.asText() : value.toString();
    }

    private static String csvEscape(String value) {
        String escaped = value.replace("\"", "\"\"");
        return "\"" + escaped + "\"";
    }


    private record RequestContext(String tableKey, RestQueryCompiler compiler, SchemaInfo schemaInfo,
                                  TableAccess access, SqlDialect dialect) {
        ErrorScope scope(List<RestQueryCompiler.FilterSpec> filters) {
            return new ErrorScope(dialect, filters, new ArrayList<>(schemaInfo.getColumns(tableKey)), false);
        }
    }

    /** The request's table, or the refusal the caller gets instead. */
    private record Resolved(RequestContext context, HttpResponse<Object> refusal) {}

    private record ParsedParams(List<String> columns, List<RestQueryCompiler.FilterSpec> filters,
                                List<RestQueryCompiler.OrCondition> orConditions, List<RestQueryCompiler.EmbedSpec> embeds,
                                List<RestQueryCompiler.OrderBySpec> orderSpecs) {
        /** Every filter the request names, the {@code or} conditions included. */
        List<RestQueryCompiler.FilterSpec> allFilters() {
            List<RestQueryCompiler.FilterSpec> all = new ArrayList<>(filters);
            orConditions.forEach(or -> all.addAll(or.conditions()));
            return all;
        }
    }

    private ParsedParams parseSelectParams(String select, String order, Map<String, List<String>> allParams) {
        var selectResult = SelectParser.parse(select, strictSelectNames);
        Set<String> embedPaths = EmbedParams.paths(selectResult.embeds());
        Map<String, List<String>> filterParams = new LinkedHashMap<>(allParams);
        filterParams.keySet().removeIf(param -> EmbedParams.isEmbedParam(param, embedPaths));
        return new ParsedParams(
            selectResult.columns(),
            parseFilters(filterParams),
            parseOrConditions(allParams),
            selectResult.embeds().stream().map(embed -> toCompilerEmbed(embed, "", allParams)).toList(),
            OrderParser.parse(order).stream().map(o -> new RestQueryCompiler.OrderBySpec(o.column(), o.direction(), o.nulls())).toList());
    }

    /**
     * Resolves the table this request addresses. A table the caller cannot select is absent from
     * their schema and answers 404, like one that does not exist, except to a POST when the caller may
     * insert into it; on a table they can see, a method whose operation they hold no permission for
     * answers 403 {@code permission_denied}.
     */
    private Resolved resolveContext(String table, String profileHeader, HttpRequest<?> request) {
        var principal = getPrincipal(request);
        String schema = resolveSchema(profileHeader, principal);
        if (schema == null) return new Resolved(null, notFound());
        String tableKey = schema + DOT + table;
        var schemaInfo = schemaProvider.resolveSchemaInfo(principal);
        boolean insertOnly = schemaInfo.isWriteOnlyTable(tableKey) && "POST".equals(request.getMethodName());
        if (!schemaInfo.hasTable(tableKey) && !insertOnly) return new Resolved(null, notFound());
        TableAccess access = schemaProvider.resolveAccess(principal);
        if (!permitsMethod(access, tableKey, request)) {
            return new Resolved(null, permissionDenied(request.getMethodName() + " is not permitted on " + table));
        }
        SqlDialect dialect = schemaProvider.resolveDialect(principal);
        var compiler = new RestQueryCompiler(schemaInfo, dialect, schema, maxRows, access, capNestedLists);
        return new Resolved(new RequestContext(tableKey, compiler, schemaInfo, access, dialect), null);
    }

    /**
     * Maps the HTTP method onto the operation it performs. A POST carrying
     * {@code Prefer: resolution=merge-duplicates} upserts, which rewrites existing
     * rows, so it needs UPDATE as well as INSERT.
     */
    private boolean permitsMethod(TableAccess access, String tableKey, HttpRequest<?> request) {
        return switch (request.getMethodName()) {
            case "POST" -> access.permits(tableKey, RlsOp.INSERT)
                    && (!preferences(request).mergeDuplicates()
                        || access.permits(tableKey, RlsOp.UPDATE));
            case "PATCH", "PUT" -> access.permits(tableKey, RlsOp.UPDATE);
            case "DELETE" -> access.permits(tableKey, RlsOp.DELETE);
            default -> access.permits(tableKey, RlsOp.SELECT);
        };
    }

    private String resolveSchema(String header, Principal principal) {
        return RequestedSchema.resolve(schemaProvider, header, principal);
    }

    /** Every {@code Prefer} line of the request: one that is overlooked saves what the caller asked not to save. */
    private static Preferences preferences(HttpRequest<?> request) {
        return Preferences.read(request.getHeaders().getAll(PREFER));
    }

    /** The caller's cap on a write, or null when none was asked. */
    private static Integer cap(Preferences preferences) {
        OptionalInt cap = preferences.maxAffected();
        return cap.isPresent() ? cap.getAsInt() : null;
    }

    private static HttpResponse<Object> withHeader(HttpResponse<Object> resp, String name, String value) {
        return Reply.withHeader(resp, name, value);
    }

    private static HttpResponse<Object> notFound() { return Reply.status(HttpStatus.NOT_FOUND).body(errorBody("not_found", "Not found")); }

    private Principal getPrincipal(HttpRequest<?> request) {
        return (Principal) request.getAttribute(SecurityConstants.PRINCIPAL_ATTR).orElse(null);
    }

    /** Every value of each query parameter, in the order the request sent them. */
    private static Map<String, List<String>> allParams(HttpRequest<?> request) {
        Map<String, List<String>> params = new LinkedHashMap<>();
        request.getParameters().forEach((name, values) -> {
            if (!values.isEmpty()) params.put(name, List.copyOf(values));
        });
        return params;
    }

    /** The first value of {@code name}, or null: the parameters that take one value (select, order, limit). */
    private static String first(Map<String, List<String>> params, String name) {
        List<String> values = params.get(name);
        return values == null ? null : values.getFirst();
    }

    private List<RestQueryCompiler.FilterSpec> parseFilters(Map<String, List<String>> allParams) {
        List<RestQueryCompiler.FilterSpec> filters = new ArrayList<>();
        for (var entry : allParams.entrySet()) {
            if (RESERVED_PARAMS.contains(entry.getKey())) continue;
            // Every value is a filter, ANDed: ?created=gte.X&created=lt.Y is a range.
            for (String value : entry.getValue()) {
                var parsed = FilterParser.parse(entry.getKey(), value);
                filters.add(new RestQueryCompiler.FilterSpec(parsed.column(), parsed.operator(), parsed.value(), parsed.negated()));
            }
        }
        return filters;
    }

    /**
     * A containment of an empty list or object narrows nothing, so a write scoped by one is refused rather than
     * reaching every row the other filters leave. On an array column the value is judged as the array literal it
     * binds as, so one that only nests empty lists ({@code [[]]}, {@code {{}}}) is empty too.
     */
    private static HttpResponse<Object> refuseEmptyContainment(List<RestQueryCompiler.FilterSpec> filters,
                                                               SchemaInfo schemaInfo, String tableKey) {
        for (RestQueryCompiler.FilterSpec filter : filters) {
            String value = filter.value() == null ? "" : filter.value().replaceAll("\\s", "");
            boolean array = ArrayColumns.isArray(schemaInfo.getColumnType(tableKey, filter.column()));
            if (CONTAINMENT_OPERATORS.contains(filter.operator())
                    && (EMPTY_OPERANDS.contains(value) || array && ArrayColumns.holdsNoElement(value))) {
                return Reply.badRequest().body(errorBody(BAD_REQUEST, "'" + filter.operator() + "' on column '"
                        + filter.column() + "' of PATCH, PUT or DELETE needs a list or object that is not empty"));
            }
        }
        return null;
    }

    /** {@code notin.()} and {@code not.in.()}: nothing is in an empty list, so every row passes. */
    private static boolean passesEveryRow(RestQueryCompiler.FilterSpec filter) {
        String value = filter.value() == null ? "" : filter.value().replaceAll("\\s", "");
        boolean emptyList = "()".equals(value) || value.isEmpty();
        boolean list = "notin".equals(filter.operator()) || "in".equals(filter.operator());
        return emptyList && list && "notin".equals(filter.operator()) != filter.negated();
    }

    /**
     * A write is scoped by plain column filters only. An {@code or=}/{@code and=} group is refused rather than
     * dropped, which would let the write touch more rows than the request asked for.
     */
    private static HttpResponse<Object> refuseLogicGroups(Map<String, List<String>> allParams) {
        for (String name : LOGIC_PARAMS) {
            if (allParams.containsKey(name)) {
                return Reply.badRequest().body(errorBody(BAD_REQUEST,
                        "'" + name + "' is not supported on PATCH, PUT or DELETE: filter by column"));
            }
        }
        return null;
    }

    /** Every {@code or}, {@code and}, {@code not.or} and {@code not.and} param, each as one logic group; the groups are ANDed. */
    private List<RestQueryCompiler.OrCondition> parseOrConditions(Map<String, List<String>> allParams) {
        List<RestQueryCompiler.OrCondition> groups = new ArrayList<>();
        for (String name : LOGIC_PARAMS) {
            boolean negated = name.startsWith("not.");
            boolean and = name.endsWith("and");
            for (String value : allParams.getOrDefault(name, List.of())) {
                if (value == null || value.isBlank()) continue;
                String grouped = value.trim().startsWith("(") ? value : "(" + value + ")";
                groups.add(new RestQueryCompiler.OrCondition(toCompilerGroup(FilterParser.parseLogic(grouped, and, negated))));
            }
        }
        return groups;
    }

    private static RestQueryCompiler.LogicGroup toCompilerGroup(FilterParser.LogicGroup group) {
        return new RestQueryCompiler.LogicGroup(group.and(), group.negated(),
                group.filters().stream().map(p -> new RestQueryCompiler.FilterSpec(p.column(), p.operator(), p.value(), p.negated())).toList(),
                group.groups().stream().map(RestApiController::toCompilerGroup).toList());
    }

    /**
     * Rows are kept as JSON trees so a NULL column is answered as {@code null}, never dropped by the API's
     * non-null inclusion, and each row's fields are put in {@code keys}' order.
     */
    private Object parseJson(String json, List<String> keys) {
        try {
            JsonNode tree = mapper.readTree(json);
            if (!tree.isArray()) return JsonFieldOrder.ordered(tree, keys);
            List<JsonNode> rows = new ArrayList<>();
            tree.forEach(row -> rows.add(JsonFieldOrder.ordered(row, keys)));
            return rows;
        } catch (Exception _) {
            return json;
        }
    }

    private List<JsonNode> rowsOf(Object body, List<String> keys) {
        return rowsOf(body, JsonFieldOrder.Shape.flat(keys));
    }

    private List<JsonNode> rowsOf(Object body, JsonFieldOrder.Shape shape) {
        return parseJsonList(body).stream().map(row -> JsonFieldOrder.ordered(row, shape)).toList();
    }

    private List<JsonNode> parseJsonList(Object body) {
        return DatabaseRows.parse(mapper, body);
    }

    /** The order a read's fields are answered in: the selected columns, or the table's, then the embeds, each likewise. */
    private static JsonFieldOrder.Shape responseShape(RequestContext ctx, ParsedParams parsed) {
        return ctx.compiler().shapeOf(ctx.tableKey(), parsed.columns, parsed.embeds);
    }

    private static RestQueryCompiler.EmbedSpec toCompilerEmbed(SelectParser.EmbedSpec e, String parentPath,
                                                               Map<String, List<String>> params) {
        String path = parentPath + (e.alias() != null ? e.alias() : e.relationName());
        List<RestQueryCompiler.EmbedSpec> children = e.children().stream()
                .map(child -> toCompilerEmbed(child, path + ".", params)).toList();
        List<RestQueryCompiler.OrderBySpec> order = EmbedParams.order(path, params).stream()
                .map(o -> new RestQueryCompiler.OrderBySpec(o.column(), o.direction(), o.nulls())).toList();
        return new RestQueryCompiler.EmbedSpec(e.relationName(), e.columns(), e.fkHint(), children, e.alias(),
                order, EmbedParams.limit(path, params));
    }

    /** A refusal shaped like every other error the data API answers: a code, a message, and the message as error. */
    private static Map<String, Object> errorBody(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put(KEY_ERROR, message);
        return body;
    }
}
