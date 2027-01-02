package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Paging a REST list with {@code first} and {@code pageInfo.endCursor} returns every row once, in the order asked, in
 * both directions: with more rows sharing a value than a page holds, with empty values, with two order columns, with a
 * two-column key, with none, and by every column type the database orders. Where no exact position can be kept, the
 * page says so and why. The same contract runs on Postgres and MySQL.
 */
abstract class RestCursorPagingContract extends RestPlainAfterContract {

    static final String OTHER_ORDER = "This cursor was made for another order; start again without after.";
    static final String TYPE_REFUSED = "Rows cannot be paged by this column's type; page with limit and offset.";
    static final String TOO_LONG = "This value is too long to page by; page with limit and offset.";
    static final String NO_KEY = "This table has no key you can read; page with limit and offset.";

    private static final int TYPED_ROWS = 27;
    static final List<Integer> EMPTY_ROWS = List.of(5, 14, 23);

    /** A column of the table of types: the SQL literals its rows take in turn, ties and hard values among them. */
    record Typed(String name, String type, List<String> literals) {
        static Typed of(String name, String type, String... literals) {
            return new Typed(name, type, List.of(literals));
        }
    }

    /** One column of every type of this database that a page is ordered by. */
    abstract List<Typed> typedColumns();

    /** A column whose type has no exact position, and two literals of it. */
    abstract Typed refusedColumn();

    /** The sentence a forged value of a number column is refused with; null where the database's own cast refuses it. */
    abstract String forgedValueSentence();

    @Override
    List<String> moreTables() throws Exception {
        createTyped("typed", typedColumns());
        createTyped("refused", List.of(refusedColumn()));
        run("CREATE TABLE long_values (id INTEGER PRIMARY KEY, v TEXT)");
        run("INSERT INTO long_values (id, v) VALUES (1, 'a'), (2, '" + "b".repeat(7000) + "'), (3, 'c')");
        return List.of("typed", "refused", "long_values");
    }

    /** {@code table} with 27 rows: each column cycles through its literals, three rows are empty. */
    void createTyped(String table, List<Typed> columns) throws Exception {
        run("CREATE TABLE " + table + " (id INTEGER PRIMARY KEY, " + columns.stream()
                .map(column -> column.name() + " " + column.type()).collect(Collectors.joining(", ")) + ")");
        String names = columns.stream().map(Typed::name).collect(Collectors.joining(", "));
        String rows = IntStream.rangeClosed(1, TYPED_ROWS).mapToObj(id -> "(" + id + ", " + columns.stream()
                .map(column -> EMPTY_ROWS.contains(id) ? "NULL" : column.literals().get(id % column.literals().size()))
                .collect(Collectors.joining(", ")) + ")").collect(Collectors.joining(", "));
        run("INSERT INTO " + table + " (id, " + names + ") VALUES " + rows);
    }

