package io.github.excalibase;

import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MySQLContainer;

class MysqlPreferTrialIntegrationTest extends PreferTrialContract {

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Override
    JdbcDatabaseContainer<?> database() {
        return mysql;
    }

    @Override
    String databaseType() {
        return "mysql";
    }

    @Override
    String urlThrough(int port) {
        return "jdbc:mysql://" + mysql.getHost() + ":" + port + "/" + mysql.getDatabaseName()
                + "?sslMode=DISABLED&allowPublicKeyRetrieval=true";
    }

    @Override
    String graphqlName() {
        return "TestPreferTrial";
    }
}
