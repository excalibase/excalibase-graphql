package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.http.Together;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.service.VaultCredentialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A control plane that takes the connection and never answers is treated as one that refuses it: the last good pool
 * is served for ten minutes since its last good check, and no request waits behind another for the answer.
 */
class SilentControlPlaneStatusCheckTest {

    private static final String PROJECT = "app-a";
    private static final Duration STATUS_TTL = Duration.ofMinutes(1);
    private static final Duration NOT_HELD = Duration.ofSeconds(2);
    /** One read's timeout and some room: a caller that waited in a line behind another takes twice the timeout. */
    private static final Duration ONE_TIMEOUT = Duration.ofSeconds(15);
    private static final int CALLERS = 50;
    private static final String RECORD =
            "{\"host\":\"localhost\",\"port\":\"5432\",\"database\":\"app_db\",\"username\":\"u\",\"password\":\"p\"}";

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T00:00:00Z"));
    private final List<String> unavailable = new CopyOnWriteArrayList<>();
    private FakeControlPlane controlPlane;
    private DynamicDataSourceManager manager;

    @BeforeEach
    void wire() throws IOException {
        controlPlane = new FakeControlPlane();
        controlPlane.answers(200, RECORD);
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        manager = new DynamicDataSourceManager(new VaultCredentialService(controlPlane.url(), "token"),
                creds -> lazyPool(), Duration.ofHours(1), Duration.ofSeconds(1), type -> { }, clock, STATUS_TTL);
        manager.onProjectUnavailable(unavailable::add);
    }

    @AfterEach
    void stop() {
        manager.destroy();
        controlPlane.close();
    }

    private DataSource openedThenDue(Duration later) {
        DataSource opened = manager.getDataSource("org", PROJECT);
        now.updateAndGet(at -> at.plus(later));
        return opened;
    }

    @Test
    @DisplayName("the request that finds the status check due does not wait for a silent control plane")
    void firstRequestAfterTheTtl_isNotHeld() {
        DataSource opened = openedThenDue(Duration.ofSeconds(61));
        controlPlane.silent();

        List<Together.Call> calls = Together.call(1,
                () -> assertThat(manager.getDataSource("org", PROJECT)).isSameAs(opened));

        assertThat(calls).isNotEmpty().allSatisfy(call -> assertThat(call.took()).isLessThan(NOT_HELD));
    }

    @Test
    @DisplayName("50 requests at once make one check, and none waits in a line behind it")
    void requestsTogether_shareOneCheck() {
        openedThenDue(Duration.ofSeconds(61));
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, () -> manager.getDataSource("org", PROJECT));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isNull();
            assertThat(call.took()).isLessThan(NOT_HELD);
        });
        assertThat(controlPlane.asked()).as("the opening read and one check").isEqualTo(2);
    }

    @Test
    @DisplayName("ten minutes after the last good check the project is refused, all callers on one read")
    void pastTenMinutes_isRefused() {
        openedThenDue(Duration.ofMinutes(11));
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, () -> manager.getDataSource("org", PROJECT));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isInstanceOf(VaultCredentialException.class);
            assertThat(call.took()).isLessThan(ONE_TIMEOUT);
        });
        assertThat(manager.isCached(PROJECT)).isFalse();
        assertThat(controlPlane.asked()).isEqualTo(2);
    }

    @Test
    @DisplayName("a project never seen gets no answer without a check, and its callers share the one read")
    void neverSeen_isRefused() {
        controlPlane.silent();

        List<Together.Call> calls = Together.call(CALLERS, () -> manager.getDataSource("org", PROJECT));

        assertThat(calls).isNotEmpty().allSatisfy(call -> {
            assertThat(call.failure()).isInstanceOf(VaultCredentialException.class);
            assertThat(call.took()).isLessThan(ONE_TIMEOUT);
        });
        assertThat(manager.isCached(PROJECT)).isFalse();
        assertThat(controlPlane.asked()).isEqualTo(1);
    }

    @Test
    @DisplayName("when the control plane is back, the next check uses its answer")
    void backAgain_theNextCheckUsesIt() {
        openedThenDue(Duration.ofSeconds(61));
        controlPlane.silent();
        manager.getDataSource("org", PROJECT);
        await().atMost(ONE_TIMEOUT).until(() -> manager.statusChecksInFlight() == 0);

        controlPlane.answers(423, "");

        assertThatThrownBy(() -> manager.getDataSource("org", PROJECT)).isInstanceOf(ProjectPausedException.class);
        assertThat(manager.isCached(PROJECT)).isFalse();
    }

    @Test
    @DisplayName("an answer that comes after the caller stopped waiting still closes a deleted or suspended project")
    void lateAnswerAboutTheProject_isApplied() {
        openedThenDue(Duration.ofSeconds(61));
        controlPlane.answersAfter(Duration.ofSeconds(3), 404, "");

        manager.getDataSource("org", PROJECT);

        await().atMost(Duration.ofSeconds(10)).until(() -> !manager.isCached(PROJECT));
        assertThat(unavailable).containsExactly(PROJECT);
        assertThatThrownBy(() -> manager.getDataSource("org", PROJECT)).isInstanceOf(UnknownProjectException.class);
    }

    @Test
    @DisplayName("a check answered after its project was evicted records nothing about the new pool")
    void answerAfterAnEvict_isDropped() {
        openedThenDue(Duration.ofSeconds(61));
        controlPlane.answersAfter(Duration.ofSeconds(3), 200, RECORD);
        manager.getDataSource("org", PROJECT);

        manager.evictNow(PROJECT);
        controlPlane.answers(423, "");

        assertThatThrownBy(() -> manager.getDataSource("org", PROJECT)).isInstanceOf(ProjectPausedException.class);
        await().pollDelay(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(manager.dialTarget(PROJECT)).isEmpty();
    }

    @Test
    @DisplayName("an answer that stops after its headers ends like one that never started")
    void stalledBody_endsTheCheck() {
        openedThenDue(Duration.ofSeconds(61));
        controlPlane.stallsAfterHeaders();

        manager.getDataSource("org", PROJECT);

        await().atMost(ONE_TIMEOUT).until(() -> manager.statusChecksInFlight() == 0);
    }

    private static HikariDataSource lazyPool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/none");
        config.setUsername("u");
        config.setPassword("p");
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }
}
