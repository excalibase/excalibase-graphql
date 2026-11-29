package io.github.excalibase.rls;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.security.KnownProjects;
import io.github.excalibase.security.UnknownProjectCache;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import io.nats.client.Connection;
import io.nats.client.Nats;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EXC-845 end to end inside the engine: the control plane publishes on a real NATS, and the next request for a
 * suspended project is refused within seconds, where the pool it held would have served it for up to thirty minutes.
 */
class SuspensionEvictionEndToEndTest {

    private static final String PROJECT = "proj-1";
    private static final String SUBJECT = "policies." + PROJECT + ".changed";
    private static final Duration SECONDS = Duration.ofSeconds(10);
    private static final String SUSPENSION = "{\"projectId\":\"proj-1\",\"kind\":\"suspension\",\"op\":\"update\"}";

    private final AtomicBoolean suspended = new AtomicBoolean();
    private final AtomicInteger vaultReads = new AtomicInteger();
    private GenericContainer<?> nats;
    private PolicyChangeSubscriber subscriber;
    private KnownProjects projects;

    @BeforeEach
    void startEverything() {
        nats = new GenericContainer<>("nats:2.10")
                .withExposedPorts(4222)
                .waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
        nats.start();

        VaultCredentialService vault = mock(VaultCredentialService.class);
        when(vault.fetchCredentials(null, PROJECT)).thenAnswer(call -> {
            vaultReads.incrementAndGet();
            if (suspended.get()) {
                throw new UnknownProjectException(PROJECT);
            }
            return new VaultCredentials("localhost", "5432", "app", "excalibase_app", "secret");
        });
        DynamicDataSourceManager dataSources = new DynamicDataSourceManager(vault, credentials -> mock(DataSource.class));
        UnknownProjectCache unknown = new UnknownProjectCache(100, Duration.ofSeconds(30), System::currentTimeMillis);
        projects = KnownProjects.tenants(dataSources, unknown);

        String url = "nats://" + nats.getHost() + ":" + nats.getMappedPort(4222);
        subscriber = new PolicyChangeSubscriber(List.of(), List.of(dataSources::evict, unknown::forget), null, null,
                new PolicyChangeSubscriber.NatsSettings(true, url, "", "", ""), () -> { });
        subscriber.start();
        await().atMost(SECONDS).until(subscriber::isRunning);
    }

    @AfterEach
    void stopEverything() {
        subscriber.stop();
        nats.stop();
    }

    private void publish(String payload) throws Exception {
        try (Connection bus = Nats.connect("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222))) {
            bus.publish(SUBJECT, payload.getBytes(StandardCharsets.UTF_8));
            bus.flush(Duration.ofSeconds(5));
        }
    }

    @Test
    @DisplayName("a suspension refuses the next request within seconds, and an unsuspension serves it again at once")
    void suspensionRefusesNextRequest_unsuspensionServesAgain() throws Exception {
        projects.require(PROJECT);
        suspended.set(true);
        assertThatCode(() -> projects.require(PROJECT))
                .as("until the event, the cached pool still serves the project").doesNotThrowAnyException();

        publish(SUSPENSION);

        await().atMost(SECONDS).untilAsserted(() ->
                assertThatThrownBy(() -> projects.require(PROJECT)).isInstanceOf(UnknownProjectException.class));

        suspended.set(false);
        publish(SUSPENSION);

        await().atMost(SECONDS).untilAsserted(() -> projects.require(PROJECT));
    }

    @Test
    @DisplayName("a permission edit leaves the pool alone")
    void aRoutineChange_keepsThePool() throws Exception {
        projects.require(PROJECT);
        int before = vaultReads.get();
        suspended.set(true);

        publish("{\"projectId\":\"proj-1\",\"kind\":\"permission\",\"op\":\"update\"}");
        publish("{\"projectId\":\"proj-1\",\"kind\":\"schema\",\"op\":\"update\"}");
        // The marker proves the two events above were handled: it is the first that evicts.
        publish(SUSPENSION);
        await().atMost(SECONDS).untilAsserted(() ->
                assertThatThrownBy(() -> projects.require(PROJECT)).isInstanceOf(UnknownProjectException.class));

        assertThat(vaultReads.get() - before)
                .as("only the suspension made the engine read the vault again").isEqualTo(1);
    }
}
