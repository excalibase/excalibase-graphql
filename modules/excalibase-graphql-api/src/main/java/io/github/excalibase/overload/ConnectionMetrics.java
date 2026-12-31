package io.github.excalibase.overload;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;

/** The bound and the open connections as metrics, under the names the Tomcat build used. */
final class ConnectionMetrics {

    private static final String CONNECTOR = "http-netty";

    private ConnectionMetrics() {
    }

    static void register(MeterRegistry registry, ConnectionGate gate, ConnectionBound bound, ProjectShare share,
                         ProjectShare clients) {
        Gauge.builder("tomcat.connections.config.max", bound, ConnectionBound::maxConnections)
                .tag("name", CONNECTOR).baseUnit("connections").register(registry);
        Gauge.builder("tomcat.connections.current", gate, ConnectionGate::open)
                .tag("name", CONNECTOR).baseUnit("connections").register(registry);
        Gauge.builder("tomcat.connections.keepalive.current", gate.idleConnections(), AtomicInteger::get)
                .tag("name", CONNECTOR).baseUnit("connections").register(registry);
        Gauge.builder("excalibase.connections.waiting", gate, ConnectionGate::waiting)
                .baseUnit("connections").register(registry);
        FunctionCounter.builder("excalibase.connections.refused", gate, ConnectionGate::refused)
                .description("Connections refused because the server was over its connection bound: a 503 answer, or a silent drop past the cap on refusals in flight")
                .baseUnit("connections").register(registry);
        FunctionCounter.builder("excalibase.connections.over.share", share, ProjectShare::refused)
                .description("Requests refused with a 429 because their project was over its share of the server")
                .baseUnit("requests").register(registry);
        FunctionCounter.builder("excalibase.connections.client.over.share", clients, ProjectShare::refused)
                .description("Requests refused with a 429 because their client address was over its share of the places")
                .baseUnit("requests").register(registry);
    }
}
