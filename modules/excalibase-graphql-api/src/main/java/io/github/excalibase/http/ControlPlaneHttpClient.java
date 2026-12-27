package io.github.excalibase.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The HTTP client for every call to the control plane. It speaks HTTP/1.1: the JDK client's default offers an
 * h2c upgrade on plain http, and against a Jetty server that upgrade now and then leaves the request unanswered
 * until the server's 30 s idle timeout, whatever the request timeout says.
 */
public final class ControlPlaneHttpClient {

    private ControlPlaneHttpClient() {
    }

    public static HttpClient create(Duration connectTimeout) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build();
    }

    /**
     * As {@link HttpClient#send}, with the request's timeout over the whole answer: the JDK's own ends at the
     * headers, so an answer that stops in its body would be waited for without end.
     */
    public static HttpResponse<String> send(HttpClient http, HttpRequest request)
            throws IOException, InterruptedException {
        Duration deadline = request.timeout()
                .orElseThrow(() -> new IllegalArgumentException("a control-plane request needs a timeout"));
        CompletableFuture<HttpResponse<String>> exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return exchange.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            exchange.cancel(true);
            throw new HttpTimeoutException("no whole answer within " + deadline);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }
}
