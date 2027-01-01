package io.github.excalibase.compiler;

import graphql.language.Value;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** EXC-1450: which literals of a variable are made once for all the fields that use it. */
class BoundValuesKeptLiteralTest {

    /** Whether the second use of a variable gets the very object the first one got. */
    private static boolean kept(Object variable) {
        return BoundValues.counted(true, Long.MAX_VALUE, 0, Map.of("w", variable), () -> {
            Value<?> first = BoundValues.literalOf("w", () -> FilterBuilder.literal(variable));
            return first == BoundValues.literalOf("w", () -> FilterBuilder.literal(variable));
        });
    }

    @Test
    void manyFiltersInAnOrAreNotKept() {
        List<Object> filters = IntStream.range(0, 3_500).<Object>mapToObj(i -> Map.of("qty", Map.of("eq", i))).toList();
        assertThat(kept(Map.of("or", filters))).isFalse();
    }

    @Test
    void aLongListIsKeptWhereverItStands() {
        Map<String, Object> ids = Map.of("id", Map.of("in", IntStream.range(0, 5_000).boxed().toList()));
        assertThat(kept(ids)).isTrue();
        assertThat(kept(Map.of("or", List.of(Map.of("id", Map.of("eq", 7)), ids)))).isTrue();
    }

    @Test
    void anEmptyListIsNotKept() {
        assertThat(kept(Map.of("id", Map.of("in", List.of())))).isFalse();
    }
}
