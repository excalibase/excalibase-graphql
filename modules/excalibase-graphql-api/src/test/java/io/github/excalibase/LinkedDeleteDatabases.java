package io.github.excalibase;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/** The databases the linked-row delete tests share, one container per engine, and plain SQL against them. */
final class LinkedDeleteDatabases {

    static final JdbcDatabaseContainer<?> POSTGRES = postgres("postgres:16-alpine");
    /** 18 reports ON DELETE RESTRICT under its own SQLSTATE. */
    static final JdbcDatabaseContainer<?> POSTGRES_18 = postgres("postgres:18-alpine");
    static final JdbcDatabaseContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withInitScript("init-linked-delete-mysql.sql");

    private LinkedDeleteDatabases() {
    }

    private static JdbcDatabaseContainer<?> postgres(String image) {
        return new PostgreSQLContainer<>(image).withInitScript("init-linked-delete-postgres.sql");
    }

    static void execute(JdbcDatabaseContainer<?> database, String... statements) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    /** Every row of {@code table} as {@code id:parent_id}, or the id alone for a table with no parent. */
    static List<String> rows(JdbcDatabaseContainer<?> database, String table) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = connect(database); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
            boolean linked = result.getMetaData().getColumnCount() > 1
                    && "parent_id".equalsIgnoreCase(result.getMetaData().getColumnName(2));
            while (result.next()) {
                rows.add(linked ? result.getInt("id") + ":" + result.getString("parent_id") : result.getString("id"));
            }
        }
        return rows;
    }

    private static Connection connect(JdbcDatabaseContainer<?> database) throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
    }
}
