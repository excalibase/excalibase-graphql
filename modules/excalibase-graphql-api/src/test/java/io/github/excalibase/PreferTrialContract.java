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
import java.util.LinkedHashMap;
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

    /** The table's name in GraphQL types and mutations, schema first. */
    abstract String graphqlName();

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

    // ---- a cap on an insert ----

    private static String rows(int from, int count) {
        return IntStream.range(from, from + count).mapToObj(id -> "{\"id\":" + id + ",\"qty\":" + id + "}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    @Test
    void aCapOnAnInsertIsKept() {
        Write many = new Write("POST", "", rows(3, 2), null);
        Write three = new Write("POST", "", rows(3, 3), null);
        Write merge = new Write("POST", "", "[{\"id\":1,\"qty\":7},{\"id\":3,\"qty\":3}]", "resolution=merge-duplicates");
        Write ignore = new Write("POST", "", "[{\"id\":1,\"qty\":7},{\"id\":3,\"qty\":3}]", "resolution=ignore-duplicates");
        Write thousand = new Write("POST", "", rows(3, 1000), null);
        SoftAssertions softly = new SoftAssertions();
        List<Object[]> asked = List.of(
                new Object[] {many, lines("max-affected=1")},
                new Object[] {many, lines("return=representation", "max-affected=1")},
                new Object[] {many, lines("return=representation, max-affected=1")},
                new Object[] {many, lines("max-affected=5", "Max-Affected = 1")},
                new Object[] {three, lines("max-affected=2")},
                new Object[] {merge, lines("max-affected=1")},
                new Object[] {merge, lines("return=representation", "max-affected=1")},
                new Object[] {ignore, lines("max-affected=1")},
                new Object[] {INSERT, lines("max-affected=0")},
                new Object[] {INSERT, lines("max-affected=abc")},
                new Object[] {INSERT, lines("max-affected=-1")},
                new Object[] {many, lines("max-affected=1", TRIAL)},
                new Object[] {thousand, lines("max-affected=999")});
        for (Object[] one : asked) {
            Write write = (Write) one[0];
            @SuppressWarnings("unchecked")
            List<String> prefer = (List<String>) one[1];
            HttpAnswer answer = keepsNothing(softly, write, prefer);
            softly.assertThat(answer.status()).as(describe(write, prefer) + " " + answer.body()).isEqualTo(400);
            softly.assertThat(answer.body()).as(describe(write, prefer)).contains("max-affected");
        }
        softly.assertAll();
    }

    @Test
    void anInsertWithinItsCapIsSaved() {
        reset();
        HttpAnswer many = send(new Write("POST", "", rows(3, 2), null), lines("max-affected=2"));
        assertThat(many.status()).as(many.body()).isEqualTo(201);
        assertThat(stored()).containsExactly("1:1", "2:2", "3:3", "4:4");

        reset();
        HttpAnswer one = send(INSERT, lines("return=representation", "max-affected=1"));
        assertThat(one.status()).as(one.body()).isEqualTo(201);
        assertThat(one.body()).contains("\"qty\":3");
        assertThat(stored()).containsExactly("1:1", "2:2", "3:3");

        reset();
        HttpAnswer merged = send(new Write("POST", "", "[{\"id\":1,\"qty\":7},{\"id\":3,\"qty\":3}]",
                "resolution=merge-duplicates"), lines("max-affected=2"));
        assertThat(merged.status()).as(merged.body()).isEqualTo(201);
        assertThat(stored()).containsExactly("1:7", "2:2", "3:3");

        reset();
        HttpAnswer tried = send(new Write("POST", "", rows(3, 2), null), lines("max-affected=2", TRIAL));
        assertThat(tried.status()).as(tried.body()).isEqualTo(201);
        assertThat(stored()).isEqualTo(UNTOUCHED);
    }

    @Test
    void theSameCappedInsertTwentyTimesAtOnceKeepsNothing() {
        reset();
        Write many = new Write("POST", "", rows(3, 2), null);
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<CompletableFuture<Integer>> sent = IntStream.range(0, 20).mapToObj(i -> CompletableFuture.supplyAsync(
                    () -> send(many, lines("max-affected=1")).status(), pool)).toList();
            assertThat(sent.stream().map(CompletableFuture::join)).containsOnly(400);
        }
        assertThat(stored()).isEqualTo(UNTOUCHED);
    }

    // ---- GraphQL: a mutation cannot be held back, so it is refused ----

    private static final String GRAPHQL = "/test-proj/graphql";

    private String query() {
        return Character.toLowerCase(graphqlName().charAt(0)) + graphqlName().substring(1);
    }

    /** Mutations of every shape, each named by what it does. */
    private Map<String, String> mutations() {
        String name = graphqlName();
        Map<String, String> all = new LinkedHashMap<>();
        all.put("create", "mutation { create" + name + "(input: { id: 3, qty: 3 }) { id } }");
        all.put("createMany", "mutation { createMany" + name + "(inputs: [{ id: 4, qty: 4 }, { id: 5, qty: 5 }]) { id } }");
        all.put("update", "mutation { update" + name + "(where: { id: { gte: 0 } }, input: { qty: 9 }) { id } }");
        all.put("delete", "mutation { delete" + name + "(where: { id: { gte: 0 } }) { id } }");
        all.put("several", "mutation { a: create" + name + "(input: { id: 3, qty: 3 }) { id } "
                + "b: update" + name + "(where: { id: { eq: 1 } }, input: { qty: 9 }) { id } }");
        all.put("named beside a query", "query Q { " + query() + " { id } } "
                + "mutation M { delete" + name + "(where: { id: { gte: 0 } }) { id } }");
        all.put("beside introspection", "mutation { __typename delete" + name + "(where: { id: { gte: 0 } }) { id } }");
        return all;
    }

    private HttpAnswer graphql(String document, List<String> prefer) {
        List<String> headers = new ArrayList<>();
        prefer.forEach(line -> headers.addAll(List.of(PREFER, line)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", document);
        if (document.startsWith("query Q")) {
            body.put("operationName", "M");
        }
        return http.postJson(GRAPHQL, body, headers.toArray(String[]::new));
    }

    @Test
    void aMutationThatAsksForATrialIsRefused() {
        List<List<String>> holding = new ArrayList<>(trials());
        holding.addAll(unreadable());
        holding.addAll(List.of(lines("max-affected=1"), lines("max-affected=100"), lines("return=representation", "max-affected=0"),
                lines("max-affected=abc")));
        SoftAssertions softly = new SoftAssertions();
        for (Map.Entry<String, String> mutation : mutations().entrySet()) {
            for (List<String> prefer : holding) {
                reset();
                HttpAnswer answer = graphql(mutation.getValue(), prefer);
                String asked = databaseType() + " GraphQL " + mutation.getKey() + " [" + (prefer.size() > 5
                        ? prefer.size() + " lines" : String.join(" | ", prefer).replace("\t", "\\t")) + "]";
                List<String> after = stored();
                softly.assertThat(after).as(asked + " saved").isEqualTo(UNTOUCHED);
                softly.assertThat(answer.status()).as(asked + " " + answer.body()).isEqualTo(400);
                softly.assertThat(answer.body()).as(asked).contains("Prefer", "GraphQL mutation", "nothing was run");
            }
        }
        softly.assertAll();
    }

    @Test
    void aQueryChosenBesideAMutationIsAnsweredAndNothingIsSaved() {
        String document = "query Q { " + query() + "(orderBy: { id: ASC }) { id qty } } "
                + "mutation M { delete" + graphqlName() + "(where: { id: { gte: 0 } }) { id } }";
        for (List<String> prefer : List.of(lines(TRIAL), lines("return=representation", TRIAL), lines("max-affected=1"))) {
            reset();
            HttpAnswer answer = http.postJson(GRAPHQL, Map.of("query", document, "operationName", "Q"),
                    prefer.stream().flatMap(line -> java.util.stream.Stream.of(PREFER, line)).toArray(String[]::new));
            assertThat(answer.status()).as(prefer + " " + answer.body()).isEqualTo(200);
            assertThat(answer.body()).as(prefer.toString()).contains("\"qty\":1", "\"qty\":2").doesNotContain("errors");
            assertThat(stored()).as(prefer.toString()).isEqualTo(UNTOUCHED);
        }
    }

    @Test
    void aQueryWithTheHeaderIsAnswered() {
        reset();
        for (List<String> prefer : List.of(lines(TRIAL), lines("max-affected=1"), lines("tx=banana"),
                lines("return=representation", TRIAL, "max-affected=0"))) {
            HttpAnswer answer = http.postJson(GRAPHQL, Map.of("query", "{ " + query() + "(orderBy: { id: ASC }) { id qty } }"),
                    prefer.stream().flatMap(line -> java.util.stream.Stream.of(PREFER, line)).toArray(String[]::new));
            assertThat(answer.status()).as(prefer + " " + answer.body()).isEqualTo(200);
            assertThat(answer.body()).as(prefer.toString()).contains("\"qty\":1", "\"qty\":2").doesNotContain("errors");
        }
        assertThat(stored()).isEqualTo(UNTOUCHED);
    }

    @Test
    void aMutationThatAsksForNoTrialIsSavedAsBefore() {
        for (List<String> prefer : List.of(lines(), lines("tx=commit"), lines("return=representation", "count=exact"),
                lines("handling=strict", "foo=bar"), lines("note=\"" + TRIAL + "\""))) {
            reset();
            HttpAnswer answer = graphql(mutations().get("update"), prefer);
            assertThat(answer.status()).as(prefer + " " + answer.body()).isEqualTo(200);
            assertThat(answer.body()).doesNotContain("errors");
            assertThat(stored()).as(prefer.toString()).containsExactly("1:9", "2:9");
        }
    }
}
