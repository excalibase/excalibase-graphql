package io.github.excalibase.admin;

import io.github.excalibase.spi.DocumentCollection;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The schema answer for a document database: each collection as a table of its declared fields, and no functions. */
final class DocumentSchemaView {

    static final String DATABASE_KEY = "database";
    /** Marks a table as a collection: the console then speaks the document database's GraphQL, not the SQL one. */
    static final String DOCUMENT_KEY = "document";

    private DocumentSchemaView() {
    }

    static Map<String, Object> of(String database, List<DocumentCollection> collections) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put(DATABASE_KEY, DOCUMENT_KEY);
        view.put("tables", collections.stream().sorted(Comparator.comparing(DocumentCollection::name))
                .map(collection -> table(database, collection)).toList());
        view.put("functions", List.of());
        return view;
    }

    private static Map<String, Object> table(String database, DocumentCollection collection) {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("schema", database);
        table.put("name", collection.name());
        table.put("kind", "table");
        table.put(DOCUMENT_KEY, true);
        List<Map<String, Object>> columns = new ArrayList<>();
        for (DocumentCollection.Field field : collection.fields()) {
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("name", field.name());
            column.put("type", field.type());
            column.put("primaryKey", field.key());
            column.put("ruleOperators", field.ruleOperators());
            column.put("ruleInput", field.ruleInput());
            columns.add(column);
        }
        table.put("columns", columns);
        table.put("references", List.of());
        table.put("referencedBy", List.of());
        return table;
    }
}
