package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MySQL number columns filtered with text, in REST and GraphQL: a number finds its rows, and text that is no
 * number is refused naming the column, with every row left as it was. Rows: 1 holds 0 (year 2000), 2 holds 1
 * or 1.5 (2010), 3 holds 10 (2020), 4 holds nothing.
 */
class MysqlNumericFilterIntegrationTest extends EngineIntegrationTest {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    private static final String REST = "/test-proj/api/v1/nums";
    private static final String GRAPHQL = "/test-proj/graphql";
    private static final String FIELD = "testNums";

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.mysql(database, "test-proj");
        execute("CREATE TABLE nums (id INT PRIMARY KEY, note VARCHAR(20), c_tinyint TINYINT, c_year YEAR, c_float FLOAT, "
                + "c_double DOUBLE, c_decimal DECIMAL(10,2), c_bit BIT(8))");
        return properties;
    }

    @BeforeEach
    void seed() {
        execute("DELETE FROM nums");
        execute("INSERT INTO nums VALUES (1, 'seed', 0, 2000, 0, 0, 0, b'0'), (2, 'seed', 1, 2010, 1.5, 1.5, 1.5, b'1'), "
                + "(3, 'seed', 10, 2020, 10, 10, 10, b'1010'), (4, 'seed', NULL, NULL, NULL, NULL, NULL, NULL)");
    }

    private static void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(sql, failure);
        }
    }

    private static List<String> rows() {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT CONCAT_WS(':', id, note, IFNULL(c_tinyint, 'null')) FROM nums ORDER BY id")) {
            List<String> rows = new ArrayList<>();
            while (result.next()) {
                rows.add(result.getString(1));
            }
            return rows;
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static final List<String> ALL_ROWS = List.of("1:seed:0", "2:seed:1", "3:seed:10", "4:seed:null");

    private List<String> restIds(String filter) {
        HttpAnswer answer = http.getUnencoded(REST + "?select=id&order=id.asc&" + filter);
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        return ids(answer.json().get("data"));
    }

    private List<String> graphqlIds(String column, String condition) {
        JsonNode body = http.graphql(GRAPHQL, "{ " + FIELD + "(orderBy: { id: ASC }, where: { " + column + ": { "
                + condition + " } }) { id } }").json();
        assertThat(body.get("errors")).as(body.toString()).isNull();
        return ids(body.get("data").get(FIELD));
    }

    private static List<String> ids(JsonNode rows) {
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.get("id").asText()));
        return ids;
    }

    private static void assertRefused(HttpAnswer answer, String column) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().get("code").asText()).isEqualTo("invalid_value");
        assertThat(answer.body()).contains("'" + column + "'");
    }

    private void assertGraphqlRefused(String document, String column) {
        assertGraphqlRefused(http.graphql(GRAPHQL, document), column);
    }

    private static void assertGraphqlRefused(HttpAnswer answer, String column) {
        JsonNode body = answer.json();
        assertThat(body.get("errors")).as(body.toString()).isNotNull();
        assertThat(body.get("errors").get(0).get("message").asText()).contains("'" + column + "'");
    }

    @Test
    @DisplayName("text that is no number is refused on a tinyint column instead of finding the rows holding 0")
    void aTextOperandThatIsNoNumberIsRefusedOnATinyintColumn() {
        for (String filter : List.of("eq.abc", "neq.abc", "in.(1,abc)", "gt.abc", "lt.abc")) {
            assertRefused(http.getUnencoded(REST + "?c_tinyint=" + filter), "c_tinyint");
        }
        assertGraphqlRefused("{ " + FIELD + "(where: { c_tinyint: { eq: \"abc\" } }) { id } }", "c_tinyint");
        assertGraphqlRefused("{ " + FIELD + "(where: { c_tinyint: { neq: \"abc\" } }) { id } }", "c_tinyint");
        assertGraphqlRefused("{ " + FIELD + "(where: { c_tinyint: { in: [\"1\", \"abc\"] } }) { id } }", "c_tinyint");
        assertGraphqlRefused(http.postJson(GRAPHQL, Map.of("query", "query ($v: String) { " + FIELD
                + "(where: { c_tinyint: { eq: $v } }) { id } }", "variables", Map.of("v", "abc"))), "c_tinyint");
    }

    @ParameterizedTest
    @CsvSource({"c_tinyint, NaN", "c_year, abc", "c_year, true", "c_year, NaN", "c_bit, abc", "c_bit, true",
            "c_float, NaN", "c_double, Infinity", "c_decimal, NaN"})
    @DisplayName("text MySQL would read as 0 is refused on tinyint, year, bit, float, double and decimal columns")
    void textMysqlWouldReadAsZeroIsRefused(String column, String word) {
        assertRefused(http.getUnencoded(REST + "?" + column + "=eq." + word), column);
        assertRefused(http.getUnencoded(REST + "?" + column + "=in.(1," + word + ")"), column);
        assertGraphqlRefused("{ " + FIELD + "(where: { " + column + ": { eq: \"" + word + "\" } }) { id } }", column);
    }

    @ParameterizedTest
    @CsvSource({"c_tinyint, abc", "c_year, abc", "c_float, NaN"})
    @DisplayName("a delete or update filtered with text that is no number is refused and every row is left as it was")
    void aRefusedDeleteOrUpdateLeavesEveryRow(String column, String word) {
        for (String filter : List.of("eq." + word, "neq." + word, "in.(1," + word + ")")) {
            assertRefused(http.delete(REST + "?" + column + "=" + filter), column);
            assertRefused(http.patchJson(REST + "?" + column + "=" + filter, Map.of("note", "hit")), column);
            assertThat(rows()).as(filter).isEqualTo(ALL_ROWS);
        }
        assertGraphqlRefused("mutation { deleteTestNums(where: { " + column + ": { neq: \"" + word + "\" } }) { id } }", column);
        assertGraphqlRefused("mutation { updateTestNums(where: { " + column + ": { eq: \"" + word + "\" } }, "
                + "input: { note: \"hit\" }) { id } }", column);
        assertThat(rows()).isEqualTo(ALL_ROWS);
    }

    @Test
    @DisplayName("numbers written as text still find their rows, and a fraction on a whole-number column finds none")
    void numbersWrittenAsTextStillFindTheirRows() {
        assertThat(restIds("c_tinyint=eq.10")).containsExactly("3");
        assertThat(restIds("c_tinyint=eq.10.5")).isEmpty();
        assertThat(restIds("c_tinyint=gt.0")).containsExactly("2", "3");
        assertThat(restIds("c_tinyint=in.(0,10)")).containsExactly("1", "3");
        assertThat(restIds("c_year=eq.2010")).containsExactly("2");
        assertThat(restIds("c_float=eq.1.5")).containsExactly("2");
        assertThat(restIds("c_double=lt.10")).containsExactly("1", "2");
        assertThat(restIds("c_decimal=eq.10")).containsExactly("3");
        assertThat(restIds("c_bit=eq.10")).containsExactly("3");
        assertThat(graphqlIds("c_tinyint", "eq: \"10\"")).containsExactly("3");
        assertThat(graphqlIds("c_tinyint", "eq: \"10.5\"")).isEmpty();
        assertThat(graphqlIds("c_year", "eq: \"2020\"")).containsExactly("3");
    }

    @Test
    @DisplayName("a comma after the last item of a list on a number column is left out, and the list finds its rows")
    void aCommaAfterTheLastItemOfANumberListIsLeftOut() {
        assertThat(restIds("id=in.(1,2,)")).containsExactly("1", "2");
        assertThat(restIds("id=notin.(1,2,)")).containsExactly("3", "4");
        assertThat(restIds("c_decimal=in.(0,10,)")).containsExactly("1", "3");
    }

    @Test
    @DisplayName("true and false on a tinyint column find the rows holding 1 and 0, and is null the row without a value")
    void trueAndFalseOnATinyintFindOneAndZero() {
        assertThat(restIds("c_tinyint=eq.true")).containsExactly("2");
        assertThat(restIds("c_tinyint=eq.false")).containsExactly("1");
        assertThat(restIds("c_tinyint=eq.%20true")).containsExactly("2");
        assertThat(graphqlIds("c_tinyint", "eq: \"true\"")).containsExactly("2");
        assertThat(graphqlIds("c_tinyint", "eq: \"false\"")).containsExactly("1");
        assertThat(restIds("c_tinyint=is.null")).containsExactly("4");
        assertThat(graphqlIds("c_tinyint", "isNull: true")).containsExactly("4");
    }
}
