package io.github.excalibase.compiler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.language.*;
import io.github.excalibase.ArrayColumns;
import io.github.excalibase.FilterCapabilities;
import io.github.excalibase.FilterColumnKind;
import io.github.excalibase.errors.ColumnValueCheck;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.TableAccess;
import io.github.excalibase.schema.introspection.FilterColumns;
import io.github.excalibase.security.RlsContext;
import io.github.excalibase.security.RlsOp;
import io.github.excalibase.security.RlsWhereContributor;
import io.github.excalibase.SqlDialect;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import static io.github.excalibase.schema.GraphqlConstants.*;
import static io.github.excalibase.compiler.SqlKeywords.*;

/**
 * Extracts and applies WHERE, ORDER BY, and LIMIT/OFFSET clauses from GraphQL
 * field arguments. Works with SqlDialect for database-specific syntax.
 */
public class FilterBuilder {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Operators the compiler accepts beyond the schema's names: {@code nin} for notIn, {@code is} for isNull. */
    private static final String FILTER_NIN = "nin";
    private static final String FILTER_IS = "is";
    private static final Set<String> KNOWN_OPERATORS = knownOperators();
    /**
     * Conditions that hold for every row ({@code notIn: []}) and for none ({@code in: []}). They are folded while a
     * filter is built: an {@code or} holding a true one is true, a {@code not} turns one into the other, and a
     * finished filter that comes down to true is no filter.
     */
    private static final String ALWAYS_TRUE = "1 = 1";
    private static final String ALWAYS_FALSE = "1 = 0";
    private static final String NARROWS_NOTHING = "The filter of an update or delete needs a condition that narrows the rows";
    /** In an update or delete, containment of nothing narrows nothing. */
    private static final Set<String> CONTAINMENT = Set.of(FILTER_CONTAINS, FILTER_CONTAINED_BY,
            FILTER_ARRAY_CONTAINS, FILTER_ARRAY_HAS_ALL);

    private final SqlDialect dialect;
    private final int maxRows;
    private final SchemaInfo schemaInfo;
    private final String dbSchema;
    private final TableAccess access;
    private final boolean capNestedLists;

    public FilterBuilder(SqlDialect dialect, int maxRows) {
        this(dialect, maxRows, null, null);
    }

    public FilterBuilder(SqlDialect dialect, int maxRows, SchemaInfo schemaInfo, String dbSchema) {
        this(dialect, maxRows, schemaInfo, dbSchema, TableAccess.UNRESTRICTED);
    }

    public FilterBuilder(SqlDialect dialect, int maxRows, SchemaInfo schemaInfo, String dbSchema,
                         TableAccess access) {
        this(dialect, maxRows, schemaInfo, dbSchema, access, false);
    }

    /** {@code capNestedLists}: a nested list without a {@code limit} is cut at the row cap, as a top-level one is. */
    public FilterBuilder(SqlDialect dialect, int maxRows, SchemaInfo schemaInfo, String dbSchema,
                         TableAccess access, boolean capNestedLists) {
        this.capNestedLists = capNestedLists;
        this.dialect = dialect;
        this.maxRows = maxRows;
        this.schemaInfo = schemaInfo;
        this.dbSchema = dbSchema;
        this.access = access == null ? TableAccess.UNRESTRICTED : access;
    }

    // === WHERE ===

    /**
     * Finds the "where" or "filter" argument on the given field and populates conditions.
     */
    public void buildWhereConditions(Field field, String alias, Map<String, Object> params, List<String> conditions) {
        buildWhereConditions(field, alias, params, conditions, null);
    }

    /**
     * Finds the "where" or "filter" argument on the given field and populates conditions,
     * with table name for enum type casting.
     */
    public void buildWhereConditions(Field field, String alias, Map<String, Object> params, List<String> conditions, String tableName) {
        buildWhereConditions(field, alias, params, conditions, tableName, RlsOp.SELECT);
    }

    /**
     * As above, but for a specific operation — UPDATE/DELETE mutations pass their
     * own op so the engine applies the matching policies and default-deny outcome
     * (a SELECT-only policy must not authorise an UPDATE).
     */
    public void buildWhereConditions(Field field, String alias, Map<String, Object> params,
                                     List<String> conditions, String tableName, RlsOp op) {
        Argument whereArg = field.getArguments().stream()
                .filter(a -> ARG_WHERE.equals(a.getName()) || ARG_FILTER.equals(a.getName()))
                .findFirst().orElse(null);
        ObjectValue where = whereArg == null ? null : whereObject(whereArg, op);
        if (where != null) {
            buildFilterConditions(where, alias, params, conditions, tableName, op);
        }
        // RLS predicate is appended AFTER (and independently of) any user filter,
        // so a query that omits `where`/`filter` is still restricted. This funnel
        // is shared by list, connection (records + totalCount), and aggregate
        // compilation — closing every read path at once. The alias is passed so
        // relationship/EXISTS predicates can correlate back to the outer table.
        appendRlsConditions(conditions, tableName, alias, params, op);
    }

    /**
     * The filter object {@code argument} holds, inline or through a variable. A read whose filter variable is unset
     * or null has no filter; a write must have one, and a filter that is not an object is refused.
     */
    public ObjectValue whereObject(Argument argument, RlsOp op) {
        Value<?> value = resolveVariable(argument.getValue());
        if (value instanceof ObjectValue object) return object;
        if ((value == null || value instanceof NullValue) && op == RlsOp.SELECT) return null;
        throw new IllegalArgumentException("Argument '" + argument.getName() + "' must be an object of filters");
    }

    /**
     * Splices the active request's RLS predicate for {@code (tableName, op)} (if
     * any) into the conditions list. No-op when no contributor is registered for
     * the request or the table is unrestricted. Public so mutation compilers that
     * build their own condition lists (e.g. collection update/delete filters) can
     * enforce RLS on the same footing as the read path. The contribution is
     * already parameter-namespaced, so its params merge without colliding with
     * the user-filter params already in the map.
     */
    public void appendRlsConditions(List<String> conditions, String tableName,
                                    Map<String, Object> params, RlsOp op) {
        appendRlsConditions(conditions, tableName, null, params, op);
    }

    /**
     * As above, with the outer table's alias so relationship/EXISTS predicates
     * can correlate their subquery back to it. Mutation compilers that have no
     * alias (or emit no correlated predicates) can use the alias-less overload.
     */
    public void appendRlsConditions(List<String> conditions, String tableName, String alias,
                                    Map<String, Object> params, RlsOp op) {
        if (tableName == null) return;
        RlsWhereContributor contributor = RlsContext.current();
        if (contributor == null) return;
        RlsWhereContributor.Contribution contribution = contributor.contribute(tableName, alias, op);
        if (contribution == null || contribution.sql() == null || contribution.sql().isBlank()) return;
        BoundValues.spend(contribution.params().size());
        params.putAll(contribution.params());
        conditions.add("(" + contribution.sql() + ")");
    }

    /**
     * Recursively builds SQL conditions from an ObjectValue containing filter operators.
     * Supported operators: eq, neq, gt, gte, lt, lte, in, nin, like, ilike, startsWith, endsWith, contains, is, or, and, not.
     */
    public void buildFilterConditions(ObjectValue ov, String alias, Map<String, Object> params, List<String> conditions) {
        buildFilterConditions(ov, alias, params, conditions, null);
    }

