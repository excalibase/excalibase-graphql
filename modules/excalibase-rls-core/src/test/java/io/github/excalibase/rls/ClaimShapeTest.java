package io.github.excalibase.rls;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ClaimShapeTest {

    private static final String CLAIM = "{{team}}";

    private static UserContext holding(Object team) {
        return new UserContext() {
            @Override
            public String userId() {
                return "u1";
            }

            @Override
            public String tenantId() {
                return null;
            }

            @Override
            public Set<String> roles() {
                return Set.of("user");
            }

            @Override
            public Set<String> groupIds() {
                return Set.of();
            }

            @Override
            public Object resolveVariable(String name) {
                return "team".equals(name) ? team : null;
            }
        };
    }

    private static Rule rule(RuleOperator operator) {
        return new Rule("team", FieldType.STRING, operator, CLAIM);
    }

    @Test
    void oneValueIsNeitherAListNorAnObject() {
        for (Object one : Arrays.asList("a", 1, true, "", null)) {
            assertThat(ClaimShape.isOneValue(one)).isTrue();
        }
        assertThat(ClaimShape.isOneValue(List.of())).isFalse();
        assertThat(ClaimShape.isOneValue(Map.of())).isFalse();
    }

    @Test
    void aComparisonWithOneValueGetsNothingFromAnotherShape() {
        for (Object team : List.of(Map.of("a", 1), List.of("red"))) {
            VariableResolver resolver = new VariableResolver(holding(team));
            assertThat(resolver.resolveOne(CLAIM, FieldType.STRING)).isNull();
            assertThat(resolver.misshapen(CLAIM)).isTrue();
        }
        VariableResolver resolver = new VariableResolver(holding("red"));
        assertThat(resolver.resolveOne(CLAIM, FieldType.STRING)).isEqualTo("red");
        assertThat(resolver.misshapen(CLAIM)).isFalse();
    }

    @Test
    void anObjectInAListIsNoElement() {
        VariableResolver resolver = new VariableResolver(holding(List.of("red", Map.of("a", 1))));

        assertThat(resolver.resolveList(CLAIM, FieldType.STRING)).containsExactly("red", null);
        assertThat(new VariableResolver(holding(Map.of("a", 1))).resolveList(CLAIM, FieldType.STRING))
                .containsExactly((Object) null);
    }

    @Test
    void aRowMatchesNeitherAnObjectNorItsNegation() {
        RowMatcher equal = matcher(rule(RuleOperator.EQ));
        RowMatcher unequal = matcher(rule(RuleOperator.NEQ));
        RowMatcher unlike = matcher(rule(RuleOperator.NOT_LIKE));
        UserContext caller = holding(Map.of("a", 1));

        for (RowMatcher matcher : List.of(equal, unequal, unlike)) {
            assertThat(matcher.matches("t", Map.of("team", "red"), caller, Operation.SELECT)).isFalse();
        }
        assertThat(unequal.matches("t", Map.of("team", "red"), holding("blue"), Operation.SELECT)).isTrue();
    }

    private static RowMatcher matcher(Rule rule) {
        return new RowMatcher(List.of(new Policy("p", "p", "t", PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND,
                0, true, List.of(rule), List.of(Assignment.all()))));
    }
}
