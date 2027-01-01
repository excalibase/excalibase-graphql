package io.github.excalibase.postgres;

import graphql.parser.Parser;
import io.github.excalibase.compiler.QueryRejectedException;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.schema.ExposedFunction;
import io.github.excalibase.schema.ExposedFunctions;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.TableAccess;
import io.github.excalibase.security.RlsContext;
import io.github.excalibase.security.RlsWhereContributor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** EXC-1450: each rule that counts, refuses or binds the values of a request, seen by itself. */
class BoundValuesEveryRuleTest {

    private static final String USERS = "public.users";
    private static final String LONG_TEXT = "x".repeat(300_000);

    @AfterEach
    void clear() {
        RlsContext.clear();
    }

    private static SqlCompiler.CompiledQuery compile(String query, Map<String, Object> variables) {
        return compile(new PostgresDialect(), query, variables);
    }

    private static SqlCompiler.CompiledQuery compile(PostgresDialect dialect, String query, Map<String, Object> variables) {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema(USERS, "public");
        Map.of("id", "integer", "name", "text", "big", "bigint", "doc", "jsonb", "key", "uuid", "area", "box",
                "place", "vector").forEach((column, type) -> info.addColumn(USERS, column, type));
        info.addColumn(USERS, "untold", null);
        info.addPrimaryKey(USERS, "id");
        info.setTableSchema("public.posts", "public");
        info.addColumn("public.posts", "id", "integer");
        info.addColumn("public.posts", "user_id", "integer");
        info.addPrimaryKey("public.posts", "id");
        info.addForeignKey("public.posts", "user_id", USERS, "id");
        info.addExtension("vector", "0.8.0");
        ExposedFunction find = new ExposedFunction("public.find_users", ExposedFunction.Operation.QUERY, "publicFindUsers",
                USERS, true, List.of(new ExposedFunction.Argument("p_query", "text", true)), null, false);
        return new SqlCompiler(info, "public", 30, dialect, new PostgresMutationCompiler(), 15,
                TableAccess.UNRESTRICTED, ExposedFunctions.of(List.of(find))).compile(Parser.parse(query), variables);
    }

    private static String fields(int count, String field) {
        return IntStream.range(0, count).mapToObj(i -> "a" + i + ": " + field).collect(Collectors.joining(" "));
    }

    private static String reads(int count) {
        return "query($w: PublicUsersWhereInput) { " + fields(count, "publicUsers(where: $w) { id }") + " }";
    }

    private static Map<String, Object> where(String column, String operator, Object operand) {
        return Map.of("w", Map.of(column, Map.of(operator, operand)));
    }

    private static List<Object> numbers(int count) {
        return new ArrayList<>(IntStream.range(0, count).boxed().toList());
    }

    private static List<String> texts(int count, String start) {
        return IntStream.range(0, count).mapToObj(i -> start + i).toList();
    }

    private static List<Object> with(List<?> items, Object more) {
        List<Object> all = new ArrayList<>(items);
        all.add(more);
        return all;
    }

    /** What is sent once is answered, and the same used by many fields is refused. */
    private static void assertOnlyRepeatingIsRefused(int uses, String operation, String field, Map<String, Object> variables) {
        assertThat(compile(operation + " { " + fields(1, field) + " }", variables).sql()).isNotBlank();
        assertRefused(operation + " { " + fields(uses, field) + " }", variables);
    }

    private static void assertRefused(String query, Map<String, Object> variables) {
        assertThatThrownBy(() -> compile(query, variables)).isInstanceOf(QueryRejectedException.class);
    }

    private static void assertRepeatedFilterIsRefused(Map<String, Object> variables) {
        assertOnlyRepeatingIsRefused(100, "query($w: PublicUsersWhereInput)", "publicUsers(where: $w) { id }", variables);
    }

    // What a request may use

    @Test
    void valuesWrittenInTheQueryItselfAreSentToo() {
        assertThat(compile("{ publicUsers(where: { name: { eq: \"" + "x".repeat(600_000) + "\" } }) { id } }", Map.of()).params()).isNotEmpty();
    }

    @Test
    void aReadMayRepeatTwoThousandValuesAndNoMore() {
        assertThat(compile(reads(2), Map.of("w", Map.of("or", Collections.nCopies(2_000, Map.of("id", Map.of("eq", 1)))))).params())
                .hasSizeGreaterThanOrEqualTo(4_000);
        assertRefused(reads(2), Map.of("w", Map.of("or", Collections.nCopies(2_001, Map.of("id", Map.of("eq", 1))))));
    }

