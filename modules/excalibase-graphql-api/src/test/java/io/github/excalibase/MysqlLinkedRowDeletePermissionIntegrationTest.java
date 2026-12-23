package io.github.excalibase;

import org.testcontainers.containers.JdbcDatabaseContainer;

class MysqlLinkedRowDeletePermissionIntegrationTest extends LinkedRowDeletePermissionContract {

    @Override
    JdbcDatabaseContainer<?> database() {
        return LinkedDeleteDatabases.MYSQL;
    }

    @Override
    String databaseType() {
        return "mysql";
    }

    @Override
    String schema() {
        return "test";
    }
}
