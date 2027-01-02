package io.github.excalibase;

import io.github.excalibase.support.SqliteFile;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** {@link ClaimShapeIntegrationTest} on SQLite. */
class SqliteClaimShapeTest extends ClaimShapeIntegrationTest {

    private static final SqliteFile DATABASE = SqliteFile.create("");

    @Override
    Map<String, String> database() {
        return new HashMap<>(DATABASE.engine("proj-shape"));
    }

    @Override
    Connection connect() throws SQLException {
        return DriverManager.getConnection(DATABASE.url());
    }

    @Override
    String schema() {
        return "main";
    }
}
