package io.github.excalibase.metadata;

import io.github.excalibase.http.FakeControlPlane;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** A write to the store ends within the read timeout even when the store's answer stops part way. */
class S3HttpStalledAnswerTest {

    private static S3Http httpTo(FakeControlPlane store) {
        return new S3Http(new S3Settings(store.url(), "meta", "document", "us-east-1", true, false,
                S3Settings.Credentials.literal("id", "secret"), Duration.ofSeconds(5), Duration.ofSeconds(3),
                Duration.ofSeconds(2)));
    }

    @Test
    @DisplayName("a write whose answer stops after the headers fails instead of waiting")
    void stalledAnswer_fails() throws IOException {
        try (FakeControlPlane store = new FakeControlPlane()) {
            S3Http http = httpTo(store);
            URI object = URI.create(store.url() + "/meta/document");
            store.stallsAfterHeaders();

            Throwable failure = assertTimeoutPreemptively(Duration.ofSeconds(8),
                    () -> catchThrowable(() -> http.delete(object)));

            assertThat(failure).isInstanceOf(IOException.class).hasMessageContaining("could not be reached");
        }
    }

    @Test
    @DisplayName("a write answered late but within the timeout returns the store's status")
    void slowAnswer_isUsed() throws IOException {
        try (FakeControlPlane store = new FakeControlPlane()) {
            store.answersAfter(Duration.ofSeconds(1), 204, "");

            assertThat(httpTo(store).delete(URI.create(store.url() + "/meta/document"))).isEqualTo(204);
        }
    }
}
