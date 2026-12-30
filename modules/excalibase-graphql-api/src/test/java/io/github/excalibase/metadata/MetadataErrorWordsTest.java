package io.github.excalibase.metadata;

import io.github.excalibase.schema.ReservedSchemas;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.github.excalibase.metadata.MetadataFixtures.PROJECT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** The reason a document is refused is answered to whoever sent it, so it names no class of the engine. */
class MetadataErrorWordsTest {

    static Stream<String> unreadable() {
        return Stream.of(
                "format: !!int abc\n",
                "format: !!float abc\n",
                "format: !!bool abc\n",
                "format: !!binary '%%%'\n",
                "format: !!timestamp abc\n",
                "format: !!java.util.Date 1\n",
                "format: !!set 1\n",
                "format: 1\nx: " + "[".repeat(200) + "]".repeat(200) + "\n",
                "{\"format\":" + "[".repeat(2_000) + "]".repeat(2_000) + "}",
                "{\"format\":" + "9".repeat(5_000) + "}",
                "{\"format\": }",
                "{\"format\": 1,, }",
                "{\"format\": 1",
                "{\"a\": [1, 2",
                "{\"format\": \"open",
                "{\"format\": 1]",
                "{\"format\": NaN}",
                "format: [unclosed\n");
    }

    @ParameterizedTest
    @MethodSource("unreadable")
    void theReasonNamesNoClass(String text) {
        var parser = new MetadataDocumentParser(ReservedSchemas.fromConfig(""), PROJECT);

        Throwable refused = catchThrowable(() -> parser.parse(text, 1));

        assertThat(refused).isInstanceOf(MetadataDocumentException.class);
        assertThat(refused.getMessage()).isNotBlank()
                .doesNotContainPattern("Exception|Error\\b|\\.java|java\\.lang|io\\.github|com\\.fasterxml|org\\.yaml|`|REDACTED|Stream[A-Za-z]*Constraints|\\bclass [a-z]+\\.");
    }
}
