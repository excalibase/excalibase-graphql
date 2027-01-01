package io.github.excalibase.rls;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A true/false rule value, written in the rule or carried by the caller, reads as the SQL permission path reads it. */
class VariableResolverBooleanTest {

    private static final String CLAIM = "{{flag}}";

    private static VariableResolver carrying(Object value) {
        return new VariableResolver(new UserContext() {
            @Override public String userId() { return null; }
            @Override public String tenantId() { return null; }
            @Override public Set<String> roles() { return Set.of(); }
            @Override public Set<String> groupIds() { return Set.of(); }
            @Override public Object resolveVariable(String name) { return "flag".equals(name) ? value : null; }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "1", "t", "yes", "y", "on", "TRUE", " Yes "})
    void aTrueWordIsTrue(String text) {
        assertThat(carrying(text).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(true);
        assertThat(new VariableResolver(null).resolve(text, FieldType.BOOLEAN)).isEqualTo(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "0", "f", "no", "n", "off", "FALSE"})
    void aFalseWordIsFalse(String text) {
        assertThat(carrying(text).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(false);
        assertThat(new VariableResolver(null).resolve(text, FieldType.BOOLEAN)).isEqualTo(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "2", "-1", "1.0", "abc", "tr", "{\"1\"}", "null"})
    void anyOtherTextIsRefused(String text) {
        assertThatThrownBy(() -> carrying(text).resolve(CLAIM, FieldType.BOOLEAN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> carrying(text).resolveList(CLAIM, FieldType.BOOLEAN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VariableResolver(null).resolve(text, FieldType.BOOLEAN))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aNumberReadsAsItsText() {
        assertThat(carrying(1).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(true);
        assertThat(carrying(1L).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(true);
        assertThat(carrying(0).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(false);
        assertThatThrownBy(() -> carrying(2).resolve(CLAIM, FieldType.BOOLEAN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> carrying(1.0).resolve(CLAIM, FieldType.BOOLEAN)).isInstanceOf(IllegalArgumentException.class);
        assertThat(carrying(7).resolve(CLAIM, FieldType.INTEGER)).isEqualTo(7);
        assertThat(carrying(true).resolve(CLAIM, FieldType.BOOLEAN)).isEqualTo(true);
    }

    @Test
    void aListReadsEveryWordAndRefusesAnyOther() {
        VariableResolver literal = new VariableResolver(null);
        assertThat(literal.resolveList("1,no,t", FieldType.BOOLEAN)).containsExactly(true, false, true);
        assertThat(carrying("yes").resolveList(CLAIM, FieldType.BOOLEAN)).isEqualTo(List.of(true));
        assertThatThrownBy(() -> literal.resolveList("true,maybe", FieldType.BOOLEAN))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
