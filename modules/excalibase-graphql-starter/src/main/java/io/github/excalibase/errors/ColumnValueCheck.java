package io.github.excalibase.errors;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import io.github.excalibase.rls.BooleanWords;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Refuses a filter value its column's type cannot hold before the query runs, so the client hears which
 * column was wrong instead of a database error or rows matched by a value the database read as 0 or false.
 * Only string values of uuid, true/false and number columns are judged; anything else (temporal input is
 * too varied to judge safely) is left to the database.
 */
public final class ColumnValueCheck {

    private static final Set<String> INTEGERS = Set.of("smallint", "integer", "bigint", "int", "int2", "int4",
            "int8", "mediumint", "serial", "smallserial", "bigserial");
    private static final Set<String> DECIMALS = Set.of("numeric", "real", "double precision", "float4", "float8");
    /** MySQL names: MySQL reads NaN or Infinity as 0, so only plain numbers are taken. */
    private static final Set<String> PLAIN_DECIMALS = Set.of("float", "double", "decimal", "year", "bit");
    private static final Set<String> BOOLEANS = Set.of("boolean", "bool");
    private static final String TINYINT = "tinyint";
    private static final String A_NUMBER = "a number";
    private static final String TRUE_OR_FALSE = "true or false";
    private static final Set<String> SPECIAL_FLOATS = Set.of("nan", "infinity", "+infinity", "-infinity", "inf",
            "+inf", "-inf");
    private static final JsonFactory JSON_SYNTAX = JsonFactory.builder().streamReadConstraints(StreamReadConstraints
            .builder().maxNameLength(Integer.MAX_VALUE).maxStringLength(Integer.MAX_VALUE)
            .maxNumberLength(Integer.MAX_VALUE).maxNestingDepth(Integer.MAX_VALUE).build()).build();
    private static final Pattern UUID_HEX = Pattern.compile("[0-9a-fA-F]{32}");
    /** Binary types in every database's names: a value that starts with {@code \x} is hex there. */
    private static final Set<String> BINARIES = Set.of("bytea", "binary", "varbinary", "tinyblob", "blob",
            "mediumblob", "longblob");
    private static final Pattern HEX_PAIRS = Pattern.compile("\\\\x(?:[0-9a-fA-F]{2})*");

    private ColumnValueCheck() {
    }

    /** @throws DataErrorException {@code invalid_value} naming {@code column} when {@code value} cannot be its type */
    public static void require(String table, String column, String type, Object value) {
        if (type == null || value == null) {
            return;
        }
        String normalized = type.toLowerCase(Locale.ROOT);
        String expected = null;
        if (value instanceof String text) {
            expected = expectedType(normalized, text.trim());
        } else if (isOneValueType(normalized) && (value instanceof Collection<?> || value instanceof Map<?, ?>)) {
            expected = "one value";
        } else if (BOOLEANS.contains(normalized) && truth(value) == null) {
            expected = TRUE_OR_FALSE;
        }
        if (expected != null) {
            throw refusal(table, column, value, expected);
        }
    }

    /**
     * The true/false value an {@code isNull} or {@code isNotNull} operand names.
     *
     * @throws DataErrorException {@code invalid_value} naming {@code column} when it names neither
     */
    public static boolean requireTruth(String table, String column, String operator, Object value) {
        Boolean truth = truth(value);
        if (truth == null) {
            throw refusal(table, column, value, TRUE_OR_FALSE + " for " + operator);
        }
        return truth;
    }

    private static DataErrorException refusal(String table, String column, Object value, String expected) {
        String shown = value instanceof String ? "\"" + value + "\"" : String.valueOf(value);
        return new DataErrorException(DataError.invalidValue(column, "Invalid value for column '" + column
                + "' of " + table + ": " + shown + " is not " + expected));
    }

    /** A boolean, a true/false word, or the whole number 1 or 0 as the boolean it names; anything else null. */
    private static Boolean truth(Object value) {
        return switch (value) {
            case Boolean bool -> bool;
            case String text -> BooleanWords.read(text).orElse(null);
            case Integer _, Long _, Short _, Byte _, BigInteger _ -> switch (value.toString()) {
                case "1" -> Boolean.TRUE;
                case "0" -> Boolean.FALSE;
                default -> null;
            };
            case null, default -> null;
        };
    }

