package io.github.excalibase.permissions;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.security.TokenFileSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The check of the open sockets reads a project's permissions with a copy at most half a period old, so a change
 * made just after a request filled the cache is seen at the next check, not one whole cache lifetime later.
 */
class PermissionsReadWithinTest {

    private static final long TTL_MS = 30_000;
    private static final long HALF_PERIOD_MS = 15_000;
    private static final String PROJECT = "proj1";

    private final AtomicLong now = new AtomicLong(1_000);
    private FakeControlPlane controlPlane;
    private PermissionVersions versions;

    private static String document(int version) {
        return "{\"projectId\":\"" + PROJECT + "\",\"version\":" + version
                + ",\"tables\":[],\"functions\":[],\"functionPermissions\":[]}";
    }

    @BeforeEach
    void wire() throws IOException {
        controlPlane = new FakeControlPlane();
        controlPlane.answers(200, document(1));
        versions = new PermissionVersions(new ProvisioningPermissionProvider(controlPlane.url(),
                new TokenFileSource(null, "svc"), new PermissionCachePolicy(TTL_MS, 300_000, 1_000), now::get,
                new SimpleMeterRegistry()));
    }

    @AfterEach
    void stop() {
        controlPlane.close();
    }

    @Test
    @DisplayName("a change made right after a read is seen by the next check, while the cached copy is still fresh")
    void aChangeRightAfterAReadIsSeenByTheNextCheck() {
        assertThat(versions.current(PROJECT)).isEqualTo(OptionalLong.of(1)); // a request fills the cache
        controlPlane.answers(200, document(2));                              // changed; its message is lost

        now.addAndGet(HALF_PERIOD_MS + 1_000);
        assertThat(versions.current(PROJECT)).as("a request still gets the cached copy").isEqualTo(OptionalLong.of(1));
        // The check asks again; a slow machine may hand it the older copy while that read finishes, never afterwards.
        await().atMost(Duration.ofMinutes(1)).untilAsserted(() ->
                assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).as("the check reads again")
                        .isEqualTo(OptionalLong.of(2)));
        assertThat(versions.current(PROJECT)).as("and the cache holds the new copy").isEqualTo(OptionalLong.of(2));
    }

    @Test
    @DisplayName("a copy younger than half a period is served to the check without asking the control plane")
    void aYoungCopyIsServedWithoutAsking() {
        versions.current(PROJECT);
        int asked = controlPlane.asked();

        now.addAndGet(HALF_PERIOD_MS - 1_000);
        assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).isEqualTo(OptionalLong.of(1));

        assertThat(controlPlane.asked()).isEqualTo(asked);
    }

    @Test
    @DisplayName("a control plane that refuses the read leaves the last good copy in place and closes nothing")
    void aRefusedReadKeepsTheLastGoodCopy() {
        versions.current(PROJECT);
        controlPlane.answers(500, "");

        now.addAndGet(HALF_PERIOD_MS + 1_000);

        assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).isEqualTo(OptionalLong.of(1));
    }

    @Test
    @DisplayName("a project with no held copy is read for the check, once")
    void aProjectNotYetHeldIsReadForTheCheck() {
        assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).isEqualTo(OptionalLong.of(1));

        assertThat(controlPlane.asked()).isEqualTo(1);
        assertThat(versions.current(PROJECT)).as("a request then gets that copy").isEqualTo(OptionalLong.of(1));
        assertThat(controlPlane.asked()).isEqualTo(1);
    }

    @Test
    @DisplayName("a copy past its whole lifetime is read again for the check, as it is for a request")
    void aCopyPastItsLifetimeIsReadAgain() {
        versions.current(PROJECT);
        controlPlane.answers(200, document(2));

        now.addAndGet(TTL_MS + 1_000);

        await().atMost(Duration.ofMinutes(1)).untilAsserted(() ->
                assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).isEqualTo(OptionalLong.of(2)));
    }

    @Test
    @DisplayName("a project whose document was never read and cannot be read now gives the check no version")
    void aProjectThatCannotBeReadGivesNoVersion() {
        controlPlane.answers(500, "");

        assertThat(versions.readWithin(PROJECT, HALF_PERIOD_MS)).isEmpty();
    }

    @Test
    @DisplayName("with no permission source configured, the check gets no version, so it closes nothing")
    void withNoPermissionSourceTheCheckGetsNoVersion() {
        PermissionVersions none = new PermissionVersions(new NoPermissionSource());

        assertThat(none.readWithin(PROJECT, HALF_PERIOD_MS)).isEmpty();
    }

    @Test
    @DisplayName("a permission source that keeps no copy answers the check with what it reads now, every time")
    void aSourceWithoutACopyAnswersWithWhatItReadsNow() {
        AtomicLong version = new AtomicLong(1);
        AtomicLong reads = new AtomicLong();
        PermissionVersions direct = new PermissionVersions(new PermissionProvider() {
            @Override
            public PermissionSet permissionsFor(String projectId) {
                reads.incrementAndGet();
                return new PermissionSet(projectId, version.get(), List.of(), List.of(), List.of());
            }

            @Override
            public void evict(String projectId) {
                // nothing is held
            }
        });

        assertThat(direct.readWithin(PROJECT, HALF_PERIOD_MS)).isEqualTo(OptionalLong.of(1));
        version.set(2);
        assertThat(direct.readWithin(PROJECT, HALF_PERIOD_MS)).as("no age to wait out").isEqualTo(OptionalLong.of(2));
        assertThat(reads.get()).isEqualTo(2);
    }
}
