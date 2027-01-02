package io.github.excalibase.compiler;

import io.github.excalibase.SqlDialect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Whether a keyed write must be undoable is asked once, before anything runs: a mutation of several fields as a whole,
 * a bulk write once for all its rows, and nothing at all for a write without a trial, a cap or a check.
 */
class KeyedUndoJudgementTest {

    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final JdbcOperations operations = mock(JdbcOperations.class);
    private final SqlDialect dialect = mock(SqlDialect.class, CALLS_REAL_METHODS);
    private final List<Collection<SqlDialect.Place>> asked = new ArrayList<>();
    private final KeyedWrites.Condition check = new KeyedWrites.Condition("x.`ok` = 1", Map.of());

    @BeforeEach
    void setUp() {
        when(jdbc.getJdbcOperations()).thenReturn(operations);
        when(dialect.quoteIdentifier(anyString())).thenAnswer(call -> "`" + call.getArgument(0) + "`");
    }

    private void cannotUndo(String table) {
        when(dialect.cannotUndo(any(), any())).thenAnswer(call -> {
            Collection<SqlDialect.Place> places = call.getArgument(1);
            asked.add(List.copyOf(places));
            return places.stream().map(SqlDialect.Place::table).filter(table::equals).findFirst();
        });
    }

    private KeyedWrites writes(String table, KeyedWrites.Condition rowCheck) {
        return new KeyedWrites(dialect, new KeyedWrites.Target(table, "`" + table + "`", "x", List.of("id"), false,
                "app"), null, rowCheck);
    }

    private KeyedWrite insert(String table, KeyedWrites.Condition rowCheck) {
        return writes(table, rowCheck).insert(List.of(new KeyedWrites.Insert("INSERT INTO `" + table + "` (id) VALUES (1)",
                Map.of(), Map.of("id", 1))), false);
    }

    private static SqlCompiler.CompiledQuery mutation(KeyedWrite... fields) {
        List<TwoPhaseWrites.Entry> entries = new ArrayList<>();
        for (int i = 0; i < fields.length; i++) {
            entries.add(new TwoPhaseWrites.Entry("f" + i, new KeyedTableWrite("t" + i, Set.of(), fields[i])));
        }
        return SqlCompiler.CompiledQuery.twoPhase(new TwoPhaseWrites(entries), Map.of());
    }

    private static KeyedMutationExecutor executor() {
        return new KeyedMutationExecutor("MySQL") { };
    }

    @Test
    void aMutationIsJudgedBeforeItsFirstFieldRuns() {
        cannotUndo("memo");
        SqlCompiler.CompiledQuery compiled = mutation(insert("memo", null), insert("notes", check));
        KeyedMutationExecutor executor = executor();
        MapSqlParameterSource params = new MapSqlParameterSource();

        assertThatThrownBy(() -> executor.execute(compiled, params, jdbc))
                .isInstanceOf(QueryRejectedException.class)
                .hasMessageContaining("memo").hasMessageContaining("InnoDB");
        assertThat(asked).containsExactly(List.of(new SqlDialect.Place("app", "memo"),
                new SqlDialect.Place("app", "notes")));
        verify(jdbc, never()).update(anyString(), any(MapSqlParameterSource.class), any());
        verifyNoInteractions(operations);
    }

    @Test
    void allJudgesItsRowsOnce() {
        cannotUndo("none");
        KeyedWrites table = writes("notes", check);
        KeyedWrite bulk = KeyedWrites.all(List.of(
                table.upsert(new KeyedWrites.Insert("INSERT 1", Map.of(), Map.of("id", 1)), null, check),
                table.upsert(new KeyedWrites.Insert("INSERT 2", Map.of(), Map.of("id", 2)), null, check),
                table.upsert(new KeyedWrites.Insert("INSERT 3", Map.of(), Map.of("id", 3)), null, check)));

        KeyedWrites.requireUndoable(operations, List.of(bulk), false);

        assertThat(asked).containsExactly(List.of(new SqlDialect.Place("app", "notes")));
    }

    @Test
    void anUncheckedWriteAsksNothing() {
        cannotUndo("memo");

        KeyedWrites.requireUndoable(operations, List.of(insert("memo", null), insert("other", null)), false);

        assertThat(asked).isEmpty();
        KeyedWrites.requireUndoable(operations, List.of(insert("other", null)), true);
        assertThat(asked).hasSize(1);
        List<KeyedWrite> memo = List.of(insert("memo", null));
        assertThatThrownBy(() -> KeyedWrites.requireUndoable(operations, memo, true))
                .isInstanceOf(QueryRejectedException.class);
    }

    @Test
    void aFailedQuestionWritesNothing() {
        when(dialect.cannotUndo(any(), any())).thenThrow(new QueryTimeoutException("catalog"));
        SqlCompiler.CompiledQuery compiled = mutation(insert("notes", check));
        KeyedMutationExecutor executor = executor();
        MapSqlParameterSource params = new MapSqlParameterSource();

        assertThatThrownBy(() -> executor.execute(compiled, params, jdbc))
                .isInstanceOf(QueryTimeoutException.class);
        verify(jdbc, never()).update(anyString(), any(MapSqlParameterSource.class), any());
        verifyNoInteractions(operations);
    }
}
