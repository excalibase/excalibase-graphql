package io.github.excalibase.postgres;

import io.github.excalibase.FilterCapabilities;
import io.github.excalibase.FilterColumnKind;
import io.github.excalibase.SqlDialect.JsonPredicate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresDialectCapabilitiesTest {

    private final PostgresDialect dialect = new PostgresDialect();

    @Test
    void postgresRunsEveryOperatorTheEngineKnows() {
        for (FilterColumnKind kind : FilterColumnKind.values()) {
            assertThat(dialect.filterCapabilities().operators(kind)).as(kind.name())
                    .isEqualTo(FilterCapabilities.known(kind));
        }
        assertThat(dialect.filterCapabilities().restOperators()).isEqualTo(FilterCapabilities.knownRest());
    }

    @Test
    void postgresRunsEveryOptionalFeature() {
        for (io.github.excalibase.DialectFeature feature : io.github.excalibase.DialectFeature.values()) {
            assertThat(dialect.supports(feature)).as(feature.name()).isTrue();
        }
    }

    @Test
    void keySetPredicatesKeepTheirArrayForm() {
        assertThat(dialect.jsonKeysPredicateSql(JsonPredicate.HAS_ALL_KEYS, "t.\"m\"",
                List.of(":k0", ":k1")))
                .contains("jsonb_exists_all(t.\"m\", ARRAY[:k0, :k1])");
    }

    @Test
    void castsTimeTypesToTheirColumnType() {
        for (String name : List.of("time", "timetz", "time without time zone", "time with time zone",
                "time(3) without time zone", "time(3) with time zone", "time(12) with time zone", "money")) {
            assertThat(dialect.paramCast(name)).as(name).isEqualTo("::" + name);
        }
    }

    @Test
    void leavesOtherNamesStartingWithTimeUncast() {
        for (String name : List.of("timeline", "time_slot", "times", "time(x) with time zone", "time(3)", "money_total", "moneys")) {
            assertThat(dialect.paramCast(name)).as(name).isEmpty();
        }
        assertThat(dialect.paramCast("timestamp without time zone")).isEqualTo("::timestamp without time zone");
        assertThat(dialect.paramCast("timestamp(3) with time zone")).isEqualTo("::timestamp(3) with time zone");
    }
}