    /**
     * Handle logical operators (or/and/not) on a single ObjectField.
     * Returns true if the field was a logical operator and has been consumed.
     */
    private boolean applyLogicalOperator(ObjectField of, String alias, Map<String, Object> params,
                                         List<String> conditions, String tableName, boolean write) {
        String fieldName = of.getName();
        return switch (fieldName) {
            case "or"  -> applyOrOperator(of, alias, params, conditions, tableName, write);
            case "and" -> applyAndOperator(of, alias, params, conditions, tableName, write);
            case "not" -> applyNotOperator(of, alias, params, conditions, tableName, write);
            default    -> false;
        };
    }

    private boolean applyOrOperator(ObjectField of, String alias, Map<String, Object> params,
                                    List<String> conditions, String tableName, boolean write) {
        List<String> orParts = new ArrayList<>();
        boolean anyTrue = false;
        boolean anyFalse = false;
        for (ObjectValue subOv : filterObjects(of)) {
            List<String> subConds = group(of.getName(), subOv, alias, params, tableName, write);
            if (subConds.equals(List.of(ALWAYS_TRUE))) {
                anyTrue = true;
            } else if (subConds.equals(List.of(ALWAYS_FALSE))) {
                anyFalse = true;
            } else if (!subConds.isEmpty()) {
                orParts.add("(" + String.join(AND, subConds) + ")");
            }
        }
        if (anyTrue) {
            if (write) throw everyRowPasses(of.getName());
            conditions.add(ALWAYS_TRUE);
        } else if (!orParts.isEmpty()) {
            conditions.add("(" + String.join(OR, orParts) + ")");
        } else if (anyFalse) {
            conditions.add(ALWAYS_FALSE);
        } else if (write) {
            throw emptyGroup(of.getName());
        }
        return true;
    }

    private boolean applyAndOperator(ObjectField of, String alias, Map<String, Object> params,
                                     List<String> conditions, String tableName, boolean write) {
        List<ObjectValue> members = filterObjects(of);
        if (write && members.isEmpty()) throw emptyGroup(of.getName());
        List<String> all = new ArrayList<>();
        for (ObjectValue subOv : members) {
            all.addAll(group(of.getName(), subOv, alias, params, tableName, write));
        }
        if (write && folded(all).equals(List.of(ALWAYS_TRUE))) throw everyRowPasses(of.getName());
        conditions.addAll(all);
        return true;
    }

    private boolean applyNotOperator(ObjectField of, String alias, Map<String, Object> params,
                                     List<String> conditions, String tableName, boolean write) {
        if (!(requireValue(of.getValue()) instanceof ObjectValue notOv)) {
            throw new IllegalArgumentException("'not' takes an object of filters");
        }
        List<String> subConds = group(of.getName(), notOv, alias, params, tableName, write);
        if (subConds.equals(List.of(ALWAYS_TRUE))) {
            conditions.add(ALWAYS_FALSE);
        } else if (subConds.equals(List.of(ALWAYS_FALSE))) {
            if (write) throw everyRowPasses(of.getName());
            conditions.add(ALWAYS_TRUE);
        } else if (!subConds.isEmpty()) {
            conditions.add(NOT + "(" + String.join(AND, subConds) + ")");
        }
        return true;
    }

    /**
     * The folded conditions of one member of {@code or}, {@code and} or {@code not}. In an update or delete a member
     * that adds no condition is refused: it narrows nothing.
     */
    private List<String> group(String operator, ObjectValue member, String alias, Map<String, Object> params,
                               String tableName, boolean write) {
        List<String> conditions = new ArrayList<>();
        collectConditions(member, alias, params, conditions, tableName, write);
        List<String> folded = folded(conditions);
        if (write && folded.isEmpty()) throw emptyGroup(operator);
        return folded;
    }

    /**
     * {@code conditions}, joined by AND, with the constant ones folded: only the false one when one is false, the
     * true ones left out, and only the true one when nothing else is left. Empty when there was no condition.
     */
    private static List<String> folded(List<String> conditions) {
        if (conditions.contains(ALWAYS_FALSE)) return List.of(ALWAYS_FALSE);
        List<String> rest = conditions.stream().filter(c -> !ALWAYS_TRUE.equals(c)).toList();
        return rest.isEmpty() && !conditions.isEmpty() ? List.of(ALWAYS_TRUE) : rest;
    }

    /** In an update or delete, a group every row passes narrows nothing, also beside other conditions. */
    private static IllegalArgumentException everyRowPasses(String operator) {
        return new IllegalArgumentException("'" + operator + "' in an update or delete needs a condition that narrows the rows");
    }

    private static IllegalArgumentException emptyGroup(String operator) {
        return new IllegalArgumentException("'" + operator + "' in an update or delete needs at least one filter");
    }

    /** The filter objects of an {@code or}/{@code and}: a list of objects, or one object as a list of one. */
    private List<ObjectValue> filterObjects(ObjectField of) {
        Value<?> value = requireValue(of.getValue());
        List<Value<?>> elements = new ArrayList<>();
        switch (value) {
            case ArrayValue array -> array.getValues().forEach(elements::add);
            case ObjectValue object -> elements.add(object);
            default -> throw new IllegalArgumentException("'" + of.getName() + "' takes a list of filter objects");
        }
        List<ObjectValue> objects = new ArrayList<>();
        for (Value<?> element : elements) {
            if (!(requireValue(element) instanceof ObjectValue object)) {
                throw new IllegalArgumentException("'" + of.getName() + "' takes a list of filter objects");
            }
            objects.add(object);
        }
        return objects;
    }

    public void buildFilterConditions(ObjectValue ov, String alias, Map<String, Object> params, List<String> conditions, String tableName) {
        buildFilterConditions(ov, alias, params, conditions, tableName, RlsOp.SELECT);
    }

    /**
     * As above, for {@code op}. In an update or delete each group and column in the filter must add a condition,
     * and a containment of nothing or an {@code isNull} without a value is refused, as is a filter that is empty or
     * comes down to one every row passes. In a read, such a filter adds no condition.
     */
    public void buildFilterConditions(ObjectValue ov, String alias, Map<String, Object> params, List<String> conditions,
                                      String tableName, RlsOp op) {
        boolean write = op == RlsOp.UPDATE || op == RlsOp.DELETE;
        List<String> own = new ArrayList<>();
        collectConditions(ov, alias, params, own, tableName, write);
        List<String> folded = folded(own);
        if (write && folded.isEmpty()) throw new IllegalArgumentException(NARROWS_NOTHING);
        if (folded.equals(List.of(ALWAYS_TRUE))) {
            if (write) throw new IllegalArgumentException(NARROWS_NOTHING);
            return;
        }
        conditions.addAll(folded);
    }

    private void collectConditions(ObjectValue ov, String alias, Map<String, Object> params, List<String> conditions,
                                   String tableName, boolean write) {
        long left = BoundValues.left();
        for (ObjectField of : ov.getObjectFields()) {
            if (applyLogicalOperator(of, alias, params, conditions, tableName, write)) continue;
            requireColumn(tableName, of.getName());
            if (!(requireValue(of.getValue()) instanceof ObjectValue filterObj)) {
                throw new IllegalArgumentException("The filter on column '" + of.getName()
                        + "' must be an object of operators");
            }
            if (write && filterObj.getObjectFields().isEmpty()) {
                throw new IllegalArgumentException("The filter on column '" + of.getName()
                        + "' of an update or delete needs at least one operator");
            }
            applyColumnFilter(of.getName(), filterObj, alias, params, conditions, tableName, write);
        }
        // An object that binds nothing is still read, and written into the SQL, once for every field using it.
        if (BoundValues.left() == left) BoundValues.spend(1);
    }

