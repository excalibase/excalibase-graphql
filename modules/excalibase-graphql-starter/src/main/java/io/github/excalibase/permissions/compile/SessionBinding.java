package io.github.excalibase.permissions.compile;

import io.github.excalibase.rls.PgArrayLiteral;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.BoolExp.SessionCompare;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.Operand;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.rls.ClaimShape;
import io.github.excalibase.security.Principal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One request's session variables (docs/features/permissions.md §2), and the binding of permission
 * operands to a column's type. A variable the request lacks, or a value the column's type cannot
 * hold, fails the request; nothing is ever defaulted.
 */
public final class SessionBinding {

    /** An address is one value. */
    private static final Set<String> ONE_PERSON = Set.of("x-excalibase-email", "x-excalibase-user-id");

    private final Map<String, Object> variables;

    /** @param variables session variables by name, as {@code Principal.sessionValues} returns them */
    public SessionBinding(Map<String, ?> variables) {
        Map<String, Object> lowered = new LinkedHashMap<>();
        variables.forEach((name, value) -> lowered.put(name.toLowerCase(Locale.ROOT), value));
        this.variables = Map.copyOf(lowered);
    }

    /**
     * False when a login value's shape is not what {@code compare} takes: an object never is, a list only for
     * {@code _in}/{@code _nin} or on an array column, and only when each element is one value.
     */
    boolean fits(ColumnCompare compare, ColumnType type) {
        if (!(compare.operand() instanceof SessionVariable variable)) {
            return true;
        }
        Object value = variables.get(variable.name());
        if (value instanceof List<?> elements) {
            boolean list = compare.operator() == ComparisonOperator.IN || compare.operator() == ComparisonOperator.NIN;
            return (list || type.array()) && elements.stream().allMatch(ClaimShape::isOneValue);
        }
        return ClaimShape.isOneValue(value);
    }

    /** As above for a fixed value: a list fits only when every fixed value is itself written as a list, or _in finds it. */
    boolean fits(SessionCompare compare) {
        Object value = variables.get(compare.variable().name());
        if (compare.operator() == ComparisonOperator.IS_NULL || ClaimShape.isOneValue(value)) {
            return true;
        }
        Object fixed = compare.operand().value();
        List<?> operands = fixed instanceof List<?> several ? several : List.of(fixed);
        return value instanceof List<?> && (operands.stream().allMatch(SessionBinding::writtenAsList)
                || compare.operator() == ComparisonOperator.IN && holds(compare));
    }

    private static boolean writtenAsList(Object fixed) {
        try {
            return fixed instanceof String text && PgArrayLiteral.parse(text) != null;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    /** A scalar operand as the Java value of {@code type}. */
    public Object value(Operand operand, ColumnType type) {
        return switch (operand) {
            case Literal literal -> literalValue(literal.value(), type);
            case SessionVariable variable when type.array() && onePerson(variable) -> throw invalid(variable);
            case SessionVariable variable -> variableValue(variable, raw(variable), type);
        };
    }

    static boolean email(Operand operand) {
        return operand instanceof SessionVariable variable && "x-excalibase-email".equals(variable.name());
    }

    private boolean onePerson(SessionVariable variable) {
        return ONE_PERSON.contains(variable.name()) && variables.get(variable.name()) instanceof String;
    }

    /**
     * An {@code _in}/{@code _nin} operand: a literal list, or a variable holding an array literal
     * ({@code {"a","b"}}) or a single value. Elements may be null (an unquoted {@code NULL}).
     */
    public List<Object> values(Operand operand, ColumnType type) {
        return switch (operand) {
            case Literal literal when literal.value() instanceof List<?> elements ->
                    elements.stream().map(element -> literalValue(element, type)).toList();
            case Literal literal -> List.of(literalValue(literal.value(), type));
            case SessionVariable variable -> variableValues(variable, type);
        };
    }

    /** Only the elements that are one value: an object holds none. */
    private static List<Object> oneValues(SessionVariable variable, Object held, ColumnType type) {
        if (!(held instanceof List<?> elements)) {
            return List.of();
        }
        return elements.stream().filter(ClaimShape::isOneValue)
                .map(element -> variableValue(variable, String.valueOf(element), type)).toList();
    }

    private List<Object> variableValues(SessionVariable variable, ColumnType type) {
        Object held = variables.get(variable.name());
        if (!ClaimShape.isOneValue(held)) {
            return oneValues(variable, held, type);
        }
        String raw = raw(variable);
        if (onePerson(variable) || !PgArrayLiteral.looksLikeArray(raw)) {
            return List.of(variableValue(variable, raw, type));
        }
        List<String> elements;
        try {
            elements = PgArrayLiteral.parse(raw);
        } catch (IllegalArgumentException e) {
            throw invalid(variable);
        }
        List<Object> values = new ArrayList<>(elements.size());
        elements.forEach(element -> values.add(element == null ? null : variableValue(variable, element, type)));
        return Collections.unmodifiableList(values);
    }

    /**
     * Whether the request's session satisfies a fixed-value check (EXC-680). Values compare exactly, as
     * text; {@code _is_null} asks whether the request carries the variable at all, and is the one check a
     * missing variable does not fail.
     */
    public boolean holds(SessionCompare compare) {
        Object operand = compare.operand().value();
        if (compare.operator() == ComparisonOperator.IS_NULL) {
            return variables.containsKey(compare.variable().name()) != Boolean.TRUE.equals(operand);
        }
        String value = raw(compare.variable());
        return switch (compare.operator()) {
            case EQ -> value.equals(operand);
            case NEQ -> !value.equals(operand);
            case IN -> ((List<?>) operand).contains(value);
            case NIN -> !((List<?>) operand).contains(value);
            default -> throw new PermissionEvaluationException(PermissionEvaluationException.UNSUPPORTED_OPERATOR,
                    "A session variable takes _eq, _neq, _in, _nin or _is_null");
        };
    }

    private String raw(SessionVariable variable) {
        Object raw = variables.get(variable.name());
        if (raw == null) {
            throw new PermissionEvaluationException(PermissionEvaluationException.MISSING_SESSION_VARIABLE,
                    "The request has no session variable " + variable.name());
        }
        return Principal.text(raw);
    }

    private static Object variableValue(SessionVariable variable, String text, ColumnType type) {
        try {
            return type.canonical(text);
        } catch (IllegalArgumentException e) {
            throw invalid(variable);
        }
    }

    private static PermissionEvaluationException invalid(SessionVariable variable) {
        return new PermissionEvaluationException(PermissionEvaluationException.INVALID_SESSION_VARIABLE,
                "Session variable " + variable.name() + " does not fit the column's type");
    }

    private static Object literalValue(Object value, ColumnType type) {
        try {
            return type.canonical(value);
        } catch (IllegalArgumentException e) {
            throw new PermissionEvaluationException(PermissionEvaluationException.INVALID_LITERAL,
                    "A permission value does not fit the column's type");
        }
    }
}
