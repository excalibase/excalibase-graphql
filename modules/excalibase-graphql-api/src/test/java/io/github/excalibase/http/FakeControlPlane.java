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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A control plane that answers, answers late, or takes the connection and never answers, as a test says. */
public final class FakeControlPlane implements AutoCloseable {

    private enum Body { WHOLE, HALF_THEN_SILENCE, HALF_THEN_CLOSE }

    private record Behaviour(int status, String body, Duration delay, boolean silent, Body sends, CountDownLatch held) {
        private Behaviour(int status, String body, Duration delay, boolean silent) {
            this(status, body, delay, silent, Body.WHOLE, null);
        }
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

    /** Answers once the test opens {@code release}. */
    public void answersWhen(CountDownLatch release, int status, String body) {
        behaviour = new Behaviour(status, body, Duration.ZERO, false, Body.WHOLE, release);
    }

    /** Sends the status line and headers, then nothing of the body. */
    public void stallsAfterHeaders() {
        behaviour = new Behaviour(200, null, Duration.ZERO, false);
    }

    public void stallsMidBody(String body) {
        behaviour = new Behaviour(200, body, Duration.ZERO, false, Body.HALF_THEN_SILENCE, null);
    }

    /** Declares the whole body, sends half of it and closes the connection. */
    public void cutsMidBody(String body) {
        behaviour = new Behaviour(200, body, Duration.ZERO, false, Body.HALF_THEN_CLOSE, null);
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
            if (now.held() != null) {
                now.held().await();
            }
            closed.await(now.delay().toMillis(), TimeUnit.MILLISECONDS);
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
        if (now.sends() == Body.WHOLE) {
            exchange.getResponseBody().write(body);
        } else {
            exchange.getResponseBody().write(body, 0, body.length / 2);
            exchange.getResponseBody().flush();
            if (now.sends() == Body.HALF_THEN_SILENCE) {
                try {
                    closed.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        exchange.close();
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        threads.shutdownNow();
    }
}
