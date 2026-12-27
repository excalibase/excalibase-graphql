package io.github.excalibase.permissions;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.rls.PolicyChangeSubscriber;
import io.github.excalibase.rls.ProjectSockets;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.UnknownProjectException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A change event that arrives while the rules are being read wins over that read: what it brings back is neither
 * kept, announced nor handed to anyone still waiting, and it leaves the outage bookkeeping alone.
 */
class EvictDuringPermissionReadTest {

    private static final long TTL_MS = 30_000;
    private static final long MAX_STALE_MS = 300_000;
    private static final Duration SLOW = Duration.ofMillis(700);
    private static final Duration SLOWER = Duration.ofMillis(1_500);

    private final AtomicLong now = new AtomicLong(1_000);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<Long> announced = new ArrayList<>();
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
                new PermissionCachePolicy(TTL_MS, MAX_STALE_MS, 1_000), now::get, meters);
        provider.onChange((project, version) -> announced.add(version));
    }

    @AfterEach
    void stop() {
        controlPlane.close();
    }

    private long version() {
        return provider.permissionsFor("proj1").version();
    }

    /** A caller whose read has reached the control plane and is still unanswered. */
    private CompletableFuture<Long> callerOfAReadUnderWay() {
        int before = controlPlane.asked();
        CompletableFuture<Long> caller = CompletableFuture.supplyAsync(this::version);
        await().until(() -> controlPlane.asked() == before + 1);
        return caller;
    }

    private static long got(CompletableFuture<Long> caller) throws Exception {
        return caller.get(20, TimeUnit.SECONDS);
    }

    private void theOldReadEnds() {
        await().until(() -> provider.readsInFlight() == 0);
    }

    private double staleSeconds() {
        Gauge gauge = meters.find(ProvisioningPermissionProvider.STALE_SECONDS_METRIC).gauge();
        return gauge == null ? 0 : gauge.value();
    }

    private void nothingOfTheOldRulesRemains(CompletableFuture<Long> waiting, long expected) throws Exception {
        assertThat(version()).isEqualTo(expected);
        assertThat(got(waiting)).isEqualTo(expected);
        now.addAndGet(TTL_MS - 1_000);
        assertThat(version()).isEqualTo(expected);
    }

    @Test
    @DisplayName("evict: the waiting caller, the next one and one 29 s later all get the new rules")
    void evictDuringARead() throws Exception {
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        provider.evict("proj1");

        nothingOfTheOldRulesRemains(waiting, 8);
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("evictAll, after missed events, wins over a read under way too")
    void evictAllDuringARead() throws Exception {
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        provider.evictAll();

        nothingOfTheOldRulesRemains(waiting, 8);
    }

    @Test
    @DisplayName("two evicts during one caller's wait: only what was read after the last one counts")
    void twoEvicts() throws Exception {
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> first = callerOfAReadUnderWay();
        controlPlane.answersAfter(SLOW, 200, document(8));
        provider.evict("proj1");
        CompletableFuture<Long> second = callerOfAReadUnderWay();
        controlPlane.answers(200, document(9));

        provider.evict("proj1");

        nothingOfTheOldRulesRemains(first, 9);
        assertThat(got(second)).isEqualTo(9);
    }

    @Test
    @DisplayName("the old read ending before the new one does not put its rules in place")
    void oldReadEndsFirst() throws Exception {
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answersAfter(SLOWER, 200, document(8));
        provider.evict("proj1");
        CompletableFuture<Long> later = callerOfAReadUnderWay();

        assertThat(got(waiting)).isEqualTo(8);
        assertThat(got(later)).isEqualTo(8);
        assertThat(version()).isEqualTo(8);
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("an old read that fails leaves no outage behind and hands nobody the old copy")
    void oldReadFails() throws Exception {
        version();
        now.addAndGet(TTL_MS + 1);
        controlPlane.answersAfter(SLOWER, 500, "");
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        provider.evict("proj1");

        assertThat(version()).isEqualTo(8);
        assertThat(got(waiting)).isEqualTo(8);
        now.addAndGet(10_000);
        assertThat(staleSeconds()).isZero();
        Counter failed = meters.find(ProvisioningPermissionProvider.FETCH_FAILED_METRIC).counter();
        assertThat(failed).isNull();
    }

    @Test
    @DisplayName("an old read that never answers holds up no later caller, and its own gets the new rules")
    void oldReadNeverAnswers() throws Exception {
        version();
        now.addAndGet(TTL_MS + 1);
        controlPlane.silent();
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        provider.evict("proj1");

        assertThat(CompletableFuture.supplyAsync(this::version).get(2, TimeUnit.SECONDS)).isEqualTo(8);
        assertThat(got(waiting)).isEqualTo(8);
        theOldReadEnds();
        assertThat(version()).isEqualTo(8);
        assertThat(staleSeconds()).isZero();
    }

    @Test
    @DisplayName("an old read that finds no project does not drop what was read after the event")
    void oldReadFindsNoProject() throws Exception {
        controlPlane.answersAfter(SLOW, 404, "");
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        provider.evict("proj1");

        assertThat(version()).isEqualTo(8);
        assertThat(got(waiting)).isEqualTo(8);
        assertThat(version()).isEqualTo(8);
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("a project gone by the time of the event is unknown to the waiting caller too")
    void projectGoneDuringARead() {
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(404, "");

        provider.evict("proj1");

        assertThatThrownBy(() -> got(waiting)).hasCauseInstanceOf(UnknownProjectException.class);
        assertThatThrownBy(this::version).isInstanceOf(UnknownProjectException.class);
    }

    @Test
    @DisplayName("a project refused by the time of the event is served to nobody, and the outage stays counted")
    void projectSuspendedDuringARead() {
        controlPlane.answersAfter(SLOWER, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(403, "");

        provider.evict("proj1");

        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);
        assertThatThrownBy(() -> got(waiting)).hasCauseInstanceOf(PermissionsUnavailableException.class);
        now.addAndGet(10_000);
        assertThat(staleSeconds()).isEqualTo(10.0);
        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);
    }

    @Test
    @DisplayName("an old refused document does not start the refusal window of the new one")
    void oldDocumentRefused() throws Exception {
        controlPlane.answersAfter(SLOW, 200, "{\"projectId\":\"proj1\"}");
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));
        provider.evict("proj1");
        assertThat(version()).isEqualTo(8);
        assertThat(got(waiting)).isEqualTo(8);

        now.addAndGet(TTL_MS + 1);
        controlPlane.answers(200, "{\"projectId\":\"proj1\"}");

        assertThat(version()).isEqualTo(8);
    }

    @Test
    @DisplayName("a refresh made old by an event is never announced")
    void oldRefreshIsNotAnnounced() throws Exception {
        version();
        now.addAndGet(TTL_MS + 1);
        controlPlane.answersAfter(SLOWER, 200, document(8));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(9));

        provider.evict("proj1");

        assertThat(got(waiting)).isEqualTo(9);
        assertThat(announced).isEmpty();
    }

    @Test
    @DisplayName("the change event settles open sockets by the rules read after it")
    void socketsAreSettledByTheNewRules() throws Exception {
        List<Long> settled = new ArrayList<>();
        ProjectSockets sockets = new ProjectSockets() {
            @Override
            public boolean hasSockets(String projectId) {
                return true;
            }

            @Override
            public Set<String> projectsWithSockets() {
                return Set.of("proj1");
            }

            @Override
            public void permissionsAre(String projectId, long version) {
                settled.add(version);
            }

            @Override
            public void closeForPermissionChange(String projectId) {
                settled.add(-1L);
            }

            @Override
            public void closeProjectUnavailable(String projectId) {
                settled.add(-2L);
            }
        };
        PolicyChangeSubscriber subscriber = new PolicyChangeSubscriber(List.of(provider),
                new PermissionVersions(provider), sockets, false, "", "", "", "");
        controlPlane.answersAfter(SLOW, 200, document(7));
        CompletableFuture<Long> waiting = callerOfAReadUnderWay();
        controlPlane.answers(200, document(8));

        subscriber.evictFor("policies.proj1.changed", "{\"kind\":\"permission\"}".getBytes(StandardCharsets.UTF_8));

        assertThat(got(waiting)).isEqualTo(8);
        assertThat(settled).containsExactly(8L);
    }
}
