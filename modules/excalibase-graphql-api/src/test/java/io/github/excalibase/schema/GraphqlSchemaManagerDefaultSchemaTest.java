package io.github.excalibase.schema;

import graphql.parser.Parser;
import io.github.excalibase.spi.SqlEngineFactory;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The schema a call that names none is served from, and what that choice leaves alone. */
class GraphqlSchemaManagerDefaultSchemaTest {

    private static final String DEFAULT_QUERY = "{ __schema { types { name fields { name } } } }";

    private static SchemaInfo tables(String... qualified) {
        SchemaInfo schema = new SchemaInfo();
        for (String table : qualified) {
            schema.setTableSchema(table, table.substring(0, table.indexOf('.')));
            schema.addColumn(table, "id", "integer");
            schema.addPrimaryKey(table, "id");
        }
        return schema;
    }

    @Test
    void postgresWithTablesInPublicAndAnotherSchema_defaultsToPublic() {
        SchemaInfo schema = tables("mine.tasks", "public.items");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("postgres", List.of("mine", "public"), schema))
                .isEqualTo("public");
    }

    @Test
    void postgresWhoseOnlyTablesAreInItsOwnSchema_keepsThatSchema() {
        SchemaInfo schema = tables("mine.tasks");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("postgres", List.of("mine", "public"), schema))
                .isEqualTo("mine");
    }

    @Test
    void postgresWithNoTablesAtAll_keepsTheFirstSchema() {
        assertThat(GraphqlSchemaManager.defaultSchemaOf("postgres", List.of("mine", "public"), new SchemaInfo()))
                .isEqualTo("mine");
        assertThat(GraphqlSchemaManager.defaultSchemaOf("postgres", List.of(), new SchemaInfo())).isEqualTo("public");
    }

    @Test
    void mysqlWithADatabaseCalledPublic_keepsTheFirstSchemaWithTables() {
        SchemaInfo schema = tables("mine.tasks", "public.items");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("mysql", List.of("mine", "public"), schema))
                .isEqualTo("mine");
    }

    @Test
    void aFileDatabase_keepsItsOwnFirstSchema() {
        SchemaInfo schema = tables("main.tasks", "public.items");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("sqlite", List.of("main", "public"), schema))
                .isEqualTo("main");
    }

    @Test
    void documentDatabases_keepTheFirstSchemaWithTables() {
        SchemaInfo schema = tables("mine.tasks", "public.items");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("mongodb", List.of("mine", "public"), schema)).isEqualTo("mine");
        assertThat(GraphqlSchemaManager.defaultSchemaOf("documentdb", List.of("mine", "public"), schema))
                .isEqualTo("mine");
    }

    @Test
    void postgresNamedByItsAlias_takesTheSameRule() {
        SchemaInfo schema = tables("mine.tasks", "public.items");

        assertThat(GraphqlSchemaManager.defaultSchemaOf("postgresql", List.of("mine", "public"), schema))
                .isEqualTo("public");
    }

    @Test
    void theGraphqlNamesAndQueriesOfAProjectWithTwoSchemas_doNotDependOnTheDefault() {
        SchemaInfo schema = tables("mine.tasks", "public.items");
        GraphqlSchemaManager manager = new GraphqlSchemaManager(null, 30, "postgres",
                GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, null, false);

        GraphqlSchemaManager.EngineState servedFromMine = state(manager, schema, "mine");
        GraphqlSchemaManager.EngineState servedFromPublic = state(manager, schema, "public");

        Object namesFromMine = servedFromMine.introspectionHandler().execute(DEFAULT_QUERY, Map.of());
        assertThat(servedFromPublic.introspectionHandler().execute(DEFAULT_QUERY, Map.of()))
                .isEqualTo(namesFromMine);
        List<String> queries = new ArrayList<>();
        for (String field : List.of("mineTasks", "publicItems", "tasks", "items", "mine_tasks", "public_items")) {
            queries.add("{ " + field + " { id } }");
        }
        int compiled = 0;
        for (String query : queries) {
            String fromMine = sqlOrError(servedFromMine, query);
            assertThat(sqlOrError(servedFromPublic, query)).isEqualTo(fromMine);
            if (!fromMine.startsWith("ERROR")) {
                compiled++;
            }
        }
        assertThat(compiled).isGreaterThanOrEqualTo(2);
    }

    @Test
    void liveUpdatesForABareTableName_followTheSameDefault() {
        SchemaInfo schema = tables("mine.tasks", "public.items");
        GraphqlSchemaManager manager = new GraphqlSchemaManager(null, 30, "postgres",
                GraphqlSchemaManager.DEFAULT_MAX_QUERY_DEPTH, 30, "", null, null, null, false);

        assertThat(GraphqlSchemaManager.tableFor(state(manager, schema, "public"), "items")).contains("public.items");
        assertThat(GraphqlSchemaManager.tableFor(state(manager, schema, "mine"), "tasks")).contains("mine.tasks");
    }

    private static GraphqlSchemaManager.EngineState state(GraphqlSchemaManager manager, SchemaInfo schema,
                                                          String defaultSchema) {
        var engine = SqlEngineFactory.create("postgres");
        var reflection = new GraphqlSchemaManager.Reflection(schema, defaultSchema, "postgres", engine, null,
                (sql, params) -> false);
        return manager.assemble(reflection,
                io.github.excalibase.access.AccessPlan.allAccess(engine.dialect().permissionDialect(), schema),
                GraphqlSchemaManager.NO_DOCUMENT);
    }

    private static String sqlOrError(GraphqlSchemaManager.EngineState state, String query) {
        try {
            return state.compiler().compile(new Parser().parseDocument(query)).sql().replaceAll("\"[0-9a-f]{8}\"", "\"alias\"");
        } catch (RuntimeException e) {
            return "ERROR " + e.getMessage();
        }
    }
}
