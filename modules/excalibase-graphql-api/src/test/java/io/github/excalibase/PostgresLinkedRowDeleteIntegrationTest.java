package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static io.github.excalibase.LinkedDeleteDatabases.execute;
import static org.assertj.core.api.Assertions.assertThat;

/** The contract on Postgres, plus SET DEFAULT and a foreign key checked at commit. */
class PostgresLinkedRowDeleteIntegrationTest extends LinkedRowDeleteContract {

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(database(), PROJECT);
    }

    @Override
    JdbcDatabaseContainer<?> database() {
        return LinkedDeleteDatabases.POSTGRES;
    }

    @Override
    String schema() {
        return "public";
    }

    @Override
    List<Surface> surfaces() {
        return List.of(Surface.GRAPHQL, Surface.GRAPHQL_COLLECTION, Surface.REST);
    }

    @Override
    String refusal(String parent, String child, boolean restrict) {
        return "update or delete on table \"" + parent + "\" violates foreign key constraint \"" + child
                + "_fk\" on table \"" + child + "\"";
    }

    @Override
    List<String> tables() {
        List<String> tables = new ArrayList<>(super.tables());
        tables.addAll(List.of("dparent", "dchild", "fparent", "fchild"));
        return tables;
    }

    @BeforeEach
    void seedPostgresOnly() throws SQLException {
        execute(database(), "DELETE FROM dchild", "DELETE FROM dparent", "DELETE FROM fchild", "DELETE FROM fparent",
                "INSERT INTO dparent VALUES (0), (1), (2)", "INSERT INTO dchild VALUES (5, 0), (10, 1), (20, 2)",
                "INSERT INTO fparent VALUES (1), (3)", "INSERT INTO fchild VALUES (10, 1)");
    }

    @ParameterizedTest
    @MethodSource("everySurface")
    void setDefault_movesTheChildrenToTheDefaultParent(Surface surface) throws Exception {
        Map<String, List<String>> expected = everyTable();
        expected.put("dparent", List.of("0", "2"));
        expected.put("dchild", List.of("5:0", "10:0", "20:2"));

        Answer answer = delete(surface, "dparent", 1);

        assertDeleted(answer, 1);
        assertThat(everyTable()).isEqualTo(expected);
    }

    /** The default parent cannot be deleted while a child would be moved back to it. */
    @ParameterizedTest
    @MethodSource("everySurface")
    void setDefault_refusesDeletingTheDefaultParent(Surface surface) throws Exception {
        Map<String, List<String>> before = everyTable();

        Answer answer = delete(surface, "dparent", 2, 0);

        assertRefused(surface, answer, "dchild_fk", refusal("dparent", "dchild", false));
        assertThat(everyTable()).isEqualTo(before);
    }

    Stream<Surface> deferredSurfaces() {
        return everySurface();
    }

    /** The key is checked at COMMIT: the refusal is the same one, never an unknown outcome. */
    @ParameterizedTest
    @MethodSource("deferredSurfaces")
    void aForeignKeyCheckedAtCommit_refusesTheSameWay(Surface surface) throws Exception {
        Map<String, List<String>> before = everyTable();

        Answer answer = delete(surface, "fparent", 3, 1);

        assertRefused(surface, answer, "fchild_fk", refusal("fparent", "fchild", false));
        assertThat(everyTable()).isEqualTo(before);
    }
}
