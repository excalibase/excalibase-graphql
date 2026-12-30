package io.github.excalibase.mongodb;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.mongodb.MongoCredential;
import com.mongodb.MongoException;
import com.mongodb.MongoSecurityException;
import com.mongodb.MongoSocketOpenException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** The engine against a fake runner: what a request becomes, and what a failure shows. */
class EngineErrorsTest {

    private static MongoQueryEngine engine(PipelineRunner runner) {
        Catalog catalog = Fixtures.catalog();
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, List.of()), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), runner, MongoCapabilities.STANDARD, new MongoQueryEngine.Limits(30, 100));
    }

    private static PipelineRunner recording(List<List<Document>> seen) {
        return new PipelineRunner() {
            @Override public List<Document> run(String collection, List<Document> pipeline) {
                seen.add(pipeline);
                return List.of();
            }
            @Override public void insertOne(String collection, Document document) {
                // reads only
            }
            @Override public void insertMany(String collection, List<Document> documents) {
                // reads only
            }
            @Override public long updateOne(String collection, Document filter, Document set) {
                return 0;
            }
            @Override public Optional<Document> deleteOne(String collection, Document filter) {
                return Optional.empty();
            }
            @Override public void close() {
                // nothing is held
            }
        };
    }

    @Test
    void aDriverFailureShowsNothingInternal() {
        PipelineRunner failing = new PipelineRunner() {
            @Override public List<Document> run(String collection, List<Document> pipeline) {
                throw new MongoException("connect to 10.1.2.3:27017 as admin failed");
            }
            @Override public void insertOne(String collection, Document document) {
                // reads only
            }
            @Override public void insertMany(String collection, List<Document> documents) {
                // reads only
            }
            @Override public long updateOne(String collection, Document filter, Document set) {
                return 0;
            }
            @Override public Optional<Document> deleteOne(String collection, Document filter) {
                return Optional.empty();
            }
            @Override public void close() {
                // nothing is held
            }
        };

        Map<String, Object> response = engine(failing).execute("{ orders { id } }", Map.of(), Fixtures.caller("u"));

        assertThat(response.toString()).contains("Internal server error").doesNotContain("10.1.2.3").doesNotContain("admin");
    }

    private static PipelineRunner throwing(RuntimeException failure) {
        return new PipelineRunner() {
            @Override public List<Document> run(String collection, List<Document> pipeline) {
                throw failure;
            }
            @Override public void insertOne(String collection, Document document) {
                throw failure;
            }
            @Override public void insertMany(String collection, List<Document> documents) {
                throw failure;
            }
            @Override public long updateOne(String collection, Document filter, Document set) {
                throw failure;
            }
            @Override public Optional<Document> deleteOne(String collection, Document filter) {
                throw failure;
            }
            @Override public void close() {
                // nothing is held
            }
        };
    }

    private static List<RuntimeException> unreachable() {
        return List.of(
                new MongoTimeoutException("Timed out while waiting for a server, cluster: gw.ns-b.svc:10260"),
                new MongoSocketOpenException("Exception opening socket", new ServerAddress("gw.ns-b.svc", 10260)),
                new MongoSecurityException(MongoCredential.createScramSha256Credential("engine_b", "db_b", "pw".toCharArray()),
                        "Exception authenticating engine_b"),
                new IllegalStateException("state should be: open"));
    }

    @Test
    void aDatabaseOutOfReach_isTheProjectUnavailable_inFixedWords() {
        for (RuntimeException failure : unreachable()) {
            Map<String, Object> response = engine(throwing(failure)).execute("{ orders { id } }", Map.of(), Fixtures.caller("u"));

            assertThat(response.toString()).as(failure.getClass().getSimpleName()).contains("project_unavailable")
                    .contains("Project unavailable").doesNotContain("gw.ns-b").doesNotContain("engine_b")
                    .doesNotContain("10260");
        }
    }

    @Test
    void aDatabaseOutOfReach_isA503OnRest_inFixedWords() {
        for (RuntimeException failure : unreachable()) {
            DocumentRestResponse read = engine(throwing(failure)).rest(
                    new DocumentRestRequest(DocumentRestRequest.Method.GET, "orders", Map.of(), null, false), Fixtures.caller("u"));

            assertThat(read.status()).as(failure.getClass().getSimpleName()).isEqualTo(503);
            assertThat(String.valueOf(read.body())).contains("project_unavailable").doesNotContain("gw.ns-b")
                    .doesNotContain("engine_b");
        }
    }

    @Test
    void anyOtherDriverFailure_staysAnInternalError_notAnOutage() {
        DocumentRestResponse read = engine(throwing(new MongoException("duplicate thing"))).rest(
                new DocumentRestRequest(DocumentRestRequest.Method.GET, "orders", Map.of(), null, false), Fixtures.caller("u"));

        assertThat(read.status()).isEqualTo(500);
    }

    @Test
    void eachRootFieldIsOnePipelineWithTheSecurityStageFirst() {
        List<List<Document>> seen = new ArrayList<>();

        engine(recording(seen)).execute("{ a: orders { id } b: orders(limit: 1) { id } }", Map.of(), Fixtures.caller("u"));

        assertThat(seen).hasSize(2);
        seen.forEach(pipeline -> assertThat(pipeline.getFirst().keySet()).containsExactly("$match"));
    }

    @Test
    void aRequestThatFansOutTooWideIsRefusedBeforeAnyQuery() {
        List<List<Document>> seen = new ArrayList<>();
        StringBuilder query = new StringBuilder("{");
        for (int i = 0; i < 60; i++) {
            query.append(" a").append(i).append(": orders { id owner } ");
        }
        query.append("}");

        Map<String, Object> response = engine(recording(seen)).execute(query.toString(), Map.of(), Fixtures.caller("u"));

        assertThat(response.get("errors")).isNotNull();
        assertThat(seen).isEmpty();
    }

    @Test
    void aSelectionWithNoFieldStillProjectsInclusively() {
        List<List<Document>> seen = new ArrayList<>();

        engine(recording(seen)).execute("{ orders { __typename } }", Map.of(), Fixtures.caller("u"));

        assertThat(seen.getFirst().getLast().get("$project", Document.class)).isEqualTo(new Document("_id", 1));
    }

    @Test
    void anErrorOfTheRequestItselfCarriesNothingOfTheJavaObject() {
        var engine = engine(new FakeRunner());
        List<Map<String, Object>> answers = new ArrayList<>();
        answers.add(engine.execute("query A { __typename } query B { __typename }", Map.of(), Fixtures.caller("u")));
        answers.add(engine.execute("{ orders { nothing } }", Map.of(), Fixtures.caller("u")));
        answers.add(engine.execute("{ __schema {", Map.of(), Fixtures.caller("u")));
        String byId = "query($n: String!) { __type(name: $n) { name } }";
        String limited = "query($l: Int) { orders(limit: $l) { id } }";
        for (Object value : List.of(new LinkedHashMap<>(Map.of("a", 1)), new ArrayList<>(List.of("a", "b")))) {
            answers.add(engine.execute(byId, Map.of("n", value), Fixtures.caller("u")));
            answers.add(engine.execute(limited, Map.of("l", value), Fixtures.caller("u")));
        }

        assertThat(answers).allSatisfy(answer -> assertThat(answer.toString())
                .contains("errors", "message")
                .doesNotContain("stackTrace", "className", "java.", ".java", "LinkedHashMap", "ArrayList"));
    }

    @Test
    void closeClosesTheRunner() {
        FakeRunner runner = new FakeRunner();

        engine(runner).close();

        assertThat(runner.closed).isTrue();
    }
}
