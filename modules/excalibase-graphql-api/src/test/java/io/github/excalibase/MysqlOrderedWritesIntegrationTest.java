package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.DatabaseAccess;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.MySQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The cases of {@link OrderedWritesIntegrationTest} that MySQL can ask: it has no Collection writes. */
class MysqlOrderedWritesIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-mysql-ordered-writes";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    private JdbcTemplate jdbc;

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        JdbcTemplate setup = DatabaseAccess.template(mysql);
        setup.execute("CREATE TABLE seats (id INT PRIMARY KEY, status VARCHAR(10) NOT NULL DEFAULT 'free',"
                + " holder VARCHAR(10))");
        return EngineProperties.mysql(mysql, PROJECT);
    }

    @BeforeEach
    void seed() {
        jdbc = DatabaseAccess.template(mysql);
        jdbc.execute("DELETE FROM seats");
        jdbc.execute("INSERT INTO seats (id) WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n"
                + " WHERE i < 100) SELECT i FROM n");
    }

    private JsonNode post(String mutation) {
        try {
            return http.postJson("/" + PROJECT + "/graphql", Map.of("query", "mutation { " + mutation + " }")).json();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String type() {
        return Character.toUpperCase(mysql.getDatabaseName().charAt(0)) + mysql.getDatabaseName().substring(1) + "Seats";
    }

    private List<JsonNode> together(int count, IntFunction<String> mutation) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonNode>> answers = IntStream.range(0, count).mapToObj(i -> threads.submit(() -> {
                go.await();
                return post(mutation.apply(i));
            })).toList();
            go.countDown();
            List<JsonNode> all = new ArrayList<>();
            for (Future<JsonNode> answer : answers) all.add(answer.get());
            return all;
        }
    }

    @Test
    void twoWritesToOneRow_areBothSaved() {
        JsonNode answer = post("a: update" + type() + "(where: {id: {eq: 1}}, input: {status: \"held\"}) { id }"
                + " b: update" + type() + "(where: {id: {eq: 1}}, input: {holder: \"ann\"}) { id }");

        assertThat(answer.has("errors")).as(answer.toString()).isFalse();
        assertThat(jdbc.queryForObject("SELECT CONCAT(status, ':', holder) FROM seats WHERE id = 1", String.class))
                .isEqualTo("held:ann");
    }

    @Test
    void twoHundredWritersOnOneRow_allCount() throws Exception {
        List<JsonNode> answers = together(200,
                i -> "w: update" + type() + "(where: {id: {eq: 1}}, input: {holder: \"h" + i + "\"}) { id }");

        assertThat(answers).filteredOn(a -> a.at("/data/w").size() == 1).hasSize(200);
    }

    @Test
    void fourHundredBuyersForAHundredSeats_sellExactlyAHundred() throws Exception {
        List<JsonNode> answers = together(400, i -> "w: update" + type() + "(where: {id: {eq: " + (1 + i % 100)
                + "}, status: {eq: \"free\"}}, input: {status: \"sold\", holder: \"" + i + "\"}) { holder }");

        assertThat(answers).filteredOn(a -> a.at("/data/w").size() == 1).hasSize(100);
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT holder) FROM seats WHERE status = 'sold'", Integer.class))
                .isEqualTo(100);
    }
}
