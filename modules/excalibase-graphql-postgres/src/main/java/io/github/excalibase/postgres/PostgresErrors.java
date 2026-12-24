package io.github.excalibase.postgres;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrors;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;
import java.util.Optional;

/**
 * Postgres errors a client can act on, read from the server's structured fields. Only the primary message
 * is answered: never the Where context (PL/pgSQL function and line), the Detail, the file or the query.
 */
final class PostgresErrors {

    /** 42704 covers any undefined object; only a table's missing constraint is the request's own mistake. */
    private static final String MISSING_CONSTRAINT_HEAD = "constraint \"";
    private static final String MISSING_CONSTRAINT_MIDDLE = "\" for table \"";
    private static final String MISSING_CONSTRAINT_TAIL = "\" does not exist";

    /** {@code to_tsquery} given text it cannot parse: the one syntax error a request's own value causes. */
    private static final String BAD_TSQUERY_HEAD = "syntax error in tsquery";

    private static final String COLUMN_HEAD = "column \"";
    private static final String MISMATCHED_TYPE_MIDDLE = "\" is of type ";

    private PostgresErrors() {
    }

    static Optional<DataError> describe(SQLException failure) {
        ServerErrorMessage server = failure instanceof PSQLException psql ? psql.getServerErrorMessage() : null;
        String state = failure.getSQLState();
        if (server == null || server.getMessage() == null || state == null) {
            return DataErrors.fromSqlState(failure);
        }
        String message = server.getMessage();
        String constraint = server.getConstraint();
        return Optional.ofNullable(switch (state) {
            case "23505" -> DataError.conflict(DataError.UNIQUE_VIOLATION, message, constraint);
            // 23001 is Postgres 18's own state for an ON DELETE/UPDATE RESTRICT key.
            case "23503", "23001" -> DataError.badRequest(DataError.FOREIGN_KEY_VIOLATION, message, constraint, null);
            case "23514" -> DataError.badRequest(DataError.CHECK_VIOLATION, message, constraint, null);
            case "23502" -> DataError.badRequest(DataError.NOT_NULL_VIOLATION, message, null, server.getColumn());
            case "23P01" -> DataError.badRequest(DataError.EXCLUSION_VIOLATION, message, constraint, null);
            case "P0001" -> DataError.badRequest(DataError.RAISED_EXCEPTION, message);
            case "42501" -> DataError.forbidden(message, null);
            case "25006" -> DataError.databaseReadOnly();
            // The request named a conflict target the table cannot satisfy, or the same key twice in one merge.
            case "42P10", "21000" -> message.contains("ON CONFLICT") ? DataError.badRequest(DataError.INVALID_VALUE, message) : null;
            // An onConflict naming no constraint of the table. With a Where context, a function or trigger raised it.
            case "42704" -> server.getWhere() == null && isMissingConstraint(message)
                    ? DataError.badRequest(DataError.INVALID_VALUE, message) : null;
            // A value of another type for a column. With a Where context, a function or trigger raised it.
            case "42804" -> server.getWhere() == null ? mismatchedColumn(message) : null;
            // What a statement names, when the statement is the engine's own: with a Where context, a function or
            // trigger of the database's raised it. Any other syntax error is the engine's fault.
            case "42703", "42702", "42P01", "42883", "42725", "42846" -> server.getWhere() == null
                    ? refusedName(state) : null;
            case "42601" -> server.getWhere() == null && message.startsWith(BAD_TSQUERY_HEAD)
                    ? DataError.invalidSearch(state) : null;
            default -> byClass(state, message, constraint, server.getColumn());
        });
    }

    private static DataError refusedName(String state) {
        return switch (state) {
            case "42703" -> DataError.unknownColumn(state);
            case "42702" -> DataError.ambiguousColumn(state);
            case "42P01" -> DataError.unknownTable(state);
            case "42883" -> DataError.unknownFunction(state);
            case "42725" -> DataError.ambiguousFunction(state);
            default -> DataError.cannotConvert(state);
        };
    }

    /** 42804 also covers unions and function results; only a column's value is the request's own mistake. */
    private static DataError mismatchedColumn(String message) {
        int end = message.indexOf(MISMATCHED_TYPE_MIDDLE);
        if (!message.startsWith(COLUMN_HEAD) || end < COLUMN_HEAD.length()) {
            return null;
        }
        return DataError.badRequest(DataError.INVALID_VALUE, message, null, message.substring(COLUMN_HEAD.length(), end));
    }

    /** Plain string checks, linear in the message length: the text comes from the database and may carry any name. */
    static boolean isMissingConstraint(String message) {
        if (!message.startsWith(MISSING_CONSTRAINT_HEAD) || !message.endsWith(MISSING_CONSTRAINT_TAIL)) {
            return false;
        }
        int middle = message.indexOf(MISSING_CONSTRAINT_MIDDLE, MISSING_CONSTRAINT_HEAD.length());
        return middle >= 0 && middle + MISSING_CONSTRAINT_MIDDLE.length() <= message.length() - MISSING_CONSTRAINT_TAIL.length();
    }

    private static DataError byClass(String state, String message, String constraint, String column) {
        if (state.startsWith("23")) {
            return DataError.badRequest(DataError.CONSTRAINT_VIOLATION, message, constraint, column);
        }
        if (state.startsWith("22")) {
            return DataError.badRequest(DataError.INVALID_VALUE, message, null, column);
        }
        return null;
    }
}
