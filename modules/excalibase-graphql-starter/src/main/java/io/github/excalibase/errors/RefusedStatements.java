package io.github.excalibase.errors;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.UncategorizedSQLException;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.MDC;

import java.util.List;

/**
 * Keeps sight of statements the database refused for what they name. They are answered as the request's mistake,
 * but the engine writes the SQL, so a sudden rise can be a fault of ours.
 */
public final class RefusedStatements {

    public static final String METRIC = "excalibase.database.refused";
    private static final String UNKNOWN_TABLE = "unknown_table";

    /** Every database code a translator answers as such a refusal; a new one belongs here too. */
    public static final List<String> CODES = List.of("42703", "42P01", "42601", "1054", "1146", "1064");

    /** Codes for a name the database lacks or cannot tell apart: of a 500 with one, only the code is logged. */
    private static final Set<String> CODE_ONLY = Set.of("42703", "42702", "42P01", "1052", "1054", "1146");

    private static final String CODE_TAG = "code";
    /** The log field every line of a project's request names it by. */
    private static final String TENANT = "tenant";

    private static final Logger log = LoggerFactory.getLogger(RefusedStatements.class);

    private RefusedStatements() {
    }

    /** Exports every code at 0: a counter born by a burst would show no rise to the alert. */
    public static void register(MeterRegistry meters) {
        CODES.forEach(code -> meters.counter(METRIC, CODE_TAG, code));
    }

    /**
     * Warns and counts {@code error} by the database's code; an error without one is not such a refusal. Only the
     * code and the project are logged: the database's message can carry what the client sent.
     *
     * @param project the project the request was checked for, or null when none was
     */
    public static void record(DataError error, String project, MeterRegistry meters) {
        String databaseCode = error.databaseCode();
        if (databaseCode == null) {
            return;
        }
        warn(databaseCode, project);
        if (meters != null) {
            meters.counter(METRIC, CODE_TAG, databaseCode).increment();
        }
    }

    private static void warn(String databaseCode, String project) {
        String before = MDC.get(TENANT);
        if (project != null) {
            MDC.put(TENANT, project);
        }
        try {
            log.warn("database_refused_statement code={}", databaseCode);
        } finally {
            if (before != null) {
                MDC.put(TENANT, before);
            } else {
                MDC.remove(TENANT);
            }
        }
    }

    /**
     * Whether the missing name in {@code error} is one the caller's request named. The engine writes the SQL, so
     * a name only its own statement uses (a permission rule, a join), or one only a trigger uses, is not the
     * caller's mistake. A refusal that names nothing (a search expression) is the caller's value.
     */
    public static boolean namedByCaller(DataError error, Throwable failure, String requestText) {
        String name = error.missingName();
        if (name == null) {
            return true;
        }
        boolean inStatement = statement(failure).map(sql -> mentions(sql, name)).orElse(true);
        if (!inStatement) {
            return false;
        }
        // A GraphQL field spells its table in camel case, with a schema before it: publicOrderItems.
        return mentions(requestText, name)
                || UNKNOWN_TABLE.equals(error.code()) && squash(requestText).contains(squash(name));
    }

    /** The database's code when a 500 caused by {@code failure} must be logged without its text. */
    public static Optional<String> codeOnly(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                return Stream.of(sql.getSQLState(), Integer.toString(sql.getErrorCode()))
                        .filter(code -> code != null && CODE_ONLY.contains(code))
                        .findFirst();
            }
        }
        return Optional.empty();
    }

    /** The statement the engine ran, when the failure carries it. */
    private static Optional<String> statement(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof BadSqlGrammarException grammar) {
                return Optional.of(grammar.getSql());
            }
            if (current instanceof UncategorizedSQLException other) {
                return Optional.ofNullable(other.getSql());
            }
        }
        return Optional.empty();
    }

    private static boolean mentions(String text, String name) {
        return Pattern.compile("(?<![\\p{L}\\p{N}_])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}_])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text).find();
    }

    private static String squash(String text) {
        return text.replace("_", "").toLowerCase(Locale.ROOT);
    }
}
