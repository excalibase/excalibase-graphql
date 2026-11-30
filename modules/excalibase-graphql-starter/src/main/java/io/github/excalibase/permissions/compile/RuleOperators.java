package io.github.excalibase.permissions.compile;

import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.PermissionEvaluationException;
import io.github.excalibase.schema.SchemaInfo;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The comparisons a row rule may make on one column, as the dialect types it: what a rule builder may offer so
 * that no one is led to write a rule the compiler would refuse. It only advises; the compiler still decides.
 */
public final class RuleOperators {

    /** A column's operators in grammar order (e.g. {@code _eq}), and the kind of value it takes: number, boolean or text. */
    public record ColumnRule(List<String> operators, String input) {
        static final ColumnRule NONE = new ColumnRule(List.of(), "text");
    }

    private static final Set<ColumnType.Kind> NUMBERS = EnumSet.of(ColumnType.Kind.SMALLINT, ColumnType.Kind.INTEGER,
            ColumnType.Kind.BIGINT, ColumnType.Kind.NUMERIC, ColumnType.Kind.REAL, ColumnType.Kind.DOUBLE);
    private static final Set<ColumnType.Kind> ORDERED = EnumSet.of(ColumnType.Kind.SMALLINT, ColumnType.Kind.INTEGER,
            ColumnType.Kind.BIGINT, ColumnType.Kind.NUMERIC, ColumnType.Kind.REAL, ColumnType.Kind.DOUBLE,
            ColumnType.Kind.TIMESTAMPTZ, ColumnType.Kind.TIMESTAMP, ColumnType.Kind.DATE, ColumnType.Kind.TEXT);
    private static final Set<ComparisonOperator> EQUALITY = EnumSet.of(ComparisonOperator.EQ, ComparisonOperator.NEQ);
    private static final Set<ComparisonOperator> ORDERING = EnumSet.of(ComparisonOperator.GT, ComparisonOperator.GTE,
            ComparisonOperator.LT, ComparisonOperator.LTE);
    private static final Set<ComparisonOperator> MEMBERSHIP = EnumSet.of(ComparisonOperator.IN, ComparisonOperator.NIN);
    private static final Set<ComparisonOperator> PATTERN = EnumSet.of(ComparisonOperator.LIKE, ComparisonOperator.NLIKE);

    private RuleOperators() {
    }

    /** What {@code column} of {@code tableKey} takes; nothing for a column that is unknown or that the dialect cannot type. */
    public static ColumnRule of(PermissionDialect dialect, SchemaInfo schema, String tableKey, String column) {
        ColumnType type;
        try {
            type = ColumnType.of(dialect, schema, tableKey, column);
        } catch (PermissionEvaluationException _) {
            return ColumnRule.NONE;
        }
        return new ColumnRule(names(allowed(type)), inputOf(type.kind()));
    }

    private static Set<ComparisonOperator> allowed(ColumnType type) {
        Set<ComparisonOperator> operators = EnumSet.of(ComparisonOperator.IS_NULL);
        if (!comparable(type)) {
            return operators;
        }
        operators.addAll(EQUALITY);
        if (type.kind() == ColumnType.Kind.BOOLEAN) {
            return operators;
        }
        operators.addAll(MEMBERSHIP);
        if (ORDERED.contains(type.kind())) {
            operators.addAll(ORDERING);
        }
        if (type.textual()) {
            operators.addAll(PATTERN);
        }
        return operators;
    }

    private static boolean comparable(ColumnType type) {
        try {
            type.requireComparable();
            return true;
        } catch (PermissionEvaluationException _) {
            return false;
        }
    }

    private static List<String> names(Set<ComparisonOperator> operators) {
        return Arrays.stream(ComparisonOperator.values()).filter(operators::contains)
                .map(ComparisonOperator::jsonName).toList();
    }

    private static String inputOf(ColumnType.Kind kind) {
        if (NUMBERS.contains(kind)) {
            return "number";
        }
        return kind == ColumnType.Kind.BOOLEAN ? "boolean" : "text";
    }
}
