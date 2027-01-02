package io.github.excalibase;

import org.testcontainers.containers.MySQLContainer;

class MysqlRestCursorPaging84IntegrationTest extends MysqlCursorPagingContract {

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Override
    MySQLContainer<?> mysql() {
        return mysql;
    }
}