    private static boolean isOneValueType(String type) {
        return BOOLEANS.contains(type) || TINYINT.equals(type) || PLAIN_DECIMALS.contains(type) || INTEGERS.contains(type)
                || DECIMALS.contains(type) || "uuid".equals(type);
    }

    /**
     * @throws DataErrorException {@code invalid_value} naming {@code column} when {@code text} is not one JSON value.
     * Only the syntax is read, token by token, so the size and depth of a value are judged where values are counted.
     */
    public static void requireJson(String table, String column, String text) {
        try (JsonParser parser = JSON_SYNTAX.createParser(text)) {
            if (parser.nextToken() != null) {
                parser.skipChildren();
                if (parser.nextToken() == null) {
                    return;
                }
            }
        } catch (IOException _) {
            // refused below
        }
        throw new DataErrorException(DataError.invalidValue(column, "Invalid value for column '" + column + "' of "
                + table + ": the text is not JSON"));
    }

    /** The kind of value {@code type} needs when {@code text} is not one, else null. */
    private static String expectedType(String type, String text) {
        if (BINARIES.contains(type)) {
            // Other text is taken as each database takes it today; only the hex form is read here, so it must be whole.
            return text.startsWith("\\x") && !HEX_PAIRS.matcher(text).matches() ? "\\x followed by pairs of hex digits"
                    : null;
        }
        if ("uuid".equals(type)) {
            return isUuid(text) ? null : "a uuid";
        }
        if (BOOLEANS.contains(type)) {
            return BooleanWords.read(text).isPresent() ? null : TRUE_OR_FALSE;
        }
        if (TINYINT.equals(type)) {
            return isPlainNumber(text) || isTrueOrFalse(text) ? null : A_NUMBER;
        }
        if (PLAIN_DECIMALS.contains(type)) {
            return isPlainNumber(text) || "bit".equals(type) && text.startsWith("\\x") ? null : A_NUMBER;
        }
        if (INTEGERS.contains(type)) {
            return isInteger(text) ? null : "an integer";
        }
        if (DECIMALS.contains(type)) {
            return isDecimal(text) ? null : A_NUMBER;
        }
        return null;
    }

    /**
     * {@code value} as the column compares it: a true/false word or 1/0 as a boolean on a true/false column, and
     * {@code true}/{@code false} as one on a MySQL tinyint; anything else unchanged.
     */
    public static Object comparable(String type, Object value) {
        if (type == null || value == null) {
            return value;
        }
        String normalized = type.toLowerCase(Locale.ROOT);
        if (BOOLEANS.contains(normalized)) {
            Boolean truth = truth(value);
            return truth == null ? value : truth;
        }
        if (TINYINT.equals(normalized) && value instanceof String text && isTrueOrFalse(text.strip())) {
            return Boolean.valueOf(text.strip().toLowerCase(Locale.ROOT));
        }
        return value;
    }

    /**
     * {@code value} as a write to a true/false column stores it: a true/false word, or 1 or 0, as the boolean it names.
     *
     * @throws DataErrorException {@code invalid_value} naming {@code column} for any other text, number or list
     */
    public static Object writable(String table, String column, String type, Object value) {
        if (type == null || value == null || value instanceof Boolean || !BOOLEANS.contains(type.toLowerCase(Locale.ROOT))) {
            return value;
        }
        require(table, column, type, value);
        return comparable(type, value);
    }

    private static boolean isTrueOrFalse(String text) {
        return "true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text);
    }

    /** Postgres accepts upper or lower case, optional braces and hyphens between groups of digits. */
    private static boolean isUuid(String text) {
        String bare = text.startsWith("{") && text.endsWith("}") ? text.substring(1, text.length() - 1) : text;
        return UUID_HEX.matcher(bare.replace("-", "")).matches();
    }

    private static boolean isInteger(String text) {
        try {
            new BigInteger(text.startsWith("+") ? text.substring(1) : text);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static boolean isPlainNumber(String text) {
        try {
            new BigDecimal(text);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static boolean isDecimal(String text) {
        if (SPECIAL_FLOATS.contains(text.toLowerCase(Locale.ROOT))) {
            return true;
        }
        try {
            new BigDecimal(text);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }
}
