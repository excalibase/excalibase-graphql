package io.github.excalibase.compiler;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.SqlDialect;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static io.github.excalibase.compiler.SqlKeywords.AND;
import static io.github.excalibase.compiler.SqlKeywords.IS_NOT_NULL;
import static io.github.excalibase.compiler.SqlKeywords.IS_NULL;

/**
 * The rows strictly past a position in an order: the row-value comparison {@code (k1, …, kn) > (v1, …, vn)} written
 * out key by key, each key in its own direction and NULL-aware. GraphQL connections and REST pages share it.
 */
public final class KeysetPredicate {

    /** Reads a cursor's values: decimals stay exact, and whole numbers above 2^53 are not rounded. */
    public static final ObjectMapper CURSOR_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private KeysetPredicate() {
    }

    /** One key of an order: its column, its direction and whether its NULLs come after every value. */
    public record Key(String column, boolean descending, boolean nullsLast) {
        public Key reversed() {
            return new Key(column, !descending, !nullsLast);
        }

        /**
         * A key where {@code nulls} ({@code "NULLS FIRST"}, {@code "NULLS LAST"}, or null when not given) puts its
         * NULLs; when not given, where {@code dialect} sorts them by default.
         */
        public static Key of(String column, boolean descending, String nulls, SqlDialect dialect) {
            if (nulls == null) return new Key(column, descending, dialect.nullsLastByDefault(descending));
            return new Key(column, descending, "NULLS LAST".equalsIgnoreCase(nulls));
        }
    }

    /** A value bound for comparison with a column: the SQL that stands for it, its parameter already set. */
    @FunctionalInterface
    public interface Binder {
        String bind(String column, Object value);

        /** The SQL that stands for the column, written {@code columnRef}, where it is compared with a bound value. */
        default String compared(String column, String columnRef) {
            return columnRef;
        }
    }

    /**
     * Rows strictly past {@code values} (one per key) in the order of {@code keys}; {@code columnRef} writes a
     * column as the query names it. {@code 1 = 0} when no row can be.
     */
    public static String past(List<Key> keys, List<Object> values, UnaryOperator<String> columnRef, Binder binder) {
        List<String> alternatives = new ArrayList<>();
        List<String> equalPrefix = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            Key key = keys.get(i);
            String col = columnRef.apply(key.column());
            Object value = values.get(i);
            String compared = binder.compared(key.column(), col);
            String beyond = beyond(col, compared, key, value, binder);
            if (beyond != null) {
                List<String> terms = new ArrayList<>(equalPrefix);
                terms.add(beyond);
                alternatives.add("(" + String.join(AND, terms) + ")");
            }
            equalPrefix.add(value == null ? col + IS_NULL : compared + " = " + binder.bind(key.column(), value));
        }
        return alternatives.isEmpty() ? "1 = 0" : "(" + String.join(" OR ", alternatives) + ")";
    }

    /** Rows whose {@code col} sorts strictly past {@code value} in {@code key}'s order; null when none can. */
    private static String beyond(String col, String compared, Key key, Object value, Binder binder) {
        if (value == null) {
            return key.nullsLast() ? null : col + IS_NOT_NULL;
        }
        String past = compared + (key.descending() ? " < " : " > ") + binder.bind(key.column(), value);
        return key.nullsLast() ? "(" + past + " OR " + col + IS_NULL + ")" : past;
    }
}
