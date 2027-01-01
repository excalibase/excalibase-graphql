package io.github.excalibase.compiler;

import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.security.RlsOp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The where of an update or delete: a group or column that adds no condition, a containment of nothing and an
 * isNull without a value are refused. Conditions that hold for every row or for none are folded, so a not of one
 * turns it into the other. Reads take the same where as before, apart from that folding.
 */
class FilterBuilderWriteFilterTest {

    private static final String TABLE = "docs";

    private static SchemaInfo schema() {
        SchemaInfo info = new SchemaInfo();
        info.addColumn(TABLE, "id", "bigint");
        info.addColumn(TABLE, "title", "text");
        info.addColumn(TABLE, "meta", "jsonb");
        info.addColumn(TABLE, "tags", "text[]");
        return info;
    }

    private static List<String> build(String where, RlsOp op) {
        return build(where, op, Map.of());
    }

    private static List<String> build(String where, RlsOp op, Map<String, Object> variables) {
        Document doc = Parser.parse("query($v: Boolean) { docs(where: " + where + ") { id } }");
        Field field = (Field) doc.getDefinitionsOfType(OperationDefinition.class).getFirst()
                .getSelectionSet().getSelections().getFirst();
        FilterBuilder builder = new FilterBuilder(new FilterBuilderFailLoudTest.PortableDialect(), 100, schema(), "public");
        List<String> conditions = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        ScopedValue.where(FilterBuilder.CURRENT_VARIABLES, variables)
                .run(() -> builder.buildWhereConditions(field, "t", params, conditions, TABLE, op));
        return conditions;
    }

