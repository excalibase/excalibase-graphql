package io.github.excalibase.permissions;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.http.Together;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.UnknownProjectException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** A silent control plane answers a permission read as a refused one does: from the cached copy, without a wait. */
class SilentControlPlanePermissionsTest {

    private static final long TTL_MS = 30_000;
    private static final long MAX_STALE_MS = 300_000;
    private static final Duration NOT_HELD = Duration.ofSeconds(2);
    private static final Duration ONE_TIMEOUT = Duration.ofSeconds(8);
    private static final int CALLERS = 50;

    private final AtomicLong now = new AtomicLong(1_000);
    private FakeControlPlane controlPlane;
    private ProvisioningPermissionProvider provider;

    private static String document(int version) {
        return "{\"projectId\":\"proj1\",\"version\":" + version
                + ",\"tables\":[],\"functions\":[],\"functionPermissions\":[]}";
    }

    @BeforeEach
    void wire() throws IOException {
        controlPlane = new FakeControlPlane();
        controlPlane.answers(200, document(7));
        provider = new ProvisioningPermissionProvider(controlPlane.url(), new TokenFileSource(null, "svc"),
                new PermissionCachePolicy(TTL_MS, MAX_STALE_MS, 1_000), now::get, new SimpleMeterRegistry());
    }

    @AfterEach
    void stop() {
        controlPlane.close();
    }

    private long version() {
        return provider.permissionsFor("proj1").version();
    }

    private void cachedThenExpired() {
        version();
        now.addAndGet(TTL_MS + 1);
    }

    @Test
    @DisplayName("requests with a cached copy do not wait for a silent control plane, and make one read")
    void cached_isServedWithoutAWait() {
        cachedThenExpired();
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, () -> assertThat(version()).isEqualTo(7));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isNull();
            assertThat(call.took()).isLessThan(NOT_HELD);
        });
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("with no copy nothing is answered without the read, which every caller shares")
    void neverRead_isRefused() {
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, this::version);

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isInstanceOf(PermissionsUnavailableException.class);
            assertThat(call.took()).isLessThan(ONE_TIMEOUT);
        });
        assertThat(controlPlane.asked()).isEqualTo(1);
    }

    @Test
    @DisplayName("past max-stale the cached copy is refused, as through a refused connection")
    void pastMaxStale_isRefused() {
        cachedThenExpired();
        controlPlane.silent();
        version();
        await().atMost(ONE_TIMEOUT).until(() -> provider.readsInFlight() == 0);

        now.addAndGet(MAX_STALE_MS + 1);

        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);
    }

    @Test
    @DisplayName("an answer that stops after its headers is a failed read, so max-stale starts counting")
    void stalledBody_isAFailedRead() {
        cachedThenExpired();
        controlPlane.stallsAfterHeaders();
        version();
        await().atMost(ONE_TIMEOUT).until(() -> provider.readsInFlight() == 0);

        now.addAndGet(MAX_STALE_MS + 1);

        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);
    }

    @Test
    @DisplayName("a document refused for longer than the TTL is not served while the next read is slow")
    void refusedDocumentPastItsWindow_isNotServed() {
        cachedThenExpired();
        controlPlane.answers(200, "[]");
        version();
        now.addAndGet(TTL_MS + 1);
        controlPlane.answersAfter(Duration.ofSeconds(2), 200, "[]");

        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);
    }

    @Test
    @DisplayName("an answer that comes after the caller stopped waiting is applied")
    void lateAnswer_isApplied() {
        cachedThenExpired();
        controlPlane.answersAfter(Duration.ofSeconds(2), 200, document(8));

        assertThat(version()).isEqualTo(7);

        await().atMost(ONE_TIMEOUT).until(() -> version() == 8);
    }

    @Test
    @DisplayName("when the control plane is back, the next read uses its answer")
    void backAgain_theNextReadUsesIt() {
        cachedThenExpired();
        controlPlane.silent();
        version();
        await().atMost(ONE_TIMEOUT).until(() -> provider.readsInFlight() == 0);

        controlPlane.answers(404, "");
        now.addAndGet(1_000);

        assertThatThrownBy(this::version).isInstanceOf(UnknownProjectException.class);
    }
}
