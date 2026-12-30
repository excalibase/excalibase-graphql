package io.github.excalibase.metadata;

import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.PostgreSQLContainer;

class PostgresPreferCapIntegrationTest extends PreferCapContract {

    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    JdbcDatabaseContainer<?> database() {
        return database;
    }

    @Override
    String databaseType() {
        return "postgres";
    }

    @Override
    String schema() {
        return "public";
    }
}
