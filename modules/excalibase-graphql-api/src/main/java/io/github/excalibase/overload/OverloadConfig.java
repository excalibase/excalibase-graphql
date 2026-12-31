package io.github.excalibase.overload;

import io.github.excalibase.http.RequestThreads;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.http.server.netty.NettyServerCustomizer;
import io.micronaut.http.server.netty.configuration.NettyHttpServerConfiguration;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.netty.channel.ChannelOption;
import jakarta.inject.Singleton;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Every limit is derived from the CPUs the container has, so one image fits any size. */
@Factory
@Requires(property = "app.overload.enabled", notEquals = "false")
public class OverloadConfig {

    private static final int MAX_SENSIBLE_WAIT_MILLIS = 5_000;

    private static final Logger log = LoggerFactory.getLogger(OverloadConfig.class);

    @Context
    ConnectionBound connectionBound(
            @Value("${app.overload.max-connections-per-cpu:256}") int connectionsPerCpu,
            @Value("${app.overload.accept-count-per-cpu:256}") int backlogPerCpu,
            @Value("${app.overload.max-keep-alive-requests:20}") int maxKeepAliveRequests,
            @Value("${app.overload.keep-alive-timeout-ms:75000}") int keepAliveTimeoutMillis,
            @Value("${app.overload.admission-wait-ms:250}") int admissionWaitMillis,
            @Value("${app.overload.wait-queue-per-cpu:-1}") int waitQueuePerCpu) {
        int cpus = Runtime.getRuntime().availableProcessors();
        if (admissionWaitMillis > MAX_SENSIBLE_WAIT_MILLIS) {
            log.warn("app.overload.admission-wait-ms={} is longer than most clients wait; they would time out "
                    + "before the 503", admissionWaitMillis);
        }
        ConnectionBound bound = new ConnectionBound(cpus, connectionsPerCpu, backlogPerCpu,
                maxKeepAliveRequests, keepAliveTimeoutMillis, admissionWaitMillis,
                waitQueuePerCpu < 0 ? connectionsPerCpu : waitQueuePerCpu);
        log.info("Connection bound on the main port: cpus={}, {}", cpus, bound);
        return bound;
    }

    @Singleton
    ConnectionGate connectionGate(ConnectionBound bound) {
        return new ConnectionGate(bound.maxConnections(), bound.maxWaiting());
    }

    /**
     * One project's share of the requests served at once. Its capacity is the connection bound, or the handler pool
     * when that is a smaller one of platform threads. An engine that serves a single project has nobody to protect,
     * so it keeps the whole of it.
     */
    @Singleton
    ProjectShare projectShare(ConnectionBound bound, RequestThreads threads,
            @Value("${app.overload.max-project-share-percent:75}") int maxSharePercent,
            @Value("${app.security.multi-tenant.provisioning-url:}") String provisioningUrl) {
        int capacity = threads.pool() == null ? bound.maxConnections()
                : Math.min(bound.maxConnections(), threads.pool().getMaximumPoolSize());
        ProjectShare share = new ProjectShare(capacity, maxSharePercent);
        if (provisioningUrl.isBlank()) {
            return new ProjectShare(capacity, ProjectShare.UNLIMITED_PERCENT);
        }
        log.info("Project share of requests in flight: capacity={}, maxProjectSharePercent={}", capacity,
                maxSharePercent);
        return share;
    }

    /**
     * One client address's share of the connections' places, counted as {@link ProjectShareHandler} says. Honest at one CPU: a page of 60 files, three people in the
     * same second and a server at 60 calls a second (ClientShareTest.honestCallersFit, clientsBesideAGreedyOneFit),
     * and another project's calls from the same address (aSlowProjectLeavesItsAddressToOthers).
     */
    record ClientShare(ProjectShare places) {
    }

    @Singleton
    ClientShare clientShare(ConnectionBound bound,
            @Value("${app.overload.max-client-share-percent:40}") int maxSharePercent) {
        return new ClientShare(ProjectShare.ofClients(bound.maxConnections(), maxSharePercent));
    }

    /** Makes the share's handler for each connection. */
    record ProjectShareHandlers(Supplier<ProjectShareHandler> factory) {
    }

    @Singleton
    ProjectShareHandlers projectShareHandlers(ConnectionGate gate, ConnectionBound bound, ProjectShare share,
            ClientShare clients, @Value("${app.overload.request-body-timeout-seconds:120}") long bodyTimeoutSeconds) {
        // Refused connections are closed once they would eat into what is kept for other projects.
        long scarceAt = share.portionOf(bound.maxConnections());
        long timeoutMillis = TimeUnit.SECONDS.toMillis(Math.max(0, bodyTimeoutSeconds));
        return new ProjectShareHandlers(
                () -> new ProjectShareHandler(share, clients.places(), () -> gate.open() >= scarceAt, timeoutMillis));
    }

    /** Puts the bound on every connection of the main port. */
    @Singleton
    @Requires(property = "app.overload.enabled", notEquals = "false")
    static class BoundRegistration implements BeanCreatedEventListener<NettyServerCustomizer.Registry> {

        private final ConnectionBoundCustomizer customizer;

        BoundRegistration(ConnectionGate gate, ConnectionBound bound, ProjectShareHandlers handlers,
                @Value("${server.tomcat.connection-timeout:20000}") long firstRequestMillis,
                @Value("${endpoints.all.port:-1}") int managementPort,
                @Value("${excalibase.console.enabled:false}") String console,
                @Value("${excalibase.admin.port:10001}") int adminPort) {
            this.customizer = new ConnectionBoundCustomizer(gate, bound, firstRequestMillis,
                    new ConnectionBoundCustomizer.Ports(Set.of(managementPort),
                            "true".equalsIgnoreCase(console) ? adminPort : -1),
                    handlers.factory());
        }

        @Override
        public NettyServerCustomizer.Registry onCreated(BeanCreatedEvent<NettyServerCustomizer.Registry> event) {
            event.getBean().register(customizer);
            return event.getBean();
        }
    }

    @Singleton
    MeterBinder connectionMetrics(ConnectionGate gate, ConnectionBound bound, ProjectShare share,
            ClientShare clients) {
        return registry -> ConnectionMetrics.register(registry, gate, bound, share, clients.places());
    }

    /** The accept backlog follows the CPUs too; it only absorbs a burst, since a connection over the bound is accepted and refused. */
    @Singleton
    @Requires(property = "app.overload.enabled", notEquals = "false")
    static class AcceptBacklog implements BeanCreatedEventListener<NettyHttpServerConfiguration> {

        private final ConnectionBound bound;

        AcceptBacklog(ConnectionBound bound) {
            this.bound = bound;
        }

        @Override
        public NettyHttpServerConfiguration onCreated(BeanCreatedEvent<NettyHttpServerConfiguration> event) {
            NettyHttpServerConfiguration configuration = event.getBean();
            Map<ChannelOption, Object> options = new HashMap<>(configuration.getOptions());
            options.put(ChannelOption.SO_BACKLOG, bound.acceptBacklog());
            configuration.setOptions(options);
            return configuration;
        }
    }
}
