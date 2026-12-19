package io.github.excalibase.config.datasource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectProbeTest {

    @Test
    @DisplayName("a port nothing listens on refuses the dial")
    void aClosedPort_refuses() throws Exception {
        int port;
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = taken.getLocalPort();
        }
        assertThat(ConnectProbe.tcp(1_000).refuses("127.0.0.1", port)).isTrue();
    }

    @Test
    @DisplayName("a listening port does not refuse")
    void aListeningPort_doesNotRefuse() throws Exception {
        try (ServerSocket listening = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertThat(ConnectProbe.tcp(1_000).refuses("127.0.0.1", listening.getLocalPort())).isFalse();
        }
    }

    @Test
    @DisplayName("a host that does not resolve is not 'refused'")
    void anUnresolvableHost_isNotRefused() {
        assertThat(ConnectProbe.tcp(1_000).refuses("no-such-host.invalid", 5432)).isFalse();
    }
}
