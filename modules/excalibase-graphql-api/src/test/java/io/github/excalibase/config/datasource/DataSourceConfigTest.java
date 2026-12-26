package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.DisplayName;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.transaction.support.TransactionCallback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** There is no built-in database: single-database mode names one, multi-tenant mode has none. */
class DataSourceConfigTest {

    private static final String URL = "jdbc:postgresql://db:5432/app";

    @Test
    @DisplayName("single-database mode with a URL and credentials registers that database")
    void singleDatabase_withSettings_registersIt() {
        assertThat(DataSourceConfig.registersDefault(URL, "app_user", "secret", false)).isTrue();
    }

    @Test
    @DisplayName("single-database mode without a URL refuses to start")
    void singleDatabase_withoutUrl_refuses() {
        assertThatThrownBy(() -> DataSourceConfig.registersDefault("", "app_user", "secret", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url");
        assertThatThrownBy(() -> DataSourceConfig.registersDefault(null, "app_user", "secret", false))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("single-database mode without credentials refuses to start")
    void singleDatabase_withoutCredentials_refuses() {
        assertThatThrownBy(() -> DataSourceConfig.registersDefault(URL, "", "secret", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.username");
        assertThatThrownBy(() -> DataSourceConfig.registersDefault(URL, "app_user", null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password");
    }

    @Test
    @DisplayName("multi-tenant mode registers no default database")
    void multiTenant_registersNoDefault() {
        assertThat(DataSourceConfig.registersDefault("", null, null, true)).isFalse();
        assertThat(DataSourceConfig.registersDefault(null, null, null, true)).isFalse();
    }

    @Test
    @DisplayName("multi-tenant mode with a default URL configured refuses to start rather than ignore it")
    void multiTenant_withUrl_refuses() {
        assertThatThrownBy(() -> DataSourceConfig.registersDefault(URL, "app_user", "secret", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("multi-tenant");
    }

    @Test
    @DisplayName("the single-database Postgres pool bounds connect and every read, in seconds")
    void singleDatabase_postgresPool_boundsReads() {
        try (HikariDataSource pool = DataSourceConfig.singleDatabasePool(properties(URL), Duration.ofSeconds(60))) {
            assertThat(pool.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("60");
            assertThat(pool.getDataSourceProperties().getProperty("connectTimeout")).isEqualTo("10");
            assertThat(pool.getConnectionTimeout()).isEqualTo(10_000);
        }
    }

    @Test
    @DisplayName("the single-database MySQL pool bounds every read in milliseconds, as Connector/J counts")
    void singleDatabase_mysqlPool_boundsReadsInMilliseconds() {
        try (HikariDataSource pool = DataSourceConfig.singleDatabasePool(
                properties("jdbc:mysql://db:3306/app"), Duration.ofSeconds(60))) {
            assertThat(pool.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("60000");
            assertThat(pool.getDataSourceProperties().getProperty("connectTimeout")).isEqualTo("10000");
        }
    }

    private static DataSourceConfig.DataSourceSettings properties(String url) {
        return new DataSourceConfig.DataSourceSettings(url, "app_user", "secret", "");
    }

    @Test
    @DisplayName("a transaction whose rollback fails gives its connection up before autocommit is restored")
    void transactionTemplate_rollbackFails_connectionIsAborted() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        doThrow(new SQLException("cannot roll back")).when(connection).rollback();
        DataSourceConfig config = new DataSourceConfig();
        var transactions = config.transactionTemplate(config.transactionManager(pool));

        TransactionCallback<Object> failing = status -> {
            throw new StackOverflowError("thrown by the test");
        };

        assertThatThrownBy(() -> transactions.execute(failing)).isInstanceOf(RuntimeException.class);

        var order = inOrder(connection);
        order.verify(connection).abort(any());
        order.verify(connection).setAutoCommit(true);
        verify(connection, never()).commit();
    }

    @Test
    @DisplayName("a discarded connection commits nothing, on a driver whose abort does nothing too")
    void discard_openTransaction_isNeverCommitted(@TempDir Path directory) throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:sqlite:" + directory.resolve("discard.db"));
            pool.setMaximumPoolSize(1);
            try (Connection setUp = pool.getConnection(); var statement = setUp.createStatement()) {
                statement.execute("CREATE TABLE written (id INT)");
            }
            Connection connection = pool.getConnection();
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO written VALUES (1)");
            }

            Connection driver = connection.unwrap(Connection.class);

            DataSourceConfig.discard(connection);

            assertThat(driver.isClosed()).isTrue();
        }
        try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("discard.db"));
             var rows = reader.createStatement().executeQuery("SELECT COUNT(*) FROM written")) {
            assertThat(rows.getInt(1)).isZero();
        }
    }
}
