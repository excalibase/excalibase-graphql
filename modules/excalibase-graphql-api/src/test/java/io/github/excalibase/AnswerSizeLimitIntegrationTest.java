package io.github.excalibase;

import static io.github.excalibase.PermissionDocs.callable;
import static io.github.excalibase.PermissionDocs.entry;
import static io.github.excalibase.PermissionDocs.everything;
import static io.github.excalibase.PermissionDocs.tracked;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** One answer is bounded in bytes: over the limit it is refused whole, and the engine goes on serving. */
class AnswerSizeLimitIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-sizes";
    private static final String REST = "/" + PROJECT + "/api/v1/";
    private static final String GRAPHQL = "/" + PROJECT + "/graphql";
    private static final String REPRESENT = "return=representation";
    private static final String PREFER = "Prefer";
    private static final String ALL_ROWS = "bulk?id=lte.20";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    static HttpServer policies;

    private JdbcTemplate jdbc;

    @AfterAll
    static void stopPolicies() {
        if (policies != null) policies.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        JdbcTemplate setup = database();
        setup.execute("CREATE TABLE big (id INT PRIMARY KEY, tag TEXT, v TEXT)");
        setup.execute("INSERT INTO big SELECT g, 't', repeat('x', 100000) FROM generate_series(1, 30) g");
        setup.execute("CREATE TABLE bulk (id INT PRIMARY KEY, tag TEXT, v TEXT)");
        setup.execute("CREATE TABLE small (id INT PRIMARY KEY, v TEXT)");
        setup.execute("INSERT INTO small VALUES (1, 'one')");
        setup.execute("CREATE FUNCTION all_big() RETURNS SETOF big LANGUAGE sql STABLE AS 'SELECT * FROM big'");
        setup.execute("CREATE TABLE parent (id SERIAL PRIMARY KEY, v TEXT)");
        setup.execute("CREATE TABLE child (id SERIAL PRIMARY KEY, parent_id INT REFERENCES parent(id))");
        setup.execute("INSERT INTO parent (v) VALUES (repeat('x', 100000))");
        setup.execute("INSERT INTO child (parent_id) SELECT 1 FROM generate_series(1, 20)");
        // Rows that are big as written, whatever the request sends or asks back.
        setup.execute("CREATE TABLE heavy (id SERIAL PRIMARY KEY, v TEXT DEFAULT repeat('x', 400000))");
        setup.execute("CREATE TABLE heavy_child (id SERIAL PRIMARY KEY, heavy_id INT REFERENCES heavy(id), "
                + "v TEXT DEFAULT repeat('x', 400000))");
        setup.execute("CREATE TABLE heavy_leaf (id SERIAL PRIMARY KEY, child_id INT REFERENCES heavy_child(id))");
        setup.execute("CREATE FUNCTION retag_bulk() RETURNS SETOF bulk LANGUAGE sql VOLATILE "
                + "AS 'UPDATE bulk SET tag = ''f'' RETURNING *'");
        serveRules();

        Map<String, String> properties = EngineProperties.datasource(postgres);
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.hmac-secret", "k".repeat(48));
        properties.put("app.security.rls.policy-url", "http://localhost:" + policies.getAddress().getPort() + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.max-answer-bytes", "1048576");
        return properties;
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()));
    }

    private static void serveRules() {
        try {
            policies = HttpServer.create(new InetSocketAddress(0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        String rules = PermissionDocs.document(PROJECT, 1,
                List.of(entry("public.big", "anon", everything()), entry("public.bulk", "anon", everything()),
                        entry("public.small", "anon", everything()), entry("public.parent", "anon", everything()),
                        entry("public.child", "anon", everything()),
                        entry("public.heavy", "anon", everything()), entry("public.heavy_child", "anon", everything()),
                        entry("public.heavy_leaf", "anon", everything())),
                List.of(tracked("public.all_big", "QUERY", true, null),
                        tracked("public.retag_bulk", "MUTATION", true, null)),
                List.of(callable("public.all_big", "anon"), callable("public.retag_bulk", "anon")));
        PermissionDocs.serve(policies, PROJECT, () -> rules);
        policies.start();
    }

    /** 20 rows of 100 KB: twice the limit together. */
    @BeforeEach
    void refill() {
        jdbc = database();
        jdbc.execute("TRUNCATE bulk");
        jdbc.execute("INSERT INTO bulk SELECT g, 't', repeat('x', 100000) FROM generate_series(1, 20) g");
    }

    private static void assertRefused(HttpAnswer answer) {
        assertThat(answer.status()).as(head(answer)).isEqualTo(413);
        assertThat(answer.json().path("code").asText()).isEqualTo("result_too_large");
    }

    private static void assertGraphqlRefused(HttpAnswer answer) {
        assertThat(answer.status()).as(head(answer)).isEqualTo(200);
        JsonNode error = answer.json().path("errors").path(0);
        assertThat(error.path("extensions").path("code").asText()).as(head(answer)).isEqualTo("result_too_large");
    }

    private static String head(HttpAnswer answer) {
        return answer.body().substring(0, Math.min(300, answer.body().length()));
    }

    private int count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM bulk WHERE " + where, Integer.class);
    }

    @Test
    void aReadOverTheLimit_isRefused_andOneUnderItIsWhole() {
        assertRefused(http.get(REST + "big"));

        HttpAnswer narrow = http.get(REST + "big?select=id,tag");
        assertThat(narrow.status()).as(head(narrow)).isEqualTo(200);
        assertThat(narrow.json().path("data")).hasSize(30);
        HttpAnswer few = http.get(REST + "big?limit=5");
        assertThat(few.status()).as(head(few)).isEqualTo(200);
        assertThat(few.json().path("data")).hasSize(5);
    }

    @Test
    void csvCountedAndFunctionReadsOverTheLimit_areRefused() {
        assertThat(http.get(REST + "big", "Accept", "text/csv").status()).isEqualTo(413);
        assertRefused(http.get(REST + "big", PREFER, "count=exact"));
        assertRefused(http.get(REST + "rpc/all_big"));
        assertRefused(http.postJson(REST + "rpc/all_big", Map.of()));
    }

    @Test
    void aGraphqlReadOverTheLimit_isRefused_alsoWhenOnlyItsRootFieldsTogetherPassIt() {
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ publicBig { id v } }"));
        assertGraphqlRefused(http.graphql(GRAPHQL,
                "{ a: publicBig(limit: 7) { id v } b: publicBig(limit: 7) { id v } }"));
    }

    @Test
    void aRestWriteAnsweringOverTheLimit_isRefused_andNothingIsWritten() {
        assertRefused(http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, REPRESENT));
        assertRefused(http.delete(REST + ALL_ROWS, PREFER, REPRESENT));

        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    @Test
    void aFunctionThatWritesAndAnswersOverTheLimit_saysItWasRolledBack() {
        HttpAnswer answer = http.postJson(REST + "rpc/retag_bulk", Map.of());

        assertRefused(answer);
        assertThat(answer.json().path("message").asText()).contains("rolled back");
        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    @Test
    void aGraphqlWriteAnsweringOverTheLimit_isRefused_andNothingIsWritten() {
        assertGraphqlRefused(http.graphql(GRAPHQL,
                "mutation { updatePublicBulk(where: { id: { lte: 20 } }, input: { tag: \"u\" }) { id v } }"));

        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    /** Aliases and one parent under many rows answer the same bytes again. */
    @Test
    void aReadThatMultipliesASmallValue_isRefused() {
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ publicBig(limit: 3) { a: v b: v c: v d: v } }"));
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ publicChild { publicParentId { v } } }"));
        assertRefused(http.get(REST + "child?select=id,parent(v)"));
        assertRefused(http.get(REST + "child?select=a:parent(v),b:parent(v)&limit=8"));
    }

    /** A nested insert runs a mutation as ordered statements, each with an answer of its own. */
    @Test
    void mutationStatementsThatOnlyTogetherPassTheLimit_areRefused_andNothingIsWritten() {
        String insert = "n: createPublicParent(input: { v: \"new\", publicChild: { data: [{}] } }) { id }";
        String update = "updatePublicBulk(where: { id: { lte: 6 } }, input: { tag: \"u\" }) { id v }";

        assertGraphqlRefused(http.graphql(GRAPHQL,
                "mutation { " + insert + " a: " + update + " b: " + update + " }"));

        assertThat(count("tag = 't'")).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parent", Integer.class)).isEqualTo(1);
    }

    /** Each root's row is under the limit; the rows kept until the answer is built are not. */
    @Test
    void aNestedInsertWhoseRootsOnlyTogetherPassTheLimit_isRefused_andNothingIsWritten() {
        String root = "{ publicHeavyChild: { data: [{ v: \"s\" }] } }";
        String roots = String.join(", ", Collections.nCopies(10, root));

        assertHeavyRefused("createManyPublicHeavy(inputs: [" + roots + "]) { id }");
    }

    /** A child that has children of its own is kept too, to be bound into them. */
    @Test
    void aNestedInsertWhoseParentRowsOnlyTogetherPassTheLimit_isRefused_andNothingIsWritten() {
        String child = "{ publicHeavyLeaf: { data: [{}] } }";
        String children = String.join(", ", Collections.nCopies(5, child));

        assertHeavyRefused("createPublicHeavy(input: { v: \"s\", publicHeavyChild: { data: [" + children + "] } }) { id }");
    }

    @Test
    void aNestedInsertUnderTheLimit_isWritten() {
        HttpAnswer answer = http.graphql(GRAPHQL,
                "mutation { createPublicHeavy(input: { publicHeavyChild: { data: [{ v: \"s\" }] } }) { id } }");

        assertThat(answer.json().path("data").path("createPublicHeavy").path("id").isNumber()).as(head(answer)).isTrue();
        jdbc.execute("TRUNCATE heavy CASCADE");
    }

    private void assertHeavyRefused(String mutation) {
        HttpAnswer answer = http.graphql(GRAPHQL, "mutation { " + mutation + " }");

        assertGraphqlRefused(answer);
        assertThat(answer.json().path("errors").path(0).path("message").asText()).contains("rolled back");
        assertThat(jdbc.queryForObject("SELECT (SELECT count(*) FROM heavy) + (SELECT count(*) FROM heavy_child)",
                Integer.class)).isZero();
    }

    @Test
    void aBulkPatchThatAsksForNoRows_isNotRefused() {
        HttpAnswer answer = http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"));

        assertThat(answer.status()).as(head(answer)).isIn(200, 204);
        assertThat(count("tag = 'u'")).isEqualTo(20);
    }

    @Test
    void aBulkDeleteThatAsksForNoRows_isNotRefused() {
        HttpAnswer answer = http.delete(REST + ALL_ROWS);

        assertThat(answer.status()).as(head(answer)).isIn(200, 204);
        assertThat(count("true")).isZero();
    }

    @Test
    void aBulkUpsertThatAsksForNoRows_isNotRefused() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int id = 1; id <= 20; id++) rows.add(Map.of("id", id, "tag", "m"));

        HttpAnswer answer = http.postJson(REST + "bulk", rows, PREFER, "resolution=merge-duplicates");

        assertThat(answer.status()).as(head(answer)).isIn(200, 201);
        assertThat(count("tag = 'm'")).isEqualTo(20);
    }

    @Test
    void maxAffected_stillCountsTheRows_whenNoRowsAreAskedFor() {
        HttpAnswer refused = http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, "max-affected=19");
        assertThat(refused.status()).as(head(refused)).isEqualTo(400);
        assertThat(refused.body()).contains("max-affected");
        assertThat(http.delete(REST + ALL_ROWS, PREFER, "max-affected=19").status()).isEqualTo(400);
        assertThat(count("tag = 't'")).isEqualTo(20);

        HttpAnswer allowed = http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, "max-affected=20");
        assertThat(allowed.status()).as(head(allowed)).isIn(200, 204);
        assertThat(count("tag = 'u'")).isEqualTo(20);
        assertThat(http.delete(REST + ALL_ROWS, PREFER, "max-affected=20").status()).isIn(200, 204);
        assertThat(count("true")).isZero();
    }

    /** The driver counts one result, not all a connection ever read. */
    @Test
    void manyReadsUnderTheLimit_areAllServed() {
        for (int i = 0; i < 60; i++) {
            HttpAnswer answer = http.get(REST + "big?limit=8");
            assertThat(answer.status()).as(head(answer)).isEqualTo(200);
        }
    }

    @Test
    void aRefusalLeavesThePoolServing() {
        for (int i = 0; i < 12; i++) {
            assertRefused(http.get(REST + "big"));
            HttpAnswer next = http.get(REST + "small");
            assertThat(next.status()).as(head(next)).isEqualTo(200);
        }
    }
}
