package io.github.excalibase.schema;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.postgres.PostgresDialect;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A subscription opens only on a database whose change stream is sound, and the refusal says why. */
class ChangeStreamChecksTest {

    private static final ProbeRunner PROBES = (sql, params) -> true;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-30T10:00:00Z"));
    private final ChangeStreamChecks checks = new ChangeStreamChecks(now::get);

    @Test
    void aSoundStreamIsAccepted() {
        assertThatCode(() -> checks.require("proj-a", dialectWith(List.of()), PROBES)).doesNotThrowAnyException();
    }

    @Test
    void everyProblemIsNamedInTheRefusal() {
        SqlDialect broken = dialectWith(List.of("binlog_format must be ROW", "log_bin is off"));

        assertThatThrownBy(() -> checks.require("proj-a", broken, PROBES))
                .isInstanceOf(ChangeStreamUnavailableException.class)
                .hasMessageStartingWith("realtime_unavailable")
                .hasMessageContaining("binlog_format must be ROW")
                .hasMessageContaining("log_bin is off");
    }

    @Test
    void aServerThatCannotBeAskedIsRefusedNotTrusted() {
        ProbeRunner down = (sql, params) -> {
            throw new IllegalStateException("connection refused");
        };

        CountingDialect dialect = new CountingDialect(new AtomicInteger());

        assertThatThrownBy(() -> checks.require("proj-a", dialect, down))
                .isInstanceOf(ChangeStreamUnavailableException.class)
                .hasMessageContaining("could not be read");
    }

    @Test
    void aSoundAnswerIsRememberedForAMinuteAndThenAskedAgain() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked);

        checks.require("proj-a", dialect, PROBES);
        checks.require("proj-a", dialect, PROBES);
        assertThat(asked).hasValue(1);

        now.set(now.get().plus(Duration.ofSeconds(61)));
        checks.require("proj-a", dialect, PROBES);
        assertThat(asked).hasValue(2);
    }

    @Test
    void aRefusalIsNeverRememberedSoTheFixTakesEffectAtOnce() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked) {
            @Override
            public List<String> changeStreamProblems(ProbeRunner probes) {
                return asked.incrementAndGet() == 1 ? List.of("binlog_format must be ROW") : List.of();
            }
        };

        assertThatThrownBy(() -> checks.require("proj-a", dialect, PROBES))
                .isInstanceOf(ChangeStreamUnavailableException.class);
        assertThatCode(() -> checks.require("proj-a", dialect, PROBES)).doesNotThrowAnyException();
    }

    @Test
    void oneProjectsAnswerIsNotAnothers() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked);

        checks.require("proj-a", dialect, PROBES);
        checks.require("proj-b", dialect, PROBES);

        assertThat(asked).hasValue(2);
    }

    @Test
    void theAnswersKeptAreBoundedAndAnExpiredOneMakesRoom() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked);
        for (int project = 0; project < 12_000; project++) {
            checks.require("proj-" + project, dialect, PROBES);
        }
        assertThat(checks.remembered()).isEqualTo(10_000);

        now.set(now.get().plus(Duration.ofSeconds(61)));
        checks.require("proj-late", dialect, PROBES);
        assertThat(checks.remembered()).isEqualTo(1);
    }

    @Test
    void aProjectThatDidNotFitIsAskedEveryTimeNeverTrusted() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked);
        for (int project = 0; project < 10_000; project++) {
            checks.require("proj-" + project, dialect, PROBES);
        }
        int before = asked.get();

        checks.require("proj-extra", dialect, PROBES);
        checks.require("proj-extra", dialect, PROBES);

        assertThat(asked.get() - before).isEqualTo(2);
    }

    @Test
    void forgettingAProjectAsksItAgain() {
        AtomicInteger asked = new AtomicInteger();
        SqlDialect dialect = new CountingDialect(asked);
        checks.require("proj-a", dialect, PROBES);

        checks.forget("proj-a");
        checks.require("proj-a", dialect, PROBES);

        assertThat(asked).hasValue(2);
    }

    private static SqlDialect dialectWith(List<String> problems) {
        SqlDialect dialect = mock(SqlDialect.class);
        when(dialect.changeStreamProblems(any())).thenReturn(problems);
        return dialect;
    }

    /** Counts how often the database is asked; the questions themselves are the real default (none). */
    private static class CountingDialect extends PostgresDialect {
        private final AtomicInteger asked;

        CountingDialect(AtomicInteger asked) {
            this.asked = asked;
        }

        @Override
        public List<String> changeStreamProblems(ProbeRunner probes) {
            asked.incrementAndGet();
            probes.exists("SELECT 1", Map.of());
            return List.of();
        }
    }
}