    @Test
    void aLongTextSentOnceIsAnswered() {
        assertThat(compile(reads(1), where("name", "eq", "x".repeat(1_000_000))).params()).isNotEmpty();
    }

    // What is counted

    @Test
    void theArgumentsOfAFunctionAreCounted() {
        assertOnlyRepeatingIsRefused(100, "query($t: String)", "publicFindUsers(p_query: $t) { id }", Map.of("t", LONG_TEXT));
    }

    @Test
    void theValuesOfAPermissionAreCounted() {
        Map<String, Object> allowed = IntStream.range(0, 1_000).boxed().collect(Collectors.toMap(i -> "rls_p" + i, i -> i));
        RlsContext.set((table, op) -> new RlsWhereContributor.Contribution("\"id\" = :rls_p0", allowed));
        assertOnlyRepeatingIsRefused(100, "query", "publicUsers { id }", Map.of());
    }

    @Test
    void aVectorIsCounted() {
        assertOnlyRepeatingIsRefused(100, "query($n: [Float!])", "publicUsers(vector: { column: \"place\", near: $n }) { id }",
                Map.of("n", numbers(1_000)));
        assertOnlyRepeatingIsRefused(100, "query($v: JSON)", "publicUsers(vector: $v) { id }",
                Map.of("v", Map.of("column", "place", "near", numbers(1_000))));
    }

    @Test
    void theTextOfASharedListIsCounted() {
        assertRepeatedFilterIsRefused(where("name", "in", texts(200, "x".repeat(5_000))));
        assertRepeatedFilterIsRefused(where("doc", "hasAnyKeys", texts(200, "x".repeat(5_000))));
    }

    @Test
    void everyUseOfASharedListIsCounted() {
        String query = "query($l: [Int!]) { publicUsers(where: { or: ["
                + String.join(", ", Collections.nCopies(800, "{ id: { in: $l, notIn: $l, nin: $l } }")) + "] }) { id } }";
        assertRefused(query, Map.of("l", numbers(2)));
    }

    @Test
    void emptyListsAreCountedEach() {
        Map<String, Object> filter = Map.of("id", Map.of("in", List.of(), "notIn", List.of(), "nin", List.of()));
        assertThat(compile(reads(1), Map.of("w", Map.of("or", Collections.nCopies(600, filter)))).sql()).isNotBlank();
        assertRefused(reads(1), Map.of("w", Map.of("or", Collections.nCopies(800, filter))));
    }

    @Test
    void aListThatHasToGoItemByItemIsCountedByItem() {
        assertRepeatedFilterIsRefused(where("name", "in", with(numbers(500), "a text")));
        assertRepeatedFilterIsRefused(where("doc", "hasKeys", numbers(500)));
    }

    @Test
    void textInARowWrittenAroundAVariableIsCounted() {
        assertOnlyRepeatingIsRefused(100, "mutation($t: String)", "createManyPublicUsers(inputs: [{ name: $t }]) { id }", Map.of("t", LONG_TEXT));
    }

    @Test
    void emptyListsAndObjectsInsideARowAreCounted() {
        for (Object empty : List.of(List.of(), Map.of())) {
            assertOnlyRepeatingIsRefused(100, "mutation($r: [PublicUsersCreateInput!]!)", "createManyPublicUsers(inputs: $r) { id }",
                    Map.of("r", List.of(Map.of("doc", Map.of("k", Collections.nCopies(2_000, empty))))));
        }
    }

    @Test
    void aLargeUpdateUsedByManyWritesIsRefused() {
        Map<String, Object> doc = Map.of("k", LONG_TEXT);
        String update = "updatePublicUsers(where: { id: { eq: 1 } }, input: %s) { id }";
        assertOnlyRepeatingIsRefused(100, "mutation($r: PublicUsersUpdateInput)", update.formatted("$r"), Map.of("r", Map.of("doc", doc)));
        assertOnlyRepeatingIsRefused(100, "mutation($v: JSON)", update.formatted("{ doc: $v }"), Map.of("v", doc));
    }

    // How a list is bound

    @Test
    void aListIsOneValueFromAHundredItemsOn() {
        assertThat(compile(reads(1), where("id", "in", numbers(99))).params()).hasSizeGreaterThanOrEqualTo(99);
        assertThat(compile(reads(1), where("id", "in", numbers(100))).params()).hasSizeLessThan(5);
    }

