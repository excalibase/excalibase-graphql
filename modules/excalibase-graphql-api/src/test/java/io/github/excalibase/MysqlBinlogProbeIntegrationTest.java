package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An engine told to serve realtime on a MySQL whose binlog cannot carry the changes refuses to start and says which
 * setting to fix, instead of accepting subscriptions that never deliver. Real servers, with the settings really set.
 */
class MysqlBinlogProbeIntegrationTest {

    private static final String PROJECT = "proj-binlog";
    private static final String ROW_IMAGE_FULL = "binlog_row_image must be FULL";
    private static final String FORMAT_ROW = "binlog_format must be ROW";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withCommand("--gtid-mode=ON", "--enforce-gtid-consistency=ON");
    static final MySQLContainer<?> withoutBinlog = new MySQLContainer<>("mysql:8.4").withCommand("--skip-log-bin");

    @BeforeAll
    static void start() {
        mysql.start();
        withoutBinlog.start();
    }

    @AfterAll
    static void stop() {
        mysql.stop();
        withoutBinlog.stop();
    }

    @AfterEach
    void restoreTheSoundSettings() throws SQLException {
        setGlobal("binlog_format", "ROW");
        setGlobal("binlog_row_image", "FULL");
    }

    private static void setGlobal(String variable, String value) throws SQLException {
        try (Connection connection = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("SET GLOBAL " + variable + " = '" + value + "'");
        }
    }

    private static ApplicationContext engineOn(MySQLContainer<?> database, boolean realtime) {
        Map<String, String> properties = new HashMap<>(EngineProperties.mysql(database, PROJECT));
        properties.put("app.nats.enabled", Boolean.toString(realtime));
        return ApplicationContext.run(Map.copyOf(properties));
    }

    @Test
    void aServerThatLogsWholeRowsStartsWithRealtime() {
        try (ApplicationContext engine = engineOn(mysql, true)) {
            assertThat(engine.isRunning()).isTrue();
        }
    }

    @Test
    void aStatementFormatBinlogStopsTheStartAndNamesTheSetting() throws SQLException {
        setGlobal("binlog_format", "STATEMENT");

        assertThatThrownBy(() -> engineOn(mysql, true))
                .hasStackTraceContaining(FORMAT_ROW)
                .hasStackTraceContaining("app.nats.enabled");
    }

    @Test
    void aMinimalRowImageStopsTheStartAndNamesTheSetting() throws SQLException {
        setGlobal("binlog_row_image", "MINIMAL");

        assertThatThrownBy(() -> engineOn(mysql, true)).hasStackTraceContaining(ROW_IMAGE_FULL);
    }

    @Test
    void everyWrongSettingIsNamedAtOnce() throws SQLException {
        setGlobal("binlog_format", "MIXED");
        setGlobal("binlog_row_image", "NOBLOB");

        assertThatThrownBy(() -> engineOn(mysql, true))
                .hasStackTraceContaining(FORMAT_ROW)
                .hasStackTraceContaining(ROW_IMAGE_FULL);
    }

    @Test
    void aServerWithoutGtidsStopsTheStartAndNamesTheSettings() {
        try (MySQLContainer<?> noGtid = new MySQLContainer<>("mysql:8.4")) {
            noGtid.start();
            assertThatThrownBy(() -> engineOn(noGtid, true))
                    .hasStackTraceContaining("gtid_mode must be ON")
                    .hasStackTraceContaining("enforce_gtid_consistency must be ON");
        }
    }

    @Test
    void aServerWithNoBinlogStopsTheStart() {
        assertThatThrownBy(() -> engineOn(withoutBinlog, true)).hasStackTraceContaining("log_bin is off");
    }

    @Test
    void withoutRealtimeTheBinlogIsNobodysBusiness() {
        try (ApplicationContext engine = engineOn(withoutBinlog, false)) {
            assertThat(engine.isRunning()).isTrue();
        }
    }
}
