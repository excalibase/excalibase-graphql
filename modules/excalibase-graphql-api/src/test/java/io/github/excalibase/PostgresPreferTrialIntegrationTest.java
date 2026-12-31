package io.github.excalibase;

import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.PostgreSQLContainer;

class PostgresPreferTrialIntegrationTest extends PreferTrialContract {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    JdbcDatabaseContainer<?> database() {
        return postgres;
    }

    @Override
    String databaseType() {
        return "postgres";
    }

    @Override
    String urlThrough(int port) {
        return "jdbc:postgresql://" + postgres.getHost() + ":" + port + "/" + postgres.getDatabaseName()
                + "?sslmode=disable&prepareThreshold=0";
    }

    @Override
    String graphqlName() {
        return "PublicPreferTrial";
    }
}