    /**
     * A column outside the caller's schema is refused wherever it could steer a query (where, orderBy,
     * cursor, aggregate): filtering or sorting by a column the role cannot read would reveal its values.
     */
    public void requireColumn(String tableName, String column) {
        if (schemaInfo != null && tableName != null && !schemaInfo.getColumns(tableName).contains(column)) {
            throw new IllegalArgumentException("Unknown column '" + column + "' on " + tableName);
        }
    }

    /**
     * Applies all operators under a single column filter object to the conditions list.
     * e.g. {@code first_name: { eq: "MARY", neq: "JOHN" }}
     */
    private void applyColumnFilter(String col, ObjectValue filterObj, String alias,
                                   Map<String, Object> params, List<String> conditions, String tableName, boolean write) {
        String paramCast = resolveParamCast(col, tableName);
        String colRef = alias + "." + dialect.quoteIdentifier(col);
        if (schemaInfo != null && tableName != null) {
            colRef = Objects.requireNonNullElse(
                    dialect.comparableColumn(colRef, schemaInfo.getColumnType(tableName, col)), colRef);
        }

        for (ObjectField op : filterObj.getObjectFields()) {
            if (write) requireNarrowing(op, col, tableName);
            dispatchOperator(op, col, colRef, paramCast, params, conditions, tableName);
        }
    }

    /**
     * In an update or delete, an operator that would hold for every row is refused: containment of an empty list or
     * object (also as text on a JSON or array column), and {@code isNull}/{@code isNotNull} without a value.
     */
    private void requireNarrowing(ObjectField op, String col, String tableName) {
        Value<?> operand = resolveVariable(op.getValue());
        if (CONTAINMENT.contains(op.getName()) && isEmptyOperand(operand, col, tableName)) {
            throw new IllegalArgumentException("'" + op.getName() + "' on column '" + col
                    + "' of an update or delete needs a list or object that is not empty");
        }
        if ((FILTER_IS_NULL.equals(op.getName()) || FILTER_IS_NOT_NULL.equals(op.getName()))
                && (operand == null || operand instanceof NullValue)) {
            throw new IllegalArgumentException("'" + op.getName() + "' on column '" + col
                    + "' of an update or delete needs true or false");
        }
    }

    private boolean isEmptyOperand(Value<?> operand, String col, String tableName) {
        FilterColumnKind kind = schemaInfo == null || tableName == null ? null
                : FilterColumns.kindOf(schemaInfo, tableName, col);
        return switch (operand) {
            // Judged as it binds, with every variable inside the list resolved: [$x] with $x = [] is {{}}.
            case ArrayValue list when kind == FilterColumnKind.ARRAY -> ArrayColumns.holdsNoElement(jsonString(list));
            case StringValue text when kind == FilterColumnKind.ARRAY -> ArrayColumns.holdsNoElement(text.getValue());
            case ArrayValue list -> list.getValues().isEmpty();
            case ObjectValue object -> object.getObjectFields().isEmpty();
            case StringValue text when kind == FilterColumnKind.JSON ->
                    Set.of("{}", "[]").contains(text.getValue().replaceAll("\\s", ""));
            case null, default -> false;
        };
    }

    /**
     * {@code value} bound for comparison with column {@code col}: the parameter reference with the cast its
     * type takes, the value typed as the column holds it (e.g. a keyset cursor's sort key).
     */
    public String bindColumnValue(String tableName, String col, Object value, String prefix,
                                  Map<String, Object> params) {
        String paramName = nextParam(prefix, params);
        params.put(paramName, typedValue(tableName, col, value));
        return ":" + paramName + resolveParamCast(col, tableName);
    }

    /** Resolves the parameter cast suffix (enum cast takes precedence over generic type cast). */
    private String resolveParamCast(String col, String tableName) {
        if (schemaInfo == null || tableName == null) return "";
        String enumType = schemaInfo.getEnumType(tableName, col);
        if (enumType != null) {
            String resolvedSchema = schemaInfo.resolveSchema(tableName, dbSchema);
            String rawEnum = enumType.contains(".") ? enumType.substring(enumType.indexOf('.') + 1) : enumType;
            String enumCast = dialect.enumCast(resolvedSchema, rawEnum);
            if (!enumCast.isEmpty()) return enumCast;
        }
        String colType = schemaInfo.getColumnType(tableName, col);
        return colType != null ? dialect.paramCast(colType) : "";
    }

    /** Operators that compare a column with one value. */
    private static final Set<String> ONE_VALUE_OPERATORS = Set.of(FILTER_EQ, FILTER_NEQ, FILTER_GT, FILTER_GTE,
            FILTER_LT, FILTER_LTE, FILTER_LIKE, FILTER_ILIKE, FILTER_STARTS_WITH, FILTER_ENDS_WITH, FILTER_CONTAINS,
            FILTER_REGEX, FILTER_IREGEX);

    /**
     * A list or object given where one value is meant is refused, inline or through a variable, on every column but
     * a JSON or array one, whose operators take such values.
     */
    private void requireOneValue(String tableName, String col, ObjectField op) {
        if (!ONE_VALUE_OPERATORS.contains(op.getName()) || schemaInfo == null || tableName == null) return;
        FilterColumnKind kind = FilterColumns.kindOf(schemaInfo, tableName, col);
        if (kind == FilterColumnKind.JSON || kind == FilterColumnKind.ARRAY) return;
        Value<?> operand = resolveVariable(op.getValue());
        if (operand instanceof ArrayValue || operand instanceof ObjectValue) {
            throw new IllegalArgumentException("Filter operator '" + op.getName() + "' on column '" + col
                    + "' takes one value, not a list or object");
        }
    }

    /** Dispatches a single operator to its matching handler group. */
    private void dispatchOperator(ObjectField field, String col, String colRef, String paramCast,
                                  Map<String, Object> params, List<String> conditions, String tableName) {
        String opName = field.getName();
        requireSupported(tableName, col, opName);
        ObjectField op = new ObjectField(opName, operand(field.getValue()));
        requireOneValue(tableName, col, op);
        if ((IN_OPERATORS.contains(opName) || KEY_OPERATORS.contains(opName)) && op.getValue() instanceof ArrayValue list) {
            BoundValues.spendItems(list);
        }
        if (IN_OPERATORS.contains(opName) && applySharedList(opName, op, new ColumnRef(tableName, col, colRef, paramCast), params, conditions)) return;
        if (KEY_OPERATORS.contains(opName)) {
            // Counted where they are written, see applyJsonKeysArray.
        } else if (IN_OPERATORS.contains(opName) && !isArrayColumn(tableName, col)) {
            BoundValues.spendEach(op.getValue());
        } else {
            BoundValues.spend(op.getValue());
        }
        if (ARRAY_OPERATORS.containsKey(opName) && isArrayColumn(tableName, col)) {
            applyArrayPredicate(op, new ColumnRef(tableName, col, colRef, paramCast), params, conditions);
            return;
        }
        switch (opName) {
            case FILTER_EQ, FILTER_NEQ, FILTER_GT, FILTER_GTE, FILTER_LT, FILTER_LTE -> {
                requireTypedValues(tableName, col, op.getValue(), false);
                applyComparison(opName, op, new ColumnRef(tableName, col, colRef, paramCast), params, conditions);
            }
            case FILTER_IN, FILTER_NOT_IN, FILTER_NIN -> {
                requireTypedValues(tableName, col, op.getValue(), true);
                applyInList(opName, op, new ColumnRef(tableName, col, colRef, paramCast), params, conditions);
            }
            case FILTER_LIKE, FILTER_ILIKE, FILTER_STARTS_WITH, FILTER_ENDS_WITH, FILTER_CONTAINS ->
                    applyStringPattern(opName, op, col, colRef, params, conditions, tableName);
            case FILTER_SEARCH, FILTER_WEB_SEARCH, FILTER_PHRASE_SEARCH, FILTER_RAW_SEARCH ->
                    applyFullTextSearch(opName, op, col, colRef, params, conditions);
            case FILTER_REGEX, FILTER_IREGEX ->
                    applyRegex(opName, op, col, colRef, params, conditions);
            case FILTER_CONTAINED_BY, FILTER_HAS_KEY, FILTER_HAS_KEYS, FILTER_HAS_ANY_KEYS ->
                    applyJsonPredicate(opName, op, new ColumnRef(tableName, col, colRef, ""), params, conditions);
            case FILTER_IS, FILTER_IS_NULL, FILTER_IS_NOT_NULL ->
                    applyNullPredicate(opName, op, new ColumnRef(tableName, col, colRef, paramCast), conditions);
            default -> throw unknownOperator(col, opName);
        }
    }

