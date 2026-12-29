package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.DatabaseAccess;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Several writes in one mutation, and Collection writes while others write the same rows, over HTTP on real
 * Postgres: every write counts, in the order sent, or none of the request does.
 */
class OrderedWritesIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-ordered-writes";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-ordered-writes.sql")
            .withCommand("postgres", "-c", "max_connections=200");

    private JdbcTemplate jdbc;

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        properties.put("spring.datasource.username", "engine");
        properties.put("spring.datasource.password", "engine");
        return properties;
    }

    @BeforeEach
    void seed() {
        jdbc = DatabaseAccess.template(postgres);
        jdbc.execute("TRUNCATE hats, seats, desks, tickets, stools, benches, children, parents, faults, ledger, guarded");
        jdbc.execute("ALTER SEQUENCE fault_once RESTART");
        jdbc.execute("INSERT INTO hats (id) VALUES (1), (2)");
    }

    private JsonNode post(String query) {
        try {
            return http.postJson("/" + PROJECT + "/graphql", Map.of("query", query)).json();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode ok(String mutation) {
        JsonNode answer = post("mutation { " + mutation + " }");
        assertThat(answer.has("errors")).as(answer.toString()).isFalse();
        return answer.get("data");
    }

    private String error(String mutation) {
        JsonNode answer = post("mutation { " + mutation + " }");
        assertThat(answer.has("errors")).as(answer.toString()).isTrue();
        return answer.at("/errors/0").toString();
    }

    /** {@code count} requests started together. */
    private List<JsonNode> together(int count, IntFunction<String> mutation) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonNode>> answers = IntStream.range(0, count).mapToObj(i -> threads.submit(() -> {
                go.await();
                return post("mutation { " + mutation.apply(i) + " }");
            })).toList();
            go.countDown();
            List<JsonNode> all = new ArrayList<>();
            for (Future<JsonNode> answer : answers) all.add(answer.get());
            return all;
        }
    }

    private static long answeredWithRows(List<JsonNode> answers) {
        return answers.stream().filter(a -> a.at("/data/w").size() == 1).count();
    }

    private int count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Integer.class);
    }

    private String hat(int id) {
        return jdbc.queryForObject("SELECT title || ':' || stock FROM hats WHERE id = " + id, String.class);
    }

    private static String setTitle(String alias, int id, String title) {
        return alias + ": updatePublicHats(where: {id: {eq: " + id + "}}, input: {title: \"" + title + "\"}) { title stock }";
    }

    private static String setStock(String alias, int id, int stock) {
        return alias + ": updatePublicHats(where: {id: {eq: " + id + "}}, input: {stock: " + stock + "}) { title stock }";
    }

    // ---- several writes in one mutation ----

    @Test
    void twoWritesToOneRow_areBothSaved_andAnsweredInTheOrderAsked() {
        JsonNode data = ok(setStock("b", 1, 7) + " " + setTitle("a", 1, "cap"));

        assertThat(hat(1)).isEqualTo("cap:7");
        assertThat(data.toString())
                .isEqualTo("{\"b\":[{\"title\":\"hat\",\"stock\":7}],\"a\":[{\"title\":\"cap\",\"stock\":7}]}");
    }

    @Test
    void threeWritesToOneRow_runInTheOrderSent() {
        ok(setTitle("a", 1, "one") + " " + setTitle("b", 1, "two") + " " + setTitle("c", 1, "three"));

        assertThat(hat(1)).isEqualTo("three:1");
    }

    @Test
    void aWriteAfterADelete_findsNothing_andADeleteAfterAWrite_removesIt() {
        JsonNode first = ok("a: deletePublicHats(where: {id: {eq: 1}}) { id } " + setTitle("b", 1, "late"));
        JsonNode second = ok(setTitle("a", 2, "early") + " b: deletePublicHats(where: {id: {eq: 2}}) { title }");

        assertThat(first.get("b")).isEmpty();
        assertThat(second.at("/b/0/title").asText()).isEqualTo("early");
        assertThat(count("hats")).isZero();
    }

    @Test
    void aLaterWrite_seesTheRowAnEarlierOneInserted() {
        JsonNode data = ok("a: createPublicHats(input: {id: 9}) { id } " + setTitle("b", 9, "new"));

        assertThat(data.at("/b/0/title").asText()).isEqualTo("new");
        assertThat(hat(9)).isEqualTo("new:1");
    }

    @Test
    void aHundredWritesInOneMutation_areAllSaved() {
        StringBuilder fields = new StringBuilder();
        for (int i = 0; i < 100; i++) fields.append(" f").append(i).append(": createPublicFaults(input: {id: ")
                .append(i).append("}) { id }");

        assertThat(ok(fields.toString()).size()).isEqualTo(100);
        assertThat(count("faults")).isEqualTo(100);
    }

    @Test
    void aMutationWithNoField_isRefused() {
        assertThat(post("mutation { }").has("errors")).isTrue();
    }

    @Test
    void anUnknownColumnInTheSecondField_runsNothing() {
        error(setTitle("a", 1, "changed") + " b: updatePublicHats(where: {id: {eq: 2}}, input: {nope: 1}) { id }");

        assertThat(hat(1)).isEqualTo("hat:1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"disk-full", "read-only", "conflict"})
    void theThirdWriteFailing_rollsBackTheFirstTwo(String fault) {
        String error = error(setTitle("a", 1, "changed") + " b: createPublicFaults(input: {id: 1}) { id }"
                + " c: createPublicFaults(input: {id: 2, note: \"" + fault + "\"}) { id }");

        assertThat(error).doesNotContain("no space left");
        assertThat(hat(1)).isEqualTo("hat:1");
        assertThat(count("faults")).isZero();
    }

    @Test
    void aDuplicateKeyInTheSecondWrite_rollsBackTheFirst() {
        String error = error(setTitle("a", 1, "changed") + " b: createPublicHats(input: {id: 2}) { id }");

        assertThat(error).contains("unique_violation");
        assertThat(hat(1)).isEqualTo("hat:1");
    }

    @Test
    void aLostLockInTheSecondWrite_runsTheWholeMutationAgain_once() {
        ok("a: createPublicHats(input: {id: 9}) { id }"
                + " b: createPublicFaults(input: {id: 1, note: \"conflict-once\"}) { id }");

        assertThat(count("hats WHERE id = 9")).isEqualTo(1);
        assertThat(count("faults")).isEqualTo(1);
    }

    @Test
    void aRowLockedByAnotherSession_endsAtTheTimeLimit_andNothingIsSaved() throws Exception {
        try (Connection holder = lockHat(2)) {
            error(setTitle("a", 1, "changed") + " " + setTitle("b", 2, "changed"));

            assertThat(hat(1)).isEqualTo("hat:1");
            holder.rollback();
        }
        assertThat(hat(2)).isEqualTo("hat:1");
    }

    @Test
    void theConnectionCutBetweenTwoWrites_savesNothing() throws Exception {
        try (Connection holder = lockHat(2)) {
            CompletableFuture<JsonNode> answer = CompletableFuture.supplyAsync(() ->
                    post("mutation { " + setTitle("a", 1, "changed") + " " + setTitle("b", 2, "changed") + " }"));
            awaitLockWaiter();
            jdbc.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE usename = 'engine' AND wait_event_type = 'Lock'");

            assertThat(answer.get().has("errors")).isTrue();
            holder.rollback();
        }
        assertThat(hat(1)).isEqualTo("hat:1");
        assertThat(hat(2)).isEqualTo("hat:1");
    }

    /** A deadlock lost twice is answered as Postgres deadlocks are on any write. */
    @Test
    void requestsWritingTwoRowsInOppositeOrder_eachSaveBothOrNeither() throws Exception {
        List<JsonNode> answers = together(20, i -> {
            int first = 1 + i % 2;
            return setTitle("a", first, "r" + i) + " " + setTitle("b", 3 - first, "r" + i)
                    + " c: createPublicFaults(input: {id: " + i + "}) { id }";
        });

        long saved = answers.stream().filter(a -> !a.has("errors")).count();
        assertThat(saved).isPositive();
        assertThat(count("faults")).isEqualTo((int) saved);
        assertThat(hat(1)).isEqualTo(hat(2));
        assertThat(answers).filteredOn(a -> a.has("errors"))
                .allSatisfy(a -> assertThat(a.at("/errors/0/extensions/code").asText()).isEqualTo("internal_error"));
    }

    /** Ordered statements check a foreign key after each write, where one statement checked it after all of them. */
    @Test
    void aChildWrittenBeforeItsParent_isRefused_andTheOtherOrderIsSaved() {
        String parent = "p: createPublicParents(input: {id: 1}) { id }";
        String child = "c: createPublicChildren(input: {id: 1, parent_id: 1}) { id }";

        assertThat(error(child + " " + parent)).contains("foreign_key_violation");
        assertThat(count("parents")).isZero();
        ok(parent + " " + child);
        assertThat(count("children")).isEqualTo(1);
    }

    // ---- Collection writes while others write ----

    private static String take(String type, String filter, int buyer) {
        return "w: update" + type + "Collection(filter: {" + filter + "status: {eq: \"free\"}},"
                + " set: {status: \"sold\", holder: \"" + buyer + "\"}, atMost: 1) { holder }";
    }

    @Test
    void twoHundredWritersOnOneRow_allCount() throws Exception {
        List<JsonNode> answers = together(200, i ->
                "w: updatePublicHatsCollection(filter: {id: {eq: 1}}, set: {title: \"t" + i + "\"}) { id }");

        assertThat(answeredWithRows(answers)).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"seats:PublicSeats:id", "desks:PublicDesks:floor,num", "tickets:PublicTickets:region,id",
            "stools:PublicStools:num", "benches:PublicBenches:region,num"})
    void fourHundredBuyersForAHundredPlaces_sellExactlyAHundred(String kind) throws Exception {
        String[] of = kind.split(":");
        String second = of[0].equals("seats") || of[0].equals("stools") ? "" : "1 + g % 2, ";
        String columns = switch (of[0]) {
            case "seats" -> "id";
            case "desks" -> "floor, num";
            case "tickets" -> "region, id";
            case "stools" -> "num";
            default -> "region, num";
        };
        jdbc.execute("INSERT INTO " + of[0] + " (" + columns + ") SELECT " + second + "g FROM generate_series(1, 100) g");

        List<JsonNode> answers = together(400, i -> take(of[1], "", i));

        assertThat(answeredWithRows(answers)).isEqualTo(100);
        assertThat(count(of[0] + " WHERE status = 'sold'")).isEqualTo(100);
        assertThat(count("(SELECT DISTINCT holder FROM " + of[0] + ") h")).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tickets:PublicTickets:id", "benches:PublicBenches:num"})
    void atMostOne_changesOneRow_ofAPartitionedTable(String kind) {
        String[] of = kind.split(":");
        jdbc.execute("INSERT INTO " + of[0] + " (" + of[2] + ", region) VALUES (1, 1), (2, 2)");

        ok(take(of[1], "", 7));
        assertThat(count(of[0] + " WHERE status = 'sold'")).isEqualTo(1);

        ok("w: deleteFrom" + of[1] + "Collection(filter: {" + of[2] + ": {gt: 0}}) { status }");
        assertThat(count(of[0])).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"seats:PublicSeats:id", "stools:PublicStools:num"})
    void aRowAnotherSessionIsChanging_isWaitedFor_andItsConditionReadAgain(String kind) throws Exception {
        String[] of = kind.split(":");
        jdbc.execute("INSERT INTO " + of[0] + " (" + of[2] + ") VALUES (1)");

        assertThat(whileChanging(of[0], "holder = 'x'", take(of[1], "", 1)).at("/data/w")).hasSize(1);
        jdbc.execute("UPDATE " + of[0] + " SET status = 'free'");
        assertThat(whileChanging(of[0], "status = 'held'", take(of[1], "", 2)).at("/data/w")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"seats:PublicSeats:id", "stools:PublicStools:num"})
    void aDeleteWaitsForTheRow_andLeavesItWhenItNoLongerMatches(String kind) throws Exception {
        String[] of = kind.split(":");
        jdbc.execute("INSERT INTO " + of[0] + " (" + of[2] + ") VALUES (1)");
        String delete = "w: deleteFrom" + of[1] + "Collection(filter: {status: {eq: \"free\"}}) { status }";

        assertThat(whileChanging(of[0], "status = 'held'", delete).at("/data/w")).isEmpty();
        jdbc.execute("UPDATE " + of[0] + " SET status = 'free'");
        assertThat(whileChanging(of[0], "holder = 'x'", delete).at("/data/w")).hasSize(1);
        assertThat(count(of[0])).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ledger:PublicLedger", "guarded:PublicGuarded"})
    void aDeleteTheLoginCannotLockFor_stillDeletes(String kind) {
        String[] of = kind.split(":");
        jdbc.execute("INSERT INTO " + of[0] + " (id) VALUES (1), (2)");

        JsonNode data = ok("w: deleteFrom" + of[1] + "Collection(filter: {id: {eq: 1}}) { id }");

        assertThat(data.get("w")).hasSize(1);
        assertThat(count(of[0])).isEqualTo(1);
    }

    @Test
    void aCollectionWriteOnAView_answersAsBefore_andChangesNothing() {
        jdbc.execute("INSERT INTO seats (id) VALUES (1)");

        post("mutation { " + take("PublicSeatView", "", 1) + " }");

        assertThat(count("seats WHERE status = 'free'")).isEqualTo(1);
    }

    private Connection lockHat(int id) throws SQLException {
        Connection holder = postgres.createConnection("");
        holder.setAutoCommit(false);
        try (Statement lock = holder.createStatement()) {
            lock.execute("UPDATE hats SET stock = stock WHERE id = " + id);
        }
        return holder;
    }

    private void awaitLockWaiter() {
        await().until(() -> count("pg_stat_activity WHERE usename = 'engine' AND wait_event_type = 'Lock'") > 0);
    }

    /** The answer to {@code mutation}, sent while another session holds an uncommitted change of the table. */
    private JsonNode whileChanging(String table, String set, String mutation) throws Exception {
        try (Connection holder = postgres.createConnection("")) {
            holder.setAutoCommit(false);
            try (Statement change = holder.createStatement()) {
                change.execute("UPDATE " + table + " SET " + set);
            }
            CompletableFuture<JsonNode> answer = CompletableFuture.supplyAsync(() -> post("mutation { " + mutation + " }"));
            await().until(() -> answer.isDone()
                    || count("pg_stat_activity WHERE usename = 'engine' AND wait_event_type = 'Lock'") > 0);
            holder.commit();
            return answer.get();
        }
    }
}
