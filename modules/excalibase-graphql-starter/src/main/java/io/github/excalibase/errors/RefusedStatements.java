package io.github.excalibase.errors;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(RefusedStatements.class);

    private RefusedStatements() {
    }

    /** Exports every code at 0: a counter born by a burst would show no rise to the alert. */
    public static void register(MeterRegistry meters) {
        CODES.forEach(code -> meters.counter(METRIC, CODE_TAG, code));
    }

    /**
     * Warns and counts {@code error} by the database's code; an error without one is not such a refusal. Only the
     * code is logged: the database's message can carry what the client sent.
     */
    public static void record(DataError error, MeterRegistry meters) {
        String databaseCode = error.databaseCode();
        if (databaseCode == null) {
            return;
        }
        log.warn("database_refused_statement code={}", databaseCode);
        if (meters != null) {
            meters.counter(METRIC, CODE_TAG, databaseCode).increment();
        }
    }
}