    private static final Set<String> KEY_OPERATORS = Set.of(FILTER_HAS_KEYS, FILTER_HAS_ANY_KEYS);

    /** The Postgres operator of each array filter; the SDK's names map onto the same three. */
    private static final Map<String, String> ARRAY_OPERATORS = Map.of(
            FILTER_CONTAINS, " @> ", FILTER_ARRAY_CONTAINS, " @> ", FILTER_ARRAY_HAS_ALL, " @> ",
            FILTER_CONTAINED_BY, " <@ ",
            FILTER_OVERLAPS, " && ", FILTER_ARRAY_HAS_ANY, " && ");

    private boolean isArrayColumn(String tableName, String col) {
        return schemaInfo != null && tableName != null
                && FilterColumns.kindOf(schemaInfo, tableName, col) == FilterColumnKind.ARRAY;
    }

    /** Containment and overlap on an array column, the operand bound as the column's own array type. */
    private void applyArrayPredicate(ObjectField op, ColumnRef target, Map<String, Object> params,
                                     List<String> conditions) {
        if (op.getValue() == null || op.getValue() instanceof NullValue) {
            throw new IllegalArgumentException("Filter operator '" + op.getName() + "' on column '"
                    + target.column() + "' takes a list");
        }
        String paramName = nextParam("p_" + target.column() + "_" + op.getName(), params);
        conditions.add(target.ref() + ARRAY_OPERATORS.get(op.getName()) + ":" + paramName + target.paramCast());
        params.put(paramName, typedValue(target.table(), target.column(), extractValue(op.getValue())));
    }

    private static Set<String> knownOperators() {
        Set<String> known = new HashSet<>(List.of(FILTER_NIN, FILTER_IS));
        for (FilterColumnKind kind : FilterColumnKind.values()) {
            known.addAll(FilterCapabilities.known(kind));
        }
        return Set.copyOf(known);
    }

    /** Refuses an operator the database cannot run on this column's kind, before any SQL is written. */
    private void requireSupported(String tableName, String col, String opName) {
        if (!KNOWN_OPERATORS.contains(opName)) throw unknownOperator(col, opName);
        if (schemaInfo == null || tableName == null) return;
        String capability = switch (opName) {
            case FILTER_NIN -> FILTER_NOT_IN;
            case FILTER_IS -> FILTER_IS_NULL;
            default -> opName;
        };
        FilterColumnKind kind = FilterColumns.kindOf(schemaInfo, tableName, col);
        FilterCapabilities capabilities = dialect.filterCapabilities();
        if (!capabilities.supports(kind, capability)) {
            throw unsupported(col, opName, capabilities.unsupportedReason(kind, capability));
        }
    }

    private static IllegalArgumentException unknownOperator(String col, String opName) {
        return new IllegalArgumentException("Unknown filter operator '" + opName + "' on column '" + col + "'");
    }

    private static IllegalArgumentException unsupported(String col, String opName, String reason) {
        return new IllegalArgumentException("Filter operator '" + opName + "' is not supported on column '" + col
                + "' by this database" + (reason == null || reason.isEmpty() ? "" : ": " + reason));
    }

    private static IllegalArgumentException unsupported(String col, String opName) {
        return unsupported(col, opName, "");
    }

    /** A filtered column: its table and name, its qualified reference and the cast its parameters take. */
    private record ColumnRef(String table, String column, String ref, String paramCast) {}

    /**
     * {@code value} bound as the column's type holds it, e.g. a bigint sent as the string reads return. A value the
     * type cannot hold is refused naming the column.
     */
    private Object typedValue(String tableName, String col, Object value) {
        if (schemaInfo == null || tableName == null) return value;
        String type = schemaInfo.getColumnType(tableName, col);
        try {
            // Text is left as it is: a SQLite json column may hold any text, and a keyset cursor carries it back.
            Object typed = isJsonType(type) && !(value instanceof String) ? jsonText(tableName, col, value)
                    : NumericInput.coerce(type, ColumnValueCheck.comparable(type, value));
            return dialect.bindValue(type, typed);
        } catch (DataErrorException e) {
            DataError named = e.error().withColumn(col);
            throw named == e.error() ? e : new DataErrorException(named, e);
        }
    }

    /** A JSON column's operand as JSON text: text must already be JSON; a number, boolean, map or list is written as JSON. */
    private static Object jsonText(String tableName, String col, Object value) {
        if (value == null) return null;
        if (value instanceof String text) {
            ColumnValueCheck.requireJson(tableName, col, text);
            return text;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new DataErrorException(DataError.invalidValue(col, "Invalid value for column '" + col + "': not JSON"), e);
        }
    }

    /** Refuses a value the column's type cannot hold, naming the column, before the query runs. */
    private void requireTypedValues(String tableName, String col, Value<?> value, boolean list) {
        if (schemaInfo == null || tableName == null) return;
        String type = schemaInfo.getColumnType(tableName, col);
        if (!list) {
            // One value is meant: a list or an object in its place is judged whole, not item by item.
            ColumnValueCheck.require(tableName, col, type, extractValue(value));
            return;
        }
        List<Object> values = new ArrayList<>();
        if (value instanceof ArrayValue array) {
            array.getValues().forEach(item -> values.add(extractValue(item)));
        } else {
            values.add(extractValue(value));
        }
        for (Object each : values) {
            if (each instanceof Collection<?> items) {
                items.forEach(item -> ColumnValueCheck.require(tableName, col, type, item));
            } else {
                ColumnValueCheck.require(tableName, col, type, each);
            }
        }
    }

    /** Handles eq, neq, gt, gte, lt, lte. eq/neq special-case NULL literal. */
    private void applyComparison(String opName, ObjectField op, ColumnRef target,
                                 Map<String, Object> params, List<String> conditions) {
        String col = target.column();
        String colRef = target.ref();
        if (FILTER_EQ.equals(opName) && op.getValue() instanceof NullValue) {
            conditions.add(colRef + IS_NULL);
            return;
        }
        if (FILTER_NEQ.equals(opName) && op.getValue() instanceof NullValue) {
            conditions.add(colRef + IS_NOT_NULL);
            return;
        }
        String sqlOp = switch (opName) {
            case FILTER_EQ -> " = ";
            case FILTER_NEQ -> " != ";
            case FILTER_GT -> " > ";
            case FILTER_GTE -> " >= ";
            case FILTER_LT -> " < ";
            case FILTER_LTE -> " <= ";
            default -> " = ";
        };
        String suffix = switch (opName) {
            case FILTER_EQ -> "_eq";
            case FILTER_NEQ -> "_neq";
            case FILTER_GT -> "_gt";
            case FILTER_GTE -> "_gte";
            case FILTER_LT -> "_lt";
            case FILTER_LTE -> "_lte";
            default -> "_" + opName;
        };
        String paramName = nextParam("p_" + col + suffix, params);
        conditions.add(colRef + sqlOp + ":" + paramName + target.paramCast());
        params.put(paramName, typedValue(target.table(), col, extractValue(op.getValue())));
    }

