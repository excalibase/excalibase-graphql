package io.github.excalibase.mysql;

import io.github.excalibase.SqlDialect.CursorColumn;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.SchemaInfo.ColumnDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

class MysqlCursorColumnTest {

    private static final MysqlDialect DIALECT = new MysqlDialect();

    /** Every data type MySQL 8 reports in information_schema, with a declaration as it writes one. */
    private static final Map<String, String> DATA_TYPES = Map.ofEntries(
            entry("tinyint", "tinyint"), entry("smallint", "smallint unsigned"), entry("mediumint", "mediumint"),
            entry("int", "int unsigned"), entry("bigint", "bigint"), entry("decimal", "decimal(30,10)"),
            entry("float", "float"), entry("double", "double"), entry("bit", "bit(8)"), entry("char", "char(3)"),
            entry("varchar", "varchar(10)"), entry("binary", "binary(16)"), entry("varbinary", "varbinary(8)"),
            entry("tinyblob", "tinyblob"), entry("blob", "blob"), entry("mediumblob", "mediumblob"),
            entry("longblob", "longblob"), entry("tinytext", "tinytext"), entry("text", "text"),
            entry("mediumtext", "mediumtext"), entry("longtext", "longtext"), entry("enum", "enum('a','b')"),
            entry("set", "set('a','b')"), entry("date", "date"), entry("time", "time(6)"),
            entry("datetime", "datetime(6)"), entry("timestamp", "timestamp(3)"), entry("year", "year"),
            entry("json", "json"), entry("geometry", "geometry"), entry("point", "point"),
            entry("linestring", "linestring"), entry("polygon", "polygon"), entry("multipoint", "multipoint"),
            entry("multilinestring", "multilinestring"), entry("multipolygon", "multipolygon"),
            entry("geomcollection", "geomcollection"), entry("vector", "vector(3)"));

    /** The types that have no text form comparing as ORDER BY sorts them. */
    private static final Set<String> REFUSED = Set.of("json", "geometry", "point", "linestring", "polygon",
            "multipoint", "multilinestring", "multipolygon", "geomcollection", "vector");

    @Test
    void everyDataTypeTheLoaderRegisters_hasAnExactPairOrIsRefused() {
        SchemaInfo info = new SchemaInfo();
        DATA_TYPES.forEach((dataType, columnType) -> MysqlColumnTypes.register(info, "t", dataType, dataType, columnType));

        assertThat(info.getColumns("t")).hasSize(DATA_TYPES.size());
        for (String column : info.getColumns("t")) {
            Optional<CursorColumn> pair = DIALECT.cursorColumn("c.`v`", declared(DATA_TYPES.get(column), null));
            assertThat(pair.isPresent()).as(column).isEqualTo(!REFUSED.contains(column));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "bigint|-9223372036854775808|abc", "bigint unsigned|18446744073709551615|-5", "int|7|1.5",
            "decimal(30,10)|-1.1000000001|1,5", "float|1.6777216E7|abc", "double|-0.30000000000000004|NaN",
            "date|2026-01-31|2026-02-30", "date|0001-01-01|0000-00-00", "date|0001-01-01|0000-01-01", "date|2026-01-31|2026-00-31",
            "date|2026-01-31|2026-01-00", "date|2024-02-29|2026-02-29",
            "datetime(6)|2026-01-01 10:00:00.000001|2026-00-00 10:00:00",
            "timestamp(3)|2026-01-01 23:59:59|2026-01-01 24:00:00", "time(6)|-838:59:59.000000|10:60:00",
            "year|2026|-1", "binary(16)|00FFab|0", "blob|''|zz", "bit(64)|18446744073709551615|1e3",
            "enum('a')|1|a", "set('a')|9223372036854775808|a,b"})
    void cursorValueOutOfShape_isRefused(String columnType, String taken, String refused) {
        CursorColumn pair = DIALECT.cursorColumn("c.`v`", declared(columnType, null)).orElseThrow();

        assertThat(pair.shape().test(taken)).as(taken).isTrue();
        assertThat(pair.shape().test(refused)).as(refused).isFalse();
    }

    @Test
    void positionComparedColumns_compareByPositionOrBits() {
        for (String columnType : List.of("enum('a')", "bit(8)")) {
            assertThat(DIALECT.cursorColumn("c.`v`", declared(columnType, null)).orElseThrow().compare())
                    .isEqualTo("c.`v`+0");
        }
        CursorColumn set = DIALECT.cursorColumn("c.`v`", declared("set('a')", null)).orElseThrow();
        assertThat(set.compare()).isEqualTo("CAST(c.`v` AS UNSIGNED)");
        assertThat(set.sortsByCompare()).isTrue();
    }

    @Test
    void paddingCollation_writesALongValueAsTooLong_andNoPadWritesTheColumn() {
        CursorColumn padded = DIALECT.cursorColumn("c.`v`", declared("text", "utf8mb4_general_ci")).orElseThrow();
        CursorColumn noPad = DIALECT.cursorColumn("c.`v`", declared("text", "utf8mb4_0900_ai_ci")).orElseThrow();

        assertThat(padded.write()).contains("WEIGHT_STRING(c.`v`)", "@@max_sort_length");
        assertThat(noPad.write()).isEqualTo("c.`v`");
        assertThat(padded.read().apply(":after_1")).isEqualTo(":after_1");
    }

    private static ColumnDeclaration declared(String columnType, String collation) {
        return new ColumnDeclaration(columnType, collation == null ? null : "utf8mb4", collation);
    }
}
