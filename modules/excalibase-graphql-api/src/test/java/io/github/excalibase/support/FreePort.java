package io.github.excalibase.support;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashSet;
import java.util.Set;

/**
 * A port that was free a moment ago, for settings that cannot be left random. A port is never handed out twice in
 * one JVM: the operating system may give the same number to two calls once the first socket is closed, and an engine
 * given one port for two listeners refuses to start.
 */
public final class FreePort {

    private static final Set<Integer> HANDED_OUT = new HashSet<>();

    private FreePort() {
    }

    public static synchronized int find() {
        while (true) {
            try (ServerSocket socket = new ServerSocket(0)) {
                int port = socket.getLocalPort();
                if (HANDED_OUT.add(port)) {
                    return port;
                }
            } catch (IOException failure) {
                throw new IllegalStateException("no free port", failure);
            }
        }
    }
}