    private static final Set<String> IN_OPERATORS = Set.of(FILTER_IN, FILTER_NOT_IN, FILTER_NIN);

    /** A list as one value when it is long or used again; false when it has to go item by item. */
    private boolean applySharedList(String opName, ObjectField op, ColumnRef target,
                                    Map<String, Object> params, List<String> conditions) {
        if (!(op.getValue() instanceof ArrayValue list) || target.table() == null || schemaInfo == null) return false;
        String type = schemaInfo.getColumnType(target.table(), target.column());
        int use = BoundValues.use(list);
        if (type == null || use == 0 || keepsItems(list, use)) return false;
        boolean negate = !FILTER_IN.equals(opName);
        var column = new SqlDialect.ListColumn(type, target.paramCast());
        SqlDialect.SharedList shared = BoundValues.shared(list, target.table() + "." + target.column(), () -> {
            requireTypedValues(target.table(), target.column(), op.getValue(), true);
            return dialect.sharedList(column, list.getValues().stream()
                    .map(item -> typedValue(target.table(), target.column(), extractValue(item))).toList());
        });
        if (shared == null) return false;
        BoundValues.spendShared(shared);
        String paramName = nextParam("p_" + target.column() + (negate ? "_notin" : "_in"), params);
        conditions.add(dialect.inSharedList(target.ref(), ":" + paramName, shared, negate));
        params.put(paramName, shared.value());
        return true;
    }

    /** A short list used once keeps today's statement. */
    private static boolean keepsItems(ArrayValue list, int use) {
        return use <= 1 && list.getValues().size() < BoundValues.SHARED_FROM;
    }

    /** As {@link #applySharedList}, for the keys of a JSON column. */
    private boolean applySharedKeys(String paramPrefix, SqlDialect.JsonPredicate predicate, ArrayValue keys,
                                    ColumnRef target, Map<String, Object> params, List<String> conditions) {
        int use = BoundValues.use(keys);
        if (use == 0 || keepsItems(keys, use)) return false;
        SqlDialect.SharedList shared = BoundValues.shared(keys, "", () ->
                dialect.sharedKeys(keys.getValues().stream().map(this::extractValue).toList()));
        if (shared == null) return false;
        String paramName = nextParam(paramPrefix, params);
        Optional<String> sql = dialect.jsonKeysShared(predicate, target.ref(), ":" + paramName);
        if (sql.isEmpty()) return false;
        BoundValues.spendShared(shared);
        conditions.add(sql.get());
        params.put(paramName, shared.value());
        return true;
    }

    /** Handles FILTER_IN, FILTER_NOT_IN, "nin". */
    private void applyInList(String opName, ObjectField op, ColumnRef target,
                             Map<String, Object> params, List<String> conditions) {
        String col = target.column();
        if (!(op.getValue() instanceof ArrayValue av)) {
            throw new IllegalArgumentException("Filter operator '" + opName + "' on column '" + col + "' takes a list");
        }
        boolean negate = FILTER_NOT_IN.equals(opName) || FILTER_NIN.equals(opName);
        if (av.getValues().isEmpty()) {
            // Nothing is in an empty list; everything is outside it.
            conditions.add(negate ? ALWAYS_TRUE : ALWAYS_FALSE);
            return;
        }
        String suffix = negate ? "_notin" : "_in";
        List<String> inParams = new ArrayList<>();
        for (int i = 0; i < av.getValues().size(); i++) {
            String paramName = nextParam("p_" + col + suffix + i, params);
            inParams.add(":" + paramName + target.paramCast());
            params.put(paramName, typedValue(target.table(), col, extractValue(av.getValues().get(i))));
        }
        conditions.add(target.ref() + (negate ? " NOT IN (" : IN + "(") + joinCols(inParams) + ")");
    }

    /** Handles LIKE, ILIKE (patterns as sent), startsWith, endsWith, contains (text variant, matched literally). */
    private void applyStringPattern(String opName, ObjectField op, String col, String colRef,
                                    Map<String, Object> params, List<String> conditions, String tableName) {
        Object raw = extractValue(op.getValue());
        switch (opName) {
            case FILTER_LIKE -> {
                String paramName = nextParam("p_" + col + "_like", params);
                conditions.add(colRef + LIKE + PARAM_PREFIX + paramName + Objects.requireNonNullElse(dialect.userLikeEscape(), ""));
                params.put(paramName, raw);
            }
            case FILTER_ILIKE -> {
                String paramName = nextParam("p_" + col + "_ilike", params);
                conditions.add(dialect.ilike(colRef, param(paramName)));
                params.put(paramName, raw);
            }
            case FILTER_STARTS_WITH -> {
                String paramName = nextParam("p_" + col + "_sw", params);
                conditions.add(colRef + LIKE + PARAM_PREFIX + paramName + LikePatterns.ESCAPE);
                params.put(paramName, LikePatterns.literal(raw) + "%");
            }
            case FILTER_ENDS_WITH -> {
                String paramName = nextParam("p_" + col + "_ew", params);
                conditions.add(colRef + LIKE + PARAM_PREFIX + paramName + LikePatterns.ESCAPE);
                params.put(paramName, "%" + LikePatterns.literal(raw));
            }
            case FILTER_CONTAINS -> applyContains(op, col, colRef, raw, params, conditions, tableName);
            default -> { /* unreachable */ }
        }
    }

    /**
     * `contains` is overloaded: on text columns it's LIKE %pat%, on jsonb columns
     * it's the JSONB containment operator @>. Dispatch on the column's Postgres type.
     */
    private void applyContains(ObjectField op, String col, String colRef, Object raw,
                               Map<String, Object> params, List<String> conditions, String tableName) {
        String colPgType = schemaInfo != null ? schemaInfo.getColumnType(tableName, col) : null;
        if (isJsonType(colPgType)) {
            String paramName = nextParam("p_" + col + "_jc", params);
            conditions.add(dialect.jsonPredicateSql(SqlDialect.JsonPredicate.CONTAINS, colRef, ":" + paramName)
                    .orElseThrow(() -> unsupported(col, FILTER_CONTAINS)));
            params.put(paramName, jsonText(tableName, col, extractValue(op.getValue())));
        } else {
            String paramName = nextParam("p_" + col + "_ct", params);
            conditions.add(colRef + LIKE + PARAM_PREFIX + paramName + LikePatterns.ESCAPE);
            params.put(paramName, "%" + LikePatterns.literal(raw) + "%");
        }
    }

