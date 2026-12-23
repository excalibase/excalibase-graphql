package io.github.excalibase;

import org.testcontainers.containers.JdbcDatabaseContainer;

/** Postgres 18 refuses an ON DELETE RESTRICT key under its own SQLSTATE and wording. */
class Postgres18LinkedRowDeleteIntegrationTest extends PostgresLinkedRowDeleteIntegrationTest {

    @Override
    JdbcDatabaseContainer<?> database() {
        return LinkedDeleteDatabases.POSTGRES_18;
    }

    @Override
    String refusal(String parent, String child, boolean restrict) {
        return !restrict ? super.refusal(parent, child, false)
                : "update or delete on table \"" + parent + "\" violates RESTRICT setting of foreign key constraint \""
                + child + "_fk\" on table \"" + child + "\"";
    }
}
