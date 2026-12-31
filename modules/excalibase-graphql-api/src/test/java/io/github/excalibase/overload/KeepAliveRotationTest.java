package io.github.excalibase.overload;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KeepAliveRotationTest {

    @Test
    @DisplayName("a connection with a request still unanswered is not closed as idle")
    void unansweredRequestIsNotIdle() {
        KeepAliveRotation rotation = new KeepAliveRotation(new ConnectionBound(1, 8, 8, 100, 5_000), 20_000,
                new AtomicInteger(),
                new QuietConnections(() -> false));
        EmbeddedChannel channel = new EmbeddedChannel(rotation);
        channel.freezeTime();
        for (int i = 0; i < 2; i++) {
            channel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/p/graphql"),
                    LastHttpContent.EMPTY_LAST_CONTENT);
        }

        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
        channel.advanceTimeBy(6, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isTrue();

        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
        channel.advanceTimeBy(KeepAliveRotation.FULL_IDLE_MILLIS, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        channel.advanceTimeBy(5, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("a second body that stalls waits for the first answer, then has the read timeout to arrive")
    void stalledBodyBehindAnUnansweredRequest() {
        KeepAliveRotation rotation = new KeepAliveRotation(new ConnectionBound(1, 8, 8, 100, 5_000), 20_000,
                new AtomicInteger(),
                new QuietConnections(() -> false));
        EmbeddedChannel channel = new EmbeddedChannel(rotation);
        channel.freezeTime();
        channel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/p/graphql"),
                LastHttpContent.EMPTY_LAST_CONTENT);
        channel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/p/graphql"));

        channel.advanceTimeBy(45, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isTrue();

        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
        channel.advanceTimeBy(21, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(channel.isOpen()).isFalse();
    }
}
