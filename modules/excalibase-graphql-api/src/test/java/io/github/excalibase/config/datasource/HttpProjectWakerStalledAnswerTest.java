package io.github.excalibase.config.datasource;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.security.TokenFileSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** A wake waits as long as it ever did for a whole answer, and no longer for one that stops part way. */
class HttpProjectWakerStalledAnswerTest {

    private static final String AWAKE = "{\"state\":\"awake\"}";

    private static HttpProjectWaker wakerOf(FakeControlPlane controlPlane) {
        return new HttpProjectWaker(controlPlane.url(), new TokenFileSource(null, "engine-token"));
    }

    private static void givesUpOnce(Consumer<FakeControlPlane> stall) throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane()) {
            stall.accept(controlPlane);
            HttpProjectWaker waker = wakerOf(controlPlane);
            long started = System.nanoTime();

            WakeOutcome outcome = assertTimeoutPreemptively(Duration.ofSeconds(16), () -> waker.wake("proj-a"));

            assertThat(outcome).isEqualTo(WakeOutcome.UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofSeconds(11));
            assertThat(controlPlane.asked()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("an answer that stops after the headers is given up after the wake's own wait, asked once")
    void stallAfterHeaders_isGivenUp() throws IOException {
        givesUpOnce(FakeControlPlane::stallsAfterHeaders);
    }

    @Test
    @DisplayName("an answer that stops in the body is given up after the wake's own wait, asked once")
    void stallMidBody_isGivenUp() throws IOException {
        givesUpOnce(controlPlane -> controlPlane.stallsMidBody(AWAKE));
    }

    @Test
    @DisplayName("a wake answered late but within its wait is used, and a cut answer is not sent again")
    void slowAnswer_isUsed_andCutAnswerIsNotRepeated() throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane()) {
            HttpProjectWaker waker = wakerOf(controlPlane);

            controlPlane.answersAfter(Duration.ofSeconds(7), 200, AWAKE);
            assertThat(waker.wake("proj-a")).isEqualTo(WakeOutcome.AWAKE);
            controlPlane.cutsMidBody(AWAKE);
            assertThat(waker.wake("proj-a")).isEqualTo(WakeOutcome.UNAVAILABLE);

            assertThat(controlPlane.asked()).isEqualTo(2);
        }
    }
}
