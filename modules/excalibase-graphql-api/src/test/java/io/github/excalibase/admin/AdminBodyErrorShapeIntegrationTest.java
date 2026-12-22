package io.github.excalibase.admin;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineClient;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.FreePort;
import io.github.excalibase.support.HttpAnswer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.DOCUMENT;
import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.PROJECT;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest(transactional = false)
@DisplayName("A body the admin API cannot read is answered in its own error shape")
class AdminBodyErrorShapeIntegrationTest extends EngineIntegrationTest {

    private static final int ADMIN_PORT = FreePort.find();
    private static final Path FILE = AdminTestEngine.documentFile(DOCUMENT);
    private static final String DATA = "/_admin/v1/data/" + PROJECT;

    private final EngineClient admin = AdminTestEngine.on(ADMIN_PORT);

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = AdminTestEngine.consoleOn(FILE, -1, ADMIN_PORT);
        properties.put("app.max-request-body", "1MB");
        return properties;
    }

    private HttpAnswer send(String method, String path, String body, String contentType) {
        return admin.send(method, path, body, HEADER, SECRET, "Content-Type", contentType);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            {nope | application/json | 400 | bad_request
            ''    | application/json | 400 | bad_request
            {}    | text/plain       | 415 | unsupported_media_type
            """)
    void dataGraphql(String body, String contentType, int status, String code) {
        HttpAnswer answer = send("POST", DATA + "/graphql", body, contentType);

        assertThat(answer.status()).isEqualTo(status);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("errors");
        assertThat(json.at("/errors/0/extensions/code").asText()).isEqualTo(code);
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource(delimiter = '|', textBlock = """
            POST  | {nope | application/json | 400 | bad_request
            PATCH | ''    | application/json | 400 | bad_request
            PUT   | {}    | text/plain       | 415 | unsupported_media_type
            """)
    void dataRest(String method, String body, String contentType, int status, String code) {
        HttpAnswer answer = send(method, DATA + "/rest/orders", body, contentType);

        assertThat(answer.status()).isEqualTo(status);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("code", "message", "error");
        assertThat(json.get("code").asText()).isEqualTo(code);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"PUT, /_admin/v1/metadata", "POST, /_admin/v1/validate", "POST, /_admin/v1/parse"})
    void emptyDocument(String method, String path) {
        HttpAnswer answer = send(method, path, "", "application/yaml");

        assertThat(answer.status()).isEqualTo(400);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("error", "message");
        assertThat(json.get("error").asText()).isEqualTo("bad_request");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            POST  | /_admin/v1/data/proj-admin/graphql     | errors
            POST  | /_admin/v1/data/proj-admin/rest/orders | code,message,error
            PATCH | /_admin/v1/data/proj-admin/rest/orders | code,message,error
            PUT   | /_admin/v1/metadata                    | error,message
            POST  | /_admin/v1/validate                    | error,message
            POST  | /_admin/v1/parse                       | error,message
            """)
    void tooLarge(String method, String path, String fields) {
        HttpAnswer answer = send(method, path, "x".repeat(2 * 1024 * 1024), "application/json");

        assertThat(answer.status()).isEqualTo(413);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly(fields.split(","));
        assertThat(json.toString()).contains("payload_too_large", "Request body is too large");
    }
}
