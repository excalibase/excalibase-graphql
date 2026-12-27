package io.github.excalibase.permissions;

import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.rls.PolicyChangeSubscriber;
import io.github.excalibase.rls.ProjectSockets;
import io.github.excalibase.security.TokenFileSource;
import io.github.excalibase.security.UnknownProjectException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.ConnectionListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * An evict is one step: nobody who asks after it returned gets what it dropped. And a caller reads at most once
 * more, so events that keep arriving cannot keep it waiting. Every gap is held open by the test itself.
 */
class EvictGapAndWaitTest {

    private static final long TTL_MS = 30_000;

    private final AtomicLong now = new AtomicLong(1_000);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<String> told = new CopyOnWriteArrayList<>();
    private final CountDownLatch first = new CountDownLatch(1);
    private final CountDownLatch second = new CountDownLatch(1);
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
                new PermissionCachePolicy(TTL_MS, 300_000, 1_000), now::get, meters);
        provider.onChange((project, version) -> told.add("changed to " + version));
    }

    @AfterEach
    void stop() {
        controlPlane.close();
    }

    private long version() {
        return provider.permissionsFor("proj1").version();
    }

    private static <T> Thread start(FutureTask<T> task) {
        return Thread.ofPlatform().daemon().start(task);
    }

    private static <T> T got(FutureTask<T> task) throws Exception {
        return task.get(20, TimeUnit.SECONDS);
    }

    private static void awaitState(Thread thread, Thread.State state) {
        await().until(() -> thread.getState() == state);
    }

    private double failures() {
        Counter failed = meters.find(ProvisioningPermissionProvider.FETCH_FAILED_METRIC).counter();
        return failed == null ? 0 : failed.count();
    }

    private static Field field(String name) throws Exception {
        Field field = ProvisioningPermissionProvider.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** Stops the marked thread just before it takes anything out of the cache, until the test lets it go. */
    private final class Gap {
        private final CountDownLatch inside = new CountDownLatch(1);
        private final CountDownLatch go = new CountDownLatch(1);
        private final AtomicBoolean passed = new AtomicBoolean();
        private volatile Thread held;

        @SuppressWarnings("unchecked")
        Gap() throws Exception {
            Field cache = field("cache");
            cache.set(provider, new ConcurrentHashMap<Object, Object>((Map<Object, Object>) cache.get(provider)) {
                @Override
                public Object remove(Object key) {
                    hold();
                    return super.remove(key);
                }

                @Override
                public void clear() {
                    hold();
                    super.clear();
                }
            });
        }

        private void hold() {
            if (Thread.currentThread() != held || passed.get()) {
                return;
            }
            inside.countDown();
            try {
                go.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            passed.set(true);
        }

        /** Runs {@code evict} into the gap, lets a request in beside it, then lets the evict finish. */
        Thread requestDuring(Runnable evict) throws Exception {
            Thread evictor = Thread.ofPlatform().daemon().unstarted(evict);
            held = evictor;
            evictor.start();
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            int asked = controlPlane.asked();
            Thread reader = start(new FutureTask<>(EvictGapAndWaitTest.this::version));
            await().until(() -> reader.getState() == Thread.State.BLOCKED || controlPlane.asked() > asked);
            go.countDown();
            await().until(passed::get);
            return evictor;
        }
    }

    private void anExpiredCopyAndAFailingPlatform() {
        version();
        now.addAndGet(TTL_MS + 1);
        controlPlane.answersWhen(first, 500, "");
    }

    private void evict(boolean all) {
        if (all) {
            provider.evictAll();
        } else {
            provider.evict("proj1");
        }
    }

    @ParameterizedTest(name = "evictAll={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a request after the evict returned never gets the dropped copy, also with the platform failing")
    void requestAfterTheEvictReturned(boolean all) throws Exception {
        anExpiredCopyAndAFailingPlatform();

        new Gap().requestDuring(() -> evict(all)).join(10_000);
        FutureTask<Long> later = new FutureTask<>(this::version);
        awaitState(start(later), Thread.State.WAITING);
        first.countDown();

        assertThatThrownBy(() -> got(later)).hasCauseInstanceOf(PermissionsUnavailableException.class);
    }

    @ParameterizedTest(name = "reconnect={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("open sockets close when the rules cannot be read after a change event or a reconnect")
    void socketsCloseWhenTheRulesCannotBeRead(boolean reconnect) throws Exception {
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
                told.add("are " + version);
            }

            @Override
            public void closeForPermissionChange(String projectId) {
                told.add("close");
            }

            @Override
            public void closeProjectUnavailable(String projectId) {
                told.add("gone");
            }
        };
        PolicyChangeSubscriber subscriber = new PolicyChangeSubscriber(List.of(provider),
                new PermissionVersions(provider), sockets,
                new PolicyChangeSubscriber.NatsSettings(false, "", "", "", ""), provider::evictAll);
        Method reconnected = PolicyChangeSubscriber.class
                .getDeclaredMethod("connectionEvent", ConnectionListener.Events.class);
        reconnected.setAccessible(true);
        anExpiredCopyAndAFailingPlatform();

        Thread evictor = new Gap().requestDuring(() -> {
            if (reconnect) {
                try {
                    reconnected.invoke(subscriber, ConnectionListener.Events.RECONNECTED);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            } else {
                subscriber.evictFor("policies.proj1.changed",
                        "{\"kind\":\"permission\"}".getBytes(StandardCharsets.UTF_8));
            }
        });
        awaitState(evictor, Thread.State.WAITING);
        first.countDown();
        evictor.join(20_000);

        assertThat(told).containsExactly("close");
    }

    @Test
    @DisplayName("evictAll wins over a read that ends while the held projects are being listed")
    @SuppressWarnings("unchecked")
    void readEndsWhileEvictAllLists() throws Exception {
        AtomicInteger listed = new AtomicInteger();
        Thread test = Thread.currentThread();
        Runnable listing = () -> {
            if (Thread.currentThread() == test && listed.incrementAndGet() == 2) {
                first.countDown();
                await().until(() -> provider.readsInFlight() == 0);
            }
        };
        for (String name : List.of("cache", "inFlight")) {
            field(name).set(provider, new ConcurrentHashMap<Object, Object>() {
                @Override
                public KeySetView<Object, Object> keySet() {
                    listing.run();
                    return super.keySet();
                }
            });
        }
        controlPlane.answersWhen(first, 200, document(7));
        FutureTask<Long> waiting = new FutureTask<>(this::version);
        start(waiting);
        await().until(() -> controlPlane.asked() == 1);
        controlPlane.answers(200, document(8));

        provider.evictAll();

        assertThat(listed).hasValueGreaterThanOrEqualTo(2);
        assertThat(got(waiting)).isEqualTo(7);
        assertThat(version()).isEqualTo(8);
    }

    /** Two callers wait on a read; an evict drops it, and a second evict drops the read they make after it. */
    private List<FutureTask<Long>> twoCallersBothReadsDropped(int status, String body) {
        controlPlane.answersWhen(first, 200, document(7));
        List<FutureTask<Long>> callers = List.of(new FutureTask<>(this::version), new FutureTask<>(this::version));
        List<Thread> threads = new ArrayList<>();
        callers.forEach(caller -> threads.add(start(caller)));
        await().until(() -> controlPlane.asked() == 1);
        threads.forEach(thread -> awaitState(thread, Thread.State.WAITING));
        controlPlane.answersWhen(second, status, body);
        provider.evict("proj1");
        first.countDown();
        await().until(() -> controlPlane.asked() == 2);
        threads.forEach(thread -> awaitState(thread, Thread.State.WAITING));
        provider.evict("proj1");
        controlPlane.answers(200, document(9));
        second.countDown();
        return callers;
    }

    private void theAnswerWasNotKept() {
        assertThat(controlPlane.asked()).isEqualTo(2);
        assertThat(version()).isEqualTo(9);
        assertThat(controlPlane.asked()).isEqualTo(3);
        assertThat(told).isEmpty();
        assertThat(failures()).isZero();
    }

    @Test
    @DisplayName("dropped twice: the waiting callers get the second read's rules, which are not kept")
    void secondAnswerIsRules() throws Exception {
        for (FutureTask<Long> caller : twoCallersBothReadsDropped(200, document(8))) {
            assertThat(got(caller)).isEqualTo(8);
        }
        theAnswerWasNotKept();
    }

    @ParameterizedTest(name = "status={0} body={1}")
    @CsvSource({"500, ''", "403, ''", "200, ''", "200, '{\"projectId\":\"proj1\"}'", "200, '{\"projectId\":'"})
    @DisplayName("dropped twice: a failing, forbidden, empty, refused or cut off second answer fails the callers")
    void secondAnswerIsAFailure(int status, String body) {
        for (FutureTask<Long> caller : twoCallersBothReadsDropped(status, body)) {
            assertThatThrownBy(() -> got(caller)).hasCauseInstanceOf(PermissionsUnavailableException.class);
        }
        theAnswerWasNotKept();
    }

    @Test
    @DisplayName("dropped twice: no such project reaches the callers and is not remembered")
    void secondAnswerIsNoProject() {
        for (FutureTask<Long> caller : twoCallersBothReadsDropped(404, "")) {
            assertThatThrownBy(() -> got(caller)).hasCauseInstanceOf(UnknownProjectException.class);
        }
        theAnswerWasNotKept();
    }

    /** Events keep arriving until the caller has its answer; fails when the limit passes first. */
    private void evictUntilDone(FutureTask<Long> caller, Duration limit) {
        await().pollInSameThread().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(5)).atMost(limit)
                .until(() -> {
                    provider.evict("proj1");
                    return caller.isDone();
                });
    }

    @Test
    @DisplayName("events that keep arriving and a silent platform: nobody waits longer than two read timeouts")
    void stormOnASilentPlatform() throws Exception {
        controlPlane.silent();
        FutureTask<Long> caller = new FutureTask<>(this::version);
        start(caller);

        evictUntilDone(caller, Duration.ofSeconds(14));

        assertThat(caller).isDone();
        assertThatThrownBy(() -> got(caller)).hasCauseInstanceOf(PermissionsUnavailableException.class);
    }

    @Test
    @DisplayName("events that keep arriving and a slow platform: two reads, then an answer")
    void stormOnASlowPlatform() throws Exception {
        controlPlane.answersAfter(Duration.ofMillis(300), 200, document(7));
        FutureTask<Long> caller = new FutureTask<>(this::version);
        start(caller);
        await().until(() -> controlPlane.asked() == 1);

        evictUntilDone(caller, Duration.ofSeconds(10));

        assertThat(got(caller)).isEqualTo(7);
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("an outage hidden by events is counted by the first request after the last one")
    void outageIsCountedAfterTheLastEvent() {
        twoCallersBothReadsDropped(500, "").forEach(caller ->
                assertThatThrownBy(() -> got(caller)).hasCauseInstanceOf(PermissionsUnavailableException.class));
        assertThat(failures()).isZero();
        controlPlane.answers(500, "");

        assertThatThrownBy(this::version).isInstanceOf(PermissionsUnavailableException.class);

        assertThat(failures()).isEqualTo(1);
    }

    @Test
    @DisplayName("evictAll with nothing held does nothing, twice too")
    void evictAllOfNothing() {
        provider.evictAll();
        provider.evictAll();

        assertThat(version()).isEqualTo(7);
    }
}
