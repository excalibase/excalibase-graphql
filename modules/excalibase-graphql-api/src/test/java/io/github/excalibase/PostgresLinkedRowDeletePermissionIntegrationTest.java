package io.github.excalibase;

import org.testcontainers.containers.JdbcDatabaseContainer;

class PostgresLinkedRowDeletePermissionIntegrationTest extends LinkedRowDeletePermissionContract {

    @Override
    JdbcDatabaseContainer<?> database() {
        return LinkedDeleteDatabases.POSTGRES;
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
