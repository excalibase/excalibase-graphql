package io.github.excalibase.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A control plane that answers, answers late, or takes the connection and never answers, as a test says. */
public final class FakeControlPlane implements AutoCloseable {

    private record Behaviour(int status, String body, Duration delay, boolean silent) {
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final AtomicInteger asked = new AtomicInteger();
    private volatile Behaviour behaviour = new Behaviour(500, "", Duration.ZERO, false);

    public FakeControlPlane() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 100);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** How many requests arrived. */
    public int asked() {
        return asked.get();
    }

    public void answers(int status, String body) {
        behaviour = new Behaviour(status, body, Duration.ZERO, false);
    }

    public void answersAfter(Duration delay, int status, String body) {
        behaviour = new Behaviour(status, body, delay, false);
    }

    /** Sends the status line and headers, then nothing of the body. */
    public void stallsAfterHeaders() {
        behaviour = new Behaviour(200, null, Duration.ZERO, false);
    }

    public void silent() {
        behaviour = new Behaviour(0, "", Duration.ZERO, true);
    }

    private void handle(HttpExchange exchange) throws IOException {
        Behaviour now = behaviour;
        asked.incrementAndGet();
        try {
            if (now.silent()) {
                closed.await();
                exchange.close();
                return;
            }
            Thread.sleep(now.delay());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            exchange.close();
            return;
        }
        if (now.body() == null) {
            exchange.sendResponseHeaders(now.status(), 100);
            exchange.getResponseBody().flush();
            try {
                closed.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }
        byte[] body = now.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(now.status(), body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        threads.shutdownNow();
    }
}