    Stream<Arguments> typedWalks() {
        return typedColumns().stream().flatMap(column -> Stream.of("asc", "desc", "asc.nullsfirst", "asc.nullslast",
                "desc.nullsfirst", "desc.nullslast").map(direction -> Arguments.of(column.name(), direction)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("typedWalks")
    void everyColumnTypeOfThisDatabase_walkedByEndCursor_everyRowOnceBothWays(String column, String direction) {
        assertSameAsOneRead("typed", column + "." + direction, 3);
    }

    /** The walk's ids are those of one unpaged read in the same order, the key running as the last column does. */
    void assertSameAsOneRead(String table, String order, int first) {
        List<Integer> all = oneList(table, order);
        assertThat(all).isNotEmpty();
        assertThat(ids(walkFrom("reader", table, "select=id&order=" + order, first, null, all.size()))).as(order)
                .containsExactlyElementsOf(all);
    }

    /** The ids of {@code table} read without paging, in {@code order}, the key running as the order's last column. */
    List<Integer> oneList(String table, String order) {
        String key = order.contains(".desc") ? "id.desc" : "id.asc";
        return ids(rows(get("reader", table + "?select=id&limit=30&order=" + order + "," + key).json().get("data")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void refusedType_pageAnswers_endCursorNullWithTheSentence(String direction) {
        String order = refusedColumn().name() + "." + direction;
        HttpAnswer page = get("reader", "refused?select=id&first=3&order=" + order);
        assertNoCursor(page, TYPE_REFUSED);
        assertThat(page.json().path("data")).hasSize(3);
        assertRefused(get("reader", "refused?first=3&order=" + order + "&after=" + handMade(order, "[\"1\", \"2\"]")),
                TYPE_REFUSED);
    }

    @Test
    void forgedCursorValue_isRefusedWithTheSentence_never500() {
        for (Typed column : typedColumns()) {
            String order = column.name() + ".asc";
            HttpAnswer answer = get("reader", "typed?select=id&first=3&order=" + order + "&after="
                    + handMade(order, "[\"no such value ;')\", \"2\"]"));
            assertThat(answer.status()).as(column.name() + " " + answer.body()).isIn(200, 400);
        }
        String order = "price.asc";
        for (String values : List.of("[\"abc\", \"2\"]", "[\"1\", \"2; DROP TABLE items\"]")) {
            HttpAnswer answer = get("reader", "items?first=2&order=" + order + "&after=" + handMade(order, values));
            assertThat(answer.status()).as(values + " " + answer.body()).isEqualTo(400);
            if (forgedValueSentence() != null) {
                assertRefused(answer, forgedValueSentence());
            }
        }
        for (String broken : List.of(handMade(order, "[1, 2]"), handMade(order, "[{}, \"2\"]"), "ck2.!!", "ck2.",
                "ck2.bm90IGpzb24", "ck1.eyJvIjoicHJpY2UuYXNjIiwidiI6WyIxIiwiMiJdfQ")) {
            assertRefused(get("reader", "items?first=2&order=" + order + "&after="
                    + URLEncoder.encode(broken, StandardCharsets.UTF_8)), OTHER_ORDER);
        }
    }

    @Test
    void longOrderValue_noEndCursorWithTheSentence() {
        HttpAnswer page = get("reader", "long_values?select=id&first=2&order=v.asc");
        assertNoCursor(page, TOO_LONG);
        assertThat(ids(rows(page.json().get("data")))).containsExactly(1, 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void rowRuleHidesTheNextRow_everyVisibleRowOnce(String direction) {
        List<Integer> walked = ids(walk("project1", "items", "order=grp." + direction, 1));
        assertThat(walked).doesNotHaveDuplicates().containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void rowRemovedBetweenTwoPages_theRestOnce(String direction) throws Exception {
        try {
            run("INSERT INTO items (id, project_id, grp, c, label, price, big) VALUES (30, 1, 5, 1, 'z', 1, 1),"
                    + " (31, 1, 5, 1, 'y', 1, 1)");
            run("INSERT INTO items (id, project_id, grp, c, label, price, big) VALUES (32, 1, "
                    + ("asc".equals(direction) ? 0 : 99) + ", 1, 'x', 1, 1)");
            JsonNode first = get("reader", "items?first=3&order=grp." + direction).json();
            List<Integer> seen = ids(rows(first.get("data")));
            // The row the cursor was made from.
            assertThat(seen.getFirst()).isEqualTo(32);
            String cursor = get("reader", "items?first=1&order=grp." + direction).json()
                    .path("pageInfo").path("endCursor").asText(null);
            assertThat(cursor).isNotNull();
            run("DELETE FROM items WHERE id = 32");
            List<Integer> rest = ids(walkFrom("reader", "items", "order=grp." + direction, 3, cursor, 14));
            assertThat(rest).doesNotHaveDuplicates()
                    .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 30, 31);
        } finally {
            run("DELETE FROM items WHERE id IN (30, 31, 32)");
        }
    }


    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void moreRowsWithOneValueThanAPageHolds_everyRowOnce(String direction) {
        assertEveryRowOnce("items", "order=grp." + direction, 2, "grp");
    }


    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc", "asc.nullsfirst", "asc.nullslast", "desc.nullsfirst", "desc.nullslast"})
    void emptyValuesInTheSortColumn_everyRowOnce_andPageOneUnchanged(String direction) {
        List<JsonNode> walked = assertEveryRowOnce("items", "order=c." + direction, 2, "c");
        JsonNode pageOne = get("reader", "items?first=2&order=c." + direction).json();
        assertThat(values(rows(pageOne.get("data")), "c")).isEqualTo(values(walked.subList(0, 2), "c"));
    }


    @ParameterizedTest
    @ValueSource(strings = {"grp.asc,c.desc", "grp.desc,c.asc", "c.desc.nullslast,grp.asc", "c.asc,label.desc"})
    void twoSortColumnsWithMixedDirections_everyRowOnce(String order) {
        assertEveryRowOnce("items", "order=" + order, 2, order.split("[.,]")[0]);
    }


    @ParameterizedTest
    @ValueSource(strings = {"v.asc", "v.desc", "a.desc"})
    void twoColumnPrimaryKey_everyRowOnce(String order) {
        List<JsonNode> walked = walk("reader", "pairs", "order=" + order, 2);
        assertThat(pairKeys(walked)).doesNotHaveDuplicates().hasSize(6);
        List<JsonNode> all = rows(get("reader", "pairs?limit=30&order=" + order).json().get("data"));
        assertThat(values(walked, order.split("\\.")[0])).isEqualTo(values(all, order.split("\\.")[0]));
    }


    /** A role that may read three rows at a time still reads every row, three a page. */
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 5})
    void roleWithARowLimit_everyRowOnce(int first) {
        assertThat(get("capped", "items?first=" + first).json().path("data")).hasSize(Math.min(first, 3));
        assertThat(ids(walk("capped", "items", "order=grp.asc", first))).doesNotHaveDuplicates()
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
    }

    @Test
    void noOrder_pagesByTheKey_everyRowOnce() {
        assertThat(ids(walk("reader", "items", "", 3))).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        assertThat(pairKeys(walk("reader", "pairs", "", 4))).containsExactly("1:1", "1:2", "1:3", "2:1", "2:2", "3:1");
    }


    @ParameterizedTest
    @ValueSource(strings = {"asc", "desc"})
    void rowAddedBetweenTwoPages_existingRowsOnce_andTheNewRowByItsPlace(String direction) throws Exception {
        boolean ascending = "asc".equals(direction);
        JsonNode first = get("reader", "items?first=3&order=grp." + direction).json();
        List<Integer> seen = new ArrayList<>(ids(rows(first.get("data"))));
        try {
            run("INSERT INTO items (id, project_id, grp, c, label, price, big) VALUES (20, 1, "
                    + (ascending ? 0 : 99) + ", NULL, 'before', 1, 1)");
            run("INSERT INTO items (id, project_id, grp, c, label, price, big) VALUES (21, 1, "
                    + (ascending ? 99 : 0) + ", NULL, 'after', 1, 1)");
            String cursor = first.path("pageInfo").path("endCursor").asText(null);
            assertThat(cursor).as(first.toString()).isNotNull();
            seen.addAll(ids(walkFrom("reader", "items", "order=grp." + direction, 3, cursor, 13)));
        } finally {
            run("DELETE FROM items WHERE id IN (20, 21)");
        }
        assertThat(seen).doesNotHaveDuplicates().doesNotContain(20)
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 21);
    }


    @Test
    void cursorForAnotherOrder_isRefusedWithTheSentence() {
        String cursor = get("reader", "items?first=2&order=grp.asc").json().path("pageInfo").path("endCursor").asText(null);
        assertThat(cursor).isNotNull();
        assertRefused(get("reader", "items?first=2&order=grp.desc&after=" + cursor), OTHER_ORDER);
        assertRefused(get("reader", "items?first=2&order=grp.asc&after=" + handMade("grp.asc", "[\"5\"]")), OTHER_ORDER);
        assertRefused(get("reader", "items?first=2&order=grp.asc&after=" + handMade("grp.asc", "[\"5\", \"3\", \"1\"]")), OTHER_ORDER);
        assertRefused(get("reader", "items?first=2&order=grp.asc&after=" + handMade("grp.asc", "[{\"a\": 1}, 3]")), OTHER_ORDER);
        assertRefused(get("reader", "items?first=2&order=grp.asc&after=" + handMade("grp.asc", "[[5], 3]")), OTHER_ORDER);
    }


    @ParameterizedTest
    @ValueSource(strings = {"price.asc", "price.desc", "big.asc", "big.desc"})
    void decimalAndBigBigintSortColumns_everyRowOnce(String order) {
        assertEveryRowOnce("items", "order=" + order, 2, order.split("\\.")[0]);
    }

    @Test
    void keyTheCallerCannotRead_noEndCursorWithTheSentence_andACursorIsRefused() {
        HttpAnswer page = get("nokey", "items?first=2&order=label.asc");
        assertNoCursor(page, NO_KEY);
        assertThat(page.body()).doesNotContain("\"id\"");
        assertRefused(get("nokey", "items?first=2&order=label.asc&after=" + handMade("label.asc", "[\"b\", \"2\"]")), NO_KEY);
        assertRefused(get("nokey", "items?first=2&order=label.asc&after=" + handMade("label.asc", "[\"b\"]")), NO_KEY);
        assertRefused(get("nokey", "items?first=2&after=" + handMade("", "[\"2\"]")), NO_KEY);
    }

    @Test
    void tableWithoutKey_noEndCursorWithTheSentence_andACursorIsRefused() {
        HttpAnswer page = get("reader", "item_view?first=3&order=label.asc");
        assertNoCursor(page, NO_KEY);
        assertThat(page.json().path("data")).hasSize(3);
        assertThat(page.json().path("pageInfo").path("hasNextPage").asBoolean()).isTrue();
        assertRefused(get("reader", "item_view?first=2&order=label.asc&after=" + handMade("label.asc", "[\"b\"]")), NO_KEY);
        assertRefused(get("reader", "item_view?first=2&order=label.asc&after=" + handMade("label.asc", "[\"b\", \"2\"]")), NO_KEY);
    }

    static void assertNoCursor(HttpAnswer page, String sentence) {
        assertThat(page.status()).as(page.body()).isEqualTo(200);
        JsonNode pageInfo = page.json().path("pageInfo");
        assertThat(pageInfo.has("endCursor") && pageInfo.get("endCursor").isNull()).as(page.body()).isTrue();
        assertThat(pageInfo.path("cursorRefused").asText()).isEqualTo(sentence);
    }

    /**
     * Walks {@code table} page by page and checks it against one unpaged read: every row once, and the values of
     * {@code column} in the same order. The walked rows.
     */
    private List<JsonNode> assertEveryRowOnce(String table, String query, int first, String column) {
        List<JsonNode> all = rows(get("reader", table + "?limit=30&" + query).json().get("data"));
        List<JsonNode> walked = walk("reader", table, query, first);
        assertThat(ids(walked)).as(query).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(ids(all));
        assertThat(values(walked, column)).as(query).isEqualTo(values(all, column));
        return walked;
    }

    /** Every row of the walk from the start; fails after more pages than the table has rows, so a loop ends. */
    List<JsonNode> walk(String role, String table, String query, int first) {
        return walkFrom(role, table, query, first, null, 12);
    }

    List<JsonNode> walkFrom(String role, String table, String query, int first, String after, int rows) {
        List<JsonNode> seen = new ArrayList<>();
        String cursor = after;
        for (int page = 0; page <= rows; page++) {
            String path = table + "?first=" + first + (query.isEmpty() ? "" : "&" + query)
                    + (cursor == null ? "" : "&after=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            HttpAnswer answer = get(role, path);
            assertThat(answer.status()).as(path + " " + answer.body()).isEqualTo(200);
            JsonNode body = answer.json();
            seen.addAll(rows(body.get("data")));
            if (!body.path("pageInfo").path("hasNextPage").asBoolean()) {
                return seen;
            }
            cursor = body.path("pageInfo").path("endCursor").asText(null);
            assertThat(cursor).as("endCursor of " + path + " " + answer.body()).isNotNull();
        }
        return fail("more pages than rows: " + ids(seen));
    }

    static String handMade(String order, String values) {
        String json = "{\"o\":\"" + order + "\",\"v\":" + values + "}";
        return "ck2." + Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> pairKeys(List<JsonNode> rows) {
        List<String> keys = rows.stream().map(row -> row.path("a").asText() + ":" + row.path("b").asText()).toList();
        assertThat(new HashSet<>(keys)).hasSize(keys.size());
        return keys;
    }
}
