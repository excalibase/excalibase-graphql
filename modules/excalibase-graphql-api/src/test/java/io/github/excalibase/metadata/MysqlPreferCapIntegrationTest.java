package io.github.excalibase.metadata;

import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MySQLContainer;

class MysqlPreferCapIntegrationTest extends PreferCapContract {

    private static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.4");

    @Override
    JdbcDatabaseContainer<?> database() {
        return database;
    }

    @Override
    String databaseType() {
        return "mysql";
    }

    @Override
    String schema() {
        return database.getDatabaseName();
    }
}
