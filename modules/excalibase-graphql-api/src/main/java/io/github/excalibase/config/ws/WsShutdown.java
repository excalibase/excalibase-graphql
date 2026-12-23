package io.github.excalibase.config.ws;

import io.micronaut.context.annotation.Value;
import io.micronaut.core.order.Ordered;
import io.micronaut.runtime.graceful.GracefulShutdownCapable;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * The WebSockets' part of the graceful stop: without it a stopping engine cuts their connections, which a client sees
 * as 1006 and cannot tell from a network fault.
 */
@Singleton
class WsShutdown implements GracefulShutdownCapable, Ordered {

    /** Well inside the 30 seconds the graceful stop allows, with room left for the queued changes. */
    private static final int MAX_SPREAD_SECONDS = 20;
    private static final Duration QUEUE_WAIT = Duration.ofSeconds(2);

    private final WsRuntime runtime;
    private final Duration spread;

    WsShutdown(WsRuntime runtime, @Value("${app.websocket.shutdown-spread-seconds:5}") int spreadSeconds) {
        this.runtime = runtime;
        this.spread = Duration.ofSeconds(Math.max(0, Math.min(MAX_SPREAD_SECONDS, spreadSeconds)));
    }

    /** First: the runtime must say it is stopping before the server's drain reaches any connection. */
    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public CompletionStage<?> shutdownGracefully() {
        return runtime.closeForRestart(spread, QUEUE_WAIT);
    }
}
