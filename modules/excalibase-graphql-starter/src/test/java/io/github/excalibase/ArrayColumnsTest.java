package io.github.excalibase;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The one judgement GraphQL and REST share: an array value that, as the literal it binds as, holds no element. */
class ArrayColumnsTest {

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "{{}}", "[[]]", " [ [ ], [ ] ] ", "{{},{}}", "[[[]]]"})
    void aValueOfEmptyListsOnly_holdsNoElement(String value) {
        assertThat(ArrayColumns.holdsNoElement(value)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{a}", "[\"a\"]", "[[\"\"]]", "[null]", "{NULL}", "[[],[\"a\"]]", "{{},{b}}"})
    void aValueWithAnElement_holdsOne(String value) {
        assertThat(ArrayColumns.holdsNoElement(value)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void aListHoldingOnlyEmptyLists_holdsNoElement() {
        assertThat(ArrayColumns.holdsNoElement(List.of(List.of(), List.of()))).isTrue();
        assertThat(ArrayColumns.holdsNoElement(List.of(List.of("a")))).isFalse();
        assertThat(ArrayColumns.holdsNoElement(null)).isFalse();
    }
}
