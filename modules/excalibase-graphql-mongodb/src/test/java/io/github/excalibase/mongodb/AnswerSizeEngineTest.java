package io.github.excalibase.mongodb;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestRequest.Method;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** One request reads at most so many bytes of documents for its answer, over all the pipelines it runs. */
class AnswerSizeEngineTest extends AbstractEngineTest {

    private static final int LIMIT = 1_048_576;
    private static final String ORDERS = "orders";
    private static final String STATUS = "status";
    private static final String ALL = "total=gte.0";
    private static final String LARGE = "x".repeat(100_000);
    private static final String ONE_ID = "65f0c0ffee0000000000b000";

    @Override
    Backend backend() {
        return Backend.MONGO;
    }

    /** Twenty documents of 100 KB: twice the limit together. */
    private QueryEngine engine() {
        List<Document> documents = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            documents.add(new Document("_id", new ObjectId("65f0c0ffee0000000000b0" + (10 + i)))
                    .append("total", i).append(STATUS, LARGE));
        }
        documents.add(new Document("_id", new ObjectId(ONE_ID)).append("total", -1).append(STATUS, "y".repeat(700_000)));
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("openCollections", List.of(ORDERS));
        rules.put("maxAnswerBytes", (long) LIMIT);
        rules.put("maxRows", 100L);
        return engineWith(documents, rules);
    }

    private static UserContext service() {
        return WriteDocuments.caller("service", null, true);
    }

    private static DocumentRestResponse call(QueryEngine engine, Method method, String query, Object body,
                                             boolean representation) {
        Map<String, List<String>> params = new LinkedHashMap<>();
        for (String pair : query.isEmpty() ? new String[0] : query.split("&")) {
            String[] parts = pair.split("=", 2);
            params.put(parts[0], List.of(parts[1]));
        }
        return engine.rest(new DocumentRestRequest(method, ORDERS, params, body, representation), service());
    }

    private static int count(QueryEngine engine, String where) {
        Map<String, Object> answer = engine.execute("{ orders(where: " + where + ", limit: 100) { id } }", Map.of(), service());
        return rows(answer, ORDERS).size();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstError(Map<String, Object> answer) {
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("errors");
        assertThat(errors).as("errors of %s", answer.keySet()).isNotEmpty();
        return errors.getFirst();
    }

    private static void assertTooLarge(Map<String, Object> answer) {
        assertThat(firstError(answer).get("extensions")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("code", DataError.RESULT_TOO_LARGE);
    }

    private static void assertTooLarge(DocumentRestResponse response) {
        assertThat(response.status()).isEqualTo(413);
        assertThat(response.body().toString()).contains(DataError.RESULT_TOO_LARGE);
    }

    @Test
    void aListOverTheLimit_isRefused_andANarrowerOneIsWhole() {
        QueryEngine engine = engine();

        assertTooLarge(call(engine, Method.GET, ALL + "&limit=20", null, false));
        assertTooLarge(engine.execute("{ orders(limit: 20) { status } }", Map.of(), service()));

        assertThat(call(engine, Method.GET, ALL + "&limit=5", null, false).status()).isEqualTo(200);
        assertThat(count(engine, "{total: {gte: 0}}")).isEqualTo(20);
    }

    @Test
    void aliasesThatOnlyTogetherPassTheLimit_areRefused_andTheNextRequestStartsFromNothing() {
        QueryEngine engine = engine();
        String six = "(where: {total: {gte: 0}}, limit: 6) { status }";

        assertTooLarge(engine.execute("{ a: orders" + six + " b: orders" + six + " }", Map.of(), service()));
        for (int i = 0; i < 3; i++) {
            assertThat(engine.execute("{ orders" + six + " }", Map.of(), service())).doesNotContainKey("errors");
        }
    }

    @Test
    void aBulkDeleteThatAsksForNoDocuments_isNotRefused() {
        QueryEngine engine = engine();

        assertThat(call(engine, Method.DELETE, ALL, null, false).status()).isEqualTo(204);

        assertThat(count(engine, "{total: {gte: 0}}")).isZero();
    }

    @Test
    void aBulkDeleteAnsweringOverTheLimit_isRefused_andNothingIsRemoved() {
        QueryEngine engine = engine();

        assertTooLarge(call(engine, Method.DELETE, ALL, null, true));

        assertThat(count(engine, "{total: {gte: 0}}")).isEqualTo(20);
    }

    /** A change is judged on every document it reaches, before the first is written, so it holds them all. */
    @Test
    void aBulkPatchReachingOverTheLimit_isRefused_andNothingIsChanged() {
        QueryEngine engine = engine();

        assertTooLarge(call(engine, Method.PATCH, ALL, Map.of(STATUS, "z"), false));

        assertThat(count(engine, "{status: {eq: \"z\"}}")).isZero();
    }

    @Test
    void aWriteOfOneDocumentThatAsksForNothingBack_doesNotGatherItAfterTheWrite() {
        QueryEngine engine = engine();

        assertThat(call(engine, Method.PATCH, "id=eq." + ONE_ID, Map.of(STATUS, "w".repeat(700_000)), false).status())
                .isEqualTo(204);
        assertThat(call(engine, Method.DELETE, "id=eq." + ONE_ID, null, false).status()).isEqualTo(204);
    }

    @Test
    void aWriteWhoseAnswerIsOverTheLimit_saysTheChangeWasMade() {
        QueryEngine engine = engine();

        Map<String, Object> answer = engine.execute(
                "mutation($s: String) { createOrders(input: {total: 500, status: $s}) { id status } }",
                Map.of("s", "v".repeat(LIMIT + 10)), service());

        assertTooLarge(answer);
        assertThat(firstError(answer).get("message").toString()).contains("write was saved");
        assertThat(firstError(answer).get("extensions")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("saved", true);
        assertThat(count(engine, "{total: {eq: 500}}")).isEqualTo(1);
    }

    /** Each value is under the limit when read; answered twice it is over, after the write. */
    @Test
    void aWriteAnsweredOverTheLimitByItsAliases_saysTheWriteWasSaved() {
        QueryEngine engine = engine();

        Map<String, Object> answer = engine.execute(
                "mutation($s: String) { createOrders(input: {total: 501, status: $s}) { a: status b: status } }",
                Map.of("s", "v".repeat(600_000)), service());

        assertTooLarge(answer);
        assertThat(firstError(answer).get("message").toString()).contains("write was saved");
        assertThat(firstError(answer).get("extensions")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("saved", true);
        assertThat(count(engine, "{total: {eq: 501}}")).isEqualTo(1);
    }

    /** An application tells the two refusals apart by the field, not by the words. */
    @Test
    void onlyASavedWriteCarriesTheSavedField() {
        QueryEngine engine = engine();

        DocumentRestResponse saved = call(engine, Method.POST, "",
                Map.of("total", 502, STATUS, "v".repeat(LIMIT + 10)), true);
        DocumentRestResponse refused = call(engine, Method.GET, ALL + "&limit=20", null, false);

        assertTooLarge(saved);
        assertThat(saved.body()).asInstanceOf(InstanceOfAssertFactories.MAP).containsEntry("saved", true);
        assertTooLarge(refused);
        assertThat(refused.body()).asInstanceOf(InstanceOfAssertFactories.MAP).doesNotContainKey("saved");
        assertThat(engine.execute("{ orders(limit: 20) { status } }", Map.of(), service()).toString())
                .doesNotContain("saved=");
    }
}
