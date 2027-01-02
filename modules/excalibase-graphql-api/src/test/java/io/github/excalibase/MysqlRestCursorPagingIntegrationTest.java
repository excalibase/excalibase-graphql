package io.github.excalibase;

import org.testcontainers.containers.MySQLContainer;

class MysqlRestCursorPagingIntegrationTest extends MysqlCursorPagingContract {

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Override
    MySQLContainer<?> mysql() {
        return mysql;
    }
}
