package io.github.excalibase.service;

import io.github.excalibase.compiler.MutationSequence;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Several writes get, together, the time one statement would: each alone under it is not enough. */
class MutationSequenceTimeLimitIntegrationTest {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @BeforeAll
    static void start() {
        postgres.start();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    private static MutationSequence.Statement sleep(String key, double seconds) {
        return new MutationSequence.Statement(key, "SELECT '1' FROM pg_sleep(" + seconds + ")");
    }

    private static String run(Duration limit, MutationSequence.Step... steps) throws Exception {
        try (Connection connection = postgres.createConnection("")) {
            return new MutationSequenceRunner(connection, Map.of(), 1_000, limit)
                    .run(new MutationSequence(List.of(steps)));
        }
    }

    @Test
    void statementsWithinTheLimitTogether_allRun() throws Exception {
        assertThat(run(Duration.ofSeconds(5), sleep("a", 0.1), sleep("b", 0.1))).isEqualTo("{\"a\":1,\"b\":1}");
    }

    @Test
    void aStatementRunningPastWhatIsLeft_isCancelled() {
        Duration limit = Duration.ofSeconds(2);
        MutationSequence.Statement first = sleep("a", 1.2);
        MutationSequence.Statement second = sleep("b", 1.8);

        assertThatThrownBy(() -> run(limit, first, second))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("57014"));
    }

    @Test
    void noStatementStarts_onceTheTimeIsSpent() {
        Duration limit = Duration.ofMillis(100);
        MutationSequence.Statement first = sleep("a", 0.3);
        MutationSequence.Statement second = sleep("b", 0);

        assertThatThrownBy(() -> run(limit, first, second))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("57014"));
    }
}
