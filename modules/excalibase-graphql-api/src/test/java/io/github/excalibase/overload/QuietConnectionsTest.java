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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A quiet connection is kept for long only while nobody wants its place. */
class QuietConnectionsTest {

    private static final long LONG_IDLE = 75_000;

    private static EmbeddedChannel connect(ConnectionGate gate, long idleMillis) {
        KeepAliveRotation rotation = new KeepAliveRotation(
                new ConnectionBound(1, 8, 8, 100, (int) idleMillis), 20_000, gate.idleConnections(), gate.quiet());
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.freezeTime();
        channel.pipeline().addLast(new ConnectionAdmission(gate, rotation, 60_000), rotation);
        channel.runPendingTasks();
        return channel;
    }

    private static void request(EmbeddedChannel channel) {
        channel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/p/graphql"),
                LastHttpContent.EMPTY_LAST_CONTENT);
    }

    private static void serve(EmbeddedChannel channel) {
        request(channel);
        channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    }

    private static void pass(long millis, EmbeddedChannel... channels) {
        for (EmbeddedChannel channel : channels) {
            channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            channel.runPendingTasks();
        }
    }

    @Test
    @DisplayName("with room, a quiet connection stays for the whole idle time and no longer")
    void keptForTheIdleTime() {
        EmbeddedChannel channel = connect(new ConnectionGate(4), LONG_IDLE);
        serve(channel);
        pass(KeepAliveRotation.FULL_IDLE_MILLIS, channel);
        pass(LONG_IDLE - KeepAliveRotation.FULL_IDLE_MILLIS - 1, channel);
        assertThat(channel.isOpen()).isTrue();
        pass(2, channel);
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("a newcomer to a full server takes the place of the longest quiet connection only")
    void longestQuietGivesItsPlace() {
        ConnectionGate gate = new ConnectionGate(3);
        EmbeddedChannel older = connect(gate, LONG_IDLE);
        EmbeddedChannel newer = connect(gate, LONG_IDLE);
        serve(older);
        serve(newer);
        pass(6_000, older);
        pass(6_000, newer);
        connect(gate, LONG_IDLE);

        EmbeddedChannel newcomer = connect(gate, LONG_IDLE);
        pass(0, older, newer, newcomer);

        assertThat(older.isOpen()).isFalse();
        assertThat(newer.isOpen()).isTrue();
        assertThat(gate.open()).isEqualTo(3);
        assertThat(gate.waiting()).isZero();
    }

    @Test
    @DisplayName("a connection quiet for under half a second keeps its place until then, also with others waiting")
    void shortPauseKeepsThePlace() {
        ConnectionGate gate = new ConnectionGate(1);
        EmbeddedChannel quiet = connect(gate, LONG_IDLE);
        serve(quiet);
        EmbeddedChannel newcomer = connect(gate, LONG_IDLE);

        pass(KeepAliveRotation.FULL_IDLE_MILLIS - 1, quiet);
        assertThat(quiet.isOpen()).isTrue();
        pass(2, quiet);
        pass(0, newcomer);

        assertThat(quiet.isOpen()).isFalse();
        assertThat(gate.waiting()).isZero();
    }

    @Test
    @DisplayName("connections left over from a burst give their places to the next one a second later")
    void aBurstThatIsOverLeavesRoomForTheNext() {
        ConnectionGate gate = new ConnectionGate(3);
        EmbeddedChannel[] burst = {connect(gate, LONG_IDLE), connect(gate, LONG_IDLE), connect(gate, LONG_IDLE)};
        for (EmbeddedChannel channel : burst) {
            serve(channel);
        }

        pass(1_000, burst);
        for (int i = 0; i < 3; i++) {
            connect(gate, LONG_IDLE);
            pass(0, burst);
        }

        assertThat(gate.waiting()).isZero();
        assertThat(gate.open()).isEqualTo(3);
        assertThat(burst).noneMatch(EmbeddedChannel::isOpen);
    }

    @Test
    @DisplayName("the chosen connection got a request just before: it is answered, the next quiet one goes")
    void aRequestThatCameInIsNotCut() {
        ConnectionGate gate = new ConnectionGate(3);
        EmbeddedChannel older = connect(gate, LONG_IDLE);
        EmbeddedChannel newer = connect(gate, LONG_IDLE);
        serve(older);
        serve(newer);
        pass(6_000, older);
        pass(6_000, newer);

        connect(gate, LONG_IDLE);   // the last free place
        connect(gate, LONG_IDLE);   // picks the older one; its event loop has not run the close yet
        request(older);
        older.runPendingTasks();
        newer.runPendingTasks();

        assertThat(older.isOpen()).isTrue();
        assertThat(newer.isOpen()).isFalse();
    }

    @Test
    @DisplayName("a connection that spoke again or closed is not offered for closing any more")
    void leavesWhenItSpeaksOrCloses() {
        ConnectionGate gate = new ConnectionGate(4);
        EmbeddedChannel speaking = connect(gate, LONG_IDLE);
        EmbeddedChannel leaving = connect(gate, LONG_IDLE);
        serve(speaking);
        serve(leaving);
        pass(6_000, speaking);
        pass(6_000, leaving);

        request(speaking);
        leaving.close();

        assertThat(gate.quiet().closeLongest()).isFalse();
    }

    @Test
    @DisplayName("an idle time shorter than that is used as set")
    void shorterSettingIsKept() {
        EmbeddedChannel channel = connect(new ConnectionGate(4), 300);
        serve(channel);
        pass(301, channel);
        assertThat(channel.isOpen()).isFalse();
    }
}
