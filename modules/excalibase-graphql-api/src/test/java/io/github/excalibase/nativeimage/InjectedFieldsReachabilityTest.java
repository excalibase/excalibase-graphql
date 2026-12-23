package io.github.excalibase.nativeimage;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Micronaut sets a private injected field by reflection, which the native image refuses unless the field is listed:
 * the bean then fails at run time, only there. Both WebSocket endpoints were lost that way.
 */
class InjectedFieldsReachabilityTest {

    private static final Pattern PRIVATE_INJECTED_FIELD = Pattern.compile(
            "@(?:Value|Inject|Property)(?:\\([^\\n]*\\))?\\s+(?:@\\w+(?:\\([^\\n]*\\))?\\s+)*"
                    + "private\\s+(?!final|static)[^;=()]+?\\s(\\w+)\\s*[;=]");
    private static final Path SOURCES = Path.of("src/main/java");
    private static final Path METADATA = Path.of(
            "src/main/resources/META-INF/native-image/io.github.excalibase/reachability-metadata.json");

    @Test
    @DisplayName("every private injected field is listed for reflection in the native image")
    void privateInjectedFieldsAreReachable() throws IOException {
        Set<String> listed = new HashSet<>();
        for (JsonNode entry : new ObjectMapper().readTree(METADATA.toFile()).get("reflection")) {
            for (JsonNode field : entry.path("fields")) {
                listed.add(entry.get("type").asText() + "#" + field.get("name").asText());
            }
        }

        assertThat(privateInjectedFields()).isNotEmpty().allSatisfy(field -> assertThat(listed).contains(field));
    }

    private static List<String> privateInjectedFields() throws IOException {
        List<String> fields = new ArrayList<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String name = SOURCES.relativize(file).toString().replace(".java", "").replace('/', '.');
                Matcher match = PRIVATE_INJECTED_FIELD.matcher(Files.readString(file));
                while (match.find()) {
                    fields.add(name + "#" + match.group(1));
                }
            }
        }
        return fields;
    }
}