    /** Handles FILTER_SEARCH/WEB_SEARCH/PHRASE_SEARCH/RAW_SEARCH via dialect.fullTextSearchSql. */
    private void applyFullTextSearch(String opName, ObjectField op, String col, String colRef,
                                     Map<String, Object> params, List<String> conditions) {
        SqlDialect.FtsVariant variant = switch (opName) {
            case FILTER_SEARCH -> SqlDialect.FtsVariant.PLAIN;
            case FILTER_WEB_SEARCH -> SqlDialect.FtsVariant.WEB_SEARCH;
            case FILTER_PHRASE_SEARCH -> SqlDialect.FtsVariant.PHRASE;
            case FILTER_RAW_SEARCH -> SqlDialect.FtsVariant.RAW;
            default -> SqlDialect.FtsVariant.PLAIN;
        };
        String suffix = switch (opName) {
            case FILTER_SEARCH -> "_search";
            case FILTER_WEB_SEARCH -> "_websearch";
            case FILTER_PHRASE_SEARCH -> "_phrase";
            case FILTER_RAW_SEARCH -> "_rawts";
            default -> "_fts";
        };
        String paramName = nextParam("p_" + col + suffix, params);
        conditions.add(dialect.fullTextSearchSql(colRef, ":" + paramName, variant)
                .orElseThrow(() -> unsupported(col, opName)));
        Object text = extractValue(op.getValue());
        params.put(paramName, text instanceof String query ? dialect.fullTextSearchValue(variant, query) : text);
    }

    /** Handles FILTER_REGEX (case-sensitive) and FILTER_IREGEX (case-insensitive) POSIX regex. */
    private void applyRegex(String opName, ObjectField op, String col, String colRef,
                            Map<String, Object> params, List<String> conditions) {
        boolean caseInsensitive = FILTER_IREGEX.equals(opName);
        String suffix = caseInsensitive ? "_iregex" : "_regex";
        String paramName = nextParam("p_" + col + suffix, params);
        conditions.add(dialect.regexSql(colRef, ":" + paramName, caseInsensitive)
                .orElseThrow(() -> unsupported(col, opName)));
        params.put(paramName, extractValue(op.getValue()));
    }

    /** Handles CONTAINED_BY, HAS_KEY, HAS_KEYS, HAS_ANY_KEYS jsonb predicates. */
    private void applyJsonPredicate(String opName, ObjectField op, ColumnRef target,
                                    Map<String, Object> params, List<String> conditions) {
        String col = target.column();
        switch (opName) {
            case FILTER_CONTAINED_BY -> applyJsonScalar("p_" + col + "_jcb",
                    SqlDialect.JsonPredicate.CONTAINED_BY, op, target, params, conditions);
            case FILTER_HAS_KEY -> applyJsonScalar("p_" + col + "_hk",
                    SqlDialect.JsonPredicate.HAS_KEY, op, target, params, conditions);
            case FILTER_HAS_KEYS -> applyJsonKeysArray("p_" + col + "_hks",
                    SqlDialect.JsonPredicate.HAS_ALL_KEYS, op, target, params, conditions);
            case FILTER_HAS_ANY_KEYS -> applyJsonKeysArray("p_" + col + "_hak",
                    SqlDialect.JsonPredicate.HAS_ANY_KEYS, op, target, params, conditions);
            default -> throw unknownOperator(col, opName);
        }
    }

    private void applyJsonScalar(String paramPrefix, SqlDialect.JsonPredicate predicate, ObjectField op,
                                 ColumnRef target, Map<String, Object> params, List<String> conditions) {
        String paramName = nextParam(paramPrefix, params);
        conditions.add(dialect.jsonPredicateSql(predicate, target.ref(), ":" + paramName)
                .orElseThrow(() -> unsupported(target.column(), op.getName())));
        Object value = extractValue(op.getValue());
        boolean typed = schemaInfo != null && target.table() != null;
        params.put(paramName, typed && predicate == SqlDialect.JsonPredicate.CONTAINED_BY
                ? jsonText(target.table(), target.column(), value) : value);
    }

    private void applyJsonKeysArray(String paramPrefix, SqlDialect.JsonPredicate predicate, ObjectField op,
                                    ColumnRef target, Map<String, Object> params, List<String> conditions) {
        if (!(op.getValue() instanceof ArrayValue av) || av.getValues().isEmpty()) {
            throw new IllegalArgumentException("Filter operator '" + op.getName() + "' on column '" + target.column()
                    + "' takes a non-empty list of keys");
        }
        if (applySharedKeys(paramPrefix, predicate, av, target, params, conditions)) return;
        BoundValues.spendEach(av);
        List<String> elements = new ArrayList<>();
        for (int i = 0; i < av.getValues().size(); i++) {
            String paramName = nextParam(paramPrefix + i, params);
            elements.add(":" + paramName);
            params.put(paramName, extractValue(av.getValues().get(i)));
        }
        conditions.add(dialect.jsonKeysPredicateSql(predicate, target.ref(), elements)
                .orElseThrow(() -> unsupported(target.column(), op.getName())));
    }

    /** Handles "is" (enum literal), FILTER_IS_NULL, FILTER_IS_NOT_NULL. */
    private void applyNullPredicate(String opName, ObjectField op, ColumnRef target, List<String> conditions) {
        String colRef = target.ref();
        if (FILTER_IS.equals(opName)) {
            String enumValue = op.getValue() instanceof EnumValue ev ? ev.getName() : String.valueOf(extractValue(op.getValue()));
            if ("NULL".equalsIgnoreCase(enumValue)) {
                conditions.add(colRef + IS_NULL);
            } else if ("NOT_NULL".equalsIgnoreCase(enumValue)) {
                conditions.add(colRef + IS_NOT_NULL);
            } else {
                throw new IllegalArgumentException("'is' takes NULL or NOT_NULL, not " + enumValue);
            }
            return;
        }
        boolean truthy = ColumnValueCheck.requireTruth(target.table(), target.column(), opName, extractValue(op.getValue()));
        boolean wantsNull = FILTER_IS_NULL.equals(opName) == truthy;
        conditions.add(colRef + (wantsNull ? IS_NULL : IS_NOT_NULL));
    }

    /**
     * Appends a WHERE clause to the SQL builder from the field's where/filter argument.
     */
    public void applyWhere(StringBuilder sql, Field field, String alias, Map<String, Object> params) {
        applyWhere(sql, field, alias, params, null);
    }

    /**
     * Appends a WHERE clause with table name for enum type casting. Reads use
     * this SELECT-scoped form; mutations call the {@link RlsOp} overload.
     */
    public void applyWhere(StringBuilder sql, Field field, String alias, Map<String, Object> params, String tableName) {
        applyWhere(sql, field, alias, params, tableName, RlsOp.SELECT);
    }

    /**
     * Appends a WHERE clause for a specific operation so UPDATE/DELETE mutations
     * get RLS compiled for that operation rather than SELECT.
     */
    public void applyWhere(StringBuilder sql, Field field, String alias, Map<String, Object> params,
                           String tableName, RlsOp op) {
        List<String> conditions = new ArrayList<>();
        buildWhereConditions(field, alias, params, conditions, tableName, op);
        if (!conditions.isEmpty()) {
            sql.append(WHERE).append(String.join(AND, conditions));
        }
    }

    // === ORDER BY ===

    /**
     * Appends an ORDER BY clause to the SQL builder from the field's orderBy argument.
     */
    public void applyOrderBy(StringBuilder sql, Field field, String alias) {
        applyOrderBy(sql, field, alias, null);
    }

    public void applyOrderBy(StringBuilder sql, Field field, String alias, String tableName) {
        List<String> clauses = new ArrayList<>();
        for (String[] column : parseOrderBy(field, tableName)) {
            clauses.add(orderClause(alias + "." + dialect.quoteIdentifier(column[0]), column[1]));
        }
        if (!clauses.isEmpty()) {
            sql.append(ORDER_BY).append(joinCols(clauses));
        }
    }

    public List<String[]> parseOrderBy(Field field) {
        return parseOrderBy(field, null);
    }