    @Test
    void aListOfOneItemStaysAnItem() {
        String fragment = " fragment F on PublicUsers { publicPosts(where: { id: { in: [7] } }) { id } }";
        assertThat(compile("{ " + fields(3, "publicUsers { ...F }") + " }" + fragment, Map.of()).sql()).contains(" IN (").doesNotContain("ANY(");
    }

    @Test
    void aSharedListIsMadeOnceForAllItsUses() {
        Set<Object> made = Collections.newSetFromMap(new IdentityHashMap<>());
        compile(reads(20), where("id", "in", numbers(1_000))).params().values().stream()
                .filter(SqlParameterValue.class::isInstance).forEach(made::add);
        assertThat(made).hasSize(1);
    }

    @Test
    void aLongListThatExcludesIsOneValueAndExcludes() {
        for (String operator : List.of("notIn", "nin")) {
            assertThat(compile(reads(1), where("id", operator, numbers(200))).sql()).as(operator).contains("<> ALL(").doesNotContain("= ANY(");
        }
        assertRefused(reads(39), where("id", "nin", numbers(1_681)));
    }

    @Test
    void theKeysOfBothKeyFiltersAreHeldToWhatOneStatementTakes() {
        for (String operator : List.of("hasKeys", "hasAnyKeys")) {
            assertThat(compile(reads(39), where("doc", operator, texts(1_680, "k"))).params()).as(operator).hasSize(78);
            assertThat(compile(reads(1), where("doc", operator, texts(200, "k"))).sql()).as(operator).contains("::text[]");
            assertRefused(reads(39), where("doc", operator, texts(1_681, "k")));
        }
    }

    @Test
    void aWrongValueInALongListIsRefusedByTheNameOfItsColumn() {
        String query = reads(1);
        Map<String, Object> variables = where("id", "in", texts(200, "no number "));
        assertThatThrownBy(() -> compile(query, variables))
                .isInstanceOf(DataErrorException.class).hasMessageContaining("'id'").hasMessageContaining("no number 0");
    }

    private static void assertCast(String cast, String column, List<?> items) {
        assertThat(compile(reads(1), where(column, "in", items)).sql()).as(column).contains(cast + "[])");
    }

    @Test
    void aSharedListHasTheTypeItsItemsHaveByThemselves() {
        assertCast("::integer", "id", with(numbers(200), null));
        assertCast("::bigint", "id", texts(200, ""));
        assertCast("::bigint", "big", numbers(200));
        assertCast("::uuid", "key", IntStream.range(0, 200).mapToObj("00000000-0000-0000-0000-%012d"::formatted).toList());
    }

    @Test
    void anArrayOfBoxesIsWrittenWithSemicolons() {
        Object bound = compile(reads(1), where("area", "in", Collections.nCopies(150, "(1,1),(0,0)"))).params().values().stream()
                .filter(SqlParameterValue.class::isInstance).findFirst().orElseThrow();
        assertThat(String.valueOf(((SqlParameterValue) bound).getValue())).contains("\";\"").doesNotContain("\",\"");
    }

    @Test
    void aListNoArrayCanHoldGoesItemByItem() {
        Map<String, List<?>> mixed = Map.of("name", with(numbers(200), "a text"), "key", numbers(200));
        mixed.forEach((column, items) -> assertThat(compile(reads(1), where(column, "in", items)).sql())
                .as(column).contains(" IN (").doesNotContain("ANY("));
        assertThat(compile(reads(1), where("doc", "hasKeys", with(numbers(200), new BigDecimal("1.5")))).params()).hasSizeGreaterThan(200);
    }

    @Test
    void aColumnOfUnknownTypeTakesItsListItemByItem() {
        assertThat(compile(reads(1), where("untold", "in", numbers(200))).sql()).contains(" IN (").doesNotContain("ANY(");
    }

    @Test
    void keysADialectCannotReadBackGoKeyByKey() {
        PostgresDialect writesOnly = new PostgresDialect() {
            @Override
            public Optional<String> jsonKeysShared(JsonPredicate variant, String colRef, String param) {
                return Optional.empty();
            }
        };
        assertThat(compile(writesOnly, reads(1), where("doc", "hasKeys", texts(200, "k"))).params()).hasSizeGreaterThanOrEqualTo(200);
    }
}
