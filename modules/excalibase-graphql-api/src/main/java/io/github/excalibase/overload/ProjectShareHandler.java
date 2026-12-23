package io.github.excalibase.overload;

import io.github.excalibase.security.KnownProjectFilter;
import io.github.excalibase.security.ProjectPath;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.DuplexChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Sits behind the HTTP codec and holds each project to its {@link ProjectShare} of the requests being served. The
 * project is the path's first segment, so nothing has been looked up, verified or read from a database yet: a refused
 * request costs one small answer on the event loop, and nothing of it reaches a handler, so no write of it is run.
 * A connection counts once while it has a request in progress. WebSockets have caps of their own and are not counted.
 */
final class ProjectShareHandler extends ChannelDuplexHandler {

    private static final String BODY = "{\"errors\":[{\"message\":\"This project is over its share of the server, "
            + "retry shortly\",\"extensions\":{\"code\":\"PROJECT_OVER_SHARE\"}}]}";
    private static final int RETRY_AFTER_SPREAD_SECONDS = 3;
    private static final long DRAIN_MILLIS = 500;
    /** A refused body up to this size is read and dropped so the connection can be used again. */
    private static final long MAX_DISCARDED_BYTES = 64L * 1024;
    private static final Pattern WEB_SOCKET_ROUTE = Pattern.compile("/[^/]+/(graphql|api/v1/realtime)");

    private final ProjectShare share;
    private final BooleanSupplier connectionsScarce;
    private String counted;
    private int unanswered;
    private boolean discarding;
    private boolean swallowed;
    private boolean closing;
    private boolean interim;
    private boolean upgraded;

    ProjectShareHandler(ProjectShare share, BooleanSupplier connectionsScarce) {
        this.share = share;
        this.connectionsScarce = connectionsScarce;
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (upgraded) {
            context.fireChannelRead(message);
            return;
        }
        if (message instanceof HttpRequest request && !closing) {
            discarding = !admit(context, request);
        }
        if (closing || discarding) {
            swallowed = true;
            if (message instanceof LastHttpContent) {
                discarding = false;
            }
            ReferenceCountUtil.release(message);
            return;
        }
        context.fireChannelRead(message);
    }

    /** The server reads on demand and never sees what was dropped here, so the next read is asked for. */
    @Override
    public void channelReadComplete(ChannelHandlerContext context) {
        context.fireChannelReadComplete();
        if (swallowed) {
            swallowed = false;
            if (!context.channel().config().isAutoRead()) {
                context.read();
            }
        }
    }

    /** True when the request goes on to the server; false when it was answered 429 here. */
    private boolean admit(ChannelHandlerContext context, HttpRequest request) {
        String path = path(request.uri());
        String project = ProjectPath.leadingSegment(path);
        if (project != null && counted == null && !passesUncounted(request, path)) {
            // A pipelined request cannot be answered before the ones ahead of it, so it is counted, never refused.
            if (unanswered > 0) {
                share.acquire(project);
            } else if (!share.tryAcquire(project)) {
                refuse(context, request);
                return false;
            }
            counted = project;
        }
        unanswered++;
        return true;
    }

    private static String path(String uri) {
        int query = uri.indexOf('?');
        String target = query < 0 ? uri : uri.substring(0, query);
        int authority = target.startsWith("/") ? -1 : target.indexOf("://");
        if (authority < 0) {
            return target;
        }
        int start = target.indexOf('/', authority + 3);
        return start < 0 ? "/" : target.substring(start);
    }

    private static boolean passesUncounted(HttpRequest request, String path) {
        if (HttpMethod.OPTIONS.equals(request.method())) {
            return true;
        }
        String upgrade = request.headers().get(HttpHeaderNames.UPGRADE);
        return HttpMethod.GET.equals(request.method()) && upgrade != null && "websocket".equalsIgnoreCase(upgrade.strip())
                && WEB_SOCKET_ROUTE.matcher(path).matches();
    }

    private void refuse(ChannelHandlerContext context, HttpRequest request) {
        boolean close = !HttpUtil.isKeepAlive(request) || HttpUtil.is100ContinueExpected(request)
                || HttpUtil.isTransferEncodingChunked(request)
                || HttpUtil.getContentLength(request, 0L) > MAX_DISCARDED_BYTES || connectionsScarce.getAsBoolean();
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.TOO_MANY_REQUESTS,
                Unpooled.copiedBuffer(BODY, StandardCharsets.UTF_8));
        response.headers()
                .set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON)
                .setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
                .set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE)
                .setInt(HttpHeaderNames.RETRY_AFTER,
                        1 + ThreadLocalRandom.current().nextInt(RETRY_AFTER_SPREAD_SECONDS))
                .set(HttpHeaderNames.VARY, HttpHeaderNames.ORIGIN);
        KnownProjectFilter.bareOrigin(request.headers().get(HttpHeaderNames.ORIGIN)).ifPresent(origin -> response.headers()
                .set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, origin)
                .set(HttpHeaderNames.ACCESS_CONTROL_EXPOSE_HEADERS, HttpHeaderNames.RETRY_AFTER));
        HttpUtil.setKeepAlive(response, !close);
        closing = close;
        ChannelFuture written = context.writeAndFlush(response);
        if (close) {
            written.addListener(done -> closeAfterDrain(context));
        }
    }

    /** The answer is followed by a moment of draining, so unread input does not reset the connection and lose it. */
    private static void closeAfterDrain(ChannelHandlerContext context) {
        if (context.channel() instanceof DuplexChannel duplex) {
            duplex.shutdownOutput();
        }
        context.executor().schedule((Runnable) context::close, DRAIN_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
        if (!upgraded) {
            trackAnswer(message);
        }
        super.write(context, message, promise);
    }

    private void trackAnswer(Object message) {
        if (message instanceof HttpResponse response) {
            upgraded = HttpResponseStatus.SWITCHING_PROTOCOLS.equals(response.status());
            interim = !upgraded && response.status().codeClass() == HttpStatusClass.INFORMATIONAL;
        }
        boolean finished = upgraded || (message instanceof HttpContent && message instanceof LastHttpContent && !interim);
        if (finished && unanswered > 0) {
            unanswered = upgraded ? 0 : unanswered - 1;
            if (unanswered == 0) {
                releaseCounted();
            }
        }
    }

    private void releaseCounted() {
        if (counted != null) {
            share.release(counted);
            counted = null;
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) throws Exception {
        releaseCounted();
        super.channelInactive(context);
    }
}
