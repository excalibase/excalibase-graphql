package io.github.excalibase.config.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.http.ControlPlaneHttpClient;
import io.github.excalibase.security.TokenFileSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Wakes a project's database through provisioning ({@code POST /provision/{id}/wake}), with the engine's own service
 * token. The engine reaches a serverless database on its own Service, past the waker that holds a client on the public
 * port, so a sleeping database is woken by asking for it here.
 */
public class HttpProjectWaker implements ProjectWaker {

    private static final Logger log = LoggerFactory.getLogger(HttpProjectWaker.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // Provisioning waits a few seconds for the wake before it says 'waking'.
    private static final Duration TIMEOUT = Duration.ofSeconds(12);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Pattern PROJECT_ID = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private final String provisioningUrl;
    private final TokenFileSource tokenSource;
    private final HttpClient httpClient = ControlPlaneHttpClient.create(CONNECT_TIMEOUT);

    public HttpProjectWaker(String provisioningUrl, TokenFileSource tokenSource) {
        this.provisioningUrl = provisioningUrl.endsWith("/") ? provisioningUrl.substring(0, provisioningUrl.length() - 1) : provisioningUrl;
        this.tokenSource = tokenSource;
    }

    @Override
    public WakeOutcome wake(String projectId) {
        if (projectId == null || !PROJECT_ID.matcher(projectId).matches()) {
            return WakeOutcome.UNAVAILABLE;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(provisioningUrl + "/provision/" + projectId + "/wake"))
                    .header("Authorization", "Bearer " + tokenSource.require())
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .timeout(TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return outcome(projectId, response);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return WakeOutcome.UNAVAILABLE;
        } catch (Exception e) {
            log.warn("project_wake_failed tenant={}: {}", projectId, e.getMessage());
            return WakeOutcome.UNAVAILABLE;
        }
    }

    private static WakeOutcome outcome(String projectId, HttpResponse<String> response) throws java.io.IOException {
        int status = response.statusCode();
        if (status != 200 && status != 202) {
            log.warn("project_wake_refused tenant={} status={}", projectId, status);
            return WakeOutcome.UNAVAILABLE;
        }
        JsonNode state = MAPPER.readTree(response.body()).get("state");
        String named = state == null ? "" : state.asText();
        if (status == 202 && "waking".equals(named)) {
            return WakeOutcome.WAKING;
        }
        if (status == 200 && "awake".equals(named)) {
            return WakeOutcome.AWAKE;
        }
        if (status == 200 && "not_asleep".equals(named)) {
            return WakeOutcome.NOT_ASLEEP;
        }
        log.warn("project_wake_unrecognised tenant={} status={} state={}", projectId, status, named);
        return WakeOutcome.UNAVAILABLE;
    }
}
