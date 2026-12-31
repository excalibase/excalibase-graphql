package io.github.excalibase.compiler;

import graphql.language.ArrayValue;
import graphql.language.Node;
import graphql.language.ObjectValue;
import graphql.language.StringValue;
import graphql.language.Value;
import graphql.language.VariableReference;
import io.github.excalibase.SqlDialect;

import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Counts the values one request binds or copies while its SQL is built, and refuses a request over its limit: a
 * filter or a list of rows held in a variable is used again by every field that names it. Outside {@link #counted}
 * nothing is counted.
 *
 * <p>A request is counted as {@link #sent} counts it, every scalar, list and object one value and every
 * {@value #TEXT_PER_VALUE} characters of a text or key one more, so that what it is allowed and what it spends
 * are one measure.
 */
final class BoundValues {

    /** What one Postgres statement takes, so a read over it cannot succeed there. */
    static final int MAX_VALUES = 65_535;
    private static final int TEXT_PER_VALUE = 256;
    /** A value may be bound twice before it counts as repeated: a connection filters its page and its total. */
    private static final int USES_SENT = 2;
    private static final ScopedValue<BoundValues> CURRENT = ScopedValue.newInstance();

    static final int REPEATS = 2_000;
    /** A shorter list is bound item by item the first time, as before, so the plans of everyday requests stay as they are. */
    static final int SHARED_FROM = 100;
    private final Map<String, Value<?>> literals = new HashMap<>();
    private final Map<ArrayValue, Map<String, SqlDialect.SharedList>> lists = new IdentityHashMap<>();
    private final Map<ArrayValue, Integer> uses = new IdentityHashMap<>();

    private final long maxItems;
    private long left;
    private long itemsLeft;

    private BoundValues(long limit, long maxItems) {
        this.left = limit;
        this.maxItems = maxItems;
        this.itemsLeft = maxItems;
    }

    /**
     * Runs {@code build} under a limit of {@value #REPEATS} beyond what the request sends, so only repetition is
     * bounded. A read is one statement and never gets more than {@link #MAX_VALUES}. A write is several, so it may
     * bind twice what it sends. {@code maxItems} is what the dialect takes in the lists of one statement.
     */
    static <T> T counted(boolean oneStatement, long maxItems, long written, Map<String, Object> variables,
                         ScopedValue.CallableOp<T, RuntimeException> build) {
        long limit = REPEATS + (oneStatement ? written + leaves(variables) : USES_SENT * (written + sent(variables)));
        BoundValues values = new BoundValues(oneStatement ? Math.min(MAX_VALUES, limit) : limit, maxItems);
        return ScopedValue.where(CURRENT, values).call(build);
    }

    /** One value bound as a whole, whether a scalar or an object sent as JSON text. */
    static void spend(Value<?> value) {
        if (!CURRENT.isBound()) return;
        spend(sent(value));
    }

    /** Only what a client pays for with a value of its own; a list or an object around them is no value. */
    private static long leaves(Object value) {
        return switch (value) {
            case Map<?, ?> map ->
                    map.values().stream().mapToLong(BoundValues::leaves).sum();
            case Collection<?> items -> items.stream().mapToLong(BoundValues::leaves).sum();
            case null, default -> sent(value);
        };
    }

    /** As {@link #spend(Value)}, for a list bound item by item. */
    static void spendEach(Value<?> list) {
        if (!CURRENT.isBound()) return;
        if (list instanceof ArrayValue array && !array.getValues().isEmpty()) {
            array.getValues().forEach(BoundValues::spend);
        } else {
            spend(list);
        }
    }

    /** A row to write: one value or more for each column it sends, and one for a row that sends none. */
    static void spendRow(Map<?, ?> row) {
        if (!CURRENT.isBound()) return;
        long values = 0;
        for (Object value : row.values()) {
            values += sent(value);
        }
        spend(Math.max(1, values));
    }

    /** Text of the caller that is copied for every use of it, apart from a bound value: an alias, a cursor. */
    static void spendText(String text) {
        spend(text.length() / TEXT_PER_VALUE);
    }

    /** How many values are written in the query text itself, a fragment counted once however often it is used. */
    static long written(Node<?> node) {
        if (node instanceof Value<?> value && !(node instanceof VariableReference)) {
            return value instanceof ArrayValue || value instanceof ObjectValue ? inner(node) : sent(value);
        }
        return inner(node);
    }

    private static long inner(Node<?> node) {
        long sum = 0;
        for (Node<?> child : node.getChildren()) sum += written(child);
        return sum;
    }

    /**
     * The literal a variable holds, made once for all the fields that use it when it has a list in it, which is
     * known again by its identity. Any other is made anew for each use and not kept.
     */
    static Value<?> literalOf(String name, Supplier<Value<?>> made) {
        if (!CURRENT.isBound()) return made.get();
        Map<String, Value<?>> all = CURRENT.get().literals;
        Value<?> known = all.get(name);
        if (known != null) return known;
        Value<?> literal = made.get();
        if (holdsList(literal)) all.put(name, literal);
        return literal;
    }

    private static boolean holdsList(Value<?> value) {
        return switch (value) {
            case ArrayValue list when list.getValues().size() > 1
                    && !(list.getValues().getFirst() instanceof ObjectValue) -> true;
            case ArrayValue list -> list.getValues().stream().anyMatch(BoundValues::holdsList);
            case ObjectValue object -> object.getObjectFields().stream().anyMatch(field -> holdsList(field.getValue()));
            case null, default -> false;
        };
    }

    /** The one value {@code list} is bound as for {@code column}, made once for the request; every use of it costs its length. */
    static SqlDialect.SharedList shared(ArrayValue list, String column, Supplier<SqlDialect.SharedList> made) {
        return CURRENT.get().lists.computeIfAbsent(list, any -> new HashMap<>())
                .computeIfAbsent(column, any -> made.get());
    }

    /** Counts the items of a list for one use of it, before it is made into anything. */
    static void spendItems(ArrayValue list) {
        if (!CURRENT.isBound()) return;
        BoundValues values = CURRENT.get();
        values.itemsLeft -= list.getValues().size();
        if (values.itemsLeft < 0) {
            throw new QueryRejectedException("The request uses more values than one request may: its lists may have "
                    + values.maxItems + " items in all, a list counted again for every field that uses it. "
                    + "Send shorter lists, or ask for fewer fields at a time");
        }
    }

    /** The next write of a mutation is a statement of its own. */
    static void nextStatement() {
        if (CURRENT.isBound()) CURRENT.get().itemsLeft = CURRENT.get().maxItems;
    }

    static void spendShared(SqlDialect.SharedList list) { spend(1L + list.length() / (2 * TEXT_PER_VALUE)); }

    /** Counts one more use of a list: 1 for the first. 0 when nothing is counted, or the list is too short to share. */
    static int use(ArrayValue list) {
        return CURRENT.isBound() && list.getValues().size() > 1 ? CURRENT.get().uses.merge(list, 1, Integer::sum) : 0;
    }

    static boolean counting() { return CURRENT.isBound(); }

    static void spend(long count) {
        if (!CURRENT.isBound()) return;
        BoundValues values = CURRENT.get();
        values.left -= count;
        if (values.left < 0) {
            throw new QueryRejectedException("The request uses more values than one request may: send fewer, "
                    + "or do not repeat one list across many fields");
        }
    }

    /** What is left to spend; a caller compares two readings to see whether a part of a request cost anything. */
    static long left() {
        return CURRENT.isBound() ? CURRENT.get().left : 0;
    }

    /** How many values a request sends: every scalar, list and object, a long text or key counted by its length. */
    private static long sent(Value<?> value) {
        return switch (value) {
            case VariableReference variable -> sent(FilterBuilder.boundVariables().get(variable.getName()));
            case StringValue text -> 1L + text.getValue().length() / TEXT_PER_VALUE;
            case ArrayValue array -> 1 + array.getValues().stream().mapToLong(BoundValues::sent).sum();
            case ObjectValue object -> 1 + object.getObjectFields().stream()
                    .mapToLong(field -> field.getName().length() / TEXT_PER_VALUE + sent(field.getValue())).sum();
            case null, default -> 1;
        };
    }

    private static long sent(Object value) {
        return switch (value) {
            case CharSequence text -> 1L + text.length() / TEXT_PER_VALUE;
            case Map<?, ?> map -> 1 + map.entrySet().stream()
                    .mapToLong(entry -> String.valueOf(entry.getKey()).length() / TEXT_PER_VALUE + sent(entry.getValue()))
                    .sum();
            case Collection<?> items -> 1 + items.stream().mapToLong(BoundValues::sent).sum();
            case null, default -> 1;
        };
    }
}
