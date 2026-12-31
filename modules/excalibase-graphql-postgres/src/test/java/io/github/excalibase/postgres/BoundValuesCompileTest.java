package io.github.excalibase.postgres;

import graphql.parser.Parser;
import io.github.excalibase.compiler.QueryRejectedException;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** EXC-1450: the values one request may bind are counted while the SQL is built. */
class BoundValuesCompileTest {

    private static final String REFUSED = "more values than one request may";

    private static SqlCompiler compiler() {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema("public.users", "public");
        info.addColumn("public.users", "id", "integer");
        info.addColumn("public.users", "name", "text");
        info.addColumn("public.users", "score", "real");
        info.addColumn("public.users", "doc", "jsonb");
        info.addPrimaryKey("public.users", "id");
        info.setTableSchema("public.posts", "public");
        info.addColumn("public.posts", "id", "integer");
        info.addColumn("public.posts", "user_id", "integer");
        info.addPrimaryKey("public.posts", "id");
        info.addForeignKey("public.posts", "user_id", "public.users", "id");
        return new SqlCompiler(info, "public", 30, new PostgresDialect(), new PostgresMutationCompiler(), 15);
    }

    private static String fields(int count, String field) {
        return IntStream.range(0, count).mapToObj(i -> "a" + i + ": " + field).collect(Collectors.joining(" "));
    }

    private static List<Integer> ids(int count) {
        return IntStream.range(0, count).boxed().toList();
    }

