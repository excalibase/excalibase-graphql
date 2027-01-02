package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** {@link ClaimShapeIntegrationTest} on Postgres. */
class PostgresClaimShapeIntegrationTest extends ClaimShapeIntegrationTest {

    static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    Map<String, String> database() {
        return new HashMap<>(EngineProperties.postgres(DB, "proj-shape"));
    }

    @Override
    Connection connect() throws SQLException {
        return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    }

    @Override
    String schema() {
        return "public";
    }

    @Override
    boolean arrays() {
        return true;
    }

    @Test
    void liveChangesAreClosedToo() {
        assertLiveChangesAreClosed();
    }

    @Test
    void aLiveChangeReadsAnAddressAsOneValue() {
        assertALiveChangeReadsAnAddressAsOneValue();
    }
}
