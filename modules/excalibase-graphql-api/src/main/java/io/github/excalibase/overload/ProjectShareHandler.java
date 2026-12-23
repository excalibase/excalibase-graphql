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
import io.netty.handler.codec.http.HttpObject;
import io.netty.util.concurrent.ScheduledFuture;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Sits behind the HTTP codec and holds each project to its {@link ProjectShare} of the requests being served. The
 * project is the path's first segment, so nothing has been looked up, verified or read from a database yet.
 *
 * <p>A request counts only once its whole body has arrived, when it is ready to do work: a body still on its way holds
 * its connection's place in the global bound and nothing of the project's share, so slow senders cannot use a share
 * up. A body of up to {@value #MAX_HELD_BYTES} bytes is held here until it is complete, so a refused request never
 * reaches a handler. A larger one (or one that waits for {@code 100 Continue}) is passed on as it comes, and a
 * refusal at its end withholds the last part and closes the connection, so it is not run either.
 *
 * <p>One request at a time: while a request is unanswered, what follows it on the connection waits here, nothing
 * more is read, and it is then taken as a fresh request, counted for its own project and refusable like any other.
 *
 * <p>Every body has one deadline from the moment its request is taken up to its last byte. WebSockets have caps of
 * their own and are not counted.
 */
final class ProjectShareHandler extends ChannelDuplexHandler {

    private static final String BODY = "{\"errors\":[{\"message\":\"This project is over its share of the server, "
            + "retry shortly\",\"extensions\":{\"code\":\"PROJECT_OVER_SHARE\"}}]}";
    private static final int RETRY_AFTER_SPREAD_SECONDS = 3;
    private static final long DRAIN_MILLIS = 500;
    /** A refused body up to this size is read and dropped so the connection can be used again. */
    private static final long MAX_DISCARDED_BYTES = 64L * 1024;
    private static final int MAX_HELD_BYTES = 64 * 1024;
    // Far above what one read delivers: nothing more is read while a request waits.
    private static final int MAX_WAITING_BYTES = 256 * 1024;
    private static final int MAX_WAITING_PARTS = 8192;
    private static final String LATE_BODY = "{\"errors\":[{\"message\":\"The request body did not arrive in time\","
            + "\"extensions\":{\"code\":\"REQUEST_BODY_TIMEOUT\"}}]}";
    private static final Pattern WEB_SOCKET_ROUTE = Pattern.compile("/[^/]+/(graphql|api/v1/realtime)");

    private final ProjectShare share;
    private final BooleanSupplier connectionsScarce;
    private final long bodyTimeoutMillis;
    private final List<HttpObject> held = new ArrayList<>();
    /** What arrived behind an unanswered request; one read's worth at most, as nothing more is read meanwhile. */
    private final Deque<Object> waiting = new ArrayDeque<>();
    private int waitingBytes;
    private String counted;
    /** The project of a request whose body is still arriving: counted when it is complete. */
    private String arriving;
    private HttpRequest arrivingRequest;
    private int heldBytes;
    private boolean holding;
    private ScheduledFuture<?> bodyDeadline;
    private int unanswered;
    private boolean answered;
    private boolean discarding;
    private boolean swallowed;
    private boolean closing;
    private boolean interim;
    private boolean upgraded;

    ProjectShareHandler(ProjectShare share, BooleanSupplier connectionsScarce, long bodyTimeoutMillis) {
        this.share = share;
        this.connectionsScarce = connectionsScarce;
        this.bodyTimeoutMillis = bodyTimeoutMillis;
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (upgraded) {
            context.fireChannelRead(message);
        } else if (!closing && (!waiting.isEmpty() || unanswered > 0 && message instanceof HttpRequest)) {
            await(context, message);
        } else {
            take(context, message);
        }
    }

    private void await(ChannelHandlerContext context, Object message) {
        waiting.add(message);
        if (message instanceof HttpContent content) {
            waitingBytes += content.content().readableBytes();
        }
        if (waitingBytes > MAX_WAITING_BYTES || waiting.size() > MAX_WAITING_PARTS) {
            releaseWaiting();
            context.close();
        }
    }

    private void take(ChannelHandlerContext context, Object message) {
        switch (message) {
            case HttpRequest request when !closing -> begin(context, request);
            case HttpContent content when !closing && !discarding -> body(context, content);
            default -> drop(message);
        }
    }

    /** Nothing is read while a request waits its turn, whoever asks. */
    @Override
    public void read(ChannelHandlerContext context) {
        if (waiting.isEmpty()) {
            context.read();
        }
    }

    /** The answer owed is written: what waited behind it is taken up, up to the next request. */
    private void serveWaiting(ChannelHandlerContext context) {
        if (waiting.isEmpty()) {
            return;
        }
        if (closing || upgraded || !context.channel().isActive()) {
            releaseWaiting();
            return;
        }
        while (!waiting.isEmpty() && !(unanswered > 0 && waiting.peek() instanceof HttpRequest)) {
            Object next = waiting.poll();
            if (next instanceof HttpContent content) {
                waitingBytes -= content.content().readableBytes();
            }
            take(context, next);
        }
        context.fireChannelReadComplete();
        if (waiting.isEmpty()) {
            swallowed = false;
            if (!context.channel().config().isAutoRead()) {
                context.read();
            }
        }
    }

    private void releaseWaiting() {
        waiting.forEach(ReferenceCountUtil::release);
        waiting.clear();
        waitingBytes = 0;
    }

    private void begin(ChannelHandlerContext context, HttpRequest request) {
        answered = false;
        boolean hasBody = request.decoderResult().isSuccess() && (HttpUtil.isTransferEncodingChunked(request)
                || HttpUtil.getContentLength(request, 0L) > 0);
        if (hasBody) {
            startBodyDeadline(context);
        }
        String path = path(request.uri());
        String project = ProjectPath.leadingSegment(path);
        if (project != null && counted == null && !passesUncounted(request, path)) {
            if (hasBody) {
                arriving = project;
                arrivingRequest = request;
                holding = !HttpUtil.is100ContinueExpected(request)
                        && HttpUtil.getContentLength(request, 0L) <= MAX_HELD_BYTES;
                if (holding) {
                    held.add(request);
                    swallowed = true;
                    return;
                }
            } else if (share.tryAcquire(project)) {
                counted = project;
            } else {
                refuse(context, request, false);
                discarding = true;
                drop(request);
                return;
            }
        }
        forward(context, request);
    }

    private void body(ChannelHandlerContext context, HttpContent content) {
        boolean last = content instanceof LastHttpContent;
        if (last) {
            cancelBodyDeadline();
        }
        if (holding) {
            hold(context, content, last);
        } else if (last && arriving != null) {
            admitAtEnd(context, content);
        } else {
            context.fireChannelRead(content);
        }
    }

    private void hold(ChannelHandlerContext context, HttpContent content, boolean last) {
        held.add(content);
        heldBytes += content.content().readableBytes();
        swallowed = true;
        if (last) {
            if (share.tryAcquire(arriving)) {
                counted = arriving;
                arriving = null;
                passOn(context);
            } else {
                // The body has been read, so the connection can take the next request.
                refuse(context, arrivingRequest, true);
                releaseHeld();
                arriving = null;
            }
        } else if (heldBytes > MAX_HELD_BYTES) {
            passOn(context);
        }
    }

    /** The end of a body that was passed on as it came: without its last part the server does not run the request. */
    private void admitAtEnd(ChannelHandlerContext context, HttpContent last) {
        String project = arriving;
        arriving = null;
        if (!answered && !share.tryAcquire(project)) {
            refuse(context, arrivingRequest, false);
            drop(last);
            return;
        }
        if (!answered) {
            counted = project;
        }
        context.fireChannelRead(last);
    }

    private void passOn(ChannelHandlerContext context) {
        holding = false;
        heldBytes = 0;
        List<HttpObject> parts = List.copyOf(held);
        held.clear();
        for (HttpObject part : parts) {
            if (part instanceof HttpRequest request) {
                forward(context, request);
            } else {
                context.fireChannelRead(part);
            }
        }
    }

    private void forward(ChannelHandlerContext context, HttpRequest request) {
        unanswered++;
        context.fireChannelRead(request);
    }

    private void drop(Object message) {
        swallowed = true;
        if (message instanceof LastHttpContent) {
            discarding = false;
            cancelBodyDeadline();
        }
        ReferenceCountUtil.release(message);
    }

    private void releaseHeld() {
        held.forEach(ReferenceCountUtil::release);
        held.clear();
        heldBytes = 0;
        holding = false;
    }

    private void startBodyDeadline(ChannelHandlerContext context) {
        cancelBodyDeadline();
        if (bodyTimeoutMillis > 0) {
            bodyDeadline = context.executor().schedule(() -> bodyIsLate(context), bodyTimeoutMillis,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void cancelBodyDeadline() {
        if (bodyDeadline != null) {
            bodyDeadline.cancel(false);
            bodyDeadline = null;
        }
    }

    private void bodyIsLate(ChannelHandlerContext context) {
        bodyDeadline = null;
        releaseHeld();
        arriving = null;
        if (closing || answered) {
            context.close();
            return;
        }
        closing = true;
        FullHttpResponse response = response(HttpResponseStatus.REQUEST_TIMEOUT, LATE_BODY);
        HttpUtil.setKeepAlive(response, false);
        context.writeAndFlush(response).addListener(done -> closeAfterDrain(context));
    }

    /** The server reads on demand and never sees what was dropped here, so the next read is asked for. */
    @Override
    public void channelReadComplete(ChannelHandlerContext context) {
        context.fireChannelReadComplete();
        if (swallowed && waiting.isEmpty()) {
            swallowed = false;
            if (!context.channel().config().isAutoRead()) {
                context.read();
            }
        }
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

    private void refuse(ChannelHandlerContext context, HttpRequest request, boolean bodyRead) {
        boolean close = !HttpUtil.isKeepAlive(request) || connectionsScarce.getAsBoolean()
                || !bodyRead && (HttpUtil.is100ContinueExpected(request) || HttpUtil.isTransferEncodingChunked(request)
                || HttpUtil.getContentLength(request, 0L) > MAX_DISCARDED_BYTES || arrivingRequestPassedOn(request));
        FullHttpResponse response = response(HttpResponseStatus.TOO_MANY_REQUESTS, BODY);
        response.headers()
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

    /** The server has this request's head already, so the connection cannot go on to another one. */
    private boolean arrivingRequestPassedOn(HttpRequest request) {
        return request == arrivingRequest && unanswered > 0;
    }

    private static FullHttpResponse response(HttpResponseStatus status, String body) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        response.headers()
                .set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON)
                .setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
                .set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
        return response;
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
        if (closing && message instanceof HttpObject) {
            // The connection has had its last answer from here.
            ReferenceCountUtil.release(message);
            promise.setSuccess();
            return;
        }
        if (!upgraded) {
            trackAnswer(context, message);
        }
        super.write(context, message, promise);
    }

    private void trackAnswer(ChannelHandlerContext context, Object message) {
        if (message instanceof HttpResponse response) {
            upgraded = HttpResponseStatus.SWITCHING_PROTOCOLS.equals(response.status());
            interim = !upgraded && response.status().codeClass() == HttpStatusClass.INFORMATIONAL;
            answered |= !interim;
            if (!interim && !upgraded && !HttpUtil.isKeepAlive(response)) {
                releaseWaiting();   // nothing more is served on a connection that was told to close
            }
        }
        boolean finished = upgraded || (message instanceof HttpContent && message instanceof LastHttpContent && !interim);
        if (finished && unanswered > 0) {
            unanswered = upgraded ? 0 : unanswered - 1;
            if (unanswered == 0) {
                nothingOwed(context);
            }
        }
    }

    private void nothingOwed(ChannelHandlerContext context) {
        releaseCounted();
        if (!waiting.isEmpty()) {
            // after this write, so the next answer cannot get ahead of it
            context.executor().execute(() -> serveWaiting(context));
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
        cancelBodyDeadline();
        releaseHeld();
        releaseWaiting();
        arriving = null;
        releaseCounted();
        super.channelInactive(context);
    }
}
