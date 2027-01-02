package io.github.excalibase;

import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Updates and deletes on postgres_fdw tables never reach a row outside their condition. */
class ForeignTableWriteIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-fdw-write";
    private static final String UNTOUCHED = "1aold 2bold 3cold";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-foreign-writes.sql").withCommand("postgres", "-c", "max_connections=200");

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        Map<String, String> properties = EngineProperties.postgres(postgres, PROJECT);
        properties.put("app.schemas", "near");
        properties.put("app.cache.schema-poll-seconds", "0");
        return properties;
    }

    /** Emptied and filled anew, so the rows of the partitions stand at the same places again. */
    @BeforeEach
    void sameRowsAtTheSamePlaces() {
        for (String table : List.of("far.ev", "far.plain", "near.parent_here", "near.kept")) {
            database().execute("TRUNCATE " + table);
        }
        for (String table : List.of("far.ev", "far.plain", "near.kept")) {
            database().execute("INSERT INTO " + table + " (id, region, note) VALUES (1,'a','old'),(2,'b','old'),(3,'c','old')");
        }
        database().execute("INSERT INTO near.parent_here (id, region, note) VALUES (9,'x','old')");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ev", "parent"})
    void noRowOutsideTheFilterOverRest(String table) {
        for (String words : List.of(table + "?id=eq.1&note=fts.old", table + "?id=eq.1&kind=eq.open")) {
        assertRefused(rest("PATCH", words, "{\"note\":\"NEW\"}", "return=representation"));
        assertRefused(rest("PATCH", words, "{\"note\":\"NEW\"}", "return=minimal"));
        assertRefused(rest("PATCH", words, "{\"note\":\"NEW\"}", "return=representation, max-affected=1"));
        assertRefused(rest("DELETE", words, null, "return=minimal"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NearEv", "NearParent"})
    void noRowOutsideTheFilterOverGraphql(String type) {
        assertRefused(graphql("mutation { update" + type + "Collection(filter: {id: {eq: 1}}, set: {note: \"NEW\"}, atMost: 1) { id } }"));
        assertRefused(graphql("mutation { deleteFrom" + type + "Collection(filter: {id: {eq: 1}}, atMost: 1) { id } }"));
        assertRefused(graphql("mutation { update" + type + "(where: {id: {eq: 1}, kind: {eq: open}}, input: {note: \"NEW\"}) { id } }"));
        assertRefused(graphql("mutation { delete" + type + "(where: {id: {eq: 1}, kind: {eq: open}}) { id } }"));
    }

    @Test
    void aViewThatCannotTellRowsApartIsRefused() {
        assertRefused(rest("PATCH", "seen?id=eq.1&note=fts.old", "{\"note\":\"NEW\"}", "return=minimal"));
        assertRefused(rest("DELETE", "seen?id=eq.1&note=fts.old", null, "return=minimal"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ev", "parent", "seen", "plain"})
    void aPlainFilterStillWrites(String table) {
        String far = "plain".equals(table) ? "far.plain" : "far.ev";
        for (int i = 0; i < 15; i++) {
            String note = "WHERE ctid = $1\\n it's " + i;
            HttpAnswer changed = rest("PATCH", table + "?id=eq.1", "{\"note\":\"" + note + "\"}", "return=minimal");
            assertThat(changed.status()).as(changed.body()).isLessThan(300);
            assertThat(rows(far)).as(changed.body()).isEqualTo("1aWHERE ctid = $1\n it's " + i + " 2bold 3cold");
        }
        assertThat(rest("DELETE", table + "?id=eq.1", null, "return=minimal").status()).isLessThan(300);
        assertThat(rows(far)).isEqualTo("2bold 3cold");
    }

    @Test
    void aTableThatIsOnePlainTableThereTakesEveryWrite() {
        assertDone(graphql("mutation { updateNearPlainCollection(filter: {id: {eq: 1}}, set: {note: \"C\"}, atMost: 1) { id } }"));
        assertThat(rows("far.plain")).isEqualTo("1aC 2bold 3cold");
        assertThat(rest("PATCH", "plain?note=fts.old", "{\"note\":\"F\"}", "return=minimal").status()).isLessThan(300);
        assertThat(rows("far.plain")).isEqualTo("1aC 2bF 3cF");
        assertDone(graphql("mutation { updateNearPlain(where: {id: {eq: 1}, kind: {eq: open}}, input: {note: \"G\"}) { id } }"));
        assertDone(graphql("mutation { deleteFromNearPlainCollection(filter: {id: {eq: 2}}, atMost: 1) { id } }"));
        assertThat(rest("DELETE", "plain?id=eq.3&note=fts.f", null, "return=minimal").status()).isLessThan(300);
        assertThat(rows("far.plain")).isEqualTo("1aG");
    }

    /** A view shows no place, so the table behind it is asked whether any place is held twice. */
    @Test
    void aViewOverOnePlainTableTakesEveryWrite() {
        for (String view : List.of("seen_plain", "seen_twice")) {
            sameRowsAtTheSamePlaces();
            assertThat(rest("PATCH", view + "?id=eq.1&note=fts.old", "{\"note\":\"F\"}", "return=minimal").status()).isLessThan(300);
            assertThat(rows("far.plain")).isEqualTo("1aF 2bold 3cold");
            assertThat(rest("DELETE", view + "?id=eq.2&note=fts.old", null, "return=representation").status()).isLessThan(300);
            assertThat(rows("far.plain")).isEqualTo("1aF 3cold");
        }
        assertDone(graphql("mutation { updateNearSeenPlain(where: {id: {eq: 3}, kind: {eq: open}}, input: {note: \"G\"}) { id } }"));
        assertThat(rows("far.plain")).isEqualTo("1aF 3cG");
    }

    /** With a mapping of another login the look and the write could see the other server at two moments. */
    @Test
    void aViewIsRefusedWhenTheLookAndTheWriteMayUseTwoConnections() {
        database().execute("CREATE USER MAPPING FOR PUBLIC SERVER far_server OPTIONS (user 'test', password 'test')");
        try {
            HttpAnswer answer = rest("PATCH", "seen_plain?id=eq.1&note=fts.old", "{\"note\":\"F\"}", "return=minimal");
            assertThat(answer.status()).as(answer.body()).isEqualTo(400);
            assertThat(rows("far.plain")).isEqualTo(UNTOUCHED);
        } finally {
            database().execute("DROP USER MAPPING FOR PUBLIC SERVER far_server");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ev", "Plain", "SeenPlain"})
    void aPlainFilterStillWritesOverGraphql(String type) {
        for (int i = 0; i < 8; i++) {
            assertDone(graphql("mutation { updateNear" + type + "(where: {id: {eq: 1}}, input: {note: \"N" + i + "\"}) { id } }"));
            assertThat(rows("Ev".equals(type) ? "far.ev" : "far.plain")).isEqualTo("1aN" + i + " 2bold 3cold");
        }
    }

    @Test
    void severalWritesInOneMutationAreJudgedOneByOneAndKeptOrRefusedTogether() {
        assertDone(graphql("mutation { a: updateNearEv(where: {id: {eq: 1}}, input: {note: \"A\"}) { id } "
                + "b: updateNearPlainCollection(filter: {id: {eq: 1}}, set: {note: \"B\"}, atMost: 1) { id } }"));
        assertThat(rows("far.ev") + "|" + rows("far.plain")).isEqualTo("1aA 2bold 3cold|1aB 2bold 3cold");
        sameRowsAtTheSamePlaces();
        assertRefused(graphql("mutation { b: updateNearKept(where: {id: {eq: 1}}, input: {note: \"B\"}) { id } "
                + "a: updateNearEvCollection(filter: {id: {eq: 1}}, set: {note: \"A\"}, atMost: 1) { id } }"));
        assertThat(rows("near.kept")).isEqualTo(UNTOUCHED);
    }

    @Test
    void theOtherServerAwayIsAnErrorAndSoonOver() {
        long start = System.nanoTime();
        assertThat(rest("PATCH", "away?id=eq.1", "{\"note\":\"NEW\"}", "return=minimal").status()).isGreaterThanOrEqualTo(400);
        assertThat(graphql("mutation { updateNearAwayCollection(filter: {id: {eq: 1}}, set: {note: \"N\"}, atMost: 1) { id } }").body())
                .contains("errors");
        assertThat((System.nanoTime() - start) / 1_000_000_000L).isLessThan(20);
        assertThat(rest("PATCH", "kept?id=eq.1", "{\"note\":\"still\"}", "return=minimal").status()).isLessThan(300);
    }

    @Test
    void aTableWithAKeyAndAForeignChildIsHeldToTheFilter() {
        assertRefused(graphql("mutation { updateNearKeyedCollection(filter: {id: {eq: 1}}, set: {note: \"NEW\"}, atMost: 1) { id } }"));
        assertRefused(rest("DELETE", "keyed?id=eq.1&kind=eq.open", null, "return=minimal"));
    }

    @Test
    void theOtherServerSlowEndsAtTheStatementLimitAndChangesNothing() throws Exception {
        try (var holder = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("LOCK TABLE far.plain IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();
            HttpAnswer answer = rest("PATCH", "plain?id=eq.1&kind=eq.open", "{\"note\":\"NEW\"}", "return=minimal");
            System.out.println("SLOW " + answer.status() + " " + answer.body() + " after s " + (System.nanoTime() - start) / 1_000_000_000L);
            assertThat(answer.status()).isGreaterThanOrEqualTo(400);
            holder.rollback();
        }
        assertThat(rows("far.plain")).isEqualTo(UNTOUCHED);
    }

    @Test
    void twentyAtOnceNeverTouchAnotherRow() throws Exception {
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<Callable<Integer>> calls = java.util.stream.IntStream.range(0, 20).mapToObj(i -> (Callable<Integer>) () ->
                    rest("PATCH", "ev?id=eq.1" + (i % 2 == 0 ? "&note=fts.old" : ""), "{\"note\":\"N" + i + "\"}", "return=minimal").status()).toList();
            for (Future<Integer> call : pool.invokeAll(calls)) {
                call.get();
            }
        }
        assertThat(rows("far.ev")).matches("1aN\\d+ 2bold 3cold");
    }

    /** The schema is not read again in this test: each write is judged by what the database holds at that moment. */
    @Test
    void aForeignPartitionAttachedLaterIsJudgedAtOnce() {
        assertDone(graphql("mutation { updateNearLater(where: {id: {eq: 5}}, input: {note: \"before\"}) { id } }"));
        database().execute("ALTER TABLE near.later ATTACH PARTITION near.later_far FOR VALUES IN ('a', 'b', 'c')");
        try {
            assertRefused(rest("PATCH", "later?id=eq.1&kind=eq.open", "{\"note\":\"NEW\"}", "return=minimal"));
            assertRefused(rest("DELETE", "later?id=eq.1&kind=eq.open", null, "return=representation"));
            assertRefused(graphql("mutation { updateNearLater(where: {id: {eq: 1}, kind: {eq: open}}, input: {note: \"NEW\"}) { id } }"));
            assertRefused(graphql("mutation { updateNearLaterCollection(filter: {id: {eq: 1}}, set: {note: \"NEW\"}, atMost: 1) { id } }"));
            assertRefused(graphql("mutation { deleteFromNearLaterCollection(filter: {id: {eq: 1}}, atMost: 1) { id } }"));
            assertThat(rest("PATCH", "later?id=eq.1", "{\"note\":\"N\"}", "return=minimal").status()).isLessThan(300);
            assertThat(rows("far.ev")).isEqualTo("1aN 2bold 3cold");
        } finally {
            database().execute("ALTER TABLE near.later DETACH PARTITION near.later_far");
        }
    }

    @Test
    void aTableOrViewThatTurnsForeignLaterIsJudgedAtOnce() {
        database().execute("ALTER FOREIGN TABLE near.kept_far INHERIT near.kept");
        try {
            assertRefused(rest("PATCH", "kept?id=eq.1&kind=eq.open", "{\"note\":\"NEW\"}", "return=minimal"));
            assertRefused(graphql("mutation { updateNearKeptCollection(filter: {id: {eq: 1}}, set: {note: \"NEW\"}, atMost: 1) { id } }"));
        } finally {
            database().execute("ALTER FOREIGN TABLE near.kept_far NO INHERIT near.kept");
        }
        database().execute("CREATE OR REPLACE VIEW near.turns AS SELECT id, region, note, kind FROM near.ev");
        try {
            assertRefused(rest("PATCH", "turns?id=eq.1&kind=eq.open", "{\"note\":\"NEW\"}", "return=minimal"));
        } finally {
            database().execute("CREATE OR REPLACE VIEW near.turns AS SELECT id, region, note, kind FROM near.kept");
        }
    }

    @Test
    void aTableKeptHereStillTakesEveryWriteBesideAForeignServer() {
        for (String table : List.of("kept", "turns")) {
            sameRowsAtTheSamePlaces();
            assertThat(rest("PATCH", table + "?id=eq.1&kind=eq.open", "{\"note\":\"K\"}", "return=minimal").status()).isLessThan(300);
            assertThat(rest("DELETE", table + "?id=eq.2&note=fts.old", null, "return=representation").status()).isLessThan(300);
            assertThat(rows("near.kept")).isEqualTo("1aK 3cold");
        }
        assertDone(graphql("mutation { updateNearKeptCollection(filter: {id: {eq: 3}}, set: {note: \"C\"}, atMost: 1) { id } }"));
        assertDone(graphql("mutation { updateNearLaterCollection(filter: {id: {eq: 3}}, set: {note: \"C\"}, atMost: 1) { id } }"));
        assertThat(rows("near.kept")).isEqualTo("1aK 3cC");
    }

    private void assertRefused(HttpAnswer answer) {
        assertThat(rows("far.ev")).as(answer.status() + " " + answer.body()).isEqualTo(UNTOUCHED);
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains("foreign table");
    }

    private static void assertDone(HttpAnswer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).doesNotContain("errors");
    }

    private HttpAnswer rest(String method, String path, String body, String prefer) {
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Accept-Profile", "near", "Content-Profile", "near", "Prefer", prefer, "Content-Type", "application/json");
    }

    private HttpAnswer graphql(String query) {
        return http.postJson("/" + PROJECT + "/graphql", Map.of("query", query));
    }

    private static String rows(String table) {
        String rows = database().queryForObject("SELECT string_agg(id || region || note, ' ' ORDER BY id) FROM " + table, String.class);
        return rows == null ? "" : rows;
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
