package io.github.excalibase;

import io.github.excalibase.support.SqliteFile;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The contract on SQLite, which filters JSON by no containment. */
class SqliteEmptyFilterGroupIntegrationTest extends EmptyFilterGroupContract {

    private static final SqliteFile DATABASE = SqliteFile.create(
            "CREATE TABLE eg (id INTEGER PRIMARY KEY, name TEXT, meta JSON);\n");

    @Override
    public Map<String, String> getProperties() {
        return DATABASE.engine(PROJECT);
    }

    @Override
    JdbcTemplate open() {
        return new JdbcTemplate(new DriverManagerDataSource(DATABASE.url()));
    }

    @Override
    void createTable() {
        // Created with the file.
    }

    @Override
    String prefix() {
        return "Main";
    }

    @Override
    boolean keyedWrites() {
        return true;
    }

    @Override
    boolean jsonContainment() {
        return false;
    }
}
