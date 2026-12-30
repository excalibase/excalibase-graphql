package io.github.excalibase.postgres;

import graphql.parser.Parser;
import io.github.excalibase.compiler.QueryRejectedException;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.compiler.SqlKeywords;
import io.github.excalibase.schema.ExposedFunctions;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.TableAccess;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** EXC-710 / EXC-725: an abusive query shape is refused before SQL is built; nested lists are capped. */
class QueryLimitsCompileTest {

    private static SqlCompiler compiler() {
        return compiler(false);
    }

    private static SqlCompiler compiler(boolean capNestedLists) {
        SchemaInfo info = new SchemaInfo();
        info.setTableSchema("public.users", "public");
        info.addColumn("public.users", "id", "integer");
        info.addColumn("public.users", "name", "text");
        info.addPrimaryKey("public.users", "id");
        info.setTableSchema("public.posts", "public");
        info.addColumn("public.posts", "id", "integer");
        info.addColumn("public.posts", "user_id", "integer");
        info.addPrimaryKey("public.posts", "id");
        info.addForeignKey("public.posts", "user_id", "public.users", "id");
        return new SqlCompiler(info, "public", 30, new PostgresDialect(), new PostgresMutationCompiler(), 15,
                TableAccess.UNRESTRICTED, ExposedFunctions.NONE, capNestedLists);
    }

    @Test
    void aFragmentThatSpreadsItselfIsRefusedNotAStackOverflow() {
        String query = "{ publicUsers { ...A } } fragment A on PublicUsers { id ...A }";
        assertThatThrownBy(() -> compiler().compile(Parser.parse(query)))
                .isInstanceOf(QueryRejectedException.class).hasMessageContaining("spreads itself");
    }

    @Test
    void aCycleThroughSeveralFragmentsIsRefused() {
        String query = "{ publicUsers { ...A } } fragment A on PublicUsers { ...B } fragment B on PublicUsers { ...C } "
                + "fragment C on PublicUsers { id ...A }";
        assertThatThrownBy(() -> compiler().compile(Parser.parse(query)))
                .isInstanceOf(QueryRejectedException.class);
    }

