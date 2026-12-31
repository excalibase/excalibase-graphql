package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.config.ws.ClientAddress;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** One client address and the connections' places, with the shipped numbers at one CPU. */
class ClientShareTest {

    private static final int PLACES = 256;
    private static final int SHIPPED_PERCENT = 40;
    private static final String PROXY = "10.0.0.2";
    /** Many customers' servers call from here. */
    private static final String SHARED = "2001:db8:5::103";

    /** An engine for one project has no share for projects; the tests about several projects set the shipped one. */
    private ProjectShare projects = new ProjectShare(PLACES, ProjectShare.UNLIMITED_PERCENT);
    private final ProjectShare clients = ProjectShare.ofClients(PLACES, SHIPPED_PERCENT);

    private EmbeddedChannel from(String peer) {
        return new EmbeddedChannel(new ProjectShareHandler(projects, clients, () -> false, 120_000)) {
            @Override
            protected SocketAddress remoteAddress0() {
                return new InetSocketAddress(peer, 4000);
            }
        };
    }

    private static HttpRequest request(HttpMethod method, String forwarded) {
        return request(method, forwarded, "app");
    }

    private static HttpRequest request(HttpMethod method, String forwarded, String project) {
        HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, "/" + project + "/graphql");
        if (forwarded != null) {
            request.headers().add(ClientAddress.FORWARDED_FOR, forwarded);
        }
        return request;
    }

    /** Sends one request; true when it reached the server. */
    private static boolean served(EmbeddedChannel channel, String forwarded) {
        channel.writeInbound(request(HttpMethod.GET, forwarded), LastHttpContent.EMPTY_LAST_CONTENT);
        return channel.readInbound() != null;
    }

    private int served(String address, int calls) {
        int served = 0;
        for (int i = 0; i < calls; i++) {
            served += served(from(PROXY), address) ? 1 : 0;
        }
        return served;
    }

    /** Calls of one address to one project, none answered yet; how many reached the server. */
    private int servedTo(String project, int calls) {
        int served = 0;
        for (int i = 0; i < calls; i++) {
            EmbeddedChannel channel = from(PROXY);
            channel.writeInbound(request(HttpMethod.GET, SHARED, project), LastHttpContent.EMPTY_LAST_CONTENT);
            served += channel.readInbound() != null ? 1 : 0;
        }
        return served;
    }

    /** A POST whose body is there in one piece with its head. */
    private static boolean postServed(EmbeddedChannel channel, String project) {
        HttpRequest post = request(HttpMethod.POST, SHARED, project);
        HttpUtil.setContentLength(post, 2);
        channel.writeInbound(post, new DefaultLastHttpContent(Unpooled.copiedBuffer("{}", StandardCharsets.UTF_8)));
        return channel.readInbound() != null;
    }

    private static void answer(EmbeddedChannel channel) {
        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    }

    @Test
    @DisplayName("an address that keeps calling one app leaves places for many others")
    void oneAddressLeavesPlacesForOthers() {
        assertThat(served("203.0.113.9", PLACES)).isLessThan(PLACES / 2);

        for (int i = 0; i < 100; i++) {
            assertThat(served(from(PROXY), "198.51.100." + i)).isTrue();
        }
    }

    @Test
    @DisplayName("a whole page, a few people at once and an office fit into one address's share")
    void honestCallersFit() {
        assertThat(served("10.1.0.1", 100)).isEqualTo(100);
    }

    @Test
    @DisplayName("a whole page still fits beside an address that keeps calling")
    void clientsBesideAGreedyOneFit() {
        served("203.0.113.9", PLACES);

        assertThat(served("10.1.0.1", 60)).isEqualTo(60);
    }

    @Test
    @DisplayName("a project that does not answer leaves its address's other projects a whole page of calls")
    void aSlowProjectLeavesItsAddressToOthers() {
        projects = new ProjectShare(PLACES, 75);
        assertThat(servedTo("hangs", PLACES)).isLessThan(PLACES / 2);

        assertThat(servedTo("calm", 60)).isEqualTo(60);
    }

    @Test
    @DisplayName("at a busy address a first call to another project still gets in")
    void aFirstCallStillGetsInAtABusyAddress() {
        projects = new ProjectShare(PLACES, 75);
        for (int i = 0; i < 20; i++) {
            servedTo("hangs" + i, PLACES);
        }

        assertThat(servedTo("calm", 1)).isOne();
    }

    @Test
    @DisplayName("requests that are never finished count for their address, whatever projects they name")
    void unfinishedRequestsOfManyProjectsAreOneSender() {
        projects = new ProjectShare(PLACES, 75);
        for (int i = 0; i < PLACES; i++) {
            sendUnfinished(from(PROXY), SHARED, "project" + i);
        }
        assertThat(clients.inFlight()).isLessThan(PLACES / 2);

        assertThat(postServed(from(PROXY), "calm")).as("a request that arrives whole").isTrue();
        assertThat(servedTo("calm", 1)).isOne();
    }

    @Test
    @DisplayName("a request that is whole at last counts for its project, once, and not for its sender any more")
    void aFinishedRequestCountsForItsProject() {
        EmbeddedChannel channel = from(PROXY);
        HttpRequest post = request(HttpMethod.POST, SHARED);
        HttpUtil.setContentLength(post, 2);
        channel.writeInbound(post);
        assertThat(clients.inFlight()).isOne();

        channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer("{}", StandardCharsets.UTF_8)));
        assertThat(channel.<Object>readInbound()).isNotNull();
        assertThat(clients.inFlight()).isOne();
        answer(channel);

        assertThat(clients.inFlight()).isZero();
    }

    @Test
    @DisplayName("a whole POST over the share is refused, does not reach the server and leaves the connection usable")
    void aWholePostOverTheShareIsRefused() {
        servedTo("app", PLACES);
        EmbeddedChannel channel = from(PROXY);

        assertThat(postServed(channel, "app")).isFalse();

        FullHttpResponse refusal = channel.readOutbound();
        assertThat(refusal.content().toString(StandardCharsets.UTF_8)).contains("CLIENT_OVER_SHARE");
        assertThat(HttpUtil.isKeepAlive(refusal)).isTrue();
        assertThat(postServed(channel, "calm")).isTrue();
    }

    @Test
    @DisplayName("a large upload whose project is over the share is refused at its end and its last part withheld")
    void aLargeUploadOverTheShareIsNotRun() {
        servedTo("app", PLACES);
        EmbeddedChannel channel = from(PROXY);
        HttpRequest post = request(HttpMethod.POST, SHARED);
        HttpUtil.setContentLength(post, 100_000);
        channel.writeInbound(post);
        assertThat(channel.<Object>readInbound()).isSameAs(post);

        channel.writeInbound(new DefaultLastHttpContent());

        assertThat(channel.<Object>readInbound()).isNull();
        FullHttpResponse refusal = channel.readOutbound();
        assertThat(refusal.content().toString(StandardCharsets.UTF_8)).contains("CLIENT_OVER_SHARE");
        assertThat(HttpUtil.isKeepAlive(refusal)).isFalse();
    }

    @Test
    @DisplayName("live connections have places of their own and use nothing of an address's share")
    void liveConnectionsAreNotPartOfTheShare() {
        for (int i = 0; i < PLACES; i++) {
            HttpRequest handshake = request(HttpMethod.GET, "10.1.0.1");
            handshake.headers().add("Connection", "Upgrade").add("Upgrade", "websocket");
            EmbeddedChannel channel = from(PROXY);
            channel.writeInbound(handshake, LastHttpContent.EMPTY_LAST_CONTENT);
            assertThat(channel.<Object>readInbound()).isNotNull();
        }

        assertThat(clients.inFlight()).isZero();
        assertThat(served("10.1.0.1", 100)).isEqualTo(100);
    }

    @Test
    @DisplayName("over the share: 429 with its own code and Retry-After, and nothing reaches the server")
    void overTheShareIsRefused() {
        served("203.0.113.9", PLACES);
        EmbeddedChannel channel = from(PROXY);

        assertThat(served(channel, "203.0.113.9")).isFalse();

        FullHttpResponse refusal = channel.readOutbound();
        assertThat(refusal.status()).isEqualTo(HttpResponseStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(refusal.headers().get("Retry-After"))).isBetween(1, 3);
        assertThat(refusal.content().toString(StandardCharsets.UTF_8)).contains("CLIENT_OVER_SHARE");
        assertThat(HttpUtil.isKeepAlive(refusal)).isTrue();
    }

    @Test
    @DisplayName("addresses of one IPv6 network are one client")
    void oneNetworkIsOneClient() {
        int served = 0;
        for (int i = 0; i < PLACES; i++) {
            served += served(from(PROXY), "2001:db8:9:9::" + Integer.toHexString(i + 1)) ? 1 : 0;
        }

        assertThat(served).isLessThan(PLACES / 2);
    }

    @Test
    @DisplayName("what a client writes into the address header itself changes nothing")
    void aForgedAddressChangesNothing() {
        int behindTheProxy = 0;
        int direct = 0;
        for (int i = 0; i < PLACES; i++) {
            behindTheProxy += served(from(PROXY), "192.0.2." + i + ", 203.0.113.9") ? 1 : 0;
        }
        for (int i = 0; i < PLACES; i++) {
            direct += served(from("203.0.113.10"), "192.0.2." + i) ? 1 : 0;
        }

        assertThat(behindTheProxy).isLessThan(PLACES / 2);
        assertThat(direct).isLessThan(PLACES / 2);
    }

    @Test
    @DisplayName("without a proxy a connection counts before it has sent anything, and gives its place back")
    void aSilentConnectionCounts() {
        List<EmbeddedChannel> silent = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            silent.add(from("203.0.113.9"));
        }
        assertThat(clients.inFlight()).isLessThan(PLACES / 2);
        assertThat(served(from("198.51.100.7"), null)).isTrue();

        silent.forEach(EmbeddedChannel::close);

        assertThat(clients.inFlight()).isOne();
    }

    @Test
    @DisplayName("without a proxy a connection counts for a moment after its answer too")
    void aDirectConnectionCountsUntilItIsQuiet() {
        EmbeddedChannel channel = from("203.0.113.9");
        channel.freezeTime();
        served(channel, null);
        answer(channel);
        assertThat(clients.inFlight()).isOne();

        channel.advanceTimeBy(KeepAliveRotation.FULL_IDLE_MILLIS, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();

        assertThat(clients.inFlight()).isZero();
        assertThat(channel.isOpen()).isTrue();
    }

    @Test
    @DisplayName("a body that never ends counts for its sender, and a refused one does not keep its connection")
    void anUnfinishedBodyCounts() {
        for (int i = 0; i < PLACES; i++) {
            sendUnfinished(from(PROXY));
        }
        assertThat(clients.inFlight()).isLessThan(PLACES / 2);

        EmbeddedChannel refused = from(PROXY);
        sendUnfinished(refused);

        FullHttpResponse refusal = refused.readOutbound();
        assertThat(HttpUtil.isKeepAlive(refusal)).isFalse();
    }

    private static void sendUnfinished(EmbeddedChannel channel) {
        sendUnfinished(channel, "203.0.113.9", "app");
    }

    private static void sendUnfinished(EmbeddedChannel channel, String address, String project) {
        HttpRequest post = request(HttpMethod.POST, address, project);
        HttpUtil.setContentLength(post, 5000);
        channel.writeInbound(post, new DefaultHttpContent(Unpooled.copiedBuffer("{", StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("an early answer does not free the place while the body is still arriving")
    void anEarlyAnswerDoesNotFreeThePlace() {
        EmbeddedChannel channel = from(PROXY);
        HttpRequest post = request(HttpMethod.POST, "203.0.113.9");
        HttpUtil.setContentLength(post, 100_000);
        channel.writeInbound(post);
        answer(channel);
        assertThat(clients.inFlight()).isOne();

        channel.writeInbound(new DefaultLastHttpContent());

        assertThat(clients.inFlight()).isZero();
    }

    @Test
    @DisplayName("over the share, a request answered before its body is in keeps that answer and then loses its connection")
    void anEarlyAnswerOverTheShareIsKept() {
        for (int i = 0; i < PLACES; i++) {
            sendUnfinished(from(PROXY));
        }
        EmbeddedChannel channel = from(PROXY);
        channel.freezeTime();
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext context, Object message) {
                if (message instanceof HttpRequest) {
                    context.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND));
                }
            }
        });
        HttpRequest post = request(HttpMethod.POST, "203.0.113.9");
        HttpUtil.setContentLength(post, 100_000);

        channel.writeInbound(post);

        assertThat(channel.<FullHttpResponse>readOutbound().status()).isEqualTo(HttpResponseStatus.NOT_FOUND);
        assertThat(channel.<Object>readOutbound()).isNull();
        assertThat(channel.isOpen()).isTrue();
        channel.advanceTimeBy(500, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("an answer nobody reads counts until it is written out")
    void anUnreadAnswerCounts() {
        ChannelPromise[] slow = new ChannelPromise[1];
        EmbeddedChannel channel = from(PROXY);
        channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                slow[0] = promise;
            }
        });
        served(channel, "203.0.113.9");
        answer(channel);
        assertThat(projects.inFlight()).isZero();
        assertThat(clients.inFlight()).isOne();

        slow[0].setSuccess();

        assertThat(clients.inFlight()).isZero();
    }

    @Test
    @DisplayName("a connection the proxy uses for several clients counts for the one it serves now, once")
    void aSharedConnectionCountsForTheClientItServes() {
        EmbeddedChannel channel = from(PROXY);
        for (String address : List.of("10.1.0.1", "10.1.0.2", "10.1.0.2")) {
            assertThat(served(channel, address)).isTrue();
            assertThat(clients.inFlight()).isOne();
            answer(channel);
            channel.readInbound();
            assertThat(clients.inFlight()).isZero();
        }
    }

    @Test
    @DisplayName("a connection that ends in the middle gives the place back once")
    void aConnectionThatEndsGivesThePlaceBack() {
        EmbeddedChannel running = from(PROXY);
        served(running, "203.0.113.9");
        EmbeddedChannel sending = from(PROXY);
        sendUnfinished(sending);

        running.close();
        running.close();
        sending.close();

        assertThat(clients.inFlight()).isZero();
    }
}
