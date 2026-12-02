package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.spi.DocumentCollection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The collections of a catalog as the console lists them: each field with its type and the comparisons a rule may make on it. */
final class CollectionDescriptions {

    private static final Map<Op, ComparisonOperator> RULE_OPERATORS = Map.of(
            Op.EQ, ComparisonOperator.EQ, Op.NEQ, ComparisonOperator.NEQ, Op.GT, ComparisonOperator.GT,
            Op.GTE, ComparisonOperator.GTE, Op.LT, ComparisonOperator.LT, Op.LTE, ComparisonOperator.LTE,
            Op.IN, ComparisonOperator.IN, Op.NOT_IN, ComparisonOperator.NIN, Op.IS_NULL, ComparisonOperator.IS_NULL);

    private CollectionDescriptions() {
    }

    static List<DocumentCollection> of(Catalog catalog) {
        return catalog.all().stream().map(CollectionDescriptions::describe).toList();
    }

    private static DocumentCollection describe(CollectionDef def) {
        List<DocumentCollection.Field> fields = new ArrayList<>();
        fields.add(field(CollectionDef.ID_FIELD, def.idKind(), true));
        def.fields().forEach((name, kind) -> fields.add(field(name, kind, false)));
        return new DocumentCollection(def.name(), fields);
    }

    private static DocumentCollection.Field field(String name, FieldKind kind, boolean key) {
        List<String> operators = MongoCapabilities.STANDARD.operators(kind).stream().sorted()
                .map(operator -> RULE_OPERATORS.get(operator).jsonName()).toList();
        return new DocumentCollection.Field(name, kind.consoleType(), key, operators, ruleInput(kind));
    }

    private static String ruleInput(FieldKind kind) {
        return switch (kind) {
            case INT, LONG, DOUBLE -> "number";
            case BOOLEAN -> "boolean";
            case STRING, OBJECT_ID, DATETIME -> "text";
        };
    }
}
