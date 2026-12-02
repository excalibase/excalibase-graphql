package io.github.excalibase.mongodb;

import org.bson.BsonBoolean;
import org.bson.BsonDateTime;
import org.bson.BsonDecimal128;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonObjectId;
import org.bson.BsonString;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.Optional;

/**
 * How MongoDB compares two scalars: numbers of any width by value, other values only with a value of their own kind
 * (type bracketing), strings by their UTF-8 bytes (the simple collation), dates by their milliseconds. A NaN is not
 * ordered here at all: comparing one is {@link NotComparable}, so whatever asked matches nothing.
 */
final class BsonOrder {

    /** A value this subset does not order; the change it came from is not delivered. */
    static final class NotComparable extends RuntimeException {
        NotComparable(String reason) {
            super(reason, null, false, false);
        }
    }

    private BsonOrder() {
    }

    /** The BSON scalar the driver would store for a value a permission rule carries, or empty for anything else. */
    static Optional<BsonValue> operand(Object value) {
        return Optional.ofNullable(switch (value) {
            case null -> BsonNull.VALUE;
            case String text -> new BsonString(text);
            case Integer number -> new BsonInt32(number);
            case Long number -> new BsonInt64(number);
            case Double number -> new BsonDouble(number);
            case Boolean flag -> BsonBoolean.valueOf(flag);
            case ObjectId id -> new BsonObjectId(id);
            case Instant instant -> new BsonDateTime(instant.toEpochMilli());
            case Date date -> new BsonDateTime(date.getTime());
            case Decimal128 decimal -> new BsonDecimal128(decimal);
            default -> null;
        });
    }

    static boolean isNumber(BsonValue value) {
        return value.isNumber() || value.getBsonType() == BsonType.DECIMAL128;
    }

    /** Equal as MongoDB's {@code $eq} sees two scalars: across number widths, never across kinds. */
    static boolean same(BsonValue stored, BsonValue wanted) {
        if (isNumber(stored) && isNumber(wanted)) {
            return compareNumbers(stored, wanted) == 0;
        }
        return stored.getBsonType() == wanted.getBsonType() && compareSameKind(stored, wanted) == 0;
    }

    /** The order of two scalars of one bracket, or empty when they are of different brackets and so never compare. */
    static Optional<Integer> compare(BsonValue stored, BsonValue wanted) {
        if (isNumber(stored) && isNumber(wanted)) {
            return Optional.of(compareNumbers(stored, wanted));
        }
        if (stored.getBsonType() != wanted.getBsonType()) {
            return Optional.empty();
        }
        return Optional.of(compareSameKind(stored, wanted));
    }

    private static int compareSameKind(BsonValue stored, BsonValue wanted) {
        return switch (stored.getBsonType()) {
            case STRING -> Arrays.compareUnsigned(utf8(stored), utf8(wanted));
            case OBJECT_ID -> stored.asObjectId().getValue().compareTo(wanted.asObjectId().getValue());
            case BOOLEAN -> Boolean.compare(stored.asBoolean().getValue(), wanted.asBoolean().getValue());
            case DATE_TIME -> Long.compare(stored.asDateTime().getValue(), wanted.asDateTime().getValue());
            case NULL -> 0;
            default -> throw new NotComparable("values of type " + stored.getBsonType() + " are not compared");
        };
    }

    private static byte[] utf8(BsonValue text) {
        return text.asString().getValue().getBytes(StandardCharsets.UTF_8);
    }

    private static int compareNumbers(BsonValue left, BsonValue right) {
        double leftInfinity = infinity(left);
        double rightInfinity = infinity(right);
        if (leftInfinity != 0 || rightInfinity != 0) {
            return Double.compare(leftInfinity, rightInfinity);
        }
        return exact(left).compareTo(exact(right));
    }

    /** -1 or 1 for an infinity, 0 for a finite number; a NaN is not ordered. */
    private static double infinity(BsonValue number) {
        double approximate = switch (number.getBsonType()) {
            case DOUBLE -> number.asDouble().getValue();
            case DECIMAL128 -> decimalSign(number.asDecimal128().getValue());
            default -> 0;
        };
        if (Double.isNaN(approximate)) {
            throw new NotComparable("NaN is not ordered");
        }
        return Double.isInfinite(approximate) ? Math.signum(approximate) : 0;
    }

    private static double decimalSign(Decimal128 decimal) {
        if (decimal.isNaN()) {
            return Double.NaN;
        }
        if (decimal.isInfinite()) {
            return decimal.isNegative() ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        return 0;
    }

    /** The driver refuses to convert a negative zero, which is equal to zero. */
    private static BigDecimal decimal(Decimal128 value) {
        try {
            return value.bigDecimalValue();
        } catch (ArithmeticException _) {
            return BigDecimal.ZERO;
        }
    }

    private static BigDecimal exact(BsonValue number) {
        return switch (number.getBsonType()) {
            case INT32 -> BigDecimal.valueOf(number.asInt32().getValue());
            case INT64 -> BigDecimal.valueOf(number.asInt64().getValue());
            case DOUBLE -> new BigDecimal(number.asDouble().getValue());
            case DECIMAL128 -> decimal(number.asDecimal128().getValue());
            default -> throw new NotComparable("not a number: " + number.getBsonType());
        };
    }
}
