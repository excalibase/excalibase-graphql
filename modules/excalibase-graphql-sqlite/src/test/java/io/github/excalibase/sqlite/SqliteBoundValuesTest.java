package io.github.excalibase.sqlite;

import graphql.parser.Parser;
import io.github.excalibase.SqlDialect;
import io.github.excalibase.compiler.QueryRejectedException;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** EXC-1450: the values of a request are counted on SQLite too, and a long list is one value there. */
class SqliteBoundValuesTest {

    private static final SqlDialect.ListColumn TEXT = new SqlDialect.ListColumn("text", "");

    private static SqlCompiler.CompiledQuery compile(String query, Object value) {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema("main.users", "main");
        info.addColumn("main.users", "id", "integer");
        info.addColumn("main.users", "name", "text");
        info.addPrimaryKey("main.users", "id");
        return new SqlCompiler(info, "main", 30, new SqliteDialect(), new SqliteMutationCompiler(), 15)
                .compile(Parser.parse(query), Map.of("v", value));
    }

    private static String repeated(String operation, int count, String field) {
        return operation + "($v: JSON) { " + IntStream.range(0, count).mapToObj(i -> "a" + i + ": " + field)
                .collect(Collectors.joining(" ")) + " }";
    }

    private static void assertOnlyRepeatingIsRefused(String operation, String field, Object value) {
        assertThat(compile(repeated(operation, 1, field), value)).isNotNull();
        assertRefused(repeated(operation, 100, field), value);
    }

    private static void assertRefused(String query, Object value) {
        assertThatThrownBy(() -> compile(query, value)).isInstanceOf(QueryRejectedException.class);
    }

    @Test
    void filtersUsedByManyFieldsAreRefused() {
        assertOnlyRepeatingIsRefused("query", "mainUsers(where: $v) { id }",
                Map.of("or", Collections.nCopies(1_000, Map.of("id", Map.of("eq", 1)))));
    }

    @Test
    void rowsUsedByManyWritesAreRefused() {
        assertOnlyRepeatingIsRefused("mutation", "createManyMainUsers(inputs: $v) { id }", Collections.nCopies(1_000, Map.of("name", "a")));
    }

    @Test
    void entriesThatAreNoRowsAreCountedToo() {
        assertRefused(repeated("mutation", 100, "createManyMainUsers(inputs: $v) { id }"),
                with(Collections.nCopies(1_000, 1), Map.of("name", "a")));
    }

    @Test
    void aLargeUpdateUsedByManyWritesIsRefused() {
        assertOnlyRepeatingIsRefused("mutation", "updateMainUsers(where: { id: { eq: 1 } }, input: $v) { id }", Map.of("name", "x".repeat(300_000)));
        assertOnlyRepeatingIsRefused("mutation", "updateMainUsers(where: { id: { eq: 1 } }, input: { name: $v }) { id }", "x".repeat(300_000));
    }

    @Test
    void moreItemsThanAPostgresStatementTakesAreAnswered() {
        List<Integer> ids = IntStream.range(0, 70_000).boxed().toList();
        assertThat(compile(repeated("query", 1, "mainUsers(where: { id: { in: $v } }) { id }"), ids).params()).hasSizeLessThan(5);
    }

    @Test
    void aLongListThatExcludesExcludes() {
        List<Integer> ids = IntStream.range(0, 200).boxed().toList();
        assertThat(compile(repeated("query", 1, "mainUsers(where: { id: { notIn: $v } }) { id }"), ids).sql()).contains(" NOT IN (SELECT value");
    }

    private static List<Object> with(List<?> items, Object more) {
        List<Object> all = new ArrayList<>(items);
        all.add(more);
        return all;
    }

    @Test
    void whatJsonCannotCarryGoesItemByItem() {
        SqliteDialect dialect = new SqliteDialect();
        byte[] raw = "raw".getBytes(StandardCharsets.UTF_8);
        assertThat(dialect.sharedList(TEXT, Arrays.asList("a", null, 1, 2L))).isNotNull();
        assertThat(dialect.sharedList(TEXT, List.of("a", "cut\0here"))).as("zero character").isNull();
        assertThat(dialect.sharedList(TEXT, List.of(raw, 1))).as("bytes and a number").isNull();
        assertThat(dialect.sharedList(TEXT, List.of(raw, "a"))).as("bytes and a text").isNull();
        assertThat(dialect.sharedList(TEXT, List.of("a", true))).as("a value of another kind").isNull();
        assertThat(dialect.sharedList(TEXT, List.of(1, 2L, "3")).value()).as("a number stays a number").isEqualTo("[1,2,\"3\"]");
    }

    @Test
    void bytesAreReadBackFromHex() {
        SqlDialect.SharedList list = new SqliteDialect().sharedList(TEXT, List.of("raw".getBytes(StandardCharsets.UTF_8)));
        assertThat(list.value()).isEqualTo("[\"726177\"]");
        assertThat(new SqliteDialect().inSharedList("c", ":p", list, false)).contains("unhex(value)");
    }
}
