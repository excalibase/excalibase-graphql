package io.github.excalibase.security;

import io.github.excalibase.http.FakeControlPlane;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The lookup of a db- id gives up on an answer that stops part way, and says it failed, not that nothing is there. */
class ProvisioningDatabaseKeysStalledAnswerTest {

    private static final String INFO = "{\"projectId\":\"proj-abc\"}";

    private static ProvisioningDatabaseKeys keysOf(FakeControlPlane controlPlane) {
        return new ProvisioningDatabaseKeys(controlPlane.url(), new TokenFileSource(null, "svc"));
    }

    private static void assertFails(ProvisioningDatabaseKeys keys) {
        Throwable failure = assertTimeoutPreemptively(Duration.ofSeconds(9),
                () -> catchThrowable(() -> keys.keyOf("db-abc")));

        assertThat(failure).isInstanceOf(DatabaseIdLookupException.class);
    }

    @Test
    @DisplayName("a stalled or cut answer is a failed lookup")
    void stalledOrCutAnswer_fails() throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane()) {
            ProvisioningDatabaseKeys keys = keysOf(controlPlane);

            controlPlane.stallsAfterHeaders();
            assertFails(keys);
            controlPlane.stallsMidBody(INFO);
            assertFails(keys);
            controlPlane.cutsMidBody(INFO);
            assertFails(keys);
        }
    }

    @Test
    @DisplayName("an answer that is slow but arrives in time is used")
    void slowAnswer_isUsed() throws IOException {
        try (FakeControlPlane controlPlane = new FakeControlPlane()) {
            controlPlane.answersAfter(Duration.ofSeconds(2), 200, INFO);

            assertThat(keysOf(controlPlane).keyOf("db-abc")).contains("proj-abc");
        }
    }
}
