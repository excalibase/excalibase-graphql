package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** EXC-1445: an object or list a column cannot hold is refused before anything is written, whatever the type. */
abstract class StructuredInputContract extends EngineIntegrationTest {

    static final String REST = "/test-proj/api/v1/";
    static final String GRAPHQL = "/test-proj/graphql";
    static final List<String> OBJECTS = List.of("{\"a\":1}", "{}", "{\"a\":{\"b\":[1]}}");
    static final List<String> LISTS = List.of("[\"a\"]", "[1,2]", "[]", "[{\"a\":1}]");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    GraphqlSchemaManager schemas;

    JdbcTemplate jdbc;
    /** Column c0, c1, ... of table obj is of the type at that place. */
    List<String> types;

    abstract JdbcTemplate open();

    /** Every type of the database a column can have that is neither JSON nor an array. */
    abstract List<String> plainTypes();

    /** Creates table {@code works}, whose columns take an object or list. */
    abstract void createWorks();

    /** The GraphQL create mutation of table obj, such as {@code createPublicObj}. */
    abstract String create(String table);

    /** True for a type Postgres itself reads {@code [1, 2]} as. */
    boolean readsAList(String type) {
        return false;
    }

    @BeforeAll
    void createTables() {
        jdbc = open();
        createWorks();
        types = plainTypes();
        StringBuilder columns = new StringBuilder("CREATE TABLE obj (id INT PRIMARY KEY");
        for (int i = 0; i < types.size(); i++) columns.append(", c").append(i).append(' ').append(types.get(i));
        jdbc.execute(columns.append(')').toString());
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM obj");
        jdbc.update("INSERT INTO obj (id) VALUES (1)");
        schemas.reloadIfSchemaChanged();
    }

    static Object json(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    HttpAnswer variable(String table, String column, Object value) {
        return http.postJson(GRAPHQL, Map.of("query", "mutation($v: JSON) { " + create(table) + "(input: { id: 2, " + column
                + ": $v }) { id } }", "variables", Map.of("v", value)));
    }

    /** Rows beside the empty one, and what was written into it. */
    private int stored(String column) {
        return jdbc.queryForObject("SELECT count(*) FROM obj WHERE id <> 1 OR " + column + " IS NOT NULL", Integer.class);
    }

    @Test
    void anObjectIsRefusedByEveryOtherColumnType() {
        SoftAssertions all = new SoftAssertions();
        for (int i = 0; i < types.size(); i++) {
            for (String value : OBJECTS) refused(all, "c" + i, types.get(i), value);
        }
        all.assertAll();
    }

    @Test
    void aListIsRefusedByEveryOtherColumnType() {
        SoftAssertions all = new SoftAssertions();
        for (int i = 0; i < types.size(); i++) {
            for (String value : LISTS) {
                if (!readsAList(types.get(i)) || !value.equals("[1,2]")) refused(all, "c" + i, types.get(i), value);
            }
        }
        all.assertAll();
    }

    private void refused(SoftAssertions all, String column, String type, String value) {
        String field = "\"" + column + "\":" + value + "}";
        String json = "Content-Type";
        String app = "application/json";
        Map<String, HttpAnswer> ways = new java.util.LinkedHashMap<>();
        ways.put("insert", http.send("POST", REST + "obj", "{\"id\":2," + field, json, app));
        ways.put("bulk", http.send("POST", REST + "obj", "[{\"id\":3},{\"id\":4," + field + "]", json, app));
        ways.put("upsert", http.send("POST", REST + "obj", "{\"id\":1," + field, json, app, "Prefer", "resolution=merge-duplicates"));
        ways.put("update", http.send("PATCH", REST + "obj?id=eq.1", "{" + field, json, app));
        ways.forEach((way, answer) -> all.assertThat(answer.status()).as("%s %s of %s: %s", way, value, type, answer.body()).isEqualTo(400));
        HttpAnswer graphql = variable("obj", column, json(value));
        all.assertThat(graphql.json().has("errors")).as("graphql %s of %s: %s", value, type, graphql.body()).isTrue();
        int left = stored(column);
        all.assertThat(left).as("%s of %s is stored", value, type).isZero();
        if (left > 0) seed();
    }
}
