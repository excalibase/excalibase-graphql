package io.github.excalibase;

import io.github.excalibase.support.CuttableProxy;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code Prefer} header of a REST write on a real SQL database: a trial ({@code tx=rollback}) or capped
 * ({@code max-affected}) write keeps nothing, however the preference is written and on whichever line it comes.
 */
abstract class PreferTrialContract extends EngineIntegrationTest {

    private static final String PATH = "/test-proj/api/v1/prefer_trial";
    private static final String PREFER = "Prefer";
    private static final String TRIAL = "tx=rollback";
    private static final List<String> UNTOUCHED = List.of("1:1", "2:2");

    private CuttableProxy proxy;

    abstract JdbcDatabaseContainer<?> database();

    abstract String databaseType();

    /** The engine's JDBC URL through the proxy, readable on the wire. */
    abstract String urlThrough(int port);

    @Override
    public Map<String, String> getProperties() {
        database().start();
        sql("create table prefer_trial (id integer primary key, qty integer not null)");
        proxy = new CuttableProxy(database().getHost(), database().getFirstMappedPort());
        Map<String, String> properties = EngineProperties.singleDatabase(database(), databaseType(), "test-proj");
        properties.put("spring.datasource.url", urlThrough(proxy.port()));
        properties.put("spring.datasource.driver-class-name", database().getDriverClassName());
        return properties;
    }

    @AfterAll
    void closeProxy() {
        proxy.close();
    }

    record Write(String method, String query, String body, String more) {
    }

    private static final Write INSERT = new Write("POST", "", "{\"id\":3,\"qty\":3}", null);
    private static final Write PATCH = new Write("PATCH", "?id=gte.0", "{\"qty\":9}", null);
    private static final List<Write> WRITES = List.of(
            INSERT,
            new Write("POST", "", "[{\"id\":4,\"qty\":4},{\"id\":5,\"qty\":5}]", null),
            new Write("POST", "", "{\"id\":1,\"qty\":9}", "resolution=merge-duplicates"),
            PATCH,
            new Write("PUT", "?id=gte.0", "{\"qty\":9}", null),
            new Write("DELETE", "?id=gte.0", null, null));

    private static List<String> lines(String... lines) {
        return List.of(lines);
    }

    /** Every way of asking for a trial that the engine carries out. */
    private static List<List<String>> trials() {
        List<String> hundred = new ArrayList<>(IntStream.range(0, 99).mapToObj(i -> "x" + i + "=1").toList());
        hundred.add(TRIAL);
        return List.of(
                lines(TRIAL),
                lines("return=representation, " + TRIAL),
                lines(TRIAL + ",return=representation"),
                lines("return=representation", TRIAL),
                lines("count=exact", "return=representation", TRIAL),
                lines(TRIAL, "return=representation"),
                lines("Tx=rollback"),
                lines("TX=rollback"),
                lines("tx = rollback"),
                lines("tx\t=\trollback"),
                lines("tx=\"rollback\""),
                lines("  " + TRIAL + "  "),
                lines(TRIAL + "; foo=bar"),
                lines(", ," + TRIAL + ","),
                lines("foo=\"a,b\", " + TRIAL),
                lines("tx=commit, " + TRIAL),
                lines("tx=commit", TRIAL),
                lines(TRIAL, "tx=commit"),
                lines("handling=lenient", TRIAL),
                lines("a=b=\"x, " + TRIAL),
                hundred);
    }

    /** Spellings nothing can be made of: refused, never written. */
    private static List<List<String>> unreadable() {
        return List.of(
                lines("tx=Rollback"),
                lines("tx=ROLLBACK"),
                lines("tx=rollbac"),
                lines("tx=rollbackx"),
                lines("tx="),
                lines("tx"),
                lines("tx=\"\""),
                lines("tx='rollback'"),
                lines("\"tx=rollback\""),
                lines("return=representation", "tx=banana"),
                lines("return=representation; " + TRIAL),
                lines("tx=\"rollback"),
                lines("foo=\"x, " + TRIAL),
                lines("return=representation; max-affected=0"),
                lines("return=representation " + TRIAL),
                lines("return=\"representation\" " + TRIAL),
                lines("return=\"representation\" max-affected=1"),
                lines("max-affected="),
                lines("max-affected"));
    }

