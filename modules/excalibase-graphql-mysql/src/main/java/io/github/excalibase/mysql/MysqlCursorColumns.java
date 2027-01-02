package io.github.excalibase.mysql;

import io.github.excalibase.SqlDialect.CursorColumn;
import io.github.excalibase.schema.SchemaInfo.ColumnDeclaration;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How each MySQL type is carried by a page cursor; a type not named here gets none. MySQL's casts do not fail on a
 * text they cannot read (they answer 0 or NULL), so every pair says which texts it takes.
 */
final class MysqlCursorColumns {

    /** Longer than any cursor may be, so a value written as this is refused one. */
    private static final String TOO_LONG = "REPEAT('x', 6001)";
    private static final Pattern DECLARED = Pattern.compile("^([a-z]+)(?:\\((\\d+)(?:,(\\d+))?\\))?");
    private static final String CHAR = "CHAR";
    private static final String UNSIGNED_TYPE = "UNSIGNED";
    private static final Pattern SIGNED = Pattern.compile("-?\\d{1,19}");
    private static final Pattern UNSIGNED = Pattern.compile("\\d{1,20}");
    private static final Pattern DECIMAL = Pattern.compile("-?\\d{1,65}(\\.\\d{1,30})?");
    private static final Pattern FLOATING = Pattern.compile("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?");
    private static final Pattern HEX = Pattern.compile("([0-9A-Fa-f]{2})*");
    private static final Pattern TIME = Pattern.compile("-?\\d{2,3}:[0-5]\\d:[0-5]\\d(\\.\\d{1,6})?");
    private static final Pattern DATE = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern DATE_TIME = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}) ([01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d(\\.\\d{1,6})?");

    private MysqlCursorColumns() {
    }

    static Optional<CursorColumn> of(String col, ColumnDeclaration declaration) {
        if (declaration == null || declaration.columnType() == null) return Optional.empty();
        String declared = declaration.columnType().toLowerCase(Locale.ROOT);
        Matcher type = DECLARED.matcher(declared);
        if (!type.find()) return Optional.empty();
        String name = type.group(1);
        String length = type.group(2) == null ? "0" : type.group(2);
        String asChar = cast(col, CHAR);
        return Optional.ofNullable(switch (name) {
            case "tinyint", "smallint", "mediumint", "int", "bigint" -> declared.contains("unsigned")
                    ? pair(asChar, col, UNSIGNED_TYPE, matching(UNSIGNED))
                    : pair(asChar, col, "SIGNED", matching(SIGNED));
            case "year" -> pair(asChar, col, UNSIGNED_TYPE, matching(UNSIGNED));
            case "decimal" -> pair(asChar, col,
                    "DECIMAL(" + length + "," + (type.group(3) == null ? "0" : type.group(3)) + ")", matching(DECIMAL));
            // A FLOAT's own text has six digits; as a DOUBLE it has them all.
            case "float" -> pair(cast(cast(col, "DOUBLE"), CHAR), col, "FLOAT", matching(FLOATING));
            case "double" -> pair(asChar, col, "DOUBLE", matching(FLOATING));
            case "date" -> pair(asChar, col, "DATE", MysqlCursorColumns::isDate);
            case "datetime", "timestamp" -> pair(asChar, col, "DATETIME(" + length + ")", MysqlCursorColumns::isDateTime);
            case "time" -> pair(asChar, col, "TIME(" + length + ")", matching(TIME));
            case "char", "varchar", "tinytext", "text", "mediumtext", "longtext" ->
                    new CursorColumn(text(col, declaration), col, UnaryOperator.identity(), value -> true);
            case "binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob" ->
                    new CursorColumn("HEX(" + col + ")", col, param -> "UNHEX(" + param + ")", matching(HEX));
            // Sorted by position, not by label, and by the bits, not by their bytes' text.
            case "bit", "enum" -> position(col + "+0");
            // A SET's col+0 is a DOUBLE, which loses the low members of a large one.
            case "set" -> members(cast(col, UNSIGNED_TYPE));
            default -> null;
        });
    }

    /**
     * A collation that pads is sorted by the first {@code max_sort_length} bytes of each value while a comparison
     * reads all of it, so a longer value has no position. The {@code _0900_} collations do not pad.
     */
    private static String text(String col, ColumnDeclaration declaration) {
        if (declaration.collation() != null && declaration.collation().contains("_0900_")) return col;
        String written = wide(declaration.charset()) ? "CONVERT(" + col + " USING utf8mb4)" : col;
        return "IF(LENGTH(WEIGHT_STRING(" + col + ")) >= @@max_sort_length, " + TOO_LONG + ", " + written + ")";
    }

    /** MySQL's JSON functions write such a text with its zero bytes ({@code "\\u0000a"}), which is another text. */
    private static boolean wide(String charset) {
        return charset != null && (charset.startsWith("utf16") || charset.equals("utf32") || charset.equals("ucs2"));
    }

    private static CursorColumn pair(String write, String compare, String castTo, Predicate<String> shape) {
        return new CursorColumn(write, compare, param -> cast(param, castTo), shape);
    }

    private static CursorColumn position(String number) {
        return pair(cast(number, CHAR), number, UNSIGNED_TYPE, matching(UNSIGNED));
    }

    /**
     * A SET is its members' bits. {@code col+0} is a DOUBLE, which loses the low ones of a large set, and ORDER BY
     * on the column itself puts a set holding the 64th member first when it sorts the rows, last when it reads an
     * index. So the page is ordered by the unsigned number it compares.
     */
    private static CursorColumn members(String number) {
        CursorColumn pair = position(number);
        return new CursorColumn(pair.write(), pair.compare(), pair.read(), pair.shape(), true);
    }

    private static Predicate<String> matching(Pattern pattern) {
        return text -> pattern.matcher(text).matches();
    }

    /** A day of the calendar: CAST reads year 0, month 0, day 0 and the 30th of February as NULL or another day. */
    private static boolean isDate(String text) {
        Matcher date = DATE.matcher(text);
        if (!date.matches() || Integer.parseInt(date.group(1)) == 0) return false;
        try {
            LocalDate.of(Integer.parseInt(date.group(1)), Integer.parseInt(date.group(2)), Integer.parseInt(date.group(3)));
            return true;
        } catch (DateTimeException _) {
            return false;
        }
    }

    private static boolean isDateTime(String text) {
        Matcher dateTime = DATE_TIME.matcher(text);
        return dateTime.matches() && isDate(dateTime.group(1));
    }

    private static String cast(String expression, String type) {
        return "CAST(" + expression + " AS " + type + ")";
    }
}
