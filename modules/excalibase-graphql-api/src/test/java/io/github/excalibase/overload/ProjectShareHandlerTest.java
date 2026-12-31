package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ProjectShareHandlerTest {

    private static final String PROJECT = "proj-busy";
    private static final String PATH = "/" + PROJECT + "/graphql";

    private final ProjectShare share = new ProjectShare(4, 75);
    private final ProjectShare clients = new ProjectShare(4, 100);
    private boolean connectionsScarce;

    private EmbeddedChannel connection() {
        return new EmbeddedChannel(new ProjectShareHandler(share, clients, () -> connectionsScarce, 120_000));
    }

    private static HttpRequest request(HttpMethod method, String path) {
        return new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, path);
    }

    private static void send(EmbeddedChannel channel, HttpRequest request) {
        channel.writeInbound(request, LastHttpContent.EMPTY_LAST_CONTENT);
    }

    private static void answer(EmbeddedChannel channel, HttpResponseStatus status) {
        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status));
    }

    private void fill() {
        for (int i = 0; i < 10 && share.tryAcquire(PROJECT); i++) {
            // until the project is at its share: 3 of 4
        }
    }

    private static FullHttpResponse written(EmbeddedChannel channel) {
        return channel.readOutbound();
    }

    @Test
    @DisplayName("a request is counted for the project in its path until the answer is written")
    void countedUntilAnswered() {
        EmbeddedChannel channel = connection();

        send(channel, request(HttpMethod.POST, PATH + "?x=1"));
        assertThat(share.inFlight()).isOne();
        answer(channel, HttpResponseStatus.OK);

        assertThat(share.inFlight()).isZero();
    }

    @Test
    @DisplayName("an interim 100 Continue does not end the request")
    void interimAnswerKeepsTheCount() {
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.POST, PATH));

        answer(channel, HttpResponseStatus.CONTINUE);

        assertThat(share.inFlight()).isOne();
    }

    @Test
    @DisplayName("a connection closed while its request runs gives the place back")
    void closeReleases() {
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.GET, PATH));

        channel.close();

        assertThat(share.inFlight()).isZero();
    }

    @Test
    @DisplayName("over the share: 429 with Retry-After, nothing reaches the server, the connection is kept")
    void overShareIsRefused() {
        fill();
        EmbeddedChannel channel = connection();

        send(channel, request(HttpMethod.POST, PATH));

        FullHttpResponse refusal = written(channel);
        assertThat(refusal.status()).isEqualTo(HttpResponseStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(refusal.headers().get("Retry-After"))).isBetween(1, 3);
        assertThat(refusal.content().toString(StandardCharsets.UTF_8))
                .contains("PROJECT_OVER_SHARE").contains("over its share");
        assertThat(HttpUtil.isKeepAlive(refusal)).isTrue();
        assertThat((Object) channel.readInbound()).isNull();
        assertThat(channel.isOpen()).isTrue();
        assertThat(share.inFlight()).isEqualTo(3);
    }

    @Test
    @DisplayName("the next request on a refused connection is judged anew")
    void refusedConnectionServesTheNextRequest() {
        fill();
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.POST, PATH));

        send(channel, request(HttpMethod.GET, "/proj-calm/graphql"));

        assertThat((Object) channel.readInbound()).isInstanceOf(HttpRequest.class);
    }

    @Test
    @DisplayName("when connections are scarce the refused connection is closed")
    void refusalClosesWhenConnectionsAreScarce() {
        fill();
        connectionsScarce = true;
        EmbeddedChannel channel = connection();
        channel.freezeTime();

        send(channel, request(HttpMethod.POST, PATH));

        assertThat(HttpUtil.isKeepAlive(written(channel))).isFalse();
        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isFalse();
    }

    private static HttpRequest post(int length) {
        HttpRequest post = request(HttpMethod.POST, PATH);
        HttpUtil.setContentLength(post, length);
        return post;
    }

    private static HttpRequest chunked() {
        HttpRequest post = request(HttpMethod.POST, PATH);
        HttpUtil.setTransferEncodingChunked(post, true);
        return post;
    }

    private static DefaultHttpContent part(int bytes) {
        return new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[bytes]));
    }

    private static List<Object> passedOn(EmbeddedChannel channel) {
        List<Object> passed = new ArrayList<>();
        for (Object next = channel.readInbound(); next != null; next = channel.readInbound()) {
            passed.add(next);
        }
        return passed;
    }

    @Test
    @DisplayName("a body still arriving holds no share; the request is counted and passed on when it is complete")
    void countedOnlyWhenTheBodyIsComplete() {
        EmbeddedChannel channel = connection();
        HttpRequest post = post(8);
        DefaultHttpContent first = part(4);

        channel.writeInbound(post, first);
        assertThat(share.inFlight()).isZero();
        assertThat(passedOn(channel)).isEmpty();
        channel.writeInbound(new DefaultLastHttpContent());

        assertThat(share.inFlight()).isOne();
        assertThat(passedOn(channel)).hasSize(3).startsWith(post, first);
    }

    @Test
    @DisplayName("slow bodies of one project do not use its share up")
    void slowBodiesDoNotUseTheShare() {
        for (int i = 0; i < 20; i++) {
            connection().writeInbound(i % 2 == 0 ? post(8) : chunked(), part(4));
        }
        EmbeddedChannel normal = connection();

        send(normal, request(HttpMethod.POST, PATH));

        assertThat((Object) normal.readOutbound()).isNull();
        assertThat(share.inFlight()).isOne();
    }

    @Test
    @DisplayName("over the share at the end of a small body: 429, nothing reaches the server, the connection is kept")
    void smallBodyRefusedWhenComplete() {
        fill();
        EmbeddedChannel channel = connection();
        DefaultHttpContent body = part(4);

        channel.writeInbound(chunked(), body, new DefaultLastHttpContent());

        FullHttpResponse refusal = written(channel);
        assertThat(refusal.status()).isEqualTo(HttpResponseStatus.TOO_MANY_REQUESTS);
        assertThat(HttpUtil.isKeepAlive(refusal)).isTrue();
        assertThat(passedOn(channel)).isEmpty();
        assertThat(body.refCnt()).isZero();
    }

    @Test
    @DisplayName("over the share at the end of a large body: the last part is withheld and the connection closed")
    void largeBodyRefusedWhenCompleteIsNotRun() {
        fill();
        EmbeddedChannel channel = connection();

        channel.writeInbound(post(100_000), part(50_000), part(50_000));
        assertThat((Object) channel.readOutbound()).isNull();
        channel.writeInbound(new DefaultLastHttpContent());

        assertThat(HttpUtil.isKeepAlive(written(channel))).isFalse();
        assertThat(passedOn(channel)).hasSize(3).noneMatch(LastHttpContent.class::isInstance);
        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST));
        assertThat((Object) channel.readOutbound()).as("no second answer").isNull();
    }

    @Test
    @DisplayName("a chunked body past what is held is passed on as it comes, and still counted at its end")
    void longChunkedBodyIsStreamed() {
        EmbeddedChannel channel = connection();

        channel.writeInbound(chunked(), part(70_000));
        assertThat(passedOn(channel)).hasSize(2);
        assertThat(share.inFlight()).isZero();
        channel.writeInbound(new DefaultLastHttpContent());

        assertThat(share.inFlight()).isOne();
    }

    @Test
    @DisplayName("a connection dropped in the middle of a body releases what was held and counts nothing")
    void abortedBodyReleases() {
        EmbeddedChannel channel = connection();
        DefaultHttpContent body = part(4);
        channel.writeInbound(post(8), body);

        channel.close();

        assertThat(body.refCnt()).isZero();
        assertThat(share.inFlight()).isZero();
    }

    @Test
    @DisplayName("a body that does not arrive whole in time is answered 408 and the connection closed")
    void lateBodyIsRefused() {
        EmbeddedChannel channel = connection();
        channel.freezeTime();
        DefaultHttpContent body = part(4);
        channel.writeInbound(post(1000), body);

        channel.advanceTimeBy(119, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat((Object) channel.readOutbound()).isNull();
        channel.writeInbound(part(4));
        channel.advanceTimeBy(2, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();

        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
        assertThat(body.refCnt()).isZero();
        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("a held body asks for the rest itself: the server has not heard of the request yet")
    void heldBodyKeepsReading() {
        AtomicInteger reads = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void read(ChannelHandlerContext context) {
                reads.incrementAndGet();
                context.read();
            }
        }, new ProjectShareHandler(share, clients, () -> false, 120_000));
        channel.config().setAutoRead(false);
        int before = reads.get();

        channel.writeInbound(post(8), part(4));

        assertThat(reads.get()).isGreaterThan(before);
    }

    @Test
    @DisplayName("a browser can read the refusal: a bare origin is echoed, anything else is not")
    void originIsEchoedOnlyWhenBare() {
        fill();
        EmbeddedChannel channel = connection();
        HttpRequest post = request(HttpMethod.POST, PATH);
        post.headers().set("Origin", "https://app.example.test");
        send(channel, post);
        assertThat(written(channel).headers().get("Access-Control-Allow-Origin"))
                .isEqualTo("https://app.example.test");

        HttpRequest odd = request(HttpMethod.POST, PATH);
        odd.headers().set("Origin", "https://app.example.test/path");
        send(channel, odd);
        assertThat(written(channel).headers().get("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    @DisplayName("WebSocket upgrades and preflights are neither counted nor refused")
    void upgradeAndPreflightPass() {
        fill();
        HttpRequest upgrade = request(HttpMethod.GET, "/" + PROJECT + "/api/v1/realtime");
        upgrade.headers().set("Upgrade", "websocket");
        HttpRequest preflight = request(HttpMethod.OPTIONS, PATH);
        for (HttpRequest passing : new HttpRequest[] {upgrade, preflight}) {
            EmbeddedChannel channel = connection();

            send(channel, passing);

            assertThat((Object) channel.readInbound()).isSameAs(passing);
            assertThat(share.inFlight()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("an Upgrade header does not take an ordinary request out of the share")
    void upgradeHeaderOnOrdinaryRequestIsStillRefused() {
        fill();
        HttpRequest rest = request(HttpMethod.GET, "/" + PROJECT + "/api/v1/orders");
        rest.headers().set("Upgrade", "websocket");
        EmbeddedChannel channel = connection();

        send(channel, rest);

        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("after the switch to a WebSocket nothing is counted or refused")
    void switchedConnectionIsLeftAlone() {
        EmbeddedChannel channel = connection();
        HttpRequest upgrade = request(HttpMethod.GET, PATH);
        upgrade.headers().set("Upgrade", "websocket");
        send(channel, upgrade);
        answer(channel, HttpResponseStatus.SWITCHING_PROTOCOLS);
        fill();

        channel.writeInbound("frame");

        assertThat(passedOn(channel)).containsExactly(upgrade, LastHttpContent.EMPTY_LAST_CONTENT, "frame");
    }

    @Test
    @DisplayName("the next request waits until the one ahead is answered, then is counted for its own project")
    void nextRequestWaitsForTheAnswer() {
        EmbeddedChannel channel = connection();
        HttpRequest first = request(HttpMethod.GET, PATH);
        HttpRequest second = request(HttpMethod.GET, "/proj-calm/graphql");
        send(channel, first);
        send(channel, second);
        assertThat(passedOn(channel)).hasSize(2).startsWith(first);
        fill();

        answer(channel, HttpResponseStatus.OK);
        channel.runPendingTasks();

        assertThat(passedOn(channel)).hasSize(2).startsWith(second);
        assertThat(share.inFlight()).isEqualTo(3);
        answer(channel, HttpResponseStatus.OK);
        assertThat(share.inFlight()).isEqualTo(2);
    }

    @Test
    @DisplayName("a request behind another is refused over the share like any other, after the answer owed")
    void waitingRequestCanBeRefused() {
        fill();
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.OPTIONS, PATH));
        send(channel, request(HttpMethod.POST, PATH));
        assertThat((Object) channel.readOutbound()).isNull();
        assertThat(share.inFlight()).isEqualTo(3);

        answer(channel, HttpResponseStatus.NO_CONTENT);
        channel.runPendingTasks();

        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.NO_CONTENT);
        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("a body deadline starts when its request is taken up, so a 408 never goes before an answer owed")
    void noTimeoutAnswerBeforeAnAnswerOwed() {
        EmbeddedChannel channel = connection();
        channel.freezeTime();
        send(channel, request(HttpMethod.GET, PATH));
        DefaultHttpContent body = part(4);
        channel.writeInbound(post(1000), body);

        channel.advanceTimeBy(121, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat((Object) channel.readOutbound()).isNull();
        answer(channel, HttpResponseStatus.OK);
        channel.runPendingTasks();
        channel.advanceTimeBy(121, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();

        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.OK);
        assertThat(written(channel).status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    }

    @Test
    @DisplayName("nothing more is read while a request waits, and a closed connection releases it")
    void waitingStopsReadingAndIsReleased() {
        AtomicInteger reads = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void read(ChannelHandlerContext context) {
                reads.incrementAndGet();
                context.read();
            }
        }, new ProjectShareHandler(share, clients, () -> false, 120_000));
        channel.config().setAutoRead(false);
        send(channel, request(HttpMethod.GET, PATH));
        DefaultHttpContent body = part(4);
        channel.writeInbound(post(4), body);
        int before = reads.get();

        channel.read();
        assertThat(reads.get()).isEqualTo(before);
        channel.close();

        assertThat(body.refCnt()).isZero();
        assertThat(share.inFlight()).isZero();
    }

    @Test
    @DisplayName("what waits behind an answer that closes the connection is not served")
    void nothingIsServedAfterAClosingAnswer() {
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.GET, PATH));
        send(channel, request(HttpMethod.GET, PATH));
        passedOn(channel);
        DefaultFullHttpResponse closing = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        HttpUtil.setKeepAlive(closing, false);

        channel.writeOutbound(closing);
        channel.runPendingTasks();

        assertThat(passedOn(channel)).isEmpty();
        assertThat(share.inFlight()).isZero();
    }

    @Test
    @DisplayName("a connection that sends far more than one read behind an unanswered request is closed")
    void tooMuchWaitingClosesTheConnection() {
        EmbeddedChannel channel = connection();
        send(channel, request(HttpMethod.GET, PATH));
        channel.writeInbound(post(1_000_000));
        DefaultHttpContent large = part(300_000);

        channel.writeInbound(large);

        assertThat(channel.isOpen()).isFalse();
        assertThat(large.refCnt()).isZero();
        assertThat(share.inFlight()).isZero();
    }
}
