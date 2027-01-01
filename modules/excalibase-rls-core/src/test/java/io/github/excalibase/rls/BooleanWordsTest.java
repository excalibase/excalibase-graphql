package io.github.excalibase.rls;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BooleanWordsTest {

    @ParameterizedTest
    @ValueSource(strings = {"true", "t", "yes", "y", "on", "1", "TRUE", "Yes", " t ", "ON"})
    void readsTheTrueWords(String text) {
        assertThat(BooleanWords.read(text)).contains(true);
        assertThat(BooleanWords.parse(text)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "f", "no", "n", "off", "0", "FALSE", "No", " f ", "Off"})
    void readsTheFalseWords(String text) {
        assertThat(BooleanWords.read(text)).contains(false);
        assertThat(BooleanWords.parse(text)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "2", "-1", "10", "1.0", "tr", "yess", "o", "nope", "abc", "NaN", "{\"1\"}"})
    void anyOtherTextIsNotABoolean(String text) {
        assertThat(BooleanWords.read(text)).isEmpty();
        assertThatThrownBy(() -> BooleanWords.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullIsNotABoolean() {
        assertThat(BooleanWords.read(null)).isEmpty();
        assertThatThrownBy(() -> BooleanWords.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
