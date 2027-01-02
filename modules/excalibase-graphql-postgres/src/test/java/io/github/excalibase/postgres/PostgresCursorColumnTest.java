package io.github.excalibase.postgres;

import io.github.excalibase.SqlDialect.CursorColumn;
import io.github.excalibase.schema.SchemaInfo.ColumnDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresCursorColumnTest {

    private static final PostgresDialect DIALECT = new PostgresDialect();

    @ParameterizedTest
    @ValueSource(strings = {"real", "double precision", "numeric(10,2)", "bit(3)", "timestamp(3) with time zone",
            "text[]", "public.citext[]", "jsonb", "oid", "bytea"})
    void everyOrderableType_writesTextAndReadsItsDeclaredType(String type) {
        CursorColumn pair = DIALECT.cursorColumn("c.\"v\"", new ColumnDeclaration(type, null, null)).orElseThrow();

        assertThat(pair.write()).isEqualTo("c.\"v\"::text");
        assertThat(pair.compare()).isEqualTo("c.\"v\"");
        assertThat(pair.read().apply(":after_1")).isEqualTo("CAST(:after_1 AS " + type + ")");
    }

    @Test
    void aTypeOfItsOwn_isComparedInsideAnArray_soItsOwnSortOrderApplies() {
        CursorColumn pair = DIALECT.cursorColumn("c.\"v\"",
                new ColumnDeclaration("ext.citext", null, null, true)).orElseThrow();

        assertThat(pair.write()).isEqualTo("c.\"v\"::text");
        assertThat(pair.compare()).isEqualTo("CASE WHEN c.\"v\" IS NOT NULL THEN ARRAY[c.\"v\"] END");
        assertThat(pair.read().apply(":after_1")).isEqualTo("ARRAY[CAST(:after_1 AS ext.citext)]");
    }

    @Test
    void aColumnWithNoDeclaration_hasNoPair() {
        assertThat(DIALECT.cursorColumn("c.\"v\"", null)).isEmpty();
    }

    @Test
    void aCursorPageWritesFloatsWholeWhateverTheServerIsSetTo() {
        assertThat(new PostgresDialect().exactTextStatement())
                .contains("SELECT /* excalibase:platform */ set_config('extra_float_digits', '3', true)");
    }
}
