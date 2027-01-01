package io.github.excalibase.permissions.compile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SqliteSqlTest {

    private final SqliteSql sql = new SqliteSql();

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"A%|A*", "_eta|?eta", "a\\%b|a%b", "a\\_b|a_b", "%\\_%|*_*", "x*y|x[*]y",
            "what?|what[?]", "[a]|[[]a]", "a\\\\b|a\\b"})
    void likePattern_becomesTheGlobThatMatchesTheSame(String like, String glob) {
        assertThat(sql.likePattern(like)).isEqualTo(glob);
    }

    @Test
    void like_isGlob_soCaseSensitivityDoesNotDependOnThePragma() {
        assertThat(sql.like("t.\"title\"", ":p", false)).isEqualTo("t.\"title\" GLOB :p");
        assertThat(sql.like("t.\"title\"", ":p", true)).isEqualTo("t.\"title\" NOT GLOB :p");
    }

    @Test
    void imageRow_namesItsValuesInsideTheDerivedTable() {
        assertThat(sql.imageRow("img", List.of(":a", ":b"), List.of("x", "y")))
                .isEqualTo(" FROM (SELECT :a AS x, :b AS y) AS img");
    }

    @Test
    void declaredTypes_mapToTheKindsPermissionsCompareAs() {
        assertThat(SqliteSql.kindOf("INTEGER")).isEqualTo(ColumnType.Kind.BIGINT);
        assertThat(SqliteSql.kindOf("int")).isEqualTo(ColumnType.Kind.INTEGER);
        assertThat(SqliteSql.kindOf("VARCHAR(20)")).isEqualTo(ColumnType.Kind.TEXT);
        assertThat(SqliteSql.kindOf("TIMESTAMPTZ")).isEqualTo(ColumnType.Kind.TIMESTAMPTZ);
        assertThat(SqliteSql.kindOf("BLOB")).isNull();
        assertThat(SqliteSql.kindOf("")).isNull();
    }

    @Test
    void quote_doublesAQuoteInsideTheName() {
        assertThat(sql.quote("plain")).isEqualTo("\"plain\"");
        assertThat(sql.quote("a\"b")).isEqualTo("\"a\"\"b\"");
        assertThat(sql.quote("\"; DROP TABLE t; --")).isEqualTo("\"\"\"; DROP TABLE t; --\"");
    }

    @Test
    void namesSQLiteTreatsAsTextOrIntegers_areComparedAsThose() {
        assertThat(SqliteSql.kindOf("NVARCHAR(30)")).isEqualTo(ColumnType.Kind.TEXT);
        assertThat(SqliteSql.kindOf("native character")).isEqualTo(ColumnType.Kind.TEXT);
        assertThat(SqliteSql.kindOf("unsigned int")).isEqualTo(ColumnType.Kind.BIGINT);
    }

    @Test
    void storedTimestamp_readsSQLitesOwnDefaultInTheFormTheEngineWrites() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t (at TEXT)");
            statement.execute("INSERT INTO t VALUES ('2026-01-01 10:00:00'), ('2026-01-01 10:00:00.250'),"
                    + " ('2026-01-01T10:00:00.500000Z')");
            try (ResultSet rows = statement.executeQuery("SELECT " + SqliteSql.storedTimestamp("at", true)
                    + " FROM t ORDER BY rowid")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("2026-01-01T10:00:00.000000Z");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("2026-01-01T10:00:00.250000Z");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("2026-01-01T10:00:00.500000Z");
            }
        }
    }

    private static final String[] ZONES = {"", "Z", "+00:00", "+02:00", "-05:30", "+0200", "+02"};
    private static final int[] DIGITS = {0, 1, 2, 3, 4, 5, 6, 9};

    private static List<String> everyForm() {
        List<String> forms = new java.util.ArrayList<>();
        for (String separator : new String[] {"T", " "}) {
            for (int digits : DIGITS) {
                String fraction = digits == 0 ? "" : "." + "123456789".substring(0, digits);
                for (String zone : ZONES) {
                    forms.add("2024-01-02" + separator + "03:04:05" + fraction + zone);
                }
            }
        }
        return forms;
    }

    private static List<String> read(String expression, List<String> forms) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, at TEXT)");
            try (java.sql.PreparedStatement insert = connection.prepareStatement("INSERT INTO t (at) VALUES (?)")) {
                for (String form : forms) {
                    insert.setString(1, form);
                    insert.executeUpdate();
                }
                insert.setString(1, null);
                insert.executeUpdate();
            }
            List<String> read = new java.util.ArrayList<>();
            try (ResultSet rows = statement.executeQuery("SELECT " + expression + " FROM t ORDER BY id")) {
                while (rows.next()) {
                    read.add(rows.getString(1));
                }
            }
            return read;
        }
    }

    @Test
    void storedTimestamp_readsEveryIsoFormAsTheInstantItNames() throws Exception {
        io.github.excalibase.sqlite.SqliteDialect engine = new io.github.excalibase.sqlite.SqliteDialect();
        List<String> forms = everyForm();
        assertThat(forms).hasSize(112);
        List<String> withZone = read(SqliteSql.storedTimestamp("at", true), forms);
        List<String> withoutZone = read(SqliteSql.storedTimestamp("at", false), forms);
        for (int i = 0; i < forms.size(); i++) {
            // The engine takes a zone as +HH:MM; +HHMM and +HH, which other writers store, name the same offset.
            String asTheEngineTakesIt = forms.get(i).replaceAll("\\+02(00)?$", "+02:00");
            assertThat(withZone.get(i)).as("TIMESTAMPTZ " + forms.get(i))
                    .isEqualTo(engine.bindValue("timestamptz", asTheEngineTakesIt));
            assertThat(withoutZone.get(i)).as("TIMESTAMP " + forms.get(i))
                    .isEqualTo(engine.bindValue("timestamp", asTheEngineTakesIt));
        }
        assertThat(withZone.get(forms.size())).isNull();
        assertThat(withoutZone.get(forms.size())).isNull();
    }

    @Test
    void storedTimestamp_keepsTheEngineFormAndUnreadableTextAsTheyAre() throws Exception {
        List<String> kept = List.of("2024-01-02T03:04:05.123456Z", "garbage", "2024-01-02T03:04:05.12ab",
                "2024-01-02T03:04:05+15:00", "2024-01-02", "");
        List<String> withZone = read(SqliteSql.storedTimestamp("at", true), kept);
        for (int i = 0; i < kept.size(); i++) {
            assertThat(withZone.get(i)).isEqualTo(kept.get(i));
        }
        List<String> local = List.of("2024-01-02T03:04:05.123456", "2024-01-02T03:04:05.123+02");
        assertThat(read(SqliteSql.storedTimestamp("at", false), local))
                .containsExactly("2024-01-02T03:04:05.123456", "2024-01-02T03:04:05.123000", null);
    }
}
