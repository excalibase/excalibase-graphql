package io.github.excalibase.config.datasource;

import io.github.excalibase.errors.DataError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SleepingDatabasesTest {

    private static final String PROJECT = "proj-a";

    private final List<String> asked = new ArrayList<>();
    private final AtomicReference<WakeOutcome> answer = new AtomicReference<>(WakeOutcome.AWAKE);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-19T00:00:00Z"));
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };
    private final SleepingDatabases sleeping = new SleepingDatabases(project -> {
        asked.add(project);
        return answer.get();
    }, clock);

    private void pass(Duration time) {
        now.updateAndGet(then -> then.plus(time));
    }

    @Test
    @DisplayName("a database that was woken is worth one more connection")
    void awake_retries() {
        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.RETRY);
        assertThat(asked).containsExactly(PROJECT);
    }

    @Test
    @DisplayName("a database that is waking answers 'database is waking' with a Retry-After, never a hang")
    void waking_refusesWithTheWakingError() {
        answer.set(WakeOutcome.WAKING);

        assertThatThrownBy(() -> sleeping.afterConnectFailure(PROJECT))
                .isInstanceOfSatisfying(DatabaseWakingException.class, e -> {
                    assertThat(e.error().code()).isEqualTo(DataError.DATABASE_WAKING);
                    assertThat(e.error().retryAfterSeconds()).isPresent();
                });
    }

    @Test
    @DisplayName("while a wake is under way later requests fail at once, without a connection or another ask")
    void waking_failsFastWithoutAskingAgain() {
        answer.set(WakeOutcome.WAKING);
        assertThatThrownBy(() -> sleeping.afterConnectFailure(PROJECT)).isInstanceOf(DatabaseWakingException.class);
        pass(Duration.ofSeconds(1));

        assertThatThrownBy(() -> sleeping.refuseWhileWaking(PROJECT)).isInstanceOf(DatabaseWakingException.class);
        assertThatThrownBy(() -> sleeping.afterConnectFailure(PROJECT)).isInstanceOf(DatabaseWakingException.class);
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("once the wait is over the next failure asks again, and a woken database is retried")
    void wakingEnds_asksAgain() {
        answer.set(WakeOutcome.WAKING);
        assertThatThrownBy(() -> sleeping.afterConnectFailure(PROJECT)).isInstanceOf(DatabaseWakingException.class);
        pass(Duration.ofSeconds(4));
        answer.set(WakeOutcome.AWAKE);

        sleeping.refuseWhileWaking(PROJECT);
        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.RETRY);
        assertThat(asked).hasSize(2);
    }

    @Test
    @DisplayName("a database that is not asleep is down for some other reason: its own error stands, and it is not asked about again at once")
    void notAsleep_givesUpAndDoesNotHammer() {
        answer.set(WakeOutcome.NOT_ASLEEP);

        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(asked).hasSize(1);
        pass(Duration.ofSeconds(6));
        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(asked).hasSize(2);
    }

    @Test
    @DisplayName("a control plane that cannot be asked leaves the connection error as it was")
    void unavailable_givesUp() {
        answer.set(WakeOutcome.UNAVAILABLE);

        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
    }

    @Test
    @DisplayName("a woken database whose retry failed too is not woken again for a few seconds")
    void awakeThenStillDown_doesNotAskAgainAtOnce() {
        sleeping.afterConnectFailure(PROJECT);

        assertThat(sleeping.afterConnectFailure(PROJECT)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("each project is its own: another project's wake does not refuse this one")
    void projectsAreIndependent() {
        answer.set(WakeOutcome.WAKING);
        assertThatThrownBy(() -> sleeping.afterConnectFailure(PROJECT)).isInstanceOf(DatabaseWakingException.class);

        sleeping.refuseWhileWaking("proj-b");
        assertThat(asked).containsExactly(PROJECT);
    }

    // A pool left to find out that its database sleeps waits its whole connection bound (10 s); a refused dial is known at once.

    private static final DialTarget TARGET = new DialTarget("db.example", 5432);
    private final List<String> dialed = new ArrayList<>();
    private final AtomicReference<Boolean> refuses = new AtomicReference<>(true);

    private SleepingDatabases probing() {
        return new SleepingDatabases(project -> {
            asked.add(project);
            return answer.get();
        }, (host, port) -> {
            dialed.add(host + ":" + port);
            return refuses.get();
        }, clock);
    }

    @Test
    @DisplayName("a pool quiet for a while whose address refuses the dial asks provisioning before it waits for a connection")
    void aQuietPoolWhoseDatabaseRefuses_asksFirst() {
        SleepingDatabases probing = probing();
        probing.served(PROJECT);
        pass(Duration.ofSeconds(30));

        assertThat(probing.beforeConnect(PROJECT, TARGET)).isEqualTo(SleepingDatabases.Next.RETRY);
        assertThat(dialed).containsExactly("db.example:5432");
        assertThat(asked).containsExactly(PROJECT);
    }

    @Test
    @DisplayName("a pool that served a moment ago is not dialled: a busy pool pays nothing")
    void aBusyPool_isNotProbed() {
        SleepingDatabases probing = probing();
        probing.served(PROJECT);
        pass(Duration.ofSeconds(2));

        assertThat(probing.beforeConnect(PROJECT, TARGET)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(dialed).isEmpty();
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("an address that answers the dial, or only times out, is left to the pool and provisioning is not asked")
    void anAddressThatIsNotRefusing_isLeftToThePool() {
        SleepingDatabases probing = probing();
        refuses.set(false);

        assertThat(probing.beforeConnect(PROJECT, TARGET)).isEqualTo(SleepingDatabases.Next.GIVE_UP);
        assertThat(dialed).hasSize(1);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("a refused dial of a database provisioning says is waking answers 'database is waking' at once")
    void aRefusedDialOfAWakingDatabase_answersWaking() {
        answer.set(WakeOutcome.WAKING);

        assertThatThrownBy(() -> probing().beforeConnect(PROJECT, TARGET)).isInstanceOf(DatabaseWakingException.class);
    }
}
