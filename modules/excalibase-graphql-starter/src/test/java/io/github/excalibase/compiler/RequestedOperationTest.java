package io.github.excalibase.compiler;

import graphql.language.Document;
import graphql.language.FragmentDefinition;
import graphql.parser.Parser;
import graphql.parser.ParserEnvironment;
import graphql.parser.ParserOptions;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class RequestedOperationTest {

    private static String fragmentsLeft(Document document) {
        return RequestedOperation.of(document, "Q").getDefinitionsOfType(FragmentDefinition.class).stream()
                .map(FragmentDefinition::getName).collect(Collectors.joining(","));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // the named operation's fragments, through a field, an inline fragment and another fragment
            "query Q { a { ...A } } query O { b } fragment A on T { c { ... on U { ...B } } } fragment B on U { d }|A,B",
            "query Q { a } query O { ...A } fragment A on T { ...B } fragment B on T { b }|''",
            "query Q { ...S } query O { ...A } fragment A on T { ...S } fragment S on T { s }|S",
            "query Q { a } query O { ...A } fragment A on T { ...B } fragment B on T { ...A }|''",
            "query Q { ...A } query O { a } fragment A on T { ...B } fragment B on T { ...A }|A,B",
            // nobody uses N: it stays, and so does what it spreads, so the document is refused for the same reason
            "query Q { a } query O { ...A } fragment A on T { a } fragment N on T { ...A }|A,N",
            "query Q { a } query O { b } fragment N on T { ...M } fragment M on T { ...N }|N,M",
            "query Q { ...Missing } query O { b }|''"})
    void onlyWhatAnotherOperationAloneUsesIsDropped(String document, String left) {
        assertThat(fragmentsLeft(Parser.parse(document))).isEqualTo(left);
    }

    @Test
    void aDocumentWithOneOperationIsNotTouched() {
        Document document = Parser.parse("query Q { a } fragment N on T { a }");

        assertThat(RequestedOperation.of(document, "Q")).isSameAs(document);
    }

    /** The parser's token limit is off here, so the cut is measured well past what a request can hold. */
    @ParameterizedTest
    @CsvSource({"1000, 1", "1000, 50", "20000, 1", "20000, 5"})
    @Timeout(20)
    void aChainOrANetOfFragmentsIsCutQuicklyAndWithoutRecursion(int count, int width) {
        String fragments = IntStream.range(0, count).mapToObj(i -> " fragment F" + i + " on T { x "
                + IntStream.rangeClosed(i + 1, Math.min(count - 1, i + width)).mapToObj(n -> "...F" + n)
                        .collect(Collectors.joining(" ")) + " }").collect(Collectors.joining());
        Document others = parse("query Q { a } query O { ...F0 }" + fragments);
        Document own = parse("query Q { ...F0 } query O { a }" + fragments);

        long start = System.nanoTime();
        int leftOfOthers = RequestedOperation.of(others, "Q").getDefinitionsOfType(FragmentDefinition.class).size();
        int leftOfOwn = RequestedOperation.of(own, "Q").getDefinitionsOfType(FragmentDefinition.class).size();
        long millis = (System.nanoTime() - start) / 1_000_000;

        System.out.println("cut " + count + " fragments, " + width + " wide, both ways: " + millis + " ms");
        assertThat(leftOfOthers).isZero();
        assertThat(leftOfOwn).isEqualTo(count);
        assertThat(millis).isLessThan(2_000);
    }

    private static Document parse(String text) {
        ParserOptions unlimited = ParserOptions.newParserOptions().maxTokens(Integer.MAX_VALUE)
                .maxCharacters(Integer.MAX_VALUE).maxWhitespaceTokens(Integer.MAX_VALUE).build();
        return Parser.parse(ParserEnvironment.newParserEnvironment().document(text).parserOptions(unlimited).build());
    }
}
