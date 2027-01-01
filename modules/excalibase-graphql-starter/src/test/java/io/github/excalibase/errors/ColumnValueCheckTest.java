package io.github.excalibase.errors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ColumnValueCheckTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "uuid|a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
            "uuid|A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11",
            "uuid|{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}",
            "uuid|a0eebc999c0b4ef8bb6d6bb9bd380a11",
            "integer|42",
            "int4|-7",
            "bigint|+9000000000",
            "int|3",
            "smallint|1",
            "numeric|19.99",
            "decimal|1e5",
            "double precision|NaN",
            "real|-Infinity",
            "boolean|true",
            "boolean|FALSE",
            "boolean|t",
            "boolean|yes",
            "bool|1",
            "bool|0",
            "tinyint|10",
            "tinyint|10.5",
            "tinyint|-3",
            "tinyint|true",
            "tinyint|False",
            "year|2024",
            "bit|10",
            "bit|\\x0a",
            "float|11.5",
            "double|-1e3",
            "decimal|19.99",
            "text|anything",
            "timestamp with time zone|not checked here",
    })
    void wellFormedValues_pass(String type, String value) {
        assertThatCode(() -> ColumnValueCheck.require("t", "c", type, value)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "uuid|not-a-uuid",
            "uuid|a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a1",
            "integer|abc",
            "bigint|1.5",
            "numeric|ten",
            "float8|1,5",
            "boolean|abc",
            "boolean|2",
            "boolean|NaN",
            "bool|10",
            "tinyint|abc",
            "tinyint|NaN",
            "tinyint|t",
            "year|abc",
            "year|true",
            "bit|abc",
            "float|NaN",
            "double|Infinity",
            "decimal|-inf",
    })
    void malformedValues_areInvalidValuesNamingTheColumn(String type, String value) {
        assertThatThrownBy(() -> ColumnValueCheck.require("public.orders", "ref", type, value))
                .isInstanceOf(DataErrorException.class)
                .hasMessageContaining("'ref'")
                .satisfies(thrown -> {
                    DataError error = ((DataErrorException) thrown).error();
                    assertThat(error.code()).isEqualTo(DataError.INVALID_VALUE);
                    assertThat(error.column()).isEqualTo("ref");
                    assertThat(error.status()).isEqualTo(400);
                });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"boolean|''", "tinyint|''", "year|' '"})
    void emptyText_isRefusedOnTrueFalseAndMysqlNumberColumns(String type, String value) {
        assertThatThrownBy(() -> ColumnValueCheck.require("t", "c", type, value)).isInstanceOf(DataErrorException.class);
    }

    @Test
    void postgresNumbersStillTakeNaNAndInfinity() {
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "numeric", "NaN")).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "float8", "Infinity")).doesNotThrowAnyException();
    }

    @Test
    void comparable_readsTrueFalseWordsAsBooleans() {
        assertThat(ColumnValueCheck.comparable("boolean", "1")).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.comparable("BOOLEAN", "t")).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.comparable("bool", "no")).isEqualTo(Boolean.FALSE);
        assertThat(ColumnValueCheck.comparable("tinyint", "TRUE")).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.comparable("tinyint", "false")).isEqualTo(Boolean.FALSE);
        assertThat(ColumnValueCheck.comparable("tinyint", "10")).isEqualTo("10");
        assertThat(ColumnValueCheck.comparable("integer", "1")).isEqualTo("1");
        assertThat(ColumnValueCheck.comparable("boolean", Boolean.TRUE)).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.comparable(null, "1")).isEqualTo("1");
    }

    @Test
    void numbersOnATrueFalseColumn_takeOnlyOneAndZero() {
        assertThatCode(() -> ColumnValueCheck.require("t", "flag", "boolean", 1)).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "flag", "boolean", 0L)).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "flag", "boolean", true)).doesNotThrowAnyException();
        for (Object number : List.of(2, -1, new BigDecimal("1.5"), 1.0, BigInteger.TEN)) {
            assertThatThrownBy(() -> ColumnValueCheck.require("t", "flag", "boolean", number))
                    .as(String.valueOf(number)).isInstanceOf(DataErrorException.class).hasMessageContaining("'flag'");
        }
        assertThat(ColumnValueCheck.comparable("boolean", 1)).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.comparable("boolean", 0)).isEqualTo(Boolean.FALSE);
    }

    @Test
    void aListOrObjectWhereOneValueIsMeant_isRefusedOnJudgedTypes() {
        for (String type : List.of("boolean", "tinyint", "integer", "numeric", "uuid", "year")) {
            assertThatThrownBy(() -> ColumnValueCheck.require("t", "c", type, List.of(1)))
                    .as(type).isInstanceOf(DataErrorException.class);
            assertThatThrownBy(() -> ColumnValueCheck.require("t", "c", type, Map.of("a", 1)))
                    .as(type).isInstanceOf(DataErrorException.class);
        }
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "jsonb", Map.of("a", 1))).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "text", List.of("a"))).doesNotThrowAnyException();
    }

    @Test
    void requireTruth_readsTrueFalseWordsAndOneOrZero_andRefusesTheRest() {
        assertThat(ColumnValueCheck.requireTruth("t", "c", "isNull", true)).isTrue();
        assertThat(ColumnValueCheck.requireTruth("t", "c", "isNull", "yes")).isTrue();
        assertThat(ColumnValueCheck.requireTruth("t", "c", "isNull", 0)).isFalse();
        for (Object operand : java.util.Arrays.asList("abc", "", 2, null, "[true]")) {
            assertThatThrownBy(() -> ColumnValueCheck.requireTruth("t", "c", "isNull", operand))
                    .as(String.valueOf(operand)).isInstanceOf(DataErrorException.class).hasMessageContaining("'c'");
        }
    }

    @Test
    void aPostgresBitColumnIsNotJudged() {
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "bit(8)", "x0A")).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "bit varying(8)", "B101")).doesNotThrowAnyException();
    }

    @Test
    void writable_storesTrueFalseWordsAsBooleans_andRefusesOtherText() {
        assertThat(ColumnValueCheck.writable("t", "flag", "boolean", "t")).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.writable("t", "flag", "boolean", "0")).isEqualTo(Boolean.FALSE);
        assertThat(ColumnValueCheck.writable("t", "flag", "boolean", Boolean.TRUE)).isEqualTo(Boolean.TRUE);
        assertThat(ColumnValueCheck.writable("t", "n", "integer", "abc")).isEqualTo("abc");
        assertThatThrownBy(() -> ColumnValueCheck.writable("t", "flag", "bool", "abc"))
                .isInstanceOf(DataErrorException.class).hasMessageContaining("'flag'");
        assertThat(ColumnValueCheck.writable("t", "flag", "boolean", 1)).isEqualTo(Boolean.TRUE);
        assertThatThrownBy(() -> ColumnValueCheck.writable("t", "flag", "boolean", 2)).isInstanceOf(DataErrorException.class);
        assertThatThrownBy(() -> ColumnValueCheck.writable("t", "flag", "boolean", List.of(true)))
                .isInstanceOf(DataErrorException.class);
    }

    @Test
    void nonStringValues_andUnknownTypes_pass() {
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "integer", BigInteger.TEN)).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "c", null, "x")).doesNotThrowAnyException();
        assertThatCode(() -> ColumnValueCheck.require("t", "c", "uuid", null)).doesNotThrowAnyException();
    }

    @Test
    void jsonTextMustParse() {
        for (String json : new String[] {"{\"a\":1}", "[1,2]", "\"quoted\"", "5", "true"}) {
            assertThatCode(() -> ColumnValueCheck.requireJson("t", "meta", json)).as(json).doesNotThrowAnyException();
        }
        assertThatThrownBy(() -> ColumnValueCheck.requireJson("t", "meta", "not json"))
                .isInstanceOfSatisfying(DataErrorException.class, e -> assertThat(e.error().column()).isEqualTo("meta"));
        assertThatThrownBy(() -> ColumnValueCheck.requireJson("t", "meta", ""))
                .isInstanceOf(DataErrorException.class);
        assertThatThrownBy(() -> ColumnValueCheck.requireJson("t", "meta", "1 2"))
                .isInstanceOf(DataErrorException.class);
        // Only the syntax is judged here; a large value is counted where the request's values are.
        String longKey = "{\"" + "k".repeat(300_000) + "\":1}";
        assertThatCode(() -> ColumnValueCheck.requireJson("t", "meta", longKey)).doesNotThrowAnyException();
    }

    @Test
    void aBinaryValueWithBadHexIsRefusedNamingTheColumn() {
        for (String type : new String[] {"bytea", "blob", "varbinary", "binary"}) {
            assertThatThrownBy(() -> ColumnValueCheck.require("t", "data", type, "\\xzz")).as(type)
                    .isInstanceOfSatisfying(DataErrorException.class, e -> assertThat(e.error().column()).isEqualTo("data"));
            assertThatThrownBy(() -> ColumnValueCheck.require("t", "data", type, "\\x623")).as(type)
                    .hasMessage("Invalid value for column 'data' of t: \"\\x623\" is not \\x followed by pairs of hex digits");
            assertThatCode(() -> ColumnValueCheck.require("t", "data", type, "\\x6231")).as(type)
                    .doesNotThrowAnyException();
            assertThatCode(() -> ColumnValueCheck.require("t", "data", type, "raw text")).as(type)
                    .doesNotThrowAnyException();
        }
    }
}