    private HttpAnswer send(Write write, List<String> prefer) {
        List<String> headers = new ArrayList<>(List.of("Content-Type", "application/json"));
        prefer.forEach(line -> headers.addAll(List.of(PREFER, line)));
        if (write.more() != null) {
            headers.addAll(List.of(PREFER, write.more()));
        }
        return http.send(write.method(), PATH + write.query(), write.body(), headers.toArray(String[]::new));
    }

    private void sql(String statement) {
        try (Connection connection = connect(); Statement run = connection.createStatement()) {
            run.execute(statement);
        } catch (SQLException e) {
            throw new IllegalStateException(statement, e);
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(database().getJdbcUrl(), database().getUsername(), database().getPassword());
    }

    private void reset() {
        sql("delete from prefer_trial");
        sql("insert into prefer_trial values (1, 1), (2, 2)");
    }

    private List<String> stored() {
        try (Connection connection = connect(); Statement run = connection.createStatement();
             var rows = run.executeQuery("select id, qty from prefer_trial order by id")) {
            List<String> all = new ArrayList<>();
            while (rows.next()) {
                all.add(rows.getInt(1) + ":" + rows.getInt(2));
            }
            return all;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private String describe(Write write, List<String> prefer) {
        String shown = prefer.size() > 5 ? prefer.size() + " lines, last " + prefer.getLast() : String.join(" | ", prefer);
        return databaseType() + " " + write.method() + (write.more() == null ? "" : " upsert")
                + (write.body() != null && write.body().startsWith("[") ? " bulk" : "")
                + " [" + shown.replace("\t", "\\t") + "]";
    }

    /** Sends the write on a fresh table and says whether it kept anything. */
    private HttpAnswer keepsNothing(SoftAssertions softly, Write write, List<String> prefer) {
        reset();
        HttpAnswer answer = send(write, prefer);
        List<String> after = stored();
        if (!after.equals(UNTOUCHED)) {
            System.out.println("SAVED " + describe(write, prefer) + " -> " + answer.status() + " " + after);
        }
        softly.assertThat(after).as(describe(write, prefer) + " saved").isEqualTo(UNTOUCHED);
        return answer;
    }

    @Test
    void aTrialWriteKeepsNothingHoweverItIsAskedFor() {
        SoftAssertions softly = new SoftAssertions();
        for (Write write : WRITES) {
            for (List<String> prefer : trials()) {
                HttpAnswer answer = keepsNothing(softly, write, prefer);
                softly.assertThat(answer.status()).as(describe(write, prefer))
                        .isEqualTo(write.method().equals("POST") ? 201 : 200);
                softly.assertThat(String.valueOf(answer.header("Preference-Applied"))).as(describe(write, prefer))
                        .contains(TRIAL);
            }
        }
        softly.assertAll();
    }

    @Test
    void aPreferenceThatCannotBeReadRefusesTheWriteBeforeAnythingIsWritten() {
        SoftAssertions softly = new SoftAssertions();
        for (Write write : WRITES) {
            for (List<String> prefer : unreadable()) {
                HttpAnswer answer = keepsNothing(softly, write, prefer);
                softly.assertThat(answer.status()).as(describe(write, prefer)).isEqualTo(400);
                softly.assertThat(answer.body()).as(describe(write, prefer)).contains("\"code\":\"bad_request\"", "Prefer");
            }
        }
        softly.assertAll();
    }

    @Test
    void aCappedWriteKeepsNothingWhicheverLineTheCapIsOn() {
        List<List<String>> caps = List.of(
                lines("max-affected=1"),
                lines("return=representation", "max-affected=1"),
                lines("return=minimal", "count=exact", "Max-Affected = 1"),
                lines("max-affected=\"1\""),
                lines("max-affected=5, max-affected=1"),
                lines("max-affected=1", "max-affected=5"),
                lines("max-affected=abc"),
                lines("return=representation", "max-affected=-1"),
                lines("max-affected=99999999999"),
                lines("max-affected=1, " + TRIAL));
        SoftAssertions softly = new SoftAssertions();
        for (Write write : List.of(PATCH, new Write("PUT", "?id=gte.0", "{\"qty\":9}", null),
                new Write("DELETE", "?id=gte.0", null, null))) {
            for (List<String> prefer : caps) {
                HttpAnswer answer = keepsNothing(softly, write, prefer);
                softly.assertThat(answer.status()).as(describe(write, prefer)).isEqualTo(400);
            }
        }
        softly.assertAll();
    }

    @Test
    void aWriteThatAsksForNoTrialIsSavedAsBefore() {
        for (List<String> prefer : List.of(lines(), lines("tx=commit"), lines("return=representation", "Tx = commit"),
                lines("tx=commit", "tx=commit"), lines("max-affected=2"),
                lines("handling=strict", "foo=bar"), lines("note=\"" + TRIAL + "\""))) {
            reset();
            HttpAnswer answer = send(PATCH, prefer);

            assertThat(answer.status()).as(prefer.toString()).isEqualTo(200);
            assertThat(stored()).as(prefer.toString()).containsExactly("1:9", "2:9");
        }
    }

    @Test
    void theOtherPreferencesAreReadFromEveryLineAndTheFirstOfARepeatedOneCounts() {
        reset();
        HttpAnswer rows = send(PATCH, lines("handling=lenient", "return=representation"));
        assertThat(rows.body()).contains("\"qty\":9");
        assertThat(String.valueOf(rows.header("Preference-Applied"))).contains("return=representation");

        assertThat(send(PATCH, lines("return=minimal", "return=representation")).body()).doesNotContain("qty");

        HttpAnswer counted = http.get(PATH, PREFER, "handling=lenient", PREFER, "Count=exact");
        assertThat(counted.header("Preference-Applied")).isEqualTo("count=exact");
        assertThat(counted.body()).contains("\"total\":2");

        HttpAnswer read = http.get(PATH, PREFER, "tx=banana");
        assertThat(read.status()).as("a read writes nothing, so it is answered").isEqualTo(200);

        HttpAnswer both = send(INSERT, lines("resolution=merge-duplicates", "resolution=ignore-duplicates"));
        assertThat(both.status()).isEqualTo(400);
    }

    @Test
    void theSameTrialTwentyTimesAtOnceKeepsNothing() {
        reset();
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<CompletableFuture<Integer>> sent = IntStream.range(0, 20).mapToObj(i -> CompletableFuture.supplyAsync(
                    () -> send(PATCH, lines("return=minimal", TRIAL)).status(), pool)).toList();
            assertThat(sent.stream().map(CompletableFuture::join)).containsOnly(200);
        }
        assertThat(stored()).isEqualTo(UNTOUCHED);
    }

    @Test
    void aTrialWhoseRollbackIsCutOffAnswersAnErrorAndKeepsNothing() {
        SoftAssertions softly = new SoftAssertions();
        for (Write write : WRITES) {
            reset();
            int cuts = proxy.cuts();
            proxy.cutAtRollback(true);
            HttpAnswer answer;
            try {
                answer = send(write, lines("return=representation", TRIAL));
            } finally {
                proxy.cutAtRollback(false);
            }
            softly.assertThat(proxy.cuts()).as("the rollback was cut").isGreaterThan(cuts);
            softly.assertThat(answer.status()).as(describe(write, lines(TRIAL)) + " " + answer.body()).isEqualTo(503);
            softly.assertThat(answer.header("Preference-Applied")).isNull();
            softly.assertThat(stored()).isEqualTo(UNTOUCHED);
        }
        softly.assertAll();
    }

    @Test
    void aTrialWithTheDatabaseDownAnswersAnErrorAndKeepsNothing() {
        reset();
        proxy.down(true);
        try {
            for (Write write : WRITES) {
                assertThat(send(write, lines("return=representation", TRIAL)).status()).as(write.method()).isEqualTo(503);
            }
        } finally {
            proxy.down(false);
        }
        assertThat(stored()).isEqualTo(UNTOUCHED);
    }
}