    /**
     * The {@code orderBy} columns and directions, in the order written; the argument, or any direction in
     * it, may be a variable, and an unset one orders nothing. A list of such objects (Hasura's form) orders
     * by each element in turn.
     */
    public List<String[]> parseOrderBy(Field field, String tableName) {
        List<String[]> result = new ArrayList<>();
        Argument orderByArg = field.getArguments().stream()
                .filter(a -> ARG_ORDER_BY.equals(a.getName()))
                .findFirst().orElse(null);
        Value<?> value = orderByArg == null ? null : resolveVariable(orderByArg.getValue());
        if (value == null || value instanceof NullValue) return result;
        List<?> objects = value instanceof ArrayValue list ? list.getValues() : List.of(value);
        for (Object element : objects) {
            BoundValues.spend(1);
            Value<?> resolved = resolveVariable((Value<?>) element);
            if (resolved == null || resolved instanceof NullValue) continue;
            if (!(resolved instanceof ObjectValue ov)) {
                throw new IllegalArgumentException("Argument 'orderBy' must be an object of columns, or a list of them");
            }
            addOrderColumns(ov, tableName, result);
        }
        return result;
    }

    private void addOrderColumns(ObjectValue ov, String tableName, List<String[]> result) {
        for (ObjectField of : ov.getObjectFields()) {
            requireColumn(tableName, of.getName());
            Value<?> direction = resolveVariable(of.getValue());
            if (direction == null || direction instanceof NullValue) continue;
            String dir = switch (direction) {
                case EnumValue ev -> ev.getName();
                case StringValue sv -> sv.getValue();
                default -> throw new IllegalArgumentException("Invalid ORDER BY direction for '" + of.getName() + "'");
            };
            String upper = dir.toUpperCase();
            if (!ORDER_DIRECTIONS.contains(upper)) {
                throw new IllegalArgumentException("Invalid ORDER BY direction: " + dir);
            }
            result.add(new String[]{of.getName(), upper});
        }
    }

    private static final Set<String> ORDER_DIRECTIONS = Set.of("ASC", "DESC", "ASCNULLSLAST", "ASCNULLSFIRST",
            "DESCNULLSLAST", "DESCNULLSFIRST");

    /** {@code colRef} ordered by {@code dir}: ASC, DESC or one of the NULLs-placing directions. */
    public String orderClause(String colRef, String dir) {
        return parseOrderDirection(colRef, dir);
    }

    /**
     * Parses extended order direction values like AscNullsLast, DescNullsFirst.
     */
    private String parseOrderDirection(String colRef, String dir) {
        String upper = dir == null ? "" : dir.toUpperCase();
        return switch (upper) {
            case "ASCNULLSLAST" -> dialect.orderByNulls(colRef, ASC, "LAST");
            case "ASCNULLSFIRST" -> dialect.orderByNulls(colRef, ASC, "FIRST");
            case "DESCNULLSLAST" -> dialect.orderByNulls(colRef, DESC, "LAST");
            case "DESCNULLSFIRST" -> dialect.orderByNulls(colRef, DESC, "FIRST");
            case "ASC" -> colRef + " " + ASC;
            case "DESC" -> colRef + " " + DESC;
            default -> throw new IllegalArgumentException("Invalid ORDER BY direction: " + dir);
        };
    }

    // === LIMIT / OFFSET ===

    /**
     * Appends LIMIT and OFFSET clauses to the SQL builder, capped by maxRows.
     */
    public void applyLimit(StringBuilder sql, Field field, Map<String, Object> params) {
        applyLimit(sql, field, params, null);
    }

    /** As above, also capped by the caller's own row limit on {@code tableName}. */
    public void applyLimit(StringBuilder sql, Field field, Map<String, Object> params, String tableName) {
        int limit = rowCap(tableName);
        for (Argument arg : field.getArguments()) {
            if (ARG_LIMIT.equals(arg.getName()) || ARG_FIRST.equals(arg.getName())) {
                Integer value = nonNegative(arg);
                if (value != null) limit = Math.min(value, limit);
            }
        }
        String paramName = namedParam(P_LIMIT, params.size());
        sql.append(LIMIT).append(PARAM_PREFIX).append(paramName);
        params.put(paramName, limit);

        for (Argument arg : field.getArguments()) {
            if (ARG_OFFSET.equals(arg.getName())) {
                Integer value = nonNegative(arg);
                if (value != null) {
                    String offParam = "offset_" + params.size();
                    sql.append(" OFFSET :").append(offParam);
                    params.put(offParam, value);
                }
            }
        }
    }

    /**
     * LIMIT and OFFSET for a nested list: the caller's {@code limit} within the caller's own row limit on
     * {@code tableName}. Without either a nested list stays uncapped, unless nested lists are capped
     * ({@code app.cap-nested-lists}): then the engine's row cap is the default and the ceiling.
     */
    public void applyNestedLimit(StringBuilder sql, Field field, Map<String, Object> params, String tableName) {
        Integer limit = capNestedLists ? Integer.valueOf(rowCap(tableName)) : roleRowLimit(tableName);
        Integer offset = null;
        for (Argument arg : field.getArguments()) {
            if (!ARG_LIMIT.equals(arg.getName()) && !ARG_OFFSET.equals(arg.getName())) continue;
            Integer value = nonNegative(arg);
            if (value == null) continue;
            if (ARG_LIMIT.equals(arg.getName())) {
                limit = limit == null ? value : Math.min(value, limit);
            } else if (ARG_OFFSET.equals(arg.getName())) {
                offset = value;
            }
        }
        if (limit == null && offset != null) {
            limit = rowCap(tableName);
        }
        if (limit != null) {
            String limitParam = namedParam(P_LIMIT, params.size());
            sql.append(LIMIT).append(PARAM_PREFIX).append(limitParam);
            params.put(limitParam, limit);
        }
        if (offset != null) {
            String offsetParam = "offset_" + params.size();
            sql.append(" OFFSET :").append(offsetParam);
            params.put(offsetParam, offset);
        }
    }

    /** A paging argument's value (limit, offset, first, last), refused when negative; null when not given. */
    public Integer nonNegative(Argument arg) {
        Integer value = resolveIntArg(arg.getName(), arg.getValue(), boundVariables());
        if (value != null && value < 0) {
            throw new IllegalArgumentException("Argument '" + arg.getName() + "' must be 0 or more, not " + value);
        }
        return value;
    }

    // === Parameter helpers ===

    /**
     * Generates a unique parameter name using the prefix and current param map size.
     */
    public String nextParam(String prefix, Map<String, Object> params) {
        return paramSafe(prefix) + "_" + params.size();
    }

    // === Value extraction ===

    /**
     * ScopedValue holding the current operation's GraphQL variables map.
     * Bound by {@link SqlCompiler#compile(graphql.language.Document, Map)} for the duration of
     * compilation so that nested {@link #extractValue}, {@link #nonNegative}
     * and {@link #resolveStringArg} calls can resolve {@code $var} references
     * without threading the map through every method signature.
     */
    public static final ScopedValue<Map<String, Object>> CURRENT_VARIABLES = ScopedValue.newInstance();

    static Map<String, Object> boundVariables() {
        return CURRENT_VARIABLES.isBound() ? CURRENT_VARIABLES.get() : Map.of();
    }

    public Object extractValue(Value<?> value) {
        return extractValue(value, boundVariables());
    }

