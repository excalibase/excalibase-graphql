package io.github.excalibase.compiler;

import graphql.language.Value;
import io.github.excalibase.SqlDialect;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/** EXC-1450: counting values and the limit on list items are a dialect's own choice. */
class BoundValuesDefaultsTest {

    @Test
    void aDialectIsCountedOnlyWhenItAsksForIt() {
        SqlDialect dialect = mock(SqlDialect.class, CALLS_REAL_METHODS);
        assertThat(dialect.countsBoundValues()).isFalse();
        assertThat(dialect.maxListItems()).isEqualTo(Long.MAX_VALUE);
        assertThat(dialect.sharedList(new SqlDialect.ListColumn("text", ""), List.of("a"))).isNull();
    }

    @Test
    void aVariableWithAListOfOneItemIsNotKept() {
        Map<String, Object> variables = Map.of("w", Map.of("id", Map.of("in", List.of(7))));
        boolean kept = BoundValues.counted(true, Long.MAX_VALUE, 0, variables, () -> {
            Value<?> first = BoundValues.literalOf("w", () -> FilterBuilder.literal(variables.get("w")));
            return first == BoundValues.literalOf("w", () -> FilterBuilder.literal(variables.get("w")));
        });
        assertThat(kept).isFalse();
    }
}
