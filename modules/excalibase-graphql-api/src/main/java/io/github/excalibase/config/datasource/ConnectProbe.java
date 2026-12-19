package io.github.excalibase.config.datasource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Whether a database's address turns a dial away. A sleeping serverless database has no ready endpoint behind its
 * Service, so the dial is refused at once; a pool left to find that out waits out its whole connection bound instead.
 */
@FunctionalInterface
public interface ConnectProbe {

    /** True only when the address refused the connection; a dial that timed out or failed otherwise is not "refused". */
    boolean refuses(String host, int port);

    /** A probe that never refuses, for a build that does not wake databases. */
    static ConnectProbe never() {
        return (host, port) -> false;
    }

    /** One TCP dial, bounded; nothing is sent, so the database sees no login and no statement. */
    static ConnectProbe tcp(int timeoutMillis) {
        return (host, port) -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), timeoutMillis);
                return false;
            } catch (ConnectException refused) {
                return refused.getMessage() != null && refused.getMessage().toLowerCase(java.util.Locale.ROOT).contains("refused");
            } catch (IOException other) {
                return false;
            }
        };
    }
}
