package io.github.excalibase;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

/**
 * The answer limit on MySQL, where the driver bounds one packet: a read's single value, and the rows a write reads
 * back, which arrive one by one and are added up by the engine.
 */
class MysqlAnswerSizeLimitIntegrationTest extends EngineIntegrationTest {

    private static final String REST = "/test-proj/api/v1/";
    private static final String GRAPHQL = "/test-proj/graphql";
    private static final String REPRESENT = "return=representation";
    private static final String PREFER = "Prefer";
    private static final String ALL_ROWS = "bulk?id=lte.20";

    /** A server whose packet limit is under the engine's: it cuts the answer itself and warns. */
    static final MySQLContainer<?> SMALL_PACKETS = new MySQLContainer<>("mysql:8.4")
            .withCommand("--max-allowed-packet=1M");

    private JdbcTemplate jdbc;

    MySQLContainer<?> server() {
        return SMALL_PACKETS;
    }

    @Override
    public Map<String, String> getProperties() {
        server().start();
        JdbcTemplate setup = database();
        setup.execute("CREATE TABLE bulk (id INT PRIMARY KEY, tag VARCHAR(10), v LONGTEXT)");
        setup.execute("CREATE TABLE small (id INT PRIMARY KEY, v VARCHAR(10))");
        setup.execute("INSERT INTO small VALUES (1, 'one')");
        // A row over the limit that costs almost nothing to send: the database fills its big columns.
        setup.execute("CREATE TABLE wide (id INT PRIMARY KEY, tag VARCHAR(10), "
                + "a LONGTEXT DEFAULT (REPEAT('x', 600000)), b LONGTEXT DEFAULT (REPEAT('y', 600000)))");
        setup.execute("CREATE TABLE parent (id INT PRIMARY KEY, v LONGTEXT)");
        setup.execute("CREATE TABLE child (id INT PRIMARY KEY, parent_id INT, FOREIGN KEY (parent_id) REFERENCES parent(id))");
        setup.execute("INSERT INTO parent VALUES (1, REPEAT('x', 100000))");
        for (int id = 1; id <= 20; id++) {
            setup.execute("INSERT INTO child VALUES (" + id + ", 1)");
        }
        Map<String, String> properties = EngineProperties.mysql(server(), "test-proj");
        properties.put("app.max-answer-bytes-mysql", "1048576");
        return properties;
    }

