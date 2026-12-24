package io.github.excalibase.errors;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;

/**
 * Keeps sight of statements the database refused for what they name. They are answered as the request's mistake,
 * but the engine writes the SQL, so a sudden rise can be a fault of ours.
 */
public final class RefusedStatements {

    public static final String METRIC = "excalibase.database.refused";

    /** Every database code a translator answers this way: Postgres SQLSTATEs, then MySQL error numbers. */
    public static final List<String> CODES = List.of("42703", "42702", "42P01", "42883", "42725", "42846", "42601",
            "1054", "1146", "1064");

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
}
