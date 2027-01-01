package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A true/false column filtered with text, in REST and GraphQL: the words for true and false find their rows, and
 * any other text is refused naming the column, with every row left as it was. Fixture: {@code flags(id, note,
 * flag)} with row 1 false, rows 2 and 3 true and row 4 without a value.
 */
abstract class TrueFalseFilterContract extends EngineIntegrationTest {

    static final String TABLE = "CREATE TABLE flags (id INT PRIMARY KEY, note VARCHAR(20), flag %s)";
    private static final List<String> ALL_ROWS = List.of("1:seed:false", "2:seed:true", "3:seed:true", "4:seed:null");

    abstract String rest();

    abstract String graphqlPath();

    /** The GraphQL query field of the flags table, e.g. {@code testFlags}. */
    abstract String field();

    abstract void execute(String sql);

    /** Every row as {@code id:note:flag}, read from the database itself, in id order. */
    abstract List<String> rows();

    @BeforeEach
    void seed() {
        execute("DELETE FROM flags");
        execute("INSERT INTO flags (id, note, flag) VALUES (1, 'seed', false), (2, 'seed', true), (3, 'seed', true), "
                + "(4, 'seed', NULL)");
    }

    private String mutationSuffix() {
        return Character.toUpperCase(field().charAt(0)) + field().substring(1);
    }

    private List<String> restIds(String filter) {
        HttpAnswer answer = http.getUnencoded(rest() + "?select=id&order=id.asc&" + filter);
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        return ids(answer.json().get("data"));
    }

    private List<String> graphqlIds(String condition) {
        JsonNode body = http.graphql(graphqlPath(), "{ " + field() + "(orderBy: { id: ASC }, where: { flag: { "
                + condition + " } }) { id } }").json();
        assertThat(body.get("errors")).as(body.toString()).isNull();
        return ids(body.get("data").get(field()));
    }