    @Test
    void aFragmentChainThatDoublesAtEveryStepIsRefusedAtOnce() {
        StringBuilder query = new StringBuilder("{ publicUsers { ...F0 } } ");
        for (int level = 0; level < 26; level++) {
            query.append("fragment F").append(level).append(" on PublicUsers { id ");
            if (level < 25) query.append("...F").append(level + 1).append(" ...F").append(level + 1);
            query.append(" } ");
        }
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> compiler().compile(Parser.parse(query.toString())))
                        .isInstanceOf(QueryRejectedException.class).hasMessageContaining("fields"));
    }

    @Test
    void thousandsOfAliasesAreRefused() {
        String aliases = IntStream.range(0, 2000).mapToObj(i -> "a" + i + ": id").collect(Collectors.joining(" "));
        assertThatThrownBy(() -> compiler().compile(Parser.parse("{ publicUsers { " + aliases + " } }")))
                .isInstanceOf(QueryRejectedException.class);
    }

    @Test
    void anOrdinaryQueryWithSharedFragmentsStillCompiles() {
        String query = "{ publicUsers { ...U publicPosts { id } } other: publicUsers { ...U } } "
                + "fragment U on PublicUsers { id name }";
        assertThat(compiler().compile(Parser.parse(query)).sql()).isNotBlank();
    }

    @Test
    void aDepthOverTheLimitIsStillTheEarlierError() {
        StringBuilder deep = new StringBuilder("{ publicUsers { ");
        for (int level = 0; level < 8; level++) deep.append("publicPosts { publicUserId { ");
        deep.append("id").append(" } }".repeat(8)).append(" } }");
        assertThatThrownBy(() -> compiler().compile(Parser.parse(deep.toString())))
                .isNotInstanceOf(QueryRejectedException.class)
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exceeds maximum allowed depth");
    }

    @Test
    void aNestedListWithoutALimitIsNotCutByDefault() {
        var compiled = compiler().compile(Parser.parse("{ publicUsers { id publicPosts { id } } }"));
        long caps = compiled.params().values().stream().filter(value -> Integer.valueOf(30).equals(value)).count();
        assertThat(caps).as("only the top-level list carries the 30 row cap: " + compiled.params()).isEqualTo(1);
    }

    @Test
    void aNestedListWithoutALimitIsCappedAtMaxRowsWhenConfigured() {
        var compiled = compiler(true).compile(Parser.parse("{ publicUsers { id publicPosts { id } } }"));
        long caps = compiled.params().values().stream().filter(value -> Integer.valueOf(30).equals(value)).count();
        assertThat(caps).as("top-level and nested lists both carry the 30 row cap: " + compiled.params()).isEqualTo(2);
    }

    @Test
    void aNestedLimitAboveMaxRowsIsLoweredWhenConfigured() {
        var compiled = compiler(true).compile(Parser.parse("{ publicUsers { id publicPosts(limit: 100000) { id } } }"));
        assertThat(compiled.params().values()).isNotEmpty().doesNotContain(100000);
    }

    @Test
    void aColumnNameCannotSplitAParameterName() {
        assertThat(SqlKeywords.namedParam("p_", "first name; DROP", 3)).matches("[A-Za-z0-9_]+");
    }

    /** {@code count} fragments, each spreading the next; the last one selects a field. */
    private static String chain(int count) {
        StringBuilder query = new StringBuilder("{ publicUsers { ...F0 } } ");
        for (int level = 0; level < count; level++) {
            query.append("fragment F").append(level).append(" on PublicUsers { ")
                    .append(level < count - 1 ? "...F" + (level + 1) : "id").append(" } ");
        }
        return query.toString();
    }

    private static void assertRefused(Runnable call, String reason) {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(call::run).isInstanceOf(QueryRejectedException.class).hasMessageContaining(reason));
    }

    @Test
    void aSpreadOfAFragmentThatDoesNotExistIsRefused() {
        assertRefused(() -> compiler().compile(Parser.parse("{ publicUsers { id ...Nope } }")), "Unknown fragment 'Nope'");
    }

    @Test
    void anUnknownSpreadInAFragmentNothingUsesIsRefused() {
        assertRefused(() -> compiler().compile(Parser.parse(
                "{ publicUsers { id } } fragment A on PublicUsers { ...Nope }")), "Unknown fragment 'Nope'");
    }

    @Test
    void twoFragmentsOfOneNameAreRefused() {
        assertRefused(() -> compiler().compile(Parser.parse("{ publicUsers { ...A } } "
                + "fragment A on PublicUsers { id } fragment A on PublicUsers { name }")), "more than once");
    }

    @Test
    void everyFragmentSpreadCountsTowardsTheSelectionLimit() {
        String query = "{ publicUsers { " + "...A ".repeat(600) + "} } fragment A on PublicUsers { id }";
        assertRefused(() -> compiler().compile(Parser.parse(query)), "more than 1000");
    }

    @Test
    void aChainTheSelectionLimitAllowsStillCompiles() {
        assertThat(compiler().compile(Parser.parse(chain(998))).sql()).isNotBlank();
    }

    @Test
    void aChainPastTheSelectionLimitIsRefused() {
        assertRefused(() -> compiler().compile(Parser.parse(chain(999))), "more than 1000");
    }

    @Test
    void forALibraryFragmentsNestedToTheBoundPass() {
        compiler().enforceLimits(Parser.parse(chain(100)));
    }

    @Test
    void forALibraryFragmentsNestedPastTheBoundAreRefused() {
        assertRefused(() -> compiler().enforceLimits(Parser.parse(chain(101))), "nest deeper than 100");
        assertRefused(() -> compiler().enforceLimits(Parser.parse(chain(990))), "nest deeper than 100");
    }

    @Test
    void theWholeDocumentCheckCountsEveryOperation() {
        String query = "query A { publicUsers { " + "id ".repeat(600) + "} } query B { publicUsers { "
                + "id ".repeat(600) + "} }";
        assertRefused(() -> compiler().enforceLimits(Parser.parse(query)), "more than 1000");
    }

    @Test
    void theWholeDocumentCheckCountsAFragmentNothingUses() {
        String query = "{ publicUsers { " + "id ".repeat(600) + "} } fragment A on PublicUsers { "
                + "id ".repeat(600) + "}";
        assertRefused(() -> compiler().enforceLimits(Parser.parse(query)), "more than 1000");
    }

    @Test
    void aSmallFragmentNothingUsesIsLeftToTheLibrary() {
        compiler().enforceLimits(Parser.parse("{ publicUsers { id } } fragment A on PublicUsers { id }"));
    }

    @Test
    void twoHundredFieldsInTwentyFragmentsCompile() {
        StringBuilder query = new StringBuilder("{ publicUsers { ");
        for (int f = 0; f < 20; f++) query.append("...F").append(f).append(' ');
        query.append("} } ");
        for (int f = 0; f < 20; f++) {
            query.append("fragment F").append(f).append(" on PublicUsers { ");
            for (int i = 0; i < 10; i++) query.append("a").append(f).append('_').append(i).append(": id ");
            query.append("} ");
        }
        compiler().enforceLimits(Parser.parse(query.toString()));
        assertThat(compiler().compile(Parser.parse(query.toString())).sql()).isNotBlank();
    }
}
