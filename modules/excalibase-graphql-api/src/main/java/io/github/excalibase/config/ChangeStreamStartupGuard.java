package io.github.excalibase.config;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Value;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * An engine started to serve realtime (app.nats.enabled=true) on a database whose change stream cannot carry
 * the changes (a MySQL without a row-format binlog) would accept subscriptions and deliver nothing. It refuses
 * to start instead, naming every setting to fix. A database that is down at start is not judged here: it is
 * served as an empty schema until it is back, and each subscription is checked when it opens.
 */
@Context
public class ChangeStreamStartupGuard {

    private static final Logger log = LoggerFactory.getLogger(ChangeStreamStartupGuard.class);

    private final GraphqlSchemaManager schemas;
    private final boolean natsEnabled;

    public ChangeStreamStartupGuard(GraphqlSchemaManager schemas, @Value("${app.nats.enabled:false}") boolean natsEnabled) {
        this.schemas = schemas;
        this.natsEnabled = natsEnabled;
    }

    @PostConstruct
    void check() {
        GraphqlSchemaManager.EngineState state = natsEnabled && !schemas.documentMode() ? schemas.getEngineState() : null;
        if (state != null) {
            check(true, state.compiler().dialect(), state.probes());
        } else if (natsEnabled && !schemas.documentMode()) {
            log.info("change_stream_check_skipped reason=no_default_database: each subscription is checked as it opens");
        }
    }

    static void check(boolean realtimeServed, SqlDialect dialect, ProbeRunner probes) {
        if (!realtimeServed) {
            return;
        }
        List<String> problems;
        try {
            problems = dialect.changeStreamProblems(probes);
        } catch (RuntimeException e) {
            log.warn("change_stream_check_skipped reason={}", e.getClass().getSimpleName());
            return;
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Realtime is on (app.nats.enabled=true) but the database cannot stream "
                    + "its changes: " + String.join("; ", problems));
        }
    }
}
