package io.github.excalibase.http;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.util.concurrent.ScheduledFuture;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Keeps the connection open after the server's close frame until the client answers with its own, or a grace
 * period passes (RFC 6455 7.1.1), unless the connection bound is reached. The framework closes the connection the moment its close frame is written; a
 * client that reads a last message and the close frame in one read, as Node's WebSocket does with a compressed
 * message it inflates after the read, then sees the connection drop first and never delivers the message: a refused
 * {@code connection_init} reached it as a bare 1006 with no reason.
 *
 * <p>While the engine stops, the server's graceful drain closes every connection with no request in progress, upgraded
 * ones included, before their close frame is written. Such a close of a WebSocket is held until the frame has gone
 * (EXC-1197), and no longer than {@link #STOP_HOLD}.
 */
final class ClosingHandshakeHandler extends ChannelDuplexHandler {

    /** Past the longest spread of the closes, inside the 30 seconds the graceful stop allows. */
    static final Duration STOP_HOLD = Duration.ofSeconds(25);

    private final Duration grace;
    private final BooleanSupplier stopping;
    private final BooleanSupplier connectionsFull;
    private boolean upgraded;
    private boolean heldForStop;
    private boolean closeFrameSent;
    private boolean peerClosed;
    private ChannelPromise deferredClose;
    private ScheduledFuture<?> cutOff;

    /**
     * @param grace           how long to wait for the client's close frame
     * @param connectionsFull true while the connection bound is reached: a waiting connection holds a slot a new
     *                        client needs, so then nothing waits
     * @param stopping        true while the engine is closing its WebSockets to stop
     */
    ClosingHandshakeHandler(Duration grace, BooleanSupplier connectionsFull, BooleanSupplier stopping) {
        this.stopping = stopping;
        this.grace = grace;
        this.connectionsFull = connectionsFull;
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (message instanceof CloseWebSocketFrame) {
            promise.addListener(written -> closeFrameSent = written.isSuccess());
        } else if (message instanceof HttpResponse response
                && HttpResponseStatus.SWITCHING_PROTOCOLS.equals(response.status())) {
            upgraded = true;
        }
        context.write(message, promise);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (message instanceof CloseWebSocketFrame) {
            peerClosed = true;
            closeNow(context);
        }
        context.fireChannelRead(message);
    }

    @Override
    public void close(ChannelHandlerContext context, ChannelPromise promise) {
        if (deferredClose != null) {
            // the framework asks again, e.g. from its own timer: the connection is already going to close
            context.channel().closeFuture().addListener(closed -> promise.trySuccess());
            return;
        }
        if (upgraded && !closeFrameSent && !peerClosed && context.channel().isActive() && stopping.getAsBoolean()) {
            holdForStop(context, promise);
            return;
        }
        if (!closeFrameSent || peerClosed || !context.channel().isActive() || connectionsFull.getAsBoolean()) {
            context.close(promise);
            return;
        }
        deferredClose = promise;
        cutOff = context.executor().schedule(() -> closeNow(context), grace.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** The first such close is made after the hold; the channel usually closes long before, after its close frame. */
    private void holdForStop(ChannelHandlerContext context, ChannelPromise promise) {
        if (heldForStop) {
            context.channel().closeFuture().addListener(closed -> promise.trySuccess());
            return;
        }
        heldForStop = true;
        context.executor().schedule(() -> context.close(promise), STOP_HOLD.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) {
        closeNow(context);
        context.fireChannelInactive();
    }

    private void closeNow(ChannelHandlerContext context) {
        ChannelPromise promise = deferredClose;
        if (promise == null) {
            return;
        }
        deferredClose = null;
        cutOff.cancel(false);
        context.close(promise);
    }
}
