package io.github.excalibase.metadata;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.excalibase.schema.ReservedSchemas;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An unquoted value that YAML 1.1 reads as a number other than the digits written (a leading 0, 0x, a colon, an
 * underscore) keeps today's reading, so a rules file that loads today still loads, and each such value is named
 * with the number it is read as.
 */
class YamlNumberNotesTest {

    private final MetadataDocumentParser parser =
            new MetadataDocumentParser(ReservedSchemas.fromConfig(""), "demo", EngineAuth.of(true));

    private static String rules(String value) {
        return "posts:\n  anon:\n    select:\n      where: { code: " + value + " }\n";
    }

    private List<MetadataDocumentParser.Note> notes(String text) {
        return parser.checkWithNotes(text, 1, name -> null).notes().stream()
                .filter(note -> note.code().equals("yaml_number")).toList();
    }

    @Test
    void eachYamlOneOneNumber_keepsTodaysReading_andIsNamedWithTheNumberItIsReadAs() {
        String[][] cases = {{"01234", "668"}, {"0x1F", "31"}, {"1:20", "80"}, {"1_000", "1000"}, {"0b101", "5"}};
        for (String[] written : cases) {
            assertThat(parser.parse(rules(written[0]), 1)).as(written[0]).isEqualTo(parser.parse(rules(written[1]), 1));
            assertThat(notes(rules(written[0]))).as(written[0]).singleElement().satisfies(note -> assertThat(
                    note.message()).isEqualTo("line 4: " + written[0] + " is read as the number " + written[1]
                    + "; quote it to keep the text as written, or write the number"));
        }
    }

    @Test
    void plainNumbersQuotedTextAndJson_areNotNamed() {
        for (String value : List.of("42", "-7", "0", "+3", "3.5", "\"01234\"", "'1:20'", "abc")) {
            assertThat(notes(rules(value))).as(value).isEmpty();
        }
        assertThat(notes("{\"posts\": {\"anon\": {\"select\": {\"where\": {\"code\": 1234}}}}}")).isEmpty();
    }

    @Test
    void aLoadedDocument_logsTheNamedValue() {
        Logger logger = (Logger) LoggerFactory.getLogger(MetadataDocumentParser.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            parser.load(rules("01234"), 7);
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).contains(
                "metadata_yaml_number version=7 line 4: 01234 is read as the number 668; quote it to keep the text"
                        + " as written, or write the number");
    }
}