    /**
     * Converts a GraphQL Value to a Java object, resolving variables from the provided map.
     * ObjectValue and ArrayValue serialize to compact JSON strings so they
     * can be bound directly to Postgres jsonb columns.
     */
    public Object extractValue(Value<?> value, Map<String, Object> variables) {
        if (value instanceof VariableReference vr) {
            if (!variables.containsKey(vr.getName())) {
                throw new IllegalArgumentException("Variable '$" + vr.getName() + "' has no value");
            }
            return variables.get(vr.getName());
        }
        if (value instanceof IntValue iv) return integer(iv.getValue());
        if (value instanceof StringValue sv) return sv.getValue();
        if (value instanceof FloatValue fv) return fv.getValue();
        if (value instanceof BooleanValue bv) return bv.isValue();
        if (value instanceof EnumValue ev) return ev.getName();
        if (value instanceof NullValue) return null;
        if (value instanceof ObjectValue ov) return jsonString(ov);
        if (value instanceof ArrayValue av) return jsonString(av);
        return value.toString();
    }

    /** An integer literal as the smallest Java type that holds it. */
    static Object integer(BigInteger value) {
        if (value.bitLength() < Integer.SIZE) return value.intValue();
        return value.bitLength() < Long.SIZE ? value.longValue() : value;
    }

    /**
     * {@code value} with a variable replaced by the literal it holds, or null when the variable is unset; a
     * filter given whole or in part through variables then compiles exactly as if written inline.
     */
    private static Value<?> resolveVariable(Value<?> value) {
        if (!(value instanceof VariableReference variable)) return value;
        Map<String, Object> variables = boundVariables();
        if (!variables.containsKey(variable.getName())) return null;
        return BoundValues.literalOf(variable.getName(), () -> literal(variables.get(variable.getName())));
    }

    /** {@code value} with a variable, at its top, replaced by the literal it holds; null when the variable is unset. */
    public Value<?> resolvedValue(Value<?> value) {
        Value<?> resolved = resolveVariable(value);
        // A list read this way (distinctOn, a conflict's columns) is written into the SQL by every field using it.
        if (resolved instanceof ArrayValue list) BoundValues.spend(list.getValues().size());
        return resolved;
    }

    /** As {@link #resolveVariable}, but an unset variable is refused: a filter part without a value is not a filter. */
    private static Value<?> requireValue(Value<?> value) {
        Value<?> resolved = resolveVariable(value);
        if (resolved == null) {
            throw new IllegalArgumentException("Variable '$" + ((VariableReference) value).getName() + "' has no value");
        }
        return resolved;
    }

    /** An operator's operand: a list or object variable becomes its literal; a scalar variable binds as it is. */
    private static Value<?> operand(Value<?> value) {
        if (!(value instanceof VariableReference)) return value;
        Value<?> resolved = requireValue(value);
        return resolved instanceof ArrayValue || resolved instanceof ObjectValue ? resolved : value;
    }

    /** A variable's JSON value as the GraphQL literal a client would have written inline. */
    static Value<?> literal(Object value) {
        return switch (value) {
            case null -> NullValue.of();
            case Map<?, ?> map -> {
                ObjectValue.Builder object = ObjectValue.newObjectValue();
                map.forEach((key, item) -> object.objectField(new ObjectField(String.valueOf(key), literal(item))));
                yield object.build();
            }
            // A list without filters is built in one go.
            case Collection<?> items when BoundValues.counting() && items.stream().noneMatch(Map.class::isInstance) ->
                    ArrayValue.newArrayValue().values(items.stream().<Value>map(FilterBuilder::literal).toList()).build();
            case Collection<?> items -> {
                ArrayValue.Builder array = ArrayValue.newArrayValue();
                items.forEach(item -> array.value(literal(item)));
                yield array.build();
            }
            case Boolean bool -> BooleanValue.of(bool);
            case Number number -> numberLiteral(number);
            default -> StringValue.of(value.toString());
        };
    }

    private static Value<?> numberLiteral(Number number) {
        if (number instanceof BigInteger integer) return new IntValue(integer);
        if (number instanceof Integer || number instanceof Long || number instanceof Short || number instanceof Byte) {
            return new IntValue(BigInteger.valueOf(number.longValue()));
        }
        return new FloatValue(number instanceof BigDecimal decimal ? decimal : new BigDecimal(number.toString()));
    }

    /**
     * Serializes a GraphQL literal value tree to a compact JSON string —
     * used for binding {@code ObjectValue} / {@code ArrayValue} arguments
     * to Postgres jsonb columns via the {@code contains} / {@code containedBy}
     * / {@code eq} / {@code neq} operators on {@link io.github.excalibase.schema.GraphqlConstants#FILTER_JSON_CONTAINS JsonFilterInput}.
     */
    private String jsonString(Value<?> value) {
        if (value instanceof VariableReference) return jsonString(requireValue(value));
        if (value instanceof StringValue sv) return quoteJson(sv.getValue());
        if (value instanceof IntValue iv) return iv.getValue().toString();
        if (value instanceof FloatValue fv) return fv.getValue().toString();
        if (value instanceof BooleanValue bv) return Boolean.toString(bv.isValue());
        if (value instanceof NullValue) return "null";
        if (value instanceof EnumValue ev) return quoteJson(ev.getName());
        if (value instanceof ArrayValue av) return jsonStringFromArray(av);
        if (value instanceof ObjectValue ov) return jsonStringFromObject(ov);
        return quoteJson(value.toString());
    }

    private String jsonStringFromArray(ArrayValue av) {
        StringBuilder sb = new StringBuilder("[");
        @SuppressWarnings("unchecked")
        List<Value<?>> items = (List<Value<?>>) (List<?>) av.getValues();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(jsonString(items.get(i)));
        }
        return sb.append(']').toString();
    }

    private String jsonStringFromObject(ObjectValue ov) {
        StringBuilder sb = new StringBuilder("{");
        List<ObjectField> fields = ov.getObjectFields();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(quoteJson(fields.get(i).getName())).append(':').append(jsonString(fields.get(i).getValue()));
        }
        return sb.append('}').toString();
    }

    /**
     * True when {@code pgType} names a JSON-family column type. Used by the
     * compile-time dispatch of shared operators like {@code contains}, which
     * have different semantics on text ({@code LIKE}) vs jsonb ({@code @>}).
     */
    private static boolean isJsonType(String pgType) {
        if (pgType == null) return false;
        String type = pgType.toLowerCase();
        return type.equals("json") || type.equals("jsonb") || type.equals("_json") || type.equals("_jsonb");
    }

    private String quoteJson(String input) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    /**
     * The integer argument {@code name} holds, literal or variable; null when not given.
     */
    private static Integer resolveIntArg(String name, Value<?> value, Map<String, Object> variables) {
        if (value instanceof VariableReference vr) return IntArguments.read(name, variables.get(vr.getName()));
        return value instanceof NullValue ? null : IntArguments.read(name, value);
    }

    /**
     * Resolves a string from a GraphQL Value, supporting variable references.
     */
    public String resolveStringArg(Value<?> value, Map<String, Object> variables) {
        if (value instanceof VariableReference vr && variables.containsKey(vr.getName())) {
            Object resolved = variables.get(vr.getName());
            return resolved != null ? resolved.toString() : null;
        }
        if (value instanceof StringValue sv) return sv.getValue();
        return null;
    }

    /**
     * Returns the configured maximum rows.
     */
    public int getMaxRows() {
        return maxRows;
    }

    /** The most rows one select of {@code tableName} returns: app.max-rows, lowered by the role's own limit. */
    public int rowCap(String tableName) {
        Integer roleLimit = tableName == null ? null : access.rowLimit(tableName);
        return roleLimit == null ? maxRows : Math.min(roleLimit, maxRows);
    }

    /** The caller's own row limit on {@code tableName}, or null when it has none. */
    public Integer roleRowLimit(String tableName) {
        return tableName == null ? null : access.rowLimit(tableName);
    }

    public TableAccess access() {
        return access;
    }
}
