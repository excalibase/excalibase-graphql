package io.github.excalibase.overload;

import io.micronaut.http.netty.channel.ChannelPipelineCustomizer;
import io.micronaut.http.server.netty.NettyServerCustomizer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Applies the connection bound to every connection of the main port. Internal ports (the management port,
 * the request-metrics port) are left unbounded, so a full main port never fails a health probe. The admin port
 * has a small bound of its own ({@link AdminConnectionCap}).
 */
final class ConnectionBoundCustomizer implements NettyServerCustomizer {

    private static final String ADMISSION = "excalibase-connection-admission";
    private static final String ROTATION = "excalibase-keep-alive-rotation";
    private static final String PROJECT_SHARE = "excalibase-project-share";

    /** The port with its own small bound and the ports with none. */
    record Ports(Set<Integer> internal, int admin) {
    }

    private final ConnectionGate gate;
    private final ConnectionBound bound;
    private final long firstRequestMillis;
    private final Ports ports;
    private final Supplier<ProjectShareHandler> shareHandlers;
    private final AtomicInteger adminOpen;
    private final QuietConnections adminQuiet;
    private final Channel connection;

    ConnectionBoundCustomizer(ConnectionGate gate, ConnectionBound bound, long firstRequestMillis,
                              Ports ports, Supplier<ProjectShareHandler> shareHandlers) {
        this(gate, bound, firstRequestMillis, ports, shareHandlers, new AtomicInteger(), null, null);
    }

    private ConnectionBoundCustomizer(ConnectionGate gate, ConnectionBound bound, long firstRequestMillis,
                                      Ports ports, Supplier<ProjectShareHandler> shareHandlers,
                                      AtomicInteger adminOpen, QuietConnections adminQuiet, Channel connection) {
        this.gate = gate;
        this.bound = bound;
        this.firstRequestMillis = firstRequestMillis;
        this.ports = ports;
        this.shareHandlers = shareHandlers;
        this.adminOpen = adminOpen;
        this.adminQuiet = adminQuiet != null ? adminQuiet
                : new QuietConnections(() -> this.adminOpen.get() >= AdminConnectionCap.MAX_CONNECTIONS);
        this.connection = connection;
    }

    @Override
    public NettyServerCustomizer specializeForChannel(Channel channel, ChannelRole role) {
        if (role == ChannelRole.CONNECTION && channel.localAddress() instanceof InetSocketAddress local
                && !ports.internal().contains(local.getPort())) {
            return new ConnectionBoundCustomizer(gate, bound, firstRequestMillis, ports, shareHandlers, adminOpen,
                    adminQuiet, channel);
        }
        return this;
    }

    @Override
    public void onInitialPipelineBuilt() {
        if (connection == null) {
            return;
        }
        ChannelPipeline pipeline = connection.pipeline();
        boolean admin = ((InetSocketAddress) connection.localAddress()).getPort() == ports.admin();
        AtomicInteger idle = admin ? new AtomicInteger() : gate.idleConnections();
        QuietConnections quiet = admin ? adminQuiet : gate.quiet();
        KeepAliveRotation rotation = new KeepAliveRotation(bound, firstRequestMillis, idle, quiet);
        if (pipeline.get(ChannelPipelineCustomizer.HANDLER_HTTP_SERVER_CODEC) != null) {
            pipeline.addAfter(ChannelPipelineCustomizer.HANDLER_HTTP_SERVER_CODEC, ROTATION, rotation);
        } else {
            pipeline.addLast(ROTATION, rotation);
        }
        if (!admin) {
            pipeline.addAfter(ROTATION, PROJECT_SHARE, shareHandlers.get());
        }
        pipeline.addFirst(ADMISSION, admin
                ? new AdminConnectionCap(adminOpen, AdminConnectionCap.MAX_CONNECTIONS, rotation, adminQuiet)
                : new ConnectionAdmission(gate, rotation, bound.admissionWaitMillis()));
    }
}
