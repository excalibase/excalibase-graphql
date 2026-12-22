package io.github.excalibase.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest(transactional = false)
@DisplayName("A body the engine cannot read is answered in the endpoint's own error shape")
class BodyErrorShapeIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "test-proj";

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = new HashMap<>(EngineProperties.unreachableDatabase(PROJECT));
        properties.put("app.max-request-body", "1MB");
        return properties;
    }

    private static final String TOO_LARGE = "{\"query\":\"" + "x".repeat(2 * 1024 * 1024) + "\"}";
    private static final String MESSAGE = "Request body is too large";

    private HttpAnswer send(String method, String path, String body, String contentType) {
        return http.send(method, "/" + PROJECT + path, body, "Content-Type", contentType);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            {nope     | application/json | 400 | bad_request
            ''        | application/json | 400 | bad_request
            [1,2]     | application/json | 400 | bad_request
            "text"    | application/json | 400 | bad_request
            {}        | text/plain       | 415 | unsupported_media_type
            <q/>      | application/xml  | 415 | unsupported_media_type
            """)
    void graphql(String body, String contentType, int status, String code) {
        HttpAnswer answer = send("POST", "/graphql", body, contentType);

        assertThat(answer.status()).isEqualTo(status);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("errors");
        assertThat(json.at("/errors/0/extensions/code").asText()).isEqualTo(code);
        assertThat(json.at("/errors/0/message").asText()).isNotBlank();
    }

    @ParameterizedTest(name = "{0} {1} {2} {3}")
    @CsvSource(delimiter = '|', textBlock = """
            POST  | /api/v1/customer | {nope | application/json | 400 | bad_request
            POST  | /api/v1/customer | ''    | application/json | 400 | bad_request
            POST  | /api/v1/customer | a=b   | text/plain       | 415 | unsupported_media_type
            PATCH | /api/v1/customer | {nope | application/json | 400 | bad_request
            PATCH | /api/v1/customer | ''    | application/json | 400 | bad_request
            PATCH | /api/v1/customer | [1]   | application/json | 400 | bad_request
            PUT   | /api/v1/customer | {nope | application/json | 400 | bad_request
            PUT   | /api/v1/customer | {}    | text/plain       | 415 | unsupported_media_type
            POST  | /api/v1/rpc/fn   | {nope | application/json | 400 | bad_request
            POST  | /api/v1/rpc/fn   | [1]   | application/json | 400 | bad_request
            POST  | /api/v1/rpc/fn   | {}    | text/plain       | 415 | unsupported_media_type
            """)
    void rest(String method, String path, String body, String contentType, int status, String code) {
        HttpAnswer answer = send(method, path, body, contentType);

        assertThat(answer.status()).isEqualTo(status);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("code", "message", "error");
        assertThat(json.get("code").asText()).isEqualTo(code);
        assertThat(json.get("message").asText()).isNotBlank().isEqualTo(json.get("error").asText());
    }

    @Test
    @DisplayName("an error that is not about the body keeps the framework's answer")
    void methodNotAllowed() {
        HttpAnswer answer = send("PATCH", "/graphql", "{}", "application/json");

        assertThat(answer.status()).isEqualTo(405);
        assertThat(answer.json().fieldNames()).toIterable().containsExactly("timestamp", "status", "error", "path");
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/x-www-form-urlencoded", "text/plain"})
    void graphqlTooLarge(String contentType) {
        HttpAnswer answer = send("POST", "/graphql", TOO_LARGE, contentType);

        assertThat(answer.status()).isEqualTo(413);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("errors");
        assertThat(json.at("/errors/0/extensions/code").asText()).isEqualTo("payload_too_large");
        assertThat(json.at("/errors/0/message").asText()).isEqualTo(MESSAGE);
    }

    @ParameterizedTest
    @CsvSource({"POST, /api/v1/customer", "PATCH, /api/v1/customer", "PUT, /api/v1/customer", "POST, /api/v1/rpc/fn"})
    void restTooLarge(String method, String path) {
        HttpAnswer answer = send(method, path, TOO_LARGE, "application/json");

        assertThat(answer.status()).isEqualTo(413);
        JsonNode json = answer.json();
        assertThat(json.fieldNames()).toIterable().containsExactly("code", "message", "error");
        assertThat(json.get("code").asText()).isEqualTo("payload_too_large");
        assertThat(json.get("message").asText()).isEqualTo(MESSAGE).isEqualTo(json.get("error").asText());
    }

    @Test
    @DisplayName("a too large body on a path that is no endpoint keeps the framework's answer")
    void tooLargeElsewhere() {
        HttpAnswer answer = send("POST", "/nothing", TOO_LARGE, "application/json");

        assertThat(answer.status()).isEqualTo(413);
        assertThat(answer.json().fieldNames()).toIterable().containsExactly("timestamp", "status", "error", "path");
    }
}
