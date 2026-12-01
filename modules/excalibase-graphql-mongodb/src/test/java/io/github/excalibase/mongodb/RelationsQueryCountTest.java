package io.github.excalibase.mongodb;

import io.github.excalibase.rls.UserContext;
import com.mongodb.MongoCommandException;
import com.mongodb.ServerAddress;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A relation costs one query per level however many documents the level holds: no query per row. */
class RelationsQueryCountTest {

    private static final String ORDERS = "orders";
    private static final String USERS = "users";
    private static final String TAGS = "tags";

    /** Answers by collection and records which collections were queried, and with what. */
    static final class ByCollection implements PipelineRunner {
        final List<String> queried = new ArrayList<>();
        final List<List<Document>> pipelines = new ArrayList<>();
        final Map<String, List<Document>> answers;
        /** A database without window functions refuses the stage. */
        boolean refuseWindows;
        int refusals;
        int refusalCode = 40324;

        ByCollection(Map<String, List<Document>> answers) {
            this.answers = answers;
        }

        @Override public List<Document> run(String collection, List<Document> pipeline) {
            if (refuseWindows && pipeline.stream().anyMatch(stage -> stage.containsKey("$setWindowFields"))) {
                refusals++;
            }
            if (refuseWindows && pipeline.stream().anyMatch(stage -> stage.containsKey("$setWindowFields"))) {
                throw new MongoCommandException(new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(refusalCode))
                        .append("errmsg", new BsonString("Unrecognized pipeline stage name: '$setWindowFields'")),
                        new ServerAddress());
            }
            queried.add(collection);
            pipelines.add(pipeline);
            return answers.getOrDefault(collection, List.of());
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
    }

    static Catalog catalog() {
        return Catalog.fromSettings(Map.of("collections", List.of(
                Map.of("name", ORDERS, "fields", Map.of("customerId", "objectId", "total", "int"), "relations", Map.of(
                        "customer", Map.of("to", USERS, "field", "customerId"),
                        TAGS, Map.of("to", TAGS, "field", "tagIds", "array", true))),
                Map.of("name", USERS, "fields", Map.of("name", "string"), "relations", Map.of(
                        ORDERS, Map.of("to", ORDERS, "mappedBy", "customerId"))),
                Map.of("name", TAGS, "fields", Map.of("label", "string")))));
    }

    static MongoQueryEngine engine(PipelineRunner runner) {
        Catalog catalog = catalog();
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, List.of()), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), runner, MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(30, 100));
    }

    static List<Document> orders(int count) {
        List<Document> orders = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            orders.add(new Document("_id", new ObjectId()).append("customerId", new ObjectId())
                    .append("tagIds", List.of(new ObjectId(), new ObjectId())).append("total", i));
        }
        return orders;
    }

    private static UserContext anyone() {
        return Fixtures.caller("u");
    }

    @Test
    void oneQueryPerRelationLevelWhateverTheNumberOfRows() {
        for (int rows : new int[] {1, 5, 25}) {
            ByCollection runner = new ByCollection(Map.of(ORDERS, orders(rows)));

            Map<String, Object> response = engine(runner).execute(
                    "{ orders { total customer { name } tags { label } } }", Map.of(), anyone());

            assertThat(response).doesNotContainKey("errors");
            assertThat(runner.queried).as("rows=" + rows).containsExactlyInAnyOrder(ORDERS, USERS, TAGS);
        }
    }

    @Test
    void theReverseSideAlsoCostsOneQueryForAllItsParents() {
        ByCollection runner = new ByCollection(Map.of(USERS, List.of(
                new Document("_id", new ObjectId()).append("name", "a"), new Document("_id", new ObjectId()).append("name", "b"),
                new Document("_id", new ObjectId()).append("name", "c"))));

        engine(runner).execute("{ users { name orders { total } } }", Map.of(), anyone());

        assertThat(runner.queried).containsExactly(USERS, ORDERS);
    }

    @Test
    void theTargetsRowFilterIsTheFirstStageOfTheRelationQuery() {
        ByCollection runner = new ByCollection(Map.of(ORDERS, orders(2)));

        engine(runner).execute("{ orders { customer { name } } }", Map.of(), anyone());

        List<Document> relation = runner.pipelines.get(runner.queried.indexOf(USERS));
        assertThat(relation.getFirst()).containsKey("$match");
        assertThat(relation.get(1).toJson()).contains("$in");
    }

    @Test
    void noQueryIsMadeForARelationNobodyAskedFor() {
        ByCollection runner = new ByCollection(Map.of(ORDERS, orders(3)));

        engine(runner).execute("{ orders { total } }", Map.of(), anyone());

        assertThat(runner.queried).containsExactly(ORDERS);
    }
}
