package io.github.excalibase.config;

import io.github.excalibase.SqlDialect;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An engine told to serve realtime refuses to start on a database whose change stream would stay silent. */
class ChangeStreamStartupGuardTest {

    private static SqlDialect dialectWith(List<String> problems) {
        SqlDialect dialect = mock(SqlDialect.class);
        when(dialect.changeStreamProblems(any())).thenReturn(problems);
        return dialect;
    }

    @Test
    void aMisconfiguredServerStopsTheStartWithEveryReason() {
        SqlDialect dialect = dialectWith(List.of("binlog_format must be ROW", "log_bin is off"));

        assertThatThrownBy(() -> ChangeStreamStartupGuard.check(true, dialect, (sql, params) -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binlog_format must be ROW")
                .hasMessageContaining("log_bin is off")
                .hasMessageContaining("app.nats.enabled");
    }

    @Test
    void aSoundServerStarts() {
        assertThatCode(() -> ChangeStreamStartupGuard.check(true, dialectWith(List.of()), (sql, params) -> true))
                .doesNotThrowAnyException();
    }

    @Test
    void withoutRealtimeNothingIsAsked() {
        SqlDialect dialect = dialectWith(List.of("binlog_format must be ROW"));

        assertThatCode(() -> ChangeStreamStartupGuard.check(false, dialect, (sql, params) -> true))
                .doesNotThrowAnyException();
    }

    @Test
    void aDatabaseDownAtStartDoesNotStopTheStart() {
        SqlDialect dialect = mock(SqlDialect.class);
        when(dialect.changeStreamProblems(any())).thenThrow(new IllegalStateException("connection refused"));

        assertThatCode(() -> ChangeStreamStartupGuard.check(true, dialect, (sql, params) -> true))
                .doesNotThrowAnyException();
    }
}
