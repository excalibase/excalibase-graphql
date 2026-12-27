package io.github.excalibase.http;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Makes the same call many times at once and says how long each took and what it threw. */
public final class Together {

    public record Call(Duration took, RuntimeException failure) {
    }

    private Together() {
    }

    public static List<Call> call(int times, Runnable call) {
        try (ExecutorService callers = Executors.newFixedThreadPool(times)) {
            List<CompletableFuture<Call>> running = new ArrayList<>();
            for (int i = 0; i < times; i++) {
                running.add(CompletableFuture.supplyAsync(() -> timed(call), callers));
            }
            return running.stream().map(CompletableFuture::join).toList();
        }
    }

    private static Call timed(Runnable call) {
        long started = System.nanoTime();
        RuntimeException failure = null;
        try {
            call.run();
        } catch (RuntimeException e) {
            failure = e;
        }
        return new Call(Duration.ofNanos(System.nanoTime() - started), failure);
    }
}
