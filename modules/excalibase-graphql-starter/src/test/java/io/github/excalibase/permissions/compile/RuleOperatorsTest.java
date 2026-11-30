package io.github.excalibase.permissions.compile;

import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RuleOperatorsTest {

    private static final String TABLE = "public.items";
    private static final String EQUALITY = "_eq";
    private static final String NOT_EQUAL = "_neq";
    private static final String LIST = "_in";
    private static final String NOT_IN_LIST = "_nin";
    private static final String NULL_TEST = "_is_null";
    private static final String LIKE = "_like";
    private static final String GREATER = "_gt";

    private SchemaInfo schema;

    @BeforeEach
    void reflect() {
        schema = new SchemaInfo();
        schema.setTableSchema(TABLE, "public");
        schema.addColumn(TABLE, "id", "int8");
        schema.addColumn(TABLE, "name", "text");
        schema.addColumn(TABLE, "active", "bool");
        schema.addColumn(TABLE, "owner", "uuid");
        schema.addColumn(TABLE, "made_at", "timestamptz");
        schema.addColumn(TABLE, "weird", "no such type!");
    }

    private RuleOperators.ColumnRule of(String column) {
        return RuleOperators.of(PermissionDialect.POSTGRES, schema, TABLE, column);
    }

    @Test
    void aNumberTakesComparisonsAndListsButNotLike() {
        RuleOperators.ColumnRule rule = of("id");

        assertThat(rule.operators()).contains(EQUALITY, NOT_EQUAL, GREATER, "_lte", LIST, NOT_IN_LIST, NULL_TEST)
                .doesNotContain(LIKE, "_nlike");
        assertThat(rule.input()).isEqualTo("number");
    }

    @Test
    void textTakesLikeAndOrdering() {
        assertThat(of("name").operators()).contains(EQUALITY, LIKE, "_nlike", GREATER, LIST, NULL_TEST);
        assertThat(of("name").input()).isEqualTo("text");
    }

    @Test
    void aBooleanTakesOnlyEqualityAndTheNullTest() {
        RuleOperators.ColumnRule rule = of("active");

        assertThat(rule.operators()).containsExactly(EQUALITY, NOT_EQUAL, NULL_TEST);
        assertThat(rule.input()).isEqualTo("boolean");
    }

    @Test
    void aUuidIsNotOrdered() {
        assertThat(of("owner").operators()).containsExactly(EQUALITY, NOT_EQUAL, LIST, NOT_IN_LIST, NULL_TEST);
    }

    @Test
    void aTimestampIsOrderedAndTakesNoLike() {
        assertThat(of("made_at").operators()).contains(GREATER, "_lt").doesNotContain(LIKE);
    }

    @Test
    void aColumnTheDialectCannotTypeOffersNothing() {
        assertThat(of("weird").operators()).isEmpty();
    }

    @Test
    void anUnknownColumnOffersNothing() {
        assertThat(of("missing").operators()).isEmpty();
    }

    @Test
    void everyOperatorOfferedIsOneTheGrammarReads() {
        for (String column : new String[] {"id", "name", "active", "owner", "made_at"}) {
            assertThat(of(column).operators()).allSatisfy(name ->
                    assertThat(ComparisonOperator.fromJsonName(name)).isPresent());
        }
    }

    private RuleOperators.ColumnRule mysql(String columnType) {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema("shop.items", "shop");
        info.addColumn("shop.items", "c", "tinyint");
        info.addColumnDeclaration("shop.items", "c", new SchemaInfo.ColumnDeclaration(columnType, null, null));
        return RuleOperators.of(PermissionDialect.MYSQL, info, "shop.items", "c");
    }

    @Test
    void mysqlTinyint1IsABoolean() {
        RuleOperators.ColumnRule rule = mysql("tinyint(1)");

        assertThat(rule.operators()).containsExactly(EQUALITY, NOT_EQUAL, NULL_TEST);
        assertThat(rule.input()).isEqualTo("boolean");
    }

    @Test
    void mysqlEnumIsEqualityAndListsOnly() {
        RuleOperators.ColumnRule rule = mysql("enum('a','b')");

        assertThat(rule.operators()).containsExactly(EQUALITY, NOT_EQUAL, LIST, NOT_IN_LIST, NULL_TEST);
    }

    @Test
    void mysqlWiderIntegerIsANumberThatOrders() {
        RuleOperators.ColumnRule rule = mysql("int unsigned");

        assertThat(rule.input()).isEqualTo("number");
        assertThat(rule.operators()).contains(GREATER);
    }

    @Test
    void mysqlColumnWithoutADeclarationOffersNothing() {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema("shop.items", "shop");
        info.addColumn("shop.items", "c", "int");

        assertThat(RuleOperators.of(PermissionDialect.MYSQL, info, "shop.items", "c").operators()).containsExactly(NULL_TEST);
    }
}
