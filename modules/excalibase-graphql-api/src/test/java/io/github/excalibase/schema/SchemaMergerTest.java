package io.github.excalibase.schema;

import io.github.excalibase.schema.SchemaInfo.ColumnDeclaration;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaMergerTest {

    @Test
    void aTableDeletedFromWithoutARowLock_staysSoUnderItsQualifiedName() {
        SchemaInfo source = new SchemaInfo();
        source.addColumn("ledger", "id", "int");
        source.addColumn("seats", "id", "int");
        source.deleteWithoutLock("ledger");
        SchemaInfo target = new SchemaInfo();

        new SchemaMerger().merge(target, "app", source);

        assertThat(target.locksBeforeDelete("app.ledger")).isFalse();
        assertThat(target.locksBeforeDelete("app.seats")).isTrue();
    }

    @Test
    void aForeignTable_staysForeignUnderItsQualifiedName() {
        SchemaInfo source = new SchemaInfo();
        source.addColumn("remote", "id", "int");
        source.addColumn("seats", "id", "int");
        source.addForeignTable("remote");
        SchemaInfo target = new SchemaInfo();

        new SchemaMerger().merge(target, "app", source);

        assertThat(target.isForeignTable("app.remote")).isTrue();
        assertThat(target.isForeignTable("app.seats")).isFalse();
    }

    @Test
    void theForeignMarkIsKept() {
        SchemaInfo source = new SchemaInfo();
        source.addColumn("parent", "id", "int");
        source.addColumn("seats", "id", "int");
        source.addReachesForeign("parent");
        SchemaInfo target = new SchemaInfo();

        new SchemaMerger().merge(target, "app", source);

        assertThat(target.reachesForeign("app.parent")).isTrue();
        assertThat(target.reachesForeign("app.seats")).isFalse();
    }

    @Test
    void aMergedColumnKeepsItsFullTextIndex() {
        SchemaInfo source = new SchemaInfo();
        source.addColumn("article", "body", "text");
        source.addColumn("article", "title", "varchar");
        source.addFullTextColumn("article", "body");
        SchemaInfo target = new SchemaInfo();

        new SchemaMerger().merge(target, "app", source);

        assertThat(target.isFullTextColumn("app.article", "body")).isTrue();
        assertThat(target.isFullTextColumn("app.article", "title")).isFalse();
    }

    @Test
    void aColumnsDeclaration_followsItUnderTheQualifiedTable() {
        SchemaInfo loaded = new SchemaInfo();
        loaded.addColumn("notes", "pinned", "tinyint");
        loaded.addColumnDeclaration("notes", "pinned", new ColumnDeclaration("tinyint(1)", null, null));
        loaded.addColumn("notes", "id", "int");
        SchemaInfo merged = new SchemaInfo();

        new SchemaMerger().merge(merged, "shop", loaded);

        assertThat(merged.getColumnDeclaration("shop.notes", "pinned")).isEqualTo(new ColumnDeclaration("tinyint(1)", null, null));
        assertThat(merged.getColumnDeclaration("shop.notes", "id")).isNull();
    }

    @Test
    void twoPairsThatJoinToTheSameKey_areRefusedNotMerged() {
        SchemaInfo dottedSchema = new SchemaInfo();
        dottedSchema.addColumn("c", "id", "int");
        SchemaInfo dottedTable = new SchemaInfo();
        dottedTable.addColumn("b.c", "name", "text");
        SchemaInfo merged = new SchemaInfo();
        SchemaMerger merger = new SchemaMerger();
        merger.merge(merged, "a.b", dottedSchema);

        assertThatThrownBy(() -> merger.merge(merged, "a", dottedTable))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a.b.c");
        assertThat(merged.getColumns("a.b.c")).containsExactly("id");
        assertThat(merged.getTableSchema("a.b.c")).isEqualTo("a.b");
    }

    @Test
    void mergingTheSameSchemaTwice_isNotACollision() {
        SchemaInfo source = new SchemaInfo();
        source.addColumn("c", "id", "int");
        SchemaInfo merged = new SchemaInfo();
        SchemaMerger merger = new SchemaMerger();
        merger.merge(merged, "a", source);

        assertThatCode(() -> merger.merge(merged, "a", source)).doesNotThrowAnyException();
    }
}
