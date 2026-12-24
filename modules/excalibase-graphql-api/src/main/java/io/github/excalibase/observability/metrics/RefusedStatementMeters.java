package io.github.excalibase.observability.metrics;

import io.github.excalibase.errors.RefusedStatements;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import jakarta.inject.Singleton;

/** {@code excalibase.database.refused}, every code at 0 from the start. */
@Singleton
class RefusedStatementMeters implements MeterBinder {

    @Override
    public void bindTo(MeterRegistry registry) {
        RefusedStatements.register(registry);
    }
}
