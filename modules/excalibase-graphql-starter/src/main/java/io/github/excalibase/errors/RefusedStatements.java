package io.github.excalibase.errors;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps sight of statements the database refused for what they name. They are answered as the request's mistake,
 * but the engine writes the SQL, so a sudden rise can be a fault of ours.
 */
public final class RefusedStatements {

    public static final String METRIC = "excalibase.database.refused";

    private static final Logger log = LoggerFactory.getLogger(RefusedStatements.class);

    private RefusedStatements() {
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
            meters.counter(METRIC, "code", databaseCode).increment();
        }
    }
}
