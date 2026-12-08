package io.github.excalibase.config.ws;

import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.schema.AccessPlans.RealtimeAccess;
import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Behind the separate sinks, a delivery itself refuses a change of the other kind with the same name. */
class RealtimeGateKindTest {

    private static final CDCEvent ROW = new CDCEvent("INSERT", "app", "orders", "{}", 1L);
    private static final CDCEvent DOCUMENT = new CDCEvent("INSERT", "app", "orders", "{}", 1L, CDCEvent.DOCUMENT_KIND);

    private static RealtimeGate.Delivery delivery(boolean documents) {
        return new RealtimeGate.Delivery(new RealtimeAccess("app.orders", mock(ChangeFilter.class), null, new SchemaInfo(), 1,
                documents));
    }

    @Test
    @DisplayName("a document subscription takes the collection's documents and refuses a row of the same name")
    void documentSubscriptionTakesOnlyDocuments() {
        assertThat(delivery(true).isFor(DOCUMENT)).isTrue();
        assertThat(delivery(true).isFor(ROW)).isFalse();
    }

    @Test
    @DisplayName("a table subscription takes the table's rows and refuses a document of the same name")
    void tableSubscriptionTakesOnlyRows() {
        assertThat(delivery(false).isFor(ROW)).isTrue();
        assertThat(delivery(false).isFor(DOCUMENT)).isFalse();
    }

    @Test
    @DisplayName("the pass-through path, which has no plan, takes rows only")
    void passThroughTakesOnlyRows() {
        RealtimeGate.Delivery open = new RealtimeGate.Delivery(null);

        assertThat(open.isFor(ROW)).isTrue();
        assertThat(open.isFor(DOCUMENT)).isFalse();
    }

    @Test
    @DisplayName("a dotted schema and a dotted table that join to the same key each refuse the other's changes")
    void dottedNamesThatJoinAlikeAreNotEachOthers() {
        SchemaInfo view = new SchemaInfo();
        view.setTableSchema("a.b.c", "a.b");
        RealtimeGate.Delivery dottedSchema = new RealtimeGate.Delivery(
                new RealtimeAccess("a.b.c", mock(ChangeFilter.class), null, view, 1, false));
        CDCEvent ofDottedSchema = new CDCEvent("INSERT", "a.b", "c", "{}", 1L);
        CDCEvent ofDottedTable = new CDCEvent("INSERT", "a", "b.c", "{}", 1L);

        assertThat(dottedSchema.isFor(ofDottedSchema)).isTrue();
        assertThat(dottedSchema.isFor(ofDottedTable)).isFalse();
    }

    @Test
    @DisplayName("a table whose schema is a prefix of a dotted table name keeps its own pair")
    void dottedTableUnderPlainSchema() {
        SchemaInfo view = new SchemaInfo();
        view.setTableSchema("a.b.c", "a");
        RealtimeGate.Delivery dottedTable = new RealtimeGate.Delivery(
                new RealtimeAccess("a.b.c", mock(ChangeFilter.class), null, view, 1, false));

        assertThat(dottedTable.isFor(new CDCEvent("INSERT", "a", "b.c", "{}", 1L))).isTrue();
        assertThat(dottedTable.isFor(new CDCEvent("INSERT", "a.b", "c", "{}", 1L))).isFalse();
    }
}
