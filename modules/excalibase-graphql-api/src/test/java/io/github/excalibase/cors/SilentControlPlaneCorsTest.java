package io.github.excalibase.cors;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.http.Together;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A silent control plane answers an allowlist read as a refused one does: from the held list, without a wait. */
class SilentControlPlaneCorsTest {

    private static final long TTL_MS = 30_000;
    private static final Duration NOT_HELD = Duration.ofSeconds(2);
    private static final Duration ONE_TIMEOUT = Duration.ofSeconds(8);
    private static final int CALLERS = 50;
    private static final String ORIGIN = "https://app.example.com";

    private final AtomicLong now = new AtomicLong(1_000);
    private FakeControlPlane controlPlane;
    private ProvisioningProjectCorsProvider provider;

    private static String allowing(String origin) {
        return "{\"corsAllowedOrigins\":[\"" + origin + "\"]}";
    }

    @BeforeEach
    void wire() throws IOException {
        controlPlane = new FakeControlPlane();
        controlPlane.answers(200, allowing(ORIGIN));
        provider = new ProvisioningProjectCorsProvider(controlPlane.url(), "svc", TTL_MS, now::get);
    }

    @AfterEach
    void stop() {
        controlPlane.close();
    }

    private void heldThenExpired() {
        provider.originsFor("proj1");
        now.addAndGet(TTL_MS + 1);
    }

    @Test
    @DisplayName("requests with a held list do not wait for a silent control plane, and make one read")
    void held_isServedWithoutAWait() {
        heldThenExpired();
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS,
                () -> assertThat(provider.originsFor("proj1")).containsExactly(ORIGIN));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isNull();
            assertThat(call.took()).isLessThan(NOT_HELD);
        });
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("with no held list nothing is answered without the read, which every caller shares")
    void neverRead_isRefused() {
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, () -> provider.originsFor("proj1"));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isInstanceOf(CorsOriginsFetchException.class);
            assertThat(call.took()).isLessThan(ONE_TIMEOUT);
        });
        assertThat(controlPlane.asked()).isEqualTo(1);
    }

    @Test
    @DisplayName("an answer that stops after its headers does not keep the next read from being made")
    void stalledBody_endsTheRead() {
        heldThenExpired();
        controlPlane.stallsAfterHeaders();
        provider.originsFor("proj1");
        controlPlane.answers(200, allowing("https://new.example.com"));

        await().atMost(Duration.ofSeconds(15)).until(() -> {
            now.addAndGet(1_000);
            return provider.originsFor("proj1").contains("https://new.example.com");
        });
    }

    @Test
    @DisplayName("an answer that comes after the caller stopped waiting is applied")
    void lateAnswer_isApplied() {
        heldThenExpired();
        controlPlane.answersAfter(Duration.ofSeconds(2), 200, allowing("https://new.example.com"));

        assertThat(provider.originsFor("proj1")).containsExactly(ORIGIN);

        await().atMost(ONE_TIMEOUT)
                .until(() -> provider.originsFor("proj1").contains("https://new.example.com"));
    }
}
