package io.github.excalibase.permissions;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ClaimShapeWarningTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(ClaimShapeWarning.class);
    private final ListAppender<ILoggingEvent> log = new ListAppender<>();

    @BeforeEach
    void capture() {
        log.start();
        logger.addAppender(log);
    }

    @AfterEach
    void release() {
        logger.detachAppender(log);
    }

    private long lines(String permission) {
        return log.list.stream().filter(line -> line.getFormattedMessage().contains(permission)).count();
    }

    @Test
    void oncePerMinuteForEachPair() {
        IntStream.range(0, 20).mapToObj(i -> CompletableFuture.runAsync(
                () -> ClaimShapeWarning.report("public.twice.status _neq", "x-excalibase-team")))
                .toList().forEach(CompletableFuture::join);
        long atOnce = lines("public.twice.status _neq");
        ClaimShapeWarning.report("public.twice.status _neq", "x-excalibase-team");
        ClaimShapeWarning.report("public.other.status _neq", "x-excalibase-team");

        assertThat(atOnce).isPositive();
        assertThat(lines("public.twice.status _neq")).isEqualTo(atOnce);
        assertThat(lines("public.other.status _neq")).isEqualTo(1);
    }

    @Test
    void manyClaimNamesStayBounded() {
        ClaimShapeWarning.report("public.first.status _neq", "x-excalibase-team");
        for (int i = 0; i < 1500; i++) {
            ClaimShapeWarning.report("public.many.status _neq", "x-excalibase-" + i);
        }
        ClaimShapeWarning.report("public.first.status _neq", "x-excalibase-team");

        // The memory of what was reported was dropped on the way, so the first pair is said again.
        assertThat(lines("public.first.status _neq")).isEqualTo(2);
    }
}
