package io.github.excalibase.postgres;

import com.zaxxer.hikari.HikariDataSource;
import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EXC-1083: the platform installs extensions (vector, postgis) into a schema named {@code extensions}. The
 * engine must not serve what an extension owns (its tables, views, functions, types), wherever it lives,
 * while a customer's own objects keep working: also in a customer schema that happens to be named
 * {@code extensions}, and a customer table whose column has an extension type.
 *
 * <p>The fixture extension {@code exc_fixture} is installed from control and script files copied into the
 * image, so it owns a table, a view, a materialized view, an enum, a composite type and functions, as
 * postgis's {@code spatial_ref_sys} and {@code geometry_columns} do. The {@code pgvector} image provides
 * the {@code vector} type.
 */
@Testcontainers
class PostgresExtensionMembersIntegrationTest {

    private static final String EXT_DIR = "/usr/share/postgresql/16/extension/";
    private static final String CUSTOMER_SCHEMA = "extensions";
    private static final String VECTOR_3 = "extensions.vector(3)";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withCopyToContainer(Transferable.of("""
                    comment = 'EXC-1083 test fixture'
                    default_version = '1.0'
                    relocatable = true
                    """), EXT_DIR + "exc_fixture.control")
            .withCopyToContainer(Transferable.of("""
                    CREATE TABLE fixture_ref (id int PRIMARY KEY, label text);
                    CREATE TABLE fixture_item (id int PRIMARY KEY, ref_id int REFERENCES fixture_ref (id), note text);
                    CREATE VIEW fixture_item_view AS SELECT id, note FROM fixture_item;
                    CREATE MATERIALIZED VIEW fixture_item_mv AS SELECT id FROM fixture_item;
                    CREATE TYPE fixture_mood AS ENUM ('ok', 'bad');
                    CREATE TYPE fixture_pair AS (a int, b int);
                    CREATE FUNCTION fixture_double(x int) RETURNS int LANGUAGE sql AS 'SELECT x * 2';
                    CREATE FUNCTION fixture_label(r fixture_ref) RETURNS text LANGUAGE sql AS 'SELECT r.label';
                    """), EXT_DIR + "exc_fixture--1.0.sql");

    private static JdbcTemplate jdbc;
    private static HikariDataSource ds;

    @BeforeAll
    static void setup() {
        ds = new HikariDataSource();
        ds.setJdbcUrl(postgres.getJdbcUrl());
        ds.setUsername(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        jdbc = new JdbcTemplate(ds);

        jdbc.execute("CREATE SCHEMA " + CUSTOMER_SCHEMA);
        jdbc.execute("CREATE EXTENSION vector SCHEMA " + CUSTOMER_SCHEMA);
        jdbc.execute("CREATE EXTENSION exc_fixture SCHEMA " + CUSTOMER_SCHEMA);
        // the customer's own objects: in the schema the extensions share, and in public
        jdbc.execute("CREATE TABLE extensions.my_things (id int PRIMARY KEY, label text)");
        // a customer table pointing at an extension's table: the relation would lead to a table that is not served
        jdbc.execute("CREATE TABLE extensions.my_ref (id int PRIMARY KEY, ref_id int REFERENCES extensions.fixture_ref (id))");
        jdbc.execute("CREATE FUNCTION extensions.my_fn(x int) RETURNS int LANGUAGE sql AS 'SELECT x + 1'");
        jdbc.execute("CREATE TYPE extensions.my_mood AS ENUM ('a', 'b')");
        jdbc.execute("CREATE TABLE public.docs (id int PRIMARY KEY, embedding " + VECTOR_3 + ")");
        jdbc.execute("CREATE VIEW public.doc_ids AS SELECT id FROM public.docs");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) ds.close();
    }

    private static Map<String, SchemaInfo> bulk() {
        Map<String, SchemaInfo> perSchema = new HashMap<>();
        new PostgresSchemaLoader().loadAll(jdbc, List.of(CUSTOMER_SCHEMA, "public"), perSchema);
        return perSchema;
    }

    private static SchemaInfo perSchema(String schema) {
        SchemaInfo info = new SchemaInfo();
        PostgresSchemaLoader loader = new PostgresSchemaLoader();
        loader.loadColumns(jdbc, schema, info);
        loader.loadPrimaryKeys(jdbc, schema, info);
        loader.loadForeignKeys(jdbc, schema, info);
        loader.loadViews(jdbc, schema, info);
        loader.loadFunctions(jdbc, schema, info);
        loader.loadEnums(jdbc, schema, info);
        loader.loadCompositeTypes(jdbc, schema, info);
        loader.loadComputedFields(jdbc, schema, info);
        return info;
    }

    private static void assertNoExtensionMember(SchemaInfo info) {
        assertThat(info.getTableNames()).doesNotContain("fixture_ref", "fixture_item", "fixture_item_view", "fixture_item_mv");
        assertThat(info.getViewNames()).doesNotContain("fixture_item_view", "fixture_item_mv");
        assertThat(info.getFunctions()).doesNotContainKeys("fixture_double", "fixture_label", "l2_distance", "cosine_distance");
        assertThat(info.getEnumTypes()).doesNotContainKey("fixture_mood");
        assertThat(info.getCompositeTypes()).doesNotContainKey("fixture_pair");
        assertThat(info.getAllForwardFks()).isEmpty();
        assertThat(info.getComputedFields("fixture_ref")).isNull();
        assertThat(info.hasPrimaryKey("fixture_ref")).isFalse();
    }

    @Test
    @DisplayName("loadAll: what an extension owns is not in the schema it was installed into")
    void loadAll_skipsExtensionMembers() {
        assertNoExtensionMember(bulk().get(CUSTOMER_SCHEMA));
    }

    @Test
    @DisplayName("per-schema loaders: what an extension owns is not in the schema it was installed into")
    void perSchema_skipsExtensionMembers() {
        assertNoExtensionMember(perSchema(CUSTOMER_SCHEMA));
    }

    @Test
    @DisplayName("loadAll: a customer's own objects in a schema named extensions are still served")
    void loadAll_customerSchemaNamedExtensionsStillServed() {
        SchemaInfo info = bulk().get(CUSTOMER_SCHEMA);
        assertThat(info.getTableNames()).contains("my_things");
        assertThat(info.hasPrimaryKey("my_things")).isTrue();
        assertThat(info.getFunctions()).containsKey("my_fn");
        assertThat(info.getEnumTypes()).containsKey("my_mood");
    }

    @Test
    @DisplayName("per-schema loaders: a customer's own objects in a schema named extensions are still served")
    void perSchema_customerSchemaNamedExtensionsStillServed() {
        SchemaInfo info = perSchema(CUSTOMER_SCHEMA);
        assertThat(info.getTableNames()).contains("my_things");
        assertThat(info.getFunctions()).containsKey("my_fn");
        assertThat(info.getEnumTypes()).containsKey("my_mood");
    }

    @Test
    @DisplayName("a customer table with an extension-typed column is still served, the column typed as vector")
    void customerTableWithExtensionTypeStillServed() {
        for (SchemaInfo info : List.of(bulk().get("public"), perSchema("public"))) {
            assertThat(info.getTableNames()).contains("docs");
            assertThat(info.getColumns("docs")).contains("id", "embedding");
            assertThat(info.getColumnType("docs", "embedding")).isEqualTo("vector");
            assertThat(info.getViewNames()).contains("doc_ids");
        }
    }

    @Test
    @DisplayName("the extensions are still reported, so vector search and the like keep lighting up")
    void extensionsStillReported() {
        assertThat(bulk().get("public").hasExtension("vector")).isTrue();
    }
}
