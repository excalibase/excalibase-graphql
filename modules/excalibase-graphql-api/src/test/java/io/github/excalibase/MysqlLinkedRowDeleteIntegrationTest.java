package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.JdbcDatabaseContainer;

/** The contract on MySQL, which has no SET DEFAULT and offers no {@code deleteFrom...Collection}. */
class MysqlLinkedRowDeleteIntegrationTest extends LinkedRowDeleteContract {

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.mysql(database(), PROJECT);
    }

    @Override
    JdbcDatabaseContainer<?> database() {
        return LinkedDeleteDatabases.MYSQL;
    }

    @Override
    String schema() {
        return "test";
    }

    @Override
    List<Surface> surfaces() {
        return List.of(Surface.GRAPHQL, Surface.REST);
    }

    /** MySQL's own message names the database, so the engine answers the constraint alone. */
    @Override
    String refusal(String parent, String child, boolean restrict) {
        return "Value violates foreign key constraint '" + child + "_fk'";
    }
}
