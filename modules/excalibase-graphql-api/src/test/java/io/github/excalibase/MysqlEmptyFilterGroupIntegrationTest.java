package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

/** The contract on MySQL. */
class MysqlEmptyFilterGroupIntegrationTest extends EmptyFilterGroupContract {

    static final MySQLContainer<?> database = new MySQLContainer<>("mysql:8.0");

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.mysql(database, PROJECT);
    }

    @Override
    JdbcTemplate open() {
        return new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()));
    }

    @Override
    void createTable() {
        jdbc.execute("CREATE TABLE eg (id INT PRIMARY KEY, name VARCHAR(20), meta JSON)");
    }

    @Override
    String prefix() {
        return "Test";
    }

    @Override
    boolean keyedWrites() {
        return true;
    }

    @Override
    boolean jsonContainment() {
        return true;
    }
}
