package io.github.excalibase.mongodb;

import io.github.excalibase.spi.DocumentCollection;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CollectionDescriptionsTest {

    private static List<DocumentCollection.Field> fieldsOf(Map<String, FieldKind> declared, FieldKind idKind) {
        Catalog catalog = Catalog.of(new CollectionDef("orders", idKind, declared));
        return CollectionDescriptions.of(catalog).getFirst().fields();
    }

    private static DocumentCollection.Field named(List<DocumentCollection.Field> fields, String name) {
        return fields.stream().filter(field -> field.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void theIdComesFirstAsTheKeyAndEveryDeclaredFieldFollowsInOrder() {
        Map<String, FieldKind> declared = new LinkedHashMap<>();
        declared.put("owner", FieldKind.STRING);
        declared.put("total", FieldKind.INT);

        List<DocumentCollection.Field> fields = fieldsOf(declared, FieldKind.OBJECT_ID);

        assertThat(fields).extracting(DocumentCollection.Field::name).containsExactly("id", "owner", "total");
        assertThat(fields).extracting(DocumentCollection.Field::key).containsExactly(true, false, false);
    }

    @Test
    void eachKindReadsAsAColumnTypeTheConsoleKnows() {
        Map<String, FieldKind> declared = new LinkedHashMap<>();
        for (FieldKind kind : FieldKind.values()) {
            declared.put("f_" + kind.name().toLowerCase(), kind);
        }

        List<DocumentCollection.Field> fields = fieldsOf(declared, FieldKind.STRING);

        assertThat(named(fields, "f_string").type()).isEqualTo("text");
        assertThat(named(fields, "f_object_id").type()).isEqualTo("objectid");
        assertThat(named(fields, "f_int").type()).isEqualTo("int4");
        assertThat(named(fields, "f_long").type()).isEqualTo("int8");
        assertThat(named(fields, "f_double").type()).isEqualTo("float8");
        assertThat(named(fields, "f_boolean").type()).isEqualTo("bool");
        assertThat(named(fields, "f_datetime").type()).isEqualTo("timestamptz");
    }

    @Test
    void aRuleOffersOnlyTheComparisonsTheEngineHasForTheKind() {
        Map<String, FieldKind> declared = new LinkedHashMap<>();
        declared.put("total", FieldKind.INT);
        declared.put("paid", FieldKind.BOOLEAN);
        declared.put("name", FieldKind.STRING);

        List<DocumentCollection.Field> fields = fieldsOf(declared, FieldKind.OBJECT_ID);

        assertThat(named(fields, "total").ruleOperators()).contains("_gt", "_lte", "_in", "_nin", "_is_null");
        assertThat(named(fields, "paid").ruleOperators()).containsExactlyInAnyOrder("_eq", "_neq", "_in", "_nin", "_is_null");
        assertThat(named(fields, "id").ruleOperators()).doesNotContain("_gt");
        assertThat(named(fields, "name").ruleOperators()).doesNotContain("_like");
    }

    @Test
    void aRuleValueIsANumberABooleanOrText() {
        Map<String, FieldKind> declared = new LinkedHashMap<>();
        declared.put("total", FieldKind.INT);
        declared.put("ratio", FieldKind.DOUBLE);
        declared.put("big", FieldKind.LONG);
        declared.put("paid", FieldKind.BOOLEAN);
        declared.put("at", FieldKind.DATETIME);

        List<DocumentCollection.Field> fields = fieldsOf(declared, FieldKind.OBJECT_ID);

        assertThat(List.of("total", "ratio", "big")).allSatisfy(name -> assertThat(named(fields, name).ruleInput()).isEqualTo("number"));
        assertThat(named(fields, "paid").ruleInput()).isEqualTo("boolean");
        assertThat(named(fields, "at").ruleInput()).isEqualTo("text");
        assertThat(named(fields, "id").ruleInput()).isEqualTo("text");
    }
}