    private static SqlCompiler.CompiledQuery compile(String query, Map<String, Object> variables) {
        return assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> compiler().compile(Parser.parse(query), variables));
    }

    private static void assertRefused(String query, Map<String, Object> variables) {
        assertThatThrownBy(() -> compile(query, variables))
                .isInstanceOf(QueryRejectedException.class).hasMessageContaining(REFUSED);
    }

    private static String reads(int count) {
        return "query($w: PublicUsersWhereInput) { " + fields(count, "publicUsers(where: $w) { id }") + " }";
    }

    @Test
    void anOrListUsedByManyFieldsIsRefused() {
        Object term = Map.of("id", Map.of("eq", 1));
        assertRefused(reads(100), Map.of("w", Map.of("or", Collections.nCopies(1000, term))));
    }

    @Test
    void anInListUsedByManyFieldsIsOneValueForEach() {
        assertThat(compile(reads(65), Map.of("w", Map.of("id", Map.of("in", ids(1000))))).params()).hasSize(130);
    }

    @Test
    void termsThatBindNothingAreCountedToo() {
        Object term = Map.of("id", Map.of("isNull", true));
        assertRefused(reads(100), Map.of("w", Map.of("or", Collections.nCopies(1000, term))));
    }

    @Test
    void emptyFilterObjectsAreCountedToo() {
        assertRefused(reads(100), Map.of("w", Map.of("or", Collections.nCopies(1000, Map.of()))));
    }

    @Test
    void aLongOrderByUsedByManyFieldsIsRefused() {
        String query = "query($o: [PublicUsersOrderByInput!]) { " + fields(100, "publicUsers(orderBy: $o) { id }") + " }";
        assertRefused(query, Map.of("o", Collections.nCopies(1000, Map.of("id", "ASC"))));
    }

    @Test
    void aLongTextUsedByManyFieldsIsRefused() {
        assertRefused(reads(100), Map.of("w", Map.of("name", Map.of("eq", "x".repeat(1_000_000)))));
    }

    @Test
    void rowsUsedByManyWritesAreRefused() {
        String query = "mutation($r: [PublicUsersCreateInput!]!) { "
                + fields(100, "createManyPublicUsers(inputs: $r) { id }") + " }";
        assertRefused(query, Map.of("r", Collections.nCopies(1000, Map.of("name", "a"))));
    }

    @Test
    void aLongDistinctOnUsedByManyFieldsIsRefused() {
        String query = "query($d: [String!]) { " + fields(100, "publicUsers(distinctOn: $d) { id }") + " }";
        assertRefused(query, Map.of("d", Collections.nCopies(1000, "id")));
    }

    @Test
    void emptyRowsUsedByManyWritesAreRefused() {
        String query = "mutation($r: [PublicUsersCreateInput!]!) { "
                + fields(100, "createManyPublicUsers(inputs: $r) { id }") + " }";
        assertRefused(query, Map.of("r", Collections.nCopies(1000, Map.of())));
    }

    @Test
    void aListWrittenInAFragmentUsedManyTimesIsOneValueForEach() {
        String list = ids(2000).toString();
        String query = "{ " + fields(30, "publicUsers { ...F }") + " } "
                + "fragment F on PublicUsers { publicPosts(where: { id: { in: " + list + " } }) { id } }";
        assertThat(compile(query, Map.of()).params()).hasSizeLessThan(200);
    }

    @Test
    void aReadOfMoreValuesThanOneStatementTakesIsRefused() {
        assertRefused(reads(1), Map.of("w", Map.of("or", Collections.nCopies(65_536, Map.of("id", Map.of("eq", 1))))));
    }

    @Test
    void aVeryLongListIsBuiltWithoutTheTimeGrowingWithItsSquare() {
        Map<String, Object> variables = Map.of("w", Map.of("id", Map.of("in", ids(300_000))));
        assertTimeoutPreemptively(Duration.ofSeconds(8), () -> assertRefused(reads(1), variables));
        assertThat(compile(reads(1), Map.of("w", Map.of("id", Map.of("in", ids(65_535))))).params()).hasSizeLessThan(5);
    }

    private static Map<String, Object> docContains(Object value) {
        return Map.of("w", Map.of("doc", Map.of("contains", value)));
    }

    @Test
    void emptyListsInsideAValueAreCounted() {
        assertRefused(reads(100), docContains(Collections.nCopies(2000, List.of())));
    }

    @Test
    void emptyObjectsInsideAValueAreCounted() {
        assertRefused(reads(100), docContains(Collections.nCopies(2000, Map.of())));
    }

    @Test
    void listsOfOneItemInsideAValueAreCounted() {
        assertRefused(reads(100), docContains(Collections.nCopies(2000, List.of(1))));
    }

    @Test
    void theKeysOfAJsonObjectAreCounted() {
        assertRefused(reads(100), docContains(Map.of("k".repeat(300_000), 1)));
    }

    @Test
    void theKeysOfAJsonObjectWrittenInARowAreCounted() {
        String query = "mutation($r: [PublicUsersCreateInput!]!) { "
                + fields(100, "createManyPublicUsers(inputs: $r) { id }") + " }";
        assertRefused(query, Map.of("r", List.of(Map.of("doc", Map.of("k".repeat(300_000), 1)))));
    }

    private static String cursor(int length) {
        String json = "[\"" + "x".repeat(length) + "\",1]";
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String pages(String argument) {
        return "query($c: String) { " + fields(100, "publicUsersConnection(first: 1, orderBy: { name: ASC }, "
                + argument + ": $c) { edges { node { id } } }") + " }";
    }

    @Test
    void aLongAfterCursorUsedByManyFieldsIsRefused() {
        assertRefused(pages("after"), Map.of("c", cursor(300_000)));
    }

    @Test
    void aLongBeforeCursorUsedByManyFieldsIsRefused() {
        assertRefused(pages("before"), Map.of("c", cursor(300_000)));
    }

    @Test
    void aLongCursorUsedByOneFieldCompiles() {
        String query = "query($c: String) { publicUsersConnection(first: 1, orderBy: { name: ASC }, after: $c) "
                + "{ edges { node { id } } } }";
        assertThat(compile(query, Map.of("c", cursor(300_000))).sql()).isNotBlank();
    }

    @Test
    void aLongAliasInAFragmentUsedByManyFieldsIsRefused() {
        String query = "{ " + fields(300, "publicUsers { ...F }") + " } fragment F on PublicUsers { "
                + "n".repeat(300_000) + ": id }";
        assertRefused(query, Map.of());
    }

    @Test
    void aPageThatSharesOneFilterStillCompiles() {
        assertThat(compile(reads(30), Map.of("w", Map.of("id", Map.of("in", ids(100))))).params()).hasSizeLessThan(200);
    }

    @Test
    void twoWritesThatEachSendTheirRowsOnceAreAnswered() {
        String query = "mutation($r: [PublicUsersCreateInput!]!, $s: [PublicUsersCreateInput!]!) { "
                + "a: createManyPublicUsers(inputs: $r) { id } b: createManyPublicUsers(inputs: $s) { id } }";
        List<Map<String, Object>> rows = Collections.nCopies(20_000, Map.of("id", 1, "name", "a"));
        assertThat(compile(query, Map.of("r", rows, "s", rows)).params()).hasSizeGreaterThanOrEqualTo(80_000);
    }

    private static Map<String, Object> in(String column, List<?> items) {
        return Map.of("w", Map.of(column, Map.of("in", items)));
    }

    /** One id more made it pass: 24 fields over 100 ids were one value each, 22 over 99 were not. */
    @Test
    void aShortListUsedByManyFieldsIsAnswered() {
        for (int[] each : new int[][]{{22, 99}, {30, 75}, {40, 60}, {300, 20}}) {
            assertThat(compile(reads(each[0]), in("id", ids(each[1]))).params())
                    .as(each[0] + " fields, " + each[1] + " ids").hasSizeLessThanOrEqualTo(2 * each[0] + each[1]);
        }
    }

    @Test
    void aShortListUsedOnceKeepsItsItems() {
        assertThat(compile(reads(1), in("id", ids(99))).sql()).contains(" IN (").doesNotContain("ANY(");
    }

    @Test
    void aListIsBoundAsTheTypeOfItsItemsWhateverTheColumnIs() {
        assertThat(compile(reads(1), in("id", ids(200))).sql()).contains("::integer[])");
        List<Object> large = new java.util.ArrayList<>(ids(200));
        large.add(3_000_000_000L);
        assertThat(compile(reads(1), in("id", large)).sql()).contains("::bigint[])");
        assertThat(compile(reads(1), in("name", ids(200).stream().map(String::valueOf).toList())).sql()).contains("::varchar[])");
        List<Object> decimals = new java.util.ArrayList<>(ids(200));
        decimals.add(new java.math.BigDecimal("2.5"));
        assertThat(compile(reads(1), in("id", decimals)).sql()).contains("::numeric[])");
        // IN rounds a decimal to a real column; a list of decimals would miss 1.1
        assertThat(compile(reads(1), in("score", decimals)).sql()).contains("::real[])");
    }

    @Test
    void oneListForTwoColumnTypesIsWrittenForEach() {
        Map<String, Object> variables = Map.of("v", ids(200));
        String query = "query($v: [Int!]) { a: publicUsers(where: { id: { in: $v } }) { id } "
                + "b: publicUsers(where: { score: { in: $v } }) { id } }";
        SqlCompiler.CompiledQuery compiled = compile(query, variables);
        assertThat(compiled.sql()).contains("::integer[])", "::real[])");
        assertThat(compiled.params().keySet()).filteredOn(name -> name.contains("_in_")).hasSize(2);
    }

    @Test
    void aListInADeleteIsOneValue() {
        String query = "mutation($w: PublicUsersWhereInput!) { deletePublicUsers(where: $w) { id } }";
        assertThat(compile(query, in("id", ids(20_000))).params()).hasSizeLessThan(5);
    }

    @Test
    void aLongListOfKeysIsOneValue() {
        Map<String, Object> keys = Map.of("w", Map.of("doc", Map.of("hasAnyKeys", ids(5000).stream().map(i -> "k" + i).toList())));
        assertThat(compile(reads(13), keys).params()).hasSize(26);
    }

    @Test
    void theItemsOfAListTimesItsUsesAreHeldToWhatOneStatementTakes() {
        for (int[] most : new int[][]{{1, 65_535}, {5, 13_107}, {12, 5_461}, {39, 1_680}}) {
            assertThat(compile(reads(most[0]), Map.of("w", Map.of("id", Map.of("in", ids(most[1])))) ).params()).isNotEmpty();
            assertRefused(reads(most[0]), Map.of("w", Map.of("id", Map.of("in", ids(most[1] + 1)))));
        }
    }

    @Test
    void theItemsOfDifferentListsAndOfJsonKeysAreAddedUp() {
        List<String> keys = IntStream.range(0, 30_000).mapToObj(i -> "k" + i).toList();
        Map<String, Object> both = Map.of("id", Map.of("notIn", ids(35_535)), "doc", Map.of("hasAnyKeys", keys));
        assertThat(compile(reads(1), Map.of("w", both)).params()).hasSizeLessThan(5);
        assertRefused(reads(1), Map.of("w", Map.of("id", Map.of("notIn", ids(35_536)), "doc", Map.of("hasAnyKeys", keys))));
    }

    @Test
    void everyWriteOfAMutationIsAStatementOfItsOwn() {
        String deletes = "mutation($w: PublicUsersWhereInput!) { "
                + fields(3, "deletePublicUsers(where: $w) { id }") + " }";
        assertThat(compile(deletes, Map.of("w", Map.of("id", Map.of("in", ids(65_535))))).params()).hasSizeLessThan(7);
        assertRefused(deletes, Map.of("w", Map.of("id", Map.of("in", ids(65_536)))));
    }

    @Test
    void theRefusalSaysHowManyAndWhatToDo() {
        String query = reads(39);
        Map<String, Object> variables = in("id", ids(5_000));
        assertThatThrownBy(() -> compile(query, variables))
                .hasMessageContaining("65535 items in all").hasMessageContaining("fewer fields at a time");
    }
}