    private static List<String> ids(JsonNode rows) {
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.get("id").asText()));
        return ids;
    }

    private static void assertRefusedNamingTheColumn(HttpAnswer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().get("code").asText()).isEqualTo("invalid_value");
        assertThat(answer.body()).contains("'flag'");
    }

    private String whereType() {
        return mutationSuffix() + "WhereInput";
    }

    private void assertGraphqlRefusedNamingTheColumn(String document) {
        assertGraphqlRefusedNamingTheColumn(http.graphql(graphqlPath(), document));
    }

    private static void assertGraphqlRefusedNamingTheColumn(HttpAnswer answer) {
        JsonNode body = answer.json();
        assertThat(body.get("errors")).as(body.toString()).isNotNull();
        assertThat(body.get("errors").get(0).get("message").asText()).contains("'flag'");
    }

    @Test
    @DisplayName("true, 1, t and yes find the true rows; false, 0, f and no the false row, in REST and GraphQL")
    void theWordsForTrueAndFalseFindTheirRows() {
        for (String word : List.of("true", "TRUE", "1", "t", "yes")) {
            assertThat(restIds("flag=eq." + word)).as(word).containsExactly("2", "3");
            assertThat(graphqlIds("eq: \"" + word + "\"")).as(word).containsExactly("2", "3");
        }
        for (String word : List.of("false", "0", "f", "no")) {
            assertThat(restIds("flag=eq." + word)).as(word).containsExactly("1");
            assertThat(graphqlIds("eq: \"" + word + "\"")).as(word).containsExactly("1");
        }
        assertThat(restIds("flag=in.(1,0)")).containsExactly("1", "2", "3");
        assertThat(graphqlIds("eq: true")).containsExactly("2", "3");
        assertThat(graphqlIds("eq: false")).containsExactly("1");
    }

    @Test
    @DisplayName("is null and a GraphQL null still find the row without a value")
    void nullStillFindsTheRowWithoutAValue() {
        assertThat(restIds("flag=is.null")).containsExactly("4");
        assertThat(graphqlIds("isNull: true")).containsExactly("4");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "NaN", "2", "10"})
    @DisplayName("a read with text that is neither true nor false is refused naming the column")
    void aReadWithAnotherWordIsRefused(String word) {
        assertRefusedNamingTheColumn(http.getUnencoded(rest() + "?flag=eq." + word));
        assertRefusedNamingTheColumn(http.getUnencoded(rest() + "?flag=neq." + word));
        assertRefusedNamingTheColumn(http.getUnencoded(rest() + "?flag=in.(true," + word + ")"));
        assertGraphqlRefusedNamingTheColumn("{ " + field() + "(where: { flag: { eq: \"" + word + "\" } }) { id } }");
        assertGraphqlRefusedNamingTheColumn("{ " + field() + "(where: { flag: { neq: \"" + word + "\" } }) { id } }");
    }

    @Test
    @DisplayName("an empty operand on a true/false column is refused")
    void anEmptyOperandIsRefused() {
        assertRefusedNamingTheColumn(http.getUnencoded(rest() + "?flag=eq."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "2"})
    @DisplayName("a delete or update filtered with another word is refused and every row is left as it was")
    void aRefusedDeleteOrUpdateLeavesEveryRow(String word) {
        for (String filter : List.of("flag=eq." + word, "flag=neq." + word, "flag=in.(true," + word + ")")) {
            assertRefusedNamingTheColumn(http.delete(rest() + "?" + filter));
            assertRefusedNamingTheColumn(http.patchJson(rest() + "?" + filter, Map.of("note", "hit")));
            assertThat(rows()).as(filter).isEqualTo(ALL_ROWS);
        }
        for (String op : List.of("eq", "neq")) {
            assertGraphqlRefusedNamingTheColumn("mutation { delete" + mutationSuffix() + "(where: { flag: { " + op
                    + ": \"" + word + "\" } }) { id } }");
            assertGraphqlRefusedNamingTheColumn("mutation { update" + mutationSuffix() + "(where: { flag: { " + op
                    + ": \"" + word + "\" } }, input: { note: \"hit\" }) { id } }");
            assertThat(rows()).as(op).isEqualTo(ALL_ROWS);
        }
    }

    private HttpAnswer graphql(String document, Map<String, Object> variables) {
        return http.postJson(graphqlPath(), Map.of("query", document, "variables", variables));
    }

    @Test
    @DisplayName("an unquoted 1 or 0 finds the true or the false rows, in a literal and in a variable")
    void anUnquotedOneOrZeroFindsItsRows() {
        assertThat(graphqlIds("eq: 1")).containsExactly("2", "3");
        assertThat(graphqlIds("eq: 0")).containsExactly("1");
        JsonNode body = graphql("query ($v: Int) { " + field() + "(orderBy: { id: ASC }, where: { flag: { eq: $v } }) { id } }",
                Map.of("v", 1)).json();
        assertThat(body.get("errors")).as(body.toString()).isNull();
        assertThat(ids(body.get("data").get(field()))).containsExactly("2", "3");
    }

    @Test
    @DisplayName("a delete or update filtered with a number other than 1 or 0 is refused and every row is left as it was")
    void aNumberOtherThanOneOrZeroIsRefusedAndEveryRowIsLeft() {
        String delete = "mutation { delete" + mutationSuffix() + "(where: { flag: { %s } }) { id } }";
        String update = "mutation { update" + mutationSuffix() + "(where: { flag: { %s } }, input: { note: \"hit\" }) { id } }";
        for (String condition : List.of("neq: 2", "neq: 1.5", "eq: -1", "in: [1, 2]")) {
            assertGraphqlRefusedNamingTheColumn(delete.formatted(condition));
            assertGraphqlRefusedNamingTheColumn(update.formatted(condition));
        }
        assertGraphqlRefusedNamingTheColumn(graphql("mutation ($v: Int) { delete" + mutationSuffix()
                + "(where: { flag: { neq: $v } }) { id } }", Map.of("v", 2)));
        assertGraphqlRefusedNamingTheColumn(graphql("mutation ($v: Float) { delete" + mutationSuffix()
                + "(where: { flag: { neq: $v } }) { id } }", Map.of("v", 1.5)));
        assertGraphqlRefusedNamingTheColumn(graphql("mutation ($w: " + whereType() + ") { delete" + mutationSuffix()
                + "(where: $w) { id } }", Map.of("w", Map.of("flag", Map.of("neq", 2)))));

        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("a list or an object where one value is meant is refused and every row is left as it was")
    void aListOrObjectWhereOneValueIsMeantIsRefused() {
        for (String condition : List.of("eq: [1]", "neq: [2]", "neq: { a: 1 }")) {
            assertGraphqlRefusedNamingTheColumn("mutation { delete" + mutationSuffix() + "(where: { flag: { " + condition
                    + " } }) { id } }");
        }
        assertGraphqlRefusedNamingTheColumn(graphql("mutation ($w: " + whereType() + ") { delete" + mutationSuffix()
                + "(where: $w) { id } }", Map.of("w", Map.of("flag", Map.of("neq", List.of(1))))));
        assertRefusedNamingTheColumn(http.delete(rest() + "?flag=in.(true,)"));

        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("isNull and isNotNull read their operand as true or false, and refuse anything else")
    void theNullTestsReadTheirOperandAsTrueOrFalse() {
        assertThat(graphqlIds("isNull: \"yes\"")).containsExactly("4");
        assertThat(graphqlIds("isNull: 1")).containsExactly("4");
        assertThat(graphqlIds("isNull: false")).containsExactly("1", "2", "3");
        assertThat(graphqlIds("isNotNull: \"1\"")).containsExactly("1", "2", "3");
        assertThat(graphqlIds("isNotNull: \"no\"")).containsExactly("4");
        for (String condition : List.of("isNull: \"abc\"", "isNull: 2", "isNotNull: \"\"", "isNull: [true]")) {
            assertGraphqlRefusedNamingTheColumn("mutation { delete" + mutationSuffix() + "(where: { flag: { " + condition
                    + " } }) { id } }");
        }
        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("a REST delete filtered with 1 removes only the true rows")
    void aDeleteFilteredWithOneRemovesOnlyTheTrueRows() {
        HttpAnswer answer = http.delete(rest() + "?flag=eq.1");

        assertThat(answer.status()).as(answer.body()).isLessThan(300);
        assertThat(rows()).containsExactly("1:seed:false", "4:seed:null");
    }

    @Test
    @DisplayName("a REST update filtered with 0 changes only the false row")
    void anUpdateFilteredWithZeroChangesOnlyTheFalseRow() {
        HttpAnswer answer = http.patchJson(rest() + "?flag=eq.0", Map.of("note", "hit"));

        assertThat(answer.status()).as(answer.body()).isLessThan(300);
        assertThat(rows()).containsExactly("1:hit:false", "2:seed:true", "3:seed:true", "4:seed:null");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "t", "yes", "1", "false", "f", "no", "0"})
    @DisplayName("a true/false word written as text in REST or GraphQL is stored as the value it names")
    void aWrittenTrueFalseWordIsStoredAsItsValue(String word) {
        String stored = Boolean.toString(List.of("true", "t", "yes", "1").contains(word));
        HttpAnswer created = http.postJson(rest(), Map.of("id", 5, "note", "rest", "flag", word));
        assertThat(created.status()).as(created.body()).isLessThan(300);
        HttpAnswer changed = http.patchJson(rest() + "?id=eq.4", Map.of("flag", word));
        assertThat(changed.status()).as(changed.body()).isLessThan(300);
        JsonNode body = http.graphql(graphqlPath(), "mutation { create" + mutationSuffix() + "(input: { id: 6, note: \"graphql\", "
                + "flag: \"" + word + "\" }) { id } }").json();
        assertThat(body.get("errors")).as(body.toString()).isNull();
        body = http.graphql(graphqlPath(), "mutation { update" + mutationSuffix() + "(where: { id: { eq: 1 } }, input: { flag: \""
                + word + "\" }) { id } }").json();
        assertThat(body.get("errors")).as(body.toString()).isNull();

        assertThat(rows()).containsExactly("1:seed:" + stored, "2:seed:true", "3:seed:true", "4:seed:" + stored,
                "5:rest:" + stored, "6:graphql:" + stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "2", ""})
    @DisplayName("other text written to a true/false column in REST or GraphQL is refused naming the column, and nothing is stored")
    void aWrittenOtherWordIsRefusedAndNothingIsStored(String word) {
        assertRefusedNamingTheColumn(http.postJson(rest(), Map.of("id", 5, "note", "rest", "flag", word)));
        assertRefusedNamingTheColumn(http.patchJson(rest() + "?id=eq.1", Map.of("flag", word)));
        assertGraphqlRefusedNamingTheColumn("mutation { create" + mutationSuffix() + "(input: { id: 6, note: \"graphql\", flag: \""
                + word + "\" }) { id } }");
        assertGraphqlRefusedNamingTheColumn("mutation { update" + mutationSuffix() + "(where: { id: { eq: 1 } }, input: { flag: \""
                + word + "\" }) { id } }");

        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("a number other than 1 or 0, or a list, written to a true/false column is refused, and nothing is stored")
    void aWrittenNumberOtherThanOneOrZeroIsRefused() {
        for (Object value : List.of(2, 1.5, -1, List.of(true))) {
            assertRefusedNamingTheColumn(http.postJson(rest(), Map.of("id", 5, "note", "rest", "flag", value)));
            assertRefusedNamingTheColumn(http.patchJson(rest() + "?id=eq.1", Map.of("flag", value)));
        }
        for (String value : List.of("2", "1.5")) {
            assertGraphqlRefusedNamingTheColumn("mutation { create" + mutationSuffix() + "(input: { id: 6, note: \"graphql\", flag: "
                    + value + " }) { id } }");
            assertGraphqlRefusedNamingTheColumn("mutation { update" + mutationSuffix() + "(where: { id: { eq: 1 } }, input: { flag: "
                    + value + " }) { id } }");
        }

        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("1 and 0 written as numbers are stored as true and false")
    void oneAndZeroWrittenAsNumbersAreStoredAsTrueAndFalse() {
        HttpAnswer created = http.postJson(rest(), Map.of("id", 5, "note", "rest", "flag", 1));
        assertThat(created.status()).as(created.body()).isLessThan(300);
        JsonNode body = http.graphql(graphqlPath(), "mutation { update" + mutationSuffix()
                + "(where: { id: { eq: 2 } }, input: { flag: 0 }) { id } }").json();
        assertThat(body.get("errors")).as(body.toString()).isNull();

        assertThat(rows()).containsExactly("1:seed:false", "2:seed:false", "3:seed:true", "4:seed:null", "5:rest:true");
    }
}
