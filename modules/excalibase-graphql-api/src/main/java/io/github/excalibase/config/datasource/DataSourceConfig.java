package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.github.excalibase.config.EngineAvailabilityGuard;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.spi.QueryEngineFactory;
import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.context.annotation.Bean;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * A routing DataSource over the configured database and every project's own pool. The app starts even
 * if the configured database is unreachable: queries fail until it is reachable (or after a schema reload).
 * Spring's JdbcTemplate and TransactionTemplate are used as plain libraries, wired here.
 */
@Factory
public class DataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfig.class);

    /** {@code spring.datasource.*}: the property names are the engine's long-standing configuration. */
    public record DataSourceSettings(String url, String username, String password, String driverClassName) {}

    @Singleton
    DataSourceSettings dataSourceSettings(@Value("${spring.datasource.url:}") String url,
                                          @Value("${spring.datasource.username:}") String username,
                                          @Value("${spring.datasource.password:}") String password,
                                          @Value("${spring.datasource.driver-class-name:}") String driverClassName) {
        return new DataSourceSettings(url, username, password, driverClassName);
    }

    @Singleton
    AnswerLimits answerLimits(@Value("${app.max-answer-bytes:8388608}") long bytes,
                              @Value("${app.max-answer-bytes-mysql:12582912}") long mysqlBytes) {
        return new AnswerLimits(bytes, mysqlBytes);
    }

    @Context
    @Bean(preDestroy = "close")
    DynamicRoutingDataSource dataSource(DataSourceSettings properties,
                          @Value("${app.security.multi-tenant.provisioning-url:}") String tenantProvisioningUrl,
                          @Nullable DynamicDataSourceManager dataSourceManager, MeterRegistry meters,
                          EngineAvailabilityGuard engineGuard,
                          @Value("${app.database-type:postgres}") String databaseType, AnswerLimits limits) {
        engineGuard.check();
        if (QueryEngineFactory.serves(databaseType)) {
            log.info("Document database mode ({}): no JDBC pool", databaseType);
            return new DynamicRoutingDataSource(dataSourceManager, null);
        }
        boolean multiTenant = tenantProvisioningUrl != null && !tenantProvisioningUrl.isBlank();
        DataSource configured = null;
        if (registersDefault(properties.url(), properties.username(), properties.password(), multiTenant)) {
            HikariDataSource pool = singleDatabasePool(properties, ConnectionBounds.DEFAULT_READ_TIMEOUT, limits);
            pool.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(meters));
            configured = pool;
            log.info("DataSource registered: {}", properties.url());
        } else {
            log.info("Multi-tenant mode: no default datasource, every project is served from its own database");
        }
        return new DynamicRoutingDataSource(dataSourceManager, configured,
                dataSourceManager == null ? null : dataSourceManager.sleepingDatabases());
    }

    /** The configured database's pool, bounded like a project's so a server that stops answering fails the request. */
    static HikariDataSource singleDatabasePool(DataSourceSettings properties, Duration readTimeout) {
        return singleDatabasePool(properties, readTimeout, AnswerLimits.DEFAULTS);
    }

    static HikariDataSource singleDatabasePool(DataSourceSettings properties, Duration readTimeout,
                                               AnswerLimits limits) {
        HikariDataSource hikari = new HikariDataSource();
        hikari.setJdbcUrl(properties.url());
        if (DatabaseEngine.ofJdbcUrl(properties.url()) != DatabaseEngine.SQLITE) {
            hikari.setUsername(properties.username());
            hikari.setPassword(properties.password());
        }
        if (properties.driverClassName() != null && !properties.driverClassName().isBlank()) {
            hikari.setDriverClassName(properties.driverClassName());
        }
        hikari.setInitializationFailTimeout(-1);
        ConnectionBounds.apply(hikari, DatabaseEngine.ofJdbcUrl(properties.url()), readTimeout);
        limits.apply(hikari, DatabaseEngine.ofJdbcUrl(properties.url()));
        return hikari;
    }

    /**
     * Whether the configured database is registered. There is no built-in one:
     * single-database mode must name its database and credentials, and multi-tenant
     * mode has none, so a URL configured there is refused rather than ignored.
     */
    static boolean registersDefault(String url, String username, String password, boolean multiTenant) {
        boolean hasUrl = url != null && !url.isBlank();
        if (multiTenant) {
            if (hasUrl) {
                throw new IllegalStateException("spring.datasource.url is set, but multi-tenant mode "
                        + "(app.security.multi-tenant.provisioning-url) serves every project from its own "
                        + "database: remove the default datasource");
            }
            return false;
        }
        if (!hasUrl) {
            throw new IllegalStateException("Single-database mode requires spring.datasource.url "
                    + "(SPRING_DATASOURCE_URL) with its username and password; there is no built-in default");
        }
        if (DatabaseEngine.ofJdbcUrl(url) == DatabaseEngine.SQLITE) {
            return true; // a file has no login
        }
        if (username == null || username.isBlank()) {
            throw new IllegalStateException("Single-database mode requires spring.datasource.username "
                    + "(SPRING_DATASOURCE_USERNAME)");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Single-database mode requires spring.datasource.password "
                    + "(SPRING_DATASOURCE_PASSWORD)");
        }
        return true;
    }

    @Singleton
    JdbcTemplate jdbcTemplate(DataSource dataSource, AnswerLimits limits) {
        return new CutResultAwareJdbcTemplate(dataSource, limits.mysqlBytes());
    }

    @Singleton
    NamedParameterJdbcTemplate namedParameterJdbcTemplate(JdbcTemplate jdbcTemplate) {
        return new NamedParameterJdbcTemplate(jdbcTemplate);
    }

    @Singleton
    PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new JdbcTransactionManager(dataSource) {
            /** Spring restores autocommit afterwards even when the rollback failed, which would commit. */
            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                boolean done = false;
                try {
                    super.doRollback(status);
                    done = true;
                } finally {
                    if (!done) {
                        discard(((JdbcTransactionObjectSupport) status.getTransaction())
                                .getConnectionHolder().getConnection());
                    }
                }
            }
        };
    }

    /** Gives up a connection whose transaction could not be rolled back, so that nothing can commit it. */
    public static void discard(Connection connection) {
        try {
            connection.abort(Runnable::run);
            // A driver whose abort does nothing (SQLite): close the driver's connection under the pool's.
            if (connection.isWrapperFor(Connection.class)) {
                connection.unwrap(Connection.class).close();
            }
        } catch (SQLException e) {
            log.warn("connection_discard_failed: {}", e.getMessage());
        }
    }

    @Singleton
    TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }
}
