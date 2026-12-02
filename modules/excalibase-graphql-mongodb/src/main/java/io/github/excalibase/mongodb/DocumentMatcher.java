package io.github.excalibase.mongodb;

import org.bson.BsonDocument;
import org.bson.BsonRegularExpression;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Judges a document in memory by the match expression {@link RowSecurity} builds for the database, with MongoDB's own
 * semantics for exactly that subset, so a change reaches a subscriber only when a read would have returned it.
 *
 * <p>The subset is closed: {@code $and}/{@code $or} of non-empty lists, a top-level field (no dotted path) with an
 * operator document of {@code $eq $ne $gt $gte $lt $lte $in $nin $type $regex $options $not}, and scalar operands.
 * Anything else, at any depth and under any negation, makes the whole expression match nothing and is logged once.
 *
 * <p>Semantics, as MongoDB applies them: a missing field and a stored null both equal null; a field holding an array
 * matches a comparison when one of its elements does (the {@code $not: {$type: "array"}} guard every rule carries is
 * what keeps arrays out, as it does in the database); numbers compare by value across widths, other values only with
 * their own type (type bracketing), strings by UTF-8 bytes; {@code $regex} searches strings only, with the {@code s}
 * flag a LIKE pattern is compiled with. A NaN is never ordered, and a decimal is never judged by {@code $in}/{@code $nin}
 * (DocumentDB's membership disagrees with its own equality there): a change whose judgement reaches one is not delivered.
 */
final class DocumentMatcher {

    private static final Logger log = LoggerFactory.getLogger(DocumentMatcher.class);
    private static final Set<String> TYPE_ALIASES = Set.of("string", "objectId", "number", "bool", "date", "array");
    private static final String REGEX = "$regex";
    private static final String OPTIONS = "$options";
    private static final String DOT_ALL = "s";

    /** One compiled test of a whole document. */
    @FunctionalInterface
    private interface Clause {
        boolean test(BsonDocument document);
    }

    /** One compiled test of a field's value; {@code null} is a missing field. */
    @FunctionalInterface
    private interface ValueTest {
        boolean test(BsonValue value);
    }

    /** The expression is outside the subset. */
    private static final class OutsideSubset extends RuntimeException {
        OutsideSubset(String reason) {
            super(reason, null, false, false);
        }
    }

    private final Clause compiled;
    private final Consumer<String> outsideSubset;
    private final AtomicBoolean reported = new AtomicBoolean();

    DocumentMatcher(Document condition) {
        this(condition, reason -> log.warn("document_change_condition_unsupported: {}", reason));
    }

    DocumentMatcher(Document condition, Consumer<String> outsideSubset) {
        this.outsideSubset = outsideSubset;
        Clause built;
        try {
            built = expression(condition);
        } catch (OutsideSubset e) {
            report(e.getMessage());
            built = document -> false;
        }
        this.compiled = built;
    }

    boolean matches(BsonDocument document) {
        try {
            return compiled.test(document);
        } catch (BsonOrder.NotComparable e) {
            report(e.getMessage());
            return false;
        }
    }

    private void report(String reason) {
        if (reported.compareAndSet(false, true)) {
            outsideSubset.accept(reason);
        }
    }

    private static Clause expression(Document condition) {
        List<Clause> clauses = new ArrayList<>();
        for (Map.Entry<String, Object> entry : condition.entrySet()) {
            clauses.add(clause(entry.getKey(), entry.getValue()));
        }
        return all(clauses);
    }

    private static Clause clause(String key, Object value) {
        return switch (key) {
            case "$and" -> all(operands(key, value));
            case "$or" -> any(operands(key, value));
            default -> field(key, value);
        };
    }

    private static List<Clause> operands(String operator, Object value) {
        if (!(value instanceof List<?> items) || items.isEmpty()) {
            throw new OutsideSubset(operator + " needs a non-empty list");
        }
        List<Clause> clauses = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Document nested)) {
                throw new OutsideSubset(operator + " holds something that is not an expression");
            }
            clauses.add(expression(nested));
        }
        return clauses;
    }

    private static Clause all(List<Clause> clauses) {
        return document -> clauses.stream().allMatch(clause -> clause.test(document));
    }

    private static Clause any(List<Clause> clauses) {
        return document -> clauses.stream().anyMatch(clause -> clause.test(document));
    }

    private static Clause field(String path, Object operators) {
        if (path.isEmpty() || path.startsWith("$") || path.contains(".")) {
            throw new OutsideSubset("the path \"" + path + "\" is not a top-level field");
        }
        ValueTest test = operators(operators);
        return document -> test.test(document.get(path));
    }

    private static ValueTest operators(Object operators) {
        if (!(operators instanceof Document document) || document.isEmpty()
                || document.keySet().stream().anyMatch(key -> !key.startsWith("$"))) {
            throw new OutsideSubset("a field is compared by an operator document only");
        }
        if (document.containsKey(OPTIONS) && !document.containsKey(REGEX)) {
            throw new OutsideSubset("$options without $regex");
        }
        List<ValueTest> tests = new ArrayList<>();
        for (Map.Entry<String, Object> entry : document.entrySet()) {
            if (!OPTIONS.equals(entry.getKey())) {
                tests.add(operator(entry.getKey(), entry.getValue(), document.get(OPTIONS)));
            }
        }
        return value -> tests.stream().allMatch(test -> test.test(value));
    }

    private static ValueTest operator(String operator, Object operand, Object options) {
        return switch (operator) {
            case "$eq" -> equalTo(scalar(operand));
            case "$ne" -> negate(equalTo(scalar(operand)));
            case "$gt" -> ordered(present(operand), order -> order > 0);
            case "$gte" -> ordered(present(operand), order -> order >= 0);
            case "$lt" -> ordered(present(operand), order -> order < 0);
            case "$lte" -> ordered(present(operand), order -> order <= 0);
            case "$in" -> memberOf(operand);
            case "$nin" -> negate(memberOf(operand));
            case "$type" -> ofType(operand);
            case REGEX -> regex(operand, options);
            case "$not" -> negate(operand instanceof BsonRegularExpression expression
                    ? regex(expression.getPattern(), expression.getOptions()) : operators(operand));
            default -> throw new OutsideSubset("the operator " + operator + " is not judged in memory");
        };
    }

    private static ValueTest negate(ValueTest test) {
        return value -> !test.test(value);
    }

    private static BsonValue scalar(Object operand) {
        return BsonOrder.operand(operand)
                .orElseThrow(() -> new OutsideSubset("an operand of type " + operand.getClass().getSimpleName()));
    }

    private static BsonValue present(Object operand) {
        if (operand == null) {
            throw new OutsideSubset("a range against null");
        }
        return scalar(operand);
    }

    /** A value, or one element of an array value, passes. */
    private static boolean scalarOrElement(BsonValue value, ValueTest scalarTest) {
        if (value == null) {
            return false;
        }
        if (value.isArray()) {
            return value.asArray().stream().anyMatch(scalarTest::test);
        }
        return scalarTest.test(value);
    }

    private static ValueTest equalTo(BsonValue wanted) {
        if (wanted.isNull()) {
            return value -> value == null || value.isNull() || scalarOrElement(value, BsonValue::isNull);
        }
        return value -> scalarOrElement(value, stored -> BsonOrder.same(stored, wanted));
    }

    private static ValueTest ordered(BsonValue bound, IntPredicate holds) {
        return value -> scalarOrElement(value, stored -> {
            Optional<Integer> order = BsonOrder.compare(stored, bound);
            return order.isPresent() && holds.test(order.get());
        });
    }

    private static ValueTest memberOf(Object operand) {
        if (!(operand instanceof List<?> items)) {
            throw new OutsideSubset("$in and $nin take a list");
        }
        List<ValueTest> members = items.stream().map(item -> equalTo(scalar(item))).toList();
        return value -> {
            if (holdsDecimal(value)) {
                throw new BsonOrder.NotComparable("DocumentDB matches a decimal by $in differently from $eq");
            }
            return members.stream().anyMatch(member -> member.test(value));
        };
    }

    private static boolean holdsDecimal(BsonValue value) {
        if (value == null) {
            return false;
        }
        if (value.isArray()) {
            return value.asArray().stream().anyMatch(BsonValue::isDecimal128);
        }
        return value.isDecimal128();
    }

    private static ValueTest ofType(Object operand) {
        if (!(operand instanceof String alias) || !TYPE_ALIASES.contains(alias)) {
            throw new OutsideSubset("the type " + operand + " is not judged in memory");
        }
        if ("array".equals(alias)) {
            return value -> value != null && value.isArray();
        }
        return value -> scalarOrElement(value, stored -> hasType(stored, alias));
    }

    private static boolean hasType(BsonValue value, String alias) {
        BsonType type = value.getBsonType();
        return switch (alias) {
            case "string" -> type == BsonType.STRING;
            case "objectId" -> type == BsonType.OBJECT_ID;
            case "number" -> BsonOrder.isNumber(value);
            case "bool" -> type == BsonType.BOOLEAN;
            default -> type == BsonType.DATE_TIME;
        };
    }

    private static ValueTest regex(Object pattern, Object options) {
        if (!(pattern instanceof String source)) {
            throw new OutsideSubset("a $regex that is not a pattern string");
        }
        if (options != null && !"".equals(options) && !DOT_ALL.equals(options)) {
            throw new OutsideSubset("the regex options " + options);
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(source, DOT_ALL.equals(options) ? Pattern.DOTALL : 0);
        } catch (PatternSyntaxException _) {
            throw new OutsideSubset("a pattern that does not compile");
        }
        return value -> scalarOrElement(value, stored -> stored.isString() && compiled.matcher(stored.asString().getValue()).find());
    }
}
