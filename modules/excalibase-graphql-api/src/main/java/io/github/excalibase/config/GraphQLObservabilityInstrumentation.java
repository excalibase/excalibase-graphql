package io.github.excalibase.config;

import graphql.language.Document;
import graphql.language.OperationDefinition;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.github.excalibase.http.Reply;
import io.micronaut.http.HttpResponse;
import jakarta.inject.Singleton;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * GraphQL observability: wraps each request with a Micrometer {@link Observation}
 * that produces an OTel span and metrics.
 *
 * <p>Emits:
 * <ul>
 *   <li>{@code graphql.request} timer — tagged by {@code operation.type}</li>
 *   <li>{@code graphql.request.errors} counter — incremented when the response contains errors</li>
 * </ul>
 */
@Singleton
public class GraphQLObservabilityInstrumentation {

    private static final String METRIC_REQUEST = "graphql.request";
    private static final String METRIC_ERRORS = "graphql.request.errors";
    private static final String TAG_TYPE = "operation.type";

    private final ObservationRegistry observationRegistry;
    private final MeterRegistry meterRegistry;
    /** The type of the operation the request on this thread runs, when its action has said. */
    private final ThreadLocal<String> ranType = new ThreadLocal<>();

    public GraphQLObservabilityInstrumentation(ObservationRegistry observationRegistry,
                                               MeterRegistry meterRegistry) {
        this.observationRegistry = observationRegistry;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Execute a GraphQL request within an observation scope.
     *
     * @param query     the raw GraphQL query string
     * @param operation the operation name (nullable)
     * @param action    the actual execution logic
     * @return the response from the action
     */
    public HttpResponse<Object> observe(String query, String operation,
                                          Supplier<HttpResponse<Object>> action) {
        String operationType = detectOperationType(query);
        String operationName = operation != null ? operation : "anonymous";

        Observation observation = Observation.createNotStarted(METRIC_REQUEST, observationRegistry)
                .lowCardinalityKeyValue(TAG_TYPE, operationType)
                .highCardinalityKeyValue("operation.name", operationName)
                .start();

        ranType.remove();
        try {
            HttpResponse<Object> response = action.get();
            String ran = ranType.get();
            if (ran != null) {
                operationType = ran;
                observation.lowCardinalityKeyValue(TAG_TYPE, ran);
            }
            countErrors(response, operationType);
            return response;
        } catch (Exception e) {
            observation.error(e);
            throw e;
        } finally {
            ranType.remove();
            observation.stop();
        }
    }

    /**
     * Called by the action of {@link #observe} with the document it runs, holding the chosen operation only: the
     * type counted is that operation's, not that of the text's first word.
     */
    public void running(Document document) {
        document.getFirstDefinitionOfType(OperationDefinition.class)
                .ifPresent(operation -> ranType.set(operation.getOperation().name().toLowerCase(Locale.ROOT)));
    }

    @SuppressWarnings("unchecked")
    private void countErrors(HttpResponse<Object> response, String operationType) {
        if (response.body() instanceof Map<?, ?> body
                && body.get("errors") instanceof List<?> errors
                && !errors.isEmpty()) {
            meterRegistry.counter(METRIC_ERRORS, TAG_TYPE, operationType)
                    .increment(errors.size());
        }
    }

    private static String detectOperationType(String query) {
        if (query == null) return "query";
        String trimmed = query.stripLeading().toLowerCase();
        if (trimmed.startsWith("mutation")) return "mutation";
        if (trimmed.startsWith("subscription")) return "subscription";
        return "query";
    }
}
