package io.github.excalibase.errors;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class RefusedStatementsTest {

    private static final DataError COLUMN = DataError.unknownColumn("42703").naming("doomed");
    private static final DataError TABLE = DataError.unknownTable("42P01").naming("order_items");

    private static Throwable ran(String sql) {
        return new BadSqlGrammarException("query", sql, new SQLException("x", "42703"));
    }

    @Test
    void aNameTheRequestAndTheStatementBothUse_isTheCallers() {
        assertThat(RefusedStatements.namedByCaller(COLUMN, ran("SELECT c.\"doomed\" FROM t c"),
                "/p/api/v1/t select=id,doomed")).isTrue();
    }

    @Test
    void aNameOnlyTheStatementUses_isNotTheCallers() {
        assertThat(RefusedStatements.namedByCaller(COLUMN, ran("SELECT 1 FROM t WHERE doomed = 1"),
                "/p/api/v1/t select=undoomed")).isFalse();
    }

    @Test
    void aNameOnlyTheRequestUses_isNotTheCallers() {
        assertThat(RefusedStatements.namedByCaller(COLUMN, ran("INSERT INTO t (id) VALUES (1)"),
                "{doomed=1}")).isFalse();
    }

    @Test
    void withoutTheStatement_theRequestDecides() {
        SQLException bare = new SQLException("x", "42703");

        assertThat(RefusedStatements.namedByCaller(COLUMN, bare, "{ t { doomed } }")).isTrue();
        assertThat(RefusedStatements.namedByCaller(COLUMN, bare, "{ t { id } }")).isFalse();
    }

    @Test
    void aTableSpelledAsAGraphqlField_isTheCallers() {
        Throwable failure = ran("SELECT 1 FROM public.order_items");

        assertThat(RefusedStatements.namedByCaller(TABLE, failure, "{ publicOrderItems { id } }")).isTrue();
        assertThat(RefusedStatements.namedByCaller(TABLE, failure, "{ publicOrders { id } }")).isFalse();
    }

    @Test
    void aRefusalThatNamesNothing_isTheCallersValue() {
        assertThat(RefusedStatements.namedByCaller(DataError.invalidSearch("42601"), ran("SELECT 1"), "")).isTrue();
    }

    @Test
    void onlyNameRefusalsAreLoggedByCodeAlone() {
        assertThat(RefusedStatements.codeOnly(ran("SELECT 1"))).contains("42703");
        assertThat(RefusedStatements.codeOnly(new SQLException("x", "42S02", 1146))).contains("1146");
        assertThat(RefusedStatements.codeOnly(new SQLException("x", "55000"))).isEmpty();
        assertThat(RefusedStatements.codeOnly(new IllegalStateException())).isEmpty();
    }
}
