package io.github.excalibase;

import io.github.excalibase.support.SqliteFile;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link TrueFalseFilterContract} on SQLite, whose true/false column holds 1 and 0. */
class SqliteTrueFalseFilterIntegrationTest extends TrueFalseFilterContract {

    private static final SqliteFile DATABASE = SqliteFile.create(TABLE.formatted("BOOLEAN") + ";\n");

    @Override
    public Map<String, String> getProperties() {
        return DATABASE.engine("shop");
    }

    @Override
    String rest() {
        return "/shop/api/v1/flags";
    }

    @Override
    String graphqlPath() {
        return "/shop/graphql";
    }

    @Override
    String field() {
        return "mainFlags";
    }

    @Override
    void execute(String sql) {
        DATABASE.run(sql + ";\n");
    }

    @Override
    List<String> rows() {
        try (Connection connection = DriverManager.getConnection(DATABASE.url());
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT id, note, CASE WHEN flag IS NULL THEN 'null' "
                     + "WHEN flag = 1 THEN 'true' WHEN flag = 0 THEN 'false' ELSE 'text:' || flag END FROM flags ORDER BY id")) {
            List<String> rows = new ArrayList<>();
            while (result.next()) {
                rows.add(result.getString(1) + ":" + result.getString(2) + ":" + result.getString(3));
            }
            return rows;
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    @DisplayName("rows that already hold true or other text: an equal filter misses them, a not-equal filter and its delete take them")
    void rowsThatAlreadyHoldText() {
        execute("INSERT INTO flags (id, note, flag) VALUES (5, 'seed', 'true'), (6, 'seed', 'abc')");

        assertThat(http.getUnencoded(rest() + "?select=id&order=id.asc&flag=eq.true").json().get("data").findValuesAsText("id"))
                .containsExactly("2", "3");
        assertThat(http.getUnencoded(rest() + "?select=id&order=id.asc&flag=neq.true").json().get("data").findValuesAsText("id"))
                .containsExactly("1", "5", "6");
        http.graphql(graphqlPath(), "mutation { deleteMainFlags(where: { flag: { neq: \"true\" } }) { id } }");

        assertThat(rows()).containsExactly("2:seed:true", "3:seed:true", "4:seed:null");
    }

    /** The query that finds rows holding text in the true/false column, as the release note gives it. */
    static final String FIND_TEXT = "SELECT id FROM flags WHERE typeof(flag) = 'text'";
    /** The update that puts text spellings of true and false right, as the release note gives it. */
    static final String MEND_TEXT = "UPDATE flags SET flag = (lower(trim(flag)) IN ('true', 't', 'yes', 'y', 'on', '1')) "
            + "WHERE typeof(flag) = 'text' AND lower(trim(flag)) IN "
            + "('true', 't', 'yes', 'y', 'on', '1', 'false', 'f', 'no', 'n', 'off', '0')";

    @Test
    @DisplayName("the release note's query finds rows holding text, and its update turns true and false spellings into 1 and 0")
    void theReleaseNoteQueriesFindAndMendTextRows() throws SQLException {
        execute("INSERT INTO flags (id, note, flag) VALUES (5, 'seed', 'true'), (6, 'seed', 'No'), (7, 'seed', 'abc')");
        List<String> found = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(DATABASE.url());
             Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(FIND_TEXT)) {
            while (result.next()) {
                found.add(result.getString(1));
            }
        }
        assertThat(found).containsExactly("5", "6", "7");

        execute(MEND_TEXT);

        assertThat(rows()).containsExactly("1:seed:false", "2:seed:true", "3:seed:true", "4:seed:null", "5:seed:true",
                "6:seed:false", "7:seed:text:abc");
        assertThat(http.getUnencoded(rest() + "?select=id&order=id.asc&flag=eq.true").json().get("data").findValuesAsText("id"))
                .containsExactly("2", "3", "5");
    }
}