    /** A variable inside the list is resolved before the list is judged: [$x] with $x = [] binds as {{}}. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { tags: { contains: [$x] } }                | contains
            { tags: { contains: [$x, $x] } }            | contains
            { tags: { arrayContains: [$x] } }           | arrayContains
            { tags: { arrayHasAll: [$x, []] } }         | arrayHasAll
            { tags: { containedBy: [$x] } }             | containedBy
            { id: { gte: 1 }, tags: { contains: [[$x]] } } | contains
            """)
    void anArrayContainmentWhoseVariablesHoldNoElement_isRefusedInAWrite(String where, String operator) {
        for (RlsOp op : new RlsOp[] {RlsOp.UPDATE, RlsOp.DELETE}) {
            assertThatThrownBy(() -> build(where, op, Map.of("x", List.of()))).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("'" + operator + "' on column 'tags' of an update or delete needs a list or object that is not empty");
        }
    }


    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { or: [] }                                          | 'or' in an update or delete needs at least one filter
            { and: [] }                                         | 'and' in an update or delete needs at least one filter
            { not: {} }                                         | 'not' in an update or delete needs at least one filter
            { or: [{}] }                                        | 'or' in an update or delete needs at least one filter
            { and: {} }                                         | 'and' in an update or delete needs at least one filter
            { id: { eq: 1 }, or: [{ id: { eq: 2 } }, {}] }      | 'or' in an update or delete needs at least one filter
            { and: [{ id: { eq: 1 } }, { not: { or: [] } }] }   | 'or' in an update or delete needs at least one filter
            { id: {} }                                          | The filter on column 'id' of an update or delete needs at least one operator
            { meta: { contains: {} } }                          | 'contains' on column 'meta' of an update or delete needs a list or object that is not empty
            { meta: { containedBy: [] } }                       | 'containedBy' on column 'meta' of an update or delete needs a list or object that is not empty
            { meta: { contains: " [ ] " } }                     | 'contains' on column 'meta' of an update or delete needs a list or object that is not empty
            { tags: { contains: "{}" } }                        | 'contains' on column 'tags' of an update or delete needs a list or object that is not empty
            { tags: { arrayHasAll: "[]" } }                     | 'arrayHasAll' on column 'tags' of an update or delete needs a list or object that is not empty
            { tags: { contains: [[]] } }                        | 'contains' on column 'tags' of an update or delete needs a list or object that is not empty
            { tags: { contains: [[], [[]]] } }                  | 'contains' on column 'tags' of an update or delete needs a list or object that is not empty
            { tags: { arrayContains: "{{}}" } }                 | 'arrayContains' on column 'tags' of an update or delete needs a list or object that is not empty
            { tags: { arrayHasAll: " [ [ ] ] " } }              | 'arrayHasAll' on column 'tags' of an update or delete needs a list or object that is not empty
            { id: { isNull: null } }                            | 'isNull' on column 'id' of an update or delete needs true or false
            { id: { isNotNull: $v } }                           | 'isNotNull' on column 'id' of an update or delete needs true or false
            """)
    void aPartThatNarrowsNothing_isRefusedInAnUpdateAndADelete(String where, String message) {
        for (RlsOp op : new RlsOp[] {RlsOp.UPDATE, RlsOp.DELETE}) {
            assertThatThrownBy(() -> build(where, op)).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
        }
    }

    @Test
    void aReadTakesEmptyGroupsAsBefore() {
        for (String where : List.of("{ or: [] }", "{ not: {} }", "{ id: {} }", "{ or: [{}] }", "{}")) {
            assertThat(build(where, RlsOp.SELECT)).as(where).isEmpty();
        }
    }

    /** The conditions each where comes down to in a read. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { not: { id: { notIn: [] } } }                                    | 1 = 0
            { not: { not: { not: { id: { notIn: [] } } } } }                  | 1 = 0
            { title: { eq: "a" }, not: { or: [{ id: { notIn: [] } }] } }      | 1 = 0
            { not: { or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] } }       | 1 = 0
            { id: { in: [] } }                                                | 1 = 0
            { title: { eq: "a" }, id: { notIn: [] } }                         | t."title" = :p_title_eq_0
            { title: { eq: "a" }, not: { id: { in: [] } } }                   | t."title" = :p_title_eq_0
            { or: [{ title: { eq: "a" }, id: { notIn: [] } }] }               | ((t."title" = :p_title_eq_0))
            """)
    void constantConditionsAreFoldedInARead(String where, String condition) {
        assertThat(build(where, RlsOp.SELECT)).containsExactly(condition);
    }

    /** In a write, a plain empty notIn beside a real condition is left out, and a not of one matches no row. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { not: { id: { notIn: [] } } }                                    | 1 = 0
            { id: { in: [] } }                                                | 1 = 0
            { title: { eq: "a" }, id: { notIn: [] } }                         | t."title" = :p_title_eq_0
            { or: [{ title: { eq: "a" }, id: { notIn: [] } }] }               | ((t."title" = :p_title_eq_0))
            { and: [{ title: { eq: "a" } }, { id: { notIn: [] } }] }          | t."title" = :p_title_eq_0
            """)
    void aWriteKeepsItsRealConditions(String where, String condition) {
        assertThat(build(where, RlsOp.DELETE)).containsExactly(condition);
    }

    /** In a write, a group (or, and, not) that every row passes is refused, also beside a real condition. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { title: { eq: "a" }, or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }                 | or
            { title: { eq: "a" }, and: [{ or: [{ id: { notIn: [] } }, { id: { eq: 2 } }] }] }      | or
            { title: { eq: "a" }, not: { id: { in: [] } } }                                         | not
            { not: { not: { id: { notIn: [] } } } }                                                 | not
            { title: { eq: "a" }, and: [{ id: { notIn: [] } }] }                                    | and
            { not: { or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] } }                             | or
            """)
    void aGroupEveryRowPasses_isRefusedInAWrite(String where, String operator) {
        for (RlsOp op : new RlsOp[] {RlsOp.UPDATE, RlsOp.DELETE}) {
            assertThatThrownBy(() -> build(where, op)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("'" + operator + "' in an update or delete needs a condition that narrows the rows");
        }
    }

    /** A where that every row passes is refused in a write and adds no condition to a read. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            { id: { notIn: [] } }
            { not: { id: { in: [] } } }
            { or: [{ id: { eq: 1 } }, { id: { notIn: [] } }] }
            { and: [{ id: { notIn: [] } }], not: { not: { id: { notIn: [] } } } }
            """)
    void aWhereTrueForEveryRow_isRefusedInAWrite(String where) {
        for (RlsOp op : new RlsOp[] {RlsOp.UPDATE, RlsOp.DELETE}) {
            assertThatThrownBy(() -> build(where, op)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("needs a condition that narrows the rows");
        }
        assertThat(build(where, RlsOp.SELECT)).isEmpty();
    }

    /** {@code where: {}} is refused in a write and adds no condition to a read. */
    @Test
    void anEmptyWhere_isRefusedInAWrite() {
        assertThatThrownBy(() -> build("{}", RlsOp.DELETE)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The filter of an update or delete needs a condition that narrows the rows");
        assertThat(build("{}", RlsOp.SELECT)).isEmpty();
    }
}
