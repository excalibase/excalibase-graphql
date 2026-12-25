package io.github.excalibase.mongodb;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.rls.UserContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

/** The answer limit holds what a request builds, not only what it reads: one stored value can be answered many times. */
class AnswerBuiltSizeTest {

    private static final long LIMIT = 1_048_576;
    private static final String ORDERS = "orders";
    private static final String USERS = "users";

    private static MongoQueryEngine engine(PipelineRunner runner) {
        Catalog catalog = RelationsQueryCountTest.catalog();
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, List.of()), new ColumnSecurity(catalog, List.of()),
                new WriteSecurity(catalog, WriteRules.NONE), runner, MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(100, 100, 2, LIMIT));
    }

    private static UserContext anyone() {
        return Fixtures.caller("u");
    }

    private static RelationsQueryCountTest.ByCollection oneUserWithOrders(String name, int orders) {
        ObjectId user = new ObjectId();
        List<Document> found = new ArrayList<>();
        for (int i = 0; i < orders; i++) {
            found.add(new Document("_id", new ObjectId()).append("customerId", user).append("total", i));
        }
        return new RelationsQueryCountTest.ByCollection(Map.of(ORDERS, found,
                USERS, List.of(new Document("_id", user).append("name", name))));
    }

    @SuppressWarnings("unchecked")
    private static void assertRefusedWhole(Map<String, Object> answer) {
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("errors");
        assertThat(errors).hasSize(1);
        assertThat(errors.getFirst().get("extensions")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("code", DataError.RESULT_TOO_LARGE);
        assertThat(answer.get("data")).isNull();
    }

    @Test
    void aliasesOfOneField_areRefused() {
        var runner = oneUserWithOrders("x".repeat(400_000), 1);

        assertRefusedWhole(engine(runner).execute("{ users { a: name b: name c: name } }", Map.of(), anyone()));
        assertThat(engine(runner).execute("{ users { a: name b: name } }", Map.of(), anyone()))
                .doesNotContainKey("errors");
    }

    @Test
    void oneRelatedDocumentSharedByManyRows_isCountedForEachRow() {
        var runner = oneUserWithOrders("x".repeat(100_000), 20);

        assertRefusedWhole(engine(runner).execute("{ orders { customer { name } } }", Map.of(), anyone()));
    }

    /** A short value under a long alias, row after row, is as large as a long value. */
    @Test
    void longAliasesOverManyRows_areRefused() {
        var runner = oneUserWithOrders("x", 100);

        assertRefusedWhole(engine(runner).execute("{ orders { " + "k".repeat(20_000) + ": total } }", Map.of(),
                anyone()));
    }

    /** Escapes and wide characters take more bytes than characters. */
    @Test
    void theBytesOfTheJsonAreCounted_notTheCharacters() {
        for (String wide : new String[] {"\u4e2d".repeat(400_000), "\u0001".repeat(200_000), "\"".repeat(600_000)}) {
            var runner = oneUserWithOrders(wide, 1);

            assertRefusedWhole(engine(runner).execute("{ users { name } }", Map.of(), anyone()));
        }
    }

    @Test
    void nothingIsBuiltForTheRootFieldsAfterTheOneThatPassedTheLimit() {
        var runner = oneUserWithOrders("x".repeat(600_000), 1);

        assertRefusedWhole(engine(runner).execute("{ a: users { name b: name } c: orders { total } }", Map.of(),
                anyone()));
        assertThat(runner.queried).containsExactly(USERS);
    }
}
