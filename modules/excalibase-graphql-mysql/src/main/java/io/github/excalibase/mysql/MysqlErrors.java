package io.github.excalibase.mysql;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrors;

import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL errors a client can act on, read from the server's error number. MySQL reports duplicate keys and
 * foreign keys under one SQLSTATE (23000) and names the schema and the database user in some messages, so
 * those messages are rebuilt from the parts that are safe to answer.
 */
final class MysqlErrors {

    private static final int DUPLICATE_ENTRY = 1062;
    private static final int ROW_IS_REFERENCED = 1451;
    private static final int NO_REFERENCED_ROW = 1452;
    private static final int CHECK_VIOLATED = 3819;
    private static final int COLUMN_CANNOT_BE_NULL = 1048;
    private static final int NO_DEFAULT_VALUE = 1364;
    private static final int SIGNAL = 1644;
    private static final int TABLE_ACCESS_DENIED = 1142;
    private static final int COLUMN_ACCESS_DENIED = 1143;
    private static final int TRUNCATED_WRONG_VALUE = 1292;
    private static final int INCORRECT_VALUE = 1366;
    private static final int DATA_TRUNCATED = 1265;
    private static final int DATA_TOO_LONG = 1406;
    private static final int OUT_OF_RANGE = 1264;
    private static final int FULL_TEXT_INDEX_MISSING = 1191;
    private static final int LOCK_WAIT_TIMEOUT = 1205;
    private static final int DEADLOCK = 1213;
    private static final int SERVER_OPTION_PREVENTS_STATEMENT = 1290;
    private static final int READ_ONLY_TRANSACTION = 1792;
    private static final int READ_ONLY_MODE = 1836;
    private static final int UNKNOWN_COLUMN = 1054;
    private static final int PARSE_ERROR = 1064;
    private static final int NO_SUCH_TABLE = 1146;
    /**
     * What MySQL raises for a regular expression it cannot compile or finish: syntax, escape, parenthesis, interval,
     * back reference, look-behind, bracket, range, stack, time and size. Its internal regex error (3687) is not one.
     */
    private static final Set<Integer> BAD_REGEX = Set.of(3688, 3689, 3690, 3691, 3692, 3693, 3694, 3695, 3696,
            3697, 3698, 3699, 3700, 3887, 4007);
    /** The full-text parser's own words; the server's SQL parser begins "You have an error in your SQL syntax". */
    private static final String BAD_SEARCH_HEAD = "syntax error,";
    private static final String FULL_TEXT_INDEX_REQUIRED = "full_text_index_required";

    /** The first bytes of Java serialization, as MySQL writes bytes it cannot show as text. */
    private static final String WRITTEN_OBJECT = "\\xAC\\xED";

    private static final Pattern MISSING_COLUMN = Pattern.compile("^Unknown column '([^']+)'");
    private static final Pattern MISSING_TABLE = Pattern.compile("^Table '([^']+)' doesn't exist");
    private static final Pattern KEY = Pattern.compile("for key '(?:[^'.]*\\.)?([^']*)'");
    private static final Pattern FOREIGN_KEY = Pattern.compile("CONSTRAINT `([^`]*)`");
    private static final Pattern QUOTED_CONSTRAINT = Pattern.compile("constraint '([^']*)'", Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMN = Pattern.compile("(?:Column|Field|column) '([^']*)'");

    private MysqlErrors() {
    }

    /** True when {@code failure}, or a cause of it, is the server's duplicate-entry error. */
    static boolean isDuplicateKey(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == DUPLICATE_ENTRY) {
                return true;
            }
        }
        return false;
    }

    static Optional<DataError> describe(SQLException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        if (BAD_REGEX.contains(failure.getErrorCode())) {
            return Optional.of(DataError.badRequest(DataError.INVALID_VALUE, "The regular expression is not valid"));
        }
        return Optional.ofNullable(switch (failure.getErrorCode()) {
            case DUPLICATE_ENTRY -> {
                String key = group(KEY, message);
                yield DataError.conflict(DataError.UNIQUE_VIOLATION,
                        "Duplicate value violates unique constraint '" + key + "'", key);
            }
            case ROW_IS_REFERENCED, NO_REFERENCED_ROW -> {
                String constraint = group(FOREIGN_KEY, message);
                yield DataError.badRequest(DataError.FOREIGN_KEY_VIOLATION,
                        "Value violates foreign key constraint '" + constraint + "'", constraint, null);
            }
            case CHECK_VIOLATED -> DataError.badRequest(DataError.CHECK_VIOLATION, message,
                    group(QUOTED_CONSTRAINT, message), null);
            case COLUMN_CANNOT_BE_NULL, NO_DEFAULT_VALUE -> DataError.badRequest(DataError.NOT_NULL_VIOLATION,
                    message, null, group(COLUMN, message));
            case SIGNAL -> DataError.badRequest(DataError.RAISED_EXCEPTION, message);
            case TABLE_ACCESS_DENIED, COLUMN_ACCESS_DENIED -> DataError.forbidden("Permission denied", null);
            case TRUNCATED_WRONG_VALUE, INCORRECT_VALUE, DATA_TRUNCATED, DATA_TOO_LONG, OUT_OF_RANGE ->
                    refusedValue(message);
            case DEADLOCK -> DataError.conflict("deadlock_detected",
                    "The write conflicted with a concurrent request; retry it", null);
            case LOCK_WAIT_TIMEOUT -> DataError.conflict("lock_timeout",
                    "The write waited too long for a concurrent request; retry it", null);
            case FULL_TEXT_INDEX_MISSING -> DataError.badRequest(FULL_TEXT_INDEX_REQUIRED,
                    "Full-text search needs a FULLTEXT index on the searched column alone");
            case READ_ONLY_TRANSACTION, READ_ONLY_MODE -> DataError.databaseReadOnly();
            // 1290 names whichever server option is in the way; only the read-only ones are this.
            case SERVER_OPTION_PREVENTS_STATEMENT -> message.contains("read-only") ? DataError.databaseReadOnly() : null;
            case UNKNOWN_COLUMN -> missing(DataError.unknownColumn(Integer.toString(UNKNOWN_COLUMN)),
                    MISSING_COLUMN, message);
            case NO_SUCH_TABLE -> missing(DataError.unknownTable(Integer.toString(NO_SUCH_TABLE)),
                    MISSING_TABLE, message);
            case PARSE_ERROR -> message.startsWith(BAD_SEARCH_HEAD)
                    ? DataError.invalidSearch(Integer.toString(PARSE_ERROR)) : null;
            default -> DataErrors.fromSqlState(failure).orElse(null);
        });
    }

    /** A JSON object given for a plain column is sent as a written-out Java object, which MySQL quotes back. */
    private static DataError refusedValue(String message) {
        String column = group(COLUMN, message);
        String shown = message;
        if (message.contains(WRITTEN_OBJECT)) {
            shown = column == null ? "Invalid value" : "Invalid value for column '" + column + "'";
        }
        return DataError.badRequest(DataError.INVALID_VALUE, shown, null, column);
    }

    private static String group(Pattern pattern, String message) {
        Matcher matcher = pattern.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** The name without its database or alias, so it can be looked for in the request. */
    private static DataError missing(DataError refusal, Pattern sentence, String message) {
        Matcher found = sentence.matcher(message);
        if (!found.find()) {
            return null;
        }
        String name = found.group(1);
        return refusal.naming(name.substring(name.lastIndexOf('.') + 1));
    }

}
