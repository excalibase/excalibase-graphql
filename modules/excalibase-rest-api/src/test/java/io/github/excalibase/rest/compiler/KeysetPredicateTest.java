package io.github.excalibase.rest.compiler;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.compiler.KeysetPredicate;
import io.github.excalibase.compiler.KeysetPredicate.Key;
import io.github.excalibase.mysql.MysqlDialect;
import io.github.excalibase.postgres.PostgresDialect;
import io.github.excalibase.sqlite.SqliteDialect;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KeysetPredicateTest {

    @Test
    void nullPlacementFollowsEachDatabasesDefault() {
        // Postgres sorts NULLs above every value; MySQL and SQLite below. A placement the client gives wins.
        assertPlacement(new PostgresDialect(), true, false);
        assertPlacement(new MysqlDialect(), false, true);
        assertPlacement(new SqliteDialect(), false, true);
        for (SqlDialect dialect : List.of(new PostgresDialect(), new MysqlDialect(), new SqliteDialect())) {
            for (boolean descending : List.of(false, true)) {
                assertThat(Key.of("c", descending, "NULLS FIRST", dialect).nullsLast()).isFalse();
                assertThat(Key.of("c", descending, "NULLS LAST", dialect).nullsLast()).isTrue();
            }
        }

        // Past a value with NULLs last: the NULL rows still follow. Past a NULL with NULLs first: every value follows.
        List<Key> nullsLast = List.of(new Key("c", false, true), new Key("id", false, true));
        assertThat(KeysetPredicate.past(nullsLast, List.of(5, 1), column -> column, (column, value) -> "?"))
                .isEqualTo("(((c > ? OR c IS NULL)) OR (c = ? AND (id > ? OR id IS NULL)))");
        List<Key> nullsFirst = List.of(new Key("c", true, false), new Key("id", true, false));
        assertThat(KeysetPredicate.past(nullsFirst, Arrays.asList(null, 4), column -> column, (column, value) -> "?"))
                .isEqualTo("((c IS NOT NULL) OR (c IS NULL AND id < ?))");
        assertThat(KeysetPredicate.past(List.of(new Key("c", false, true)), Arrays.asList((Object) null),
                column -> column, (column, value) -> "?")).isEqualTo("1 = 0");
    }

    private static void assertPlacement(SqlDialect dialect, boolean ascending, boolean descending) {
        assertThat(Key.of("c", false, null, dialect).nullsLast()).as(dialect.databaseName() + " asc").isEqualTo(ascending);
        assertThat(Key.of("c", true, null, dialect).nullsLast()).as(dialect.databaseName() + " desc").isEqualTo(descending);
    }
}
