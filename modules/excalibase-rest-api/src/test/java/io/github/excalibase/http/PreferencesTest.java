package io.github.excalibase.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreferencesTest {

    private static Preferences read(String... lines) {
        return Preferences.read(List.of(lines));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tx=rollback", "TX=rollback", "tx =\trollback", "tx=\"rollback\"", "tx=\"roll\\back\"",
            "return=minimal, tx=rollback", "tx=commit, tx=rollback", "tx=rollback; a=b", "a=\"x\\\",y\", tx=rollback",
            "a=b\"c, tx=rollback", "a=b=\"x, tx=rollback", ",,tx=rollback"})
    void aTrialIsSeenHoweverItIsWritten(String line) {
        assertThat(read(line).rollback()).isTrue();
        assertThat(read(line).problem()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tx", "tx=", "max-affected", "max-affected=", "max-affected=\"\"", "max-affected=5, max-affected=",
            "tx=Rollback", "tx=banana", "'tx=rollback'", "\"tx\"=rollback",
            "a=1; tx=rollback", "a=1; max-affected=1", "a=\"never closed, tx=rollback",
            "return=representation tx=rollback", "return=representation max-affected = 1", "handling tx=rollback",
            "tx rollback", "return=\"representation\" tx=rollback", "count=\"exact\"\tmax-affected=1", "a=\"\"tx=rollback"})
    void whatCannotBeReadRefusesAWrite(String line) {
        assertThat(read(line).problem()).isPresent();
        assertThatThrownBy(() -> read(line).requireReadable())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Prefer");
    }

    @Test
    void theFirstOfARepeatedPreferenceCountsUnlessALaterOneHoldsTheWriteBack() {
        assertThat(read("return=minimal", "return=representation").representation()).isFalse();
        assertThat(read("Return=representation, return=minimal").representation()).isTrue();
        assertThat(read("count=planned", "count=exact").countExact()).isFalse();
        assertThat(read("max-affected=9", "max-affected=2, max-affected=5").maxAffected()).hasValue(2);
        assertThat(read("tx=rollback", "tx=commit").rollback()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a=b==", "a=two words", "a=\"b=c d\"", "tx:rollback", "a=b=\"x\", c"})
    void whatOnlyLooksOddIsStillIgnored(String line) {
        assertThat(read(line).problem()).isEmpty();
    }

    /** The server reads header bytes one to a character, so a stray byte beside a name must not hide it. */
    @ParameterizedTest
    @ValueSource(strings = {"\u00a0tx=rollback", "tx\u00a0=rollback", "tx=\u00a0rollback", "tx=rollback\u00a0",
            "\u00ef\u00bb\u00bftx=rollback", "tx=commit, \u00a0tx=rollback"})
    void aTrialBesideBytesThatAreNotTextIsStillATrial(String line) {
        assertThat(read(line).rollback()).isTrue();
    }

    @Test
    void aForgottenCommaBesideSuchAByteRefusesAWrite() {
        assertThat(read("return=\u00a0tx=rollback").problem()).isPresent();
        assertThat(read("return=minimal\u00a0tx=rollback").problem()).isPresent();
    }

    @Test
    void nothingAskedIsNothing() {
        for (Preferences preferences : List.of(read(), read(""), read("note=\"tx=rollback\""))) {
            assertThat(preferences.rollback()).isFalse();
            assertThat(preferences.capped()).isFalse();
            assertThat(preferences.maxAffected()).isEmpty();
            assertThat(preferences.problem()).isEmpty();
        }
        assertThat(read("resolution=merge-duplicates").mergeDuplicates()).isTrue();
        assertThat(read("resolution=ignore-duplicates").ignoreDuplicates()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-affected=abc", "max-affected=-1", "max-affected=99999999999"})
    void aCapThatIsNoCountIsRefused(String line) {
        assertThat(read(line).capped()).isTrue();
        assertThatThrownBy(() -> read(line).maxAffected())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-affected");
    }

    @Test
    void aVeryLongHeaderIsReadToItsEnd() {
        assertThat(read("x=" + "y".repeat(1_000_000) + ", ".repeat(10_000) + "tx=rollback").rollback()).isTrue();
    }

    @Test
    void whatHoldsAWriteBackIsNamedSoAPlaceThatCannotKeepItRefusesTheWrite() {
        assertThat(read("return=representation", "tx=rollback").holdsBack()).contains("tx=rollback");
        assertThat(read("max-affected=1", "tx=rollback").holdsBack()).contains("tx=rollback");
        assertThat(read("Max-Affected = 5").holdsBack()).contains("max-affected");
        assertThat(read("max-affected=abc").holdsBack()).contains("max-affected");
        assertThat(read("tx=banana").holdsBack()).hasValueSatisfying(what -> assertThat(what).contains("tx"));
        assertThat(read("a=\"never closed").holdsBack()).isPresent();
        for (String[] lines : List.of(new String[] {}, new String[] {"tx=commit"}, new String[] {"return=representation"},
                new String[] {"count=exact", "resolution=ignore-duplicates"}, new String[] {"note=\"tx=rollback\""})) {
            assertThat(read(lines).holdsBack()).as(String.join(" | ", lines)).isEmpty();
        }
    }
}
