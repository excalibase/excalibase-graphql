package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

/** {@link ClaimShapeIntegrationTest} on MySQL. */
class MysqlClaimShapeIntegrationTest extends ClaimShapeIntegrationTest {

    static final MySQLContainer<?> DB = new MySQLContainer<>("mysql:8.4")
            .withCommand("--gtid-mode=ON", "--enforce-gtid-consistency=ON");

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

    @Test
    void aLiveChangeAsksForTheSameCharacters() throws SQLException {
        freshRows();
        assertALiveChangeAsksForTheSameCharacters();
    }

    @Test
    void liveChangesAreClosedToo() throws SQLException {
        freshRows();
        assertLiveChangesAreClosed();
    }

    @Test
    void aLiveChangeReadsAnAddressAsOneValue() throws SQLException {
        freshRows();
        assertALiveChangeReadsAnAddressAsOneValue();
    }

    /** Capitals of a to z count as before: the column says whether they matter. */
    @Test
    void anAddressInOtherCapitalsIsStillFound() throws SQLException {
        assertCapitals("[1]");
    }

    /** An older collation takes no notice of spaces at the end; a stored value with millions of them stops nobody's read, and is still cut off without making other values the same. */
    @Test
    void aLongTailOfSpacesStopsNoRead() throws SQLException {
        freshRows();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE notes MODIFY status LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_520_ci");
            try {
                statement.execute("UPDATE notes SET status = CONCAT('a', SPACE(1000000)) WHERE id = 1");
                statement.execute("UPDATE notes SET status = CONCAT('a ', _utf8mb4 0xE2808B) WHERE id = 2");
                statement.execute("UPDATE notes SET status = 'a xyz' WHERE id = 3");
                assertCallerA("[1]");
            } finally {
                statement.execute("DELETE FROM notes");
                statement.execute("ALTER TABLE notes MODIFY status VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
                freshRows();
            }
        }
    }
}
