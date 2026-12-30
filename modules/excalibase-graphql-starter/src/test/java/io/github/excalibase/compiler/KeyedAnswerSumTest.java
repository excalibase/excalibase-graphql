package io.github.excalibase.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Writes that each answer under the limit are refused once their rows pass it together, before the next one runs. */
class KeyedAnswerSumTest {

    private static final String ROWS = "\"" + "x".repeat(400) + "\"";

    private static final class Bounded extends JdbcTemplate implements BoundedAnswers {
        @Override
        public long maxAnswerBytes() {
            return 1000;
        }
    }

    private final NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(new Bounded());
    private final List<Integer> ran = new ArrayList<>();

    private KeyedWrite write(int number) {
        return (template, represent, changed) -> {
            ran.add(number);
            return represent ? ROWS : null;
        };
    }

    private static void assertTooLarge(Runnable run) {
        assertThatThrownBy(run::run).isInstanceOfSatisfying(DataErrorException.class, KeyedAnswerSumTest::assertCode);
    }

    private static void assertCode(DataErrorException refused) {
        assertThat(refused.error().code()).isEqualTo(DataError.RESULT_TOO_LARGE);
    }

    private String mutate(int fields) {
        List<TwoPhaseWrites.Entry> entries = new ArrayList<>();
        for (int i = 1; i <= fields; i++) {
            entries.add(new TwoPhaseWrites.Entry("m" + i, new KeyedTableWrite("t", Set.of(), write(i))));
        }
        var compiled = SqlCompiler.CompiledQuery.twoPhase(new TwoPhaseWrites(entries), Map.of());
        return new KeyedMutationExecutor("MySQL") {
        }.execute(compiled, new MapSqlParameterSource(), jdbc);
    }

    @Test
    void rootFieldsThatTogetherPassTheLimit_stopAtTheOneThatPassedIt() {
        assertTooLarge(() -> mutate(9));

        assertThat(ran).containsExactly(1, 2, 3);
    }

    @Test
    void rootFieldsUnderTheLimit_areAllAnswered() {
        assertThat(mutate(2)).contains("m1", "m2");
    }

    @Test
    void theRowsOfOneFieldsManyWrites_areAddedUpAsTheyCome() {
        KeyedWrite all = KeyedWrites.all(List.of(write(1), write(2), write(3), write(4)));

        assertTooLarge(() -> all.run(jdbc, true));

        assertThat(ran).containsExactly(1, 2, 3);
    }

    @Test
    void writesThatAnswerNoRows_areNotAddedUp() {
        KeyedWrites.all(List.of(write(1), write(2), write(3), write(4))).run(jdbc, false);

        assertThat(ran).containsExactly(1, 2, 3, 4);
    }
}
