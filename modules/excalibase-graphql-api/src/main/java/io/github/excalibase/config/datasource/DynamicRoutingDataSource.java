package io.github.excalibase.config.datasource;

import io.github.excalibase.schema.SurfaceNotServedException;
import io.micronaut.core.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.sql.Connection;
import java.time.Duration;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * Routes to the calling project's own database when a tenant is set, otherwise to the one configured
 * database. Multi-tenant mode has no configured database, so a connection that names no project is refused.
 */
public class DynamicRoutingDataSource extends AbstractDataSource {

    private static final Logger log = LoggerFactory.getLogger(DynamicRoutingDataSource.class);
    private static final Duration CLOSE_WAIT = Duration.ofMillis(500);

    private final DynamicDataSourceManager dataSourceManager;
    private final DataSource defaultTarget;
    private final SleepingDatabases sleeping;

    public DynamicRoutingDataSource(@Nullable DynamicDataSourceManager dataSourceManager,
                                    @Nullable DataSource defaultTarget) {
        this(dataSourceManager, defaultTarget, null);
    }

    /** {@code sleeping} wakes a project's serverless database that refuses a connection; null leaves every failure as it is. */
    public DynamicRoutingDataSource(@Nullable DynamicDataSourceManager dataSourceManager,
                                    @Nullable DataSource defaultTarget,
                                    @Nullable SleepingDatabases sleeping) {
        this.dataSourceManager = dataSourceManager;
        this.defaultTarget = defaultTarget;
        this.sleeping = sleeping;
    }

    /** The one configured database, absent in multi-tenant mode where every project has its own. */
    public Optional<DataSource> configured() {
        return Optional.ofNullable(defaultTarget);
    }

    /**
     * Closes the configured database's pool; the projects' pools are the manager's to close. A pool whose database
     * is unreachable takes seconds to close, so the wait is bounded and the close finishes in the background.
     */
    public void close() {
        if (!(defaultTarget instanceof AutoCloseable pool)) {
            return;
        }
        Thread closer = new Thread(() -> closeQuietly(pool), "configured-pool-close");
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(CLOSE_WAIT.toMillis());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(AutoCloseable pool) {
        try {
            pool.close();
        } catch (Exception e) {
            log.warn("configured_pool_close_failed: {}", e.getMessage());
        }
    }

    private DataSource target() throws SQLException {
        String tenantId = TenantContext.getTenantId();
        if (tenantId != null && dataSourceManager != null) {
            // A request the filter decided as documents never reaches a SQL pool, whatever the record says by now.
            if (RequestDatabase.decided(tenantId).map(TenantDatabase::isDocument).orElse(false)) {
                throw new SurfaceNotServedException("A SQL surface is not served for a document database");
            }
            return dataSourceManager.getDataSource(TenantContext.getOrgSlug(), tenantId);
        }
        if (defaultTarget == null) {
            throw new SQLException("No default datasource configured and no tenant context set. "
                    + "Provide spring.datasource.url or use a JWT with projectId claim.");
        }
        return defaultTarget;
    }

    @Override
    public Connection getConnection() throws SQLException {
        String tenantId = TenantContext.getTenantId();
        if (sleeping == null || tenantId == null || dataSourceManager == null) {
            return target().getConnection();
        }
        sleeping.refuseWhileWaking(tenantId);
        // A quiet pool whose database refuses the dial: wake it now, rather than wait the pool's bound to find out.
        dataSourceManager.dialTarget(tenantId).ifPresent(dial -> sleeping.beforeConnect(tenantId, dial));
        try {
            return served(tenantId, target().getConnection());
        } catch (SQLException refused) {
            if (!isConnectionFailure(refused) || sleeping.afterConnectFailure(tenantId) != SleepingDatabases.Next.RETRY) {
                throw refused;
            }
            return served(tenantId, target().getConnection());
        }
    }

    private Connection served(String tenantId, Connection connection) {
        sleeping.served(tenantId);
        return connection;
    }

    /** A pool that could not hand out a connection, or a server that could not be reached: not a refused login or a bad statement. */
    private static boolean isConnectionFailure(SQLException failure) {
        if (failure instanceof SQLTransientConnectionException) {
            return true;
        }
        String state = failure.getSQLState();
        return state != null && state.startsWith("08");
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return target().getConnection(username, password);
    }
}
