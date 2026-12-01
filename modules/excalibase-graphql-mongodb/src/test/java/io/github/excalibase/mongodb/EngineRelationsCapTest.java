package io.github.excalibase.mongodb;

import io.github.excalibase.spi.QueryEngine;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The documents a reverse relation shows are capped for each parent, so a parent with many cannot starve the others. */
abstract class EngineRelationsCapTest {

    private static final int MAX_ROWS = 2;

    private QueryEngine engine;

    abstract Backend backend();

    @AfterEach
    void closeEngine() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void everyParentKeepsItsOwnShareWhateverTheOthersHold() {
        String database = "t_" + getClass().getSimpleName().toLowerCase();
        ObjectId crowded = new ObjectId("65f0c0ffee0000000000e001");
        ObjectId lone = new ObjectId("65f0c0ffee0000000000e002");
        backend().seed(database, "users", List.of(new Document("_id", crowded).append("name", "a"),
                new Document("_id", lone).append("name", "b")));
        List<Document> orders = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            orders.add(new Document("_id", new ObjectId("65f0c0ffee0000000000f00" + i)).append("customerId", crowded).append("total", i));
        }
        orders.add(new Document("_id", new ObjectId("65f0c0ffee0000000000f0a0")).append("customerId", lone).append("total", 99));
        backend().seed(database, "orders", orders);
        Map<String, Object> settings = new HashMap<>();
        settings.put("uri", backend().uri());
        settings.put("database", database);
        settings.put("maxRows", MAX_ROWS);
        settings.put("openCollections", List.of("*"));
        settings.put("collections", List.of(
                Map.of("name", "users", "fields", Map.of("name", "string"),
                        "relations", Map.of("orders", Map.of("to", "orders", "mappedBy", "customerId"))),
                Map.of("name", "orders", "fields", Map.of("customerId", "objectId", "total", "int"))));
        if (backend().sslContext() != null) {
            settings.put("sslContext", backend().sslContext());
        }
        engine = new MongoQueryEngineProvider().create(settings);

        var rows = AbstractEngineTest.rows(engine.execute("{ users(orderBy: [{field: name}]) { name orders { total } } }",
                Map.of(), Fixtures.caller("u")), "users");

        assertThat(rows).hasSize(2);
        assertThat(((List<?>) rows.get(0).get("orders"))).hasSize(MAX_ROWS);
        assertThat(((List<?>) rows.get(1).get("orders")).stream().<Object>map(order -> ((Map<?, ?>) order).get("total")).toList())
                .containsExactly(99);
    }
}
