package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** {@link ClaimShapeIntegrationTest} on MySQL. */
class MysqlClaimShapeIntegrationTest extends ClaimShapeIntegrationTest {

    static final MySQLContainer<?> DB = new MySQLContainer<>("mysql:8.4");

    @Override
    Map<String, String> database() {
        return new HashMap<>(EngineProperties.mysql(DB, "proj-shape"));
    }

    @Override
    Connection connect() throws SQLException {
        return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    }

    @Override
    String schema() {
        return DB.getDatabaseName();
    }
}
