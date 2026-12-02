package io.github.excalibase.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/** A control plane stand-in on a free local port: serves fixed JSON and remembers the last credential it saw. */
public final class StubControlPlane implements AutoCloseable {

    private final HttpServer server;
    private volatile String lastAuthorization;

    public StubControlPlane() {
        try {
            server = HttpServer.create(new InetSocketAddress(0), 0);
        } catch (IOException failure) {
            throw new UncheckedIOException("control plane stub failed to start", failure);
        }
    }

    public StubControlPlane serveJson(String path, String body) {
        return serveJson(path, () -> body);
    }

    public StubControlPlane serveJson(String path, Supplier<String> body) {
        return serve(path, () -> new Answer(200, body.get()));
    }

    /** One answer of the stub: a status and a JSON body. */
    public record Answer(int status, String body) {
    }

    /** Answers {@code path} with whatever {@code answer} says now, so a test can move a project's standing. */
    public StubControlPlane serve(String path, Supplier<Answer> answer) {
        server.createContext(path, exchange -> {
            lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            Answer now = answer.get();
            byte[] bytes = now.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(now.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        return this;
    }

    public StubControlPlane start() {
        server.start();
        return this;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String url(String path) {
        return "http://localhost:" + port() + path;
    }

    public String lastAuthorization() {
        return lastAuthorization;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
