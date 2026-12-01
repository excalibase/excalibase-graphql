package io.github.excalibase.mongodb;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Relations are declared, never guessed from names, and a declaration that cannot be followed is refused at start. */
class CatalogRelationsTest {

    private static final String COLLECTIONS = "collections";
    private static final String RELATIONS = "relations";
    private static final String NAME = "name";
    private static final String FIELDS = "fields";
    private static final String CUSTOMER_ID = "customerId";
    private static final String USERS = "users";
    private static final String ORDERS = "orders";
    private static final String OBJECT_ID = "objectId";

    private static Catalog catalog(Map<String, Object> orderRelations, Map<String, Object> userFields) {
        return Catalog.fromSettings(Map.of(COLLECTIONS, List.of(
                Map.of(NAME, ORDERS, FIELDS, Map.of(CUSTOMER_ID, OBJECT_ID, "total", "int"), RELATIONS, orderRelations),
                Map.of(NAME, USERS, FIELDS, userFields))));
    }

    private static Throwable refusal(Map<String, Object> orderRelations) {
        Map<String, Object> userFields = users();
        return catchThrowable(() -> catalog(orderRelations, userFields));
    }

    private static Throwable refusal(List<Map<String, Object>> collections) {
        Map<String, Object> settings = Map.of(COLLECTIONS, collections);
        return catchThrowable(() -> Catalog.fromSettings(settings));
    }

    private static Map<String, Object> users() {
        return Map.of(NAME, "string");
    }

    @Test
    void aNameThatLooksLikeAReferenceIsNotARelationUntilItIsDeclared() {
        Catalog catalog = catalog(Map.of(), users());

        assertThat(catalog.collection(ORDERS).orElseThrow().relations()).isEmpty();
    }

    @Test
    void theThreeShapesAreRead() {
        Catalog catalog = Catalog.fromSettings(Map.of(COLLECTIONS, List.of(
                Map.of(NAME, ORDERS, FIELDS, Map.of(CUSTOMER_ID, OBJECT_ID), RELATIONS, Map.of(
                        "customer", Map.of("to", USERS, "field", CUSTOMER_ID),
                        "tags", Map.of("to", "tags", "field", "tagIds", "array", true))),
                Map.of(NAME, USERS, RELATIONS, Map.of(ORDERS, Map.of("to", ORDERS, "mappedBy", CUSTOMER_ID))),
                Map.of(NAME, "tags"))));

        var orders = catalog.collection(ORDERS).orElseThrow().relations();
        assertThat(orders.get("customer").kind()).isEqualTo(Relation.Kind.ONE);
        assertThat(orders.get("tags").kind()).isEqualTo(Relation.Kind.MANY);
        assertThat(catalog.collection(USERS).orElseThrow().relations().get(ORDERS).kind()).isEqualTo(Relation.Kind.BACK);
    }

    @Test
    void aRelationToAnUnknownCollectionIsRefused() {
        assertThat(refusal(Map.of("customer", Map.of("to", "nobody", "field", CUSTOMER_ID))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("nobody");
    }

    @Test
    void aReferenceColumnThatIsNotDeclaredIsRefused() {
        assertThat(refusal(Map.of("customer", Map.of("to", USERS, "field", "ghost"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ghost");
    }

    @Test
    void aReferenceColumnOfTheWrongKindIsRefused() {
        assertThat(refusal(Map.of("customer", Map.of("to", USERS, "field", "total"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("total");
    }

    @Test
    void aReverseRelationNeedsTheColumnOnTheOtherSide() {
        assertThat(refusal(List.of(
                Map.of(NAME, USERS, RELATIONS, Map.of(ORDERS, Map.of("to", ORDERS, "mappedBy", "ghost"))),
                Map.of(NAME, ORDERS))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ghost");
    }

    @Test
    void aRelationNeedsExactlyOneOfFieldAndMappedBy() {
        assertThat(refusal(Map.of("customer", Map.of("to", USERS))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(refusal(Map.of("customer", Map.of("to", USERS, "field", CUSTOMER_ID, "mappedBy", "x"))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aRelationCannotTakeTheNameOfAFieldOrOfTheId() {
        assertThat(refusal(Map.of("total", Map.of("to", USERS, "field", CUSTOMER_ID))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("total");
        assertThat(refusal(Map.of("id", Map.of("to", USERS, "field", CUSTOMER_ID))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anArrayColumnCannotShareANameWithADeclaredField() {
        assertThat(refusal(Map.of("others", Map.of("to", USERS, "field", CUSTOMER_ID, "array", true))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(CUSTOMER_ID);
    }

    @Test
    void theIdKindOfTheTargetMustMatchTheReference() {
        assertThat(refusal(List.of(
                Map.of(NAME, ORDERS, FIELDS, Map.of(CUSTOMER_ID, "string"), RELATIONS,
                        Map.of("customer", Map.of("to", USERS, "field", CUSTOMER_ID))),
                Map.of(NAME, USERS))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(USERS);
    }
}
