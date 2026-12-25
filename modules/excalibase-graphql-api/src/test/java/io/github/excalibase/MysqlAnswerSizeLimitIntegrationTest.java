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

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    private JdbcTemplate jdbc;

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        JdbcTemplate setup = database();
        setup.execute("CREATE TABLE bulk (id INT PRIMARY KEY, tag VARCHAR(10), v LONGTEXT)");
        setup.execute("CREATE TABLE small (id INT PRIMARY KEY, v VARCHAR(10))");
        setup.execute("INSERT INTO small VALUES (1, 'one')");
        setup.execute("CREATE TABLE parent (id INT PRIMARY KEY, v LONGTEXT)");
        setup.execute("CREATE TABLE child (id INT PRIMARY KEY, parent_id INT, FOREIGN KEY (parent_id) REFERENCES parent(id))");
        setup.execute("INSERT INTO parent VALUES (1, REPEAT('x', 100000))");
        for (int id = 1; id <= 20; id++) {
            setup.execute("INSERT INTO child VALUES (" + id + ", 1)");
        }
        Map<String, String> properties = EngineProperties.mysql(mysql, "test-proj");
        properties.put("app.max-answer-bytes-mysql", "1048576");
        return properties;
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()));
    }

    /** 20 rows of 100 KB: each a small packet, twice the limit together. */
    @BeforeEach
    void refill() {
        jdbc = database();
        jdbc.execute("TRUNCATE TABLE bulk");
        for (int id = 1; id <= 20; id++) {
            jdbc.execute("INSERT INTO bulk VALUES (" + id + ", 't', REPEAT('x', 100000))");
        }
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
        assertGraphqlRefused(http.graphql(GRAPHQL, "{ testBulk { id v } }"));
    }

    @Test
    void rowsAWriteReadsBack_thatOnlyTogetherPassTheLimit_areRefused_andNothingIsWritten() {
        assertRefused(http.patchJson(REST + ALL_ROWS, Map.of("tag", "u"), PREFER, REPRESENT));
        assertRefused(http.delete(REST + ALL_ROWS, PREFER, REPRESENT));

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
