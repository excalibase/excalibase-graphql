package io.github.excalibase.security;

import io.github.excalibase.http.FakeControlPlane;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** An answer that stops part way costs one read of the revoked list, never the reads after it. */
class RevokedKeysStalledAnswerTest {

    private static final Instant REVOKED = Instant.parse("2026-12-24T10:00:00Z");
    private static final String NONE = "{\"keys\":[]}";
    private static final String LIST =
            "{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"2026-12-24T10:00:00Z\"}]}";
    /** One read's timeout, one period, and room for a busy machine. */
    private static final Duration NORMAL = Duration.ofSeconds(4 + 5 + 3);

    private static RevokedKeys keysOf(FakeControlPlane controlPlane) {
        return new RevokedKeys(controlPlane.url(), new TokenFileSource(null, "svc"), System::currentTimeMillis,
                new SimpleMeterRegistry());
    }

    private static boolean refused(RevokedKeys keys) {
        return keys.revoked("p1", 4, REVOKED.minusSeconds(60));
    }

    private static void within(Duration limit, BooleanSupplier condition) {
        await().atMost(limit).until(condition::getAsBoolean);
    }

    private static void refusesAfterTheStall(Consumer<FakeControlPlane> stall) throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane(); RevokedKeys keys = keysOf(controlPlane)) {
            controlPlane.answers(200, NONE);
            keys.start();
            within(NORMAL, () -> controlPlane.asked() == 1);
            stall.accept(controlPlane);
            within(NORMAL, () -> controlPlane.asked() == 2);

            controlPlane.answers(200, LIST);

            within(NORMAL, () -> refused(keys));
        }
    }

    @Test
    @DisplayName("a key revoked while a read stalled after the headers is refused within the normal period")
    void stallAfterHeaders_thenRevokedKeyIsRefused() throws IOException {
        refusesAfterTheStall(FakeControlPlane::stallsAfterHeaders);
    }

    @Test
    @DisplayName("a key revoked while a read stalled in the body is refused within the normal period")
    void stallMidBody_thenRevokedKeyIsRefused() throws IOException {
        refusesAfterTheStall(controlPlane -> controlPlane.stallsMidBody(LIST));
    }

    @Test
    @DisplayName("a list that is slow but arrives in time is used")
    void slowAnswer_isUsed() throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane(); RevokedKeys keys = keysOf(controlPlane)) {
            controlPlane.answersAfter(Duration.ofSeconds(2), 200, LIST);

            keys.refresh();

            assertThat(refused(keys)).isTrue();
        }
    }

    @Test
    @DisplayName("a stalled, cut or wrong answer never empties the held list")
    void brokenAnswer_keepsTheList() throws IOException {
        List<Consumer<FakeControlPlane>> broken = List.of(
                FakeControlPlane::stallsAfterHeaders,
                controlPlane -> controlPlane.stallsMidBody(NONE),
                controlPlane -> controlPlane.cutsMidBody(NONE),
                controlPlane -> controlPlane.answers(200, ""),
                controlPlane -> controlPlane.answers(200, "{\"keys\":["),
                controlPlane -> controlPlane.answers(200, "{}"),
                controlPlane -> controlPlane.answers(200,
                        "{\"keys\":[{\"projectId\":\"p1\",\"keyId\":4,\"revokedAt\":\"never\"}]}"),
                controlPlane -> controlPlane.answers(500, NONE));
        try (FakeControlPlane controlPlane = new FakeControlPlane(); RevokedKeys keys = keysOf(controlPlane)) {
            controlPlane.answers(200, LIST);
            keys.refresh();

            for (Consumer<FakeControlPlane> answer : broken) {
                answer.accept(controlPlane);
                assertTimeoutPreemptively(Duration.ofSeconds(8), keys::refresh);
                assertThat(refused(keys)).isTrue();
            }
        }
    }
}
