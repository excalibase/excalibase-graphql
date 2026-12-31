package io.github.excalibase.overload;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Holds a request for 200 ms and records the most requests in flight at once. */
@Controller("/test-proj/slow")
@Requires(property = "test.slow-endpoint", value = "true")
class SlowEndpoint {

    static final AtomicInteger ACTIVE = new AtomicInteger();
    static final AtomicInteger PEAK = new AtomicInteger();

    /** Held for longer than the short read timeout some tests set. */
    @Get("/long")
    @ExecuteOn(TaskExecutors.BLOCKING)
    String slowerThanTheReadTimeout() throws InterruptedException {
        boolean answeredEarly = new CountDownLatch(1).await(2500, TimeUnit.MILLISECONDS);
        return answeredEarly ? "early" : "ok";
    }

    /** Answered once its whole body is in. */
    @Post(value = "/upload", consumes = MediaType.ALL)
    String upload(@Body String body) {
        return "ok";
    }

    @Get
    @ExecuteOn(TaskExecutors.BLOCKING)
    String slow() throws InterruptedException {
        PEAK.accumulateAndGet(ACTIVE.incrementAndGet(), Math::max);
        try {
            Thread.sleep(200);
        } finally {
            ACTIVE.decrementAndGet();
        }
        return "ok";
    }
}
