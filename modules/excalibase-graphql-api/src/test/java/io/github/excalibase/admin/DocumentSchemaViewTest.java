package io.github.excalibase.admin;

import io.github.excalibase.spi.DocumentCollection;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentSchemaViewTest {

    private static DocumentCollection collection(String name) {
        return new DocumentCollection(name, List.of(
                new DocumentCollection.Field("id", "objectid", true, List.of("_eq", "_is_null"), "text"),
                new DocumentCollection.Field("total", "int4", false, List.of("_eq", "_gt"), "number")));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tablesOf(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("tables");
    }

    @Test
    void eachCollectionIsATableOfTheDatabaseSortedByNameWithNoFunctions() {
        Map<String, Object> view = DocumentSchemaView.of("shop", List.of(collection("orders"), collection("customers")));

        assertThat(view).containsEntry("database", "document").containsEntry("functions", List.of());
        assertThat(tablesOf(view)).extracting(table -> table.get("name")).containsExactly("customers", "orders");
        assertThat(tablesOf(view)).allSatisfy(table -> assertThat(table)
                .containsEntry("schema", "shop").containsEntry("kind", "table").containsEntry("document", true)
                .containsEntry("references", List.of()).containsEntry("referencedBy", List.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachColumnCarriesItsTypeKeyAndTheComparisonsARuleMayMake() {
        Map<String, Object> view = DocumentSchemaView.of("shop", List.of(collection("orders")));

        List<Map<String, Object>> columns = (List<Map<String, Object>>) tablesOf(view).getFirst().get("columns");

        assertThat(columns.getFirst()).containsEntry("name", "id").containsEntry("type", "objectid")
                .containsEntry("primaryKey", true).containsEntry("ruleInput", "text");
        assertThat(columns.get(1)).containsEntry("primaryKey", false).containsEntry("ruleOperators", List.of("_eq", "_gt"))
                .containsEntry("ruleInput", "number");
    }
}
