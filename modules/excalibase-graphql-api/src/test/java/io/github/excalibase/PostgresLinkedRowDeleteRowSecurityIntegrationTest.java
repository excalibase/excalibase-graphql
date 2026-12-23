package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static io.github.excalibase.LinkedDeleteDatabases.execute;
import static io.github.excalibase.LinkedDeleteDatabases.rows;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * EXC-242: Postgres row security on the engine's own database role. Referential actions are not subject to it, so a
 * cascade deletes a row the role's policy hides.
 */
class PostgresLinkedRowDeleteRowSecurityIntegrationTest extends EngineIntegrationTest {

    private static final JdbcDatabaseContainer<?> DATABASE = LinkedDeleteDatabases.POSTGRES;

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(DATABASE, "test-proj");
        properties.put("spring.datasource.username", "app_user");
        properties.put("spring.datasource.password", "app_pass");
        return properties;
    }

    @BeforeEach
    void seed() throws SQLException {
        execute(DATABASE, "DELETE FROM ochild", "DELETE FROM oparent",
                "INSERT INTO oparent VALUES (1, 'u-1')",
                "INSERT INTO ochild VALUES (10, 1, 'u-1'), (11, 1, 'u-2')");
    }

    @Test
    void aRowThePolicyHides_cannotBeDeletedDirectly() throws SQLException {
        http.delete("/test-proj/api/v1/ochild?id=eq.11", "Content-Profile", "public");

        assertThat(rows(DATABASE, "ochild")).containsExactly("10:1", "11:1");
    }

    @Test
    void aRowThePolicyHides_isDeletedByItsParentsCascade() throws SQLException {
        http.graphql("/test-proj/graphql", "mutation { deletePublicOparent(where: { id: { eq: 1 } }) { id } }");

        assertThat(rows(DATABASE, "oparent")).isEmpty();
        assertThat(rows(DATABASE, "ochild")).isEmpty();
    }
}
