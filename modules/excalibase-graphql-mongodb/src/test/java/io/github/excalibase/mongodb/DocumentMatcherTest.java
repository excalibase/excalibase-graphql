package io.github.excalibase.mongodb;

import org.bson.BsonDocument;
import org.bson.BsonRegularExpression;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentMatcherTest {

    private static final Document NOT_ARRAY = new Document("$type", "array");
    private static final String STATUS = "status";

    private static boolean matches(Document condition, String image) {
        return new DocumentMatcher(condition).matches(BsonDocument.parse(image));
    }

    private static Document field(String path, Document operators) {
        return new Document(path, operators);
    }

    @Test
    void theEmptyConditionMatchesEveryDocumentAndNeverMatchesNone() {
        assertThat(matches(Cond.ALWAYS.doc(), "{\"_id\": 1}")).isTrue();
        assertThat(matches(Cond.NEVER.doc(), "{\"_id\": 1}")).isFalse();
    }

    @Test
    void equalityComparesNumbersAcrossTheirTypesButNeverAcrossKinds() {
        Document five = field("n", new Document("$eq", 5));

        assertThat(matches(five, "{\"n\": {\"$numberInt\": \"5\"}}")).isTrue();
        assertThat(matches(five, "{\"n\": {\"$numberLong\": \"5\"}}")).isTrue();
        assertThat(matches(five, "{\"n\": {\"$numberDouble\": \"5.0\"}}")).isTrue();
        assertThat(matches(five, "{\"n\": {\"$numberDecimal\": \"5.00\"}}")).isTrue();
        assertThat(matches(five, "{\"n\": \"5\"}")).isFalse();
        assertThat(matches(five, "{}")).isFalse();
    }

    @Test
    void aDoubleIsComparedByItsExactBinaryValue_soTheDouble01IsNotTheDecimal01() {
        Document doubleTenth = field("n", new Document("$eq", 0.1));
        Document decimalTenth = field("n", new Document("$eq", Decimal128.parse("0.1")));

        assertThat(matches(doubleTenth, "{\"n\": {\"$numberDecimal\": \"0.1\"}}")).isFalse();
        assertThat(matches(decimalTenth, "{\"n\": {\"$numberDouble\": \"0.1\"}}")).isFalse();
        assertThat(matches(field("n", new Document("$lt", 0.1)), "{\"n\": {\"$numberDecimal\": \"0.1\"}}")).isTrue();
        assertThat(matches(doubleTenth, "{\"n\": {\"$numberDouble\": \"0.1\"}}")).isTrue();
    }

    @Test
    void nullEqualityMatchesAMissingFieldAStoredNullAndAnArrayHoldingNull() {
        Document isNull = field("n", new Document("$eq", null));
        Document notNull = field("n", new Document("$ne", null));

        assertThat(matches(isNull, "{}")).isTrue();
        assertThat(matches(isNull, "{\"n\": null}")).isTrue();
        assertThat(matches(isNull, "{\"n\": [1, null]}")).isTrue();
        assertThat(matches(notNull, "{\"n\": [1, null]}")).isFalse();
        assertThat(matches(notNull, "{\"n\": [1]}")).isTrue();
        assertThat(matches(notNull, "{}")).isFalse();
    }

    @Test
    void anArrayMatchesAComparisonByAnyElementUnlessTheScalarGuardRefusesIt() {
        assertThat(matches(field("n", new Document("$gt", 4)), "{\"n\": [1, 9]}")).isTrue();
        assertThat(matches(field("n", Fixtures.scalar("$gt", 4)), "{\"n\": [1, 9]}")).isFalse();
        assertThat(matches(field("n", new Document("$type", "number")), "{\"n\": [\"a\", 9]}")).isTrue();
        assertThat(matches(field("n", new Document("$type", "number")), "{\"n\": \"9\"}")).isFalse();
        assertThat(matches(field("n", new Document("$type", "array")), "{\"n\": [\"a\", 9]}")).isTrue();
    }

    @Test
    void rangesBracketByType() {
        Document overFour = field("n", new Document("$gt", 4));

        assertThat(matches(overFour, "{\"n\": 7}")).isTrue();
        assertThat(matches(overFour, "{\"n\": \"7\"}")).isFalse();
        assertThat(matches(overFour, "{\"n\": true}")).isFalse();
        assertThat(matches(field("s", new Document("$lt", "b")), "{\"s\": \"a\"}")).isTrue();
        assertThat(matches(field("s", new Document("$lt", "b")), "{\"s\": 1}")).isFalse();
        assertThat(matches(field("n", new Document("$lt", 7)), "{\"n\": 7}")).isFalse();
        assertThat(matches(field("n", new Document("$lte", 7)), "{\"n\": 7}")).isTrue();
        assertThat(matches(field("n", new Document("$lte", 7)), "{\"n\": 8}")).isFalse();
    }

    @Test
    void stringsOrderByTheirUtf8Bytes() {
        Document belowEmoji = field("s", new Document("$lt", "😀"));

        assertThat(matches(belowEmoji, "{\"s\": \"�\"}")).isTrue();
    }

    @Test
    void datesAndIdsCompareAsTheyAreStored() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        ObjectId id = new ObjectId("65a000000000000000000001");

        assertThat(matches(field("d", new Document("$gte", at)), "{\"d\": {\"$date\": \"2026-01-01T00:00:00Z\"}}")).isTrue();
        assertThat(matches(field("d", new Document("$gt", at)), "{\"d\": {\"$date\": \"2026-01-01T00:00:00Z\"}}")).isFalse();
        assertThat(matches(field("_id", new Document("$eq", id)), "{\"_id\": {\"$oid\": \"65a000000000000000000001\"}}")).isTrue();
        assertThat(matches(field("_id", new Document("$eq", id.toHexString())), "{\"_id\": {\"$oid\": \"65a000000000000000000001\"}}"))
                .isFalse();
    }

    @Test
    void membershipAndItsNegation() {
        Document in = field(STATUS, new Document("$in", List.of("a", "b")));
        Document notIn = field(STATUS, new Document("$nin", List.of("a", "b")));

        assertThat(matches(in, "{\"status\": \"b\"}")).isTrue();
        assertThat(matches(in, "{}")).isFalse();
        assertThat(matches(notIn, "{}")).isTrue();
        assertThat(matches(notIn, "{\"status\": \"a\"}")).isFalse();
        assertThat(matches(field(STATUS, new Document("$in", List.of())), "{\"status\": \"a\"}")).isFalse();
    }

    @Test
    void aRegexIsSearchedInStringsOnlyWithTheDotAllFlag() {
        String regex = Predicates.likeToRegex("a%");
        Document like = field(STATUS, new Document("$regex", regex).append("$options", "s"));
        Document notLike = field(STATUS, new Document("$not", new BsonRegularExpression(regex, "s")));

        assertThat(matches(like, "{\"status\": \"a\\nb\"}")).isTrue();
        assertThat(matches(field(STATUS, new Document("$regex", Predicates.likeToRegex("%b")).append("$options", "s")),
                "{\"status\": \"a\\nb\"}")).isTrue();
        assertThat(matches(like, "{\"status\": \"ba\"}")).isFalse();
        assertThat(matches(like, "{\"status\": 1}")).isFalse();
        assertThat(matches(notLike, "{\"status\": \"ba\"}")).isTrue();
        assertThat(matches(notLike, "{}")).isTrue();
    }

    @Test
    void andOrAndImplicitConjunction() {
        Document either = new Document("$or", List.of(field("a", new Document("$eq", 1)), field("b", new Document("$eq", 1))));
        Document both = new Document("$and", List.of(field("a", new Document("$eq", 1)), field("b", new Document("$eq", 1))));
        Document implicit = new Document("a", new Document("$eq", 1)).append("b", new Document("$eq", 1));

        assertThat(matches(either, "{\"b\": 1}")).isTrue();
        assertThat(matches(both, "{\"b\": 1}")).isFalse();
        assertThat(matches(implicit, "{\"a\": 1, \"b\": 1}")).isTrue();
        assertThat(matches(implicit, "{\"a\": 1}")).isFalse();
    }

    @Test
    void anOperatorOutsideTheSubsetNeverMatches_evenUnderANegation() {
        String any = "{\"a\": 1, \"b\": \"x\"}";

        assertThat(matches(new Document("$nor", List.of(field("a", new Document("$eq", 2)))), any)).isFalse();
        assertThat(matches(new Document("$where", "true"), any)).isFalse();
        assertThat(matches(field("a", new Document("$exists", true)), any)).isFalse();
        assertThat(matches(field("a", new Document("$not", new Document("$exists", false))), any)).isFalse();
        assertThat(matches(field("a", new Document("$not", new Document("$mod", List.of(2, 1)))), any)).isFalse();
        assertThat(matches(field("a.b", new Document("$eq", 1)), any)).isFalse();
        assertThat(matches(new Document("a", 1), any)).isFalse();
        assertThat(matches(field("b", new Document("$regex", "x").append("$options", "i")), any)).isFalse();
        assertThat(matches(field("b", new Document("$type", 2)), any)).isFalse();
        assertThat(matches(field("b", new Document("$type", "javascript")), any)).isFalse();
        assertThat(matches(new Document("$and", List.of()), any)).isFalse();
        assertThat(matches(field("a", new Document("$eq", new Document("x", 1))), any)).isFalse();
        assertThat(matches(field("a", new Document("$ne", List.of(1))), any)).isFalse();
    }

    @Test
    void notANumberNeverMatches_evenWhereANegationWouldPassIt() {
        assertThat(matches(field("n", new Document("$ne", 5)), "{\"n\": {\"$numberDouble\": \"NaN\"}}")).isFalse();
        assertThat(matches(field("n", new Document("$not", new Document("$gt", 5))), "{\"n\": {\"$numberDouble\": \"NaN\"}}"))
                .isFalse();
        assertThat(matches(field("n", new Document("$lt", Double.NaN)), "{\"n\": 1}")).isFalse();
    }

    @Test
    void infinitiesOrderAroundEveryFiniteNumber() {
        assertThat(matches(field("n", new Document("$gt", Long.MAX_VALUE)), "{\"n\": {\"$numberDouble\": \"Infinity\"}}")).isTrue();
        assertThat(matches(field("n", new Document("$lt", -1e300)), "{\"n\": {\"$numberDecimal\": \"-Infinity\"}}")).isTrue();
        assertThat(matches(field("n", new Document("$eq", Double.POSITIVE_INFINITY)), "{\"n\": {\"$numberDecimal\": \"Infinity\"}}"))
                .isTrue();
    }

    @Test
    void aConditionOutsideTheSubsetIsLoggedOnceForTheSubscription() {
        AtomicInteger reports = new AtomicInteger();
        DocumentMatcher matcher = new DocumentMatcher(new Document("$where", "true"), reason -> reports.incrementAndGet());

        matcher.matches(BsonDocument.parse("{}"));
        matcher.matches(BsonDocument.parse("{}"));

        assertThat(reports).hasValue(1);
    }

    @Test
    void longsCompareExactlyBeyondDoublePrecision() {
        assertThat(matches(field("n", new Document("$gt", 9007199254740992L)), "{\"n\": {\"$numberLong\": \"9007199254740993\"}}"))
                .isTrue();
        assertThat(matches(field("n", new Document("$eq", 9007199254740992.0)), "{\"n\": {\"$numberLong\": \"9007199254740993\"}}"))
                .isFalse();
    }

    @Test
    void theScalarGuardOfAPredicateKeepsAnArrayOutOfBothSidesOfARule() {
        Document notArray = new Document("$not", NOT_ARRAY);

        assertThat(matches(field("n", notArray), "{}")).isTrue();
        assertThat(matches(field("n", notArray), "{\"n\": [1]}")).isFalse();
    }

    @Test
    void aDecimalIsNeverJudgedByMembership_becauseDocumentDbMatchesItThereUnlikeItsEquality() {
        String decimal = "{\"n\": {\"$numberDecimal\": \"5.5\"}}";

        assertThat(matches(field("n", new Document("$in", List.of(5.5))), decimal)).isFalse();
        assertThat(matches(field("n", new Document("$nin", List.of(5.5))), decimal)).isFalse();
        assertThat(matches(field("n", new Document("$nin", List.of(1))), "{\"n\": [{\"$numberDecimal\": \"1\"}]}")).isFalse();
        assertThat(matches(field("n", new Document("$in", List.of(5.5))), "{\"n\": 5.5}")).isTrue();
    }
}
