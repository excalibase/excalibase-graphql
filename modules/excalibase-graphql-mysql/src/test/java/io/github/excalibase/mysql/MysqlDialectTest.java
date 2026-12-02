package io.github.excalibase.mysql;

import io.github.excalibase.DialectFeature;
import io.github.excalibase.access.ProbeRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MysqlDialectTest {

    private final MysqlDialect dialect = new MysqlDialect();

    @Test
    @DisplayName("a boolean column renders as a JSON boolean, null kept")
    void booleanColumn() {
        assertThat(dialect.selectColumn("a.`b`", "boolean")).isEqualTo(
                "IF(a.`b` IS NULL, NULL, IF(a.`b`, CAST('true' AS JSON), CAST('false' AS JSON)))");
    }

    @Test
    @DisplayName("a timestamp with zone renders in UTC with its offset")
    void timestampColumnIsUtc() {
        String sql = dialect.selectColumn("a.`t`", "timestamptz");

        assertThat(sql).contains("CONVERT_TZ(a.`t`, @@session.time_zone, '+00:00')").endsWith(", '+00:00')");
    }

    @Test
    @DisplayName("a datetime renders in ISO 8601 without an offset")
    void datetimeColumn() {
        assertThat(dialect.selectColumn("a.`t`", "timestamp"))
                .startsWith("CONCAT(DATE_FORMAT(a.`t`, '%Y-%m-%dT%H:%i:%s')")
                .doesNotContain("CONVERT_TZ");
    }

    @Test
    @DisplayName("bigints and decimals read as text, other columns as stored")
    void otherColumns() {
        assertThat(dialect.selectColumn("a.`n`", "bigint")).isEqualTo("CAST(a.`n` AS CHAR)");
        assertThat(dialect.selectColumn("a.`n`", "decimal")).isEqualTo("CAST(a.`n` AS CHAR)");
        assertThat(dialect.selectColumn("a.`n`", "varchar")).isEqualTo("a.`n`");
        assertThat(dialect.selectColumn("a.`n`", null)).isEqualTo("a.`n`");
    }

    @Test
    @DisplayName("a UTC datetime sent with Z is bound with the offset MySQL reads")
    void zuluIsBoundAsOffset() {
        assertThat(dialect.bindValue("timestamptz", "2026-03-04T05:06:07.5Z")).isEqualTo("2026-03-04T05:06:07.5+00:00");
        assertThat(dialect.bindValue("timestamp", "2026-03-04T05:06:07z")).isEqualTo("2026-03-04T05:06:07+00:00");
        assertThat(dialect.bindValue("timestamp", "2026-03-04T05:06:07")).isEqualTo("2026-03-04T05:06:07");
        assertThat(dialect.bindValue("varchar", "Z")).isEqualTo("Z");
        assertThat(dialect.bindValue("timestamp", 5)).isEqualTo(5);
    }

    @Test
    @DisplayName("a string literal escapes the backslash MySQL reads as an escape, and doubles quotes")
    void stringLiteralEscapesBackslash() {
        assertThat(dialect.stringLiteral("a\\b")).isEqualTo("'a\\\\b'");
        assertThat(dialect.stringLiteral("a'b")).isEqualTo("'a''b'");
        assertThat(dialect.stringLiteral("\\'x")).isEqualTo("'\\\\''x'");
    }

    @Test
    @DisplayName("an ENUM column answers its label as stored")
    void enumAnswersItsLabel() {
        assertThat(dialect.enumToText("a.`size`")).isEqualTo("a.`size`");
    }

    @Test
    @DisplayName("MySQL runs subscriptions, and leaves out vector search and DISTINCT ON until each is supported")
    void featuresLeaveOutWhatIsNotSupported() {
        assertThat(dialect.features()).containsExactlyInAnyOrder(DialectFeature.AGGREGATES, DialectFeature.UPSERT,
                        DialectFeature.SUBSCRIPTIONS)
                .doesNotContain(DialectFeature.VECTOR_SEARCH, DialectFeature.DISTINCT_ON);
    }

    @Test
    @DisplayName("a server that logs every row in full has no change-stream problem")
    void aReadyServerHasNoProblem() {
        assertThat(dialect.changeStreamProblems(server(true, true, true, true))).isEmpty();
    }

    @Test
    @DisplayName("each setting that would starve the stream is named, all at once")
    void everyWrongSettingIsNamed() {
        assertThat(dialect.changeStreamProblems(server(false, false, false, false)))
                .hasSize(6)
                .anySatisfy(problem -> assertThat(problem).contains("log_bin"))
                .anySatisfy(problem -> assertThat(problem).contains("binlog_format").contains("ROW"))
                .anySatisfy(problem -> assertThat(problem).contains("binlog_row_image").contains("FULL"))
                .anySatisfy(problem -> assertThat(problem).contains("gtid_mode"))
                .anySatisfy(problem -> assertThat(problem).contains("enforce_gtid_consistency"))
                .anySatisfy(problem -> assertThat(problem).contains("binlog_row_value_options"));
    }

    @Test
    @DisplayName("a server without GTIDs is named even though its binlog is sound")
    void aServerWithoutGtidsIsNamed() {
        assertThat(dialect.changeStreamProblems(server(true, true, true, false)))
                .hasSize(3).allSatisfy(problem -> assertThat(problem).containsAnyOf("gtid", "binlog_row_value_options"));
    }

    @Test
    @DisplayName("a statement-format log alone is reported as the format")
    void aStatementLogIsReportedAsTheFormat() {
        assertThat(dialect.changeStreamProblems(server(true, false, true, true)))
                .singleElement().asString().contains("binlog_format");
    }

    /**
     * A server whose settings answer as given. The gtid flag covers gtid_mode, enforce_gtid_consistency and
     * binlog_row_value_options together; the all-in-one probe is sound only when every setting is.
     */
    private static ProbeRunner server(boolean logBin, boolean rowFormat, boolean fullImage, boolean gtid) {
        return (sql, params) -> {
            if (sql.contains(" AND ")) {
                return logBin && rowFormat && fullImage && gtid;
            }
            if (sql.contains("log_bin")) {
                return logBin;
            }
            if (sql.contains("binlog_format")) {
                return rowFormat;
            }
            if (sql.contains("binlog_row_image")) {
                return fullImage;
            }
            return gtid;
        };
    }
}
