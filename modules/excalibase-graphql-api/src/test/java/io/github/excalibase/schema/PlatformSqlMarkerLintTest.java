package io.github.excalibase.schema;

import io.github.excalibase.spi.PlatformSql;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every fixed statement the engine sends to a customer database for itself starts with a {@link PlatformSql}
 * constant, so it carries the marker in its first 64 bytes (EXC-1133). The statements built from a customer's
 * request are in other classes and are not listed here on purpose: they must stay visible.
 *
 * <p>The check reads the source of the loader classes: a literal that opens with a bare keyword is a statement
 * without the marker.
 */
class PlatformSqlMarkerLintTest {

    private static final String MAIN = "src/main/java/io/github/excalibase/";

    /** The classes whose literals are fixed engine statements on the customer's database. */
    private static final List<Path> LISTED = List.of(
            Path.of("../excalibase-graphql-postgres/" + MAIN + "postgres/PostgresSchemaLoader.java"),
            Path.of("../excalibase-graphql-starter/" + MAIN + "spi/SchemaLoader.java"),
            Path.of(MAIN + "metadata/DbDocumentWriter.java"),
            Path.of(MAIN + "metadata/DbDocumentLoader.java"),
            Path.of(MAIN + "schema/GraphqlSchemaManager.java"));

    /** A literal (plain or text block) whose first word is an SQL keyword written out in full. */
    private static final Pattern BARE_STATEMENT = Pattern.compile(
            "(?:\"\"\"\\s*\\n|\")\\s*(SELECT|WITH|INSERT|UPDATE|DELETE|CALL)\\b");

    private static final Pattern MARKED_STATEMENT = Pattern.compile("PlatformSql\\.(SELECT|WITH|INSERT_INTO)\\b");

    @Test
    @DisplayName("the marker text equals the platform's and every start sits inside the first 64 bytes")
    void markerConstants() {
        assertThat(PlatformSql.MARKER).isEqualTo("/* excalibase:platform */");
        for (String start : List.of(PlatformSql.SELECT, PlatformSql.WITH, PlatformSql.INSERT_INTO)) {
            assertThat(start.indexOf(PlatformSql.MARKER)).isGreaterThan(0);
            assertThat(start.indexOf(PlatformSql.MARKER) + PlatformSql.MARKER.length()).isLessThanOrEqualTo(64);
            assertThat(start).startsWith(start.substring(0, start.indexOf(' ')));
        }
    }

    @Test
    @DisplayName("every fixed statement literal of the listed loader classes starts with a marked constant")
    void everyFixedStatementIsMarked() throws IOException {
        List<String> bare = new ArrayList<>();
        int marked = 0;
        for (Path file : LISTED) {
            assertThat(file).as("listed source exists").exists();
            String source = Files.readString(file, StandardCharsets.UTF_8);
            marked += count(MARKED_STATEMENT.matcher(source));
            Matcher matcher = BARE_STATEMENT.matcher(source);
            while (matcher.find()) {
                int line = (int) source.substring(0, matcher.start()).chars().filter(c -> c == '\n').count() + 1;
                bare.add(file.getFileName() + ":" + line + " starts with a bare " + matcher.group(1));
            }
        }
        assertThat(bare).as("statements without the platform marker").isEmpty();
        assertThat(marked).as("the lint must see the marked statements, or it proves nothing").isGreaterThanOrEqualTo(12);
    }

    private static int count(Matcher matcher) {
        int found = 0;
        while (matcher.find()) {
            found++;
        }
        return found;
    }
}
