package io.github.excalibase.mongodb;

import io.github.excalibase.mongodb.RelationsQueryCountTest.ByCollection;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Each limit a relation carries, pinned against a runner that would hand back more than the limit allows. */
class RelationsGatesTest {

    private static final String ORDERS = "orders";
    private static final String USERS = "users";
    private static final String TAGS = "tags";
    private static final String LIMIT = "$limit";
    private static final String ERRORS = "errors";
    private static final String TAG_IDS = "tagIds";
    private static final String REVERSE = "{ users { name orders { total } } }";
    private static final int MAX_IDS = Relations.MAX_IDS;

    private static MongoQueryEngine engine(PipelineRunner runner, int maxRows) {
        Catalog catalog = RelationsQueryCountTest.catalog();
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, List.of()), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), runner, MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(maxRows, 100));
    }

    private static Map<String, Object> run(MongoQueryEngine engine, String query) {
        return engine.execute(query, Map.of(), Fixtures.caller("u"));
    }

    private static List<ObjectId> ids(int count) {
        List<ObjectId> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(new ObjectId());
        }
        return ids;
    }

    private static List<Document> users(int count) {
        return ids(count).stream().map(id -> new Document("_id", id).append("name", "n")).toList();
    }

    private static Document stage(List<Document> pipeline, String name) {
        return pipeline.stream().filter(stage -> stage.containsKey(name)).findFirst().orElseThrow();
    }

    private static List<?> membersOf(List<Document> pipeline) {
        Document match = (Document) pipeline.get(1).get("$match");
        Object condition = match.values().iterator().next();
        return (List<?>) ((Document) condition).get("$in");
    }

    @Test
    void anArrayOfIdsIsReadAndFollowedOnlyUpToMaxRows() {
        Document order = new Document("_id", new ObjectId()).append(TAG_IDS, ids(5)).append("total", 1);
        ByCollection runner = new ByCollection(Map.of(ORDERS, List.of(order)));

        run(engine(runner, 2), "{ orders { tags { label } } }");

        Document project = (Document) stage(runner.pipelines.get(runner.queried.indexOf(ORDERS)), "$project").get("$project");
        assertThat(project).containsEntry(TAG_IDS, new Document("$slice", List.of("$" + TAG_IDS, 2)));
        assertThat(membersOf(runner.pipelines.get(runner.queried.indexOf(TAGS)))).hasSize(2);
    }

    @Test
    void theIdsOfOneLevelAreCappedByAQueryLimitAsWell() {
        ByCollection runner = new ByCollection(Map.of(ORDERS, RelationsQueryCountTest.orders(3)));

        run(engine(runner, 30), "{ orders { customer { name } } }");

        assertThat(stage(runner.pipelines.get(runner.queried.indexOf(USERS)), LIMIT)).containsEntry(LIMIT, 3L);
    }

    @Test
    void noParentShowsMoreThanMaxRowsEvenIfTheDatabaseSendsMore() {
        Document parent = new Document("_id", new ObjectId()).append("name", "a");
        List<Document> children = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            children.add(new Document("_id", new ObjectId()).append("customerId", parent.get("_id")).append("total", i));
        }
        ByCollection runner = new ByCollection(Map.of(USERS, List.of(parent), ORDERS, children));

        var rows = AbstractEngineTest.rows(run(engine(runner, 2), REVERSE), USERS);

        assertThat((List<?>) rows.getFirst().get(ORDERS)).hasSize(2);
    }

    @Test
    void theReverseQueryCarriesALimitOfParentsTimesMaxRows() {
        ByCollection runner = new ByCollection(Map.of(USERS, users(3)));

        run(engine(runner, 2), REVERSE);

        List<Document> reverse = runner.pipelines.get(runner.queried.indexOf(ORDERS));
        assertThat(stage(reverse, LIMIT)).containsEntry(LIMIT, 6L);
        assertThat(reverse.getFirst()).containsKey("$match");
        assertThat(reverse.stream().anyMatch(stage -> stage.containsKey("$setWindowFields"))).isTrue();
    }

    @Test
    void aDatabaseWithoutWindowFunctionsGetsOneCappedQueryPerParentAndIsNotAskedTwice() {
        ByCollection runner = new ByCollection(Map.of(USERS, users(2)));
        runner.refuseWindows = true;
        MongoQueryEngine engine = engine(runner, 2);

        Map<String, Object> first = run(engine, REVERSE);
        run(engine, REVERSE);

        assertThat(first).doesNotContainKey(ERRORS);
        assertThat(runner.refusals).isEqualTo(1);
        assertThat(runner.queried.stream().filter(ORDERS::equals).count()).isEqualTo(4);
        runner.pipelines.stream().filter(pipeline -> pipeline.stream().anyMatch(stage -> stage.containsKey("$sort")))
                .forEach(pipeline -> assertThat(stage(pipeline, LIMIT)).containsEntry(LIMIT, 2L));
    }

    @Test
    void theRowFilterIsTheFirstStageOfTheReverseQueryAndOfEachFallbackQuery() {
        ByCollection runner = new ByCollection(Map.of(USERS, users(2)));
        runner.refuseWindows = true;

        run(engine(runner, 2), REVERSE);

        runner.pipelines.subList(1, runner.pipelines.size()).forEach(pipeline -> assertThat(pipeline.getFirst()).containsKey("$match"));
        assertThat(runner.pipelines).hasSize(3);
    }

    @Test
    void aLevelOfExactlyTheCeilingIsServedAndOneMoreIsRefused() {
        List<Document> atCeiling = new ArrayList<>(RelationsQueryCountTest.orders(MAX_IDS));
        ByCollection served = new ByCollection(Map.of(ORDERS, atCeiling));
        assertThat(run(engine(served, MAX_IDS + 1), "{ orders(limit: " + MAX_IDS + ") { customer { name } } }"))
                .doesNotContainKey(ERRORS);

        ByCollection refused = new ByCollection(Map.of(ORDERS, RelationsQueryCountTest.orders(MAX_IDS + 1)));
        Map<String, Object> response = run(engine(refused, MAX_IDS + 1), "{ orders(limit: " + (MAX_IDS + 1) + ") { customer { name } } }");

        assertThat(response).containsKey(ERRORS);
        assertThat(refused.queried).containsExactly(ORDERS);
    }

    @Test
    void theReverseSideIsRefusedWhenParentsTimesMaxRowsPassTheCeiling() {
        int maxRows = 100;
        ByCollection served = new ByCollection(Map.of(USERS, users(MAX_IDS / maxRows)));
        assertThat(run(engine(served, maxRows), REVERSE)).doesNotContainKey(ERRORS);

        ByCollection refused = new ByCollection(Map.of(USERS, users(MAX_IDS / maxRows + 1)));

        assertThat(run(engine(refused, maxRows), REVERSE)).containsKey(ERRORS);
        assertThat(refused.queried).containsExactly(USERS);
    }

    @Test
    void anyOtherDatabaseFailureIsNotATakenForAMissingStageAndTheWindowIsTriedAgain() {
        ByCollection runner = new ByCollection(Map.of(USERS, users(2)));
        runner.refuseWindows = true;
        runner.refusalCode = 292;
        MongoQueryEngine engine = engine(runner, 2);

        Map<String, Object> first = run(engine, REVERSE);
        Map<String, Object> second = run(engine, REVERSE);

        assertThat(first).containsKey(ERRORS);
        assertThat(second).containsKey(ERRORS);
        assertThat(runner.refusals).isEqualTo(2);
        assertThat(runner.queried).doesNotContain(ORDERS);
    }

    @Test
    void withoutWindowFunctionsMoreParentsThanMaxRowsAreRefusedInsteadOfRunAsManyQueries() {
        ByCollection runner = new ByCollection(Map.of(USERS, users(3)));
        runner.refuseWindows = true;

        Map<String, Object> response = run(engine(runner, 2), REVERSE);

        assertThat(response).containsKey(ERRORS);
        assertThat(runner.queried).containsExactly(USERS);
    }
}
