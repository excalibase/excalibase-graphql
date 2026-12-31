package io.github.excalibase;

import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link StructuredInputContract} on Postgres, with hstore and pgvector installed. */
class PostgresStructuredInputIntegrationTest extends StructuredInputContract {

    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @Override
    public Map<String, String> getProperties() {
        return EngineProperties.postgres(database, "test-proj");
    }

    @Override
    JdbcTemplate open() {
        return new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()));
    }

    @Override
    void createWorks() {
        for (String sql : List.of("CREATE EXTENSION hstore", "CREATE EXTENSION vector", "CREATE TYPE mood AS ENUM ('a', 'b')",
                "CREATE TYPE span AS RANGE (subtype = int4)", "CREATE TYPE place AS (street text, zip text)", "CREATE DOMAIN note AS text", "CREATE TABLE works (id int PRIMARY KEY, "
                + "j json, jb jsonb, ta text[], ia int[], ma mood[], r int4range, v vector(2), hv halfvec(2), h hstore, p place, sp span)")) {
            jdbc.execute(sql);
        }
    }

    @Override
    List<String> plainTypes() {
        return jdbc.queryForList("SELECT format_type(oid, NULL) FROM pg_type WHERE typtype IN ('b', 'r', 'm', 'e', 'd') "
                + "AND typcategory <> 'A' AND typname NOT IN ('json', 'jsonb', 'hstore') AND typnamespace <> 'information_schema'::regnamespace "
                + "ORDER BY 1", String.class);
    }

    @Override
    boolean readsAList(String type) {
        return type.endsWith("range") || type.equals("span") || type.equals("vector") || type.equals("halfvec");
    }

    @Override
    String create(String table) {
        return "createPublic" + Character.toUpperCase(table.charAt(0)) + table.substring(1);
    }

    /** What each way takes today. A list for a range or vector works over REST only, an object for hstore over GraphQL only. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            both    | j  | {"a":1}   | {"a":1}
            both    | jb | [1,2]     | [1, 2]
            both    | jb | {}        | {}
            both    | ta | ["a","b"] | {a,b}
            both    | ta | []        | {}
            both    | ia | [1,2]     | {1,2}
            both    | ma | ["a"]     | {a}
            rest    | r  | [1,2]     | [1,3)
            rest    | sp | [1,2]     | [1,2]
            rest    | v  | [1,2]     | [1,2]
            rest    | hv | [1,2]     | [1,2]
            graphql | h  | {"a":"1"} | "a"=>"1"
            """)
    void whatWorksKeepsWorking(String way, String column, String value, String stored) {
        jdbc.update("DELETE FROM works");
        if (!way.equals("graphql")) {
            var rest = http.send("POST", REST + "works", "{\"id\":1,\"" + column + "\":" + value + "}", "Content-Type", "application/json");
            assertThat(rest.status()).as(rest.body()).isEqualTo(201);
        }
        if (!way.equals("rest")) {
            var graphql = variable("works", column, json(value));
            assertThat(graphql.json().has("errors")).as(graphql.body()).isFalse();
        }
        assertThat(jdbc.queryForList("SELECT " + column + "::text FROM works", String.class))
                .hasSize(way.equals("both") ? 2 : 1).containsOnly(stored);
    }

    @Test
    void aCompositeTakesItsOwnFieldsAndNoOther() {
        jdbc.update("DELETE FROM works");
        var withAForeignField = variable("works", "p", Map.of("street", "s", "city", "c"));
        assertThat(withAForeignField.json().at("/errors/0/message").asText()).as(withAForeignField.body()).contains("city");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM works", Integer.class)).isZero();

        var withItsOwnField = variable("works", "p", Map.of("street", "s"));
        assertThat(withItsOwnField.json().has("errors")).as(withItsOwnField.body()).isFalse();
        assertThat(jdbc.queryForList("SELECT (p).street FROM works", String.class)).containsExactly("s");
    }

    @Test
    void anObjectOrListInAFieldOfACompositeIsRefused() {
        jdbc.update("DELETE FROM works");
        for (Object value : List.of(Map.of("a", 1), Map.of(), List.of("a"))) {
            var answer = variable("works", "p", Map.of("street", value));
            assertThat(answer.json().at("/errors/0/message").asText()).as(answer.body()).contains("p.street");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM works", Integer.class)).isZero();
    }

    @Test
    void anObjectForAnArrayColumnIsRefused() {
        jdbc.update("DELETE FROM works");
        var rest = http.send("POST", REST + "works", "{\"id\":1,\"ta\":{\"a\":1}}", "Content-Type", "application/json");
        assertThat(rest.status()).as(rest.body()).isEqualTo(400);
        assertThat(rest.json().get("column").asText()).isEqualTo("ta");
        assertThat(variable("works", "ta", Map.of("a", 1)).json().has("errors")).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM works", Integer.class)).isZero();
    }

    /** Every other way a write reaches a column: each one refuses, and leaves what was there. */
    @Test
    void everyOtherGraphqlWayAndAViewRefuseItToo() {
        for (String sql : List.of("CREATE TABLE IF NOT EXISTS box (id int PRIMARY KEY, t text)",
                "CREATE TABLE IF NOT EXISTS kid (id int PRIMARY KEY, box_id int REFERENCES box(id), t text)",
                "CREATE OR REPLACE VIEW boxview AS SELECT id, t FROM box", "DELETE FROM kid", "DELETE FROM box",
                "INSERT INTO box (id, t) VALUES (1, 'old')")) {
            jdbc.execute(sql);
        }
        schemas.reloadIfSchemaChanged();
        Map<String, String> ways = new java.util.LinkedHashMap<>();
        ways.put("update", "updatePublicBox(where: { id: { eq: 1 } }, input: { t: $v }) { id }");
        ways.put("createMany", "createManyPublicBox(inputs: [{ id: 2, t: \"ok\" }, { id: 3, t: $v }]) { id }");
        ways.put("upsert", "createPublicBox(input: { id: 1, t: $v }, onConflict: { constraint: \"box_pkey\", update_columns: [\"t\"] }) { id }");
        ways.put("collection update", "updatePublicBoxCollection(filter: { id: { eq: 1 } }, set: { t: $v }) { __typename }");
        ways.put("nested insert", "createPublicBox(input: { id: 2, t: \"ok\", publicKid: { data: [{ id: 1, t: $v }] } }) { id }");
        for (Object value : List.of(Map.of("a", 1), List.of("a"))) {
            ways.forEach((way, mutation) -> assertRefused(way, http.postJson(GRAPHQL,
                    Map.of("query", "mutation($v: JSON) { " + mutation + " }", "variables", Map.of("v", value)))));
            assertRefused("whole input", http.postJson(GRAPHQL, Map.of("query",
                    "mutation($v: PublicBoxCreateInput!) { createPublicBox(input: $v) { id } }",
                    "variables", Map.of("v", Map.of("id", 2, "t", value)))));
        }
        var view = http.send("POST", REST + "boxview", "{\"id\":2,\"t\":{\"a\":1}}", "Content-Type", "application/json");
        assertThat(view.status()).as(view.body()).isEqualTo(400);
        assertThat(jdbc.queryForList("SELECT id || ':' || t FROM box", String.class)).containsExactly("1:old");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM kid", Integer.class)).isZero();
    }

    @Test
    void aHugeOrDeeplyNestedValueIsRefusedToo() {
        jdbc.update("DELETE FROM works");
        jdbc.execute("CREATE TABLE IF NOT EXISTS long_text (id int PRIMARY KEY, t text)");
        schemas.reloadIfSchemaChanged();
        for (String value : List.of("[".repeat(900) + "]".repeat(900), "[" + "1,".repeat(100_000) + "1]")) {
            var rest = http.send("POST", REST + "long_text", "{\"id\":1,\"t\":" + value + "}", "Content-Type", "application/json");
            assertThat(rest.status()).as(rest.body()).isEqualTo(400);
            assertThat(rest.json().get("column").asText()).isEqualTo("t");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM long_text", Integer.class)).isZero();
    }

    private static void assertRefused(String way, HttpAnswer answer) {
        assertThat(answer.json().at("/errors/0/message").asText()).as("%s: %s", way, answer.body()).contains("column 't'");
    }
}