    private JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(server().getJdbcUrl(), server().getUsername(),
                server().getPassword()));
    }

    /** 20 rows of 100 KB: each a small packet, twice the limit together. */
    @BeforeEach
    void refill() {
        jdbc = database();
        jdbc.execute("TRUNCATE TABLE bulk");
        for (int id = 1; id <= 20; id++) {
            jdbc.execute("INSERT INTO bulk VALUES (" + id + ", 't', REPEAT('x', 100000))");
        }
        jdbc.execute("TRUNCATE TABLE wide");
        jdbc.execute("INSERT INTO wide (id, tag) VALUES (1, 't')");
    }

    private static String head(HttpAnswer answer) {
        return answer.body().substring(0, Math.min(300, answer.body().length()));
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

    private void assertWriteRefused(HttpAnswer answer) {
        assertRefused(answer);
        assertThat(answer.json().path("message").asText()).contains("rolled back");
        HttpAnswer next = http.get(REST + "small");
        assertThat(next.status()).as(head(next)).isEqualTo(200);
    }

    private void assertGraphqlServes() {
        HttpAnswer next = http.graphql(GRAPHQL, "{ testSmall { id } }");
        assertThat(next.json().path("data").path("testSmall")).as(head(next)).hasSize(1);
    }

    private String wideRows() {
        return jdbc.queryForObject("SELECT group_concat(id, tag ORDER BY id) FROM wide", String.class);
    }

    private int count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM bulk WHERE " + where, Integer.class);
    }

    @Test
    void aReadOverTheLimit_isRefused_andTheVeryNextRequestIsServed() {
        for (int i = 0; i < 12; i++) {
            assertRefused(http.get(REST + "bulk"));
            HttpAnswer next = http.get(REST + "small");
            assertThat(next.status()).as(head(next)).isEqualTo(200);
        }
        HttpAnswer few = http.get(REST + "bulk?limit=5");
        assertThat(few.status()).as(head(few)).isEqualTo(200);
        assertThat(few.json().path("data")).hasSize(5);
    }

    @Test
    void aGraphqlReadOverTheLimit_isRefused() {
        for (int i = 0; i < 4; i++) {
            assertGraphqlRefused(http.graphql(GRAPHQL, "{ testBulk { id v } }"));
            assertGraphqlServes();
        }
    }

    @Test
    void aRestWriteOfOneRowOverTheLimit_saysItWasRolledBack_andTheNextRequestIsServed() {
        Map<String, Object> added = Map.of("id", 2, "tag", "n");
        Map<String, Object> merged = Map.of("id", 1, "tag", "m");
        String merge = "resolution=merge-duplicates," + REPRESENT;

        assertWriteRefused(http.postJson(REST + "wide", added, PREFER, REPRESENT));
        assertWriteRefused(http.postJson(REST + "wide", List.of(added), PREFER, REPRESENT));
        assertWriteRefused(http.patchJson(REST + "wide?id=eq.1", Map.of("tag", "p"), PREFER, REPRESENT));
        assertWriteRefused(http.delete(REST + "wide?id=eq.1", PREFER, REPRESENT));
        assertWriteRefused(http.postJson(REST + "wide", merged, PREFER, merge));
        assertWriteRefused(http.postJson(REST + "wide", List.of(merged), PREFER, merge));
        assertWriteRefused(http.postJson(REST + "wide", added, PREFER, "tx=rollback," + REPRESENT));

        assertThat(wideRows()).isEqualTo("1t");
    }

    @Test
    void aGraphqlWriteOfOneRowOverTheLimit_saysItWasRolledBack_andTheNextRequestIsServed() {
        for (String mutation : List.of(
                "createTestWide(input: { id: 2, tag: \"n\" }) { id a b }",
                "createManyTestWide(inputs: [{ id: 2, tag: \"n\" }]) { id a b }",
                "updateTestWide(where: { id: { eq: 1 } }, input: { tag: \"u\" }) { id a b }",
                "deleteTestWide(where: { id: { eq: 1 } }) { id a b }")) {
            HttpAnswer answer = http.graphql(GRAPHQL, "mutation { " + mutation + " }");

            assertGraphqlRefused(answer);
            assertThat(answer.json().path("errors").path(0).path("message").asText()).contains("rolled back");
            assertGraphqlServes();
        }
        assertThat(wideRows()).isEqualTo("1t");
    }

    @Test
    void graphqlVariablesTooLargeToSend_areRefused_andNothingIsWritten() {
        Map<String, Object> variables = Map.of("v", "y".repeat(1_200_000));
        for (String mutation : List.of(
                "createTestBulk(input: { id: 30, v: $v }) { id }",
                "updateTestBulk(where: { id: { eq: 1 } }, input: { v: $v }) { id }")) {
            HttpAnswer answer = http.postJson(GRAPHQL,
                    Map.of("query", "mutation($v: String) { " + mutation + " }", "variables", variables));

            assertThat(answer.json().path("errors").path(0).path("extensions").path("code").asText())
                    .as(head(answer)).isEqualTo("payload_too_large");
            assertGraphqlServes();
        }
        assertThat(count("v LIKE 'x%'")).isEqualTo(20);
        assertThat(count("true")).isEqualTo(20);
    }

    @Test
    void rowsAWriteReadsBack_thatOnlyTogetherPassTheLimit_areRefused_andNothingIsWritten() {
        assertWriteRefused(http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, REPRESENT));
        assertWriteRefused(http.delete(REST + ALL_ROWS, PREFER, REPRESENT));

        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    /** Aliases, one parent under many rows, and repeated root fields each answer the same bytes again. */
    @Test
    void aReadThatMultipliesASmallValue_isRefused() {
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ testBulk(limit: 3) { a: v b: v c: v d: v } }"));
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ testChild { testParentId { v } } }"));
        assertGraphqlRefused(http.graphql(GRAPHQL,
                "{ a: testBulk(limit: 6) { v } b: testBulk(limit: 6) { v } }"));
        assertRefused(http.get(REST + "child?select=id,parent(v)"));
        assertRefused(http.get(REST + "child?select=a:parent(v),b:parent(v)&limit=8"));
    }

    /** Each field answers under the limit; together they are over it, and no field's write is kept. */
    @Test
    void mutationRootFieldsThatOnlyTogetherPassTheLimit_areRefused_andNothingIsWritten() {
        String field = "updateTestBulk(where: { id: { lte: 6 } }, input: { tag: \"u\" }) { id v }";

        assertGraphqlRefused(http.graphql(GRAPHQL, "mutation { a: " + field + " b: " + field + " }"));

        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    /** The stored column the rows do not send is read back with them, one row's upsert after another. */
    @Test
    void aBulkUpsertAnsweringOverTheLimit_isRefused_andNothingIsWritten() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int id = 1; id <= 20; id++) {
            rows.add(Map.of("id", id, "tag", "m"));
        }

        assertRefused(http.postJson(REST + "bulk", rows, PREFER, "resolution=merge-duplicates," + REPRESENT));

        assertThat(count("tag = 't'")).isEqualTo(20);
    }

    @Test
    void aWriteTooLargeToSend_isRefusedAsTheDataSent_andNothingIsWritten() {
        HttpAnswer answer = http.patchJson(REST + ALL_ROWS, Map.of("v", "y".repeat(1_200_000)));

        assertThat(answer.status()).as(head(answer)).isEqualTo(413);
        assertThat(answer.json().path("code").asText()).isEqualTo("payload_too_large");
        assertThat(answer.json().path("message").asText()).contains("Nothing was written");
        assertThat(count("v LIKE 'x%'")).isEqualTo(20);
    }

    @Test
    void aBulkWriteThatAsksForNoRows_isNotRefused_andMaxAffectedStillCounts() {
        HttpAnswer refused = http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, "max-affected=19");
        assertThat(refused.status()).as(head(refused)).isEqualTo(400);
        assertThat(http.delete(REST + ALL_ROWS, PREFER, "max-affected=19").status()).isEqualTo(400);
        assertThat(count("tag = 't'")).isEqualTo(20);

        HttpAnswer patched = http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, "max-affected=20");
        assertThat(patched.status()).as(head(patched)).isIn(200, 204);
        assertThat(count("tag = 'u'")).isEqualTo(20);
        assertThat(http.patchJson(REST + ALL_ROWS, Map.of("tag", "w")).status()).isIn(200, 204);
        assertThat(http.delete(REST + ALL_ROWS).status()).isIn(200, 204);
        assertThat(count("true")).isZero();
    }
}
