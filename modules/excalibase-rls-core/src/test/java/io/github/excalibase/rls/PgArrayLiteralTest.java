package io.github.excalibase.rls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Expected values were taken once from PostgreSQL 14 and 17, which agree on every input used here. */
class PgArrayLiteralTest {

    /** The text PostgreSQL writes for a {@code text[]} value, and that value. */
    static List<Arguments> writtenByPostgres() {
        return List.of(
                written("{a,b}", "a", "b"),
                written("{\"say \\\"hi\\\"\"}", "say \"hi\""),
                written("{\"back\\\\slash\"}", "back\\slash"),
                written("{\"a,b\"}", "a,b"),
                written("{\"{x}\"}", "{x}"),
                written("{\"\"}", ""),
                written("{\"NULL\"}", "NULL"),
                written("{\"null\"}", "null"),
                written("{NULL,a,NULL}", null, "a", null),
                written("{\" padded \"}", " padded "),
                written("{\"two words\"}", "two words"),
                written("{\"tab\there\"}", "tab\there"),
                written("{\"line\nbreak\"}", "line\nbreak"),
                written("{\"a\u000bb\"}", "a\u000bb"),
                written("{a\u00a0}", "a\u00a0"),
                written("{\u0001a}", "\u0001a"),
                written("{é€}", "é€"),
                written("{}"));
    }

    /** A literal written by hand, and what PostgreSQL reads from it. */
    static List<Arguments> readByPostgres() {
        return List.of(
                written("  { a , b }  ", "a", "b"),
                written("{a b}", "a b"),
                written("{ }"),
                written("{null}", (String) null),
                written("{\\NULL}", "NULL"),
                written("{N\\ULL}", "NULL"),
                written("{a\\,b}", "a,b"),
                written("{\\{x\\}}", "{x}"),
                written("{a\\\"b}", "a\"b"),
                written("{\" a \"}", " a "),
                written("{\"a\" , \"b\"}", "a", "b"),
                written("{a,\tb\n}", "a", "b"),
                written("{\"a\\b\"}", "ab"),
                written("{\u000ba\u000b}", "a"));
    }

    private static Arguments written(String text, String... elements) {
        return Arguments.of(text, Arrays.asList(elements));
    }

    @ParameterizedTest
    @MethodSource({"writtenByPostgres", "readByPostgres"})
    void readsWhatPostgresReads(String text, List<String> elements) {
        assertThat(PgArrayLiteral.parse(text)).containsExactlyElementsOf(elements);
        assertThat(PgArrayLiteral.looksLikeArray(text)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "a", "{", "}", "a}", "{a", "{\"a}", "{a\\", "{\"a\\", "{a\\}", "{\"a\\}", "{a}x", "{a},{b}",
            "{a,}", "{,a}", "{a,,b}", "{\"a\",}", "{a}}", "{{a}", "{a{b}", "{\"a\"b}", "{a\"b\"}", "{\"a\" \"b\"}",
            "{\"\"a}"
    })
    void refusesWhatPostgresRefuses(String text) {
        assertThatThrownBy(() -> PgArrayLiteral.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    /** PostgreSQL reads these as two-dimensional arrays; this class reads one dimension only. */
    @ParameterizedTest
    @ValueSource(strings = {"{{a,b},{c,d}}", "{{a}}"})
    void refusesNestedArrays(String text) {
        assertThatThrownBy(() -> PgArrayLiteral.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "", "  ", "[1]", "\"{a}\""})
    void textNotStartingWithABraceIsNoArray(String text) {
        assertThat(PgArrayLiteral.looksLikeArray(text)).isFalse();
    }

    @Test
    void aCutOffArrayStillLooksLikeOneSoThatItIsRefused() {
        assertThat(PgArrayLiteral.looksLikeArray(" {a")).isTrue();
    }

    @Test
    void readsAVeryLongArrayAndAVeryLongElement() {
        List<String> many = Collections.nCopies(100_000, "a");
        String element = "x".repeat(1_000_000);

        assertThat(PgArrayLiteral.parse("{" + String.join(",", many) + "}")).isEqualTo(many);
        assertThat(PgArrayLiteral.parse("{\"" + element + "\"}")).containsExactly(element);
        assertThatThrownBy(() -> PgArrayLiteral.parse("{\"" + element + "}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theAnswerCannotBeChanged() {
        List<String> elements = PgArrayLiteral.parse("{a}");
        List<String> more = new ArrayList<>(List.of("b"));

        assertThatThrownBy(() -> elements.addAll(more)).isInstanceOf(UnsupportedOperationException.class);
    }
}
