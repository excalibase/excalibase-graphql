package io.github.excalibase.http;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * One read of the control plane, on a thread of its own, shared by every request that needs it. A request holding an
 * answer that is still valid waits for the read only until {@link #PATIENCE} has passed since it started, then uses
 * what it holds: a silent control plane then costs what a refused connection costs. The read goes on and whatever
 * comes back is applied.
 */
public final class ControlPlaneRead<T> {

    /** A healthy control plane answers well inside this, so its answer is the one used. */
    private static final Duration PATIENCE = Duration.ofSeconds(1);

    private final CompletableFuture<T> answer = new CompletableFuture<>();
    private final long startedNanos = System.nanoTime();

    /** Runs {@code work}; {@code done} runs before anyone waiting hears of the outcome. */
    public void start(Supplier<T> work, Runnable done) {
        Thread.ofVirtual().name("control-plane-read").start(() -> {
            try {
                T value = work.get();
                done.run();
                answer.complete(value);
            } catch (RuntimeException | Error failure) {
                done.run();
                answer.completeExceptionally(failure);
            }
        });
    }

    /** Waits out what is left of the patience; true when the read still has no outcome. */
    public boolean unanswered() {
        long left = PATIENCE.toNanos() - (System.nanoTime() - startedNanos);
        try {
            answer.get(Math.max(0, left), TimeUnit.NANOSECONDS);
            return false;
        } catch (TimeoutException _) {
            return true;
        } catch (ExecutionException _) {
            return false;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    /** The outcome, however long it takes; what the read threw is thrown to the caller. */
    public T await() {
        try {
            return answer.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            if (e.getCause() instanceof Error failure) {
                throw failure;
            }
            throw e;
        }
    }
}
