package io.github.excalibase.cdc;

import io.github.excalibase.schema.ReservedSchemas;
import io.micronaut.context.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages per-table Reactor sinks for CDC event routing.
 * Decoupled from NATS — any event source (NATS, test harness, etc.) can call
 * {@link #publish(String, CDCEvent)}.
 *
 * <p>Events are routed by ({@code tenantId}, {@code schema.table}). A {@code null}
 * tenantId means "no tenant scope" and stays isolated from any tenant-scoped
 * subscriber: a null-tenant publish is never delivered to a tenant-scoped
 * subscriber, and vice-versa.
 */
@Singleton
public class SubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    private static final String NULL_TENANT = "__null__";
    private static final String ROWS = "rows";
    private static final String DOCUMENTS = "documents";

    private final Map<String, Sinks.Many<CDCEvent>> tableSinks = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> subscriberCounts = new ConcurrentHashMap<>();
    private final ReservedSchemas reservedSchemas;

    @Inject
    public SubscriptionService(@Value("${app.reserved-schemas:}") String reservedSchemasConfig) {
        this.reservedSchemas = ReservedSchemas.fromConfig(reservedSchemasConfig);
    }

    public SubscriptionService() {
        this("");
    }

    /**
     * Check if a (tenant, table) pair has active subscribers.
     */
    public boolean hasSubscribers(String tenantId, String tableName) {
        AtomicInteger count = subscriberCounts.get(sinkKey(tenantId, ROWS, TableRef.parse(tableName)));
        return count != null && count.get() > 0;
    }

    /**
     * Subscribe to the row changes of a (tenant, table) pair.
     */
    public Flux<CDCEvent> subscribe(String tenantId, String tableName) {
        return subscribe(tenantId, TableRef.parse(tableName));
    }

    /**
     * Subscribe to the row changes of a (tenant, schema, table) triple; a name with dots in it stays its own.
     */
    public Flux<CDCEvent> subscribe(String tenantId, TableRef table) {
        return subscribe(tenantId, ROWS, table);
    }

    /**
     * Subscribe to the document changes of a (tenant, database.collection) pair; a row change never reaches it.
     */
    public Flux<CDCEvent> subscribeDocuments(String tenantId, String collection) {
        return subscribeDocuments(tenantId, TableRef.parse(collection));
    }

    /**
     * Subscribe to the document changes of a (tenant, database, collection) triple.
     */
    public Flux<CDCEvent> subscribeDocuments(String tenantId, TableRef collection) {
        return subscribe(tenantId, DOCUMENTS, collection);
    }

    private Flux<CDCEvent> subscribe(String tenantId, String kind, TableRef table) {
        String tableName = table.schema() == null ? table.table() : table.schema() + "." + table.table();
        String key = sinkKey(tenantId, kind, table);
        return getOrCreateSink(key).asFlux()
                .doOnSubscribe(s -> {
                    int count = subscriberCounts
                            .computeIfAbsent(key, k -> new AtomicInteger(0))
                            .incrementAndGet();
                    log.info("Client subscribed to tenant '{}' table '{}' (count: {})",
                            tenantId, tableName, count);
                })
                .doOnCancel(() -> {
                    AtomicInteger count = subscriberCounts.get(key);
                    if (count != null) {
                        int current = count.decrementAndGet();
                        log.info("Client unsubscribed from tenant '{}' table '{}' (count: {})",
                                tenantId, tableName, current);
                        if (current <= 0) {
                            cleanupSink(key);
                        }
                    }
                });
    }

    /**
     * Publish a CDC event to subscribers scoped to ({@code tenantId}, its kind, event.schema.event.table).
     */
    public void publish(String tenantId, CDCEvent event) {
        if (event.table() == null || reservedSchemas.isReserved(event.schema())) {
            return;
        }
        String key = sinkKey(tenantId, event.document() ? DOCUMENTS : ROWS, TableRef.of(event));
        Sinks.Many<CDCEvent> sink = tableSinks.get(key);
        if (sink != null) {
            Sinks.EmitResult result = sink.tryEmitNext(event);
            if (result.isFailure()) {
                log.warn("Failed to emit CDC event for tenant '{}' table '{}': {}",
                        tenantId, event.table(), result);
                if (result == Sinks.EmitResult.FAIL_TERMINATED) {
                    tableSinks.remove(key);
                    Sinks.Many<CDCEvent> newSink = getOrCreateSink(key);
                    newSink.tryEmitNext(event);
                }
            }
        }
    }

    private static String sinkKey(String tenantId, String kind, TableRef table) {
        return (tenantId != null ? tenantId : NULL_TENANT) + "|" + kind + "|" + table.key();
    }

    private synchronized Sinks.Many<CDCEvent> getOrCreateSink(String key) {
        Sinks.Many<CDCEvent> sink = tableSinks.get(key);
        if (sink == null) {
            sink = Sinks.many().multicast().onBackpressureBuffer();
            tableSinks.put(key, sink);
        } else {
            Boolean terminated = sink.scan(reactor.core.Scannable.Attr.TERMINATED);
            if (terminated == Boolean.TRUE) {
                sink = Sinks.many().multicast().onBackpressureBuffer();
                tableSinks.put(key, sink);
            }
        }
        return sink;
    }

    private synchronized void cleanupSink(String key) {
        AtomicInteger count = subscriberCounts.get(key);
        if (count != null && count.get() <= 0) {
            Sinks.Many<CDCEvent> sink = tableSinks.remove(key);
            if (sink != null) {
                sink.tryEmitComplete();
            }
            subscriberCounts.remove(key);
        }
    }
}
