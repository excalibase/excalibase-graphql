package io.github.excalibase.access;

import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RoleViewLockTest {

    @Test
    void aRolesSchema_keepsWhichTablesAreDeletedFromWithoutARowLock() {
        SchemaInfo reflected = new SchemaInfo();
        reflected.addColumn("public.ledger", "id", "int4");
        reflected.addColumn("public.seats", "id", "int4");
        reflected.deleteWithoutLock("public.ledger");

        SchemaInfo view = RoleView.build(reflected, Map.of("public.ledger", rules("public.ledger"),
                "public.seats", rules("public.seats")));

        assertThat(view.locksBeforeDelete("public.ledger")).isFalse();
        assertThat(view.locksBeforeDelete("public.seats")).isTrue();
    }

    @Test
    void aRolesSchema_keepsWhichTablesAreForeign() {
        SchemaInfo reflected = new SchemaInfo();
        reflected.addColumn("public.remote", "id", "int4");
        reflected.addColumn("public.seats", "id", "int4");
        reflected.addForeignTable("public.remote");

        SchemaInfo view = RoleView.build(reflected, Map.of("public.remote", rules("public.remote"),
                "public.seats", rules("public.seats")));

        assertThat(view.isForeignTable("public.remote")).isTrue();
        assertThat(view.isForeignTable("public.seats")).isFalse();
    }

    @Test
    void theForeignMarkIsKept() {
        SchemaInfo reflected = new SchemaInfo();
        reflected.addColumn("public.parent", "id", "int4");
        reflected.addColumn("public.seats", "id", "int4");
        reflected.addReachesForeign("public.parent");

        SchemaInfo view = RoleView.build(reflected, Map.of("public.parent", rules("public.parent"),
                "public.seats", rules("public.seats")));

        assertThat(view.reachesForeign("public.parent")).isTrue();
        assertThat(view.reachesForeign("public.seats")).isFalse();
    }

    @Test
    void aRolesSchema_keepsWhichTypesAreRanges() {
        SchemaInfo reflected = new SchemaInfo();
        reflected.addColumn("public.seats", "id", "span");
        reflected.addRangeType("span");

        assertThat(RoleView.build(reflected, Map.of("public.seats", rules("public.seats"))).getRangeTypes()).containsExactly("span");
    }

    @Test
    void aRolesSchema_keepsHowItsColumnsAreDeclared() {
        SchemaInfo reflected = new SchemaInfo();
        reflected.addColumn("public.seats", "id", "int4");
        reflected.addColumnDeclaration("public.seats", "id", new SchemaInfo.ColumnDeclaration("integer", null, null));

        SchemaInfo view = RoleView.build(reflected, Map.of("public.seats", rules("public.seats")));

        assertThat(view.getColumnDeclaration("public.seats", "id").columnType()).isEqualTo("integer");
    }

    private static TableRules rules(String table) {
        return new TableRules(table, Optional.of(new TableRules.SelectRule(null, Set.of("id"), null, false)),
                Optional.empty(), Optional.empty(), Optional.empty());
    }
}
