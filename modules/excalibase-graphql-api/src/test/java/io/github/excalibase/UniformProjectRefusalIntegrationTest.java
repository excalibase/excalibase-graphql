package io.github.excalibase;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A project nobody has and a project that exists but cannot be served to this caller get one answer, so the
 * response says nothing about which project ids exist: same status, same body, same headers.
 */
class UniformProjectRefusalIntegrationTest extends EngineIntegrationTest {

    private static final String UNKNOWN = "proj_missing12345";
    private static final String NO_DATABASE = "proj_nodb12345";
    private static final String CREDENTIALS = "/credentials/excalibase_app";
    private static final String VAULT = "/api/vault/secrets/projects/";
    private static final String JSON = "application/json";
    private static final String GRAPHQL_BODY = "{\"query\":\"{ anything { id } }\"}";
    private static final HttpServer provisioning = startProvisioning();

    private static HttpServer startProvisioning() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(VAULT + UNKNOWN + CREDENTIALS, exchange -> answer(exchange, 404, "not found"));
            server.createContext(VAULT + NO_DATABASE + CREDENTIALS, exchange -> answer(exchange, 409, "no database"));
            server.start();
            return server;
        } catch (IOException failure) {
            throw new IllegalStateException("provisioning stub", failure);
        }
    }

    private static void answer(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterAll
    static void stop() {
        provisioning.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        String url = "http://127.0.0.1:" + provisioning.getAddress().getPort() + "/api";
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("management.health.db.enabled", "false");
        properties.put("app.database-type", "postgres");
        properties.put("app.security.jwt-enabled", "false");
        properties.put("app.security.insecure-dev-mode", "true");
        properties.put("app.security.multi-tenant.provisioning-url", url);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat-token");
        return properties;
    }

    private HttpAnswer graphql(String project) {
        return http.post("/" + project + "/graphql", GRAPHQL_BODY, "Content-Type", JSON);
    }

    private HttpAnswer rest(String project) {
        return http.get("/" + project + "/api/v1/things");
    }

    /** The headers a client sees, minus the ones that differ per response by nature. */
    private static Map<String, String> stableHeaders(HttpAnswer answer) {
        Map<String, String> headers = new TreeMap<>();
        answer.headers().map().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("date") && !name.equalsIgnoreCase(":status")) {
                headers.put(name.toLowerCase(), String.join(",", values));
            }
        });
        return headers;
    }

    private static void assertIdentical(HttpAnswer missing, HttpAnswer refused) {
        assertThat(missing.status()).isEqualTo(404);
        assertThat(refused.status()).isEqualTo(missing.status());
        assertThat(refused.body()).isEqualTo(missing.body());
        assertThat(stableHeaders(refused)).isEqualTo(stableHeaders(missing));
    }

    @Test
    void graphql_projectWithoutDatabase_isTheSameAnswerAsAnUnknownProject() {
        assertIdentical(graphql(UNKNOWN), graphql(NO_DATABASE));
    }

    @Test
    void rest_projectWithoutDatabase_isTheSameAnswerAsAnUnknownProject() {
        assertIdentical(rest(UNKNOWN), rest(NO_DATABASE));
    }

    @Test
    void theRefusalNamesNeitherTheProjectNorTheReason() {
        HttpAnswer refused = graphql(NO_DATABASE);

        assertThat(refused.body()).doesNotContain(NO_DATABASE).doesNotContainIgnoringCase("database");
    }

    @Test
    void aRequestWithNoProjectIsTheSameAnswerToo() {
        HttpAnswer none = http.get("/graphql");

        assertThat(none.status()).isEqualTo(404);
        assertThat(none.body()).isEqualTo(graphql(UNKNOWN).body());
    }
}
